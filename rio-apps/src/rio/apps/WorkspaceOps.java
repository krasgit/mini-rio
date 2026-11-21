package rio.apps;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * Filesystem operations behind the explorer context menu. Keeps a small
 * per-view undo/redo stack and mirrors each mutation into both the
 * shared in-memory Vfs and the real workspace on disk.
 */
final class WorkspaceOps {

    interface Reporter {
        void info(String text);
        void error(String text);
    }

    private interface Cmd {
        void undo();
        void redo();
    }

    private final Collab collab;
    private final Reporter reporter;
    private final List<Cmd> undoStack = new ArrayList<>();
    private final List<Cmd> redoStack = new ArrayList<>();

    WorkspaceOps(Collab collab, Reporter reporter) {
        this.collab = collab;
        this.reporter = reporter;
    }

    synchronized boolean canUndo() { return !undoStack.isEmpty(); }
    synchronized boolean canRedo() { return !redoStack.isEmpty(); }

    synchronized void undo() {
        if (undoStack.isEmpty()) {
            reporter.info("nothing to undo");
            return;
        }
        Cmd c = undoStack.remove(undoStack.size() - 1);
        c.undo();
        redoStack.add(c);
        reporter.info("undo");
    }

    synchronized void redo() {
        if (redoStack.isEmpty()) {
            reporter.info("nothing to redo");
            return;
        }
        Cmd c = redoStack.remove(redoStack.size() - 1);
        c.redo();
        undoStack.add(c);
        reporter.info("redo");
    }

    synchronized void create(String parentPath, String rawName, boolean dir) {
        Vfs.Node parent = resolve(parentPath);
        String name = clean(rawName);
        if (parent == null || !parent.dir) {
            reporter.error("target folder not found");
            return;
        }
        if (name.isEmpty()) {
            reporter.error("invalid name");
            return;
        }
        if (parent.children.containsKey(name)) {
            reporter.error("already exists: " + name);
            return;
        }
        final String path = join(parentPath, name);
        final Vfs.Node target = parent;
        Cmd cmd = new Cmd() {
            @Override public void redo() { createRaw(target, name, dir); }
            @Override public void undo() { removeRaw(path, true); }
        };
        perform(cmd);
        reporter.info((dir ? "created folder " : "created file ") + path);
    }

    synchronized void rename(String path, String rawName) {
        Vfs.Node node = resolve(path);
        if (node == null || node.parent == null) {
            reporter.error("cannot rename this item");
            return;
        }
        String name = clean(rawName);
        if (name.isEmpty()) {
            reporter.error("invalid name");
            return;
        }
        final Vfs.Node parent = node.parent;
        final String oldName = node.name;
        if (name.equals(oldName)) return;
        if (parent.children.containsKey(name)) {
            reporter.error("already exists: " + name);
            return;
        }
        final String parentPath = Vfs.path(parent);
        final String oldPath = join(parentPath, oldName);
        final String newPath = join(parentPath, name);
        Cmd cmd = new Cmd() {
            @Override public void redo() {
                parent.children.remove(oldName);
                node.name = name;
                parent.children.put(name, node);
                moveDisk(diskPath(oldPath), diskPath(newPath));
            }
            @Override public void undo() {
                parent.children.remove(name);
                node.name = oldName;
                parent.children.put(oldName, node);
                moveDisk(diskPath(newPath), diskPath(oldPath));
            }
        };
        perform(cmd);
        reporter.info("renamed " + oldName + " to " + name);
    }

    synchronized void duplicate(String path) {
        Vfs.Node node = resolve(path);
        if (node == null || node.parent == null) {
            reporter.error("cannot duplicate this item");
            return;
        }
        final Vfs.Node parent = node.parent;
        final String targetName = uniqueName(parent, node.name, node.dir);
        final String targetPath = join(Vfs.path(parent), targetName);
        final Vfs.Node snapshot = copyTree(node, targetName);
        Cmd cmd = new Cmd() {
            @Override public void redo() {
                Vfs.Node copy = copyTree(snapshot, targetName);
                parent.addChild(copy);
                writeTree(copy, targetPath);
            }
            @Override public void undo() { removeRaw(targetPath, true); }
        };
        perform(cmd);
        reporter.info("duplicated as " + targetPath);
    }

