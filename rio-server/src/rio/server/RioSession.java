package rio.server;

import rio.apps.*;
import rio.core.*;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * One WebSocket connection = one rio desktop's *window layout* -- but
 * the underlying Vfs is shared across every session via {@link Collab},
 * which is what makes real-time collaboration possible: two browser
 * tabs (or two people) editing the same file see each other's changes
 * live. RioSession also implements Collab.ChangeListener so it can be
 * told "window N's file changed elsewhere, please refresh".
 */
public class RioSession implements WindowManager.WMListener, Collab.ChangeListener, ToastSink {

    private static final java.util.concurrent.atomic.AtomicLong SESSION_SEQ = new java.util.concurrent.atomic.AtomicLong(1);
    private static final String[] PALETTE = {
            "#e06c75", "#8fd19e", "#e5c07b", "#6c8cff", "#c586c0", "#56b6c2", "#d19a66", "#98c379"
    };

    public final long sessionId = SESSION_SEQ.getAndIncrement();
    public final String color = PALETTE[(int) (sessionId % PALETTE.length)];
    private final String logTag = "rio#" + sessionId;
    private final Socket socket;
    private final HttpServer server;
    private final Namespace ns = new Namespace();
    private final WindowManager wm = new WindowManager(ns);
    private volatile Path workspaceRoot;
    /** Clipboard shared by the Designer windows of this session. */
    private final DesignerHub designerHub = new DesignerHub();
    private final String clientId;
    private final Map<Long, App> appOf = new HashMap<>();
    private OutputStream out;

    /** Lazily-discovered build/debug toolchain (java + gdb + compiler jar + corelib), shared by debugger windows. */
    private DebuggerApp.Toolchain toolchain;

    public RioSession(Socket socket, HttpServer server, String clientId) {
        this.socket = socket;
        this.server = server;
        this.workspaceRoot = server.workspaceRoot();
        this.clientId = clientId == null ? "" : clientId;
        Collab.INSTANCE.init(workspaceRoot);
        LayoutStore.INSTANCE.init(workspaceRoot);
        BreakpointStore.INSTANCE.init(workspaceRoot);
        DebugSettingsStore.INSTANCE.init(workspaceRoot);
        WatchStore.INSTANCE.init(workspaceRoot);
        wm.addListener(this);
    }

    public Namespace namespace() { return ns; }

    public void run() throws IOException {
        out = socket.getOutputStream();
        InputStream in = socket.getInputStream();
        WireLog.event(logTag, "open client=" + clientId + " workspace=" + workspaceRoot);

        // register this session's namespace under the global tree for HTTP introspection
        Registry.GLOBAL.mount("/rio/session/" + sessionId, new Resource() {
            @Override public String path() { return "/rio/session/" + sessionId; }
            @Override public byte[] read() { return ns.dump().getBytes(StandardCharsets.UTF_8); }
            @Override public void write(byte[] data) { /* read-only view */ }
        });

        sendWorkspaceInfo();
        List<LayoutStore.WinSnapshot> saved = LayoutStore.INSTANCE.load(clientId);
        if (LayoutStore.INSTANCE.hasSaved(clientId)) {
            restoreFromSnapshot(saved);
        } else {
            spawnDefaultDesktop();
        }

        String line;
        while ((line = WebSocketServer.readTextFrame(in)) != null) {
            if (!line.isEmpty()) WireLog.in(logTag, line);
            try {
                handle(line);
            } catch (Exception ex) {
                // one bad message should not kill the whole session
                System.err.println("rio: bad message '" + line + "': " + ex);
            }
        }
        WireLog.event(logTag, "close");
        saveSnapshot();
        Registry.GLOBAL.unmount("/rio/session/" + sessionId);
        Collab.INSTANCE.unsubscribeAll(this);
    }

    /** Recreates windows from a previous connection's layout -- used instead of spawnDefaultDesktop() on reconnect. */
    private void restoreFromSnapshot(List<LayoutStore.WinSnapshot> snaps) {
        for (LayoutStore.WinSnapshot snap : snaps) {
            Window win = wm.open(snap.title == null || snap.title.isEmpty() ? snap.app : snap.title,
                    snap.x, snap.y, snap.w, snap.h);
            App app = createApp(snap.app);
            appOf.put(win.id, app);
            app.onOpen(win);
            if ("zed".equals(snap.app) && !snap.boundPath.isEmpty() && app instanceof ZedEditor) {
                Vfs.Node file = resolveVfsPath(snap.boundPath);
                if (file != null && !file.dir) ((ZedEditor) app).openFile(win, file);
            }
            if (app instanceof ZedEditor) attachDebugHooks(win, (ZedEditor) app);
            if (!snap.layout.isEmpty()) app.restoreLayout(win, snap.layout);
            sendWin(win);
            sendSurface(win);
            if (app instanceof DomApp) sendWidgets(win);
        }
    }

