package rio.apps;

import rio.core.KeyEvent;
import rio.core.MouseEvent;
import rio.core.Window;
import rio.ui.ActivityBar;
import rio.ui.Box;
import rio.ui.FileTreeWidget;
import rio.ui.Scene;
import rio.ui.Split;
import rio.ui.StatusBar;
import rio.ui.TerminalWidget;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Zed-inspired composite workbench: activity rail, explorer/search/git/chat
 * sidebar, code editor, terminal, and status bar in one nested Scene.
 *
 * Debugger and Agents dock into the right side as reusable views.
 */
public class IdeApp implements App, DomApp {

    /** Push fresh widgets for a window after background work (gdb, GC monitor, ...). */
    public interface Repaint {
        void repaint(long windowId);
    }

    private static final class State {
        final Window window;
        ActivityBar activity;
        StatusBar status;
        TerminalWidget terminal;
        TerminalModel terminalModel;
        EditorView editor;
        DebuggerView debug;
        AgentsView agents;
        WorkspaceOps files;
        View.Host host;
        Box editorBox;
        Box debugBox;
        Box agentsBox;
        final Map<String, Box> panels = new HashMap<>();
        final Map<String, View> views = new HashMap<>();
        Scene scene;
        String side = "files";
        String dock = "";

        State(Window w) { this.window = w; }
    }

    private final Path workspaceRoot;
    private final Collab collab;
    private final Collab.ChangeListener listener;
    private final long sessionId;
    private final String color;
    private final Supplier<DebuggerApp.Toolchain> toolchain;
    private final Repaint repaint;
    private ToastSink toastSink;

    private final Map<Long, State> states = new HashMap<>();

    public IdeApp(Path workspaceRoot, Collab collab, Collab.ChangeListener listener,
                  long sessionId, String color, Supplier<DebuggerApp.Toolchain> toolchain, Repaint repaint) {
        this.workspaceRoot = workspaceRoot;
        this.collab = collab;
        this.listener = listener;
        this.sessionId = sessionId;
        this.color = color;
        this.toolchain = toolchain;
        this.repaint = repaint;
    }

    public void setToastSink(ToastSink sink) { this.toastSink = sink; }

    @Override public String name() { return "ide"; }

