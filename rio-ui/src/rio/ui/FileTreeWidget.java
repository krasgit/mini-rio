package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

import java.util.function.Consumer;

/**
 * Full-pane recursive file tree sidebar -- the same wire format/client
 * rendering ZedEditor originally built ad-hoc, now a first-class
 * rio-ui widget so any app can embed a file browser without touching
 * rio.js. Takes a small structural view over whatever tree the caller
 * actually has (e.g. an app's Vfs.Node) rather than depending on it
 * directly -- rio-ui must not depend on rio-apps.
 */
public class FileTreeWidget extends AbstractWidget {

    /** Minimal structural view over an arbitrary tree; implement this over your own node type. */
    public interface TreeNode {
        String name();
        boolean isDir();
        String path();
        Iterable<? extends TreeNode> children();
    }

    /** Optional explorer operations; the host app owns the filesystem and supplies these. */
    public interface Handler {
        default void create(String parentPath, String name, boolean dir) {}
        default void rename(String path, String newName) {}
        default void duplicate(String path) {}
        default void remove(String path) {}
        default void paste(String sourcePath, String targetPath, boolean move) {}
        default void external(String path, String how) {}
        default void find(String path) {}
        default void addFolder(String path) {}
        default void undo() {}
        default void redo() {}
        default boolean canUndo() { return false; }
        default boolean canRedo() { return false; }
    }

    private final TreeNode root;
    private final Consumer<String> onOpenFile;
    private final Handler handler;
    private String selectedPath = "";

    public FileTreeWidget(TreeNode root, Consumer<String> onOpenFile) {
        this(root, onOpenFile, null);
    }

    public FileTreeWidget(TreeNode root, Consumer<String> onOpenFile, Handler handler) {
        this.root = root;
        this.onOpenFile = onOpenFile;
        this.handler = handler;
    }

    public FileTreeWidget setSelected(String path) {
        this.selectedPath = path == null ? "" : path;
        return this;
    }

    public String selectedPath() { return selectedPath; }

    @Override public int row() { return 0; }
    @Override public int col() { return 0; }
    @Override public int width() { return 0; }
    @Override public void paint(Surface s) { /* full-pane widget; ASCII mode not supported */ }
    @Override public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        StringBuilder sb = new StringBuilder();
        appendTree(root, 0, sb);
        String state = handler == null ? ""
                : " canundo=" + (handler.canUndo() ? "1" : "0")
                + " canredo=" + (handler.canRedo() ? "1" : "0");
        String sel = (selectedPath == null || selectedPath.isEmpty()) ? "" : " selected=" + Wire.encode(selectedPath);
        return "filetree id=" + id + " tree=" + Wire.encode(sb.toString()) + state + sel
                + " style=" + encodeStyles();
    }

    private void appendTree(TreeNode node, int depth, StringBuilder sb) {
        for (TreeNode c : node.children()) {
            sb.append(depth).append(',').append(c.isDir() ? 'd' : 'f').append(',')
                    .append(c.path()).append(',').append(c.name()).append(';');
            if (c.isDir()) appendTree(c, depth + 1, sb);
        }
    }

    @Override
    public void onAction(String op, String value) {
        if ("open".equals(op)) {
            if (onOpenFile != null) onOpenFile.accept(value);
            return;
        }
        if (handler == null) return;
        String[] parts = value == null ? new String[0] : value.split("\t", -1);
        if ("createfile".equals(op) && parts.length >= 2) {
            handler.create(parts[0], parts[1], false);
        } else if ("createfolder".equals(op) && parts.length >= 2) {
            handler.create(parts[0], parts[1], true);
        } else if ("rename".equals(op) && parts.length >= 2) {
            handler.rename(parts[0], parts[1]);
        } else if ("duplicate".equals(op)) {
            handler.duplicate(value);
        } else if ("remove".equals(op)) {
            handler.remove(value);
        } else if ("paste".equals(op) && parts.length >= 3) {
            handler.paste(parts[0], parts[1], "1".equals(parts[2]));
        } else if ("external".equals(op) && parts.length >= 2) {
            handler.external(parts[1], parts[0]);
        } else if ("find".equals(op)) {
            handler.find(value);
        } else if ("addfolder".equals(op)) {
            handler.addFolder(value);
        } else if ("undo".equals(op)) {
            handler.undo();
        } else if ("redo".equals(op)) {
            handler.redo();
        }
    }
}