    /** Snapshots the current window layout for this clientId, so a reconnect can restore it. */
    private void saveSnapshot() {
        if (clientId.isEmpty()) return;
        List<LayoutStore.WinSnapshot> snaps = new ArrayList<>();
        for (Window w : wm.all()) {
            App app = appOf.get(w.id);
            if (app == null) continue;
            String boundPath = "";
            if (app instanceof ZedEditor) boundPath = ((ZedEditor) app).getBoundPath(w);
            else if (app instanceof IdeApp) boundPath = ((IdeApp) app).boundPath(w);
            snaps.add(new LayoutStore.WinSnapshot(app.name(), w.title, w.x, w.y, w.w, w.h,
                    boundPath, app.layoutState(w)));
        }
        LayoutStore.INSTANCE.save(clientId, snaps);
    }

    private void sendWorkspaceInfo() {
        StringBuilder sb = new StringBuilder();
        sb.append("WORKSPACE root=").append(Wire.encode(workspaceRoot.toString()));
        sb.append(" recent=");
        List<String> recents = server.recent().list();
        for (int i = 0; i < recents.size(); i++) {
            if (i > 0) sb.append('|');
            sb.append(Wire.encode(recents.get(i)));
        }
        send(sb.toString());
    }

    private synchronized void switchWorkspace(String rawPath) {
        Path next;
        try {
            next = server.switchWorkspace(rawPath);
        } catch (Exception e) {
            send("TOAST id=0 text=" + Wire.encode("Workspace switch failed: " + e.getMessage()) + " kind=error");
            return;
        }
        saveSnapshot();
        Collab.INSTANCE.unsubscribeAll(this);
        // close existing windows/apps
        List<Window> all = new ArrayList<>(wm.all());
        for (Window w : all) {
            App app = appOf.remove(w.id);
            if (app != null) {
                try { app.onClose(w); } catch (RuntimeException ignored) {}
            }
            wm.close(w.id);
        }
        workspaceRoot = next;
        Collab.INSTANCE.switchWorkspace(next);
        LayoutStore.INSTANCE.reinit(next);
        BreakpointStore.INSTANCE.reinit(next);
        DebugSettingsStore.INSTANCE.reinit(next);
        WatchStore.INSTANCE.reinit(next);
        toolchain = null;
        try {
            List<LayoutStore.WinSnapshot> saved = LayoutStore.INSTANCE.load(clientId);
            if (LayoutStore.INSTANCE.hasSaved(clientId)) {
                restoreFromSnapshot(saved);
            } else {
                spawnDefaultDesktop();
            }
        } catch (Exception e) {
            send("TOAST id=0 text=" + Wire.encode("Workspace opened, but desktop restore failed: " + e.getMessage()) + " kind=warn");
        }
        sendWorkspaceInfo();
    }

    private Vfs.Node resolveVfsPath(String path) {
        Vfs.Node cur = Collab.INSTANCE.vfs.root;
        for (String seg : path.split("/")) {
            if (seg.isEmpty()) continue;
            if (cur.children == null) return null;
            cur = cur.children.get(seg);
            if (cur == null) return null;
        }
        return cur;
    }

    private ZedEditor newZed() {
        ZedEditor z = new ZedEditor(Collab.INSTANCE, this, sessionId, color);
        z.setToastSink(this);
        z.setDefinitionResolver((word, path, text) -> {
            DebuggerApp.Toolchain tc = ensureToolchain();
            ClassSource cs = new ClassSource(workspaceRoot,
                    tc == null ? null : tc.corelib, tc == null ? null : tc.kavaRoot);
            return cs.resolve(word, path, text);
        });
        return z;
    }

    private void openInNewZedWindow(Window origin, Vfs.Node file, int jumpLine) {
        Window ew = wm.open("zed: " + file.name, origin.x + 40, origin.y + 40, 680, 420);
        ZedEditor z = newZed();
        appOf.put(ew.id, z);
        z.openFile(ew, file);
        attachDebugHooks(ew, z);
        if (jumpLine > 0) z.jumpToLine(ew, jumpLine);
        sendWin(ew);
        sendSurface(ew);
        sendWidgets(ew);
        saveSnapshot();
    }