    synchronized void paste(String sourcePath, String targetDirPath, boolean move) {
        Vfs.Node source = resolve(sourcePath);
        Vfs.Node targetDir = resolve(targetDirPath);
        if (source == null || source.parent == null || targetDir == null || !targetDir.dir) {
            reporter.error("cannot paste here");
            return;
        }
        if (source.dir && (targetDirPath.equals(sourcePath)
                || targetDirPath.startsWith(sourcePath + "/"))) {
            reporter.error("cannot paste a folder into itself");
            return;
        }
        final String targetName = uniqueName(targetDir, source.name, source.dir);
        final String targetPath = join(targetDirPath, targetName);
        if (move) {
            final Vfs.Node oldParent = source.parent;
            final String oldName = source.name;
            final String oldPath = join(Vfs.path(oldParent), oldName);
            Cmd cmd = new Cmd() {
                @Override public void redo() {
                    oldParent.children.remove(oldName);
                    source.name = targetName;
                    targetDir.addChild(source);
                    moveDisk(diskPath(oldPath), diskPath(targetPath));
                }
                @Override public void undo() {
                    targetDir.children.remove(targetName);
                    source.name = oldName;
                    oldParent.addChild(source);
                    moveDisk(diskPath(targetPath), diskPath(oldPath));
                }
            };
            perform(cmd);
            reporter.info("moved to " + targetPath);
        } else {
            final Vfs.Node snapshot = copyTree(source, targetName);
            Cmd cmd = new Cmd() {
                @Override public void redo() {
                    Vfs.Node copy = copyTree(snapshot, targetName);
                    targetDir.addChild(copy);
                    writeTree(copy, targetPath);
                }
                @Override public void undo() { removeRaw(targetPath, true); }
            };
            perform(cmd);
            reporter.info("copied to " + targetPath);
        }
    }

    synchronized void remove(String path) {
        Vfs.Node node = resolve(path);
        if (node == null || node.parent == null) {
            reporter.error("cannot remove this item");
            return;
        }
        final Vfs.Node parent = node.parent;
        final String name = node.name;
        final String shown = path;
        Cmd cmd = new Cmd() {
            @Override public void redo() {
                parent.children.remove(name);
                node.parent = null;
            }
            @Override public void undo() {
                node.parent = parent;
                parent.children.put(name, node);
            }
        };
        perform(cmd);
        reporter.info("removed " + shown + " from project");
    }

    synchronized void addFolder(String rawPath) {
        if (collab.root == null) {
            reporter.error("workspace is not on disk");
            return;
        }
        String raw = rawPath == null ? "" : rawPath.trim();
        if (raw.isEmpty()) return;
        final Path external = Paths.get(raw);
        if (!Files.isDirectory(external)) {
            reporter.error("not a folder: " + raw);
            return;
        }
        Path base = external.getFileName();
        String suggested = base == null ? "folder" : base.toString();
        final Vfs.Node root = collab.vfs.root;
        final String name = uniqueName(root, suggested, true);
        final Path link = collab.root.resolve(name);
        try {
            linkFolder(link, external);
        } catch (Exception e) {
            reporter.error("cannot add folder: " + e.getMessage());
            return;
        }
        final Vfs.Node added = collab.vfs.addDirFromDisk(name, link);
        root.children.remove(name);
        added.parent = null;
        final String addedPath = join("/", name);
        Cmd cmd = new Cmd() {
            @Override public void redo() {
                try {
                    if (!Files.exists(link)) linkFolder(link, external);
                } catch (Exception e) {
                    reporter.error("cannot link folder: " + e.getMessage());
                }
                root.addChild(added);
            }
            @Override public void undo() {
                root.children.remove(name);
                added.parent = null;
                try { runTool("rm", "-f", link.toString()); }
                catch (Exception e) { reporter.error("cannot unlink folder: " + e.getMessage()); }
            }
        };
        perform(cmd);
        reporter.info("added folder " + addedPath);
    }

    synchronized void openExternal(String path, String how) {
        Path target = diskPath(path);
        if (target == null) {
            reporter.error("workspace is not on disk");
            return;
        }
        Path cwd = Files.isDirectory(target) || target.getParent() == null
                ? target : target.getParent();
        try {
            if ("terminal".equals(how)) {
                launchTerminal(cwd);
            } else if ("reveal".equals(how)) {
                new ProcessBuilder("xdg-open", cwd.toString()).start();
            } else {
                new ProcessBuilder("xdg-open", target.toString()).start();
            }
            reporter.info("opened " + path);
        } catch (Exception e) {
            reporter.error("cannot open: " + e.getMessage());
        }
    }

    private void perform(Cmd cmd) {
        cmd.redo();
        undoStack.add(cmd);
        redoStack.clear();
    }

