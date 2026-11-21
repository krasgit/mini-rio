package rio.core;

import java.util.*;

/**
 * A hierarchical namespace of {@link Resource}s, directly modeled after
 * Plan 9's namespace concept: a tree of names, some of which are bound
 * to live resources (files), others are pure directories.
 *
 * Typical layout used by mini-rio:
 *
 *   /rio
 *     /win/1, /win/2, ...   -- one Resource per open window (wctl-like)
 *     /event/mouse          -- append-only log of recent mouse events
 *     /event/key            -- append-only log of recent key events
 *     /draw/1, /draw/2, ... -- one Resource per window's draw surface
 */
public class Namespace {

    private static final class Node {
        final String name;
        Resource resource;
        final Map<String, Node> children = new LinkedHashMap<>();
        Node(String name) { this.name = name; }
    }

    private final Node root = new Node("");

    public synchronized void mount(String path, Resource resource) {
        ensurePath(path).resource = resource;
    }

    public synchronized void unmount(String path) {
        String[] parts = split(path);
        if (parts.length == 0) return;
        Node parent = root;
        for (int i = 0; i < parts.length - 1; i++) {
            parent = parent.children.get(parts[i]);
            if (parent == null) return;
        }
        parent.children.remove(parts[parts.length - 1]);
    }

    public synchronized Resource resolve(String path) {
        Node n = find(path);
        return n == null ? null : n.resource;
    }

    /** List immediate children of a directory path, Plan-9 `ls`-style. */
    public synchronized List<String> list(String path) {
        Node n = find(path);
        if (n == null) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (Node c : n.children.values()) {
            boolean isDir = c.resource == null && !c.children.isEmpty();
            out.add(c.name + (isDir ? "/" : ""));
        }
        return out;
    }

    /** Full recursive dump of the tree, for debugging / an "ls -R" view. */
    public synchronized String dump() {
        StringBuilder sb = new StringBuilder();
        dump(root, "", sb);
        return sb.toString();
    }

    private void dump(Node n, String prefix, StringBuilder sb) {
        for (Node c : n.children.values()) {
            sb.append(prefix).append('/').append(c.name);
            if (c.resource != null) sb.append("  (resource)");
            sb.append('\n');
            dump(c, prefix + "/" + c.name, sb);
        }
    }

    private Node ensurePath(String path) {
        Node cur = root;
        for (String p : split(path)) {
            cur = cur.children.computeIfAbsent(p, Node::new);
        }
        return cur;
    }

    private Node find(String path) {
        Node cur = root;
        for (String p : split(path)) {
            cur = cur.children.get(p);
            if (cur == null) return null;
        }
        return cur;
    }

    private static String[] split(String path) {
        List<String> parts = new ArrayList<>();
        for (String p : path.split("/")) {
            if (!p.isEmpty()) parts.add(p);
        }
        return parts.toArray(new String[0]);
    }
}
