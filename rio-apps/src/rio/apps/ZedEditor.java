package rio.apps;

import rio.core.KeyEvent;
import rio.core.MouseEvent;
import rio.core.Wire;
import rio.core.Window;
import rio.ui.CodeEditorWidget;
import rio.ui.FileTreeWidget;
import rio.ui.Panel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A Zed-inspired code editor. This class no longer builds any wire
 * strings itself -- it only composes a {@link Panel} out of a
 * {@link CodeEditorWidget} (index 0, the widget the client targets for
 * tab and debug actions) and a {@link FileTreeWidget} (index 1, which
 * handles its own file-open actions). All the wire format / DOM rendering lives in rio-ui and
 * rio.js, shared with any other app that wants a code editor or a file
 * tree -- ZedEditor itself is just Java composition, same as WidgetDemo.
 */
public class ZedEditor implements App, DomApp {

    private final Collab collab;
    private final Collab.ChangeListener listener;
    private final long sessionId;
    private final String color;

    private final Map<Long, Panel> panels = new HashMap<>();
    private final Map<Long, CodeEditorWidget> editors = new HashMap<>();
    private final Map<Long, WorkspaceOps> ops = new HashMap<>();
    private ToastSink toastSink;
    private EditorView.DefinitionResolver definitionResolver;

    public void setToastSink(ToastSink sink) { this.toastSink = sink; }

    /** Resolve Ctrl+Click / F12 identifiers the same way the IDE workbench does. */
    public void setDefinitionResolver(EditorView.DefinitionResolver resolver) {
        this.definitionResolver = resolver;
    }

    public ZedEditor(Collab collab, Collab.ChangeListener listener, long sessionId, String color) {
        this.collab = collab;
        this.listener = listener;
        this.sessionId = sessionId;
        this.color = color;
    }

    public void openFile(Window w, Vfs.Node file) {
        ensurePanel(w);
        editors.get(w.id).openFile(Vfs.path(file), file.name);
    }

    public void jumpToLine(Window w, int line) {
        ensurePanel(w);
        CodeEditorWidget e = editors.get(w.id);
        if (e != null) e.jumpToLine(line);
    }

    /** Register a breakpoint-toggle listener for this window's editor (path, 1-based line). */
    public void setBreakpointListener(Window w, java.util.function.BiConsumer<String, Integer> l) {
        ensurePanel(w);
        CodeEditorWidget e = editors.get(w.id);
        if (e != null) e.onBreakpointToggle(l);
    }

    /** All breakpoints currently set in this window's editor, keyed by file path (1-based lines). */
    public java.util.Map<String, java.util.Set<Integer>> allBreakpoints(Window w) {
        return BreakpointStore.INSTANCE.legacyMap();
    }

    /** Highlight the current execution line in this window's editor (line &lt;= 0 clears). */
    public void setDebugLine(Window w, String path, int line) {
        ensurePanel(w);
        CodeEditorWidget e = editors.get(w.id);
        if (e != null) e.setDebugLine(toVfsPath(path), line);
    }

    /** Inline debugger values for a line; "" clears the chip. */
    public void setInlineValues(Window w, String path, int line, String text) {
        ensurePanel(w);
        CodeEditorWidget e = editors.get(w.id);
        if (e != null) e.setInlineValues(toVfsPath(path), line, text);
    }

    /** Map an absolute path under the workspace root (or a relative one) to a Vfs path. */
    private String toVfsPath(String path) {
        if (path == null) return "";
        String p = path.replace('\\', '/');
        if (collab.root != null) {
            String root = collab.root.toAbsolutePath().toString().replace('\\', '/');
            if (root.endsWith("/")) root = root.substring(0, root.length() - 1);
            if (p.equals(root)) return "/";
            if (p.startsWith(root + "/")) p = p.substring(root.length());
        }
        return p.startsWith("/") ? p : "/" + p;
    }