    private void createRaw(Vfs.Node parent, String name, boolean dir) {
        Vfs.Node n = new Vfs.Node(name, dir);
        parent.addChild(n);
        Path disk = diskPath(Vfs.path(n));
        if (disk == null) return;
        try {
            if (dir) {
                Files.createDirectories(disk);
            } else {
                if (disk.getParent() != null) Files.createDirectories(disk.getParent());
                if (!Files.exists(disk)) Files.createFile(disk);
            }
        } catch (IOException e) {
            reporter.error("create failed: " + e.getMessage());
        }
    }

    private void removeRaw(String path, boolean fromDisk) {
        Vfs.Node n = resolve(path);
        if (n == null || n.parent == null) return;
        Vfs.Node parent = n.parent;
        parent.children.remove(n.name);
        n.parent = null;
        if (fromDisk) {
            Path disk = diskPath(path);
            if (disk != null) deleteDisk(disk);
        }
    }

    private void moveDisk(Path from, Path to) {
        if (from == null || to == null) return;
        try {
            if (!Files.exists(from)) return;
            if (to.getParent() != null) Files.createDirectories(to.getParent());
            runTool("mv", from.toString(), to.toString());
        } catch (IOException e) {
            reporter.error("move failed: " + e.getMessage());
        }
    }

    private void deleteDisk(Path p) {
        try {
            runTool("rm", "-rf", p.toString());
        } catch (IOException e) {
            reporter.error("delete failed: " + e.getMessage());
        }
    }

    private Vfs.Node copyTree(Vfs.Node src, String name) {
        Vfs.Node n = new Vfs.Node(name, src.dir);
        if (!src.dir) {
            n.content = src.content;
        } else {
            synchronized (src.children) {
                for (Vfs.Node child : src.children.values()) {
                    n.addChild(copyTree(child, child.name));
                }
            }
        }
        return n;
    }

    private void writeTree(Vfs.Node node, String path) {
        Path disk = diskPath(path);
        if (disk == null) return;
        try {
            if (node.dir) {
                Files.createDirectories(disk);
                synchronized (node.children) {
                    for (Vfs.Node child : node.children.values()) {
                        writeTree(child, join(path, child.name));
                    }
                }
            } else {
                if (disk.getParent() != null) Files.createDirectories(disk.getParent());
                Files.writeString(disk, node.content == null ? "" : node.content,
                        StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            reporter.error("write failed: " + e.getMessage());
        }
    }

    private void linkFolder(Path link, Path external) throws IOException {
        Process p = new ProcessBuilder("ln", "-s", external.toString(), link.toString()).start();
        try {
            int code = p.waitFor();
            if (code != 0) throw new IOException("ln exited with " + code);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
    }

    private void runTool(String a, String b, String c) throws IOException {
        Process p = new ProcessBuilder(a, b, c).start();
        try {
            int code = p.waitFor();
            if (code != 0) throw new IOException(a + " exited with " + code);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
    }

    private void launchTerminal(Path dir) throws IOException {
        String quoted = dir.toString().replace("'", "'\\''");
        String script = "cd '" + quoted + "' && (x-terminal-emulator || gnome-terminal"
                + " || konsole || xfce4-terminal || xterm)";
        new ProcessBuilder("sh", "-c", script).start();
    }

    private Vfs.Node resolve(String path) {
        if (path == null) return null;
        Vfs.Node cur = collab.vfs.root;
        for (String seg : path.split("/")) {
            if (seg.isEmpty()) continue;
            if (cur.children == null) return null;
            cur = cur.children.get(seg);
            if (cur == null) return null;
        }
        return cur;
    }

    private Path diskPath(String path) {
        if (collab.root == null || path == null) return null;
        String rel = path.startsWith("/") ? path.substring(1) : path;
        return collab.root.resolve(rel);
    }

    private String uniqueName(Vfs.Node parent, String name, boolean dir) {
        if (!parent.children.containsKey(name)) return name;
        String base = name;
        String ext = "";
        if (!dir) {
            int dot = name.lastIndexOf(".");
            if (dot > 0) {
                base = name.substring(0, dot);
                ext = name.substring(dot);
            }
        }
        String candidate = base + " copy" + ext;
        int n = 2;
        while (parent.children.containsKey(candidate)) {
            candidate = base + " copy " + n + ext;
            n++;
        }
        return candidate;
    }

    private static String clean(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || ".".equals(s) || "..".equals(s)) return "";
        if (s.indexOf("/") >= 0 || s.indexOf("\\") >= 0) return "";
        return s;
    }

    private static String join(String parent, String name) {
        if (parent == null || parent.isEmpty() || "/".equals(parent)) return "/" + name;
        return parent + "/" + name;
    }
}