    private void spawnDefaultDesktop() throws IOException {
        Vfs vfs = Collab.INSTANCE.vfs;

        FileBrowser browser = new FileBrowser(vfs);
        Terminal term = new Terminal(Collab.INSTANCE);
        browser.setOpenFileListener((winFb, file) -> openInNewZedWindow(winFb, file, -1));

        Window fw = wm.open("files: /", 20, 20, 260, 340);
        appOf.put(fw.id, browser);
        browser.onOpen(fw);

        Window tw = wm.open("term", 20, 380, 700, 220);
        appOf.put(tw.id, term);
        term.onOpen(tw);

        Vfs.Node firstFile = pickDefaultFile(vfs.root);
        if (firstFile != null) {
            Window zw0 = wm.open("zed: " + firstFile.name, 300, 20, 680, 420);
            ZedEditor zed0 = newZed();
            appOf.put(zw0.id, zed0);
            zed0.openFile(zw0, firstFile);
            attachDebugHooks(zw0, zed0);
        }

        Window gw = wm.open("git", 20, 610, 560, 400);
        GitApp git0 = new GitApp(workspaceRoot, Collab.INSTANCE);
        git0.setToastSink(this);
        appOf.put(gw.id, git0);
        git0.onOpen(gw);

        // A debugger panel on the desktop from the start, so it is discoverable; its
        // Build & Run targets whichever project the user debugs (via a Zed "Debug" button
        // or the New Project wizard). Starts idle until pointed at a project.
        Window dw = wm.open("debug", 700, 420, 600, 420);
        DebuggerApp dbg0 = new DebuggerApp(ensureToolchain(), workspaceRoot, "Main");
        dbg0.setToastSink(this);
        final Window dwf = dw;
        dbg0.setRepaint(new DebuggerApp.Repaint() { @Override public void repaint() { sendWidgets(dwf); } });
        appOf.put(dw.id, dbg0);
        dbg0.onOpen(dw);

        for (Window w : wm.all()) sendWin(w);
        for (Window w : wm.all()) sendSurface(w);
        for (Window w : wm.all()) sendWidgets(w);
        saveSnapshot();
    }

    /** Prefers a README at this level, else the first file, else recurses into subdirectories. */
    private Vfs.Node pickDefaultFile(Vfs.Node dir) {
        synchronized (dir.children) {
            for (Vfs.Node c : dir.children.values()) {
                if (!c.dir && c.name.toLowerCase().startsWith("readme")) return c;
            }
            for (Vfs.Node c : dir.children.values()) {
                if (!c.dir) return c;
            }
            for (Vfs.Node c : dir.children.values()) {
                if (c.dir) {
                    Vfs.Node found = pickDefaultFile(c);
                    if (found != null) return found;
                }
            }
        }
        return null;
    }

