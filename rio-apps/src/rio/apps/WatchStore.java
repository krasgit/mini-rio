package rio.apps;

import rio.core.Wire;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Watch expressions for the debugger, kept per project and persisted under
 * {@code <workspace>/.rio-debug/watches}. The list outlives a server restart
 * and is shared by every debugger view aimed at the same project.
 *
 * <p>Order matters: watches are shown in the order they were added, so the
 * store uses a plain list per project rather than a set.
 */
public final class WatchStore {

    public static final WatchStore INSTANCE = new WatchStore();
    private WatchStore() { }

    private final Map<String, List<String>> byKey = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
    private volatile Path workspaceRoot;
    private volatile Path directory;

    /** Called once from RioSession with the same root as BreakpointStore. */
    public synchronized void init(Path root) {
        if (root == null) return;
        workspaceRoot = root.toAbsolutePath().normalize();
        directory = workspaceRoot.resolve(".rio-debug");
        byKey.clear();
        load();
    }

    public synchronized void reinit(Path root) {
        workspaceRoot = root == null ? null : root.toAbsolutePath().normalize();
        directory = workspaceRoot == null ? null : workspaceRoot.resolve(".rio-debug");
        byKey.clear();
        load();
        fire();
    }

    public void addListener(Runnable l) { if (l != null) listeners.add(l); }
    public void removeListener(Runnable l) { if (l != null) listeners.remove(l); }

    public List<String> list(Path projectDir, String mainClass) {
        synchronized (this) {
            List<String> cur = byKey.get(key(projectDir, mainClass));
            return cur == null ? List.of() : List.copyOf(cur);
        }
    }

    public void add(Path projectDir, String mainClass, String expr) {
        String e = clean(expr);
        if (e.isEmpty()) return;
        String k = key(projectDir, mainClass);
        synchronized (this) {
            List<String> list = byKey.computeIfAbsent(k, x -> new ArrayList<>());
            if (list.contains(e)) return;
            list.add(e);
            persist();
        }
        fire();
    }

    public void remove(Path projectDir, String mainClass, String expr) {
        String k = key(projectDir, mainClass);
        synchronized (this) {
            List<String> list = byKey.get(k);
            if (list == null || !list.remove(expr)) return;
            if (list.isEmpty()) byKey.remove(k);
            persist();
        }
        fire();
    }

    /** Drop every watch for one project. */
    public void clear(Path projectDir, String mainClass) {
        synchronized (this) {
            if (byKey.remove(key(projectDir, mainClass)) == null) return;
            persist();
        }
        fire();
    }

    private void fire() {
        for (Runnable l : listeners) {
            try { l.run(); } catch (RuntimeException ignored) { }
        }
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace('\r', ' ').replace('\n', ' ').trim();
    }

    private String key(Path projectDir, String mainClass) {
        return canonicalDir(projectDir) + "\u0001" + (mainClass == null ? "" : mainClass);
    }

    private String canonicalDir(Path dir) {
        if (dir == null) return "";
        Path p = dir.toAbsolutePath().normalize();
        Path root = workspaceRoot;
        if (root != null && p.startsWith(root)) {
            String rel = root.relativize(p).toString().replace('\\', '/');
            return rel.isEmpty() ? "." : rel;
        }
        return p.toString().replace('\\', '/');
    }

    /** Path for tests and diagnostics. */
    public Path watchesFile() {
        Path dir = directory;
        return dir == null ? null : dir.resolve("watches");
    }

    private void persist() {
        Path file = watchesFile();
        Path dir = directory;
        if (file == null || dir == null) return;
        // Stable file order keeps diffs readable: sort the keys, keep watch order.
        Map<String, List<String>> sorted = new LinkedHashMap<>();
        byKey.keySet().stream().sorted().forEach(k -> sorted.put(k, byKey.get(k)));
        StringBuilder out = new StringBuilder("# rio-debug-watches 1\n");
        for (Map.Entry<String, List<String>> e : sorted.entrySet()) {
            String[] k = e.getKey().split("\u0001", -1);
            out.append(Wire.encode(k.length > 0 ? k[0] : "")).append('\t')
                    .append(Wire.encode(k.length > 1 ? k[1] : ""));
            for (String w : e.getValue()) out.append('\t').append(Wire.encode(w));
            out.append('\n');
        }
        try {
            Files.createDirectories(dir);
            Files.writeString(file, out.toString(), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException ignored) {
            // best effort, like the other stores
        }
    }

    private void load() {
        Path file = watchesFile();
        if (file == null || !Files.exists(file)) return;
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            for (String line : text.split("\n")) {
                if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] f = line.split("\t", -1);
                if (f.length < 2) continue;
                String rel = Wire.decode(f[0]);
                String main = Wire.decode(f[1]);
                List<String> list = new ArrayList<>();
                for (int i = 2; i < f.length; i++) {
                    String w = clean(Wire.decode(f[i]));
                    if (!w.isEmpty() && !list.contains(w)) list.add(w);
                }
                if (!list.isEmpty()) byKey.put(rel + "\u0001" + main, list);
            }
        } catch (IOException | RuntimeException ignored) {
            // a corrupt file just means starting empty
        }
    }
}
