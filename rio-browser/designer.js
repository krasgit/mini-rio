/*
 * Visual designer widgets for rio: designcanvas, widgetbox, propertygrid.
 *
 * Loaded after rio.js. They plug in through window.RioPlugins (see createWidgetEl in rio.js), so the
 * core file only has a two-line hook. The server owns the document: these widgets draw what they are
 * told, run mouse gestures locally for responsiveness, and report the result with ACTION messages.
 *
 * The canvas draws every child with the real rio widget renderer (RioCore.createWidgetEl), which makes
 * the design identical to what the generated UI will look like.
 */
(function () {
  "use strict";
  const core = window.RioCore;
  if (!core) return;
  const plugins = (window.RioPlugins = window.RioPlugins || {});
  const SOH = "\u0001";
  const HANDLES = ["nw", "n", "ne", "e", "se", "s", "sw", "w"];
  const DRAG_THRESHOLD = 3;
  const MAXPX = 4000;

  function dec(s) {
    try { return decodeURIComponent(s || ""); } catch (e) { return s || ""; }
  }
  function clamp(v, lo, hi) { return Math.max(lo, Math.min(hi, v)); }
  function el(tag, cls, text) {
    const e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text !== undefined) e.textContent = text;
    return e;
  }
  function sendOp(st, op, value) {
    core.send("ACTION id=" + st.w.id + " widget=" + st.wid + " op=" + op + " value=" + encodeURIComponent(value));
  }

  /* =====================================================================================
   * designcanvas
   * ===================================================================================== */

  const MENU = [
    ["Cut", "cut", "Ctrl+X"], ["Copy", "copy", "Ctrl+C"], ["Paste", "paste", "Ctrl+V"],
    ["Delete", "delete", "Del"], ["Duplicate", "duplicate", "Ctrl+D"], null,
    ["Bring to front", "front", ""], ["Send to back", "back", ""], null,
    ["Align left", "align-left", ""], ["Align right", "align-right", ""],
    ["Align top", "align-top", ""], ["Align bottom", "align-bottom", ""],
    ["Center horizontally", "align-hcenter", ""], ["Center vertically", "align-vcenter", ""],
    ["Same width", "same-width", ""], ["Same height", "same-height", ""],
    ["Distribute horizontally", "dist-h", ""], ["Distribute vertically", "dist-v", ""], null,
    ["Lay out horizontally", "layout-h", "Ctrl+1"], ["Lay out vertically", "layout-v", "Ctrl+2"],
    ["Lay out in a grid", "layout-grid", "Ctrl+5"], ["Break layout", "layout-break", "Ctrl+0"], null,
    ["Select all", "select-all", "Ctrl+A"], ["Preview", "preview", "F4"]
  ];

  function createCanvas(w, wid) {
    const root = el("div", "dz-root");
    root.tabIndex = 0;
    const scroll = el("div", "dz-scroll");
    const sheet = el("div", "dz-sheet");
    const bar = el("div", "dz-titlebar");
    const title = el("span", "dz-title");
    const dims = el("span", "dz-dims");
    bar.appendChild(title); bar.appendChild(dims);
    const form = el("div", "dz-form");
    const ghost = el("div", "dz-ghost");
    const band = el("div", "dz-band");
    const tip = el("div", "dz-tip");
    form.appendChild(ghost); form.appendChild(band); form.appendChild(tip);
    ["e", "s", "se"].forEach((d) => {
      const h = el("div", "dz-fh dz-fh-" + d);
      h.dataset.fh = d;
      form.appendChild(h);
    });
    sheet.appendChild(bar); sheet.appendChild(form);
    scroll.appendChild(sheet); root.appendChild(scroll);

    const st = {
      w, wid, root, scroll, form, ghost, band, tip, title, dims, bar,
      items: new Map(), sel: [], gesture: null, edit: null, menu: null,
      grid: 8, snap: true, preview: false, formW: 480, formH: 320,
      fakeW: { id: -1, domWidgets: new Map() }
    };
    root._dz = st;
    bind(st);
    return root;
  }

  function snapV(st, v, alt) {
    if (!st.snap || alt) return Math.round(v);
    return Math.round(v / st.grid) * st.grid;
  }

  function pointIn(st, e) {
    const r = st.form.getBoundingClientRect();
    return { x: e.clientX - r.left, y: e.clientY - r.top };
  }

  function parseItems(raw) {
    const out = [];
    if (!raw) return out;
    raw.split(";").forEach((entry) => {
      if (!entry) return;
      const f = entry.split(SOH);
      out.push({
        id: parseInt(f[0], 10), x: parseInt(f[1], 10) || 0, y: parseInt(f[2], 10) || 0,
        w: parseInt(f[3], 10) || 0, h: parseInt(f[4], 10) || 0,
        minW: parseInt(f[5], 10) || 1, minH: parseInt(f[6], 10) || 1,
        name: dec(f[7]), type: dec(f[8]), editable: f[9] === "1", text: dec(f[10]), line: dec(f[11]),
        parent: parseInt(f[12], 10) || 0, container: f[13] === "1",
        layout: dec(f[14]) || "none", managed: f[15] === "1"
      });
    });
    return out;
  }

  /* Fit a real rio widget element into its wrapper box. */
  function fit(wel, type) {
    const s = wel.style;
    s.position = "absolute"; s.left = "0"; s.top = "0"; s.width = "100%"; s.height = "100%";
    s.boxSizing = "border-box"; s.margin = "0";
    if (type === "divider") { s.height = "0"; s.top = "50%"; }
    if (type === "label") { s.display = "block"; s.overflow = "hidden"; s.lineHeight = "1.3"; }
    if (type === "button") wel._confirmMsg = "";
  }

  function buildItemWidget(st, wrap, item) {
    const sp = item.line.indexOf(" ");
    const wtype = sp < 0 ? item.line : item.line.slice(0, sp);
    const wkv = core.parseKv(sp < 0 ? "" : item.line.slice(sp + 1));
    if (wrap._el) wrap._el.remove();
    const fakeWid = -1 - item.id;
    const wel = core.createWidgetEl(wtype, st.fakeW, fakeWid);
    core.applyInlineStyle(wel, wkv.style);
    core.applyWidgetState(wel, wtype, wkv, st.fakeW, fakeWid);
    fit(wel, wtype);
    wrap.insertBefore(wel, wrap.firstChild);
    wrap._el = wel;
    wrap._line = item.line;
  }

  function makeWrap(st, id) {
    const wrap = el("div", "dz-item");
    wrap.dataset.id = String(id);
    HANDLES.forEach((h) => {
      const d = el("div", "dz-h dz-h-" + h);
      d.dataset.h = h;
      wrap.appendChild(d);
    });
    return wrap;
  }

  function markSelection(st, ids) {
    const set = new Set(ids);
    st.items.forEach((wrap, id) => {
      wrap.classList.toggle("sel", set.has(id));
      wrap.classList.toggle("primary", ids.length > 0 && ids[ids.length - 1] === id);
      wrap.classList.toggle("multi", set.has(id) && ids.length > 1);
    });
    st.form.classList.toggle("dz-selected", ids.length === 0 && !st.preview);
  }

  function applyCanvas(root, wkv, w, wid) {
    const st = root._dz;
    st.w = w; st.wid = wid;
    if (st.gesture) return; // the server echo of an older state must not fight a drag in progress
    st.formW = parseInt(wkv.formw, 10) || 480;
    st.formH = parseInt(wkv.formh, 10) || 320;
    st.grid = Math.max(1, parseInt(wkv.grid, 10) || 8);
    st.snap = wkv.snap === "1";
    st.preview = wkv.preview === "1";
    const showGrid = wkv.showgrid === "1";
    st.title.textContent = dec(wkv.title);
    st.dims.textContent = st.formW + " × " + st.formH;
    st.bar.style.width = st.formW + "px";
    st.form.style.width = st.formW + "px";
    st.form.style.height = st.formH + "px";
    st.form.classList.toggle("dz-grid", showGrid && !st.preview);
    st.form.style.backgroundSize = st.grid + "px " + st.grid + "px";
    root.classList.toggle("dz-preview", st.preview);
    st.form.classList.toggle("dz-has-layout", (dec(wkv.formlayout) || "none") !== "none");
    st.sel = wkv.sel ? wkv.sel.split(",").map((n) => parseInt(n, 10)).filter((n) => !isNaN(n)) : [];

    const data = parseItems(wkv.items);
    const seen = new Set();
    data.forEach((item) => {
      seen.add(item.id);
      let wrap = st.items.get(item.id);
      if (!wrap) {
        wrap = makeWrap(st, item.id);
        st.items.set(item.id, wrap);
        st.form.insertBefore(wrap, st.ghost);
      }
      wrap._d = item;
      wrap.classList.toggle("dz-container", item.container);
      wrap.classList.toggle("dz-has-layout", item.layout !== "none");
      wrap.classList.toggle("dz-managed", item.managed);
      wrap.style.left = item.x + "px"; wrap.style.top = item.y + "px";
      wrap.style.width = item.w + "px"; wrap.style.height = item.h + "px";
      wrap.title = item.name + " (" + item.type + ")";
      if (wrap._line !== item.line) buildItemWidget(st, wrap, item);
    });
    st.items.forEach((wrap, id) => {
      if (!seen.has(id)) { wrap.remove(); st.items.delete(id); }
    });
    // z-order: the DOM order of the wrappers must equal the order sent by the server
    let inOrder = true;
    const current = Array.prototype.filter.call(st.form.children, (c) => c.classList.contains("dz-item"));
    if (current.length !== data.length) inOrder = false;
    else for (let i = 0; i < data.length; i++) if (current[i] !== st.items.get(data[i].id)) { inOrder = false; break; }
    if (!inOrder) data.forEach((item) => st.form.insertBefore(st.items.get(item.id), st.ghost));
    markSelection(st, st.sel);
  }

  /* ---------- gestures ---------- */

  function setTip(st, text, x, y) {
    st.tip.textContent = text;
    st.tip.style.display = "block";
    st.tip.style.left = (x + 14) + "px";
    st.tip.style.top = (y + 14) + "px";
  }
  function hideTip(st) { st.tip.style.display = "none"; }

  function selectLocal(st, ids, send) {
    st.sel = ids.slice();
    markSelection(st, st.sel);
    if (send) sendOp(st, "select", ids.join(","));
  }

  function onDown(st, e) {
    if (st.preview || e.button !== 0) return;
    closeMenu(st);
    closeEdit(st, true);
    st.root.focus({ preventScroll: true });
    const t = e.target;
    const pt = pointIn(st, e);
    const fh = t.closest(".dz-fh");
    const hh = t.closest(".dz-h");
    const wrap = t.closest(".dz-item");
    let g = null;
    if (fh) {
      g = { kind: "form", dir: fh.dataset.fh, start: pt, w: st.formW, h: st.formH };
    } else if (hh && wrap && !wrap._d.managed) {
      const id = parseInt(wrap.dataset.id, 10);
      if (!st.sel.includes(id)) selectLocal(st, [id], true);
      const d = wrap._d;
      g = { kind: "resize", dir: hh.dataset.h, start: pt, id, orig: { x: d.x, y: d.y, w: d.w, h: d.h }, min: { w: d.minW, h: d.minH }, moved: false };
    } else if (wrap) {
      const id = parseInt(wrap.dataset.id, 10);
      // Clicking a tab of a TabWidget switches the page shown in the designer (like Qt Designer).
      if (wrap._d.type === "TabWidget" && wrap._el) {
        const chips = wrap._el.querySelectorAll(".rw-tab-chip");
        for (let i = 0; i < chips.length; i++) {
          const r = chips[i].getBoundingClientRect();
          if (e.clientX >= r.left && e.clientX < r.right && e.clientY >= r.top && e.clientY < r.bottom) {
            if (!chips[i].classList.contains("active")) sendOp(st, "tab", id + ":" + i);
            break;
          }
        }
      }
      const additive = e.shiftKey || e.ctrlKey || e.metaKey;
      const was = st.sel.includes(id);
      let ids = st.sel.slice();
      if (additive) { if (!was) ids.push(id); }
      else if (!was) ids = [id];
      if (ids.join() !== st.sel.join()) selectLocal(st, ids, true);
      // The dragged widgets are the selected roots; everything inside them follows along.
      const sel = new Set(ids);
      const isInSel = (d) => { for (let p = d.parent; p; ) { if (sel.has(p)) return true; const pw = st.items.get(p); p = pw ? pw._d.parent : 0; } return false; };
      const roots = ids.filter((i) => { const w2 = st.items.get(i); return w2 && !isInSel(w2._d); });
      const moving = new Set(roots);
      let grew = true;
      while (grew) {
        grew = false;
        st.items.forEach((w2, i) => { if (!moving.has(i) && moving.has(w2._d.parent)) { moving.add(i); grew = true; } });
      }
      const orig = new Map(), rootBoxes = new Map();
      moving.forEach((i) => { const w2 = st.items.get(i); orig.set(i, { x: w2._d.x, y: w2._d.y, w: w2._d.w, h: w2._d.h }); });
      roots.forEach((i) => rootBoxes.set(i, orig.get(i)));
      g = { kind: "move", start: pt, primary: id, orig, roots: rootBoxes, moving, moved: false, toggleOff: additive && was, additive };
    } else {
      g = { kind: "band", start: pt, additive: e.shiftKey || e.ctrlKey || e.metaKey, base: st.sel.slice(), moved: false, hits: [] };
    }
    st.gesture = g;
    // Listen on the document for the whole gesture: pointer capture is not reliable when the pointer
    // leaves the form, and a gesture that never sees its pointerup would stay stuck.
    const mv = (ev) => onMove(st, ev);
    const up = (ev) => { stopTracking(); endGesture(st, ev, false); };
    const cancel = (ev) => { stopTracking(); endGesture(st, ev, true); };
    const stopTracking = () => {
      document.removeEventListener("pointermove", mv, true);
      document.removeEventListener("pointerup", up, true);
      document.removeEventListener("pointercancel", cancel, true);
      g.stop = null;
    };
    g.stop = stopTracking;
    document.addEventListener("pointermove", mv, true);
    document.addEventListener("pointerup", up, true);
    document.addEventListener("pointercancel", cancel, true);
    e.preventDefault();
  }

  function onMove(st, e) {
    const g = st.gesture;
    if (!g) return;
    const pt = pointIn(st, e);
    const rx = pt.x - g.start.x, ry = pt.y - g.start.y;
    if (g.kind !== "form" && !g.moved) {
      if (Math.abs(rx) < DRAG_THRESHOLD && Math.abs(ry) < DRAG_THRESHOLD) return;
      g.moved = true;
      st.root.classList.add("dz-dragging");
    }
    const alt = e.altKey;
    if (g.kind === "move") {
      const o = g.orig.get(g.primary);
      let dx = snapV(st, o.x + rx, alt) - o.x;
      let dy = snapV(st, o.y + ry, alt) - o.y;
      let minX = Infinity, minY = Infinity;
      g.orig.forEach((b) => { minX = Math.min(minX, b.x); minY = Math.min(minY, b.y); });
      dx = Math.max(dx, -minX); dy = Math.max(dy, -minY);
      g.dx = dx; g.dy = dy; g.end = pt;
      markDropTarget(st, g, pt);
      g.orig.forEach((b, id) => {
        const wrap = st.items.get(id);
        wrap.style.left = (b.x + dx) + "px"; wrap.style.top = (b.y + dy) + "px";
      });
      setTip(st, (o.x + dx) + ", " + (o.y + dy), pt.x, pt.y);
    } else if (g.kind === "resize") {
      const b = resizeBox(st, g, rx, ry, alt);
      g.box = b;
      const wrap = st.items.get(g.id);
      wrap.style.left = b.x + "px"; wrap.style.top = b.y + "px";
      wrap.style.width = b.w + "px"; wrap.style.height = b.h + "px";
      setTip(st, b.w + " × " + b.h, pt.x, pt.y);
    } else if (g.kind === "form") {
      let nw = g.w, nh = g.h;
      if (g.dir.indexOf("e") >= 0) nw = clamp(snapV(st, g.w + rx, alt), 40, MAXPX);
      if (g.dir.indexOf("s") >= 0) nh = clamp(snapV(st, g.h + ry, alt), 40, MAXPX);
      g.size = { w: nw, h: nh };
      st.form.style.width = nw + "px"; st.form.style.height = nh + "px";
      st.dims.textContent = nw + " × " + nh;
      st.bar.style.width = nw + "px";
    } else if (g.kind === "band") {
      const x1 = Math.min(g.start.x, pt.x), y1 = Math.min(g.start.y, pt.y);
      const x2 = Math.max(g.start.x, pt.x), y2 = Math.max(g.start.y, pt.y);
      st.band.style.display = "block";
      st.band.style.left = x1 + "px"; st.band.style.top = y1 + "px";
      st.band.style.width = (x2 - x1) + "px"; st.band.style.height = (y2 - y1) + "px";
      g.hits = [];
      st.items.forEach((wrap, id) => {
        const d = wrap._d;
        if (d.x < x2 && d.x + d.w > x1 && d.y < y2 && d.y + d.h > y1) g.hits.push(id);
      });
      const shown = g.additive ? Array.from(new Set(g.base.concat(g.hits))) : g.hits;
      markSelection(st, shown);
    }
  }

  function resizeBox(st, g, rx, ry, alt) {
    const o = g.orig, dir = g.dir;
    let x = o.x, y = o.y, w = o.w, h = o.h;
    if (dir.indexOf("e") >= 0) w = snapV(st, o.x + o.w + rx, alt) - o.x;
    if (dir.indexOf("s") >= 0) h = snapV(st, o.y + o.h + ry, alt) - o.y;
    if (dir.indexOf("w") >= 0) { const left = Math.max(0, snapV(st, o.x + rx, alt)); w = o.x + o.w - left; x = left; }
    if (dir.indexOf("n") >= 0) { const top = Math.max(0, snapV(st, o.y + ry, alt)); h = o.y + o.h - top; y = top; }
    if (w < g.min.w) { if (dir.indexOf("w") >= 0) x = o.x + o.w - g.min.w; w = g.min.w; }
    if (h < g.min.h) { if (dir.indexOf("n") >= 0) y = o.y + o.h - g.min.h; h = g.min.h; }
    return { x: clamp(x, 0, MAXPX), y: clamp(y, 0, MAXPX), w: clamp(w, g.min.w, MAXPX), h: clamp(h, g.min.h, MAXPX) };
  }

  function endGesture(st, e, cancelled) {
    const g = st.gesture;
    if (!g) return;
    st.gesture = null;
    if (g.stop) g.stop();
    st.root.classList.remove("dz-dragging");
    hideTip(st);
    st.band.style.display = "none";
    if (cancelled) { revert(st, g); return; }
    markDropTarget(st, null, null);
    if (g.kind === "move") {
      if (g.moved && (g.dx || g.dy)) {
        const parts = [];
        g.roots.forEach((b, id) => parts.push(id + ":" + (b.x + g.dx) + ":" + (b.y + g.dy) + ":" + b.w + ":" + b.h));
        const p = g.end || g.start;
        sendOp(st, "move", Math.round(p.x) + ":" + Math.round(p.y) + "|" + parts.join(";"));
      } else if (g.moved) {
        revert(st, g);
      } else if (g.toggleOff) {
        selectLocal(st, st.sel.filter((i) => i !== g.primary), true);
      } else if (!g.additive && st.sel.length > 1) {
        selectLocal(st, [g.primary], true);
      }
    } else if (g.kind === "resize") {
      if (g.moved && g.box) sendOp(st, "geom", g.id + ":" + g.box.x + ":" + g.box.y + ":" + g.box.w + ":" + g.box.h);
    } else if (g.kind === "form") {
      if (g.size && (g.size.w !== g.w || g.size.h !== g.h)) sendOp(st, "form", g.size.w + ":" + g.size.h);
    } else if (g.kind === "band") {
      if (g.moved) {
        const ids = g.additive ? Array.from(new Set(g.base.concat(g.hits))) : g.hits;
        selectLocal(st, ids, true);
      } else if (!g.additive) {
        selectLocal(st, [], true);
      }
    }
  }

  /* The container a drag/drop at pt would land in: the topmost container under the point, not being moved. */
  function containerAt(st, pt, exclude) {
    let best = null;
    st.items.forEach((wrap, id) => {
      const d = wrap._d;
      if (!d.container || (exclude && exclude.has(id))) return;
      if (pt.x >= d.x && pt.x < d.x + d.w && pt.y >= d.y && pt.y < d.y + d.h) best = wrap; // later = higher
    });
    return best;
  }

  function markDropTarget(st, g, pt) {
    const target = g && pt ? containerAt(st, pt, g.moving) : null;
    st.items.forEach((wrap) => wrap.classList.toggle("dz-drop", wrap === target));
    st.form.classList.toggle("dz-drop-form", !!g && !target);
  }

  /* Put the DOM back to the last state the server sent (used by Escape and by no-op drags). */
  function revert(st, g) {
    if (g.kind === "move") {
      g.orig.forEach((b, id) => { const w2 = st.items.get(id); if (w2) { w2.style.left = b.x + "px"; w2.style.top = b.y + "px"; } });
    } else if (g.kind === "resize") {
      const w2 = st.items.get(g.id), o = g.orig;
      if (w2) { w2.style.left = o.x + "px"; w2.style.top = o.y + "px"; w2.style.width = o.w + "px"; w2.style.height = o.h + "px"; }
    } else if (g.kind === "form") {
      st.form.style.width = g.w + "px"; st.form.style.height = g.h + "px";
      st.dims.textContent = g.w + " × " + g.h;
      st.bar.style.width = g.w + "px";
    } else if (g.kind === "band") {
      markSelection(st, st.sel);
    }
  }

  /* ---------- in-place text editing ---------- */

  function closeEdit(st, commit) {
    const ed = st.edit;
    if (!ed) return;
    st.edit = null;
    const v = ed.input.value;
    ed.input.remove();
    if (commit && v !== ed.text) sendOp(st, "edit", ed.id + ":" + v);
  }

  function startEdit(st, id) {
    const wrap = st.items.get(id);
    if (!wrap || !wrap._d.editable) return;
    closeEdit(st, true);
    const d = wrap._d;
    const multi = d.type === "TextBlock";
    const input = el(multi ? "textarea" : "input", "dz-edit");
    input.value = d.text;
    input.style.left = d.x + "px"; input.style.top = d.y + "px";
    input.style.width = Math.max(60, d.w) + "px"; input.style.height = Math.max(22, d.h) + "px";
    st.form.appendChild(input);
    st.edit = { id, text: d.text, input };
    input.addEventListener("keydown", (ev) => {
      ev.stopPropagation();
      if (ev.key === "Escape") { ev.preventDefault(); closeEdit(st, false); st.root.focus({ preventScroll: true }); }
      else if (ev.key === "Enter" && !(multi && ev.shiftKey)) { ev.preventDefault(); closeEdit(st, true); st.root.focus({ preventScroll: true }); }
    });
    input.addEventListener("blur", () => closeEdit(st, true));
    input.addEventListener("pointerdown", (ev) => ev.stopPropagation());
    input.focus(); input.select();
  }

  /* ---------- context menu ---------- */

  function closeMenu(st) {
    if (st.menu) { st.menu.remove(); st.menu = null; }
  }

  function openMenu(st, e) {
    closeMenu(st);
    const m = el("div", "dz-menu");
    MENU.forEach((it) => {
      if (!it) { m.appendChild(el("div", "dz-menu-sep")); return; }
      const row = el("div", "dz-menu-item");
      row.appendChild(el("span", "", it[0]));
      if (it[2]) row.appendChild(el("span", "dz-menu-hint", it[2]));
      row.addEventListener("click", () => { closeMenu(st); sendOp(st, "cmd", it[1]); st.root.focus({ preventScroll: true }); });
      m.appendChild(row);
    });
    document.body.appendChild(m);
    const r = m.getBoundingClientRect();
    m.style.left = Math.max(0, Math.min(e.clientX, window.innerWidth - r.width - 4)) + "px";
    m.style.top = Math.max(0, Math.min(e.clientY, window.innerHeight - r.height - 4)) + "px";
    st.menu = m;
    const off = (ev) => {
      if (m.contains(ev.target)) return;
      closeMenu(st);
      document.removeEventListener("pointerdown", off, true);
    };
    document.addEventListener("pointerdown", off, true);
    document.addEventListener("keydown", function esc(ev) {
      if (ev.key === "Escape") { closeMenu(st); document.removeEventListener("keydown", esc, true); }
    }, true);
  }

  /* ---------- keyboard ---------- */

  function onKey(st, e) {
    const k = e.key;
    // In preview the widgets are live and may hold focus; Escape and F4 must still get you out.
    if (st.preview && e.target !== st.root) {
      if (k === "Escape" || k === "F4") { e.preventDefault(); e.stopPropagation(); sendOp(st, "key", "f4"); st.root.focus({ preventScroll: true }); }
      return;
    }
    if (e.target !== st.root) return;
    if (st.gesture) {
      if (k === "Escape") { e.preventDefault(); endGesture(st, null, true); }
      return;
    }
    const ctrl = e.ctrlKey || e.metaKey;
    if (st.preview) {
      if (k === "Escape" || k === "F4") { e.preventDefault(); e.stopPropagation(); sendOp(st, "key", "f4"); }
      return;
    }
    let handled = true;
    if (k.indexOf("Arrow") === 0) {
      if (!st.sel.length) return;
      const step = e.shiftKey ? st.grid : 1;
      let dx = 0, dy = 0;
      if (k === "ArrowLeft") dx = -step; else if (k === "ArrowRight") dx = step;
      else if (k === "ArrowUp") dy = -step; else dy = step;
      sendOp(st, "nudge", ctrl ? "0:0:" + dx + ":" + dy : dx + ":" + dy + ":0:0");
    } else if (k === "Delete" || k === "Backspace") {
      sendOp(st, "cmd", "delete");
    } else if (k === "Escape") {
      if (st.sel.length) selectLocal(st, [], true); else handled = false;
    } else if (k === "F2" || k === "Enter") {
      if (st.sel.length) startEdit(st, st.sel[st.sel.length - 1]); else handled = false;
    } else if (k === "F4") {
      sendOp(st, "key", "f4");
    } else if (ctrl && (k === "1" || k === "2" || k === "5" || k === "0")) {
      sendOp(st, "key", "ctrl+" + k);
    } else if (ctrl && k.length === 1 && "zycxvdas".indexOf(k.toLowerCase()) >= 0) {
      sendOp(st, "key", "ctrl+" + (e.shiftKey ? "shift+" : "") + k.toLowerCase());
    } else {
      handled = false;
    }
    if (handled) { e.preventDefault(); e.stopPropagation(); }
  }

  /* ---------- drag and drop from the widget box ---------- */

  function hideGhost(st) {
    st.ghost.style.display = "none";
    st.items.forEach((wrap) => wrap.classList.remove("dz-drop"));
  }

  function bind(st) {
    const f = st.form;
    f.addEventListener("pointerdown", (e) => onDown(st, e));
    f.addEventListener("dblclick", (e) => {
      if (st.preview) return;
      const wrap = e.target.closest(".dz-item");
      if (wrap) startEdit(st, parseInt(wrap.dataset.id, 10));
    });
    f.addEventListener("contextmenu", (e) => {
      e.preventDefault();
      if (st.preview) return;
      const wrap = e.target.closest(".dz-item");
      if (wrap) {
        const id = parseInt(wrap.dataset.id, 10);
        if (!st.sel.includes(id)) selectLocal(st, [id], true);
      } else if (st.sel.length) {
        selectLocal(st, [], true);
      }
      openMenu(st, e);
    });
    f.addEventListener("dragover", (e) => {
      const d = window.__rioDrag;
      if (!d || st.preview) return;
      e.preventDefault();
      e.dataTransfer.dropEffect = "copy";
      const pt = pointIn(st, e);
      const x = Math.max(0, snapV(st, pt.x, e.altKey)), y = Math.max(0, snapV(st, pt.y, e.altKey));
      const target = containerAt(st, pt, null);
      st.items.forEach((wrap) => wrap.classList.toggle("dz-drop", wrap === target));
      st.ghost.style.display = "block";
      st.ghost.style.left = x + "px"; st.ghost.style.top = y + "px";
      st.ghost.style.width = (d.w || 80) + "px"; st.ghost.style.height = (d.h || 24) + "px";
    });
    f.addEventListener("dragleave", (e) => {
      if (!e.relatedTarget || !f.contains(e.relatedTarget)) hideGhost(st);
    });
    f.addEventListener("drop", (e) => {
      const d = window.__rioDrag;
      hideGhost(st);
      if (!d || st.preview) return;
      e.preventDefault();
      const pt = pointIn(st, e);
      const x = Math.max(0, snapV(st, pt.x, e.altKey)), y = Math.max(0, snapV(st, pt.y, e.altKey));
      window.__rioDrag = null;
      sendOp(st, "drop", d.type + ":" + x + ":" + y);
      st.root.focus({ preventScroll: true });
    });
    st.root.addEventListener("keydown", (e) => onKey(st, e));
    st.root.addEventListener("blur", () => { if (st.gesture) endGesture(st, null, true); });
  }

  plugins.designcanvas = { create: createCanvas, apply: applyCanvas };

  /* =====================================================================================
   * widgetbox
   * ===================================================================================== */

  function createBox(w, wid) {
    const root = el("div", "wb-root");
    const filter = el("input", "wb-filter");
    filter.type = "search"; filter.placeholder = "Filter";
    const list = el("div", "wb-list");
    root.appendChild(filter); root.appendChild(list);
    const st = { w, wid, root, filter, list, cache: null, collapsed: new Set() };
    root._wb = st;
    filter.addEventListener("input", () => filterBox(st));
    return root;
  }

  function filterBox(st) {
    const q = st.filter.value.trim().toLowerCase();
    st.list.querySelectorAll(".wb-group").forEach((g) => {
      let any = false;
      g.querySelectorAll(".wb-entry").forEach((row) => {
        const hit = !q || row.dataset.label.toLowerCase().indexOf(q) >= 0;
        row.style.display = hit ? "" : "none";
        if (hit) any = true;
      });
      g.style.display = any ? "" : "none";
      g.classList.toggle("collapsed", !q && st.collapsed.has(g.dataset.group));
    });
  }

  function applyBox(root, wkv, w, wid) {
    const st = root._wb;
    st.w = w; st.wid = wid;
    const raw = wkv.entries || "";
    if (st.cache === raw) return;
    st.cache = raw;
    st.list.innerHTML = "";
    const groups = new Map();
    raw.split(";").forEach((entry) => {
      if (!entry) return;
      const f = entry.split(SOH);
      const e = { type: dec(f[0]), label: dec(f[1]), icon: dec(f[2]), group: dec(f[3]), tip: dec(f[4]),
                  w: parseInt(f[5], 10) || 80, h: parseInt(f[6], 10) || 24 };
      if (!groups.has(e.group)) groups.set(e.group, []);
      groups.get(e.group).push(e);
    });
    groups.forEach((entries, group) => {
      const g = el("div", "wb-group");
      g.dataset.group = group;
      const head = el("div", "wb-head", group);
      head.addEventListener("click", () => {
        if (st.collapsed.has(group)) st.collapsed.delete(group); else st.collapsed.add(group);
        filterBox(st);
      });
      g.appendChild(head);
      entries.forEach((e) => {
        const row = el("div", "wb-entry");
        row.dataset.label = e.label;
        row.draggable = true;
        row.title = (e.tip ? e.tip + "\n" : "") + "Drag onto the form, or double-click to add";
        row.appendChild(el("span", "wb-icon", e.icon));
        row.appendChild(el("span", "wb-label", e.label));
        row.addEventListener("dragstart", (ev) => {
          window.__rioDrag = { type: e.type, w: e.w, h: e.h };
          ev.dataTransfer.effectAllowed = "copy";
          ev.dataTransfer.setData("application/x-rio-widget", e.type);
          ev.dataTransfer.setData("text/plain", e.type);
        });
        row.addEventListener("dragend", () => { window.__rioDrag = null; });
        row.addEventListener("dblclick", () => sendOp(st, "add", e.type));
        g.appendChild(row);
      });
      st.list.appendChild(g);
    });
    filterBox(st);
  }

  plugins.widgetbox = { create: createBox, apply: applyBox };

  /* =====================================================================================
   * propertygrid
   * ===================================================================================== */

  function createGrid(w, wid) {
    const root = el("div", "pg-root");
    const head = el("div", "pg-title");
    const body = el("div", "pg-body");
    root.appendChild(head); root.appendChild(body);
    root._pg = { w, wid, root, head, body, struct: null, editors: new Map(), collapsed: new Set(), target: "" };
    return root;
  }

  function colorHex(v) { return /^#[0-9a-fA-F]{6}$/.test(v) ? v : "#000000"; }

  function makeEditor(st, row) {
    const commit = (value) => sendOp(st, "set", st.target + SOH + row.key + SOH + value);
    let main, input;
    if (row.kind === "BOOL") {
      input = el("input"); input.type = "checkbox";
      input.addEventListener("change", () => { input._reset = true; commit(input.checked ? "true" : "false"); });
      main = input;
    } else if (row.kind === "CHOICE") {
      input = el("select", "pg-input");
      row.choices.forEach((c) => { const o = el("option", "", c); o.value = c; input.appendChild(o); });
      input.addEventListener("change", () => { input._reset = true; commit(input.value); });
      main = input;
    } else {
      input = el("input", "pg-input");
      if (row.kind === "INT") { input.type = "number"; input.step = "1"; input.min = row.min; input.max = row.max; }
      else input.type = "text";
      input.spellcheck = false;
      input.addEventListener("change", () => { input._reset = true; commit(input.value); });
      input.addEventListener("keydown", (e) => {
        e.stopPropagation();
        if (e.key === "Enter") input.blur();
        else if (e.key === "Escape") { input._reset = true; input.blur(); }
      });
      main = input;
      if (row.kind === "COLOR") {
        const wrap = el("div", "pg-color");
        const sw = el("input", "pg-swatch"); sw.type = "color";
        sw.addEventListener("input", () => { input.value = sw.value; });
        sw.addEventListener("change", () => { input._reset = true; input.value = sw.value; commit(sw.value); });
        wrap.appendChild(sw); wrap.appendChild(input);
        main = wrap;
        input._swatch = sw;
      }
    }
    return { main, input, kind: row.kind };
  }

  function setEditorValue(ed, value) {
    const input = ed.input;
    if (ed.kind === "BOOL") input.checked = value === "true";
    else input.value = value;
    if (input._swatch) input._swatch.value = colorHex(value);
  }

  function applyGrid(root, wkv, w, wid) {
    const st = root._pg;
    st.w = w; st.wid = wid;
    st.target = dec(wkv.target);
    st.head.textContent = dec(wkv.title) || "Properties";
    const rows = [];
    (wkv.rows || "").split(";").forEach((entry) => {
      if (!entry) return;
      const f = entry.split(SOH);
      rows.push({ key: dec(f[0]), label: dec(f[1]), group: dec(f[2]), kind: f[3], value: dec(f[4]),
                  min: parseInt(f[5], 10), max: parseInt(f[6], 10),
                  choices: (f[7] || "").split(",").filter(Boolean).map(dec) });
    });
    const struct = st.target + "|" + rows.map((r) => r.key + ":" + r.kind + ":" + r.min + ":" + r.max + ":" + r.choices.join("/")).join(",");
    if (struct !== st.struct) {
      // Different object or different property set: rebuild the rows. A pending edit belongs to the
      // old object (the server also drops it because the target no longer matches).
      st.struct = struct;
      st.editors = new Map();
      st.body.innerHTML = "";
      if (!rows.length) st.body.appendChild(el("div", "pg-empty", "No object selected"));
      let group = null, groupEl = null;
      rows.forEach((r) => {
        if (r.group !== group) {
          group = r.group;
          groupEl = el("div", "pg-group");
          groupEl.dataset.group = group;
          const gh = el("div", "pg-ghead", group);
          const gname = group;
          gh.addEventListener("click", () => {
            const box = gh.parentElement;
            const c = box.classList.toggle("collapsed");
            if (c) st.collapsed.add(gname); else st.collapsed.delete(gname);
          });
          groupEl.appendChild(gh);
          if (st.collapsed.has(group)) groupEl.classList.add("collapsed");
          st.body.appendChild(groupEl);
        }
        const line = el("div", "pg-row");
        const lab = el("div", "pg-label", r.label);
        lab.title = r.key;
        const ed = makeEditor(st, r);
        line.appendChild(lab); line.appendChild(ed.main);
        groupEl.appendChild(line);
        st.editors.set(r.key, ed);
      });
    }
    rows.forEach((r) => {
      const ed = st.editors.get(r.key);
      if (!ed) return;
      const focused = document.activeElement === ed.input;
      // Never overwrite what the user is typing; but after a commit/Escape the server value wins again,
      // which is how a rejected value snaps back.
      if (focused && !ed.input._reset) return;
      ed.input._reset = false;
      setEditorValue(ed, r.value);
    });
  }

  plugins.propertygrid = { create: createGrid, apply: applyGrid };
})();
