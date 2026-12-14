package rio.apps;

import rio.core.Wire;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Per-project program settings for the debugger: command-line arguments,
 * environment variables and working directory. Persisted next to the
 * breakpoints under {@code <workspace>/.rio-debug/settings}, so a restart of
 * the server keeps the launch configuration.
 *
 * <p>Keys are (project directory relative to the workspace, main class). The
 * directory keeps two {@code Main} classes in different sample projects from
 * sharing one configuration.
 */
public final class DebugSettingsStore {

    public static final DebugSettingsStore INSTANCE = new DebugSettingsStore();
    private DebugSettingsStore() { }

    /** Immutable-ish snapshot of one launch configuration. */
    public static final class Settings {
        public final String args, env, cwd;

        Settings(String args, String env, String cwd) {
            this.args = args == null ? "" : args;
            this.env = env == null ? "" : env;
            this.cwd = cwd == null ? "" : cwd;
        }

        public boolean isEmpty() {
            return args.isEmpty() && env.isEmpty() && cwd.isEmpty();
        }
    }

    private final Map<String, Settings> byKey = new ConcurrentHashMap<>();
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
    public void removeListener(Runnable l) { listeners.remove(l); }
    private void fire() { for (Runnable l : listeners) { try { l.run(); } catch (RuntimeException ignored) {} } }

    public Settings get(Path projectDir, String mainClass) {
        Settings s = byKey.get(key(projectDir, mainClass));
        return s == null ? new Settings("", "", "") : s;
    }

    public synchronized void set(Path projectDir, String mainClass,
                                 String args, String env, String cwd) {
        Settings s = new Settings(clean(args), clean(env), clean(cwd));
        String k = key(projectDir, mainClass);
        if (s.isEmpty()) byKey.remove(k);
        else byKey.put(k, s);
        persist();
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
    public Path settingsFile() {
        Path dir = directory;
        return dir == null ? null : dir.resolve("settings");
    }

    private void persist() {
        Path file = settingsFile();
        Path dir = directory;
        if (file == null || dir == null) return;
        StringBuilder out = new StringBuilder("# rio-debug-settings 1\n");
        for (Map.Entry<String, Settings> e : byKey.entrySet()) {
            String[] k = e.getKey().split("\u0001", -1);
            Settings s = e.getValue();
            out.append(Wire.encode(k.length > 0 ? k[0] : "")).append('\t')
                    .append(Wire.encode(k.length > 1 ? k[1] : "")).append('\t')
                    .append(Wire.encode(s.args)).append('\t')
                    .append(Wire.encode(s.env)).append('\t')
                    .append(Wire.encode(s.cwd)).append('\n');
        }
        try {
            Files.createDirectories(dir);
            Files.writeString(file, out.toString(), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException ignored) {
            // best effort, like the other stores
        }
    }

    private void load() {
        Path file = settingsFile();
        if (file == null || !Files.exists(file)) return;
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            for (String line : text.split("\n")) {
                if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] f = line.split("\t", -1);
                if (f.length < 5) continue;
                String rel = Wire.decode(f[0]);
                String main = Wire.decode(f[1]);
                Settings s = new Settings(Wire.decode(f[2]), Wire.decode(f[3]), Wire.decode(f[4]));
                byKey.put(rel + "\u0001" + main, s);
            }
        } catch (IOException | RuntimeException ignored) {
            // a corrupt file just means starting empty
        }
    }
}