    private void handle(String line) throws IOException {
        if (line.isEmpty()) return;
        String[] head = line.split(" ", 2);
        String cmd = head[0];
        Map<String, String> kv = parseKv(head.length > 1 ? head[1] : "");

        switch (cmd) {
            case "WORKSPACE": {
                String op = kv.getOrDefault("op", "list");
                if ("list".equals(op)) {
                    sendWorkspaceInfo();
                } else if ("switch".equals(op)) {
                    String path = Wire.decode(kv.getOrDefault("path", ""));
                    switchWorkspace(path);
                }
                break;
            }
            case "OPEN": {
                String appName = kv.getOrDefault("app", "term");
                int x = i(kv, "x", 40), y = i(kv, "y", 40), w = i(kv, "w", 400), h = i(kv, "h", 260);
                String title = appName;
                Window win = wm.open(title, x, y, w, h);
                App app = createApp(appName);
                appOf.put(win.id, app);
                app.onOpen(win);
                if (app instanceof ZedEditor) attachDebugHooks(win, (ZedEditor) app);
                sendWin(win);
                sendSurface(win);
                if (app instanceof DomApp) sendWidgets(win);
                saveSnapshot();
                break;
            }
            case "KEY": {
                Window w = wm.get(l(kv, "id"));
                if (w == null) return;
                KeyEvent ke = new KeyEvent(w.id, KeyEvent.Type.DOWN, kv.getOrDefault("key", ""),
                        "1".equals(kv.get("shift")), "1".equals(kv.get("ctrl")), "1".equals(kv.get("alt")));
                App app = appOf.get(w.id);
                if (app != null) app.onKey(w, ke);
                sendSurface(w);
                break;
            }
            case "MOUSE": {
                Window w = wm.get(l(kv, "id"));
                if (w == null) return;
                MouseEvent.Type t = "up".equals(kv.get("type")) ? MouseEvent.Type.UP
                        : "move".equals(kv.get("type")) ? MouseEvent.Type.MOVE : MouseEvent.Type.DOWN;
                MouseEvent me = new MouseEvent(w.id, t, i(kv, "x", 0), i(kv, "y", 0), i(kv, "button", 0));
                App app = appOf.get(w.id);
                if (app != null) app.onMouse(w, me);
                sendSurface(w);
                break;
            }
            case "RESIZE": {
                Window w = wm.get(l(kv, "id"));
                if (w != null) {
                    w.resize(i(kv, "w", w.w), i(kv, "h", w.h));
                    sendWin(w);
                    saveSnapshot();
                }
                break;
            }
            case "MOVE": {
                Window w = wm.get(l(kv, "id"));
                if (w != null) {
                    w.move(i(kv, "x", w.x), i(kv, "y", w.y));
                    sendWin(w);
                    saveSnapshot();
                }
                break;
            }
            case "CLOSE": {
                long id = l(kv, "id");
                App app = appOf.remove(id);
                Window w = wm.get(id);
                if (app != null && w != null) app.onClose(w);
                wm.close(id);
                saveSnapshot();
                break;
            }
            case "ACTION": {
                Window w = wm.get(l(kv, "id"));
                if (w == null) return;
                App app = appOf.get(w.id);
                if (app instanceof DomApp) {
                    int widgetId = i(kv, "widget", -1);
                    String op = kv.getOrDefault("op", "");
                    String value = kv.containsKey("value") ? Wire.decode(kv.get("value")) : "";
                    ((DomApp) app).action(w, widgetId, op, value);
                    sendWidgets(w);
                    if ((app instanceof ZedEditor || app instanceof IdeApp)
                            && ("open".equals(op) || "switchtab".equals(op) || "closetab".equals(op))) {
                        saveSnapshot();
                    }
                    // Panel sizes live in the app state loaded on reconnect; persist
                    // them right away so a crash doesn't lose the last drag.
                    if ("panel-resize".equals(op)) saveSnapshot();
                }
                break;
            }
            default:
                // unknown command, ignore
        }
    }

    private App createApp(String name) {
        switch (name) {
            case "edit": return new Editor();
            case "zed": return newZed();
            case "git": {
                GitApp ga = new GitApp(workspaceRoot, Collab.INSTANCE);
                ga.setToastSink(this);
                return ga;
            }
            case "widgets": return new WidgetDemo();
            case "designer": return new VisualDesignerApp(workspaceRoot, designerHub);
            case "playground": {
                PlaygroundApp pg = new PlaygroundApp(ensureToolchain(), workspaceRoot, playgroundHost());
                pg.setToastSink(this);
                return pg;
            }
            case "agents": {
                AgentsApp ag = new AgentsApp(ensureToolchain(), workspaceRoot, new AgentsApp.Host() {
                    @Override public void repaint(Window w) { sendWidgets(w); }
                });
                ag.setToastSink(this);
                return ag;
            }
            case "newproject": {
                NewProjectApp np = new NewProjectApp(workspaceRoot, newProjectHost());
                np.setToastSink(this);
                return np;
            }
            case "debug": {
                // A bare "debug" window with no project yet: Build&Run is a no-op until a
                // project is chosen via the New Project wizard. Default to the workspace root
                // as the project and "Main" as the entry class.
                DebuggerApp dbg = new DebuggerApp(ensureToolchain(), workspaceRoot, "Main");
                dbg.setToastSink(this);
                return dbg;
            }
            case "chat": return new ChatApp(Collab.INSTANCE, this, sessionId, color);
            case "ide": {
                IdeApp ide = new IdeApp(workspaceRoot, Collab.INSTANCE, this, sessionId, color,
                        this::ensureToolchain, id -> {
                            Window win = wm.get(id);
                            if (win != null) sendWidgets(win);
                        });
                ide.setToastSink(this);
                return ide;
            }
            case "search": {
                SearchApp sa = new SearchApp(Collab.INSTANCE);
                sa.setOpenResultListener((winSearch, file, jumpLine) -> openInNewZedWindow(winSearch, file, jumpLine));
                sa.setToastSink(this);
                return sa;
            }
            case "files": {
                FileBrowser fb = new FileBrowser(Collab.INSTANCE.vfs);
                fb.setOpenFileListener((winFb, file) -> openInNewZedWindow(winFb, file, -1));
                return fb;
            }
            default: return new Terminal(Collab.INSTANCE);
        }
    }