    @Override
    public void onOpen(Window w) {
        final State s = new State(w);
        s.status = new StatusBar();
        s.activity = new ActivityBar("column")
                .add("files", "F", "Explorer")
                .add("search", "S", "Search")
                .add("git", "G", "Source Control")
                .add("chat", "C", "Chat")
                .add("debug", "D", "Debugger")
                .add("agents", "A", "Agents")
                .setActive("files")
                .onSelect(value -> select(s, value));

        s.terminalModel = new TerminalModel(collab);
        s.terminal = new TerminalWidget()
                .setTranscript(s.terminalModel.banner())
                .setPrompt(s.terminalModel.prompt())
                .setCwd(s.terminalModel.cwdPath())
                .onCommand(cmd -> {
                    TerminalModel.Result r = s.terminalModel.execute(cmd);
                    if (r.isClear()) {
                        s.terminal.clear();
                    } else if (!r.output().isEmpty()) {
                        s.terminal.append(r.output());
                    }
                    s.terminal.setCwd(s.terminalModel.cwdPath());
                });
        s.terminal.style("height", "190px").style("flex", "0 0 190px");

        s.editor = new EditorView(collab, listener, sessionId, color);
        s.editorBox = new Box("column", 0);

        View.Host host = new View.Host() {
            @Override public long windowId() { return w.id; }
            @Override public void repaint() {
                if (repaint != null) repaint.repaint(w.id);
            }
            @Override public void toast(String text, String kind) {
                if (toastSink != null) toastSink.toast(w, text, kind);
            }
            @Override public void openFile(Vfs.Node file, int line) {
                s.editor.openFile(file, line);
                if (s.debug != null) updateDebugTarget(s, Vfs.path(file));
                updateStatus(s);
            }
        };

        s.editor.mount(host);
        s.editor.build(s.editorBox, host);

        s.files = new WorkspaceOps(collab, new WorkspaceOps.Reporter() {
            @Override public void info(String text) { host.toast(text, "info"); }
            @Override public void error(String text) { host.toast(text, "error"); }
        });

        Box filesBox = new Box("column", 0);
        FileTreeWidget tree = new FileTreeWidget(wrap(collab.vfs.root), path -> {
            Vfs.Node file = resolve(path);
            if (file != null && !file.dir) host.openFile(file, 0);
        }, new FileTreeWidget.Handler() {
            @Override public void create(String parentPath, String name, boolean dir) {
                s.files.create(parentPath, name, dir);
            }
            @Override public void rename(String path, String newName) { s.files.rename(path, newName); }
            @Override public void duplicate(String path) { s.files.duplicate(path); }
            @Override public void remove(String path) { s.files.remove(path); }
            @Override public void paste(String source, String target, boolean move) {
                s.files.paste(source, target, move);
            }
            @Override public void external(String path, String how) {
                if ("terminal".equals(how)) {
                    Vfs.Node n = resolve(path);
                    if (n != null) {
                        s.terminalModel.setCwd(n.dir ? n : n.parent);
                        s.terminal.setCwd(s.terminalModel.cwdPath());
                        host.toast("terminal: " + s.terminalModel.cwdPath(), "info");
                    }
                } else {
                    s.files.openExternal(path, how);
                }
            }
            @Override public void find(String path) {
                View search = s.views.get("search");
                if (search instanceof SearchView) {
                    ((SearchView) search).setScope(path);
                    s.side = "search";
                    s.dock = "";
                    s.activity.setActive("search");
                    rebuild(s);
                }
            }
            @Override public void addFolder(String path) { s.files.addFolder(path); }
            @Override public void undo() { s.files.undo(); }
            @Override public void redo() { s.files.redo(); }
            @Override public boolean canUndo() { return s.files.canUndo(); }
            @Override public boolean canRedo() { return s.files.canRedo(); }
        });
        tree.style("width", "100%").style("height", "100%");
        filesBox.add(tree, 1);
        s.panels.put("files", filesBox);

        addView(s, new SearchView(collab), host);
        addView(s, new GitView(workspaceRoot, collab), host);
        addView(s, new ChatView(collab, listener, sessionId, color), host);

        s.host = host;
        s.editor.onBreakpointToggle((path, line) -> {
            if (s.debug == null) return;
            Map<String, java.util.Set<Integer>> bps = new HashMap<>();
            String bound = s.editor.boundPath();
            if (!bound.isEmpty()) bps.put(bound, s.editor.breakpointsFor(bound));
            s.debug.setBreakpoints(bps);
        });
        s.editor.onDebugRequest(path -> {
            ensureDockView(s, "debug");
            updateDebugTarget(s, path);
            s.dock = "debug";
            s.activity.setActive("debug");
            rebuild(s);
        });

        states.put(w.id, s);
        rebuild(s);
    }

    private void addView(State s, View view, View.Host host) {
        view.mount(host);
        Box box = new Box("column", 0);
        box.style("width", "100%").style("height", "100%");
        view.build(box, host);
        s.views.put(view.id(), view);
        s.panels.put(view.id(), box);
    }

    private void ensureDockView(State s, String which) {
        if ("debug".equals(which) && s.debug == null) {
            s.debug = new DebuggerView(toolchain.get(), workspaceRoot, "Main");
            s.debug.setLineListener((file, line) -> s.editor.setDebugLine(s.editor.boundPath(), line));
            s.debugBox = new Box("column", 0);
            s.debugBox.style("width", "100%").style("height", "100%");
            s.debug.mount(s.host);
            s.debug.build(s.debugBox, s.host);
        } else if ("agents".equals(which) && s.agents == null) {
            s.agents = new AgentsView(toolchain.get(), workspaceRoot);
            s.agentsBox = new Box("column", 0);
            s.agentsBox.style("width", "100%").style("height", "100%");
            s.agents.mount(s.host);
            s.agents.build(s.agentsBox, s.host);
        }
    }

    /** Point the debugger at the project containing the editor's bound .java file. */
    private void updateDebugTarget(State s, String boundPath) {
        if (s.debug == null || boundPath == null || !boundPath.endsWith(".java")) return;
        String rel = boundPath.startsWith("/") ? boundPath.substring(1) : boundPath;
        Path diskFile = workspaceRoot.resolve(rel).normalize();
        Path projectDir = diskFile.getParent();
        Path cur = projectDir;
        while (cur != null && cur.startsWith(workspaceRoot)) {
            Path name = cur.getFileName();
            if (name != null && name.toString().equals("src")) {
                projectDir = cur.getParent();
                break;
            }
            cur = cur.getParent();
        }
        String fileName = diskFile.getFileName().toString();
        String mainClass = fileName.substring(0, fileName.length() - ".java".length());
        s.debug.setTarget(projectDir, mainClass);
    }

