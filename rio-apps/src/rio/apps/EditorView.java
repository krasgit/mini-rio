package rio.apps;

import rio.ui.Box;
import rio.ui.CodeEditorWidget;

import java.util.Map;

/**
 * Reusable code-editor view backed by {@link CodeEditorWidget}. It owns the
 * collaboration port and file resolution, so an IdeApp can embed a full
 * editor without depending on {@link ZedEditor}'s window-specific Map state.
 */
public class EditorView implements View {

    private final Collab collab;
    private final Collab.ChangeListener listener;
    private final long sessionId;
    private final String color;

    private Host host;
    private CodeEditorWidget editor;

    public EditorView(Collab collab, Collab.ChangeListener listener, long sessionId, String color) {
        this.collab = collab;
        this.listener = listener;
        this.sessionId = sessionId;
        this.color = color;
    }

    @Override public String id() { return "editor"; }
    @Override public String title() { return "Editor"; }

    @Override
    public void build(Box root, Host host) {
        this.host = host;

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
                    collab.broadcastChange(path, listener, host.windowId());
                }
            }
            @Override public boolean isDirty(String path) { return collab.isDirty(path); }
            @Override public void save(String path) {
                if (!path.isEmpty()) collab.persist(path, getContent(path));
            }
            @Override public void discard(String path) {
                if (!path.isEmpty()) collab.reload(path, listener, host.windowId());
            }
            @Override public void subscribe(String path) {
                collab.subscribe(path, listener, host.windowId(), sessionId, color);
            }
            @Override public void unsubscribe(String path) {
                collab.unsubscribe(path, listener, host.windowId());
            }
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

        editor = new CodeEditorWidget(port);
        editor.style("width", "100%").style("height", "100%");
        editor.onOpenRequest(path -> {
            Vfs.Node n = resolve(path);
            if (n != null && !n.dir) editor.openFile(path, n.name);
        });
        root.add(editor, 1);
    }

    public CodeEditorWidget editor() { return editor; }

    public String boundPath() { return editor == null ? "" : editor.getBoundPath(); }

    public void openFile(Vfs.Node file, int line) {
        if (editor == null || file == null || file.dir) return;
        editor.openFile(Vfs.path(file), file.name);
        if (line > 0) editor.jumpToLine(line);
    }

    public void openFile(String path, String name) {
        if (editor != null) editor.openFile(path, name);
    }

    public void jumpToLine(int line) {
        if (editor != null) editor.jumpToLine(line);
    }

    public java.util.Set<Integer> breakpointsFor(String path) {
        return editor == null ? java.util.Set.of() : editor.breakpointsFor(path);
    }

    public void setDebugLine(String path, int line) {
        if (editor != null) editor.setDebugLine(path, line);
    }

    /** Inline debugger values for a line; "" clears the chip. */
    public void setInlineValues(String path, int line, String text) {
        if (editor != null) editor.setInlineValues(toVfsPath(path), line, text);
    }

    /** Route identifier hover to the debugger; the function returns the value or null. */
    public void setHoverEvaluator(java.util.function.Function<String, String> f) {
        if (editor != null) editor.setHoverEvaluator(f);
    }

    /**
     * Show a gdb stop by absolute or workspace-relative source path. Only files
     * that exist in the Vfs and have a .java extension are marked; runtime C
     * frames (or unknown paths) just clear the previous marker.
     */
    public void showDebugStop(String path, int line) {
        if (editor == null) return;
        if (line <= 0 || path == null || !path.endsWith(".java")) { editor.clearDebugLine(); return; }
        String vfsPath = toVfsPath(path);
        Vfs.Node n = vfsPath == null ? null : resolve(vfsPath);
        if (n == null || n.dir) { editor.clearDebugLine(); return; }
        if (!vfsPath.equals(editor.getBoundPath())) editor.openFile(vfsPath, n.name);
        editor.setDebugLine(vfsPath, line);
    }

    /** Map an absolute path under the workspace root (or a relative one) to a Vfs path like "/project/x/src/Main.java". */
    private String toVfsPath(String path) {
        String p = path.replace('\\', '/');
        if (collab.root != null) {
            String root = collab.root.toAbsolutePath().toString().replace('\\', '/');
            if (root.endsWith("/")) root = root.substring(0, root.length() - 1);
            if (p.equals(root)) return "/";
            if (p.startsWith(root + "/")) p = p.substring(root.length());
        }
        return p.startsWith("/") ? p : "/" + p;
    }

    public void onBreakpointToggle(java.util.function.BiConsumer<String, Integer> l) {
        if (editor != null) editor.onBreakpointToggle(l);
    }

    public void onDebugRequest(java.util.function.Consumer<String> l) {
        if (editor != null) editor.onDebugRequest(l);
    }

    public void onRunToCursor(java.util.function.Consumer<Integer> l) {
        if (editor != null) editor.onRunToCursor(l);
    }

    /** Open a workspace-relative or absolute source path at a 1-based line. */
    public void revealFile(String path, int line) {
        if (editor == null || path == null || path.isEmpty()) return;
        String vfsPath = toVfsPath(path);
        Vfs.Node n = resolve(vfsPath);
        if (n != null && !n.dir) {
            editor.openFile(vfsPath, n.name);
            if (line > 0) editor.jumpToLine(line);
        }
    }

    @Override
    public void unmount() {
        if (editor != null) editor.cleanup();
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

    private static String languageFor(String path) {
        if (path.endsWith(".c") || path.endsWith(".h")) return "c";
        if (path.endsWith(".java")) return "java";
        if (path.endsWith(".js")) return "js";
        if (path.endsWith(".rc") || path.endsWith(".sh")) return "shell";
        return "text";
    }
}