    // ------------------------------------------------------------ debugger / new project

    private static String envValue(String... names) {
        for (String name : names) {
            String value = System.getenv(name);
            if (value != null && !value.isEmpty()) return value;
        }
        return null;
    }

    private static String existingPath(String candidate) {
        if (candidate == null || candidate.isEmpty()) return null;
        return Files.exists(Paths.get(candidate)) ? candidate : null;
    }

    /**
     * Corelib lives at corelib/src in a compiler source tree, but at corelib/ in
     * a staged dist (the dist copies the contents of corelib/src up one level).
     * Prefer the nested layout when it exists.
     */
    private static String existingCorelib(String root) {
        if (root == null || root.isEmpty()) return null;
        String nested = existingPath(root + "/corelib/src");
        return nested != null ? nested : existingPath(root + "/corelib");
    }

    private DebuggerApp.Toolchain envToolchain(String java, String gdb) {
        String home = envValue("MINI_HOME", "RIO_KAVA_HOME", "KAVA_HOME");
        String src = envValue("RIO_KAVA_SRC", "KAVA_SRC");
        if (home == null && src == null && envValue("RIO_KAVA_JAR") == null) return null;

        String jar = existingPath(envValue("RIO_KAVA_JAR"));
        if (jar == null && home != null) jar = existingPath(home + "/bin/mini-compiler-all.jar");
        if (jar == null && home != null) jar = existingPath(home + "/target/compiler/mini-compiler.jar");
        if (jar == null && home != null) jar = existingPath(home + "/bin/mini-compiler.jar");
        if (jar == null && src != null) jar = existingPath(src + "/target/compiler/mini-compiler.jar");
        if (jar == null && src != null) jar = existingPath(src + "/dist/bin/mini-compiler-all.jar");
        if (jar == null) return null;

        String corelib = existingPath(envValue("RIO_KAVA_CORELIB", "MINI_CORELIB"));
        if (corelib == null && home != null) corelib = existingCorelib(home);
        if (corelib == null && src != null) corelib = existingCorelib(src);

        String deps = envValue("RIO_KAVA_DEPS");
        if (deps == null) {
            deps = "";
            Path depsDir = null;
            if (home != null) depsDir = Paths.get(home + "/third-party/repository");
            if (depsDir == null || !Files.isDirectory(depsDir)) {
                if (src != null) depsDir = Paths.get(src + "/third-party/repository");
            }
            if (depsDir != null) deps = collectDeps(depsDir);
        }

        String kavaRoot = envValue("RIO_KAVA_ROOT");
        if (kavaRoot == null || kavaRoot.isEmpty()) kavaRoot = home;
        if ((kavaRoot == null || kavaRoot.isEmpty()) && src != null) kavaRoot = src;
        if ((kavaRoot == null || kavaRoot.isEmpty()) && jar != null) {
            Path jarPath = Paths.get(jar).toAbsolutePath().normalize();
            Path parent = jarPath.getParent();
            if (parent != null && parent.getFileName() != null && "bin".equals(parent.getFileName().toString())) {
                parent = parent.getParent();
            }
            if (parent != null) kavaRoot = parent.toString();
        }
        if (kavaRoot == null || kavaRoot.isEmpty()) kavaRoot = workspaceRoot.toString();
        return new DebuggerApp.Toolchain(java, gdb, jar, deps, kavaRoot, corelib);
    }