    private void select(State s, String value) {
        if ("debug".equals(value) || "agents".equals(value)) {
            ensureDockView(s, value);
            if ("debug".equals(value)) updateDebugTarget(s, s.editor.boundPath());
            s.dock = value.equals(s.dock) ? "" : value;
            s.activity.setActive(s.dock.isEmpty() ? s.side : s.dock);
            rebuild(s);
            return;
        }
        if (!s.panels.containsKey(value)) {
            s.activity.setActive(s.side);
            return;
        }
        s.side = value;
        s.dock = "";
        s.activity.setActive(value);
        rebuild(s);
    }

    private void rebuild(State s) {
        Box root = new Box("column", 0);
        Box work = new Box("row", 0);

        s.activity.style("width", "52px").style("flex", "0 0 52px");

        Box side = new Box("column", 0);
        side.style("width", "280px").style("flex", "0 0 280px");
        Box panel = s.panels.get(s.side);
        if (panel != null) side.add(panel, 1);

        Split main = new Split("column", s.editorBox, 1, s.terminal, 0);
        main.style("min-height", "0");

        work.add(s.activity, 0);
        work.add(side, 0);
        work.add(main, 1);

        if (!s.dock.isEmpty()) {
            Box dock = new Box("column", 0);
            dock.style("width", "380px").style("flex", "0 0 380px");
            Box dockPanel = "debug".equals(s.dock) ? s.debugBox : s.agentsBox;
            if (dockPanel != null) dock.add(dockPanel, 1);
            work.add(dock, 0);
        }

        root.add(work, 1);
        s.status.style("height", "24px").style("flex", "0 0 24px");
        root.add(s.status, 0);

        updateStatus(s);
        s.scene = new Scene().setRoot(root);
    }

    private void updateStatus(State s) {
        String active = s.dock.isEmpty() ? s.side : s.dock;
        if (active == null) active = "";
        s.status.clear()
                .addLeft("rio", "accent")
                .addLeft(active, "dim");
        String bound = s.editor == null ? "" : s.editor.boundPath();
        if (!bound.isEmpty()) s.status.addLeft(bound, "plain");
        s.status.addRight("UTF-8", "dim").addRight("Kava", "plain");
    }

    @Override public void onKey(Window w, KeyEvent e) { }
    @Override public void onMouse(Window w, MouseEvent e) { }

    @Override
    public void onClose(Window w) {
        State s = states.remove(w.id);
        if (s == null) return;
        for (View view : s.views.values()) view.unmount();
        if (s.editor != null) s.editor.unmount();
        if (s.debug != null) s.debug.unmount();
        if (s.agents != null) s.agents.unmount();
    }

    @Override
    public String describeWidgets(Window w) {
        State s = states.get(w.id);
        if (s == null || s.scene == null) return "";
        View active = s.views.get(s.side);
        if (active != null) active.beforeDescribe();
        if ("debug".equals(s.dock) && s.debug != null) s.debug.beforeDescribe();
        if ("agents".equals(s.dock) && s.agents != null) s.agents.beforeDescribe();
        return s.scene.describeAll();
    }

    @Override
    public void action(Window w, int widgetId, String op, String value) {
        State s = states.get(w.id);
        if (s != null && s.scene != null) s.scene.action(widgetId, op, value);
    }

    private Vfs.Node resolve(String path) {
        Vfs.Node cur = collab.vfs.root;
        for (String seg : path.split("/")) {
            if (seg.isEmpty()) continue;
            if (cur.children == null) return null;
            cur = cur.children.get(seg);
            if (cur == null) return null;
        }
        return cur;
    }

    private static FileTreeWidget.TreeNode wrap(Vfs.Node node) {
        return new FileTreeWidget.TreeNode() {
            @Override public String name() { return node.name; }
            @Override public boolean isDir() { return node.dir; }
            @Override public String path() { return Vfs.path(node); }
            @Override public Iterable<? extends FileTreeWidget.TreeNode> children() {
                List<FileTreeWidget.TreeNode> out = new ArrayList<>();
                synchronized (node.children) {
                    for (Vfs.Node c : node.children.values()) out.add(wrap(c));
                }
                return out;
            }
        };
    }
}