    /** Open a declaration (absolute disk path or VFS path) and jump to its line. */
    private void reveal(CodeEditorWidget editor, String path, int line) {
        if (editor == null || path == null || path.isEmpty()) return;
        String vfs = toVfsPath(path);
        Vfs.Node n = resolve(vfs);
        if (n == null && collab.root != null) {
            // A file found by ClassSource but not yet in the in-memory VFS.
            java.nio.file.Path disk = java.nio.file.Path.of(path);
            java.nio.file.Path root = collab.root.toAbsolutePath();
            if (java.nio.file.Files.isRegularFile(disk)) {
                java.nio.file.Path rel = disk.toAbsolutePath().normalize();
                if (rel.startsWith(root)) rel = root.relativize(rel);
                String relPath = rel.toString().replace('\\', '/');
                n = collab.vfs.addFileFromDisk(relPath, disk);
                vfs = "/" + relPath;
            }
        }
        if (n == null || n.dir) return;
        editor.openFile(vfs, n.name);
        if (line > 0) editor.jumpToLine(line);
    }

    /** Register a "debug the current file" listener for this window's editor. */
    public void onDebugRequest(Window w, java.util.function.Consumer<String> listener) {
        ensurePanel(w);
        CodeEditorWidget e = editors.get(w.id);
        if (e != null) e.onDebugRequest(listener);
    }

    /** Register a "run to this line" listener for this window's editor. */
    public void onRunToCursor(Window w, java.util.function.Consumer<Integer> listener) {
        ensurePanel(w);
        CodeEditorWidget e = editors.get(w.id);
        if (e != null) e.onRunToCursor(listener);
    }

    /** Path of the file currently bound in this window's editor, or "" if none (untitled). */
    public String getBoundPath(Window w) {
        CodeEditorWidget e = editors.get(w.id);
        return e == null ? "" : e.getBoundPath();
    }

    @Override public String name() { return "zed"; }

    @Override public String layoutState(Window w) {
        CodeEditorWidget e = editors.get(w.id);
        if (e == null) return "";
        return "open=" + Wire.encode(e.tabsState())
                + ";active=" + Wire.encode(e.getBoundPath());
    }

    @Override public void restoreLayout(Window w, String state) {
        CodeEditorWidget e = editors.get(w.id);
        if (e == null || state == null || state.isEmpty()) return;
        String open = "", active = e.getBoundPath();
        for (String part : state.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            if ("open".equals(part.substring(0, eq))) open = Wire.decode(part.substring(eq + 1));
            else if ("active".equals(part.substring(0, eq))) active = Wire.decode(part.substring(eq + 1));
        }
        if (!open.isEmpty()) e.restoreTabs(open, active);
    }

    @Override
    public void onOpen(Window w) { ensurePanel(w); }

    private void ensurePanel(Window w) {
        if (panels.containsKey(w.id)) return;

        CodeEditorWidget.CollabPort port = new CodeEditorWidget.CollabPort() {
            @Override public String getContent(String path) {
                Vfs.Node n = resolve(path);
                return n == null || n.content == null ? "" : n.content;
            }
            @Override public void setContent(String path, String value) {
                Vfs.Node n = resolve(path);
                if (n != null) {
                    n.content = value;
                    collab.markDirty(path);
                    collab.broadcastChange(path, listener, w.id);
                }
            }
            @Override public boolean isDirty(String path) { return collab.isDirty(path); }
            @Override public void save(String path) {
                if (!path.isEmpty()) collab.persist(path, getContent(path));
            }
            @Override public void discard(String path) {
                if (!path.isEmpty()) collab.reload(path, listener, w.id);
            }
            @Override public void subscribe(String path) { collab.subscribe(path, listener, w.id, sessionId, color); }
            @Override public void unsubscribe(String path) { collab.unsubscribe(path, listener, w.id); }
            @Override public String language(String path) { return languageFor(path); }
            @Override public String gutterMarks(String path) {
                if (collab.root == null) return "";
                String rel = path.startsWith("/") ? path.substring(1) : path;
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<Integer, Character> e : GitDiffUtil.gutterMarks(collab.root, rel).entrySet()) {
                    sb.append(e.getKey()).append(',').append(e.getValue()).append(';');
                }
                return sb.toString();
            }
            @Override public String viewers(String path) {
                StringBuilder sb = new StringBuilder();
                for (Collab.Viewer v : collab.viewers(path, sessionId)) {
                    sb.append(v.sessionId).append(',').append(v.color).append(';');
                }
                return sb.toString();
            }
            @Override public String blame(String path) {
                if (collab.root == null) return "";
                String rel = path.startsWith("/") ? path.substring(1) : path;
                return GitBlameUtil.blameBlob(collab.root, rel);
            }
            @Override public java.util.Set<Integer> breakpoints(String path) {
                return BreakpointStore.INSTANCE.lines(path);
            }
            @Override public String breakpointBlob(String path) {
                return BreakpointStore.INSTANCE.describeBlob(path);
            }
            @Override public boolean toggleBreakpoint(String path, int line) {
                BreakpointStore.INSTANCE.toggle(path, line);
                return true;
            }
        };