    /** Discover the build/debug toolchain once (env first, then upward search). */
    private DebuggerApp.Toolchain ensureToolchain() {
        if (toolchain != null) return toolchain;
        String java = findJava();
        String gdb = firstExisting("/usr/bin/gdb", "/usr/local/bin/gdb", "/bin/gdb");
        DebuggerApp.Toolchain configured = envToolchain(java, gdb);
        if (configured != null) {
            toolchain = configured;
            return toolchain;
        }
        Path repo = findRepoRoot();
        String jar = null;
        String corelib = null;
        if (repo != null) {
            jar = firstExisting(
                    repo.resolve("bin/mini-compiler-all.jar").toString(),
                    repo.resolve("dist/bin/mini-compiler-all.jar").toString(),
                    repo.resolve("target/mini-compiler-2.0.0.jar").toString(),
                    repo.resolve("target/compiler/mini-compiler.jar").toString());
            corelib = existingCorelib(repo.toString());
        }
        String deps = repo == null ? "" : collectDeps(repo.resolve("third-party/repository"));
        String kavaRoot = repo == null ? workspaceRoot.toString() : repo.toString();
        toolchain = new DebuggerApp.Toolchain(java, gdb, jar, deps, kavaRoot, corelib);
        return toolchain;
    }

    private NewProjectApp.Host newProjectHost() {
        return new NewProjectApp.Host() {
            @Override public void openProjectInZed(Path projectDir, String mainClass) {
                openProjectEditor(projectDir, mainClass);
            }
            @Override public void debugProject(Path projectDir, String mainClass) {
                openDebuggerFor(projectDir, mainClass);
            }
            @Override public void refreshFileTree() {
                for (Window w : wm.all()) {
                    if (appOf.get(w.id) instanceof FileBrowser) sendWidgets(w);
                }
            }
        };
    }

    private PlaygroundApp.Host playgroundHost() {
        return new PlaygroundApp.Host() {
            @Override public void debugProject(Path projectDir, String mainClass) {
                openDebuggerFor(projectDir, mainClass);
            }
            @Override public void repaint(Window w) { sendWidgets(w); }
        };
    }

    /** Open a Zed editor window bound to the project's Main.java (registering it in the Vfs if needed). */
    private ZedEditor openProjectEditor(Path projectDir, String mainClass) {
        Vfs.Node file = registerProjectMain(projectDir, mainClass);
        Window ew = wm.open("zed: " + mainClass + ".java", 320, 40, 680, 420);
        ZedEditor z = newZed();
        appOf.put(ew.id, z);
        if (file != null) z.openFile(ew, file);
        attachDebugHooks(ew, z);
        sendWin(ew);
        sendSurface(ew);
        sendWidgets(ew);
        return z;
    }

    /** Open a debugger window for the project, alongside a Zed window whose gutter breakpoints drive gdb. */
    private void openDebuggerFor(Path projectDir, String mainClass) {
        ZedEditor editor = openProjectEditor(projectDir, mainClass);
        Window editorWin = lastWindowOf(editor);
        openDebuggerWindow(projectDir, mainClass, editor, editorWin, 320, 480);
    }

    /** Debug the file currently open in a Zed window: infer the project (the dir whose src/ holds the
     *  file) and the main class (the file's base name), then open a debugger wired to THIS editor. */
    private void debugOpenFile(Window zedWin, ZedEditor editor, String boundPath) {
        if (boundPath == null || boundPath.isEmpty()) { toast(zedWin, "open a .java file first", "error"); return; }
        if (!boundPath.endsWith(".java")) { toast(zedWin, "not a .java file", "error"); return; }
        // boundPath is a Vfs path like /demo/src/Main.java -> disk path under workspaceRoot
        String rel = boundPath.startsWith("/") ? boundPath.substring(1) : boundPath;
        Path diskFile = workspaceRoot.resolve(rel);
        // project root = the directory that contains "src" on the path to the file
        Path projectDir = null;
        Path cur = diskFile.getParent();
        while (cur != null && !cur.equals(workspaceRoot.getParent())) {
            if (cur.getFileName() != null && cur.getFileName().toString().equals("src")) {
                projectDir = cur.getParent();
                break;
            }
            cur = cur.getParent();
        }
        if (projectDir == null) projectDir = diskFile.getParent(); // fall back: file's own dir
        String fileName = diskFile.getFileName().toString();
        String mainClass = fileName.substring(0, fileName.length() - ".java".length());
        if (!declaresMain(diskFile)) {
            String projectMain = manifestMain(projectDir);
            if (projectMain != null) mainClass = projectMain;
        }
        openDebuggerWindow(projectDir, mainClass, editor, zedWin, zedWin.x + 30, zedWin.y + 60);
        toast(zedWin, "debugging " + mainClass, "info");
    }

    private static boolean declaresMain(Path file) {
        try {
            String text = java.nio.file.Files.readString(file, StandardCharsets.UTF_8);
            return text.contains("static void main(") || text.contains("static void main (");
        } catch (IOException e) {
            return false;
        }
    }

