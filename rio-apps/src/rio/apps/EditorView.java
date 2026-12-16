package rio.apps;

import rio.ui.Box;
import rio.ui.CodeEditorWidget;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reusable code-editor view backed by {@link CodeEditorWidget}. It owns the
 * collaboration port and file resolution, so an IdeApp can embed a full
 * editor without depending on {@link ZedEditor}'s window-specific Map state.
 */
public class EditorView implements View {

    /**
     * Prefix for a source file that lives outside the workspace (typically a
     * corelib file opened from the debugger). The editor shows it read-only and
     * the rest of the app treats the whole string as the tab path.
     */
    public static final String EXTERNAL_PREFIX = "@external:";

    /** Resolves an identifier to its declaration for F12 / Ctrl+Click. */
    public interface DefinitionResolver {
        ClassSource.Decl resolve(String word, String path, String text);
    }

    private final Collab collab;
    private final Collab.ChangeListener listener;
    private final long sessionId;
    private final String color;

    private Host host;
    private CodeEditorWidget editor;
    private DefinitionResolver definitionResolver;
    private final Map<String, String> externalContent = new ConcurrentHashMap<>();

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
                if (isExternal(path)) return externalText(path);
                Vfs.Node n = resolve(path);
                return n == null || n.content == null ? "" : n.content;
            }
            @Override public void setContent(String path, String value) {
                if (isExternal(path)) return;
                Vfs.Node n = resolve(path);
                if (n != null) {
                    n.content = value;
                    collab.markDirty(path);
                    collab.broadcastChange(path, listener, host.windowId());
                }
            }
            @Override public boolean isDirty(String path) { return !isExternal(path) && collab.isDirty(path); }
            @Override public void save(String path) {
                if (!path.isEmpty() && !isExternal(path)) collab.persist(path, getContent(path));
            }
            @Override public void discard(String path) {
                if (!path.isEmpty() && !isExternal(path)) collab.reload(path, listener, host.windowId());
            }
            @Override public void subscribe(String path) {
                if (isExternal(path)) return;
                collab.subscribe(path, listener, host.windowId(), sessionId, color);
            }
            @Override public void unsubscribe(String path) {
                if (isExternal(path)) return;
                collab.unsubscribe(path, listener, host.windowId());
            }
            @Override public String language(String path) { return languageFor(path); }
            @Override public String gutterMarks(String path) {
                if (collab.root == null || isExternal(path)) return "";
                String rel = path.startsWith("/") ? path.substring(1) : path;
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<Integer, Character> e : GitDiffUtil.gutterMarks(collab.root, rel).entrySet()) {
                    sb.append(e.getKey()).append(',').append(e.getValue()).append(';');
                }
                return sb.toString();
            }
            @Override public String viewers(String path) {
                if (isExternal(path)) return "";
                StringBuilder sb = new StringBuilder();
                for (Collab.Viewer v : collab.viewers(path, sessionId)) {
                    sb.append(v.sessionId).append(',').append(v.color).append(';');
                }
                return sb.toString();
            }
            @Override public String blame(String path) {
                if (collab.root == null || isExternal(path)) return "";
                String rel = path.startsWith("/") ? path.substring(1) : path;
                return GitBlameUtil.blameBlob(collab.root, rel);
            }
            @Override public java.util.Set<Integer> breakpoints(String path) {
                return isExternal(path) ? java.util.Set.of() : BreakpointStore.INSTANCE.lines(path);
            }
            @Override public String breakpointBlob(String path) {
                return isExternal(path) ? "" : BreakpointStore.INSTANCE.describeBlob(path);
            }
            @Override public boolean toggleBreakpoint(String path, int line) {
                if (isExternal(path)) return false;
                BreakpointStore.INSTANCE.toggle(path, line);
                return true;
            }
            @Override public boolean readOnly(String path) { return isExternal(path); }
        };

        editor = new CodeEditorWidget(port);
        editor.style("width", "100%").style("height", "100%");
        editor.onOpenRequest(path -> {
            Vfs.Node n = resolve(path);
            if (n != null && !n.dir) editor.openFile(path, n.name);
        });
        editor.onDefinitionRequest((word, path, line, col) -> {
            DefinitionResolver r = definitionResolver;
            if (r == null || path == null || path.isEmpty()) return;
            ClassSource.Decl decl = r.resolve(word, path, port.getContent(path));
            if (decl != null) revealFile(decl.path.toString(), decl.line);
        });
        editor.onRevealRequest((path, line) -> revealFile(path, line));
        root.add(editor, 1);
    }

    public CodeEditorWidget editor() { return editor; }

    public void setDefinitionResolver(DefinitionResolver r) { this.definitionResolver = r; }

    public String boundPath() { return editor == null ? "" : editor.getBoundPath(); }

    /** Tab list for layout snapshots. */
    public String tabsState() { return editor == null ? "" : editor.tabsState(); }

    /** Restore tabs and active file from a layout snapshot. */
    public void restoreTabs(String blob, String active) {
        if (editor != null) editor.restoreTabs(blob, active);
    }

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
        if (editor != null) editor.setInlineValues(inlinePath(path), line, text);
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
        String vfsPath = inlinePath(path);
        if (isExternal(vfsPath)) {
            openExternal(vfsPath, line);
            editor.setDebugLine(vfsPath, line);
            return;
        }
        Vfs.Node n = vfsPath == null ? null : resolve(vfsPath);
        if (n == null || n.dir) {
            // A stop inside a corelib method: show the real source read-only.
            String ext = externalFor(path);
            if (ext != null) {
                openExternal(ext, line);
                editor.setDebugLine(ext, line);
            } else {
                editor.clearDebugLine();
            }
            return;
        }
        if (!vfsPath.equals(editor.getBoundPath())) editor.openFile(vfsPath, n.name);
        editor.setDebugLine(vfsPath, line);
    }

    /** Map an absolute path under the workspace root (or a relative one) to a Vfs path like "/project/x/src/Main.java". */
    private String toVfsPath(String path) {
        if (isExternal(path)) return path;
        String p = path.replace('\\', '/');
        if (collab.root != null) {
            String root = collab.root.toAbsolutePath().toString().replace('\\', '/');
            if (root.endsWith("/")) root = root.substring(0, root.length() - 1);
            if (p.equals(root)) return "/";
            if (p.startsWith(root + "/")) p = p.substring(root.length());
        }
        return p.startsWith("/") ? p : "/" + p;
    }

    /** Like {@link #toVfsPath} but preserves the read-only external prefix. */
    private String inlinePath(String path) {
        if (path == null) return "";
        String vfs = toVfsPath(path);
        if (isExternal(vfs)) return vfs;
        Vfs.Node n = resolve(vfs);
        if (n != null) return vfs;
        String ext = externalFor(path);
        return ext != null ? ext : vfs;
    }

    public static boolean isExternal(String path) {
        return path != null && path.startsWith(EXTERNAL_PREFIX);
    }

    /** Turn a real source path into an external tab path, or null when it is not a file. */
    private String externalFor(String path) {
        if (path == null || path.isEmpty()) return null;
        try {
            Path p = Path.of(path);
            if (Files.isRegularFile(p)) return EXTERNAL_PREFIX + p.toAbsolutePath().normalize();
        } catch (RuntimeException ignored) { }
        return null;
    }

    private String externalText(String path) {
        return externalContent.computeIfAbsent(path, p -> {
            try {
                return Files.readString(Path.of(p.substring(EXTERNAL_PREFIX.length())),
                        StandardCharsets.UTF_8);
            } catch (Exception e) {
                return "// cannot read " + p.substring(EXTERNAL_PREFIX.length()) + ": " + e.getMessage() + "\n";
            }
        });
    }

    /** Open a real file outside the workspace as a read-only tab. */
    private void openExternal(String externalPath, int line) {
        if (editor == null || !isExternal(externalPath)) return;
        String disk = externalPath.substring(EXTERNAL_PREFIX.length());
        String name = disk.substring(Math.max(disk.lastIndexOf('/'), disk.lastIndexOf('\\')) + 1);
        if (!externalPath.equals(editor.getBoundPath())) editor.openFile(externalPath, name);
        if (line > 0) editor.jumpToLine(line);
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
        if (isExternal(path)) { openExternal(path, line); return; }
        String vfsPath = toVfsPath(path);
        Vfs.Node n = resolve(vfsPath);
        if (n == null && collab.root != null) {
            // A declaration found on disk but not yet registered in the Vfs.
            try {
                Path disk = Path.of(path);
                Path root = collab.root.toAbsolutePath();
                if (Files.isRegularFile(disk)) {
                    Path rel = disk.toAbsolutePath().normalize();
                    if (rel.startsWith(root)) rel = root.relativize(rel);
                    String relPath = rel.toString().replace('\\', '/');
                    n = collab.vfs.addFileFromDisk(relPath, disk);
                    vfsPath = "/" + relPath;
                }
            } catch (RuntimeException ignored) { }
        }
        if (n != null && !n.dir) {
            editor.openFile(vfsPath, n.name);
            if (line > 0) editor.jumpToLine(line);
            return;
        }
        // Outside the workspace (e.g. corelib): open the real file read-only.
        String ext = externalFor(path);
        if (ext != null) openExternal(ext, line);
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
