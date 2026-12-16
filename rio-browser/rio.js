(function () {
  "use strict";

  const desktop = document.getElementById("desktop");
  const sweepHint = document.getElementById("sweephint");
  const cmenu = document.getElementById("cmenu");
  const connState = document.getElementById("connstate");
  const clockEl = document.getElementById("clock");
  function updateClock() {
    if (!clockEl) return;
    clockEl.textContent = new Intl.DateTimeFormat(undefined, { hour: "2-digit", minute: "2-digit" }).format(new Date());
  }
  updateClock();
  setInterval(updateClock, 30000);

  const wins = new Map(); // id -> {el, tag, label, surface, resize}
  let zTop = 10;
  let treeClip = null;

  /* ---------------- theme (persisted, applied before anything else renders) ---------------- */
  function currentTheme() {
    return localStorage.getItem("rio-theme") || "dark";
  }
  function applyTheme(theme) {
    document.documentElement.setAttribute("data-theme", theme);
    localStorage.setItem("rio-theme", theme);
  }
  applyTheme(currentTheme());

  /* ---------------- stable per-browser client id (for layout restore across reconnects) ---------------- */
  function getClientId() {
    let id = localStorage.getItem("rio-client-id");
    if (!id) {
      id = "c" + Math.random().toString(36).slice(2) + Date.now().toString(36);
      localStorage.setItem("rio-client-id", id);
    }
    return id;
  }
  const CLIENT_ID = getClientId();

  /* ---------------- auth gate + WebSocket with automatic reconnect ---------------- */
  let ws = null;
  let reconnectAttempts = 0;
  let reconnectTimer = null;
  let currentPass = localStorage.getItem("rio-pass") || "";

  const authGate = document.getElementById("authgate");
  const authPass = document.getElementById("authpass");
  const authBtn = document.getElementById("authbtn");
  const authError = document.getElementById("autherror");

  function showAuthGate(message) {
    authPass.value = currentPass;
    authError.textContent = message || "";
    authGate.classList.add("open");
    setTimeout(() => authPass.focus(), 0);
  }
  function hideAuthGate() {
    authGate.classList.remove("open");
  }

  async function tryAuthAndConnect(pass) {
    try {
      const res = await fetch("auth?pass=" + encodeURIComponent(pass));
      if (res.ok) {
        currentPass = pass;
        localStorage.setItem("rio-pass", pass);
        hideAuthGate();
        connect();
      } else {
        showAuthGate("грешна passcode, опитай пак");
      }
    } catch (e) {
      // server unreachable at the HTTP level too -- still let them try the WS directly
      // rather than getting stuck, in case /auth itself is the thing that's flaky
      currentPass = pass;
      hideAuthGate();
      connect();
    }
  }

  authBtn.addEventListener("click", () => tryAuthAndConnect(authPass.value));
  authPass.addEventListener("keydown", (e) => {
    if (e.key === "Enter") tryAuthAndConnect(authPass.value);
  });

  function connect() {
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    const basePath = location.pathname.replace(/\/$/, "");
    const url = proto + "//" + location.host + basePath + "/?client=" + encodeURIComponent(CLIENT_ID) +
      "&pass=" + encodeURIComponent(currentPass);
    ws = new WebSocket(url);

    ws.onopen = () => {
      reconnectAttempts = 0;
      connState.textContent = "свързан";
    };
    ws.onclose = () => {
      scheduleReconnect();
    };
    ws.onerror = () => {
      connState.textContent = "грешка във връзката";
    };
    ws.onmessage = (ev) => handleServerMessage(ev.data);
  }

  function scheduleReconnect() {
    clearTimeout(reconnectTimer);
    reconnectAttempts++;
    // exponential backoff, capped at 30s, so a dead server doesn't get hammered
    const delay = Math.min(30000, 500 * Math.pow(2, reconnectAttempts));
    connState.textContent = "връзката прекъсна — нов опит след " + Math.round(delay / 1000) + "s";
    reconnectTimer = setTimeout(() => {
      connState.textContent = "свързване...";
      // a reconnect gets a brand new server-side session, but the server restores the
      // same window layout for this client id -- clear the stale DOM and let the fresh
      // WIN messages rebuild it
      wins.forEach((w) => w.el.remove());
      wins.clear();
      renderTaskbar();
      connect();
    }, delay);
  }

  // reconnect immediately (skip the backoff wait) once the tab/app becomes visible
  // again -- covers the common mobile case of the OS suspending the WS while backgrounded
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "visible" && ws && ws.readyState !== WebSocket.OPEN && ws.readyState !== WebSocket.CONNECTING) {
      clearTimeout(reconnectTimer);
      reconnectAttempts = 0;
      connState.textContent = "свързване...";
      wins.forEach((w) => w.el.remove());
      wins.clear();
      renderTaskbar();
      connect();
    }
  });

  tryAuthAndConnect(currentPass);

  function send(line) {
    if (ws.readyState === WebSocket.OPEN) ws.send(line);
  }

  /* ---------------- LSP client for Java editors ----------------
     A second WebSocket goes to /lsp, where the native server relays messages
     to a stdio mini-lsp child process. The browser owns the protocol side:
     initialize, didOpen/didChange, and publishDiagnostics. */
  let lspWs = null;
  let lspRoot = "";
  let lspCorelib = "";
  let lspInfo = null;
  let lspReady = false;
  let lspDisabled = false;
  let lspInitId = 0;
  let lspNextId = 1;
  const lspPending = new Map();
  const lspDocs = new Map();        // uri -> {version, text, opened}
  const lspDiagnostics = new Map(); // uri -> diagnostics[]
  let lspTokenTypes = [];           // semantic token legend, index -> name

  function lspEnsure() {
    if (lspDisabled) return;
    if (lspWs && (lspWs.readyState === WebSocket.OPEN || lspWs.readyState === WebSocket.CONNECTING)) return;
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    const url = proto + "//" + location.host + "/lsp?pass=" + encodeURIComponent(currentPass);
    const socket = new WebSocket(url);
    lspWs = socket;
    socket.onopen = () => {};
    socket.onerror = () => {};
    socket.onclose = () => {
      // A restart may already have replaced this socket; its close event must
      // not clear the globals of the fresh connection.
      if (lspWs !== socket) return;
      lspWs = null;
      lspReady = false;
      lspRoot = "";
      lspPending.clear();
      lspDocs.forEach((doc) => { doc.opened = false; });
    };
    socket.onmessage = (ev) => { if (lspWs === socket) lspHandle(ev.data); };
  }

  // Drop the current language-server connection and start a fresh one.
  function lspRestart() {
    if (lspWs) {
      try { lspWs.close(); } catch (e) { /* already gone */ }
    }
    lspWs = null;
    lspReady = false;
    lspRoot = "";
    lspDisabled = false;
    lspPending.clear();
    lspDocs.forEach((doc) => { doc.opened = false; });
    document.querySelectorAll(".zed-editor").forEach((el) => {
      el._codeLenses = [];
      el._inlayHints = [];
      if (el._renderCodeLenses) el._renderCodeLenses();
      if (el._renderInlayHints) el._renderInlayHints();
    });
    lspEnsure();
  }

  function lspSend(message) {
    if (lspWs && lspWs.readyState === WebSocket.OPEN) lspWs.send(JSON.stringify(message));
  }

  function lspNotify(method, params) {
    lspSend({ jsonrpc: "2.0", method, params });
  }

  function lspRequest(method, params, callback) {
    const id = lspNextId++;
    lspPending.set(id, callback);
    lspSend({ jsonrpc: "2.0", id, method, params });
  }

  function fileUri(path) {
    return "file://" + path.split("/").map(encodeURIComponent).join("/");
  }

  function lspUriFor(vfsPath) {
    if (!lspRoot) return "";
    const base = lspRoot.replace(/\/+$/, "");
    return fileUri(base + (vfsPath.startsWith("/") ? vfsPath : "/" + vfsPath));
  }

  function lspHandle(raw) {
    let msg;
    try { msg = JSON.parse(raw); } catch (e) { return; }

    if (msg.method === "rio/workspace") {
      lspRoot = (msg.params && msg.params.root) || "";
      lspCorelib = (msg.params && msg.params.corelib) || "";
      lspReady = false;
      lspInitId = lspNextId++;
      const options = lspCorelib ? { corelib: lspCorelib } : undefined;
      lspSend({
        jsonrpc: "2.0",
        id: lspInitId,
        method: "initialize",
        params: {
          processId: null,
          rootUri: fileUri(lspRoot),
          initializationOptions: options,
          workspaceFolders: [{ uri: fileUri(lspRoot), name: "workspace" }],
          capabilities: {
            workspace: {
              workspaceFolders: true,
              workspaceEdit: {
                documentChanges: true,
                resourceOperations: ["create"],
              },
            },
            textDocument: {
              synchronization: { dynamicRegistration: false, willSave: false, willSaveWaitUntil: false, didSave: false },
              completion: { completionItem: { snippetSupport: false } },
              hover: { contentFormat: ["markdown", "plaintext"] },
              definition: {},
              codeAction: {
                codeActionLiteralSupport: {
                  codeActionKind: { valueSet: ["quickfix", "source.organizeImports"] },
                },
              },
              publishDiagnostics: { relatedInformation: false },
              semanticTokens: { requests: { full: true }, tokenTypes: [], tokenModifiers: [], formats: ["relative"] },
              callHierarchy: { dynamicRegistration: false },
              implementation: { dynamicRegistration: false, linkSupport: true },
              codeLens: { dynamicRegistration: false },
              inlayHint: { dynamicRegistration: false },
            },
          },
        },
      });
    } else if (msg.method === "textDocument/publishDiagnostics") {
      const p = msg.params || {};
      lspApplyDiagnostics(p.uri || "", p.diagnostics || []);
    } else if (msg.method === "window/logMessage") {
      const p = msg.params || {};
      if (p.type === 1) console.warn("mini-lsp:", p.message);
    } else if (msg.method === "window/showMessage") {
      const p = msg.params || {};
      if (p.type === 1) console.warn("mini-lsp:", p.message);
    } else if (msg.method === "rio/error") {
      lspDisabled = true;
      console.warn("mini-lsp unavailable:", msg.params && msg.params.message);
    }

    if (msg.id !== undefined && msg.id !== null) {
      if (msg.id === lspInitId) {
        lspReady = true;
        lspInfo = (msg.result && msg.result.serverInfo) || null;
        const provider = ((msg.result || {}).capabilities || {}).semanticTokensProvider || {};
        lspTokenTypes = (provider.legend && provider.legend.tokenTypes) || [];
        lspNotify("initialized", {});
        lspDocs.forEach((doc, uri) => lspOpenDocument(uri, doc));
        lspScanEditors();
        document.querySelectorAll(".zed-editor").forEach((e) => { if (e._syncStatus) e._syncStatus(); });
      } else if (lspPending.has(msg.id)) {
        const cb = lspPending.get(msg.id);
        lspPending.delete(msg.id);
        cb(msg.result, msg.error);
      }
    }
  }

  function lspOpenDocument(uri, doc) {
    if (!lspReady || doc.opened) return;
    lspNotify("textDocument/didOpen", {
      textDocument: { uri, languageId: "java", version: doc.version, text: doc.text },
    });
    doc.opened = true;
  }

  function lspTrackDoc(el, path, text) {
    if (!path || !path.endsWith(".java")) {
      el._lspUri = "";
      return;
    }
    lspEnsure();
    if (!lspRoot) {
      el._lspUri = "";
      return;
    }
    const uri = lspUriFor(path);
    el._lspUri = uri;

    let doc = lspDocs.get(uri);
    if (!doc) {
      doc = { version: 1, text, opened: false };
      lspDocs.set(uri, doc);
    } else if (doc.text !== text) {
      doc.text = text;
      doc.version++;
      if (doc.opened) {
        lspNotify("textDocument/didChange", {
          textDocument: { uri, version: doc.version },
          contentChanges: [{ text }],
        });
      }
    }
    lspOpenDocument(uri, doc);
    el._diagnostics = lspDiagnostics.get(uri) || [];
    lspSemantic(el);
    lspCodeLens(el);
    lspInlayHints(el);
  }

  // Decode the LSP delta-encoded token stream into line -> [{start, len, type}].
  function lspDecodeTokens(data) {
    const map = new Map();
    let line = 0, character = 0;
    for (let i = 0; i + 4 < (data || []).length; i += 5) {
      line += data[i];
      character = data[i] === 0 ? character + data[i + 1] : data[i + 1];
      const entry = {
        start: character,
        len: data[i + 2],
        type: lspTokenTypes[data[i + 3]] || "",
        isStatic: (data[i + 4] & 1) !== 0,
      };
      const list = map.get(line + 1);
      if (list) list.push(entry);
      else map.set(line + 1, [entry]);
    }
    return map;
  }

  // Ask for semantic tokens after a short pause; the lexer still provides the
  // base colours, tokens only add accurate identifier kinds on top.
  function lspSemantic(el) {
    if (!el || el._lang !== "java") {
      if (el) el._semTokens = null;
      return;
    }
    if (!lspReady || !el._lspUri) {
      el._semTokens = null;
      if (el._renderHighlight && el._ta) el._renderHighlight(el._ta.value);
      return;
    }
    if (el._semTimer) clearTimeout(el._semTimer);
    el._semTimer = setTimeout(() => {
      el._semTimer = 0;
      const uri = el._lspUri;
      if (!uri || !lspReady) return;
      lspRequest("textDocument/semanticTokens/full", { textDocument: { uri } }, (result) => {
        if (el._lspUri !== uri) return;
        el._semTokens = lspDecodeTokens((result && result.data) || []);
        if (el._renderHighlight && el._ta) el._renderHighlight(el._ta.value);
      });
    }, 220);
  }

  // Code lens counts are more expensive on the server, so they are polled a
  // little less eagerly than semantic tokens.
  function lspCodeLens(el) {
    if (!el || el._lang !== "java") {
      if (el) el._codeLenses = [];
      return;
    }
    if (!lspReady || !el._lspUri) {
      el._codeLenses = [];
      if (el._renderCodeLenses) el._renderCodeLenses();
      return;
    }
    if (el._codeTimer) clearTimeout(el._codeTimer);
    el._codeTimer = setTimeout(() => {
      el._codeTimer = 0;
      const uri = el._lspUri;
      if (!uri || !lspReady) return;
      lspRequest("textDocument/codeLens", { textDocument: { uri } }, (result) => {
        if (el._lspUri !== uri) return;
        el._codeLenses = Array.isArray(result) ? result : [];
        if (el._renderCodeLenses) el._renderCodeLenses();
      });
    }, 320);
  }

  // Inlay hints are parameter names at call sites. Rio keeps the textarea and
  // highlight layers aligned, so the names are summarised after the line
  // instead of shifting the code under the caret.
  function lspInlayHints(el) {
    if (!el || el._lang !== "java") {
      if (el) el._inlayHints = [];
      return;
    }
    if (!lspReady || !el._lspUri) {
      el._inlayHints = [];
      if (el._renderInlayHints) el._renderInlayHints();
      return;
    }
    if (el._inlayTimer) clearTimeout(el._inlayTimer);
    el._inlayTimer = setTimeout(() => {
      el._inlayTimer = 0;
      const uri = el._lspUri;
      if (!uri || !lspReady) return;
      lspRequest("textDocument/inlayHint", {
        textDocument: { uri },
        range: { start: { line: 0, character: 0 }, end: { line: 1000000, character: 0 } },
      }, (result) => {
        if (el._lspUri !== uri) return;
        el._inlayHints = Array.isArray(result) ? result : [];
        if (el._renderInlayHints) el._renderInlayHints();
      });
    }, 260);
  }

  function lspHintLabel(hint) {
    const label = hint && hint.label;
    if (typeof label === "string") return label;
    if (Array.isArray(label)) return label.map((part) => (part && part.value) || "").join("");
    return "";
  }


  function lspScanEditors() {
    document.querySelectorAll(".zed-editor").forEach((el) => {
      if (el._path && el._lang === "java" && el._ta) lspTrackDoc(el, el._path, el._ta.value);
    });
  }

  // Error/warning counts for a VFS path, used by the Explorer badges.
  function lspDiagBadge(vfsPath) {
    const uri = lspUriFor(vfsPath);
    if (!uri) return null;
    const list = lspDiagnostics.get(uri);
    if (!list || !list.length) return null;
    let errors = 0, warnings = 0;
    list.forEach((d) => {
      if (d.severity === 1) errors++;
      else if (d.severity === 2) warnings++;
    });
    if (!errors && !warnings) return null;
    return { errors, warnings };
  }

  function refreshFileTreeDiagnostics() {
    document.querySelectorAll(".zed-filetree").forEach((tree) => {
      tree.querySelectorAll(".row").forEach((row) => {
        const old = row.querySelector(".ft-diag");
        if (old) old.remove();
        if (row._dir || !row._path) return;
        const badge = lspDiagBadge(row._path);
        if (!badge) return;
        const span = document.createElement("span");
        span.className = "ft-diag " + (badge.errors ? "ft-diag-err" : "ft-diag-warn");
        span.textContent = badge.errors ? "●" + badge.errors : "▲" + badge.warnings;
        span.title = badge.errors + " error(s), " + badge.warnings + " warning(s)";
        row.appendChild(span);
      });
    });
  }

  function lspApplyDiagnostics(uri, diagnostics) {
    lspDiagnostics.set(uri, diagnostics);
    document.querySelectorAll(".zed-editor").forEach((el) => {
      if (el._lspUri === uri) {
        el._diagnostics = diagnostics;
        if (el._syncGutter) el._syncGutter();
        if (el._syncStatus) el._syncStatus();
      }
    });
    refreshFileTreeDiagnostics();
  }

  function lspDiagCounts(el) {
    const list = el._diagnostics || [];
    let errors = 0, warnings = 0;
    list.forEach((d) => {
      if (d.severity === 1) errors++;
      else if (d.severity === 2) warnings++;
    });
    return { errors, warnings };
  }

  function parseKv(s) {
    const kv = {};
    s.split(" ").forEach((tok) => {
      const i = tok.indexOf("=");
      if (i > 0) kv[tok.slice(0, i)] = tok.slice(i + 1);
    });
    return kv;
  }

  let workspaceRoot = "";
  let recentWorkspaces = [];

  function handleServerMessage(line) {
    const sp = line.indexOf(" ");
    const cmd = sp === -1 ? line : line.slice(0, sp);
    const kv = parseKv(sp === -1 ? "" : line.slice(sp + 1));

    if (cmd === "WIN") upsertWindow(kv);
    else if (cmd === "SURFACE") updateSurface(kv);
    else if (cmd === "WIDGETS") updateWidgets(kv);
    else if (cmd === "CLOSED") removeWindow(kv.id);
    else if (cmd === "TOAST") showToast(kv);
    else if (cmd === "WORKSPACE") handleWorkspace(kv);
  }

  function handleWorkspace(kv) {
    workspaceRoot = decodeURIComponent(kv.root || "");
    recentWorkspaces = (kv.recent || "").split("|").filter(Boolean).map((s) => decodeURIComponent(s));
    // reset client-side window/LSP state for a clean workspace switch
    const ids = [];
    wins.forEach((w) => ids.push(w.id));
    // if server is announcing a switch after we had windows, they will be replaced by incoming WINs;
    // but when switching we want to clear old ones. Detect by a special flag or just clear when root changed marker.
    if (kv.reset === "1") {
      ids.forEach((id) => removeWindow(id));
    }
    // force LSP reconnect so it attaches to new workspace root
    lspReset();
    updateWorkspaceLabel();
  }

  function lspReset() {
    try { if (lspWs) lspWs.close(); } catch (e) {}
    lspWs = null;
    lspReady = false;
    lspRoot = "";
    lspCorelib = "";
    lspInitId = null;
    lspPending.clear();
    lspDocs.clear();
    lspDiags.clear();
    lspDiagVersions.clear();
    lspVersion = 1;
    lspDisabled = false;
    // reconnect lazily on next editor need
  }

  function updateWorkspaceLabel() {
    const el = document.getElementById("workspace-label");
    if (!el) return;
    const name = workspaceRoot ? workspaceRoot.split("/").filter(Boolean).pop() : "workspace";
    el.textContent = name || "workspace";
    el.title = workspaceRoot || "";
  }

  function requestWorkspaceSwitch() {
    const p = window.prompt("Open workspace folder (absolute path):", workspaceRoot || "");
    if (!p) return;
    // clear current windows immediately for responsiveness
    const ids = [];
    wins.forEach((w) => ids.push(w.id));
    ids.forEach((id) => removeWindow(id));
    send("WORKSPACE op=switch path=" + encodeURIComponent(p));
  }

  function openRecentWorkspace(path) {
    if (!path) return;
    const ids = [];
    wins.forEach((w) => ids.push(w.id));
    ids.forEach((id) => removeWindow(id));
    send("WORKSPACE op=switch path=" + encodeURIComponent(path));
  }

  function showToast(kv) {
    const w = wins.get(kv.id);
    if (!w) return;
    const text = decodeURIComponent(kv.text || "");
    const kind = kv.kind || "info";
    const t = document.createElement("div");
    t.className = "rio-toast rio-toast-" + kind;
    t.textContent = text;
    w.el.appendChild(t);
    setTimeout(() => { t.style.opacity = "0"; }, 2200);
    setTimeout(() => { t.remove(); }, 2700);
  }

  function upsertWindow(kv) {
    const id = kv.id;
    let w = wins.get(id);
    const title = decodeURIComponent(kv.title || "");
    if (!w) {
      const el = document.createElement("div");
      el.className = "win";
      el.innerHTML =
        '<div class="tag">' +
          '<span class="label"></span>' +
          '<button data-act="minimize" title="minimize">─</button>' +
          '<button data-act="maximize" title="maximize">⛶</button>' +
          '<button data-act="close" title="затвори">del</button>' +
        "</div>" +
        '<div class="body">' +
          '<pre class="surface" tabindex="0"></pre>' +
          '<div class="domwidgets"></div>' +
        "</div>" +
        '<div class="resize"></div>';
      desktop.appendChild(el);

      w = {
        el,
        tag: el.querySelector(".tag"),
        label: el.querySelector(".label"),
        surface: el.querySelector(".surface"),
        resize: el.querySelector(".resize"),
        domContainer: el.querySelector(".domwidgets"),
        domWidgets: new Map(), // widgetId -> element
        minimized: false,
        id,
      };
      wins.set(id, w);
      wireWindow(w);
      // Window resize/maximize changes the available width; keep panels clamped.
      if (typeof ResizeObserver !== "undefined") {
        w.layoutObserver = new ResizeObserver(() => {
          if (w.layoutRaf) return;
          w.layoutRaf = requestAnimationFrame(() => {
            w.layoutRaf = 0;
            applyLayout(w);
          });
        });
        w.layoutObserver.observe(w.domContainer);
      }
    }
    w.label.textContent = title + "  [" + id + "]";
    // A <pre> is not an editable input on mobile browsers, so the virtual
    // keyboard never opens. Make terminal surfaces editable/focusable while
    // keeping the server authoritative for the actual terminal contents.
    const isTerminal = title.toLowerCase() === "term" || title.toLowerCase() === "terminal";
    w.isTerminal = isTerminal;
    if (isTerminal) {
      w.surface.setAttribute("contenteditable", "true");
      w.surface.setAttribute("role", "textbox");
      w.surface.setAttribute("aria-label", "Terminal command input");
      w.surface.setAttribute("inputmode", "text");
      w.surface.setAttribute("autocapitalize", "off");
      w.surface.setAttribute("autocomplete", "off");
      w.surface.setAttribute("autocorrect", "off");
      w.surface.setAttribute("spellcheck", "false");
    } else {
      w.surface.removeAttribute("contenteditable");
      w.surface.removeAttribute("role");
      w.surface.removeAttribute("inputmode");
    }
    el_set(w.el, kv.x, kv.y, kv.w, kv.h);
    w.el.classList.toggle("dom", kv.kind === "dom");
    w.el.classList.toggle("terminal-window", isTerminal);
    if (title === "chat" && !w.isChat) {
      w.isChat = true;
      if ("Notification" in window && Notification.permission === "default") {
        Notification.requestPermission();
      }
    }
    bringFront(w);
    renderTaskbar();
  }

  function el_set(el, x, y, w, h) {
    if (x !== undefined) el.style.left = x + "px";
    if (y !== undefined) el.style.top = y + "px";
    if (w !== undefined) el.style.width = w + "px";
    if (h !== undefined) el.style.height = h + "px";
  }

  function updateSurface(kv) {
    const w = wins.get(kv.id);
    if (!w) return;
    let text, attr;
    try {
      text = atob(kv.data || "");
    } catch (e) {
      return;
    }
    try {
      attr = kv.attr ? atob(kv.attr) : "";
    } catch (e) {
      attr = "";
    }
    if (!attr) {
      w.surface.textContent = text;
      return;
    }
    w.surface.innerHTML = renderWithAttrs(text, attr);
  }

  function escapeHtml(s) {
    return s.replace(/[&<>"']/g, (c) => ({
      "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;",
    }[c]));
  }

  /* text and attr are same-shaped multi-line strings; attr uses '1' for
     inverse-video cells. Wraps contiguous '1' runs in <span class="rev">. */
  function renderWithAttrs(text, attr) {
    const textLines = text.split("\n");
    const attrLines = attr.split("\n");
    let html = "";
    for (let r = 0; r < textLines.length; r++) {
      const tl = textLines[r];
      const al = attrLines[r] || "";
      let i = 0;
      while (i < tl.length) {
        const on = al[i] === "1";
        let j = i;
        while (j < tl.length && (al[j] === "1") === on) j++;
        const chunk = escapeHtml(tl.slice(i, j));
        html += on ? '<span class="rev">' + chunk + "</span>" : chunk;
        i = j;
      }
      if (r < textLines.length - 1) html += "\n";
    }
    return html;
  }

  /* ---------------- code folding state (per file, per browser) ---------------- */
  // Persisted as a single JSON map so we don't spam localStorage with one key
  // per file. Fold starts are 1-based source line numbers and are revalidated
  // against the freshly computed fold ranges every time a file is loaded.
  const FOLD_STORE_KEY = "rio.folds.v1";
  let foldStoreCache = null;

  function foldStore() {
    if (foldStoreCache) return foldStoreCache;
    try {
      foldStoreCache = JSON.parse(localStorage.getItem(FOLD_STORE_KEY) || "{}") || {};
    } catch (e) {
      foldStoreCache = {};
    }
    return foldStoreCache;
  }

  function loadStoredFolds(path) {
    if (!path) return [];
    const list = foldStore()[path];
    return Array.isArray(list) ? list.filter((n) => Number.isInteger(n) && n > 0) : [];
  }

  function storeFolds(path, starts) {
    if (!path) return;
    const store = foldStore();
    const list = Array.from(starts || []).sort((a, b) => a - b);
    if (list.length) store[path] = list;
    else delete store[path];
    try {
      localStorage.setItem(FOLD_STORE_KEY, JSON.stringify(store));
    } catch (e) {
      // storage full/disabled: folding still works in memory
    }
  }

  /* ---------------- caret / scroll per file (per browser, per workspace) ---------------- */
  const EDITOR_POS_KEY = "rio.editorpos.v1";
  let editorPosCache = null;

  function editorPosStore() {
    if (editorPosCache) return editorPosCache;
    try {
      editorPosCache = JSON.parse(localStorage.getItem(EDITOR_POS_KEY) || "{}") || {};
    } catch (e) {
      editorPosCache = {};
    }
    return editorPosCache;
  }

  function editorPosKey(path) {
    return (workspaceRoot || "") + "\u0000" + (path || "");
  }

  function loadEditorPos(path) {
    if (!path) return null;
    const v = editorPosStore()[editorPosKey(path)];
    if (!v || !Number.isInteger(v.line) || v.line <= 0) return null;
    return { line: v.line, col: Number.isInteger(v.col) ? Math.max(0, v.col) : 0,
             scroll: Number.isFinite(v.scroll) ? Math.max(0, v.scroll) : 0 };
  }

  function editorSourcePos(el, offset) {
    const ta = el && el._ta;
    if (!ta) return null;
    const before = ta.value.slice(0, offset);
    const viewLineIdx = before.split("\n").length - 1;
    const col = before.length - (before.lastIndexOf("\n") + 1);
    const item = el._viewItems && el._viewItems[viewLineIdx];
    return { line: item ? item.line : viewLineIdx + 1, col: col };
  }

  let editorPosTimer = null;
  function storeEditorPos(el) {
    if (!el || !el._path) return;
    const ta = el._ta;
    if (!ta) return;
    const pos = editorSourcePos(el, ta.selectionStart);
    if (!pos) return;
    const body = el.querySelector(".zed-body");
    const value = { line: pos.line, col: pos.col, scroll: body ? body.scrollTop : 0 };
    const store = editorPosStore();
    store[editorPosKey(el._path)] = value;
    clearTimeout(editorPosTimer);
    editorPosTimer = setTimeout(() => {
      try { localStorage.setItem(EDITOR_POS_KEY, JSON.stringify(store)); } catch (e) { }
    }, 250);
  }

  function applyEditorPos(el, path) {
    const saved = loadEditorPos(path);
    if (!saved || !el._viewItems || !el._ta) return;
    let idx = -1;
    for (let i = 0; i < el._viewItems.length; i++) {
      if (el._viewItems[i].line === saved.line) { idx = i; break; }
    }
    if (idx < 0) return;
    const lines = el._ta.value.split("\n");
    let off = 0;
    for (let i = 0; i < idx; i++) off += (lines[i] || "").length + 1;
    el._ta.selectionStart = el._ta.selectionEnd =
      off + Math.min(saved.col, (lines[idx] || "").length);
    const body = el.querySelector(".zed-body");
    if (body) body.scrollTop = saved.scroll;
  }

  // Any code editor in this window with unsaved buffers, deduped by path.
  function dirtyEditors(w) {
    const items = [];
    const seen = new Set();
    if (!w || !w.domContainer) return items;
    Array.prototype.forEach.call(w.domContainer.querySelectorAll(".zed-editor"), (el) => {
      if (!el._dirty) return;
      el._dirty.forEach((path) => {
        if (seen.has(path)) return;
        seen.add(path);
        items.push({ el, path });
      });
    });
    return items;
  }

  function sendDirtyOp(w, items, op) {
    items.forEach((it) => {
      send("ACTION id=" + w.id + " widget=" + it.el._rwWidgetId + " op=" + op +
        " value=" + encodeURIComponent(it.path));
    });
  }

  function requestCloseWindow(w) {
    const items = dirtyEditors(w);
    if (!items.length) {
      send("CLOSE id=" + w.id);
      return;
    }
    const msg = items.length === 1
      ? "This file has unsaved changes."
      : items.length + " files have unsaved changes.";
    showChoiceModal(msg, [
      { label: "Cancel", kind: "modal-cancel" },
      { label: "Discard all", kind: "modal-confirm", act: () => {
        sendDirtyOp(w, items, "discard");
        send("CLOSE id=" + w.id);
      } },
      { label: "Save all", kind: "modal-save", act: () => {
        sendDirtyOp(w, items, "save");
        send("CLOSE id=" + w.id);
      } },
    ]);
  }

  function removeWindow(id) {
    const w = wins.get(id);
    if (!w) return;
    if (w.layoutObserver) w.layoutObserver.disconnect();
    if (w.layoutRaf) cancelAnimationFrame(w.layoutRaf);
    w.el.remove();
    wins.delete(id);
    renderTaskbar();
  }

  /* ---------------- DOM-mode widgets (real <button>/<input>, no ASCII) ---------------- */

  /* Applies per-instance CSS overrides sent via a widget's "style=" descriptor field.
     Same mechanism for every widget type -- new widgets don't need a rio.css edit to
     look different from their defaults, and two instances of the same type can look
     different from each other (e.g. one Image with border-radius:12px, another with 0). */
  function applyInlineStyle(el, styleRaw) {
    if (!styleRaw) return;
    let decoded;
    try {
      decoded = decodeURIComponent(styleRaw);
    } catch (e) {
      return;
    }
    decoded.split(";").filter(Boolean).forEach((pair) => {
      const idx = pair.indexOf(":");
      if (idx > 0) {
        const prop = pair.slice(0, idx);
        const val = pair.slice(idx + 1);
        try {
          el.style.setProperty(prop, val);
        } catch (e) {
          // an invalid/unknown CSS property from a future widget type -- ignore, don't crash
        }
      }
    });
  }

  /* ---------------- Resizable workbench panels ---------------- */
  // Sidebar, dock and terminal are plain flex children whose sizes arrive from
  // the wire as inline styles. Remember user sizes locally and re-apply them
  // after every widget refresh, so a server repaint can never reset a drag.
  const LAYOUT_DEFAULTS = { side: 280, dock: 380, terminal: 190 };
  const LAYOUT_MIN = { side: 160, dock: 240, terminal: 80 };
  const LAYOUT_MAX = { side: 600, dock: 900, terminal: 720 };
  const LAYOUT_STORE = "rio.layout";

  function loadPanelSizes() {
    const out = { side: LAYOUT_DEFAULTS.side, dock: LAYOUT_DEFAULTS.dock, terminal: LAYOUT_DEFAULTS.terminal };
    try {
      const raw = JSON.parse(localStorage.getItem(LAYOUT_STORE) || "{}");
      Object.keys(out).forEach((key) => {
        const n = parseInt(raw[key], 10);
        if (Number.isFinite(n) && n > 0) out[key] = n;
      });
    } catch (e) { /* localStorage blocked or corrupt -- use defaults */ }
    return out;
  }

  const panelSizes = loadPanelSizes();

  function savePanelSizes() {
    try { localStorage.setItem(LAYOUT_STORE, JSON.stringify(panelSizes)); } catch (e) {}
  }

  function panelMax(key, panes) {
    if (key === "terminal" && panes.main) {
      return Math.max(LAYOUT_MIN.terminal, Math.min(LAYOUT_MAX.terminal, panes.main.clientHeight - 120));
    }
    if (key === "side" && panes.work) {
      const dockW = panes.dock ? panes.dock.offsetWidth : 0;
      return Math.max(LAYOUT_MIN.side, Math.min(LAYOUT_MAX.side, panes.work.clientWidth - 52 - 280 - dockW));
    }
    if (key === "dock" && panes.work) {
      const sideW = panes.side ? panes.side.offsetWidth : 0;
      return Math.max(LAYOUT_MIN.dock, Math.min(LAYOUT_MAX.dock, panes.work.clientWidth - 52 - sideW - 280));
    }
    return LAYOUT_MAX[key] || 900;
  }

  function clampPanelSize(key, px, panes) {
    return Math.max(LAYOUT_MIN[key], Math.min(panelMax(key, panes), Math.round(px)));
  }

  // Find the workbench panes by structure (ids are positional and reused):
  // work row = [activity, sidebar, main split, optional dock].
  function workbenchPanes(w) {
    if (!w || !w.domContainer) return null;
    const work = Array.from(w.domContainer.querySelectorAll(".rw-box")).find((box) =>
      Array.from(box.children).some((c) => !c._rwHandle && c._rwType === "split"));
    if (!work) return null;
    const children = Array.from(work.children).filter((c) => !c._rwHandle);
    // Only the IdeApp workbench (activity rail first) has resizable side/dock/terminal panels. Other
    // Box/Split trees, e.g. forms generated by the visual designer, keep the sizes the server sends.
    if (!children[0] || children[0]._rwType !== "activitybar") return null;
    const main = children[2] || null;
    const terminal = main
      ? Array.from(main.children).find((c) => !c._rwHandle && c._rwType === "terminal") || null
      : null;
    return { work, side: children[1] || null, main, dock: children[3] || null, terminal };
  }

  function applyPanelSize(el, key, panes) {
    if (!el) return 0;
    // Clamp only for display: keep the user's preferred size so growing the
    // window again restores it instead of permanently shrinking the panel.
    const px = clampPanelSize(key, panelSizes[key], panes);
    el.style.flex = "0 0 " + px + "px";
    if (key === "terminal") el.style.height = px + "px";
    else el.style.width = px + "px";
    return px;
  }

  function placeSplitter(handle) {
    const container = handle._rwContainer;
    const target = handle._rwTarget;
    if (!container || !target || !container.contains(target)) {
      handle.style.display = "none";
      return;
    }
    handle.style.display = "";
    const cr = container.getBoundingClientRect();
    const tr = target.getBoundingClientRect();
    if (handle._rwAxis === "x") {
      const edge = handle._rwEdge === "left" ? tr.left : tr.right;
      handle.style.top = "0px";
      handle.style.height = "100%";
      handle.style.width = "6px";
      handle.style.left = Math.round(edge - cr.left - 3) + "px";
    } else {
      handle.style.left = "0px";
      handle.style.width = "100%";
      handle.style.height = "6px";
      handle.style.top = Math.round(tr.top - cr.top - 3) + "px";
    }
  }

  function splitterTarget(key, panes) {
    if (key === "side") return panes.side;
    if (key === "dock") return panes.dock;
    return panes.terminal;
  }

  // Sizes come from IdeApp.State via the normal inline styles. Adopt them on
  // the first layout of a window so a fresh browser starts with the server's
  // persisted sizes, not just the built-in defaults.
  function wirePanelSize(el, key) {
    if (!el) return 0;
    const raw = key === "terminal" ? (el.style.height || el.style.flex) : (el.style.width || el.style.flex);
    const n = parseInt(raw, 10);
    return Number.isFinite(n) && n > 0 ? n : 0;
  }

  function adoptServerSizes(w, panes) {
    if (w._rwSizesSynced) return;
    w._rwSizesSynced = true;
    const wire = {
      side: wirePanelSize(panes.side, "side"),
      dock: wirePanelSize(panes.dock, "dock"),
      terminal: wirePanelSize(panes.terminal, "terminal"),
    };
    Object.keys(wire).forEach((key) => {
      if (wire[key] > 0) panelSizes[key] = wire[key];
    });
    savePanelSizes();
  }

  function sendPanelSize(w, el, key) {
    if (!w || !el) return;
    const wid = el._rwWidgetId;
    if (wid === undefined) return;
    send("ACTION id=" + w.id + " widget=" + wid +
      " op=panel-resize value=" + key + ":" + Math.round(panelSizes[key]));
  }

  function bindSplitter(handle) {
    let drag = null;

    function currentSize() {
      return handle._rwKey === "terminal" ? handle._rwTarget.offsetHeight : handle._rwTarget.offsetWidth;
    }

    function applyDrag(px) {
      const key = handle._rwKey;
      const el = handle._rwTarget;
      const panes = workbenchPanes(handle._rwWindow);
      const clamped = panes ? clampPanelSize(key, px, panes) : Math.round(px);
      panelSizes[key] = clamped;
      el.style.flex = "0 0 " + clamped + "px";
      if (key === "terminal") el.style.height = clamped + "px";
      else el.style.width = clamped + "px";
      placeSplitter(handle);
    }

    handle.addEventListener("pointerdown", (e) => {
      if (!handle._rwTarget) return;
      e.preventDefault();
      e.stopPropagation();
      drag = { x: e.clientX, y: e.clientY, size: currentSize() };
      try { handle.setPointerCapture(e.pointerId); } catch (err) {}
      document.body.classList.add("rw-resizing", "rw-resizing-" + handle._rwAxis);
    });

    handle.addEventListener("pointermove", (e) => {
      if (!drag) return;
      const key = handle._rwKey;
      if (key === "side") applyDrag(drag.size + (e.clientX - drag.x));
      else if (key === "dock") applyDrag(drag.size - (e.clientX - drag.x));
      else applyDrag(drag.size - (e.clientY - drag.y));
    });

    function finish(e) {
      if (!drag) return;
      drag = null;
      document.body.classList.remove("rw-resizing", "rw-resizing-x", "rw-resizing-y");
      savePanelSizes();
      try { handle.releasePointerCapture(e.pointerId); } catch (err) {}
      const w = handle._rwWindow;
      if (w) {
        // The editor textarea is sized from its container; re-measure it after
        // the sidebar/terminal changed, otherwise the gutter can lag behind.
        w.domWidgets.forEach((el) => {
          if (el._syncEditorSize) el._syncEditorSize();
          if (el._syncScroll) el._syncScroll();
        });
        // Persist in IdeApp.State too, so a reconnect or server restart gets
        // the size back even when localStorage is unavailable.
        sendPanelSize(w, handle._rwTarget, handle._rwKey);
        applyLayout(w);
      }
    }
    handle.addEventListener("pointerup", finish);
    handle.addEventListener("pointercancel", finish);

    // Double-click a divider to restore its default size.
    handle.addEventListener("dblclick", (e) => {
      e.preventDefault();
      const key = handle._rwKey;
      panelSizes[key] = LAYOUT_DEFAULTS[key];
      savePanelSizes();
      sendPanelSize(handle._rwWindow, handle._rwTarget, key);
      applyLayout(handle._rwWindow);
    });
  }

  function ensureSplitter(w, container, key, axis, edge, panes) {
    const target = splitterTarget(key, panes);
    let handle = Array.from(container.children).find((c) => c._rwHandle && c._rwKey === key);
    if (!handle) {
      handle = document.createElement("div");
      handle.className = "rw-splitter rw-splitter-" + axis;
      handle._rwHandle = true;
      handle._rwKey = key;
      handle.dataset.key = key;
      container.appendChild(handle);
      bindSplitter(handle);
    }
    handle._rwWindow = w;
    handle._rwContainer = container;
    handle._rwTarget = target;
    handle._rwAxis = axis;
    handle._rwEdge = edge;
    if (!target) handle.style.display = "none";
    else placeSplitter(handle);
    return handle;
  }

  function applyLayout(w) {
    const panes = workbenchPanes(w);
    if (!panes) return;
    adoptServerSizes(w, panes);
    applyPanelSize(panes.side, "side", panes);
    applyPanelSize(panes.dock, "dock", panes);
    applyPanelSize(panes.terminal, "terminal", panes);
    ensureSplitter(w, panes.work, "side", "x", "right", panes);
    ensureSplitter(w, panes.work, "dock", "x", "left", panes);
    if (panes.main) ensureSplitter(w, panes.main, "terminal", "y", "top", panes);
  }

  function updateWidgets(kv) {
    const w = wins.get(kv.id);
    if (!w || !w.domContainer) return;
    let text;
    try {
      text = atob(kv.data || "");
    } catch (e) {
      return;
    }
    const lines = text.split("\n").filter((l) => l.length > 0);
    const seen = new Set();
    const childIndex = new Map();

    lines.forEach((line) => {
      const sp = line.indexOf(" ");
      const type = sp === -1 ? line : line.slice(0, sp);
      const wkv = parseKv(sp === -1 ? "" : line.slice(sp + 1));
      const wid = wkv.id;
      seen.add(wid);

      let el = w.domWidgets.get(wid);
      // Scene ids are positional. Switching workbench panels can reuse an id for a
      // different widget type, so never keep a stale element (e.g. a filetree where
      // a textfield should now be).
      if (el && el._rwType !== type) {
        el.remove();
        w.domWidgets.delete(wid);
        el = null;
      }
      if (!el) {
        el = createWidgetEl(type, w, wid);
        bindDeclaredEvents(el, w, wid, wkv);
        el._rwType = type;
        w.domWidgets.set(wid, el);
      }
      el._rwWidgetId = wid;

      // Nested widgets: Box/Split set parent=<id>; append in wire order.
      const hasParent = wkv.parent !== undefined;
      const parentEl = hasParent ? w.domWidgets.get(wkv.parent) : null;
      const desiredParent = parentEl || w.domContainer;
      const parentKey = hasParent ? wkv.parent : "__root__";
      const siblingIndex = childIndex.get(parentKey) || 0;
      childIndex.set(parentKey, siblingIndex + 1);
      if (el.parentElement !== desiredParent || el._siblingIndex !== siblingIndex) {
        desiredParent.appendChild(el);
        el._siblingIndex = siblingIndex;
      }

      if (hasParent) {
        el.classList.add("rw-nested");
        const grow = wkv.grow === undefined ? 1 : parseFloat(wkv.grow);
        const weight = Number.isFinite(grow) ? Math.max(0, grow) : 1;
        el.style.flex = weight > 0 ? weight + " 1 0" : "0 0 auto";
      } else {
        el.classList.remove("rw-nested");
        el.style.flex = "";
      }

      if (type === "box" || type === "split") {
        el.style.flexDirection = wkv.dir === "row" ? "row" : "column";
        const gap = parseInt(wkv.gap, 10) || 0;
        el.style.gap = gap + "px";
      }
      if (type === "filetree" && !hasParent) w.domContainer.classList.add("has-tree");
      if (!hasParent && type !== "codeeditor" && type !== "filetree" &&
          type !== "box" && type !== "split") {
        const top = (parseInt(wkv.row, 10) || 0) * 16;
        const left = (parseInt(wkv.col, 10) || 0) * 8;
        el.style.top = top + "px";
        el.style.left = left + "px";
      }
      applyInlineStyle(el, wkv.style); // per-instance style overrides, same mechanism for every widget type
      applyWidgetState(el, type, wkv, w, wid);
    });

    // drop widgets the server no longer describes (rare, but keep tidy)
    w.domWidgets.forEach((el, wid) => {
      if (!seen.has(wid)) {
        el.remove();
        w.domWidgets.delete(wid);
      }
    });

    // Wire styles arrive every refresh, so restore the user's panel sizes last.
    applyLayout(w);
  }

  // The server sends "events=press%2Ckeydown" only for ops an app actually handles.
  // Binding only those keeps ordinary clicks from generating unused ACTION messages.
  function bindDeclaredEvents(el, w, wid, wkv) {
    const ops = new Set(decodeURIComponent(wkv.events || "").split(",").filter(Boolean));
    if (!ops.size) return;
    const sendOp = (op, value) => {
      send("ACTION id=" + w.id + " widget=" + wid + " op=" + op
        + (value === undefined ? "" : " value=" + encodeURIComponent(value)));
    };
    if (ops.has("press")) el.addEventListener("mousedown", () => sendOp("press"));
    if (ops.has("release")) el.addEventListener("mouseup", () => sendOp("release"));
    if (ops.has("focus")) el.addEventListener("focus", () => sendOp("focus"));
    if (ops.has("keydown")) el.addEventListener("keydown", (e) => sendOp("keydown", e.key));
    if (ops.has("dblclick")) el.addEventListener("dblclick", () => sendOp("dblclick"));
    if (ops.has("contextmenu")) {
      el.addEventListener("contextmenu", (e) => { e.preventDefault(); sendOp("contextmenu"); });
    }
    if (ops.has("focus") || ops.has("keydown")) el.tabIndex = 0;
  }

  function createWidgetEl(type, w, wid) {
    // Plugin hook: a script loaded after rio.js can register window.RioPlugins[type] = {create, apply}
    // to render a widget type without touching this file (used by the visual designer).
    const plugin = window.RioPlugins && window.RioPlugins[type];
    if (plugin) {
      const pel = plugin.create(w, wid);
      pel.style.position = "absolute";
      return pel;
    }
    let el;
    if (type === "button") {
      el = document.createElement("button");
      el.className = "rw-btn";
      el.type = "button";
      el.addEventListener("click", () => {
        const doSend = () => send("ACTION id=" + w.id + " widget=" + wid + " op=click");
        if (el._confirmMsg) showConfirmModal(el._confirmMsg, doSend);
        else doSend();
      });
    } else if (type === "checkbox") {
      el = document.createElement("label");
      el.className = "rw-check";
      const cb = document.createElement("input");
      cb.type = "checkbox";
      cb.addEventListener("change", () => {
        send("ACTION id=" + w.id + " widget=" + wid + " op=toggle");
      });
      const span = document.createElement("span");
      el.appendChild(cb);
      el.appendChild(span);
    } else if (type === "textfield") {
      el = document.createElement("input");
      el.type = "text";
      el.className = "rw-input";
      el.addEventListener("input", () => {
        send("ACTION id=" + w.id + " widget=" + wid + " op=change value=" + encodeURIComponent(el.value));
      });
    } else if (type === "slider") {
      el = document.createElement("div");
      el.className = "rw-slider-wrap";
      el.innerHTML = '<input type="range" class="rw-slider"><span class="rw-slider-val"></span>';
      const rangeInput = el.querySelector("input");
      const valSpan = el.querySelector(".rw-slider-val");
      el._rangeInput = rangeInput;
      el._valSpan = valSpan;
      rangeInput.addEventListener("input", () => {
        valSpan.textContent = rangeInput.value;
        send("ACTION id=" + w.id + " widget=" + wid + " op=change value=" + rangeInput.value);
      });
    } else if (type === "radiogroup") {
      el = document.createElement("div");
      el.className = "rw-radiogroup";
      el._optionsCache = null;
    } else if (type === "dropdown") {
      el = document.createElement("select");
      el.className = "rw-select";
      el._optionsCache = null;
      el.addEventListener("change", () => {
        send("ACTION id=" + w.id + " widget=" + wid + " op=select value=" + el.selectedIndex);
      });
    } else if (type === "progress") {
      el = document.createElement("div");
      el.className = "rw-progress";
      el.innerHTML = '<div class="rw-progress-fill"></div><span class="rw-progress-label"></span>';
    } else if (type === "divider") {
      el = document.createElement("hr");
      el.className = "rw-divider";
    } else if (type === "image") {
      el = document.createElement("img");
      el.className = "rw-image";
      el._srcCache = null;
    } else if (type === "tabs") {
      el = document.createElement("div");
      el.className = "rw-tabs";
      el._optionsCache = null;
    } else if (type === "frame") {
      el = document.createElement("div");
      el.className = "rw-frame";
      el.innerHTML = '<span class="rw-frame-title"></span>';
    } else if (type === "tabwidget") {
      el = document.createElement("div");
      el.className = "rw-tabwidget";
      el.innerHTML = '<div class="rw-tabwidget-bar"></div><div class="rw-tabwidget-page"></div>';
      el._optionsCache = null;
    } else if (type === "table") {
      el = document.createElement("table");
      el.className = "rw-table";
      el._dataCache = null;
    } else if (type === "codeeditor") {
      el = document.createElement("div");
      el.className = "zed-editor";
      el.innerHTML =
        '<div class="zed-tabs"></div>' +
        '<div class="zed-main">' +
          '<div class="zed-gutter"></div>' +
          '<div class="zed-blame"></div>' +
          '<div class="zed-body">' +
            '<pre class="zed-highlight"></pre>' +
            '<textarea class="zed-textarea" spellcheck="false"></textarea>' +
          "</div>" +
        "</div>" +
        '<div class="zed-complete"></div>' +
        '<div class="zed-actions"></div>' +
        '<div class="zed-nav"></div>' +
        '<div class="zed-sig"></div>' +
        '<div class="zed-status">' +
          '<span class="zed-status-left"></span>' +
          '<span class="zed-status-right"></span>' +
        "</div>";
      const ta = el.querySelector(".zed-textarea");
      const hl = el.querySelector(".zed-highlight");
      const gutter = el.querySelector(".zed-gutter");
      const body = el.querySelector(".zed-body");
      el._ta = ta; el._hl = hl; el._gutter = gutter; el._body = body; el._tabsBar = el.querySelector(".zed-tabs");
      el._statusLeft = el.querySelector(".zed-status-left");
      el._statusRight = el.querySelector(".zed-status-right");
      el._complete = el.querySelector(".zed-complete");
      el._completeItems = [];
      el._completeIndex = 0;
      el._actions = el.querySelector(".zed-actions");
      el._actionItems = [];
      el._actionIndex = 0;
      el._actionAnchor = null;
      el._nav = el.querySelector(".zed-nav");
      el._navItems = [];
      el._navIndex = 0;
      el._sig = el.querySelector(".zed-sig");
      el._pendingActionEdits = {};
      el._blameCol = el.querySelector(".zed-blame");
      el._lang = "text"; el._loaded = false; el._marks = {}; el._path = "";
      el._breakpoints = {}; el._bpInfo = {}; el._debugline = -1;
      el._inlinevals = ""; el._debugtip = ""; el._debugtipline = -1; el._debugtipcol = -1;
      el._readonly = false;
      el._dirty = new Set();
      el._fullText = "";
      el._foldStarts = new Set();
      el._foldable = new Map();
      el._viewItems = [{ line: 1 }];
      el._lastViewText = "";
      el._semTokens = null;
      el._semTimer = 0;
      el._codeLenses = [];
      el._codeTimer = 0;
      el._inlayHints = [];
      el._inlayTimer = 0;
      el._lastDebugLine = -1;
      el._chordUntil = 0;
      el._blameOn = false;
      el._blameLines = {};

      function sourceLines() { return el._fullText.split("\n"); }
      el._sourceLines = sourceLines;

      function indentWidth(line, tabSize) {
        let n = 0;
        for (let i = 0; i < line.length; i++) {
          if (line[i] === " ") n++;
          else if (line[i] === "\t") n += tabSize;
          else break;
        }
        return n;
      }

      // Folding is language-aware: brace matching for C-like files and
      // indentation for Python/YAML/shell/text. `#region`/`// region`,
      // `#if/#endif` and multi-line block comments fold in every mode.
      function foldLang() {
        const p = (el._path || "").toLowerCase();
        if (/\.(c|h|cc|cpp|cxx|hpp|hh|m|mm)$/.test(p)) return "c";
        if (/\.(java|kt|kts|scala|cs|rs|go|swift|php|dart)$/.test(p)) return "c";
        if (/\.(js|jsx|ts|tsx|mjs|cjs|json|jsonc)$/.test(p)) return "js";
        if (/\.(css|scss|less)$/.test(p)) return "c";
        if (/\.(py|pyw)$/.test(p)) return "python";
        if (/\.(ya?ml|toml|ini|sh|bash|zsh|rc|md|markdown|txt)$/.test(p)) return "indent";
        if (el._lang === "java" || el._lang === "js" || el._lang === "c") return "c";
        return "indent";
      }

      // Map shape: startLine -> { end, kind }. When two constructs start on the
      // same line (e.g. a block whose line also opens a `#region`), the larger
      // range wins so folding never hides less than the user expects.
      function putFold(out, start, end, kind) {
        if (!(end > start)) return;
        const cur = out.get(start);
        if (cur && cur.end >= end) return;
        out.set(start, { end, kind });
      }

      function atLineStart(text, i) {
        let j = i - 1;
        while (j >= 0 && (text[j] === " " || text[j] === "\t")) j--;
        return j < 0 || text[j] === "\n";
      }

      function scanRegionsAndPreproc(lines, out) {
        const regions = [];
        const ifdefs = [];
        for (let i = 0; i < lines.length; i++) {
          const t = lines[i].trim();
          const lineNo = i + 1;
          if (/^#\s*region\b/i.test(t) || /^\/\/\s*region\b/i.test(t)) {
            regions.push(lineNo);
          } else if (/^#\s*endregion\b/i.test(t) || /^\/\/\s*endregion\b/i.test(t)) {
            const start = regions.pop();
            if (start) putFold(out, start, lineNo, "region");
          } else if (/^#\s*(if|ifdef|ifndef)\b/.test(t)) {
            ifdefs.push(lineNo);
          } else if (/^#\s*endif\b/.test(t)) {
            const start = ifdefs.pop();
            if (start) putFold(out, start, lineNo, "preproc");
          }
        }
      }

      function computeFoldableBraces(text, lang) {
        const out = new Map();
        const lines = text.split("\n");
        const stack = [];
        let line = 1;
        let i = 0;
        const n = text.length;
        while (i < n) {
          const c = text[i], d = text[i + 1];
          if (c === "\n") { line++; i++; continue; }
          if (c === "/" && d === "/") {
            while (i < n && text[i] !== "\n") i++;
            continue;
          }
          if (c === "/" && d === "*") {
            const startLine = line;
            i += 2;
            while (i < n && !(text[i] === "*" && text[i + 1] === "/")) {
              if (text[i] === "\n") line++;
              i++;
            }
            i += 2;
            putFold(out, startLine, line, "comment");
            continue;
          }
          if (c === "#" && lang === "c" && atLineStart(text, i)) {
            while (i < n && text[i] !== "\n") i++;
            continue;
          }
          if (c === '"' || c === "'" || c === "`") {
            const quote = c;
            i++;
            while (i < n) {
              if (text[i] === "\\") { i += 2; continue; }
              if (text[i] === quote) { i++; break; }
              if (text[i] === "\n") {
                line++;
                if (quote !== "`") { i++; break; }
              }
              i++;
            }
            continue;
          }
          if (c === "{") { stack.push(line); i++; continue; }
          if (c === "}") {
            const start = stack.pop();
            if (start) putFold(out, start, line, "block");
            i++; continue;
          }
          i++;
        }
        scanRegionsAndPreproc(lines, out);
        return out;
      }

      function computeFoldableIndent(text, tabSize) {
        const lines = text.split("\n");
        const out = new Map();
        const blank = (ln) => ln.trim().length === 0;
        for (let i = 0; i < lines.length; i++) {
          if (blank(lines[i])) continue;
          const base = indentWidth(lines[i], tabSize);
          let j = i + 1;
          while (j < lines.length && blank(lines[j])) j++;
          if (j >= lines.length || indentWidth(lines[j], tabSize) <= base) continue;
          let end = i;
          for (let k = j; k < lines.length; k++) {
            if (!blank(lines[k])) {
              if (indentWidth(lines[k], tabSize) <= base) break;
              end = k;
            }
          }
          if (end >= j) putFold(out, i + 1, end + 1, "indent");
        }
        scanRegionsAndPreproc(lines, out);
        return out;
      }

      function computeFoldable(text) {
        const lang = foldLang();
        if (lang === "c" || lang === "js") return computeFoldableBraces(text, lang);
        return computeFoldableIndent(text, lang === "python" ? 4 : 2);
      }
      el._computeFoldable = computeFoldable;

      function syncBlame() {
        if (!el._blameCol) return;
        el._blameCol.style.display = el._blameOn ? "block" : "none";
        if (!el._blameOn) { el._blameCol.innerHTML = ""; return; }
        let html = "";
        el._viewItems.forEach((item) => {
          const line = item.line;
          if (item.foldStart) {
            html += '<div class="blame-line blame-fold" title="' + escapeHtml(String(item.foldEnd - item.foldStart) + " lines folded") + '">⋯</div>';
            return;
          }
          const b = el._blameLines[line];
          if (!b) { html += '<div class="blame-line"></div>'; return; }
          const rawHash = b.hash || "";
          const hash = /^0+$/.test(rawHash) ? "uncommitted" : rawHash.slice(0, 7);
          const label = (b.author || "?") + " · " + blameTime(b.time);
          const title = (b.summary || "") + (hash ? "  (" + hash + ")" : "");
          html += '<div class="blame-line" title="' + escapeHtml(title) + '">' + escapeHtml(label) + "</div>";
        });
        el._blameCol.innerHTML = html;
        el._blameCol.scrollTop = body.scrollTop;
      }
      el._syncBlame = syncBlame;

      // Build the visible (folded) view from the source text: every folded
      // start line is shown once, everything through its end is hidden.
      function buildViewItemsFrom(text, foldable, starts) {
        const lines = text.split("\n");
        const items = [];
        for (let i = 0; i < lines.length;) {
          const lineNo = i + 1;
          const info = foldable.get(lineNo);
          if (starts.has(lineNo) && info && info.end > lineNo) {
            items.push({ line: lineNo, foldStart: lineNo, foldEnd: info.end });
            i = info.end;
          } else {
            items.push({ line: lineNo });
            i++;
          }
        }
        return items;
      }

      function viewTextFrom(text, items) {
        const lines = text.split("\n");
        return items.map((it) => lines[it.line - 1]).join("\n");
      }

      // 1-based source line -> 1-based view line. Hidden lines resolve to the
      // fold-start line so the status bar/debug scroll always land somewhere.
      function sourceLineToViewLine(srcLine) {
        for (let i = 0; i < el._viewItems.length; i++) {
          const it = el._viewItems[i];
          if (it.foldStart) {
            if (srcLine >= it.foldStart && srcLine <= it.foldEnd) {
              return { viewLine: i + 1, folded: true, foldStart: it.foldStart };
            }
          } else if (it.line === srcLine) {
            return { viewLine: i + 1, folded: false };
          }
        }
        return { viewLine: Math.max(1, Math.min(srcLine, el._viewItems.length)), folded: false };
      }
      el._sourceLineToViewLine = sourceLineToViewLine;

      function viewOffsetToSourcePos(offset) {
        const before = ta.value.slice(0, offset);
        const viewLineIdx = before.split("\n").length - 1;
        const col = before.length - (before.lastIndexOf("\n") + 1);
        const item = el._viewItems[viewLineIdx];
        return { line: item ? item.line : viewLineIdx + 1, col };
      }

      function viewOffsetToSourceOffset(offset) {
        const pos = viewOffsetToSourcePos(offset);
        return offsetAt(el._fullText, { line: pos.line - 1, character: pos.col });
      }

      function caretSourceLine() {
        return viewOffsetToSourcePos(ta.selectionStart).line;
      }

      /* ---------------- fold chips (visible placeholder per collapsed block) ---------------- */
      let measureCtx = null;
      let measureFont = "";
      function charWidth() {
        const cs = getComputedStyle(ta);
        const font = cs.font && cs.font !== "" ? cs.font
          : cs.fontStyle + " " + cs.fontWeight + " " + cs.fontSize + " " + cs.fontFamily;
        if (!measureCtx) measureCtx = document.createElement("canvas").getContext("2d");
        if (font !== measureFont) {
          measureCtx.font = font;
          measureFont = font;
        }
        return measureCtx.measureText("M").width || 7.8;
      }

      function textWidth(lineText, charW) {
        let cols = 0;
        for (const ch of lineText) cols += ch === "\t" ? 2 : 1;
        return cols * charW;
      }

      function ensureFoldLayer() {
        if (el._foldLayer && el._foldLayer.parentNode === body) return el._foldLayer;
        const layer = document.createElement("div");
        layer.className = "zed-fold-layer";
        body.appendChild(layer);
        el._foldLayer = layer;
        return layer;
      }

      function renderFoldChips() {
        const layer = ensureFoldLayer();
        layer.querySelectorAll(".zed-fold-chip").forEach((c) => c.remove());
        if (!el._foldStarts.size) return;
        const lines = sourceLines();
        const charW = charWidth();
        el._viewItems.forEach((item, idx) => {
          if (!item.foldStart) return;
          const count = item.foldEnd - item.foldStart;
          const chip = document.createElement("div");
          chip.className = "zed-fold-chip";
          chip.textContent = "⋯ " + count + " line" + (count === 1 ? "" : "s");
          chip.title = "Unfold " + count + " line" + (count === 1 ? "" : "s");
          chip.style.top = (PAD_TOP + idx * LINE_HEIGHT) + "px";
          chip.style.left = (12 + textWidth(lines[item.line - 1] || "", charW) + 10) + "px";
          chip.addEventListener("mousedown", (ev) => { ev.preventDefault(); ev.stopPropagation(); });
          chip.addEventListener("click", (ev) => {
            ev.preventDefault();
            ev.stopPropagation();
            toggleFold(item.foldStart);
          });
          layer.appendChild(chip);
        });
      }
      el._renderFoldChips = renderFoldChips;

      /* ---------------- inline debugger values ---------------- */
      function renderInlineChips() {
        const layer = ensureFoldLayer();
        layer.querySelectorAll(".zed-inline-chip").forEach((c) => c.remove());
        const text = el._inlinevals || "";
        if (!text || el._debugline <= 0) return;
        let idx = -1;
        for (let i = 0; i < el._viewItems.length; i++) {
          if (el._viewItems[i].line === el._debugline) { idx = i; break; }
        }
        if (idx < 0) return;
        const charW = charWidth();
        const lineText = sourceLines()[el._debugline - 1] || "";
        const chip = document.createElement("div");
        chip.className = "zed-inline-chip";
        chip.textContent = text;
        chip.title = text;
        chip.style.top = (PAD_TOP + idx * LINE_HEIGHT + 2) + "px";
        chip.style.left = (12 + textWidth(lineText, charW) + 14) + "px";
        layer.appendChild(chip);
      }
      el._renderInlineChips = renderInlineChips;

      /* ---------------- hover debugger value ---------------- */
      function renderDebugTip() {
        const layer = ensureFoldLayer();
        layer.querySelectorAll(".zed-debugtip").forEach((c) => c.remove());
        if (!el._debugtip) return;
        let idx = -1;
        for (let i = 0; i < el._viewItems.length; i++) {
          if (el._viewItems[i].line === el._debugtipline) { idx = i; break; }
        }
        if (idx < 0) return;
        const charW = charWidth();
        const chip = document.createElement("div");
        chip.className = "zed-debugtip";
        chip.textContent = el._debugtip;
        const maxLeft = Math.max(0, body.clientWidth - 260);
        chip.style.left = Math.min(maxLeft, 12 + el._debugtipcol * charW) + "px";
        chip.style.top = (PAD_TOP + (idx + 1) * LINE_HEIGHT + 2) + "px";
        layer.appendChild(chip);
        if (el._debugTipTimer) clearTimeout(el._debugTipTimer);
        el._debugTipTimer = setTimeout(() => {
          el._debugTipTimer = 0;
          el._debugtip = "";
          renderDebugTip();
        }, 6000);
      }
      el._renderDebugTip = renderDebugTip;

      function isIdentChar(ch) { return !!ch && /[A-Za-z0-9_$]/.test(ch); }
      function wordAt(text, col) {
        if (!text) return "";
        let i = Math.min(Math.max(col, 0), Math.max(0, text.length - 1));
        if (!isIdentChar(text.charAt(i))) {
          if (i > 0 && isIdentChar(text.charAt(i - 1))) i--;
          else return "";
        }
        let a = i, b = i;
        while (a > 0 && isIdentChar(text.charAt(a - 1))) a--;
        while (b + 1 < text.length && isIdentChar(text.charAt(b + 1))) b++;
        const w = text.slice(a, b + 1);
        return /^[A-Za-z_$]/.test(w) ? w : "";
      }

      /* ---------------- per-file persistence ---------------- */
      function saveFoldsNow() {
        if (el._foldSaveTimer) { clearTimeout(el._foldSaveTimer); el._foldSaveTimer = 0; }
        storeFolds(el._path, el._foldStarts);
      }
      function scheduleSaveFolds() {
        if (el._foldSaveTimer) clearTimeout(el._foldSaveTimer);
        el._foldSaveTimer = setTimeout(() => {
          el._foldSaveTimer = 0;
          storeFolds(el._path, el._foldStarts);
        }, 350);
      }
      function restoreFolds() {
        const valid = new Set();
        loadStoredFolds(el._path).forEach((start) => {
          const info = el._foldable.get(start);
          if (info && info.end > start) valid.add(start);
        });
        el._foldStarts = valid;
      }
      el._saveFoldsNow = saveFoldsNow;
      el._restoreFolds = restoreFolds;

      // Paint the lexer colours, then overlay LSP semantic token kinds for the
      // visible lines. Folded lines have no view line, so they are skipped.
      function renderHighlight(code) {
        let byViewLine = null;
        if (el._semTokens && el._semTokens.size) {
          byViewLine = new Map();
          el._viewItems.forEach((item, idx) => {
            const list = el._semTokens.get(item.line);
            if (list) byViewLine.set(idx + 1, list);
          });
        }
        hl.innerHTML = highlightCode(code, el._lang, byViewLine);
        renderCodeLenses();
        renderInlayHints();
      }
      el._renderHighlight = renderHighlight;

      // LSP code lenses sit after the declaration line; clicking one opens the
      // references panel at that declaration.
      function renderCodeLenses() {
        const layer = ensureFoldLayer();
        layer.querySelectorAll(".zed-codelens").forEach((c) => c.remove());
        if (!el._codeLenses || !el._codeLenses.length) return;
        const charW = charWidth();
        const lines = sourceLines();
        const viewIndex = new Map();
        el._viewItems.forEach((item, idx) => {
          if (!item.foldStart) viewIndex.set(item.line, idx);
        });
        el._codeLenses.forEach((lens) => {
          const start = lens && lens.range && lens.range.start;
          const title = lens && lens.command && lens.command.title;
          if (!start || !title) return;
          const srcLine = start.line + 1;
          const idx = viewIndex.get(srcLine);
          if (idx === undefined) return;
          const text = lines[srcLine - 1] || "";
          const chip = document.createElement("div");
          chip.className = "zed-codelens";
          chip.textContent = title;
          chip.title = "Show references";
          chip.dataset.line = String(srcLine);
          chip.dataset.pos = String(start.character);
          chip.style.top = (PAD_TOP + idx * LINE_HEIGHT + 1) + "px";
          chip.style.left = (12 + textWidth(text, charW) + 12) + "px";
          chip.addEventListener("mousedown", (ev) => { ev.preventDefault(); ev.stopPropagation(); });
          chip.addEventListener("click", (ev) => {
            ev.preventDefault();
            ev.stopPropagation();
            if (el._lspReferences) el._lspReferences({ line: srcLine, col: start.character });
          });
          layer.appendChild(chip);
        });
      }
      el._renderCodeLenses = renderCodeLenses;

      // Group parameter hints by call and show them after the line as
      // "callee(name, name)". This keeps the text/textarea layers aligned.
      function renderInlayHints() {
        const layer = ensureFoldLayer();
        layer.querySelectorAll(".zed-inlay-hint").forEach((c) => c.remove());
        if (!el._inlayHints || !el._inlayHints.length) return;
        const lines = sourceLines();
        const byLine = new Map();
        el._inlayHints.forEach((hint) => {
          const pos = hint && hint.position;
          if (!pos) return;
          const srcLine = pos.line + 1;
          const list = byLine.get(srcLine);
          if (list) list.push(hint);
          else byLine.set(srcLine, [hint]);
        });
        const viewIndex = new Map();
        el._viewItems.forEach((item, idx) => {
          if (!item.foldStart) viewIndex.set(item.line, idx);
        });
        const charW = charWidth();
        byLine.forEach((list, srcLine) => {
          const idx = viewIndex.get(srcLine);
          if (idx === undefined) return;
          const text = lines[srcLine - 1] || "";
          const groups = new Map();
          list.forEach((hint) => {
            const col = hint.position.character;
            const paren = text.lastIndexOf("(", Math.max(0, col - 1));
            let callee = "";
            if (paren > 0) {
              const m = /([A-Za-z_$][\w$]*)\s*$/.exec(text.slice(0, paren));
              if (m) callee = m[1];
            }
            const label = lspHintLabel(hint).replace(/:$/, "");
            if (!label) return;
            const key = paren + ":" + callee;
            const group = groups.get(key);
            if (group) group.labels.push(label);
            else groups.set(key, { callee, labels: [label] });
          });
          if (!groups.size) return;
          const parts = [];
          groups.forEach((group) => {
            const labels = group.labels.join(", ");
            parts.push(group.callee ? group.callee + "(" + labels + ")" : labels);
          });
          if (!parts.length) return;
          const chip = document.createElement("div");
          chip.className = "zed-inlay-hint";
          chip.textContent = "ⓘ " + parts.join("  ·  ");
          chip.title = "Parameter names from the declaration";
          chip.dataset.line = String(srcLine);
          let left = 12 + textWidth(text, charW) + 12;
          const lens = layer.querySelector('.zed-codelens[data-line="' + srcLine + '"]');
          if (lens) left = Math.max(left, lens.offsetLeft + lens.offsetWidth + 8);
          chip.style.top = (PAD_TOP + idx * LINE_HEIGHT + 1) + "px";
          chip.style.left = left + "px";
          layer.appendChild(chip);
        });
      }
      el._renderInlayHints = renderInlayHints;

      function rebuildView(preserveCaret) {
        const lines = sourceLines();
        let caretLine = 1, caretCol = 0;
        if (preserveCaret) {
          const pos = viewOffsetToSourcePos(ta.selectionStart);
          caretLine = pos.line;
          caretCol = pos.col;
        }
        const items = buildViewItemsFrom(el._fullText, el._foldable, el._foldStarts);
        el._viewItems = items;
        const viewLines = items.map((it) => lines[it.line - 1]);
        ta.value = viewLines.join("\n");
        el._lastViewText = ta.value;
        renderHighlight(ta.value);
        if (preserveCaret) {
          let off = 0;
          for (let idx = 0; idx < items.length; idx++) {
            if (items[idx].line === caretLine) {
              const lineText = viewLines[idx] || "";
              ta.selectionStart = ta.selectionEnd = off + Math.min(caretCol, lineText.length);
              break;
            }
            off += (viewLines[idx] || "").length + 1;
          }
        }
        renderFoldChips();
        syncEditorSize();
        syncGutter();
        syncBlame();
        syncStatus();
      }
      el._rebuildView = rebuildView;

      function syncFoldButton() {
        const btn = el._tabsBar.querySelector(".zed-fold-btn");
        if (!btn) return;
        btn.textContent = el._foldStarts.size ? "Unfold" : "Fold";
        btn.classList.toggle("active", el._foldStarts.size > 0);
      }

      function unfoldAll(preserveCaret) {
        if (!el._foldStarts.size) return;
        el._foldStarts.clear();
        rebuildView(preserveCaret);
        syncFoldButton();
        saveFoldsNow();
      }
      el._unfoldAll = unfoldAll;

      function unfoldOne(start) {
        if (!el._foldStarts.delete(start)) return false;
        rebuildView(true);
        syncFoldButton();
        saveFoldsNow();
        return true;
      }

      function toggleFold(line) {
        if (el._foldStarts.has(line)) el._foldStarts.delete(line);
        else if (el._foldable.has(line)) el._foldStarts.add(line);
        rebuildView(true);
        syncFoldButton();
        saveFoldsNow();
      }
      el._toggleFold = toggleFold;

      function foldAll() {
        el._foldStarts.clear();
        const starts = Array.from(el._foldable.keys()).sort((a, b) => a - b);
        let lastEnd = 0;
        starts.forEach((start) => {
          if (start > lastEnd) {
            el._foldStarts.add(start);
            lastEnd = el._foldable.get(start).end;
          }
        });
        if (el._foldStarts.size) rebuildView(true);
        syncFoldButton();
        saveFoldsNow();
      }
      el._foldAll = foldAll;

      function toggleFoldAll() {
        if (el._foldStarts.size) unfoldAll(true);
        else foldAll();
      }
      el._toggleFoldAll = toggleFoldAll;

      function foldAtCursor() {
        const line = caretSourceLine();
        let best = 0;
        el._foldable.forEach((info, start) => {
          if (start <= line && info.end >= line && start > best) best = start;
        });
        if (!best || el._foldStarts.has(best)) return;
        el._foldStarts.add(best);
        rebuildView(true);
        syncFoldButton();
        saveFoldsNow();
      }
      el._foldAtCursor = foldAtCursor;

      function unfoldAtCursor() {
        const line = caretSourceLine();
        if (el._foldStarts.has(line)) { unfoldOne(line); return; }
        let target = 0;
        el._foldStarts.forEach((start) => {
          const info = el._foldable.get(start);
          if (info && line >= start && line <= info.end && (!target || start < target)) target = start;
        });
        if (target) unfoldOne(target);
      }
      el._unfoldAtCursor = unfoldAtCursor;

      // Absorb an edit made while a block is collapsed: diff the view text,
      // splice the edit into the source text, and re-anchor the surviving
      // folds. Hidden lines are carried over from the old source, never lost.
      function mergeViewEdit() {
        const oldView = el._lastViewText;
        const newView = ta.value;
        if (oldView === newView) return true;
        const oldLen = oldView.length;
        const newLen = newView.length;
        let cp = 0;
        const maxCp = Math.min(oldLen, newLen);
        while (cp < maxCp && oldView[cp] === newView[cp]) cp++;
        let cs = 0;
        const maxCs = Math.min(oldLen - cp, newLen - cp);
        while (cs < maxCs && oldView[oldLen - 1 - cs] === newView[newLen - 1 - cs]) cs++;
        const srcStart = viewOffsetToSourceOffset(cp);
        const srcEnd = viewOffsetToSourceOffset(oldLen - cs);
        if (srcStart == null || srcEnd == null || srcEnd < srcStart) return false;
        const inserted = newView.slice(cp, newLen - cs);
        const removed = oldView.slice(cp, oldLen - cs);
        const oldFull = el._fullText;
        const startLine = oldFull.slice(0, srcStart).split("\n").length;
        const deltaLines = (inserted.match(/\n/g) || []).length - (removed.match(/\n/g) || []).length;
        const newFull = oldFull.slice(0, srcStart) + inserted + oldFull.slice(srcEnd);
        const foldable = computeFoldable(newFull);
        const nextStarts = new Set();
        el._foldStarts.forEach((start) => {
          const cand = start > startLine ? start + deltaLines : start;
          const info = foldable.get(cand);
          if (cand > 0 && info && info.end > cand) nextStarts.add(cand);
        });
        el._fullText = newFull;
        el._foldable = foldable;
        el._foldStarts = nextStarts;
        el._viewItems = buildViewItemsFrom(newFull, foldable, nextStarts);
        el._lastViewText = newView;
        if (viewTextFrom(newFull, el._viewItems) !== newView) {
          // A fold was invalidated or a freshly typed line became collapsible;
          // a full re-render is the only way to keep view and source in sync.
          rebuildView(true);
        } else {
          renderHighlight(newView);
          renderFoldChips();
          syncEditorSize();
          syncGutter();
          syncBlame();
          syncStatus();
          revealCaret();
          scheduleSaveFolds();
        }
        return true;
      }

      function selectionTouchesFold() {
        if (!el._foldStarts.size) return false;
        const s = ta.selectionStart, e = ta.selectionEnd;
        if (s === e) return false;
        const view = ta.value;
        const sLine = view.slice(0, s).split("\n").length - 1;
        const eLine = view.slice(0, e).split("\n").length - 1;
        for (let i = sLine; i <= eLine && i < el._viewItems.length; i++) {
          if (el._viewItems[i] && el._viewItems[i].foldStart) return true;
        }
        return false;
      }

      function unfoldForSelection() {
        if (!selectionTouchesFold()) return false;
        const s = ta.selectionStart, e = ta.selectionEnd;
        const view = ta.value;
        const sLine = view.slice(0, s).split("\n").length - 1;
        const eLine = view.slice(0, e).split("\n").length - 1;
        const srcStart = viewOffsetToSourceOffset(s);
        const srcEnd = viewOffsetToSourceOffset(e);
        let changed = false;
        for (let i = sLine; i <= eLine && i < el._viewItems.length; i++) {
          const item = el._viewItems[i];
          if (item && item.foldStart && el._foldStarts.delete(item.foldStart)) changed = true;
        }
        if (!changed) return false;
        // After unfolding, the view equals the full source text, so the source
        // offsets can be reused directly as textarea selection offsets.
        rebuildView(false);
        syncFoldButton();
        saveFoldsNow();
        ta.selectionStart = srcStart;
        ta.selectionEnd = srcEnd;
        return true;
      }

      // Enter/Delete/Backspace on the boundary of a collapsed block would
      // splice hidden lines; unfold just that block and let the edit proceed.
      function caretFoldBoundary(kind) {
        if (!el._foldStarts.size) return 0;
        if (ta.selectionStart !== ta.selectionEnd) return 0;
        const view = ta.value;
        const before = view.slice(0, ta.selectionStart);
        const viewIdx = before.split("\n").length - 1;
        const col = before.length - (before.lastIndexOf("\n") + 1);
        const lines = view.split("\n");
        const item = el._viewItems[viewIdx];
        const lineText = lines[viewIdx] || "";
        if ((kind === "enter" || kind === "delete") && item && item.foldStart && col === lineText.length) {
          return item.foldStart;
        }
        if (kind === "delete" && !item.foldStart && col === lineText.length) {
          const next = el._viewItems[viewIdx + 1];
          if (next && next.foldStart) return next.foldStart;
        }
        if (kind === "backspace" && viewIdx > 0 && col === 0) {
          const prev = el._viewItems[viewIdx - 1];
          if (prev && prev.foldStart) return prev.foldStart;
        }
        return 0;
      }

      function revealSourceLine(srcLine, context) {
        let guard = 0;
        for (;;) {
          const hit = sourceLineToViewLine(srcLine);
          if (!hit.folded || !el._foldStarts.has(hit.foldStart) || guard++ > 8) break;
          el._foldStarts.delete(hit.foldStart);
        }
        if (guard) {
          rebuildView(false);
          syncFoldButton();
          saveFoldsNow();
        }
        const viewLine = sourceLineToViewLine(srcLine).viewLine;
        body.scrollTop = Math.max(0, (viewLine - context) * LINE_HEIGHT);
      }
      el._revealSourceLine = revealSourceLine;


      function syncGutter() {
        const diagsByLine = {};
        (el._diagnostics || []).forEach((d) => {
          const start = d.range && d.range.start ? d.range.start.line + 1 : 0;
          if (!start) return;
          (diagsByLine[start] = diagsByLine[start] || []).push(d);
        });
        const worstDiag = (list) => {
          if (!list || !list.length) return null;
          let best = list[0];
          list.forEach((d) => { if ((d.severity || 4) < (best.severity || 4)) best = d; });
          return best;
        };
        const diagFor = (item) => {
          if (!item.foldStart) return worstDiag(diagsByLine[item.line]);
          let found = null;
          for (let ln = item.foldStart; ln <= item.foldEnd; ln++) {
            const candidate = worstDiag(diagsByLine[ln]);
            if (candidate && (!found || (candidate.severity || 4) < (found.severity || 4))) found = candidate;
          }
          return found;
        };
        let html = "";
        el._viewItems.forEach((item) => {
          const i = item.line;
          const mark = el._marks[i];
          const cls = mark === "A" ? " gutter-add" : mark === "M" ? " gutter-mod" : mark === "D" ? " gutter-del" : "";
          let hasBp = !!el._breakpoints[i];
          let bpFlags = el._bpInfo[i] || "";
          if (!hasBp && item.foldStart) {
            for (let ln = item.foldStart; ln <= item.foldEnd; ln++) {
              if (el._breakpoints[ln]) { hasBp = true; bpFlags = el._bpInfo[ln] || ""; break; }
            }
          }
          let bp = hasBp ? " gutter-bp" : "";
          if (hasBp) {
            if (bpFlags.indexOf("D") !== -1) bp += " gutter-bp-disabled";
            if (bpFlags.indexOf("U") !== -1) bp += " gutter-bp-unverified";
            if (bpFlags.indexOf("L") !== -1) bp += " gutter-bp-log";
          }
          const isCur = item.foldStart
            ? el._debugline >= item.foldStart && el._debugline <= item.foldEnd
            : i === el._debugline;
          const cur = isCur ? " gutter-curline" : "";
          const diag = diagFor(item);
          const dcls = !diag ? "" : diag.severity === 1 ? " gutter-diag-error"
            : diag.severity === 2 ? " gutter-diag-warn" : " gutter-diag-info";
          const title = diag ? ' title="' + escapeHtml(diag.message || "") + '"' : "";
          const fixLine = diag && diag.range && diag.range.start ? diag.range.start.line + 1 : i;
          const fix = diag ? '<span class="gutter-fix" data-fix="' + fixLine + '" title="Quick fix (Ctrl+.)">+</span>' : "";
          const foldEnd = item.foldStart ? item.foldEnd : (el._foldable.get(i) ? el._foldable.get(i).end : 0);
          const folded = !!item.foldStart;
          const icon = foldEnd ? (folded ? "▾" : "▸") : "";
          const iconCls = foldEnd ? " active" : "";
          const iconTitle = foldEnd ? (folded ? "Unfold " : "Fold ") + (foldEnd - i) + " lines" : "";
          html += '<div class="gutter-line' + cls + bp + cur + dcls + '" data-line="' + i + '"' + title + ">" +
            '<span class="gutter-fold-icon' + iconCls + '"' + (foldEnd ? ' data-fold="' + i + '" title="' + iconTitle + '"' : "") + ">" + icon + "</span>" +
            '<span class="gutter-num">' + i + "</span>" + fix + "</div>";
        });
        gutter.innerHTML = html;
        if (el._renderInlineChips) el._renderInlineChips();
        if (el._renderDebugTip) el._renderDebugTip();
      }
      el._syncGutter = syncGutter;

      const LINE_HEIGHT = 20;
      const PAD_TOP = 10;

      // Grow the textarea to the full document so .zed-body stays the only
      // scroll container. Otherwise wheel scrolling moves the code but leaves
      // the gutter (and its breakpoint dots) behind.
      function syncEditorSize() {
        const height = Math.max(hl.offsetHeight, body.clientHeight);
        const width = Math.max(hl.scrollWidth, body.clientWidth);
        if (ta.style.height !== height + "px") ta.style.height = height + "px";
        if (ta.style.width !== width + "px") ta.style.width = width + "px";
        if (ta.scrollTop) ta.scrollTop = 0;
        if (ta.scrollLeft) ta.scrollLeft = 0;
      }
      el._syncEditorSize = syncEditorSize;

      // Keep the caret visible in the body-based scroll model.
      function revealCaret() {
        if (document.activeElement !== ta) return;
        const before = ta.value.substring(0, ta.selectionStart);
        const viewLine = before.split("\n").length;
        const top = PAD_TOP + (viewLine - 1) * LINE_HEIGHT;
        const bottom = top + LINE_HEIGHT;
        if (top < body.scrollTop) body.scrollTop = Math.max(0, top - LINE_HEIGHT);
        else if (bottom > body.scrollTop + body.clientHeight) {
          body.scrollTop = bottom - body.clientHeight + LINE_HEIGHT;
        }
      }

      function hasDiagnosticAt(line) {
        return (el._diagnostics || []).some((diagnostic) => {
          const range = diagnostic.range;
          if (!range || !range.start || !range.end) return false;
          return line >= range.start.line + 1 && line <= range.end.line + 1;
        });
      }

      function sourceLineAt(event) {
        const rect = ta.getBoundingClientRect();
        const index = Math.max(0, Math.floor((event.clientY - rect.top - PAD_TOP) / LINE_HEIGHT));
        const item = el._viewItems[Math.min(index, el._viewItems.length - 1)];
        return item ? item.line : 1;
      }

      function contextQuickFix(event) {
        const line = sourceLineAt(event);
        if (!hasDiagnosticAt(line)) return;
        event.preventDefault();
        event.stopPropagation();
        hideMenu();
        requestCodeActions({ line: line - 1, character: 0 });
      }

      ta.addEventListener("contextmenu", contextQuickFix);
      document.addEventListener("pointerdown", (e) => {
        if (el._actions.classList.contains("open") && !el._actions.contains(e.target)) {
          hideCodeActions();
        }
      });
      gutter.addEventListener("contextmenu", (e) => {
        const lineEl = e.target.closest(".gutter-line");
        if (!lineEl) return;
        const line = parseInt(lineEl.getAttribute("data-line"), 10);
        if (!line) return;
        if (hasDiagnosticAt(line)) {
          e.preventDefault();
          e.stopPropagation();
          hideMenu();
          requestCodeActions({ line: line - 1, character: 0 });
          return;
        }
        e.preventDefault();
        e.stopPropagation();
        hideMenu();
        showEditorContextMenu(e.clientX, e.clientY, [
          { label: "Toggle breakpoint", run: () => {
              el._breakpoints[line] = !el._breakpoints[line];
              if (!el._breakpoints[line]) delete el._bpInfo[line];
              syncGutter();
              send("ACTION id=" + w.id + " widget=" + wid + " op=breakpoint value=" + line);
            } },
          { label: "Run to cursor", run: () => {
              send("ACTION id=" + w.id + " widget=" + wid + " op=runtocursor value=" + line);
            } },
        ]);
      });

      // Fold icon click collapses/expands; clicking the line number still toggles a breakpoint.
      gutter.addEventListener("click", (e) => {
        const fixEl = e.target.closest(".gutter-fix");
        if (fixEl) {
          e.preventDefault();
          const line = parseInt(fixEl.getAttribute("data-fix"), 10);
          if (line) requestCodeActions({ line: line - 1, character: 0 });
          return;
        }
        const foldEl = e.target.closest(".gutter-fold-icon");
        if (foldEl && foldEl.getAttribute("data-fold")) {
          toggleFold(parseInt(foldEl.getAttribute("data-fold"), 10));
          return;
        }
        const lineEl = e.target.closest(".gutter-line");
        if (!lineEl) return;
        const line = parseInt(lineEl.getAttribute("data-line"), 10);
        if (!line) return;
        // optimistic toggle so the dot appears instantly; server echoes authoritative state
        el._breakpoints[line] = !el._breakpoints[line];
        if (!el._breakpoints[line]) delete el._bpInfo[line];
        syncGutter();
        send("ACTION id=" + w.id + " widget=" + wid + " op=breakpoint value=" + line);
      });

      function syncStatus() {
        const val = ta.value.substring(0, ta.selectionStart);
        const viewLine = val.split("\n").length;
        const col = val.length - val.lastIndexOf("\n");
        const item = el._viewItems[viewLine - 1];
        const line = item ? item.line : viewLine;
        const foldNote = el._foldStarts.size ? "  ·  " + el._foldStarts.size + " folded" : "";
        const shownPath = el._path && el._path.startsWith("@external:")
          ? el._path.slice("@external:".length) : (el._path || "");
        const roNote = el._readonly ? "  ·  read-only" : "";
        el._statusLeft.textContent = (el._lang || "text") + (shownPath ? "  ·  " + shownPath : "") + foldNote + roNote;
        if (el._lang === "java") {
          const chip = document.createElement("span");
          chip.className = "zed-lsp-chip";
          chip.textContent = lspReady ? "LSP" : (lspDisabled ? "LSP off" : "LSP…");
          const version = lspInfo && lspInfo.version ? " " + lspInfo.version : "";
          chip.title = (lspInfo ? lspInfo.name + version : "mini-lsp") + " — click to restart";
          chip.addEventListener("click", (ev) => {
            ev.stopPropagation();
            lspRestart();
            chip.textContent = "LSP…";
          });
          el._statusLeft.appendChild(chip);
        }
        const counts = lspDiagCounts(el);
        let right = "Ln " + line + ", Col " + col;
        if (counts.errors) right += "  ·  " + counts.errors + " error" + (counts.errors === 1 ? "" : "s");
        if (counts.warnings) right += "  ·  " + counts.warnings + " warning" + (counts.warnings === 1 ? "" : "s");
        el._statusRight.textContent = right;
      }
      el._syncStatus = syncStatus;
      function syncScroll() {
        gutter.scrollTop = body.scrollTop;
        if (el._blameCol) el._blameCol.scrollTop = body.scrollTop;
      }
      el._syncScroll = syncScroll;
      function emitChange() {
        // While blocks are collapsed the textarea only holds the visible view,
        // so the edit has to be spliced back into the full source text. Without
        // folds this is the plain one-to-one case.
        if (el._foldStarts.size) {
          if (!mergeViewEdit()) {
            el._fullText = ta.value;
            el._foldStarts.clear();
            el._foldable = computeFoldable(el._fullText);
            el._viewItems = el._fullText.split("\n").map((_, idx) => ({ line: idx + 1 }));
            el._lastViewText = ta.value;
            renderHighlight(ta.value);
            syncEditorSize();
            syncGutter();
            syncBlame();
            syncStatus();
            revealCaret();
          }
        } else {
          el._fullText = ta.value;
          el._foldable = computeFoldable(el._fullText);
          el._viewItems = el._fullText.split("\n").map((_, idx) => ({ line: idx + 1 }));
          el._lastViewText = ta.value;
          renderHighlight(ta.value);
          renderFoldChips();
          syncEditorSize();
          syncGutter();
          syncBlame();
          syncStatus();
          revealCaret();
        }
        if (el._path) {
          lspTrackDoc(el, el._path, el._fullText);
        }
        send("ACTION id=" + w.id + " widget=" + wid + " op=change value=" + encodeURIComponent(el._fullText));
      }
      el._emitChange = emitChange;

      function toggleBlame() {
        el._blameOn = !el._blameOn;
        if (!el._blameOn) el._blameLines = {};
        syncBlame();
        send("ACTION id=" + w.id + " widget=" + wid + " op=blame value=" + (el._blameOn ? "1" : "0"));
      }
      el._toggleBlame = toggleBlame;

      function formatCurrent() {
        if (lspReady && el._lspUri && el._lang === "java") {
          lspRequest("textDocument/formatting", {
            textDocument: { uri: el._lspUri },
            options: { tabSize: 4, insertSpaces: true },
          }, (result) => {
            const edits = Array.isArray(result) ? result : [];
            if (!edits.length) return;
            const original = ta.value;
            const caret = ta.selectionStart;
            let delta = 0;
            edits.forEach((edit) => {
              if (!edit || !edit.range || !edit.range.start) return;
              const start = offsetAt(original, edit.range.start);
              if (start >= caret) return;
              delta += (edit.newText || "").length -
                (offsetAt(original, edit.range.end) - start);
            });
            if (el._foldStarts.size) unfoldAll(false);
            applyTextEdits(el, edits);
            const pos = Math.max(0, Math.min(ta.value.length, caret + delta));
            ta.selectionStart = ta.selectionEnd = pos;
            revealCaret();
          });
          return;
        }
        if (el._foldStarts.size) unfoldAll(false);
        const formatted = formatCode(ta.value, el._lang);
        if (formatted === ta.value) return;
        ta.value = formatted;
        ta.selectionStart = ta.selectionEnd = 0;
        emitChange();
      }
      el._format = formatCurrent;

      function hideCompletion() {
        el._complete.classList.remove("open");
        el._complete.innerHTML = "";
        el._completeItems = [];
        el._completeIndex = 0;
      }
      el._hideCompletion = hideCompletion;

      function hideNav() {
        el._nav.classList.remove("open");
        el._nav.innerHTML = "";
        el._navItems = [];
        el._navIndex = 0;
      }
      el._hideNav = hideNav;

      function showNav(title, items) {
        el._navItems = items || [];
        el._navIndex = 0;
        el._nav.innerHTML = "";
        const head = document.createElement("div");
        head.className = "zed-nav-title";
        head.textContent = title || "";
        el._nav.appendChild(head);
        el._navItems.forEach((item, i) => {
          const row = document.createElement("div");
          row.className = "zed-nav-row" + (i === 0 ? " active" : "");
          row.textContent = item.label + (item.detail ? "  " + item.detail : "");
          row.addEventListener("mousedown", (ev) => {
            ev.preventDefault();
            hideNav();
            if (item.run) item.run();
          });
          el._nav.appendChild(row);
        });
        el._nav.classList.add("open");
        return el._nav;
      }
      el._showNav = showNav;

      function hideSignature() {
        el._sig.classList.remove("open");
        el._sig.textContent = "";
      }
      el._hideSignature = hideSignature;

      function showSignature(help) {
        const sigs = (help && help.signatures) || [];
        if (!sigs.length) { hideSignature(); return; }
        const active = Math.min(Math.max(help.activeSignature || 0, 0), sigs.length - 1);
        const info = sigs[active];
        const params = info.parameters || [];
        const activeParam = help.activeParameter || 0;
        el._sig.textContent = info.label || "";
        // Highlight the active parameter inside the label when possible.
        if (params[activeParam] && info.label) {
          const p = params[activeParam].label;
          const idx = info.label.indexOf(p);
          if (idx >= 0 && p) {
            const before = info.label.slice(0, idx);
            const after = info.label.slice(idx + p.length);
            el._sig.innerHTML = escapeHtml(before) + '<span class="active">' + escapeHtml(p) + "</span>" + escapeHtml(after);
          }
        }
        const pos = viewOffsetToSourcePos(ta.selectionStart);
        const idx = el._viewItems.findIndex((it) => it.line === pos.line);
        const charW = charWidth();
        const maxLeft = Math.max(0, el.clientWidth - 280);
        el._sig.style.left = Math.min(maxLeft, 12 + pos.col * charW) + "px";
        el._sig.style.top = Math.max(0, 32 + (idx < 0 ? 0 : idx) * LINE_HEIGHT + 22 - body.scrollTop) + "px";
        el._sig.classList.add("open");
      }
      el._showSignature = showSignature;

      function completionPosition() {
        const pos = viewOffsetToSourcePos(ta.selectionStart);
        return { line: pos.line - 1, character: pos.col };
      }

      function completionContext() {
        const before = ta.value.substring(0, ta.selectionStart);
        const dot = Math.max(before.lastIndexOf("."), before.lastIndexOf(":"));
        if (dot < 0) return false;
        return /^[A-Za-z0-9_$]*$/.test(before.slice(dot + 1));
      }

      // Inside an import declaration the server offers packages and types.
      function importContext() {
        const before = ta.value.substring(0, ta.selectionStart);
        const lineStart = before.lastIndexOf("\n") + 1;
        const line = before.slice(lineStart);
        const trimmed = line.replace(/^\s+/, "");
        if (!trimmed.startsWith("import")) return false;
        let rest = trimmed.slice("import".length);
        if (rest && !/^\s/.test(rest)) return false;
        rest = rest.replace(/^\s+/, "");
        if (/^static\s/.test(rest)) rest = rest.replace(/^static\s+/, "");
        if (!/^[A-Za-z0-9_$.*]*$/.test(rest)) return false;
        return rest.length >= 2;
      }

      function showCompletion(items) {
        el._completeItems = items.slice(0, 120);
        el._completeIndex = 0;
        el._complete.innerHTML = "";
        el._completeItems.forEach((item, i) => {
          const row = document.createElement("div");
          row.className = "zed-complete-item" + (i === 0 ? " active" : "");
          const label = item.label || item.insertText || "";
          const detail = item.detail ? '<span class="zed-complete-detail">' + escapeHtml(item.detail) + "</span>" : "";
          row.innerHTML = escapeHtml(label) + detail;
          row.addEventListener("mousedown", (ev) => {
            ev.preventDefault();
            applyCompletion(item);
          });
          el._complete.appendChild(row);
        });
        const before = ta.value.substring(0, ta.selectionStart);
        const line = before.split("\n").length;
        const col = before.length - before.lastIndexOf("\n");
        const left = Math.max(0, Math.min(60 + (col - 1) * 7.8, el.clientWidth - 260));
        const body = el.querySelector(".zed-body");
        const top = Math.max(0, Math.min(10 + line * 20 - body.scrollTop, el.clientHeight - 150));
        el._complete.style.left = left + "px";
        el._complete.style.top = top + "px";
        el._complete.classList.add("open");
      }

      function moveCompletion(delta) {
        if (!el._completeItems.length) return;
        el._completeIndex = (el._completeIndex + delta + el._completeItems.length) % el._completeItems.length;
        Array.from(el._complete.children).forEach((row, i) => {
          row.classList.toggle("active", i === el._completeIndex);
        });
      }

      function applyCompletion(item) {
        if (!item) return;
        let text = item.insertText || item.label || "";
        let range = null;
        if (item.textEdit) {
          if (item.textEdit.newText != null) text = item.textEdit.newText;
          if (item.textEdit.range) range = item.textEdit.range;
        }
        const start = ta.selectionStart;
        let prefixStart = start;
        let rangeEnd = start;
        if (range) {
          prefixStart = offsetAt(ta.value, range.start);
          rangeEnd = offsetAt(ta.value, range.end);
        } else {
          while (prefixStart > 0 && /[A-Za-z0-9_$]/.test(ta.value[prefixStart - 1])) prefixStart--;
        }
        const original = ta.value;
        const main = { start: prefixStart, end: rangeEnd, text: text };
        const additions = [];
        (item.additionalTextEdits || []).forEach((edit) => {
          if (!edit || !edit.range) return;
          additions.push({
            start: offsetAt(original, edit.range.start),
            end: offsetAt(original, edit.range.end),
            text: edit.newText || "",
          });
        });
        const replacements = additions.concat([main]).sort((a, b) => b.start - a.start);
        let updated = original;
        replacements.forEach((edit) => {
          updated = updated.slice(0, edit.start) + edit.text + updated.slice(edit.end);
        });
        // Caret goes right after the main insert; any extra edit that lands
        // before it (e.g. an auto-import at the top of the file) shifts it.
        let caret = prefixStart + text.length;
        additions.forEach((edit) => {
          if (edit.end <= prefixStart) caret += edit.text.length - (edit.end - edit.start);
        });
        ta.value = updated;
        ta.selectionStart = ta.selectionEnd = Math.max(0, Math.min(updated.length, caret));
        hideCompletion();
        emitChange();
      }

      function requestCompletion() {
        if (!lspReady || !el._lspUri) return;
        lspRequest("textDocument/completion", {
          textDocument: { uri: el._lspUri },
          position: completionPosition(),
        }, (result) => {
          if (!result) return;
          const items = Array.isArray(result) ? result : (result.items || []);
          if (items.length) showCompletion(items);
        });
      }
      el._requestCompletion = requestCompletion;

      function hideCodeActions() {
        el._actions.classList.remove("open");
        el._actions.innerHTML = "";
        el._actionItems = [];
        el._actionIndex = 0;
        el._actionAnchor = null;
      }

      function showCodeActions(actions) {
        el._actionItems = actions;
        el._actionIndex = 0;
        el._actions.innerHTML = "";
        let chosen = false;
        actions.forEach((action, i) => {
          const row = document.createElement("div");
          row.className = "zed-action-item" + (i === 0 ? " active" : "");
          row.textContent = action.title || "Quick fix";
          row.addEventListener("mouseenter", () => {
            el._actionIndex = i;
            Array.from(el._actions.children).forEach((candidate, index) => {
              candidate.classList.toggle("active", index === i);
            });
          });
          const choose = (ev) => {
            if (chosen) return;
            chosen = true;
            ev.preventDefault();
            ev.stopPropagation();
            applyCodeAction(action);
          };
          row.addEventListener("pointerdown", choose);
          row.addEventListener("mousedown", choose);
          row.addEventListener("click", choose);
          el._actions.appendChild(row);
        });
        const anchor = el._actionAnchor || completionPosition();
        const line = anchor.line + 1;
        const col = anchor.character + 1;
        const left = Math.max(0, Math.min(60 + (col - 1) * 7.8, el.clientWidth - 300));
        const body = el.querySelector(".zed-body");
        const top = Math.max(0, Math.min(10 + line * 20 - body.scrollTop, el.clientHeight - 150));
        el._actions.style.left = left + "px";
        el._actions.style.top = top + "px";
        el._actions.classList.add("open");
      }

      function moveCodeAction(delta) {
        if (!el._actionItems.length) return;
        el._actionIndex = (el._actionIndex + delta + el._actionItems.length) % el._actionItems.length;
        Array.from(el._actions.children).forEach((row, i) => {
          row.classList.toggle("active", i === el._actionIndex);
        });
      }

      function requestCodeActions(position) {
        if (!lspReady || !el._lspUri) return;
        hideCompletion();
        hideCodeActions();
        const pos = position || completionPosition();
        el._actionAnchor = pos;
        lspRequest("textDocument/codeAction", {
          textDocument: { uri: el._lspUri },
          range: { start: pos, end: pos },
          context: { diagnostics: el._diagnostics || [] },
        }, (result) => {
          const actions = (result || []).filter((a) => a && (a.edit || a.command));
          if (actions.length) showCodeActions(actions);
        });
      }
      el._requestCodeActions = requestCodeActions;

      function applyCodeAction(action) {
        hideCodeActions();
        if (!action || !action.edit) return;
        applyWorkspaceEdit(action.edit);
      }

      function vfsPathFor(uri) {
        if (!lspRoot) return "";
        try {
          let path = decodeURIComponent(uri.replace(/^file:\/\//, ""));
          const base = lspRoot.replace(/\/+$/, "");
          if (path.startsWith(base)) path = path.slice(base.length);
          return path.startsWith("/") ? path : "/" + path;
        } catch (e) {
          return "";
        }
      }

      function offsetAt(text, position) {
        let line = 0;
        let index = 0;
        while (line < position.line && index < text.length) {
          const next = text.indexOf("\n", index);
          if (next < 0) { index = text.length; break; }
          index = next + 1;
          line++;
        }
        return Math.min(text.length, index + position.character);
      }

      function applyTextEdits(target, edits) {
        if (!target || !target._ta) return;
        if (target._unfoldAll) target._unfoldAll(false);
        const original = target._ta.value;
        const replacements = (edits || []).map((edit) => ({
          start: offsetAt(original, edit.range.start),
          end: offsetAt(original, edit.range.end),
          text: edit.newText || "",
        })).sort((a, b) => b.start - a.start);
        let text = original;
        replacements.forEach((edit) => {
          text = text.slice(0, edit.start) + edit.text + text.slice(edit.end);
        });
        target._ta.value = text;
        if (target._emitChange) target._emitChange();
      }
      el._applyTextEdits = applyTextEdits;

      function applyWorkspaceEdit(edit) {
        const editsByUri = {};
        const created = [];
        const documentChanges = (edit && edit.documentChanges) || [];
        documentChanges.forEach((change) => {
          if (!change) return;
          if (change.kind === "create" && change.uri) {
            created.push(change.uri);
            return;
          }
          if (change.textDocument && change.textDocument.uri) {
            const uri = change.textDocument.uri;
            editsByUri[uri] = (editsByUri[uri] || []).concat(change.edits || []);
          }
        });
        const changes = (edit && edit.changes) || {};
        Object.keys(changes).forEach((uri) => {
          editsByUri[uri] = (editsByUri[uri] || []).concat(changes[uri] || []);
        });

        const tree = document.querySelector(".zed-filetree");
        const treeWid = tree && tree._wid;
        created.forEach((uri) => {
          const path = vfsPathFor(uri);
          if (!path || treeWid === null || treeWid === undefined) return;
          const slash = path.lastIndexOf("/");
          const parent = slash <= 0 ? "/" : path.slice(0, slash);
          const name = path.slice(slash + 1);
          send("ACTION id=" + w.id + " widget=" + treeWid + " op=createfile value=" +
            encodeURIComponent(parent + "\t" + name));
        });

        Object.keys(editsByUri).forEach((uri) => {
          const target = Array.from(document.querySelectorAll(".zed-editor"))
            .find((candidate) => candidate._lspUri === uri);
          if (target && target._ta) {
            applyTextEdits(target, editsByUri[uri]);
            return;
          }
          const path = vfsPathFor(uri);
          if (!path) return;
          el._pendingActionEdits[path] = editsByUri[uri] || [];
          send("ACTION id=" + w.id + " widget=" + wid + " op=open value=" + encodeURIComponent(path));
        });
      }

      ta.addEventListener("input", (e) => {
        if (el._readonly) return;
        emitChange();
        const data = e.data || "";
        if (data.endsWith(".") || data.endsWith(":")) {
          requestCompletion();
        } else if (importContext() && /^[A-Za-z0-9_$.]$/.test(data)) {
          requestCompletion();
        } else if (el._complete.classList.contains("open")) {
          if (completionContext() || importContext()) requestCompletion();
          else hideCompletion();
        }
        if (data.endsWith("(") || data.endsWith(",")) requestSignatureHelp();
        else if (data.endsWith(")") || data.endsWith(";")) hideSignature();
      });
      // Clicking inside the text lets the textarea place the caret natively,
      // even when blocks above are collapsed. No unfolding on focus/click.
      ta.addEventListener("focus", () => { syncStatus(); });
      body.addEventListener("scroll", () => { syncScroll(); storeEditorPos(el); }, { passive: true });
      ta.addEventListener("scroll", () => {
        // Safety net: if the browser still scrolls the textarea internally,
        // move that offset onto the body instead of letting the gutter drift.
        if (ta.scrollTop || ta.scrollLeft) {
          body.scrollTop += ta.scrollTop;
          body.scrollLeft += ta.scrollLeft;
          ta.scrollTop = 0; ta.scrollLeft = 0;
        }
        syncScroll();
      });
      ta.addEventListener("keyup", () => {
        storeEditorPos(el);
        syncStatus();
        revealCaret();
        lspHighlights(viewOffsetToSourcePos(ta.selectionStart));
      });
      ta.addEventListener("click", () => {
        storeEditorPos(el);
        syncStatus();
        revealCaret();
        lspHighlights(viewOffsetToSourcePos(ta.selectionStart));
      });
      ta.addEventListener("blur", clearOccurrences);

      // ---- LSP navigation: hover, definition, references, symbols, rename ----
      function lspPathFromUri(uri) {
        if (!uri) return "";
        try {
          let path = decodeURIComponent(uri.replace(/^file:\/\//, ""));
          if (/^\/[A-Za-z]:\//.test(path)) path = path.slice(1);
          return path;
        } catch (e) {
          return "";
        }
      }

      function lspReveal(uri, range) {
        const path = lspPathFromUri(uri);
        if (!path) return false;
        const line = range && range.start ? range.start.line + 1 : 0;
        send("ACTION id=" + w.id + " widget=" + wid + " op=revealfile value=" +
          encodeURIComponent(path + "\t" + line));
        return true;
      }

      function pickLocation(result) {
        if (!result) return null;
        const list = Array.isArray(result) ? result : [result];
        for (const entry of list) {
          if (!entry) continue;
          if (entry.targetUri) {
            return { uri: entry.targetUri, range: entry.targetSelectionRange || entry.targetRange };
          }
          if (entry.uri) return { uri: entry.uri, range: entry.range };
        }
        return null;
      }

      function lspHover(spos, token) {
        if (!lspReady || !el._lspUri) return;
        lspRequest("textDocument/hover", {
          textDocument: { uri: el._lspUri },
          position: { line: spos.line - 1, character: spos.col },
        }, (result) => {
          if (token !== el._hoverToken) return;
          if (!result || !result.contents) return;
          let contents = result.contents;
          let text = "";
          if (typeof contents === "string") text = contents;
          else if (Array.isArray(contents)) text = contents.map((c) => (typeof c === "string" ? c : c.value || "")).join("\n");
          else text = contents.value || "";
          text = text.replace(/```[a-zA-Z]*\n?/g, "").replace(/```/g, "").trim();
          if (!text) return;
          showLspHover(text, spos, result.range);
        });
      }

      function showLspHover(text, spos, range) {
        const layer = ensureFoldLayer();
        layer.querySelectorAll(".zed-lsp-hover").forEach((c) => c.remove());
        let idx = -1;
        for (let i = 0; i < el._viewItems.length; i++) {
          if (el._viewItems[i].line === spos.line) { idx = i; break; }
        }
        if (idx < 0) return;
        const charW = charWidth();
        const chip = document.createElement("div");
        chip.className = "zed-debugtip zed-lsp-hover";
        chip.textContent = text.replace(/\s*\n\s*/g, "  ");
        const maxLeft = Math.max(0, body.clientWidth - 320);
        chip.style.left = Math.min(maxLeft, 12 + (range ? range.start.character : spos.col) * charW) + "px";
        chip.style.top = (PAD_TOP + (idx + 1) * LINE_HEIGHT + 2) + "px";
        layer.appendChild(chip);
        if (el._lspHoverTimer) clearTimeout(el._lspHoverTimer);
        el._lspHoverTimer = setTimeout(() => {
          el._lspHoverTimer = 0;
          layer.querySelectorAll(".zed-lsp-hover").forEach((c) => c.remove());
        }, 6000);
      }

      function lspDefinition(spos) {
        const lineText = sourceLines()[spos.line - 1] || "";
        const word = wordAt(lineText, spos.col);
        if (!lspReady || !el._lspUri) { sendDefinition(word, spos); return; }
        // mini-lsp may be unavailable for the file (or slow to answer). Always
        // fall back to the server-side ClassSource resolver so Ctrl+Click/F12
        // never silently does nothing.
        let done = false;
        const fallback = setTimeout(() => {
          if (done) return;
          done = true;
          sendDefinition(word, spos);
        }, 700);
        lspRequest("textDocument/definition", {
          textDocument: { uri: el._lspUri },
          position: { line: spos.line - 1, character: spos.col },
        }, (result) => {
          if (done) return;
          done = true;
          clearTimeout(fallback);
          const loc = pickLocation(result);
          if (!loc || !lspReveal(loc.uri, loc.range)) sendDefinition(word, spos);
        });
      }

      function lspImplementation(spos) {
        if (!lspReady || !el._lspUri) return;
        lspRequest("textDocument/implementation", {
          textDocument: { uri: el._lspUri },
          position: { line: spos.line - 1, character: spos.col },
        }, (result) => {
          const list = Array.isArray(result) ? result : (result ? [result] : []);
          const locs = list.map((entry) => {
            if (!entry) return null;
            if (entry.targetUri) return { uri: entry.targetUri, range: entry.targetSelectionRange || entry.targetRange };
            if (entry.uri) return { uri: entry.uri, range: entry.range };
            return null;
          }).filter(Boolean);
          if (!locs.length) { showNav("Implementations", [{ label: "No implementations found" }]); return; }
          if (locs.length === 1) { lspReveal(locs[0].uri, locs[0].range); return; }
          showNav("Implementations (" + locs.length + ")", locs.map((loc) => {
            const path = lspPathFromUri(loc.uri);
            const line = loc.range && loc.range.start ? loc.range.start.line + 1 : 0;
            const name = path.slice(path.lastIndexOf("/") + 1);
            return { label: name + ":" + line, detail: path, run: () => lspReveal(loc.uri, loc.range) };
          }));
        });
      }

      function lspReferences(spos) {
        if (!lspReady || !el._lspUri) return;
        lspRequest("textDocument/references", {
          textDocument: { uri: el._lspUri },
          position: { line: spos.line - 1, character: spos.col },
          context: { includeDeclaration: true },
        }, (result) => {
          const list = Array.isArray(result) ? result : [];
          if (!list.length) { showNav("References", [{ label: "No references found" }]); return; }
          showNav("References (" + list.length + ")", list.map((loc) => {
            const path = lspPathFromUri(loc.uri);
            const line = loc.range && loc.range.start ? loc.range.start.line + 1 : 0;
            const name = path.slice(path.lastIndexOf("/") + 1);
            return {
              label: name + ":" + line,
              detail: path,
              run: () => lspReveal(loc.uri, loc.range),
            };
          }));
        });
      }

      function clearOccurrences() {
        el._occToken = (el._occToken || 0) + 1;
        if (!el._foldLayer) return;
        el._foldLayer.querySelectorAll(".zed-occ").forEach((c) => c.remove());
      }
      el._clearOccurrences = clearOccurrences;

      // VS Code-style occurrence highlights: every read/write of the symbol
      // under the caret in the current file.
      function lspHighlights(spos) {
        if (!lspReady || !el._lspUri) { clearOccurrences(); return; }
        if (el._occTimer) clearTimeout(el._occTimer);
        const token = (el._occToken = (el._occToken || 0) + 1);
        el._occTimer = setTimeout(() => {
          el._occTimer = 0;
          lspRequest("textDocument/documentHighlight", {
            textDocument: { uri: el._lspUri },
            position: { line: spos.line - 1, character: spos.col },
          }, (result) => {
            if (token !== el._occToken) return;
            renderOccurrences(Array.isArray(result) ? result : []);
          });
        }, 120);
      }

      function renderOccurrences(list) {
        const layer = ensureFoldLayer();
        layer.querySelectorAll(".zed-occ").forEach((c) => c.remove());
        if (!list.length) return;
        const charW = charWidth();
        const lines = sourceLines();
        const viewIndex = new Map();
        el._viewItems.forEach((item, idx) => viewIndex.set(item.line, idx));
        list.forEach((hl) => {
          const range = hl && hl.range;
          if (!range || !range.start) return;
          for (let line = range.start.line; line <= range.end.line; line++) {
            const idx = viewIndex.get(line + 1);
            if (idx === undefined) continue;
            const text = lines[line] || "";
            const from = line === range.start.line ? range.start.character : 0;
            const to = line === range.end.line ? range.end.character : text.length;
            if (to <= from) continue;
            const div = document.createElement("div");
            div.className = "zed-occ" + (hl.kind === 3 ? " write" : "");
            div.style.top = (PAD_TOP + idx * LINE_HEIGHT + 2) + "px";
            div.style.left = (12 + textWidth(text.slice(0, from), charW)) + "px";
            div.style.width = Math.max(2, textWidth(text.slice(from, to), charW)) + "px";
            layer.appendChild(div);
          }
        });
      }

      function lspOrganizeImports() {
        if (!lspReady || !el._lspUri) return;
        lspRequest("textDocument/codeAction", {
          textDocument: { uri: el._lspUri },
          range: { start: { line: 0, character: 0 }, end: { line: 0, character: 0 } },
          context: { diagnostics: el._diagnostics || [], only: ["source.organizeImports"] },
        }, (result) => {
          const action = (result || []).find((a) => a && a.edit);
          if (!action) {
            showNav("Organize imports", [{ label: "Imports are already organized" }]);
            return;
          }
          applyWorkspaceEdit(action.edit);
        });
      }

      function lspCallHierarchy(spos) {
        if (!lspReady || !el._lspUri) return;
        lspRequest("textDocument/prepareCallHierarchy", {
          textDocument: { uri: el._lspUri },
          position: { line: spos.line - 1, character: spos.col },
        }, (prepared) => {
          const item = (prepared || [])[0];
          if (!item) {
            showNav("Call hierarchy", [{ label: "No method or constructor under the cursor" }]);
            return;
          }
          showCallHierarchy(item, "Callers of " + item.name, "incomingCalls", "from");
        });
      }

      function showCallHierarchy(item, title, direction, side) {
        lspRequest("callHierarchy/" + direction, { item }, (result) => {
          const calls = Array.isArray(result) ? result : [];
          const rows = calls.map((call) => {
            const target = call[side] || {};
            const path = lspPathFromUri(target.uri);
            const range = target.selectionRange || target.range;
            const line = range && range.start ? range.start.line + 1 : 0;
            const count = (call.fromRanges || []).length;
            return {
              label: (target.name || "?") + (count > 1 ? "  ×" + count : ""),
              detail: path.slice(path.lastIndexOf("/") + 1) + ":" + line,
              run: () => lspReveal(target.uri, range),
            };
          });
          if (!rows.length) {
            rows.push({ label: "No " + (side === "from" ? "callers" : "callees") + " found" });
          }
          const other = side === "from" ? "outgoingCalls" : "incomingCalls";
          const otherTitle = side === "from"
            ? "Callees of " + item.name : "Callers of " + item.name;
          rows.push({
            label: "↳ " + otherTitle,
            detail: "",
            run: () => showCallHierarchy(item, otherTitle,
              other, side === "from" ? "to" : "from"),
          });
          showNav(title + " (" + calls.length + ")", rows);
        });
      }

      function lspTypeHierarchy(spos) {
        if (!lspReady || !el._lspUri) return;
        lspRequest("textDocument/prepareTypeHierarchy", {
          textDocument: { uri: el._lspUri },
          position: { line: spos.line - 1, character: spos.col },
        }, (prepared) => {
          const item = (prepared || [])[0];
          if (!item) {
            showNav("Type hierarchy", [{ label: "No type under the cursor" }]);
            return;
          }
          showTypeHierarchy(item, "Supertypes of " + item.name, "supertypes");
        });
      }

      function showTypeHierarchy(item, title, direction) {
        lspRequest("typeHierarchy/" + direction, { item }, (result) => {
          const types = Array.isArray(result) ? result : [];
          const rows = types.map((target) => {
            const path = lspPathFromUri(target.uri);
            const range = target.selectionRange || target.range;
            const line = range && range.start ? range.start.line + 1 : 0;
            return {
              label: target.name || "?",
              detail: (target.detail ? target.detail + "  ·  " : "") +
                path.slice(path.lastIndexOf("/") + 1) + ":" + line,
              run: () => lspReveal(target.uri, range),
            };
          });
          if (!rows.length) {
            rows.push({
              label: "No " + (direction === "supertypes" ? "supertypes" : "subtypes") + " found",
            });
          }
          const other = direction === "supertypes" ? "subtypes" : "supertypes";
          const otherTitle = (direction === "supertypes" ? "Subtypes of " : "Supertypes of ")
            + item.name;
          rows.push({
            label: "↳ " + otherTitle,
            detail: "",
            run: () => showTypeHierarchy(item, otherTitle, other),
          });
          showNav(title + " (" + types.length + ")", rows);
        });
      }

      function lspProblems() {
        const items = [];
        lspDiagnostics.forEach((list, uri) => {
          const path = lspPathFromUri(uri);
          const name = path.slice(path.lastIndexOf("/") + 1);
          (list || []).forEach((d) => {
            const line = d.range && d.range.start ? d.range.start.line + 1 : 0;
            items.push({
              label: (d.severity === 1 ? "error  " : "warning  ") + name + ":" + line,
              detail: d.message || "",
              run: () => lspReveal(uri, d.range),
            });
          });
        });
        if (!items.length) {
          showNav("Problems", [{ label: "No problems in the open files" }]);
          return;
        }
        showNav("Problems (" + items.length + ")", items);
      }

      function lspWorkspaceSymbols() {
        if (!lspReady) return;
        showNav("Workspace symbols", [{ label: "Type to search… (Ctrl+T)" }]);
        lspRequest("workspace/symbol", { query: "" }, (result) => {
          const list = Array.isArray(result) ? result : [];
          showNav("Workspace symbols (" + list.length + ")", list.map((symbol) => ({
            label: symbol.name,
            detail: lspPathFromUri((symbol.location && symbol.location.uri) || ""),
            run: () => lspReveal((symbol.location && symbol.location.uri) || "",
              symbol.location && symbol.location.range),
          })));
        });
      }

      function lspDocumentSymbols() {
        if (!lspReady || !el._lspUri) return;
        lspRequest("textDocument/documentSymbol", {
          textDocument: { uri: el._lspUri },
        }, (result) => {
          const flat = [];
          const walk = (items) => (items || []).forEach((item) => {
            if (!item) return;
            const range = item.selectionRange || item.range || item.location && item.location.range;
            flat.push({
              label: item.name,
              detail: item.kind !== undefined ? String(item.kind) : "",
              run: () => lspReveal(el._lspUri, range),
            });
            if (item.children) walk(item.children);
          });
          walk(result);
          showNav("Outline (" + flat.length + ")", flat.length ? flat : [{ label: "No symbols" }]);
        });
      }

      function requestSignatureHelp() {
        if (!lspReady || !el._lspUri) return;
        lspRequest("textDocument/signatureHelp", {
          textDocument: { uri: el._lspUri },
          position: { line: viewOffsetToSourcePos(ta.selectionStart).line - 1, character: viewOffsetToSourcePos(ta.selectionStart).col },
        }, (result) => {
          if (result && result.signatures && result.signatures.length) showSignature(result);
          else hideSignature();
        });
      }

      function startRename(spos) {
        if (!lspReady || !el._lspUri || el._readonly) return;
        lspRequest("textDocument/prepareRename", {
          textDocument: { uri: el._lspUri },
          position: { line: spos.line - 1, character: spos.col },
        }, (result) => {
          if (!result) return;
          const panel = showNav("Rename symbol", []);
          const input = document.createElement("input");
          input.className = "zed-nav-input";
          const lineText = sourceLines()[spos.line - 1] || "";
          input.value = wordAt(lineText, spos.col);
          panel.appendChild(input);
          input.focus();
          input.select();
          const commit = () => {
            const newName = input.value.trim();
            hideNav();
            if (!newName) return;
            lspRequest("textDocument/rename", {
              textDocument: { uri: el._lspUri },
              position: { line: spos.line - 1, character: spos.col },
              newName: newName,
            }, (edit) => {
              if (edit) applyWorkspaceEdit(edit);
            });
          };
          input.addEventListener("keydown", (ev) => {
            if (ev.key === "Enter") { ev.preventDefault(); ev.stopPropagation(); commit(); }
            else if (ev.key === "Escape") { ev.preventDefault(); ev.stopPropagation(); hideNav(); }
          });
        });
      }

      el._lspHover = lspHover;
      el._lspDefinition = lspDefinition;
      el._lspImplementation = lspImplementation;
      el._lspReferences = lspReferences;
      el._lspDocumentSymbols = lspDocumentSymbols;
      el._lspWorkspaceSymbols = lspWorkspaceSymbols;
      el._lspHighlights = lspHighlights;
      el._lspProblems = lspProblems;
      el._lspOrganizeImports = lspOrganizeImports;
      el._lspCallHierarchy = lspCallHierarchy;
      el._lspTypeHierarchy = lspTypeHierarchy;
      el._startRename = startRename;
      el._requestSignatureHelp = requestSignatureHelp;

      // Debugger hover: evaluate the identifier under the mouse and show its value.
      let debugHoverTimer = 0;
      let debugHoverKey = "";
      function sourcePosFromEvent(e) {
        if (!document.caretPositionFromPoint) return null;
        const cpos = document.caretPositionFromPoint(e.clientX, e.clientY);
        if (!cpos || cpos.offsetNode !== ta) return null;
        return viewOffsetToSourcePos(cpos.offset);
      }
      function sendDefinition(word, spos) {
        if (!word || !spos) return;
        send("ACTION id=" + w.id + " widget=" + wid + " op=definition value=" +
          encodeURIComponent(word + "\u0001" + spos.line + "\u0001" + spos.col));
      }
      ta.addEventListener("mousemove", (e) => {
        const link = !!(e.ctrlKey || e.metaKey);
        if (ta.style.cursor !== (link ? "pointer" : "")) ta.style.cursor = link ? "pointer" : "";
        const spos = sourcePosFromEvent(e);
        if (!spos) return;
        const stopped = el._debugline && el._debugline > 0;
        if (!stopped) {
          // LSP hover (types/signatures) while the debugger is not suspended.
          const lineText = sourceLines()[spos.line - 1] || "";
          const word = wordAt(lineText, spos.col);
          if (!word) { el._hoverToken = (el._hoverToken || 0) + 1; return; }
          const key = word + "@" + spos.line + ":" + spos.col;
          if (key === el._lspHoverKey) return;
          el._lspHoverKey = key;
          const token = (el._hoverToken = (el._hoverToken || 0) + 1);
          if (debugHoverTimer) { clearTimeout(debugHoverTimer); debugHoverTimer = 0; }
          setTimeout(() => { if (token === el._hoverToken) lspHover(spos, token); }, 320);
          return;
        }
        const lineText = sourceLines()[spos.line - 1] || "";
        const word = wordAt(lineText, spos.col);
        if (!word) {
          if (debugHoverTimer) { clearTimeout(debugHoverTimer); debugHoverTimer = 0; }
          debugHoverKey = "";
          return;
        }
        const key = word + "@" + spos.line + ":" + spos.col;
        if (key === debugHoverKey) return;
        debugHoverKey = key;
        if (debugHoverTimer) clearTimeout(debugHoverTimer);
        debugHoverTimer = setTimeout(() => {
          debugHoverTimer = 0;
          send("ACTION id=" + w.id + " widget=" + wid + " op=hover value=" +
            encodeURIComponent(word + "\u0001" + spos.line + "\u0001" + spos.col));
        }, 320);
      });
      ta.addEventListener("mouseleave", () => {
        if (debugHoverTimer) { clearTimeout(debugHoverTimer); debugHoverTimer = 0; }
        debugHoverKey = "";
        el._lspHoverKey = "";
        if (el._lspHoverTimer) { clearTimeout(el._lspHoverTimer); el._lspHoverTimer = 0; }
        el.querySelectorAll(".zed-lsp-hover").forEach((c) => c.remove());
        ta.style.cursor = "";
      });
      // Ctrl/Cmd+Click on a class name jumps to its declaration (like F12).
      ta.addEventListener("mousedown", (e) => {
        if (e.button !== 0 || !(e.ctrlKey || e.metaKey)) return;
        const spos = sourcePosFromEvent(e);
        if (!spos) return;
        const word = wordAt(sourceLines()[spos.line - 1] || "", spos.col);
        if (!word) return;
        e.preventDefault();
        lspDefinition(spos);
      });
      ta.addEventListener("keydown", (e) => {
        const pairs = { "(": ")", "[": "]", "{": "}", '"': '"', "'": "'" };
        const closers = ")]}\"'";
        if ((e.ctrlKey || e.metaKey) && e.shiftKey && e.key.toLowerCase() === "f") {
          e.preventDefault();
          formatCurrent();
          return;
        }
        if (e.key === "F12" || e.code === "F12") {
          e.preventDefault();
          const spos = viewOffsetToSourcePos(ta.selectionStart);
          if ((e.ctrlKey || e.metaKey) && !e.shiftKey) lspImplementation(spos);
          else if (e.shiftKey) lspReferences(spos);
          else lspDefinition(spos);
          return;
        }
        if (e.key === "F2") {
          e.preventDefault();
          startRename(viewOffsetToSourcePos(ta.selectionStart));
          return;
        }
        if (e.shiftKey && e.altKey && e.code === "KeyT") {
          e.preventDefault();
          lspTypeHierarchy(viewOffsetToSourcePos(ta.selectionStart));
          return;
        }
        if (e.shiftKey && e.altKey && e.code === "KeyH") {
          e.preventDefault();
          lspCallHierarchy(viewOffsetToSourcePos(ta.selectionStart));
          return;
        }
        if (e.shiftKey && e.altKey && e.code === "KeyO") {
          e.preventDefault();
          lspOrganizeImports();
          return;
        }
        if (e.shiftKey && e.altKey && e.code === "KeyF") {
          e.preventDefault();
          formatCurrent();
          return;
        }
        if ((e.ctrlKey || e.metaKey) && e.shiftKey && e.code === "KeyM") {
          e.preventDefault();
          lspProblems();
          return;
        }
        if ((e.ctrlKey || e.metaKey) && e.shiftKey && e.code === "KeyO") {
          e.preventDefault();
          lspDocumentSymbols();
          return;
        }
        if ((e.ctrlKey || e.metaKey) && !e.shiftKey && e.code === "KeyT") {
          e.preventDefault();
          lspWorkspaceSymbols();
          return;
        }
        if (e.key === "Escape") {
          hideNav();
          hideSignature();
        }
        // VS Code-style folding. Bracket keys are matched through e.code so
        // they work on non-US layouts (e.g. Bulgarian) too.
        if ((e.ctrlKey || e.metaKey) && e.shiftKey && !e.altKey) {
          if (e.code === "BracketLeft") { e.preventDefault(); foldAtCursor(); return; }
          if (e.code === "BracketRight") { e.preventDefault(); unfoldAtCursor(); return; }
        }
        if (el._chordUntil && Date.now() < el._chordUntil) {
          el._chordUntil = 0;
          if (!e.altKey && !e.shiftKey) {
            if (e.code === "Digit0") { e.preventDefault(); foldAll(); return; }
            if (e.code === "KeyJ") { e.preventDefault(); unfoldAll(true); return; }
          }
        }
        if ((e.ctrlKey || e.metaKey) && !e.shiftKey && !e.altKey && e.code === "KeyK") {
          el._chordUntil = Date.now() + 1500;
          e.preventDefault();
          return;
        }
        // Editing right at (or across) a collapsed block: open only the block
        // that is in the way, then let the native edit run.
        if (!e.ctrlKey && !e.metaKey && !e.altKey) {
          const editKey = e.key === "Enter" || e.key === "Backspace" || e.key === "Delete";
          if (editKey && ta.selectionStart !== ta.selectionEnd) {
            unfoldForSelection();
          } else if (editKey) {
            const blocked = caretFoldBoundary(e.key.toLowerCase());
            if (blocked) unfoldOne(blocked);
          } else if (e.key.length === 1 && ta.selectionStart !== ta.selectionEnd) {
            // Replacing a selection that covers a collapsed block: open it so
            // the hidden lines are not spliced away by the merge.
            unfoldForSelection();
          }
        }
        if ((e.ctrlKey || e.metaKey) && !e.altKey && e.code === "KeyX") {
          if (ta.selectionStart !== ta.selectionEnd) unfoldForSelection();
        }
        if ((e.ctrlKey || e.metaKey) && !e.altKey && !e.shiftKey && e.code === "KeyV") {
          const blocked = caretFoldBoundary("enter");
          if (blocked) unfoldOne(blocked);
        }
        if (el._complete.classList.contains("open")) {
          if (e.key === "ArrowDown" || e.key === "ArrowUp") {
            e.preventDefault();
            moveCompletion(e.key === "ArrowDown" ? 1 : -1);
            return;
          }
          if (e.key === "Enter" || e.key === "Tab") {
            e.preventDefault();
            applyCompletion(el._completeItems[el._completeIndex]);
            return;
          }
          if (e.key === "Escape") {
            e.preventDefault();
            hideCompletion();
            return;
          }
        }
        if ((e.ctrlKey || e.metaKey) && e.key === ".") {
          e.preventDefault();
          requestCodeActions();
          return;
        }
        if (el._actions.classList.contains("open")) {
          if (e.key === "ArrowDown" || e.key === "ArrowUp") {
            e.preventDefault();
            moveCodeAction(e.key === "ArrowDown" ? 1 : -1);
            return;
          }
          if (e.key === "Enter" || e.key === "Tab") {
            e.preventDefault();
            applyCodeAction(el._actionItems[el._actionIndex]);
            return;
          }
          if (e.key === "Escape") {
            e.preventDefault();
            hideCodeActions();
            return;
          }
        }
        if ((e.ctrlKey || e.metaKey) && (e.key === " " || e.code === "Space")) {
          e.preventDefault();
          requestCompletion();
          return;
        }
        if (e.key === "Tab") {
          if (el._readonly) return;
          e.preventDefault();
          const s = ta.selectionStart, en = ta.selectionEnd;
          ta.value = ta.value.slice(0, s) + "  " + ta.value.slice(en);
          ta.selectionStart = ta.selectionEnd = s + 2;
          emitChange();
        } else if ((e.ctrlKey || e.metaKey) && e.key === "s") {
          e.preventDefault();
          if (el._path) {
            send("ACTION id=" + w.id + " widget=" + wid + " op=save value=" + encodeURIComponent(el._path));
          }
        } else if (!el._readonly && pairs[e.key]) {
          // auto-close: wraps the selection if any, else inserts an empty pair
          e.preventDefault();
          const s = ta.selectionStart, en = ta.selectionEnd;
          const selected = ta.value.slice(s, en);
          const close = pairs[e.key];
          ta.value = ta.value.slice(0, s) + e.key + selected + close + ta.value.slice(en);
          ta.selectionStart = s + 1;
          ta.selectionEnd = s + 1 + selected.length;
          emitChange();
        } else if (
          closers.indexOf(e.key) !== -1 &&
          ta.selectionStart === ta.selectionEnd &&
          ta.value[ta.selectionStart] === e.key
        ) {
          // typing over an auto-inserted closer: step past it instead of duplicating
          e.preventDefault();
          ta.selectionStart = ta.selectionEnd = ta.selectionStart + 1;
        }
      });
    } else if (type === "filetree") {
      el = document.createElement("div");
      el.className = "zed-filetree";
      el._expanded = new Set(); // paths currently expanded; empty => every directory starts collapsed
      el._selectedPaths = new Set();
      el._selectedPath = null;
    } else if (type === "actionlist") {
      el = document.createElement("div");
      el.className = "rw-actionlist";
      el._cache = null;
    } else if (type === "textblock") {
      el = document.createElement("pre");
      el.className = "rw-textblock";
    } else if (type === "terminal") {
      el = document.createElement("div");
      el.className = "rw-terminal";
      el.innerHTML =
        '<pre class="rw-terminal-out"></pre>' +
        '<div class="rw-terminal-line">' +
          '<span class="rw-terminal-prompt"></span>' +
          '<input class="rw-terminal-input" type="text" autocomplete="off" spellcheck="false">' +
        "</div>";
      const input = el.querySelector(".rw-terminal-input");
      input.addEventListener("keydown", (ev) => {
        if (ev.key !== "Enter") return;
        ev.preventDefault();
        send("ACTION id=" + w.id + " widget=" + wid + " op=command value=" + encodeURIComponent(input.value));
        input.value = "";
      });
      el.addEventListener("click", (ev) => {
        if (ev.target !== input && !hasSelectionWithin(el)) input.focus();
      });
    } else if (type === "activitybar") {
      el = document.createElement("div");
      el.className = "rw-activitybar";
      el._itemsCache = null;
    } else if (type === "statusbar") {
      el = document.createElement("div");
      el.className = "rw-statusbar";
      el._itemsCache = null;
    } else if (type === "box" || type === "split") {
      el = document.createElement("div");
      el.className = "rw-box" + (type === "split" ? " rw-split" : "");
    } else {
      el = document.createElement("span");
      el.className = "rw-label";
    }
    el.style.position = "absolute";
    return el;
  }

  function applyWidgetState(el, type, wkv, w, wid) {
    const plugin = window.RioPlugins && window.RioPlugins[type];
    if (plugin) { plugin.apply(el, wkv, w, wid); return; }
    if (type === "button") {
      el.textContent = decodeURIComponent(wkv.label || "");
      el._confirmMsg = wkv.confirm ? decodeURIComponent(wkv.confirm) : "";
      el._hotkey = wkv.hotkey ? decodeURIComponent(wkv.hotkey) : "";
      const disabled = wkv.disabled === "1";
      el.disabled = disabled;
      if (wkv.tip) el.title = decodeURIComponent(wkv.tip);
      else if (el._hotkey) el.title = "Shortcut: " + el._hotkey;
      else if (!el.title) el.title = "";
    } else if (type === "checkbox") {
      const cb = el.querySelector("input");
      const span = el.querySelector("span");
      if (document.activeElement !== cb) cb.checked = wkv.checked === "1";
      span.textContent = " " + decodeURIComponent(wkv.label || "");
    } else if (type === "textfield") {
      if (document.activeElement !== el) el.value = decodeURIComponent(wkv.value || "");
    } else if (type === "slider") {
      const min = parseInt(wkv.min, 10) || 0;
      const max = parseInt(wkv.max, 10) || 100;
      const value = parseInt(wkv.value, 10) || 0;
      el._rangeInput.min = min;
      el._rangeInput.max = max;
      if (document.activeElement !== el._rangeInput) el._rangeInput.value = value;
      el._valSpan.textContent = value;
    } else if (type === "radiogroup") {
      // split BEFORE decoding: each option is percent-encoded individually server-side,
      // so a literal comma inside a label is safely escaped as %2C and won't confuse the split
      const raw = wkv.options || "";
      const parts = raw.split(",").filter((s) => s.length > 0);
      const selected = parseInt(wkv.selected, 10) || 0;
      const cacheKey = raw + "|" + selected;
      if (el._optionsCache !== cacheKey) {
        el.innerHTML = "";
        parts.forEach((encoded, i) => {
          const label = decodeURIComponent(encoded);
          const row = document.createElement("label");
          row.className = "rw-radio-row";
          const input = document.createElement("input");
          input.type = "radio";
          input.name = "rg-" + w.id + "-" + wid;
          input.checked = i === selected;
          input.addEventListener("change", () => {
            send("ACTION id=" + w.id + " widget=" + wid + " op=select value=" + i);
          });
          const span = document.createElement("span");
          span.textContent = " " + label;
          row.appendChild(input);
          row.appendChild(span);
          el.appendChild(row);
        });
        el._optionsCache = cacheKey;
      }
    } else if (type === "dropdown") {
      const raw = wkv.options || "";
      const parts = raw.split(",").filter((s) => s.length > 0);
      const selected = parseInt(wkv.selected, 10) || 0;
      if (el._optionsCache !== raw) {
        el.innerHTML = "";
        parts.forEach((encoded, i) => {
          const o = document.createElement("option");
          o.value = i;
          o.textContent = decodeURIComponent(encoded);
          el.appendChild(o);
        });
        el._optionsCache = raw;
      }
      el.selectedIndex = selected;
    } else if (type === "progress") {
      const value = Math.max(0, Math.min(100, parseInt(wkv.value, 10) || 0));
      el.querySelector(".rw-progress-fill").style.width = value + "%";
      el.querySelector(".rw-progress-label").textContent = value + "%";
    } else if (type === "tabs") {
      const raw = wkv.labels || "";
      const parts = raw.split(",").filter((s) => s.length > 0);
      const active = parseInt(wkv.active, 10) || 0;
      const cacheKey = raw + "|" + active;
      if (el._optionsCache !== cacheKey) {
        el.innerHTML = "";
        parts.forEach((encoded, i) => {
          const chip = document.createElement("div");
          chip.className = "rw-tab-chip" + (i === active ? " active" : "");
          chip.textContent = decodeURIComponent(encoded);
          chip.addEventListener("click", () => {
            send("ACTION id=" + w.id + " widget=" + wid + " op=switch value=" + i);
          });
          el.appendChild(chip);
        });
        el._optionsCache = cacheKey;
      }
    } else if (type === "frame") {
      const t = decodeURIComponent(wkv.title || "");
      const span = el.querySelector(".rw-frame-title");
      span.textContent = t;
      span.style.display = t ? "" : "none";
    } else if (type === "tabwidget") {
      const raw = wkv.labels || "";
      const active = parseInt(wkv.active, 10) || 0;
      const key = raw + "|" + active;
      if (el._optionsCache !== key) {
        const bar = el.querySelector(".rw-tabwidget-bar");
        bar.innerHTML = "";
        raw.split(",").filter((s) => s.length > 0).forEach((enc, i) => {
          const chip = document.createElement("div");
          chip.className = "rw-tab-chip" + (i === active ? " active" : "");
          chip.textContent = decodeURIComponent(enc);
          chip.addEventListener("click", () => send("ACTION id=" + w.id + " widget=" + wid + " op=switch value=" + i));
          bar.appendChild(chip);
        });
        el._optionsCache = key;
      }
    } else if (type === "table") {
      const headersRaw = wkv.headers || "";
      const rowsRaw = wkv.rows || "";
      const cacheKey = headersRaw + "||" + rowsRaw;
      if (el._dataCache !== cacheKey) {
        const headers = headersRaw.split(",").filter((s) => s.length > 0).map(decodeURIComponent);
        const rows = rowsRaw.split(";").filter((s) => s.length > 0).map((r) =>
          r.split(",").map(decodeURIComponent)
        );
        let html = "<thead><tr>";
        headers.forEach((h) => { html += "<th>" + escapeHtml(h) + "</th>"; });
        html += "</tr></thead><tbody>";
        rows.forEach((r) => {
          html += "<tr>";
          r.forEach((c) => { html += "<td>" + escapeHtml(c) + "</td>"; });
          html += "</tr>";
        });
        html += "</tbody>";
        el.innerHTML = html;
        el._dataCache = cacheKey;
      }
    } else if (type === "image") {
      const src = decodeURIComponent(wkv.src || "");
      if (el._srcCache !== src) {
        el.src = src;
        el._srcCache = src;
      }
      el.alt = decodeURIComponent(wkv.alt || "");
    } else if (type === "label") {
      el.textContent = decodeURIComponent(wkv.text || "");
    } else if (type === "codeeditor") {
      el._lang = wkv.lang || "text";
      const path = decodeURIComponent(wkv.path || "");
      const focused = document.activeElement === el._ta;

      // parse gutter marks: "line,type;line,type;..."
      const marksRaw = decodeURIComponent(wkv.marks || "");
      const marks = {};
      marksRaw.split(";").filter(Boolean).forEach((entry) => {
        const [ln, kind] = entry.split(",");
        marks[ln] = kind;
      });
      el._marks = marks;

      // parse breakpoints: "line;line,DU;..." and current debug line (1-based, -1 = none)
      const bpRaw = decodeURIComponent(wkv.breakpoints || "");
      const bps = {};
      const bpInfo = {};
      bpRaw.split(";").filter(Boolean).forEach((entry) => {
        const bits = entry.split(",");
        const n = parseInt(bits[0], 10);
        if (!n) return;
        bps[n] = true;
        if (bits[1]) bpInfo[n] = bits[1];
      });
      el._breakpoints = bps;
      el._bpInfo = bpInfo;
      el._debugline = parseInt(wkv.debugline, 10) || -1;
      el._inlinevals = decodeURIComponent(wkv.inlinevals || "");
      el._debugtip = decodeURIComponent(wkv.debugtip || "");
      el._debugtipline = parseInt(wkv.debugtipline, 10) || -1;
      el._debugtipcol = Math.max(0, parseInt(wkv.debugtipcol, 10) || 0);
      const readOnly = wkv.readonly === "1";
      if (el._readonly !== readOnly) {
        el._readonly = readOnly;
        el._ta.readOnly = readOnly;
        el.classList.toggle("zed-readonly", readOnly);
        if (readOnly) el._ta.setAttribute("aria-readonly", "true");
        else el._ta.removeAttribute("aria-readonly");
      }

      const content = decodeURIComponent(wkv.content || "");
      const pathChanged = el._path !== path;
      if (!el._loaded || pathChanged) {
        el._path = path;
        el._fullText = content;
        el._foldable = el._computeFoldable(el._fullText);
        el._restoreFolds();
        el._loaded = true;
        el._rebuildView(false);
      } else if (!focused && content !== el._fullText) {
        el._fullText = content;
        el._foldable = el._computeFoldable(el._fullText);
        const valid = new Set();
        el._foldStarts.forEach((start) => {
          const info = el._foldable.get(start);
          if (info && info.end > start) valid.add(start);
        });
        el._foldStarts = valid;
        el._rebuildView(false);
      }
      el._blameOn = wkv.blame === "1";
      el._blameLines = parseBlame(decodeURIComponent(wkv.blamelines || ""));
      if (el._lang === "java") {
        lspEnsure();
        lspTrackDoc(el, path, el._fullText);
      }
      if (el._pendingActionEdits && el._pendingActionEdits[path] && el._applyTextEdits) {
        const edits = el._pendingActionEdits[path];
        delete el._pendingActionEdits[path];
        el._applyTextEdits(el, edits);
      }
      if (el._syncEditorSize) el._syncEditorSize();
      el._syncGutter(); // always reflect latest marks/breakpoints/debug line
      if (el._syncBlame) el._syncBlame();
      if (el._syncStatus) el._syncStatus();

      el._dirty = new Set(decodeURIComponent(wkv.dirty || "").split(";").filter(Boolean));
      renderTabs(el, decodeURIComponent(wkv.tabs || ""), path, w, wid);

      // Restore caret/scroll for this file unless the server explicitly jumps
      // or the debugger just stopped on a line.
      const explicitJump = parseInt(wkv.jump, 10) > 0;
      if (pathChanged && !explicitJump && el._debugline <= 0) applyEditorPos(el, path);

      // When the debugger stops on a line, reveal it (unfolding the block that
      // contains it) and scroll it into view.
      if (el._debugline > 0 && el._debugline !== el._lastDebugLine) {
        el._lastDebugLine = el._debugline;
        if (el._revealSourceLine) el._revealSourceLine(el._debugline, 5);
      } else if (el._debugline <= 0) {
        el._lastDebugLine = -1;
      }
      const jump = parseInt(wkv.jump, 10);
      if (jump && jump > 0) {
        if (el._revealSourceLine) el._revealSourceLine(jump, 3);
        else {
          const bodyEl = el.querySelector(".zed-body");
          bodyEl.scrollTop = Math.max(0, (jump - 3) * 20);
        }
      }

      // presence: "sessionId,color;sessionId,color;..."
      const viewersRaw = decodeURIComponent(wkv.viewers || "");
      const viewerList = viewersRaw.split(";").filter(Boolean).map((entry) => {
        const [sid, color] = entry.split(",");
        return { sid, color };
      });
      renderPresence(el, viewerList);

      if (wkv.filename && w && w.label) {
        const extra = viewerList.length ? "  ·  " + (viewerList.length + 1) + " editing" : "";
        w.label.textContent = decodeURIComponent(wkv.filename) + extra + "  [" + w.id + "]";
      }
    } else if (type === "filetree") {
      renderFileTree(el, decodeURIComponent(wkv.tree || ""), w, wid,
        wkv.canundo === "1", wkv.canredo === "1", decodeURIComponent(wkv.selected || ""));
    } else if (type === "actionlist") {
      renderActionList(el, wkv, w, wid);
    } else if (type === "textblock") {
      renderTextBlock(el, wkv);
    } else if (type === "terminal") {
      const out = el.querySelector(".rw-terminal-out");
      const transcript = decodeURIComponent(wkv.transcript || "");
      if (out.textContent !== transcript) {
        out.textContent = transcript;
        out.scrollTop = out.scrollHeight;
      }
      el.querySelector(".rw-terminal-prompt").textContent = decodeURIComponent(wkv.prompt || "");
      const input = el.querySelector(".rw-terminal-input");
      const cwd = decodeURIComponent(wkv.cwd || "");
      input.placeholder = cwd ? cwd + "  —  Enter to run" : "Enter a command…";
    } else if (type === "activitybar") {
      el.style.flexDirection = wkv.dir === "row" ? "row" : "column";
      renderActivityBar(el, wkv, w, wid);
    } else if (type === "statusbar") {
      renderStatusBar(el, wkv, w, wid);
    }
  }

  function renderActivityBar(el, wkv, w, wid) {
    const raw = wkv.items || "";
    const active = decodeURIComponent(wkv.active || "");
    const cacheKey = raw + "|" + active;
    if (el._itemsCache === cacheKey) return;
    el.innerHTML = "";
    raw.split(";").filter(Boolean).forEach((entry) => {
      const fields = entry.split("\u0001");
      const value = decodeURIComponent(fields[0] || "");
      const label = decodeURIComponent(fields[1] || "");
      const title = decodeURIComponent(fields[2] || "");
      const item = document.createElement("button");
      item.type = "button";
      item.className = "rw-act-item" + (value === active ? " active" : "");
      item.textContent = label || value;
      item.title = title || label || value;
      item.addEventListener("click", () => {
        send("ACTION id=" + w.id + " widget=" + wid + " op=select value=" + encodeURIComponent(value));
      });
      el.appendChild(item);
    });
    el._itemsCache = cacheKey;
  }

  function renderStatusBar(el, wkv, w, wid) {
    const leftRaw = wkv.left || "";
    const rightRaw = wkv.right || "";
    const cacheKey = leftRaw + "||" + rightRaw;
    if (el._itemsCache === cacheKey) return;
    el.innerHTML = "";

    const addSide = (raw, sideClass) => {
      const side = document.createElement("div");
      side.className = "rw-status-side " + sideClass;
      raw.split(";").filter(Boolean).forEach((entry) => {
        const fields = entry.split("\u0001");
        const label = decodeURIComponent(fields[0] || "");
        const kind = (decodeURIComponent(fields[1] || "") || "plain").replace(/[^a-z0-9-]/gi, "");
        const action = decodeURIComponent(fields[2] || "");
        const item = document.createElement("span");
        item.className = "rw-status-item rw-status-" + (kind || "plain");
        item.textContent = label;
        if (action) {
          item.classList.add("clickable");
          item.addEventListener("click", () => {
            send("ACTION id=" + w.id + " widget=" + wid + " op=action value=" + encodeURIComponent(action));
          });
        }
        side.appendChild(item);
      });
      el.appendChild(side);
    };

    addSide(leftRaw, "left");
    addSide(rightRaw, "right");
    el._itemsCache = cacheKey;
  }

  function renderActionList(el, wkv, w, wid) {
    const raw = wkv.items || "";
    const selectedRaw = wkv.selected || "";
    const cacheKey = raw + "|" + selectedRaw;
    if (el._cache === cacheKey) return;

    // chat notification: fire only for the chat window's list, only for genuinely
    // new messages (count increased), only from someone else, only while backgrounded
    if (w.isChat) {
      const items = raw.split(";").filter(Boolean);
      const prevCount = el._msgCount || 0;
      if (prevCount > 0 && items.length > prevCount && document.hidden) {
        const lastEntry = items[items.length - 1];
        const lastLabel = decodeURIComponent((lastEntry.split("\u0001")[1] || ""));
        if (!lastLabel.startsWith("you: ") && "Notification" in window && Notification.permission === "granted") {
          try { new Notification("mini-rio chat", { body: lastLabel }); } catch (e) { /* ignore */ }
        }
      }
      el._msgCount = items.length;
    }

    el.innerHTML = "";
    let selected = "";
    try {
      selected = decodeURIComponent(selectedRaw);
    } catch (e) {
      selected = "";
    }
    raw.split(";").filter(Boolean).forEach((entry) => {
      const parts = entry.split("\u0001");
      const value = decodeURIComponent(parts[0] || "");
      const label = decodeURIComponent(parts[1] || "");
      const badge = decodeURIComponent(parts[2] || "");
      const badgeColor = decodeURIComponent(parts[3] || "");
      const actionsRaw = parts[4] || "";

      const row = document.createElement("div");
      row.className = "rw-actionlist-row" + (value === selected ? " selected" : "");

      if (badge) {
        const b = document.createElement("span");
        b.className = "rw-actionlist-badge";
        b.textContent = badge;
        if (badgeColor) b.style.color = badgeColor;
        row.appendChild(b);
      }

      const lbl = document.createElement("span");
      lbl.className = "rw-actionlist-label";
      lbl.textContent = label;
      row.appendChild(lbl);

      actionsRaw.split(",").filter(Boolean).forEach((actEntry) => {
        const fields = actEntry.split("\u0003");
        if (fields.length < 2) return;
        const actLabel = decodeURIComponent(fields[0] || "");
        const actOp = decodeURIComponent(fields[1] || "");
        const actConfirm = fields[2] ? decodeURIComponent(fields[2]) : "";
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "rw-actionlist-btn";
        btn.textContent = actLabel;
        btn.addEventListener("click", (ev) => {
          ev.stopPropagation();
          // "copy" is a client-side action: the clipboard lives in the browser,
          // so the server only declares the button and never sees the click.
          if (actOp === "copy") {
            const labelEl = row.querySelector(".rw-actionlist-label");
            const text = (labelEl ? labelEl.textContent : row.textContent)
              .replace(/^\s+/, "").replace(/^[▸▾]\s+/, "");
            copyText(text);
            return;
          }
          const doSend = () => {
            send("ACTION id=" + w.id + " widget=" + wid + " op=itemaction value=" + encodeURIComponent(value + "\u0002" + actOp));
          };
          if (actConfirm) showConfirmModal(actConfirm, doSend);
          else doSend();
        });
        row.appendChild(btn);
      });

      row.addEventListener("click", () => {
        send("ACTION id=" + w.id + " widget=" + wid + " op=select value=" + encodeURIComponent(value));
      });
      el.appendChild(row);
    });
    el._cache = cacheKey;
  }

  function renderTextBlock(el, wkv) {
    const text = decodeURIComponent(wkv.text || "");
    const kind = wkv.kind || "plain";
    if (kind === "diff") {
      el.innerHTML = highlightDiff(text);
    } else {
      el.textContent = text;
      if (kind === "console") {
        el.classList.add("rw-console");
        el.scrollTop = el.scrollHeight;
      }
    }
  }

  function highlightDiff(text) {
    return text
      .split("\n")
      .map((line) => {
        const esc = escapeHtml(line);
        if (line.startsWith("+") && !line.startsWith("+++")) return '<span class="diff-add">' + esc + "</span>";
        if (line.startsWith("-") && !line.startsWith("---")) return '<span class="diff-del">' + esc + "</span>";
        if (line.startsWith("@@")) return '<span class="diff-hunk">' + esc + "</span>";
        return esc;
      })
      .join("\n");
  }

  // Ancestor directory paths of a Vfs-style path ("/project/app/src/Main.java"
  // -> ["/project", "/project/app", "/project/app/src"]).
  function treeAncestors(path) {
    const parts = String(path || "").split("/").filter(Boolean);
    const out = [];
    for (let i = 1; i < parts.length; i++) out.push("/" + parts.slice(0, i).join("/"));
    return out;
  }

  // A row is visible only when every ancestor directory is expanded.
  function treePathHidden(path, expanded) {
    const ancestors = treeAncestors(path);
    for (let i = 0; i < ancestors.length; i++) {
      if (!expanded.has(ancestors[i])) return true;
    }
    return false;
  }

  function renderFileTree(el, treeText, w, wid, canUndo, canRedo, selectedPath) {
    const entries = treeText.split(";").filter(Boolean).map((line) => {
      const [depth, kind, path, name] = line.split(",");
      return { depth: parseInt(depth, 10) || 0, dir: kind === "d", path, name };
    });
    el._entries = entries; // cached for the Ctrl+P fuzzy finder
    el._treeText = treeText;
    el._wid = wid;
    el._canUndo = !!canUndo;
    el._canRedo = !!canRedo;
    el.tabIndex = 0;
    if (!el._selectedPaths) el._selectedPaths = new Set();
    const validPaths = new Set(entries.map((ent) => ent.path));
    el._selectedPaths.forEach((path) => { if (!validPaths.has(path)) el._selectedPaths.delete(path); });
    if (el._selectedPath && !validPaths.has(el._selectedPath)) el._selectedPath = null;
    if (selectedPath && selectedPath !== el._serverSelected && validPaths.has(selectedPath)) {
      el._serverSelected = selectedPath;
      if (!el._expanded) el._expanded = new Set();
      treeAncestors(selectedPath).forEach((p) => el._expanded.add(p));
      el._selectedPaths = new Set([selectedPath]);
      el._selectedPath = selectedPath;
      el._anchorPath = selectedPath;
      el._scrollToSelected = selectedPath;
    } else if (selectedPath && !el._serverSelected && validPaths.has(selectedPath) && el._selectedPaths.size === 0) {
      // first render: honor server selection without overriding local state later
      el._serverSelected = selectedPath;
      if (!el._expanded) el._expanded = new Set();
      treeAncestors(selectedPath).forEach((p) => el._expanded.add(p));
      el._selectedPaths = new Set([selectedPath]);
      el._selectedPath = selectedPath;
      el._anchorPath = selectedPath;
      el._scrollToSelected = selectedPath;
    } else if (selectedPath) {
      el._serverSelected = selectedPath;
    }
    const cutPaths = treeClip && treeClip.cut ? new Set(treeClip.entries.map((x) => x.path)) : null;
    el.innerHTML = "";
    entries.forEach((ent) => {
      const hidden = treePathHidden(ent.path, el._expanded);
      const row = document.createElement("div");
      row.className = "row" + (ent.dir ? " dir" : "") + (hidden ? " hidden" : "") +
        (el._selectedPaths.has(ent.path) ? " selected" : "") +
        (cutPaths && cutPaths.has(ent.path) ? " cut" : "");
      row._path = ent.path;
      row._dir = ent.dir;
      row.style.paddingLeft = (10 + ent.depth * 14) + "px";
      const icon = ent.dir ? (el._expanded.has(ent.path) ? "▾ " : "▸ ") : "  ";
      row.textContent = icon + ent.name;
      if (!ent.dir) {
        const badge = lspDiagBadge(ent.path);
        if (badge) {
          const span = document.createElement("span");
          span.className = "ft-diag " + (badge.errors ? "ft-diag-err" : "ft-diag-warn");
          span.textContent = badge.errors ? "●" + badge.errors : "▲" + badge.warnings;
          span.title = badge.errors + " error(s), " + badge.warnings + " warning(s)";
          row.appendChild(span);
        }
      }
      row.addEventListener("click", (e) => {
        const additive = e.ctrlKey || e.metaKey;
        const range = e.shiftKey;
        selectFileTreePath(el, ent.path, { toggle: additive, range: range });
        el.focus({ preventScroll: true });
        if (ent.dir) {
          if (!additive && !range) {
            if (el._expanded.has(ent.path)) el._expanded.delete(ent.path);
            else el._expanded.add(ent.path);
            rerenderFileTree(el, w, wid);
          }
        } else if (!additive && !range) {
          send("ACTION id=" + w.id + " widget=" + wid + " op=open value=" + encodeURIComponent(ent.path));
        }
      });
      row.addEventListener("contextmenu", (e) => {
        e.preventDefault();
        e.stopPropagation();
        ensureFileTreeSelection(el, ent.path);
        el.focus({ preventScroll: true });
        openFileTreeMenu(el, ent, e.clientX, e.clientY, w, wid);
      });
      row.draggable = true;
      row.addEventListener("dragstart", (e) => {
        if (!el._selectedPaths.has(ent.path)) selectFileTreePath(el, ent.path);
        const dragged = treeDraggedEntries(el);
        const entries = dragged.length && dragged.some((x) => x.path === ent.path) ? dragged : [ent];
        el._dragEntries = entries;
        e.stopPropagation();
        if (e.dataTransfer) {
          e.dataTransfer.effectAllowed = "move";
          e.dataTransfer.setData("application/x-rio-tree",
            JSON.stringify(entries.map((x) => ({ path: x.path, dir: x.dir }))));
          e.dataTransfer.setData("text/plain", entries.map((x) => x.path).join("\n"));
        }
      });
      row.addEventListener("dragend", () => { el._dragEntries = null; });
      row.addEventListener("dragover", (e) => {
        e.preventDefault();
        e.stopPropagation();
        row.classList.add("drop-target");
        if (e.dataTransfer) {
          const types = Array.prototype.slice.call(e.dataTransfer.types || []);
          e.dataTransfer.dropEffect = types.indexOf("Files") >= 0 ? "copy" : "move";
        }
      });
      row.addEventListener("dragleave", () => row.classList.remove("drop-target"));
      row.addEventListener("drop", (e) => {
        e.preventDefault();
        e.stopPropagation();
        row.classList.remove("drop-target");
        handleTreeDrop(e, el, ent, w, wid);
      });
      el.appendChild(row);
    });
    if (!el._treeKeysBound) {
      el._treeKeysBound = true;
      el.addEventListener("keydown", (e) => {
        const ent = (el._entries || []).find((x) => x.path === el._selectedPath);
        if (ent) {
          if (fileTreeKey(el, ent, w, wid, e)) {
            e.preventDefault();
            e.stopPropagation();
          }
          return;
        }
        if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "a") {
          el._selectedPaths = new Set(visibleFileTreePaths(el));
          el._selectedPath = (el._entries && el._entries[0]) ? el._entries[0].path : null;
          applyFileTreeSelection(el);
          e.preventDefault();
          e.stopPropagation();
        } else if (e.key === "Escape") {
          el._selectedPaths.clear();
          el._selectedPath = null;
          applyFileTreeSelection(el);
          e.preventDefault();
          e.stopPropagation();
        }
      });
      const rootEntry = { dir: true, path: "/" };
      el.addEventListener("dragover", (e) => {
        if (e.target !== el) return;
        e.preventDefault();
        el.classList.add("drop-root");
        if (e.dataTransfer) e.dataTransfer.dropEffect = "copy";
      });
      el.addEventListener("dragleave", (e) => {
        if (e.target === el) el.classList.remove("drop-root");
      });
      el.addEventListener("drop", (e) => {
        if (e.target !== el) return;
        e.preventDefault();
        el.classList.remove("drop-root");
        handleTreeDrop(e, el, rootEntry, w, wid);
      });
    }
  }

  function rerenderFileTree(el, w, wid) {
    renderFileTree(el, el._treeText, w, wid, el._canUndo, el._canRedo, el._serverSelected || "");
  }

  function applyFileTreeSelection(el) {
    Array.prototype.forEach.call(el.querySelectorAll(".row"), (row) => {
      row.classList.toggle("selected", el._selectedPaths.has(row._path));
    });
  }

  function visibleFileTreePaths(el) {
    return Array.prototype.filter.call(el.querySelectorAll(".row"), (row) => !row.classList.contains("hidden"))
      .map((row) => row._path);
  }

  function selectFileTreePath(el, path, opts) {
    opts = opts || {};
    if (opts.range && el._selectedPath) {
      const visible = visibleFileTreePaths(el);
      const from = visible.indexOf(el._selectedPath);
      const to = visible.indexOf(path);
      if (from >= 0 && to >= 0) {
        el._selectedPaths.clear();
        const lo = Math.min(from, to), hi = Math.max(from, to);
        for (let i = lo; i <= hi; i++) el._selectedPaths.add(visible[i]);
        applyFileTreeSelection(el);
        return;
      }
    }
    if (opts.toggle) {
      if (el._selectedPaths.has(path)) el._selectedPaths.delete(path);
      else el._selectedPaths.add(path);
      el._selectedPath = path;
    } else {
      el._selectedPaths.clear();
      el._selectedPaths.add(path);
      el._selectedPath = path;
    }
    applyFileTreeSelection(el);
  }

  function ensureFileTreeSelection(el, path) {
    if (el._selectedPaths.has(path)) {
      el._selectedPath = path;
      return;
    }
    el._selectedPaths.clear();
    el._selectedPaths.add(path);
    el._selectedPath = path;
    applyFileTreeSelection(el);
  }

  function selectedFileTreeEntries(el) {
    const wanted = el._selectedPaths;
    return (el._entries || []).filter((ent) => wanted.has(ent.path));
  }

  function activeFileTreeEntry(el) {
    const selected = selectedFileTreeEntries(el);
    if (!selected.length) return null;
    return selected.find((ent) => ent.path === el._selectedPath) || selected[0];
  }

  function explorerParent(path) {
    const i = path.lastIndexOf("/");
    return i <= 0 ? "/" : path.slice(0, i);
  }

  function treeTargetDir(ent) {
    return ent.dir ? ent.path : explorerParent(ent.path);
  }

  function sendTreeAction(w, wid, op, value) {
    send("ACTION id=" + w.id + " widget=" + wid + " op=" + op +
      " value=" + encodeURIComponent(value == null ? "" : value));
  }

  function askTreeName(title, initial) {
    const v = window.prompt(title, initial || "");
    if (v === null) return null;
    const trimmed = v.trim();
    return trimmed || null;
  }

  function treeCreate(el, ent, w, wid, dir) {
    const name = askTreeName(dir ? "New folder name" : "New file name",
      dir ? "new-folder" : "untitled.txt");
    if (!name) return;
    sendTreeAction(w, wid, dir ? "createfolder" : "createfile",
      treeTargetDir(ent) + "\t" + name);
  }

  function treeCopyPath(ents, relative) {
    const list = Array.isArray(ents) ? ents : [ents];
    copyText(list.map((ent) => relative ? ent.path.replace(/^\/+/, "") : ent.path).join("\n"));
  }

  function copyText(text) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).catch(() => fallbackCopyText(text));
    } else {
      fallbackCopyText(text);
    }
  }

  function fallbackCopyText(text) {
    const ta = document.createElement("textarea");
    ta.value = text;
    ta.style.position = "fixed";
    ta.style.left = "-9999px";
    document.body.appendChild(ta);
    ta.select();
    try { document.execCommand("copy"); } catch (e) { }
    ta.remove();
  }

  // Text selected in the focused input/textarea or anywhere on the page.
  function selectedText() {
    const active = document.activeElement;
    if (active && (active.tagName === "TEXTAREA" || active.tagName === "INPUT")) {
      try {
        if (active.selectionStart != null && active.selectionEnd > active.selectionStart) {
          return active.value.slice(active.selectionStart, active.selectionEnd);
        }
      } catch (e) { }
    }
    const sel = window.getSelection();
    return sel ? sel.toString() : "";
  }

  function hasSelectionWithin(el) {
    const sel = window.getSelection();
    if (!sel || sel.isCollapsed || sel.rangeCount === 0) return false;
    const node = sel.getRangeAt(0).commonAncestorContainer;
    const container = node.nodeType === 1 ? node : node.parentNode;
    return !!(container && el.contains(container));
  }

  // Edit-menu Copy: copy the current selection when there is one.
  function copySelectionOrSend() {
    const text = selectedText();
    if (text) {
      copyText(text);
      return;
    }
    sendKeyToActive("c", true, false);
  }

  function treeClipboard(el, ents, cut, w, wid) {
    const list = (Array.isArray(ents) ? ents : [ents]).filter(Boolean);
    if (!list.length) return;
    treeClip = { entries: list, cut: cut };
    el._selectedPaths.clear();
    list.forEach((ent) => el._selectedPaths.add(ent.path));
    el._selectedPath = list[0].path;
    rerenderFileTree(el, w, wid);
  }

  function treePaste(el, ent, w, wid) {
    if (!treeClip || !treeClip.entries.length) return;
    const target = treeTargetDir(ent);
    treeClip.entries.forEach((source) => {
      sendTreeAction(w, wid, "paste",
        source.path + "\t" + target + "\t" + (treeClip.cut ? "1" : "0"));
    });
    if (treeClip.cut) {
      treeClip = null;
      rerenderFileTree(el, w, wid);
    }
  }

  function treeDuplicate(el, ents, w, wid) {
    const list = (Array.isArray(ents) ? ents : [ents]).filter(Boolean);
    list.forEach((ent) => sendTreeAction(w, wid, "duplicate", ent.path));
  }

  function treeRemove(el, ents, w, wid) {
    const list = (Array.isArray(ents) ? ents : [ents]).filter(Boolean);
    if (!list.length) return;
    const msg = list.length === 1
      ? "Remove \"" + list[0].name + "\" from the project?"
      : "Remove " + list.length + " selected items from the project?";
    showConfirmModal(msg, () => {
      list.forEach((ent) => sendTreeAction(w, wid, "remove", ent.path));
      el._selectedPaths.clear();
      el._selectedPath = null;
    });
  }

  function treeDownload(ent) {
    if (!ent || ent.dir) return;
    window.location.href = "/download?pass=" + encodeURIComponent(currentPass) +
      "&path=" + encodeURIComponent(ent.path);
  }

  async function uploadTreeFiles(el, dir, files, w, wid) {
    const list = Array.from(files || []);
    if (!list.length) return;
    let changed = false;
    for (const file of list) {
      if (!file || !file.name) continue;
      try {
        const res = await fetch("/upload?pass=" + encodeURIComponent(currentPass) +
          "&dir=" + encodeURIComponent(dir) + "&name=" + encodeURIComponent(file.name),
          { method: "POST", body: file });
        if (res.ok) changed = true;
      } catch (e) { }
    }
    if (changed) sendTreeAction(w, wid, "refresh", "");
  }

  function treeUpload(el, ent, w, wid) {
    const input = document.createElement("input");
    input.type = "file";
    input.multiple = true;
    input.style.display = "none";
    input.addEventListener("change", () => {
      uploadTreeFiles(el, treeTargetDir(ent), input.files, w, wid);
      input.remove();
    });
    document.body.appendChild(input);
    input.click();
  }

  function treeDraggedEntries(el) {
    const selected = selectedFileTreeEntries(el);
    return selected.length ? selected : [];
  }

  function treeDropInvalid(source, targetDir) {
    if (!source || !source.path) return true;
    if (source.path === targetDir) return true;
    if (explorerParent(source.path) === targetDir) return true;
    if (source.dir && targetDir.indexOf(source.path + "/") === 0) return true;
    return false;
  }

  function handleTreeDrop(e, el, ent, w, wid) {
    const dt = e.dataTransfer;
    if (!dt) return;
    const files = dt.files;
    if (files && files.length) {
      uploadTreeFiles(el, treeTargetDir(ent), files, w, wid);
      return;
    }
    let sources = [];
    try {
      const raw = dt.getData("application/x-rio-tree");
      if (raw) sources = JSON.parse(raw);
    } catch (err) { }
    if (!sources.length && el._dragEntries) sources = el._dragEntries;
    if (!sources.length) {
      dt.getData("text/plain").split("\n").filter(Boolean).forEach((path) => {
        const found = (el._entries || []).find((x) => x.path === path);
        sources.push({ path: path, dir: found ? found.dir : false });
      });
    }
    const targetDir = treeTargetDir(ent);
    sources = sources.filter((source) => !treeDropInvalid(source, targetDir));
    sources.forEach((source) => sendTreeAction(w, wid, "paste", source.path + "\t" + targetDir + "\t1"));
    el._dragEntries = null;
  }

  function fileTreeKey(el, ent, w, wid, e) {
    const k = e.key.toLowerCase();
    const mod = e.ctrlKey || e.metaKey;
    const selected = selectedFileTreeEntries(el);
    const active = activeFileTreeEntry(el) || ent;
    const targets = selected.length ? selected : [ent];
    if (mod && k === "a") {
      el._selectedPaths = new Set(visibleFileTreePaths(el));
      el._selectedPath = targets[0] ? targets[0].path : null;
      applyFileTreeSelection(el);
      return true;
    }
    if (e.key === "Escape") {
      el._selectedPaths.clear();
      el._selectedPath = null;
      applyFileTreeSelection(el);
      return true;
    }
    if (e.key === "Delete") { treeRemove(el, targets, w, wid); return true; }
    if (mod && e.altKey && e.shiftKey && k === "c") { treeCopyPath(targets, true); return true; }
    if (mod && e.altKey && k === "c") { treeCopyPath(targets, false); return true; }
    if (mod && e.altKey && e.shiftKey && k === "f") {
      sendTreeAction(w, wid, "find", treeTargetDir(active)); return true;
    }
    if (mod && e.altKey && k === "n") { treeCreate(el, active, w, wid, true); return true; }
    if (mod && k === "n") { treeCreate(el, active, w, wid, false); return true; }
    if (mod && k === "x") { treeClipboard(el, targets, true, w, wid); return true; }
    if (mod && k === "c") { treeClipboard(el, targets, false, w, wid); return true; }
    if (mod && k === "v") { treePaste(el, active, w, wid); return true; }
    if (mod && e.shiftKey && k === "z") { sendTreeAction(w, wid, "redo", ""); return true; }
    if (mod && k === "z") { sendTreeAction(w, wid, "undo", ""); return true; }
    if (k === "f2" && targets.length === 1) {
      const name = askTreeName("Rename", active.name);
      if (name && name !== active.name) sendTreeAction(w, wid, "rename", active.path + "\t" + name);
      return true;
    }
    if (mod && e.key === "ArrowRight") {
      (el._entries || []).forEach((x) => { if (x.dir) el._expanded.add(x.path); });
      rerenderFileTree(el, w, wid);
      return true;
    }
    if (mod && e.key === "ArrowLeft") {
      el._expanded.clear();
      rerenderFileTree(el, w, wid);
      return true;
    }
    return false;
  }

  function openFileTreeMenu(el, ent, cx, cy, w, wid) {
    const selected = selectedFileTreeEntries(el);
    const targets = selected.length ? selected : [ent];
    const active = activeFileTreeEntry(el) || ent;
    const many = targets.length > 1;
    const noun = many ? " items" : "";
    const items = [
      { label: "New File", hint: "Ctrl+N", act: () => treeCreate(el, ent, w, wid, false) },
      { label: "New Folder", hint: "Ctrl+Alt+N", act: () => treeCreate(el, ent, w, wid, true) },
      { sep: true },
      { label: "Reveal in File Manager", act: () => sendTreeAction(w, wid, "external", "reveal\t" + active.path) },
      { label: "Open in Default App", act: () => sendTreeAction(w, wid, "external", "default\t" + active.path) },
      { label: "Open in Terminal", act: () => sendTreeAction(w, wid, "external", "terminal\t" + active.path) },
      { label: "Find in Folder", hint: "Ctrl+Alt+Shift+F", act: () => sendTreeAction(w, wid, "find", treeTargetDir(active)) },
      { label: "Upload Files...", act: () => treeUpload(el, ent, w, wid) },
    ];
    if (targets.length === 1 && !active.dir) {
      items.push({ label: "Download", act: () => treeDownload(active) });
    }
    items.push(
      { sep: true },
      { label: "Cut" + (many ? " " + targets.length + noun : ""), hint: "Ctrl+X",
        act: () => treeClipboard(el, targets, true, w, wid) },
      { label: "Copy" + (many ? " " + targets.length + noun : ""), hint: "Ctrl+C",
        act: () => treeClipboard(el, targets, false, w, wid) },
      { label: "Duplicate" + (many ? " " + targets.length + noun : ""),
        act: () => treeDuplicate(el, targets, w, wid) },
      { label: "Paste", hint: "Ctrl+V", disabled: !treeClip,
        act: () => treePaste(el, ent, w, wid) },
      { sep: true },
      { label: "Undo", hint: "Ctrl+Z", disabled: !el._canUndo, act: () => sendTreeAction(w, wid, "undo", "") },
      { label: "Redo", hint: "Ctrl+Shift+Z", disabled: !el._canRedo, act: () => sendTreeAction(w, wid, "redo", "") },
      { sep: true },
      { label: "Copy Path" + (many ? "s" : ""), hint: "Ctrl+Alt+C", act: () => treeCopyPath(targets, false) },
      { label: "Copy Relative Path" + (many ? "s" : ""), hint: "Ctrl+Alt+Shift+C",
        act: () => treeCopyPath(targets, true) }
    );
    if (targets.length === 1) {
      items.push({ label: "Rename", hint: "F2", act: () => {
        const name = askTreeName("Rename", active.name);
        if (name && name !== active.name) sendTreeAction(w, wid, "rename", active.path + "\t" + name);
      } });
    }
    items.push(
      { label: "Add Folders to Project...", act: () => {
        const p = window.prompt("Folder path to add to the project", "");
        if (p && p.trim()) sendTreeAction(w, wid, "addfolder", p.trim());
      } },
      { label: "Remove" + (many ? " " + targets.length + noun : "") + " from Project",
        act: () => treeRemove(el, targets, w, wid) },
      { sep: true },
      { label: "Expand All", hint: "Ctrl+Right", act: () => {
        (el._entries || []).forEach((x) => { if (x.dir) el._expanded.add(x.path); });
        rerenderFileTree(el, w, wid);
      } },
      { label: "Collapse All", hint: "Ctrl+Left", act: () => {
        el._expanded.clear();
        rerenderFileTree(el, w, wid);
      } }
    );
    openTreeMenu(cx, cy, items);
  }

  function openTreeMenu(cx, cy, items) {
    cmenu.innerHTML = "";
    cmenu.onclick = null;
    items.forEach((it) => {
      if (it.sep) {
        const d = document.createElement("div");
        d.className = "sep";
        cmenu.appendChild(d);
        return;
      }
      const d = document.createElement("div");
      d.className = "item" + (it.disabled ? " disabled" : "");
      d.textContent = it.label;
      if (it.hint) {
        const h = document.createElement("span");
        h.className = "hint";
        h.textContent = it.hint;
        d.appendChild(h);
      }
      if (!it.disabled && it.act) {
        d.addEventListener("click", () => { hideMenu(); it.act(); });
      }
      cmenu.appendChild(d);
    });
    showMenuAt(cx, cy);
  }

  function renderPresence(el, viewerList) {
    let bar = el._presenceBar;
    if (!bar) {
      bar = document.createElement("div");
      bar.className = "presence-bar";
      el.appendChild(bar);
      el._presenceBar = bar;
    }
    bar.innerHTML = "";
    viewerList.forEach((v) => {
      const dot = document.createElement("span");
      dot.className = "presence-dot";
      dot.style.background = v.color || "#888";
      dot.title = "session " + v.sid + " editing";
      bar.appendChild(dot);
    });
    bar.style.display = viewerList.length ? "flex" : "none";
  }

  function renderTabs(el, tabsText, activePath, w, wid) {
    const bar = el._tabsBar;
    const list = tabsText.split(";").filter(Boolean).map((entry) => {
      const i = entry.indexOf(",");
      return { path: entry.slice(0, i), name: entry.slice(i + 1) };
    });
    bar.innerHTML = "";
    bar.style.display = "flex";
    list.forEach((t) => {
      const chip = document.createElement("div");
      chip.className = "zed-tab" + (t.path === activePath ? " active" : "");
      chip._path = t.path;
      if (el._dirty && el._dirty.has(t.path)) {
        const dirty = document.createElement("span");
        dirty.className = "zed-tab-dirty";
        dirty.title = "Unsaved changes (Ctrl+S to save)";
        chip.appendChild(dirty);
      }
      const label = document.createElement("span");
      label.textContent = t.name;
      const close = document.createElement("span");
      close.className = "zed-tab-close";
      close.textContent = "×";
      close.addEventListener("click", (ev) => {
        ev.stopPropagation();
        const p = t.path;
        if (el._dirty && el._dirty.has(p)) {
          showChoiceModal('"' + t.name + '" has unsaved changes.', [
            { label: "Cancel", kind: "modal-cancel" },
            { label: "Discard", kind: "modal-confirm", act: () => {
              send("ACTION id=" + w.id + " widget=" + wid + " op=discard value=" + encodeURIComponent(p));
              send("ACTION id=" + w.id + " widget=" + wid + " op=closetab value=" + encodeURIComponent(p));
            } },
            { label: "Save", kind: "modal-save", act: () => {
              send("ACTION id=" + w.id + " widget=" + wid + " op=save value=" + encodeURIComponent(p));
              send("ACTION id=" + w.id + " widget=" + wid + " op=closetab value=" + encodeURIComponent(p));
            } },
          ]);
        } else {
          send("ACTION id=" + w.id + " widget=" + wid + " op=closetab value=" + encodeURIComponent(p));
        }
      });
      chip.appendChild(label);
      chip.appendChild(close);
      chip.addEventListener("click", () => {
        send("ACTION id=" + w.id + " widget=" + wid + " op=switchtab value=" + encodeURIComponent(t.path));
      });
      bar.appendChild(chip);
    });
    // A "Debug" button on the toolbar: opens a debugger for the file currently open here.
    // Enabled only for .java files (the mini-compiler can build + gdb can debug those).
    const isJava = (activePath || "").endsWith(".java");
    const dbgBtn = document.createElement("button");
    dbgBtn.className = "zed-debug-btn";
    dbgBtn.textContent = "🐞 Debug";
    dbgBtn.title = isJava ? "Compile and debug this file with gdb"
                          : "Open a .java file to debug it";
    dbgBtn.disabled = !isJava;
    dbgBtn.addEventListener("click", (ev) => {
      ev.stopPropagation();
      send("ACTION id=" + w.id + " widget=" + wid + " op=debug");
    });
    bar.appendChild(dbgBtn);

    const foldBtn = document.createElement("button");
    foldBtn.className = "zed-tool-btn zed-fold-btn" + (el._foldStarts.size ? " active" : "");
    foldBtn.textContent = el._foldStarts.size ? "Unfold" : "Fold";
    foldBtn.title = "Toggle code folding (Ctrl+K Ctrl+0 / Ctrl+K Ctrl+J)";
    foldBtn.disabled = !el._foldable.size;
    foldBtn.addEventListener("click", (ev) => {
      ev.stopPropagation();
      el._toggleFoldAll();
    });
    bar.appendChild(foldBtn);

    const blameBtn = document.createElement("button");
    blameBtn.className = "zed-tool-btn" + (el._blameOn ? " active" : "");
    blameBtn.textContent = "Blame";
    blameBtn.title = "Toggle git blame for this file";
    blameBtn.addEventListener("click", (ev) => {
      ev.stopPropagation();
      el._toggleBlame();
    });
    bar.appendChild(blameBtn);

    const formatBtn = document.createElement("button");
    formatBtn.className = "zed-tool-btn";
    formatBtn.textContent = "Format";
    formatBtn.title = "Format this file (Ctrl+Shift+F)";
    formatBtn.addEventListener("click", (ev) => {
      ev.stopPropagation();
      el._format();
    });
    bar.appendChild(formatBtn);
  }

  const KEYWORDS = {
    c: ["int","char","float","double","void","if","else","for","while","return","struct","typedef",
        "static","const","unsigned","signed","long","short","sizeof","break","continue","switch",
        "case","default","do","goto","enum","union","volatile","extern","nil"],
    java: ["public","private","protected","class","interface","extends","implements","static","final",
        "void","int","long","double","float","boolean","char","new","return","if","else","for","while",
        "switch","case","break","continue","import","package","try","catch","finally","throw","throws",
        "this","super","null","true","false"],
    js: ["function","const","let","var","return","if","else","for","while","switch","case","break",
        "continue","class","extends","new","this","typeof","instanceof","import","export","default",
        "try","catch","finally","throw","async","await","null","undefined","true","false"],
    shell: ["if","then","else","fi","for","while","do","done","echo","exit","function","return"],
    text: [],
  };

  function blameTime(seconds) {
    const n = parseInt(seconds, 10);
    if (!n) return "";
    const diff = Date.now() / 1000 - n;
    if (diff < 60) return "now";
    if (diff < 3600) return Math.floor(diff / 60) + "m";
    if (diff < 86400) return Math.floor(diff / 3600) + "h";
    if (diff < 604800) return Math.floor(diff / 86400) + "d";
    return new Date(n * 1000).toLocaleDateString();
  }

  function parseBlame(raw) {
    const out = {};
    raw.split(";").filter(Boolean).forEach((entry) => {
      const parts = entry.split(",");
      if (parts.length < 5) return;
      const line = parseInt(parts[0], 10);
      if (!line) return;
      out[line] = {
        hash: parts[1],
        author: parts[2],
        time: parts[3],
        summary: parts[4],
      };
    });
    return out;
  }

  function braceStats(line, inBlock) {
    let opens = 0, closes = 0, i = 0;
    while (i < line.length) {
      if (inBlock) {
        const end = line.indexOf("*/", i);
        if (end === -1) return { delta: 0, inBlock: true };
        i = end + 2;
        inBlock = false;
        continue;
      }
      const c = line[i];
      if (c === "/" && line[i + 1] === "/") break;
      if (c === "/" && line[i + 1] === "*") { inBlock = true; i += 2; continue; }
      if (c === '"' || c === "'" || c === "`") {
        const quote = c;
        i++;
        while (i < line.length) {
          if (line[i] === "\\") { i += 2; continue; }
          if (line[i] === quote) { i++; break; }
          i++;
        }
        continue;
      }
      if (c === "{") opens++;
      else if (c === "}") closes++;
      i++;
    }
    return { delta: opens - closes, inBlock: inBlock };
  }

  function shellStats(line) {
    const code = line.replace(/(^|\s)#.*$/, "$1").trim();
    let opens = 0, closes = 0;
    if (/\bthen\b/.test(code) || /\bdo\b/.test(code) || /\bcase\b.*\bin\b/.test(code)) opens++;
    if (code.endsWith("{")) opens++;
    if (/^(fi|done|esac)\b/.test(code) || /^\}/.test(code)) closes++;
    return opens - closes;
  }

  function formatCode(code, lang) {
    const cLike = lang === "c" || lang === "java" || lang === "js";
    const shell = lang === "shell";
    const src = code.replace(/\r\n?/g, "\n");
    const hadTrailing = src.endsWith("\n");
    const lines = src.split("\n");
    if (hadTrailing) lines.pop();
    if (!cLike && !shell) {
      return lines.map((line) => line.replace(/\t/g, "  ").replace(/[ \t]+$/, "")).join("\n") +
        (hadTrailing ? "\n" : "");
    }
    const out = [];
    let indent = 0;
    let inBlock = false;
    lines.forEach((raw) => {
      const trimmed = raw.replace(/\t/g, "  ").replace(/[ \t]+$/, "").trim();
      if (!trimmed) {
        if (out.length && out[out.length - 1] !== "") out.push("");
        return;
      }
      let leading = 0;
      if (cLike) {
        for (let i = 0; i < trimmed.length; i++) {
          if (trimmed[i] === "}") leading++;
          else if (!/\s/.test(trimmed[i])) break;
        }
      } else if (/^(fi|done|esac|\})/.test(trimmed)) {
        leading = 1;
      }
      out.push("  ".repeat(Math.max(0, indent - leading)) + trimmed);
      const stats = cLike ? braceStats(trimmed, inBlock) : { delta: shellStats(trimmed), inBlock: false };
      inBlock = stats.inBlock;
      indent = Math.max(0, indent + stats.delta);
    });
    while (out.length && out[out.length - 1] === "") out.pop();
    return out.join("\n") + (hadTrailing ? "\n" : "");
  }

  function highlightCode(code, lang, lineTokens) {
    const kws = new Set(KEYWORDS[lang] || []);
    const cLike = lang === "c" || lang === "java" || lang === "js";
    let html = "";
    let i = 0;
    const n = code.length;
    // Line starts are only needed to match semantic tokens to identifiers.
    const lineStarts = [0];
    if (lineTokens) {
      for (let k = 0; k < n; k++) if (code[k] === "\n") lineStarts.push(k + 1);
    }
    let lineIdx = 0;
    const tokenClass = (start, length) => {
      if (!lineTokens) return "";
      while (lineIdx + 1 < lineStarts.length && lineStarts[lineIdx + 1] <= start) lineIdx++;
      const list = lineTokens.get(lineIdx + 1);
      if (!list) return "";
      const col = start - lineStarts[lineIdx];
      for (const token of list) {
        if (token.start === col && token.len === length && token.type) {
          return "tok-sem-" + token.type + (token.isStatic ? " tok-sem-static" : "");
        }
      }
      return "";
    };
    while (i < n) {
      const c = code[i];
      if (cLike && c === "/" && code[i + 1] === "/") {
        let j = i; while (j < n && code[j] !== "\n") j++;
        html += '<span class="tok-com">' + escapeHtml(code.slice(i, j)) + "</span>";
        i = j; continue;
      }
      if (cLike && c === "/" && code[i + 1] === "*") {
        let j = i + 2; while (j < n && !(code[j] === "*" && code[j + 1] === "/")) j++;
        j = Math.min(j + 2, n);
        html += '<span class="tok-com">' + escapeHtml(code.slice(i, j)) + "</span>";
        i = j; continue;
      }
      if (lang === "shell" && c === "#") {
        let j = i; while (j < n && code[j] !== "\n") j++;
        html += '<span class="tok-com">' + escapeHtml(code.slice(i, j)) + "</span>";
        i = j; continue;
      }
      if (c === '"' || c === "'") {
        let j = i + 1;
        while (j < n && code[j] !== c) { if (code[j] === "\\") j++; j++; }
        j = Math.min(j + 1, n);
        html += '<span class="tok-str">' + escapeHtml(code.slice(i, j)) + "</span>";
        i = j; continue;
      }
      if (lang === "c" && c === "#") {
        let j = i; while (j < n && code[j] !== "\n") j++;
        html += '<span class="tok-pre">' + escapeHtml(code.slice(i, j)) + "</span>";
        i = j; continue;
      }
      if (/[0-9]/.test(c)) {
        let j = i; while (j < n && /[0-9.xXa-fA-F]/.test(code[j])) j++;
        html += '<span class="tok-num">' + escapeHtml(code.slice(i, j)) + "</span>";
        i = j; continue;
      }
      if (/[A-Za-z_]/.test(c)) {
        let j = i; while (j < n && /[A-Za-z0-9_]/.test(code[j])) j++;
        const word = code.slice(i, j);
        const sem = tokenClass(i, word.length);
        if (sem) html += '<span class="' + sem + '">' + escapeHtml(word) + "</span>";
        else if (kws.has(word)) html += '<span class="tok-kw">' + escapeHtml(word) + "</span>";
        else if (code[j] === "(") html += '<span class="tok-fn">' + escapeHtml(word) + "</span>";
        else html += escapeHtml(word);
        i = j; continue;
      }
      html += escapeHtml(c);
      i++;
    }
    return html;
  }

  function toggleMaximize(w) {
    const btn = w.el.querySelector('[data-act="maximize"]');
    if (w.el.classList.contains("maximized")) {
      const pre = w._preZoom || { x: 40, y: 40, w: 680, h: 420 };
      w.el.classList.remove("maximized");
      if (btn) btn.textContent = "⛶";
      send("MOVE id=" + w.id + " x=" + pre.x + " y=" + pre.y);
      send("RESIZE id=" + w.id + " w=" + pre.w + " h=" + pre.h);
    } else {
      w._preZoom = { x: w.el.offsetLeft, y: w.el.offsetTop, w: w.el.offsetWidth, h: w.el.offsetHeight };
      const dw = desktop.clientWidth, dh = desktop.clientHeight;
      w.el.classList.add("maximized");
      if (btn) btn.textContent = "❐";
      send("MOVE id=" + w.id + " x=0 y=0");
      send("RESIZE id=" + w.id + " w=" + dw + " h=" + dh);
    }
    bringFront(w);
  }

  function bringFront(w) {
    wins.forEach((o) => o.el.classList.remove("active"));
    zTop++;
    w.el.style.zIndex = zTop;
    w.el.classList.add("active");
    renderTaskbar();
  }

  function wireWindow(w) {
    w.el.addEventListener("pointerdown", () => bringFront(w), true);

    // --- move (drag tag) ---
    let dragging = false, sx = 0, sy = 0, ox = 0, oy = 0;
    w.tag.addEventListener("pointerdown", (e) => {
      if (e.target.tagName === "BUTTON") return;
      dragging = true;
      w.tag.setPointerCapture(e.pointerId);
      sx = e.clientX; sy = e.clientY;
      ox = w.el.offsetLeft; oy = w.el.offsetTop;
    });
    w.tag.addEventListener("pointermove", (e) => {
      if (!dragging) return;
      const nx = Math.max(0, ox + (e.clientX - sx));
      const ny = Math.max(0, oy + (e.clientY - sy));
      w.el.style.left = nx + "px";
      w.el.style.top = ny + "px";
    });
    function endDrag() {
      if (!dragging) return;
      dragging = false;
      send("MOVE id=" + w.id + " x=" + w.el.offsetLeft + " y=" + w.el.offsetTop);
    }
    w.tag.addEventListener("pointerup", endDrag);
    w.tag.addEventListener("pointercancel", endDrag);

    // --- resize ---
    let resizing = false, rsx = 0, rsy = 0, ow = 0, oh = 0;
    w.resize.addEventListener("pointerdown", (e) => {
      resizing = true;
      w.resize.setPointerCapture(e.pointerId);
      rsx = e.clientX; rsy = e.clientY; ow = w.el.offsetWidth; oh = w.el.offsetHeight;
      e.stopPropagation();
    });
    w.resize.addEventListener("pointermove", (e) => {
      if (!resizing) return;
      const nw = Math.max(200, ow + (e.clientX - rsx));
      const nh = Math.max(140, oh + (e.clientY - rsy));
      w.el.style.width = nw + "px";
      w.el.style.height = nh + "px";
      e.stopPropagation();
    });
    function endResize() {
      if (!resizing) return;
      resizing = false;
      send("RESIZE id=" + w.id + " w=" + w.el.offsetWidth + " h=" + w.el.offsetHeight);
    }
    w.resize.addEventListener("pointerup", endResize);
    w.resize.addEventListener("pointercancel", endResize);

    // --- close / maximize ---
    w.tag.addEventListener("click", (e) => {
      const act = e.target.getAttribute("data-act");
      if (act === "close") requestCloseWindow(w);
      else if (act === "maximize") toggleMaximize(w);
      else if (act === "minimize") minimizeWindow(w);
    });

    // --- mouse into surface ---
    w.surface.addEventListener("pointerdown", (e) => {
      // Focusing an editable surface opens the on-screen keyboard on phones.
      w.surface.focus({ preventScroll: true });
      const r = w.surface.getBoundingClientRect();
      send("MOUSE id=" + w.id + " type=down x=" + Math.round(e.clientX - r.left) +
        " y=" + Math.round(e.clientY - r.top) + " button=" + e.button);
    });

    // --- keyboard into surface ---
    w.surface.addEventListener("keydown", (e) => {
      const mod = e.ctrlKey || e.metaKey;
      const key = e.key.toLowerCase();
      // Let the browser handle Ctrl/Cmd+C or +X when text is selected;
      // otherwise the terminal would swallow the native clipboard action.
      if (mod && (key === "c" || key === "x") && hasSelectionWithin(w.surface)) return;
      const passthrough = ["Enter", "Backspace", "Tab", "ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown"];
      if (passthrough.includes(e.key) || e.key.length === 1) {
        e.preventDefault();
        send("KEY id=" + w.id + " key=" + encodeURIComponent(e.key) +
          " shift=" + (e.shiftKey ? 1 : 0) + " ctrl=" + (e.ctrlKey ? 1 : 0) + " alt=" + (e.altKey ? 1 : 0));
      }
    });
  }

  /* ---------------- sweep-to-open + context menu ---------------- */
  let sweeping = false, ssx = 0, ssy = 0;
  desktop.addEventListener("pointerdown", (e) => {
    if (e.target !== desktop) return;
    sweeping = true; ssx = e.clientX; ssy = e.clientY;
    sweepHint.style.display = "block";
    positionSweep(ssx, ssy, ssx, ssy);
    desktop.setPointerCapture(e.pointerId);
  });
  desktop.addEventListener("pointermove", (e) => {
    if (!sweeping) return;
    positionSweep(ssx, ssy, e.clientX, e.clientY);
  });
  desktop.addEventListener("pointerup", (e) => {
    if (!sweeping) return;
    sweeping = false;
    sweepHint.style.display = "none";
    const rect = sweepHint._rect;
    hideMenu();
    if (rect && rect.w > 40 && rect.h > 40) openTypeMenu(e.clientX, e.clientY, rect);
  });

  function positionSweep(x0, y0, x1, y1) {
    const x = Math.min(x0, x1), yTop = Math.min(y0, y1);
    const w = Math.abs(x1 - x0), h = Math.abs(y1 - y0);
    const desktopTop = desktop.getBoundingClientRect().top;
    sweepHint.style.left = x + "px";
    sweepHint.style.top = yTop + "px";
    sweepHint.style.width = w + "px";
    sweepHint.style.height = h + "px";
    sweepHint._rect = { x, y: yTop - desktopTop, w, h };
  }

  function openTypeMenu(cx, cy, rect) {
    cmenu.innerHTML =
      '<div class="item" data-t="ide">Нов IDE</div>' +
      '<div class="item" data-t="zed">Нов Zed</div>' +
      '<div class="item" data-t="edit">Нов Edit (ascii)</div>' +
      '<div class="item" data-t="files">Нов Files</div>' +
      '<div class="item" data-t="term">Нов Term</div>' +
      '<div class="item" data-t="widgets">Нов Widgets</div>' +
      '<div class="item" data-t="git">Нов Git</div>' +
      '<div class="item" data-t="search">Нов Search</div>' +
      '<div class="item" data-t="chat">Нов Chat</div>' +
      '<div class="item" data-t="playground">Playground</div>' +
      '<div class="item" data-t="agents">Agents</div>' +
      '<div class="item" data-t="newproject">Нов Проект…</div>' +
      '<div class="item" data-t="debug">Debugger</div>';
    showMenuAt(cx, cy);
    cmenu.onclick = (e) => {
      const t = e.target.getAttribute("data-t");
      if (t) send("OPEN app=" + t + " x=" + Math.round(rect.x) + " y=" + Math.round(rect.y) +
        " w=" + Math.round(rect.w) + " h=" + Math.round(rect.h));
      hideMenu();
    };
  }

  function showMenuAt(cx, cy) {
    cmenu.style.display = "block";
    const mw = Math.max(160, cmenu.offsetWidth || 0);
    const mh = cmenu.offsetHeight || (cmenu.children.length * 32 + 8);
    let x = cx, y = cy;
    if (x + mw > window.innerWidth) x = window.innerWidth - mw - 6;
    if (y + mh > window.innerHeight) y = window.innerHeight - mh - 24;
    cmenu.style.left = Math.max(0, x) + "px";
    cmenu.style.top = Math.max(0, y) + "px";
  }
  function hideMenu() { cmenu.style.display = "none"; }
  document.addEventListener("pointerdown", (e) => {
    if (cmenu.style.display === "block" && !cmenu.contains(e.target)) hideMenu();
  });

  /* long-press on empty desktop == button-3 menu, for touch devices */
  (function attachLongPress(el, cb) {
    let timer = null, sx = 0, sy = 0;
    el.addEventListener("pointerdown", (e) => {
      if (e.target !== el) return;
      sx = e.clientX; sy = e.clientY;
      timer = setTimeout(() => cb(e.clientX, e.clientY), 480);
    });
    el.addEventListener("pointermove", (e) => {
      if (Math.abs(e.clientX - sx) > 8 || Math.abs(e.clientY - sy) > 8) clearTimeout(timer);
    });
    el.addEventListener("pointerup", () => clearTimeout(timer));
    el.addEventListener("contextmenu", (e) => { e.preventDefault(); cb(e.clientX, e.clientY); });
  })(desktop, (cx, cy) => {
    if (sweeping) return;
    const desktopTop = desktop.getBoundingClientRect().top;
    openTypeMenu(cx, cy, { x: cx - 34, y: cy - desktopTop - 34, w: 360, h: 260 });
  });

  /* ---------------- App launcher: shared list for desktop icons + sidebar ---------------- */
  const APP_LAUNCHER = [
    { app: "ide", icon: "▣", label: "IDE" },
    { app: "zed", icon: "📝", label: "Zed" },
    { app: "term", icon: "⌨️", label: "Term" },
    { app: "files", icon: "📁", label: "Files" },
    { app: "git", icon: "⎇", label: "Git" },
    { app: "search", icon: "🔍", label: "Search" },
    { app: "chat", icon: "💬", label: "Chat" },
    { app: "widgets", icon: "🧩", label: "Widgets" },
    { app: "designer", icon: "🎨", label: "Designer" },
    { app: "playground", icon: "▶️", label: "Playground" },
    { app: "agents", icon: "📊", label: "Agents" },
    { app: "newproject", icon: "✨", label: "New Project" },
    { app: "debug", icon: "🐞", label: "Debugger" },
  ];

  function launchApp(appName, i) {
    if (typeof i !== "number" || i < 0) i = 0;
    const isIde = appName === "ide";
    const isDesigner = appName === "designer";
    const big = isIde || isDesigner || appName === "newproject" || appName === "debug" || appName === "playground" || appName === "agents";
    let w = isIde ? 1100 : isDesigner ? 1100 : big ? 560 : 380;
    let h = isIde ? 720 : isDesigner ? 700 : big ? 440 : 280;
    let x = 40 + (i % 5) * 24, y = 30 + (i % 5) * 24;
    if (isDesigner) { x = 40; y = 40; w = 1180; }
    send("OPEN app=" + appName + " x=" + x + " y=" + y + " w=" + w + " h=" + h);
  }

  const DESKTOP_POS_KEY = "rio-desktop-icon-positions-v1";

  function loadDesktopPositions() {
    try {
      const parsed = JSON.parse(localStorage.getItem(DESKTOP_POS_KEY) || "{}");
      return parsed && typeof parsed === "object" ? parsed : {};
    } catch (e) {
      return {};
    }
  }

  function saveDesktopPositions(box) {
    const out = {};
    box.querySelectorAll(".desktop-icon").forEach((el) => {
      out[el.dataset.app] = {
        x: Math.round(parseFloat(el.style.left) || 0),
        y: Math.round(parseFloat(el.style.top) || 0)
      };
    });
    try { localStorage.setItem(DESKTOP_POS_KEY, JSON.stringify(out)); } catch (e) { }
  }

  function desktopLayoutMetrics() {
    const narrow = window.innerWidth <= 760;
    return { padX: narrow ? 8 : 14, padY: narrow ? 10 : 18, gap: narrow ? 4 : 8 };
  }

  function placeDesktopIcon(el, box, x, y) {
    const maxX = Math.max(0, box.clientWidth - el.offsetWidth);
    const maxY = Math.max(0, box.clientHeight - el.offsetHeight);
    el.style.left = Math.max(0, Math.min(x, maxX)) + "px";
    el.style.top = Math.max(0, Math.min(y, maxY)) + "px";
  }

  function snapDesktopIcon(el, box, x, y) {
    const { padX, padY, gap } = desktopLayoutMetrics();
    const stepX = el.offsetWidth + gap;
    const stepY = el.offsetHeight + gap;
    return {
      x: padX + Math.round((x - padX) / stepX) * stepX,
      y: padY + Math.round((y - padY) / stepY) * stepY,
    };
  }

  function defaultDesktopPositions(box, icons) {
    const { padX, padY, gap } = desktopLayoutMetrics();
    const iconW = icons.length ? icons[0].offsetWidth : 72;
    const iconH = icons.reduce((h, el) => Math.max(h, el.offsetHeight), 0) || 80;
    const rows = Math.max(1, Math.floor((box.clientHeight - padY * 2 + gap) / (iconH + gap)));
    const maxCols = Math.max(1, Math.floor((box.clientWidth - padX * 2 + gap) / (iconW + gap)));
    const cols = Math.min(maxCols, Math.max(1, Math.ceil(icons.length / rows)));
    return icons.map((el, i) => {
      const col = Math.min(cols - 1, Math.floor(i / rows));
      const row = i % rows;
      return { x: padX + col * (iconW + gap), y: padY + row * (iconH + gap) };
    });
  }

  function makeDesktopIconDraggable(el, box, item, index) {
    let pointer = null, startX = 0, startY = 0, originX = 0, originY = 0, moved = false;

    el.addEventListener("pointerdown", (e) => {
      if (e.pointerType === "mouse" && e.button !== 0) return;
      pointer = e.pointerId;
      startX = e.clientX;
      startY = e.clientY;
      originX = parseFloat(el.style.left) || 0;
      originY = parseFloat(el.style.top) || 0;
      moved = false;
      el.classList.add("dragging");
      try { el.setPointerCapture(e.pointerId); } catch (err) { }
      e.preventDefault();
    });

    el.addEventListener("pointermove", (e) => {
      if (pointer === null || e.pointerId !== pointer) return;
      const dx = e.clientX - startX;
      const dy = e.clientY - startY;
      if (!moved && Math.abs(dx) + Math.abs(dy) < 4) return;
      moved = true;
      placeDesktopIcon(el, box, originX + dx, originY + dy);
      e.preventDefault();
    });

    function finish(e, shouldLaunch) {
      if (pointer === null || (e && e.pointerId !== pointer)) return;
      try { el.releasePointerCapture(pointer); } catch (err) { }
      pointer = null;
      el.classList.remove("dragging");
      if (moved) {
        const snapped = snapDesktopIcon(el, box, parseFloat(el.style.left) || 0, parseFloat(el.style.top) || 0);
        placeDesktopIcon(el, box, snapped.x, snapped.y);
        saveDesktopPositions(box);
      } else if (shouldLaunch) launchApp(item.app, index);
    }

    el.addEventListener("pointerup", (e) => finish(e, true));
    el.addEventListener("pointercancel", (e) => finish(e, false));
  }

  function renderDesktopIcons() {
    const box = document.getElementById("desktop-icons");
    if (!box) return;
    const saved = loadDesktopPositions();
    const icons = APP_LAUNCHER.map((item, i) => {
      const el = document.createElement("div");
      el.className = "desktop-icon";
      el.dataset.app = item.app;
      el.innerHTML = '<div class="glyph">' + item.icon + '</div><div class="caption">' + item.label + "</div>";
      makeDesktopIconDraggable(el, box, item, i);
      box.appendChild(el);
      return el;
    });
    const defaults = defaultDesktopPositions(box, icons);
    icons.forEach((el, i) => {
      const p = saved[el.dataset.app];
      const hasSaved = p && typeof p.x === "number" && typeof p.y === "number";
      placeDesktopIcon(el, box, hasSaved ? p.x : defaults[i].x, hasSaved ? p.y : defaults[i].y);
    });
  }
  function resetDesktopIcons() {
    try { localStorage.removeItem(DESKTOP_POS_KEY); } catch (e) { }
    renderDesktopIcons();
  }
  renderDesktopIcons();

  let desktopResizeTimer = null;
  window.addEventListener("resize", () => {
    clearTimeout(desktopResizeTimer);
    desktopResizeTimer = setTimeout(() => {
      renderDesktopIcons();
      wins.forEach((w) => applyLayout(w));
      document.querySelectorAll(".zed-editor").forEach((ed) => {
        if (ed._syncEditorSize) ed._syncEditorSize();
        if (ed._syncScroll) ed._syncScroll();
      });
    }, 150);
  });

  /* ---------------- Sidebar drawer (hamburger menu) ---------------- */
  const sidebarEl = document.getElementById("sidebar");
  const sidebarBackdrop = document.getElementById("sidebar-backdrop");
  function openSidebar() {
    sidebarEl.classList.add("open");
    sidebarBackdrop.classList.add("open");
  }
  function closeSidebar() {
    sidebarEl.classList.remove("open");
    sidebarBackdrop.classList.remove("open");
  }
  const menuBtn = document.getElementById("menubtn");
  if (menuBtn) menuBtn.addEventListener("click", openSidebar);
  if (sidebarBackdrop) sidebarBackdrop.addEventListener("click", closeSidebar);

  const sidebarNav = document.getElementById("sidebar-nav");
  if (sidebarNav) {
    APP_LAUNCHER.forEach((item, i) => {
      const btn = document.createElement("button");
      btn.className = "sidebar-item";
      btn.textContent = item.icon + "  " + item.label;
      btn.addEventListener("click", () => {
        launchApp(item.app, i);
        closeSidebar();
      });
      sidebarNav.appendChild(btn);
    });
  }
  const sidebarShortcuts = document.getElementById("sidebar-shortcuts");
  if (sidebarShortcuts) {
    sidebarShortcuts.addEventListener("click", () => {
      closeSidebar();
      showShortcuts();
    });
  }

  const sidebarTheme = document.getElementById("sidebar-theme");
  if (sidebarTheme) {
    sidebarTheme.addEventListener("click", () => {
      applyTheme(currentTheme() === "dark" ? "light" : "dark");
      closeSidebar();
    });
  }

  const sidebarExport = document.getElementById("sidebar-export");
  if (sidebarExport) {
    sidebarExport.addEventListener("click", () => {
      window.location.href = "export?pass=" + encodeURIComponent(currentPass);
      closeSidebar();
    });
  }

  const shortcutsBtn = document.getElementById("shortcutsbtn");
  if (shortcutsBtn) shortcutsBtn.addEventListener("click", () => showShortcuts());

  /* ---------------- Top menu bar (File / Edit / View / Go / Run) ---------------- */
  // The bar used to be decorative; these dropdowns wire each item to an existing
  // capability (OPEN/CLOSE/KEY/RESIZE commands, the sidebar, theme, export, window focus).

  // The window the user is currently working in: the one marked active, else the last.
  function activeWin() {
    let found = null;
    wins.forEach((w) => { if (w.el.classList.contains("active")) found = w; });
    if (!found) wins.forEach((w) => { found = w; });  // fall back to the last opened
    return found;
  }

  function appLauncherIndex(app) {
    const i = APP_LAUNCHER.findIndex((a) => a.app === app);
    return i < 0 ? 0 : i;
  }

  // Send a Ctrl/Shift key chord to the active window (Edit-menu actions).
  function sendKeyToActive(key, ctrl, shift) {
    const w = activeWin();
    if (!w) return;
    bringFront(w);
    send("KEY id=" + w.id + " key=" + encodeURIComponent(key) +
      " shift=" + (shift ? 1 : 0) + " ctrl=" + (ctrl ? 1 : 0) + " alt=0");
    if (w.surface) try { w.surface.focus({ preventScroll: true }); } catch (e) {}
  }

  // Arrange all open windows in a simple grid (View -> Tile).
  function tileWindows() {
    const list = [];
    wins.forEach((w) => { if (!w.minimized) list.push(w); });
    if (list.length === 0) return;
    const cols = Math.ceil(Math.sqrt(list.length));
    const rows = Math.ceil(list.length / cols);
    const area = document.getElementById("desktop");
    const W = (area ? area.clientWidth : window.innerWidth) || 1000;
    const H = (area ? area.clientHeight : window.innerHeight - 110) || 600;
    const cw = Math.max(240, Math.floor(W / cols) - 12);
    const ch = Math.max(160, Math.floor(H / rows) - 12);
    list.forEach((w, i) => {
      const x = 8 + (i % cols) * (cw + 8);
      const y = 8 + Math.floor(i / cols) * (ch + 8);
      w.el.style.left = x + "px";
      w.el.style.top = y + "px";
      send("MOVE id=" + w.id + " x=" + x + " y=" + y);
      send("RESIZE id=" + w.id + " w=" + cw + " h=" + ch);
    });
  }

  function focusWindow(id) {
    const w = wins.get(String(id)) || wins.get(id);
    if (w) bringFront(w);
  }

  function focusNextWindow() {
    const ids = [];
    wins.forEach((w) => ids.push(w.id));
    if (ids.length === 0) return;
    const active = activeWin();
    const cur = active ? ids.indexOf(active.id) : -1;
    focusWindow(ids[(cur + 1) % ids.length]);
  }

  // Each top-level menu returns its items fresh on open (so Go lists current windows).
  const MENUS = {
    file: () => {
      const recent = (recentWorkspaces || []).slice(0, 8).map((p) => ({
        label: (p === workspaceRoot ? "✓ " : "  ") + p,
        icon: "📂",
        act: () => openRecentWorkspace(p),
      }));
      const items = [
        { label: "Open Folder / Switch Workspace…", icon: "📁", act: () => requestWorkspaceSwitch() },
      ];
      if (recent.length) {
        items.push({ sep: true });
        items.push({ label: "Recent workspaces", icon: "🕘", disabled: true, act: () => {} });
        recent.forEach((r) => items.push(r));
      }
      items.push(
        { sep: true },
        { label: "New Terminal", icon: "⌨️", act: () => launchApp("term", appLauncherIndex("term")) },
        { label: "New Files window", icon: "📁", act: () => launchApp("files", appLauncherIndex("files")) },
        { label: "New Editor", icon: "📝", act: () => launchApp("zed", appLauncherIndex("zed")) },
        { label: "New Git panel", icon: "⎇", act: () => launchApp("git", appLauncherIndex("git")) },
        { sep: true },
        { label: "New IDE workbench", icon: "▣", act: () => launchApp("ide", appLauncherIndex("ide")) },
        { label: "Playground", icon: "▶️", act: () => launchApp("playground", appLauncherIndex("playground")) },
        { label: "Agents (profiler/GC/trace)", icon: "📊", act: () => launchApp("agents", appLauncherIndex("agents")) },
        { label: "New Project…", icon: "✨", act: () => launchApp("newproject", appLauncherIndex("newproject")) },
        { label: "Debugger", icon: "🐞", act: () => launchApp("debug", appLauncherIndex("debug")) },
        { sep: true },
        { label: "Export workspace (.zip)", icon: "⬇️",
          act: () => { window.location.href = "export?pass=" + encodeURIComponent(currentPass); } },
        { sep: true },
        { label: "Close window", icon: "✕", key: "Ctrl+W", need: "win",
          act: () => { const w = activeWin(); if (w) requestCloseWindow(w); } },
      );
      return items;
    },
    edit: () => [
      { label: "Undo", icon: "↶", key: "Ctrl+Z", need: "win", act: () => sendKeyToActive("z", true, false) },
      { label: "Redo", icon: "↷", key: "Ctrl+Y", need: "win", act: () => sendKeyToActive("y", true, false) },
      { sep: true },
      { label: "Cut", icon: "✂", key: "Ctrl+X", need: "win", act: () => sendKeyToActive("x", true, false) },
      { label: "Copy", icon: "⧉", key: "Ctrl+C", need: "win", act: () => copySelectionOrSend() },
      { label: "Paste", icon: "📋", key: "Ctrl+V", need: "win", act: () => sendKeyToActive("v", true, false) },
      { label: "Select all", icon: "▦", key: "Ctrl+A", need: "win", act: () => sendKeyToActive("a", true, false) },
      { sep: true },
      { label: "Format document", icon: "{}", key: "Ctrl+Shift+F", need: "win",
        act: () => withActiveEditor((el) => el._format()) },
    ],
    view: () => [
      { label: "Toggle sidebar", icon: "☰", act: () => openSidebar() },
      { label: "Tile windows", icon: "▦", need: "win", act: () => tileWindows() },
      { label: "Reset desktop icons", icon: "⌗", act: () => resetDesktopIcons() },
      { label: "Focus next window", icon: "⇥", key: "Alt+Tab", need: "win", act: () => focusNextWindow() },
      { sep: true },
      { label: "Fold at cursor", icon: "▸", need: "win",
        act: () => withActiveEditor((el) => el._foldAtCursor()) },
      { label: "Unfold at cursor", icon: "▾", need: "win",
        act: () => withActiveEditor((el) => el._unfoldAtCursor()) },
      { label: "Toggle code folding", icon: "▸", need: "win",
        act: () => withActiveEditor((el) => el._toggleFoldAll()) },
      { label: "Toggle git blame", icon: "⎇", need: "win",
        act: () => withActiveEditor((el) => el._toggleBlame()) },
      { sep: true },
      { label: "Toggle theme", icon: "🌗",
        act: () => applyTheme(currentTheme() === "dark" ? "light" : "dark") },
      { label: "Keyboard shortcuts", icon: "⌨️", key: "?", act: () => showShortcuts() },
    ],
    go: () => {
      const items = [{ label: "Focus next window", icon: "⇥", need: "win", act: () => focusNextWindow() }];
      const open = [];
      wins.forEach((w) => open.push(w));
      if (open.length) {
        items.push({ sep: true });
        items.push({ heading: "Open windows" });
        open.forEach((w) => {
          const name = (w.label && w.label.textContent || "window").split("  [")[0];
          items.push({ label: name, icon: "▸", act: () => focusWindow(w.id) });
        });
      }
      return items;
    },
    run: () => APP_LAUNCHER.map((a) => (
      { label: a.label, icon: a.icon, act: () => launchApp(a.app, appLauncherIndex(a.app)) }
    )),
  };

  let openMenuName = null;
  let dropdownEl = null;

  function closeMenu() {
    if (dropdownEl) { dropdownEl.remove(); dropdownEl = null; }
    document.querySelectorAll(".menubar span.open").forEach((s) => s.classList.remove("open"));
    openMenuName = null;
  }

  function wsReady() { return typeof ws !== "undefined" && ws && ws.readyState === WebSocket.OPEN; }

  function openMenu(name, anchor) {
    const builder = MENUS[name];
    if (!builder) return;
    openMenuItems(builder(), anchor);
    anchor.classList.add("open");
    openMenuName = name;
  }

  function openMenuItems(items, anchor) {
    closeMenu();
    const dd = document.createElement("div");
    dd.className = "menu-dropdown open";
    const hasWin = wins.size > 0 && wsReady();
    items.forEach((item) => {
      if (item.sep) { const d = document.createElement("div"); d.className = "menu-sep"; dd.appendChild(d); return; }
      if (item.heading) { const h = document.createElement("div"); h.className = "menu-label"; h.textContent = item.heading; dd.appendChild(h); return; }
      const b = document.createElement("button");
      b.className = "menu-item";
      b.innerHTML = '<span class="mi-icon">' + (item.icon || "") + "</span><span>" +
        item.label + "</span>" + (item.key ? '<span class="mi-key">' + item.key + "</span>" : "");
      const blocked = (item.need === "win" && !hasWin) || (!wsReady() && item.need) || item.disabled;
      if (blocked) b.disabled = true;
      else b.addEventListener("click", () => { closeMenu(); item.act(); });
      dd.appendChild(b);
    });
    document.body.appendChild(dd);
    const r = anchor.getBoundingClientRect();
    dd.style.left = Math.max(4, Math.min(r.left, window.innerWidth - dd.offsetWidth - 6)) + "px";
    dd.style.top = (r.bottom + 2) + "px";
    dropdownEl = dd;
  }

  document.querySelectorAll(".menubar .menu-top").forEach((span) => {
    const name = span.dataset.menu;
    span.addEventListener("click", (e) => {
      e.stopPropagation();
      if (openMenuName === name) closeMenu(); else openMenu(name, span);
    });
    // Hover-to-switch once a menu is already open (classic desktop menu behaviour).
    span.addEventListener("mouseenter", () => { if (openMenuName && openMenuName !== name) openMenu(name, span); });
  });
  document.addEventListener("click", (e) => {
    if (dropdownEl && !dropdownEl.contains(e.target) && !e.target.closest(".menubar")) closeMenu();
  });
  document.addEventListener("keydown", (e) => { if (e.key === "Escape") closeMenu(); });

  /* ---------------- Taskbar: switch between open windows without dragging ---------------- */
  function renderTaskbar() {
    const box = document.getElementById("taskbar-items");
    if (!box) return;
    box.innerHTML = "";
    wins.forEach((w) => {
      const chip = document.createElement("div");
      chip.className = "taskbar-chip" + (w.el.classList.contains("active") ? " active" : "") +
        (w.minimized ? " minimized" : "");
      chip.textContent = (w.label.textContent || "window").split("  [")[0];
      chip.addEventListener("click", () => {
        if (w.minimized) restoreWindow(w);
        else bringFront(w);
      });
      box.appendChild(chip);
    });
  }

  function restoreWindow(w) {
    w.minimized = false;
    w.el.classList.remove("minimized");
    bringFront(w);
    renderTaskbar();
  }

  function minimizeWindow(w) {
    w.minimized = true;
    w.el.classList.add("minimized");
    renderTaskbar();
  }

  const taskbarHome = document.getElementById("taskbar-home");
  if (taskbarHome) {
    taskbarHome.addEventListener("click", () => {
      // "show desktop": minimize every currently visible window
      wins.forEach((w) => {
        if (!w.minimized) minimizeWindow(w);
      });
    });
  }

  /* ---------------- Command palette (Ctrl/Cmd+Shift+P) & fuzzy file finder (Ctrl/Cmd+P) ---------------- */
  /* ---------------- Confirm modal (used before destructive actions like Replace All) ---------------- */
  // Generic modal shell: a single bare .modalbox container that each caller
  // (showConfirmModal, showShortcuts) fully rebuilds on every open, so there's
  // no stale structure/listeners left over from a previous, differently-shaped use.
  let modalEl = null;
  function ensureModal() {
    if (modalEl) return modalEl;
    modalEl = document.createElement("div");
    modalEl.id = "confirmmodal";
    modalEl.innerHTML = '<div class="modalbox"></div>';
    document.body.appendChild(modalEl);
    modalEl.addEventListener("pointerdown", (e) => {
      if (e.target === modalEl) closeModal();
    });
    return modalEl;
  }
  function closeModal() {
    if (modalEl) modalEl.style.display = "none";
  }
  function showConfirmModal(message, onYes) {
    const m = ensureModal();
    const box = m.querySelector(".modalbox");
    box.innerHTML =
      '<div class="modal-msg"></div>' +
      '<div class="modal-actions">' +
        '<button class="modal-cancel" type="button">Cancel</button>' +
        '<button class="modal-confirm" type="button">Confirm</button>' +
      "</div>";
    box.querySelector(".modal-msg").textContent = message;
    box.querySelector(".modal-confirm").addEventListener("click", () => {
      closeModal();
      onYes();
    });
    box.querySelector(".modal-cancel").addEventListener("click", closeModal);
    m.style.display = "flex";
  }

  // Same modal shell, but with any number of buttons (e.g. Cancel / Discard / Save).
  function showChoiceModal(message, choices) {
    const m = ensureModal();
    const box = m.querySelector(".modalbox");
    box.innerHTML = '<div class="modal-msg"></div><div class="modal-actions"></div>';
    box.querySelector(".modal-msg").textContent = message;
    const actions = box.querySelector(".modal-actions");
    choices.forEach((c) => {
      const b = document.createElement("button");
      b.type = "button";
      b.className = c.kind || "modal-cancel";
      b.textContent = c.label;
      b.addEventListener("click", () => {
        closeModal();
        if (c.act) c.act();
      });
      actions.appendChild(b);
    });
    m.style.display = "flex";
  }

  function showShortcuts() {
    const m = ensureModal();
    const box = m.querySelector(".modalbox");
    const rows = [
      ["Ctrl/Cmd + P", "Go to file"],
      ["Ctrl/Cmd + Shift + P", "Command palette"],
      ["Ctrl/Cmd + Shift + F", "Format the current editor document"],
      ["Ctrl/Cmd + S", "Save the current editor file"],
      ["Ctrl/Cmd + Shift + [", "Fold the block at the cursor"],
      ["Ctrl/Cmd + Shift + ]", "Unfold the block at the cursor"],
      ["Ctrl/Cmd + K, Ctrl+0", "Fold all blocks"],
      ["Ctrl/Cmd + K, Ctrl+J", "Unfold all blocks"],
      ["Tab (in editor)", "Insert 2 spaces"],
      ["( [ { \" \u2019", "Auto-close pairs"],
      ["\u26f6 button", "Maximize / restore a window"],
      ["Esc", "Close this dialog / any overlay"],
    ];
    let html = '<div class="modal-msg shortcuts-title">Keyboard shortcuts</div><div class="shortcuts-list">';
    rows.forEach(([k, d]) => {
      html += '<div class="shortcut-row"><span class="shortcut-keys">' + escapeHtml(k) +
        '</span><span class="shortcut-desc">' + escapeHtml(d) + "</span></div>";
    });
    html += '</div><div class="modal-actions"><button class="modal-cancel" type="button">Close</button></div>';
    box.innerHTML = html;
    box.querySelector(".modal-cancel").addEventListener("click", closeModal);
    m.style.display = "flex";
  }

  let overlayEl = null;
  function ensureOverlay() {
    if (overlayEl) return overlayEl;
    overlayEl = document.createElement("div");
    overlayEl.id = "cmdoverlay";
    overlayEl.innerHTML =
      '<div class="cmdbox">' +
        '<input class="cmdinput" type="text" spellcheck="false">' +
        '<div class="cmdlist"></div>' +
      "</div>";
    document.body.appendChild(overlayEl);
    overlayEl.addEventListener("pointerdown", (e) => {
      if (e.target === overlayEl) closeOverlay();
    });
    return overlayEl;
  }
  function closeOverlay() {
    if (overlayEl) overlayEl.style.display = "none";
  }

  const COMMANDS = [
    { label: "New IDE workbench", run: () => send("OPEN app=ide x=40 y=40 w=1100 h=720") },
    { label: "New Zed window", run: () => send("OPEN app=zed x=60 y=60 w=680 h=420") },
    { label: "New Terminal", run: () => send("OPEN app=term x=60 y=60 w=700 h=220") },
    { label: "New Files browser", run: () => send("OPEN app=files x=60 y=60 w=260 h=340") },
    { label: "New Git panel", run: () => send("OPEN app=git x=60 y=60 w=560 h=400") },
    { label: "New Search panel", run: () => send("OPEN app=search x=60 y=60 w=520 h=420") },
    { label: "New Widgets demo", run: () => send("OPEN app=widgets x=60 y=60 w=380 h=280") },
    { label: "Format document", run: () => withActiveEditor((el) => el._format()) },
    { label: "Fold at cursor", run: () => withActiveEditor((el) => el._foldAtCursor()) },
    { label: "Unfold at cursor", run: () => withActiveEditor((el) => el._unfoldAtCursor()) },
    { label: "Fold all", run: () => withActiveEditor((el) => el._foldAll()) },
    { label: "Unfold all", run: () => withActiveEditor((el) => el._unfoldAll(true)) },
    { label: "Toggle code folding", run: () => withActiveEditor((el) => el._toggleFoldAll()) },
    { label: "Toggle git blame", run: () => withActiveEditor((el) => el._toggleBlame()) },
    { label: "Debug current file", run: () => withActiveEditor((el, win, wid) => send("ACTION id=" + win.id + " widget=" + wid + " op=debug")) },
    { label: "Run to cursor", run: () => withActiveEditor((el, win, wid) => {
        const ta = el._ta;
        if (!ta) return;
        const before = ta.value.substring(0, ta.selectionStart);
        const viewLine = before.split("\n").length;
        const item = el._viewItems[viewLine - 1];
        const line = item ? item.line : viewLine;
        send("ACTION id=" + win.id + " widget=" + wid + " op=runtocursor value=" + line);
      }) },
    { label: "Go to file... (Ctrl+P)", run: () => openFuzzyFinder() },
    { label: "Keyboard shortcuts", run: () => showShortcuts() },
  ];

  function openCommandPalette() {
    const ov = ensureOverlay();
    ov.style.display = "flex";
    const input = ov.querySelector(".cmdinput");
    const list = ov.querySelector(".cmdlist");
    input.value = "";
    input.placeholder = "type a command...";
    function render(filter) {
      const f = filter.toLowerCase();
      list.innerHTML = "";
      COMMANDS.filter((c) => c.label.toLowerCase().indexOf(f) !== -1).forEach((c) => {
        const row = document.createElement("div");
        row.className = "cmdrow";
        row.textContent = c.label;
        row.addEventListener("click", () => {
          c.run();
          closeOverlay();
        });
        list.appendChild(row);
      });
    }
    input.oninput = () => render(input.value);
    render("");
    setTimeout(() => input.focus(), 0);
  }

  function findZedWindow() {
    let active = null, any = null;
    wins.forEach((win) => {
      if (!win.domWidgets) return;
      win.domWidgets.forEach((elw) => {
        if (elw.classList && elw.classList.contains("zed-editor")) {
          any = win;
          if (win.el.classList.contains("active")) active = win;
        }
      });
    });
    return active || any;
  }

  function findWidgetIdOfType(win, type) {
    let found = "";
    if (!win || !win.domWidgets) return found;
    win.domWidgets.forEach((elw, wid) => {
      if (elw._rwType === type) found = wid;
    });
    return found;
  }

  function withActiveEditor(fn) {
    const win = findZedWindow();
    if (!win) return;
    const wid = findWidgetIdOfType(win, "codeeditor");
    const el = win.domWidgets.get(wid);
    if (el) fn(el, win, wid);
  }

  // ---- declarative button hotkeys (describe field hotkey="F5" etc.) ----
  function hotkeyCombo(e) {
    const k = e.key;
    if (!/^F\d+$/.test(k) && k.length !== 1) return "";
    let combo = "";
    if (e.ctrlKey || e.metaKey) combo += "Ctrl+";
    if (e.altKey) combo += "Alt+";
    if (e.shiftKey) combo += "Shift+";
    return combo + (k.length === 1 ? k.toUpperCase() : k);
  }

  function fireHotkey(e) {
    const combo = hotkeyCombo(e);
    if (!combo) return false;
    let activeBtn = null, anyBtn = null;
    wins.forEach((win) => {
      if (!win.domWidgets) return;
      win.domWidgets.forEach((elw) => {
        if (elw._rwType === "button" && elw._hotkey === combo && !elw.disabled) {
          if (win.el.classList.contains("active")) activeBtn = elw;
          else if (!anyBtn) anyBtn = elw;
        }
      });
    });
    const btn = activeBtn || anyBtn;
    if (!btn) return false;
    e.preventDefault();
    btn.click();
    return true;
  }

  // ---- small editor context menu (gutter: breakpoint / run-to-cursor) ----
  function showEditorContextMenu(x, y, items) {
    const old = document.querySelector(".zed-ctxmenu");
    if (old) old.remove();
    const menu = document.createElement("div");
    menu.className = "zed-ctxmenu";
    items.forEach((it) => {
      const b = document.createElement("button");
      b.type = "button";
      b.className = "zed-ctxmenu-item";
      b.textContent = it.label;
      b.addEventListener("click", () => { menu.remove(); it.run(); });
      menu.appendChild(b);
    });
    menu.style.left = x + "px";
    menu.style.top = y + "px";
    document.body.appendChild(menu);
    setTimeout(() => {
      const close = (ev) => {
        if (!menu.contains(ev.target)) { menu.remove(); document.removeEventListener("pointerdown", close, true); }
      };
      document.addEventListener("pointerdown", close, true);
    }, 0);
  }

  function collectAllFiles() {
    let files = [];
    wins.forEach((win) => {
      if (!win.domWidgets) return;
      win.domWidgets.forEach((elw) => {
        if (elw.classList && elw.classList.contains("zed-filetree") && elw._entries) {
          files = elw._entries.filter((en) => !en.dir);
        }
      });
    });
    return files;
  }

  function fuzzyScore(text, query) {
    text = text.toLowerCase();
    query = query.toLowerCase();
    if (!query) return 0;
    let ti = 0, score = 0;
    for (let qi = 0; qi < query.length; qi++) {
      const idx = text.indexOf(query[qi], ti);
      if (idx === -1) return -1;
      score += idx - ti;
      ti = idx + 1;
    }
    return score;
  }

  function openFuzzyFinder() {
    const ov = ensureOverlay();
    ov.style.display = "flex";
    const input = ov.querySelector(".cmdinput");
    const list = ov.querySelector(".cmdlist");
    const files = collectAllFiles();
    input.value = "";
    input.placeholder = files.length ? "go to file..." : "open a Zed window first";
    function render(filter) {
      list.innerHTML = "";
      files
        .map((f) => ({ f, score: fuzzyScore(f.name, filter) }))
        .filter((x) => x.score !== -1)
        .sort((a, b) => a.score - b.score)
        .slice(0, 30)
        .forEach(({ f }) => {
          const row = document.createElement("div");
          row.className = "cmdrow";
          row.textContent = f.name + "   " + f.path;
          row.addEventListener("click", () => {
            const target = findZedWindow();
            const editorId = findWidgetIdOfType(target, "codeeditor");
            if (target && editorId !== "") {
              send("ACTION id=" + target.id + " widget=" + editorId + " op=open value=" + encodeURIComponent(f.path));
            } else {
              send("OPEN app=zed x=60 y=60 w=680 h=420");
            }
            closeOverlay();
          });
          list.appendChild(row);
        });
    }
    input.oninput = () => render(input.value);
    render("");
    setTimeout(() => input.focus(), 0);
  }

  document.addEventListener("keydown", (e) => {
    const k = e.key.toLowerCase();
    const overlayOpen = overlayEl && overlayEl.style.display !== "none";
    if ((e.ctrlKey || e.metaKey) && e.shiftKey && k === "p") {
      e.preventDefault();
      openCommandPalette();
    } else if ((e.ctrlKey || e.metaKey) && !e.shiftKey && k === "p") {
      e.preventDefault();
      openFuzzyFinder();
    } else if (e.key === "Escape" && overlayOpen) {
      closeOverlay();
    } else if (!overlayOpen) {
      fireHotkey(e);
    }
  });
  // Small stable surface for plugins (see window.RioPlugins above).
  window.RioCore = { createWidgetEl, applyWidgetState, applyInlineStyle, parseKv, send };
})();