    private static String manifestMain(Path projectDir) {
        Path manifest = projectDir.resolve("program.manifest");
        if (!java.nio.file.Files.exists(manifest)) return null;
        try {
            String text = java.nio.file.Files.readString(manifest, StandardCharsets.UTF_8);
            for (String line : text.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                int colon = trimmed.indexOf(":");
                if (colon > 0 && trimmed.substring(0, colon).trim().equals("main")) {
                    String value = trimmed.substring(colon + 1).trim();
                    return value.isEmpty() ? null : value;
                }
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    /** Shared wiring: open a debugger window bound to an existing Zed editor's breakpoints and gutter. */
    private void openDebuggerWindow(Path projectDir, String mainClass, ZedEditor editor, Window editorWin,
                                    int x, int y) {
        DebuggerApp dbg = new DebuggerApp(ensureToolchain(), projectDir, mainClass);
        dbg.setToastSink(this);
        Window dw = wm.open("debug: " + mainClass, x, y, 600, 460);
        appOf.put(dw.id, dbg);
        dbg.setRepaint(new DebuggerApp.Repaint() {
            @Override public void repaint() { sendWidgets(dw); }
        });
        if (editorWin != null) {
            final Window ewin = editorWin;
            editor.setBreakpointListener(ewin, new java.util.function.BiConsumer<String, Integer>() {
                @Override public void accept(String path, Integer line) {
                    dbg.setBreakpoints(editor.allBreakpoints(ewin));
                    sendWidgets(dw);
                }
            });
            dbg.setBreakpoints(editor.allBreakpoints(ewin));
            final Window ewin2 = editorWin;
            editor.onRunToCursor(ewin2, line -> dbg.runToCursor(editor.getBoundPath(ewin2), line));
            dbg.setLineListener(new DebuggerApp.LineListener() {
                @Override public void onDebugLine(String file, int line) {
                    editor.setDebugLine(ewin2, file, line);
                    sendWidgets(ewin2);
                }
            });
        }
        dbg.onOpen(dw);
        sendWin(dw);
        sendSurface(dw);
        sendWidgets(dw);
    }

    /** Wire a Zed window's "Debug this file" button to open a debugger for its open file. */
    private void attachDebugHooks(Window zedWin, ZedEditor editor) {
        final Window zw = zedWin;
        final ZedEditor ed = editor;
        editor.onDebugRequest(zedWin, new java.util.function.Consumer<String>() {
            @Override public void accept(String boundPath) { debugOpenFile(zw, ed, boundPath); }
        });
    }

    private Window lastWindowOf(App app) {
        Window found = null;
        for (Window w : wm.all()) if (appOf.get(w.id) == app) found = w;
        return found;
    }

    /** Ensure the project's Main.java is in the shared Vfs and return its node. */
    private Vfs.Node registerProjectMain(Path projectDir, String mainClass) {
        String rel = workspaceRoot.relativize(projectDir).toString().replace('\\', '/');
        String vfsRel = rel + "/src/" + mainClass + ".java";
        try {
            String content = java.nio.file.Files.readString(
                    projectDir.resolve("src").resolve(mainClass + ".java"), StandardCharsets.UTF_8);
            return Collab.INSTANCE.vfs.addFile(vfsRel, content);
        } catch (IOException e) {
            return null;
        }
    }

    private static String findJava() {
        String home = System.getProperty("java.home");
        if (home != null) {
            String j = home + "/bin/java";
            if (java.nio.file.Files.exists(java.nio.file.Paths.get(j))) return j;
        }
        return firstExisting(
                "/usr/lib/jvm/java-17-openjdk-amd64/bin/java",
                "/usr/bin/java", "/usr/local/bin/java", "/bin/java");
    }

    private static String firstExisting(String... candidates) {
        for (String c : candidates) if (java.nio.file.Files.exists(java.nio.file.Paths.get(c))) return c;
        return null;
    }

    /** Search upward from the workspace for a mini-compiler repo or dist. */
    private Path findRepoRoot() {
        Path dir = workspaceRoot.toAbsolutePath();
        for (int i = 0; i < 8 && dir != null; i++) {
            if (isToolchainRoot(dir)) return dir;
            dir = dir.getParent();
        }
        // Monorepo layout: the workspace may contain the compiler or its dist as a child.
        Path[] candidates = new Path[] {
                workspaceRoot.resolve("mini-compiler/dist"),
                workspaceRoot.resolve("mini-compiler"),
                workspaceRoot.resolve("dist"),
                workspaceRoot.resolve("../mini-compiler/dist"),
                workspaceRoot.resolve("../mini-compiler")
        };
        for (Path c : candidates) {
            if (c != null && isToolchainRoot(c)) return c.toAbsolutePath().normalize();
        }
        return null;
    }

    private static boolean isToolchainRoot(Path dir) {
        if (dir == null) return false;
        boolean hasJar = java.nio.file.Files.exists(dir.resolve("target/compiler/mini-compiler.jar"))
                || java.nio.file.Files.exists(dir.resolve("target/mini-compiler-2.0.0.jar"))
                || java.nio.file.Files.exists(dir.resolve("dist/bin/mini-compiler-all.jar"))
                || java.nio.file.Files.exists(dir.resolve("bin/mini-compiler-all.jar"));
        boolean hasCorelib = java.nio.file.Files.isDirectory(dir.resolve("corelib"))
                || java.nio.file.Files.isDirectory(dir.resolve("corelib/src"));
        return hasJar && hasCorelib;
    }

    private static String collectDeps(Path repoDir) {
        if (!java.nio.file.Files.isDirectory(repoDir)) return "";
        StringBuilder sb = new StringBuilder();
        collectJars(repoDir, sb);
        return sb.toString();
    }

    private static void collectJars(Path dir, StringBuilder sb) {
        try (java.nio.file.DirectoryStream<Path> ds = java.nio.file.Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                if (java.nio.file.Files.isDirectory(p)) {
                    collectJars(p, sb);
                } else if (p.toString().endsWith(".jar")) {
                    if (sb.length() > 0) sb.append(':');
                    sb.append(p.toString());
                }
            }
        } catch (IOException ignored) { }
    }

    @Override public void windowOpened(Window w) { /* handled inline where opened */ }
    @Override public void windowClosed(Window w) {
        send("CLOSED id=" + w.id);
    }
    @Override public void windowChanged(Window w) { sendWin(w); }

    /** Collab.ChangeListener: some other session (or another window here) edited a file we have open. */
    @Override
    public void onExternalChange(long windowId) {
        Window w = wm.get(windowId);
        if (w != null) sendWidgets(w);
    }

    /** ToastSink: apps push short-lived notifications (commit result, replace-all summary, ...). */
    @Override
    public void toast(Window w, String text, String kind) {
        send("TOAST id=" + w.id + " text=" + Wire.encode(text) + " kind=" + kind);
    }

    private void send(String line) {
        WireLog.out(logTag, line);
        try {
            WebSocketServer.sendText(out, line);
        } catch (IOException ignored) {}
    }

    private void sendWin(Window w) {
        String title = Wire.encode(w.title);
        boolean dom = appOf.get(w.id) instanceof DomApp;
        send("WIN id=" + w.id + " title=" + title +
                " x=" + w.x + " y=" + w.y + " w=" + w.w + " h=" + w.h +
                " cols=" + w.surface.cols + " rows=" + w.surface.rows +
                " kind=" + (dom ? "dom" : "surface"));
    }

    private void sendSurface(Window w) {
        String data = Base64.getEncoder().encodeToString(w.surface.dump().getBytes(StandardCharsets.UTF_8));
        String attr = Base64.getEncoder().encodeToString(w.surface.dumpAttr().getBytes(StandardCharsets.UTF_8));
        send("SURFACE id=" + w.id + " data=" + data + " attr=" + attr);
        w.surface.markClean();
    }

    private void sendWidgets(Window w) {
        App app = appOf.get(w.id);
        if (!(app instanceof DomApp)) return;
        String desc = ((DomApp) app).describeWidgets(w);
        String data = Base64.getEncoder().encodeToString(desc.getBytes(StandardCharsets.UTF_8));
        send("WIDGETS id=" + w.id + " data=" + data);
    }

    private static Map<String, String> parseKv(String s) {
        Map<String, String> m = new HashMap<>();
        for (String tok : s.split(" ")) {
            int idx = tok.indexOf('=');
            if (idx > 0) m.put(tok.substring(0, idx), tok.substring(idx + 1));
        }
        return m;
    }

    private static int i(Map<String, String> kv, String key, int def) {
        try { return Integer.parseInt(kv.get(key)); } catch (Exception e) { return def; }
    }
    private static long l(Map<String, String> kv, String key) {
        try { return Long.parseLong(kv.get(key)); } catch (Exception e) { return -1; }
    }
}
