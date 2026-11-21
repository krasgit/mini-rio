package rio.apps;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Filesystem tree shared by Terminal/FileBrowser/ZedEditor/SearchApp.
 * Normally backed by real files on disk (see {@link #loadFromDisk}) so
 * edits persist across restarts and line up with whatever GitApp is
 * looking at -- that alignment is what makes git-diff gutter markers
 * possible at all. Falls back to a small synthetic demo tree only if
 * the given root can't be read (so the IDE never opens to something
 * blank and unexplained).
 */
public final class Vfs {

    private static final Set<String> SKIP_NAMES = Set.of("out", "node_modules", "target", ".git");
    private static final long MAX_LOADED_BYTES = 1_000_000; // don't slurp huge/binary files into memory

    public static final class Node {
        public String name;
        public final boolean dir;
        public String content;
        public final Map<String, Node> children;
        public Node parent;

        Node(String name, boolean dir) {
            this.name = name;
            this.dir = dir;
            // synchronized: Vfs is shared across every connected session (see Collab),
            // so concurrent mkdir/touch from different sessions must not corrupt the map.
            this.children = dir ? Collections.synchronizedMap(new LinkedHashMap<>()) : null;
            this.content = dir ? null : "";
        }

        Node addChild(Node n) {
            n.parent = this;
            children.put(n.name, n);
            return n;
        }
    }

    public final Node root = new Node("", true);

    private Vfs() { }

    /**
     * Loads a real directory tree from disk. Hidden entries (dotfiles,
     * ".git") and a small denylist of build/dependency folders are
     * skipped so the tree stays browsable. Falls back to a synthetic
     * demo tree if {@code diskRoot} isn't a readable directory.
     */
    public static Vfs loadFromDisk(Path diskRoot) {
        Vfs vfs = new Vfs();
        if (diskRoot == null || !Files.isDirectory(diskRoot)) {
            vfs.loadDemoContent();
            return vfs;
        }
        try {
            vfs.scan(vfs.root, diskRoot);
            if (vfs.root.children.isEmpty()) vfs.loadDemoContent(); // empty dir -- give something to look at
        } catch (IOException e) {
            vfs.loadDemoContent();
        }
        return vfs;
    }

    private void scan(Node parent, Path dir) throws IOException {
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path p : stream) entries.add(p);
        }
        entries.sort(Comparator.comparing(p -> p.getFileName().toString()));
        for (Path p : entries) {
            String name = p.getFileName().toString();
            if (name.startsWith(".") || SKIP_NAMES.contains(name)) continue;
            boolean isDir = Files.isDirectory(p);
            Node n = new Node(name, isDir);
            parent.addChild(n);
            if (isDir) {
                scan(n, p);
            } else {
                n.content = readTextSafely(p);
            }
        }
    }

    private static String readTextSafely(Path p) {
        try {
            if (Files.size(p) > MAX_LOADED_BYTES) return "(file too large to load: " + Files.size(p) + " bytes)";
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "(binary or unreadable file, not loaded)";
        } catch (Exception e) {
            return "(binary or unreadable file, not loaded)";
        }
    }

    private void loadDemoContent() {
        Node readme = new Node("README", false);
        readme.content =
                "mini-rio -- resource-oriented Plan 9 inspired desktop.\n\n" +
                "(showing synthetic demo content because the workspace root\n" +
                " wasn't a readable directory -- pass a real one to run.sh)\n\n" +
                "/rio\n" +
                "  /win/<id>    -- window control (wctl-style: resize, move, close)\n" +
                "  /draw/<id>   -- character-grid surface, thin client just renders it\n" +
                "  /event/mouse -- recent mouse events\n" +
                "  /event/key   -- recent key events\n";
        root.addChild(readme);

        Node mainC = new Node("main.c", false);
        mainC.content =
                "#include <u.h>\n#include <libc.h>\n#include <draw.h>\n\n" +
                "void\nmain(void)\n{\n\tprint(\"hello from plan9\\n\");\n\texits(nil);\n}\n";
        root.addChild(mainC);

        Node bin = new Node("bin", true);
        root.addChild(bin);
        Node rc = new Node("rc", false);
        rc.content = "#!rc\necho plan9 shell stub\n";
        bin.addChild(rc);
    }

    /**
     * Insert a file into the in-memory tree, creating intermediate directories,
     * so a newly created project shows up in the browser without a full rescan.
     * {@code relPath} is workspace-relative (e.g. "demo/src/Main.java").
     */
    public Node addFile(String relPath, String content) {
        Node cur = root;
        String[] segs = relPath.split("/");
        for (int i = 0; i < segs.length; i++) {
            String seg = segs[i];
            if (seg.isEmpty()) continue;
            boolean last = i == segs.length - 1;
            Node child = cur.children.get(seg);
            if (child == null) {
                child = new Node(seg, !last);
                cur.addChild(child);
            }
            if (last) child.content = content == null ? "" : content;
            cur = child;
        }
        return cur;
    }

    /** Insert or refresh a file that was just written by an external upload endpoint. */
    public Node addFileFromDisk(String relPath, Path diskPath) {
        return addFile(relPath, readTextSafely(diskPath));
    }

    /** Scan an on-disk directory and attach it to the root under {@code name}. */
    public Node addDirFromDisk(String name, Path diskDir) {
        Node n = new Node(name, true);
        try {
            scan(n, diskDir);
        } catch (IOException e) {
            // keep whatever was scanned before the failure
        }
        root.addChild(n);
        return n;
    }

    public static String path(Node n) {
        if (n.parent == null) return "/";
        StringBuilder sb = new StringBuilder();
        List<String> parts = new ArrayList<>();
        Node cur = n;
        while (cur.parent != null) {
            parts.add(0, cur.name);
            cur = cur.parent;
        }
        for (String p : parts) sb.append('/').append(p);
        return sb.toString();
    }
}