        CodeEditorWidget editor = new CodeEditorWidget(port);
        editor.onOpenRequest(path -> {
            Vfs.Node n = resolve(path);
            if (n != null && !n.dir) editor.openFile(path, n.name);
        });
        editor.onRevealRequest((path, line) -> reveal(editor, path, line));
        editor.onDefinitionRequest((word, path, line, col) -> {
            EditorView.DefinitionResolver r = definitionResolver;
            if (r == null || path == null || path.isEmpty()) return;
            ClassSource.Decl decl = r.resolve(word, path, port.getContent(path));
            if (decl != null) reveal(editor, decl.path.toString(), decl.line);
        });

        final WorkspaceOps fs = new WorkspaceOps(collab, new WorkspaceOps.Reporter() {
            @Override public void info(String text) { toast(w, text, "info"); }
            @Override public void error(String text) { toast(w, text, "error"); }
        });
        ops.put(w.id, fs);
        FileTreeWidget tree = new FileTreeWidget(wrap(collab.vfs.root), path -> {
            Vfs.Node n = resolve(path);
            if (n != null && !n.dir) editor.openFile(path, n.name);
        }, new FileTreeWidget.Handler() {
            @Override public void create(String parentPath, String name, boolean dir) {
                fs.create(parentPath, name, dir);
            }
            @Override public void rename(String path, String newName) { fs.rename(path, newName); }
            @Override public void duplicate(String path) { fs.duplicate(path); }
            @Override public void remove(String path) { fs.remove(path); }
            @Override public void paste(String source, String target, boolean move) {
                fs.paste(source, target, move);
            }
            @Override public void external(String path, String how) { fs.openExternal(path, how); }
            @Override public void find(String path) {
                toast(w, "Find in Folder is available in the IDE workbench", "info");
            }
            @Override public void addFolder(String path) { fs.addFolder(path); }
            @Override public void undo() { fs.undo(); }
            @Override public void redo() { fs.redo(); }
            @Override public boolean canUndo() { return fs.canUndo(); }
            @Override public boolean canRedo() { return fs.canRedo(); }
        });

        Panel panel = new Panel();
        panel.add(editor); // index 0 -- tab/debug actions target this editor widget
        panel.add(tree);   // index 1

        panels.put(w.id, panel);
        editors.put(w.id, editor);
    }

    @Override public void onKey(Window w, KeyEvent e) { /* editing happens client-side, in the textarea */ }
    @Override public void onMouse(Window w, MouseEvent e) { /* clicks happen client-side */ }

    @Override
    public void onClose(Window w) {
        CodeEditorWidget e = editors.remove(w.id);
        if (e != null) e.cleanup();
        panels.remove(w.id);
        ops.remove(w.id);
    }

    @Override
    public String describeWidgets(Window w) {
        Panel p = panels.get(w.id);
        return p == null ? "" : p.describeAll();
    }

    @Override
    public void action(Window w, int widgetId, String op, String value) {
        Panel p = panels.get(w.id);
        if (p != null) p.action(widgetId, op, value);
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

    private void toast(Window w, String text, String kind) {
        if (toastSink != null) toastSink.toast(w, text, kind);
    }

    private static String languageFor(String path) {
        if (path.endsWith(".c") || path.endsWith(".h")) return "c";
        if (path.endsWith(".java")) return "java";
        if (path.endsWith(".js")) return "js";
        if (path.endsWith(".rc") || path.endsWith(".sh")) return "shell";
        return "text";
    }
}
