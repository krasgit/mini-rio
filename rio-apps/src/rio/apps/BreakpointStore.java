package rio.apps;

import rio.core.Wire;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Single source of truth for debugger breakpoints. Editors (IdeApp, ZedEditor)
 * and every DebuggerView read and write through this store, so breakpoints in
 * different files survive tab switches, a debugger that opens later, and a
 * server restart (they are written under {@code <workspace>/.rio-debug/}).
 *
 * Paths are canonical Vfs paths ("/proj/src/Main.java"): workspace-relative
 * with a leading slash. {@link #diskPath(String)} turns them into absolute
 * filesystem paths for gdb.
 */
public final class BreakpointStore {

    public static final BreakpointStore INSTANCE = new BreakpointStore();
    private BreakpointStore() { }

    /** One breakpoint. Mutable on purpose: gdb updates verified/hit-count in place. */
    public static final class Breakpoint {
        public final String path;
        public final int line;
        public boolean enabled = true;
        public boolean verified = false;
        public int hitCount = -1;            // -1 = unknown
        public int gdbNumber = -1;           // -1 = not registered with gdb
        public String condition = "";
        public String logMessage = "";

        Breakpoint(String path, int line) {
            this.path = path;
            this.line = line;
        }

        public String key() { return path + ":" + line; }

        Breakpoint copy() {
            Breakpoint b = new Breakpoint(path, line);
            b.enabled = enabled;
            b.verified = verified;
            b.hitCount = hitCount;
            b.gdbNumber = gdbNumber;
            b.condition = condition;
            b.logMessage = logMessage;
            return b;
        }
    }

    private final Map<String, LinkedHashMap<Integer, Breakpoint>> byPath = new ConcurrentHashMap<>();
    private final List<Runnable> structureListeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> stateListeners = new CopyOnWriteArrayList<>();
    private volatile Path workspaceRoot;
    private volatile Path directory;

    /** Called once from RioSession with the same root as Collab/LayoutStore. */
    public synchronized void init(Path root) {
        if (root == null) return;
        this.workspaceRoot = root.toAbsolutePath().normalize();
        this.directory = this.workspaceRoot.resolve(".rio-debug");
        synchronized (byPath) {
            byPath.clear();
            load();
        }
    }

    /** Re-point at a new workspace root (hot workspace switch). */
    public synchronized void reinit(Path root) {
        this.workspaceRoot = root == null ? null : root.toAbsolutePath().normalize();
        this.directory = this.workspaceRoot == null ? null : this.workspaceRoot.resolve(".rio-debug");
        synchronized (byPath) {
            byPath.clear();
            load();
        }
        for (Runnable l : structureListeners) {
            try { l.run(); } catch (RuntimeException ignored) { }
        }
        notifyState();
    }

    /** Structural change (add/remove/toggle/condition): gdb must be resynchronized. */
    public void addListener(Runnable l) { if (l != null) structureListeners.add(l); }
    public void removeListener(Runnable l) { structureListeners.remove(l); }
    /** Cosmetic change (verified/hit-count): repaint only. */
    public void addStateListener(Runnable l) { if (l != null) stateListeners.add(l); }
    public void removeStateListener(Runnable l) { stateListeners.remove(l); }

    // --------------------------------------------------------------- queries

    public synchronized List<Breakpoint> all() {
        List<Breakpoint> out = new ArrayList<>();
        synchronized (byPath) {
            for (LinkedHashMap<Integer, Breakpoint> lines : byPath.values()) out.addAll(lines.values());
        }
        out.sort((a, b) -> {
            int c = a.path.compareTo(b.path);
            return c != 0 ? c : Integer.compare(a.line, b.line);
        });
        return out;
    }

    public synchronized Set<Integer> lines(String path) {
        String key = canonical(path);
        Set<Integer> out = new LinkedHashSet<>();
        synchronized (byPath) {
            LinkedHashMap<Integer, Breakpoint> lines = byPath.get(key);
            if (lines != null) out.addAll(lines.keySet());
        }
        return out;
    }

    public synchronized Breakpoint get(String path, int line) {
        String key = canonical(path);
        synchronized (byPath) {
            LinkedHashMap<Integer, Breakpoint> lines = byPath.get(key);
            return lines == null ? null : lines.get(line);
        }
    }

    public synchronized Breakpoint getByGdbNumber(int number) {
        synchronized (byPath) {
            for (LinkedHashMap<Integer, Breakpoint> lines : byPath.values()) {
                for (Breakpoint b : lines.values()) if (b.gdbNumber == number) return b;
            }
        }
        return null;
    }

    public synchronized boolean hasAny() {
        synchronized (byPath) {
            for (LinkedHashMap<Integer, Breakpoint> lines : byPath.values()) if (!lines.isEmpty()) return true;
        }
        return false;
    }

    // --------------------------------------------------------------- mutations

    /** Flip a breakpoint; returns true when it is now set. */
    public synchronized boolean toggle(String path, int line) {
        if (line <= 0) return false;
        String key = canonical(path);
        boolean added;
        synchronized (byPath) {
            LinkedHashMap<Integer, Breakpoint> lines = byPath.get(key);
            if (lines == null) {
                lines = new LinkedHashMap<>();
                byPath.put(key, lines);
            }
            if (lines.remove(line) == null) {
                lines.put(line, new Breakpoint(key, line));
                added = true;
            } else {
                added = false;
                if (lines.isEmpty()) byPath.remove(key);
            }
        }
        changedAndPersist();
        return added;
    }

    public synchronized void remove(String path, int line) {
        String key = canonical(path);
        synchronized (byPath) {
            LinkedHashMap<Integer, Breakpoint> lines = byPath.get(key);
            if (lines == null) return;
            lines.remove(line);
            if (lines.isEmpty()) byPath.remove(key);
        }
        changedAndPersist();
    }

    public synchronized void removeAll() {
        synchronized (byPath) { byPath.clear(); }
        changedAndPersist();
    }

    public synchronized void setEnabled(String path, int line, boolean enabled) {
        Breakpoint b = get(path, line);
        if (b == null || b.enabled == enabled) return;
        b.enabled = enabled;
        if (!enabled) b.verified = false;
        changedAndPersist();
    }

    public synchronized void setCondition(String path, int line, String condition) {
        Breakpoint b = get(path, line);
        if (b == null) return;
        b.condition = condition == null ? "" : condition.replace('\n', ' ').trim();
        changedAndPersist();
    }

    public synchronized void setLogMessage(String path, int line, String message) {
        Breakpoint b = get(path, line);
        if (b == null) return;
        b.logMessage = message == null ? "" : message.replace('\n', ' ').trim();
        changedAndPersist();
    }

    /**
     * Merge a legacy (path -> lines) map without dropping anything already in the
     * store. Used by older call sites that still push editor state.
     */
    public synchronized void mergeLegacy(Map<String, Set<Integer>> bps) {
        if (bps == null) return;
        boolean changed = false;
        synchronized (byPath) {
            for (Map.Entry<String, Set<Integer>> e : bps.entrySet()) {
                String key = canonical(e.getKey());
                if (key.isEmpty()) continue;
                LinkedHashMap<Integer, Breakpoint> lines = byPath.get(key);
                if (lines == null) {
                    lines = new LinkedHashMap<>();
                    byPath.put(key, lines);
                }
                for (int line : e.getValue()) {
                    if (line > 0 && !lines.containsKey(line)) {
                        lines.put(line, new Breakpoint(key, line));
                        changed = true;
                    }
                }
            }
        }
        if (changed) changedAndPersist();
    }

    /** Everything as a plain (canonical path -> lines) map, for old call sites. */
    public synchronized Map<String, Set<Integer>> legacyMap() {
        Map<String, Set<Integer>> out = new LinkedHashMap<>();
        synchronized (byPath) {
            for (Map.Entry<String, LinkedHashMap<Integer, Breakpoint>> e : byPath.entrySet()) {
                out.put(e.getKey(), new LinkedHashSet<>(e.getValue().keySet()));
            }
        }
        return out;
    }

    // --------------------------------------------------------------- gdb state

    /** Update the gdb-side facts for a breakpoint (no structural notification). */
    public synchronized void applyGdbState(String path, int line, int number,
                                           boolean verified, int hitCount, String condition) {
        String key = canonical(path);
        Breakpoint b;
        synchronized (byPath) {
            LinkedHashMap<Integer, Breakpoint> lines = byPath.get(key);
            b = lines == null ? null : lines.get(line);
        }
        if (b == null) return;
        b.gdbNumber = number;
        b.verified = verified;
        b.hitCount = hitCount;
        if (condition != null && !condition.isEmpty()) b.condition = condition;
        notifyState();
    }

    public synchronized void clearGdbState() {
        synchronized (byPath) {
            for (LinkedHashMap<Integer, Breakpoint> lines : byPath.values()) {
                for (Breakpoint b : lines.values()) {
                    b.gdbNumber = -1;
                    b.hitCount = -1;
                }
            }
        }
        notifyState();
    }

    // --------------------------------------------------------------- describe

    /** "line;line,DU;..." for the code-editor gutter (D=disabled, U=unverified, L=logpoint). */
    public String describeBlob(String path) {
        List<Breakpoint> bps = new ArrayList<>();
        String key = canonical(path);
        synchronized (byPath) {
            LinkedHashMap<Integer, Breakpoint> lines = byPath.get(key);
            if (lines != null) bps.addAll(lines.values());
        }
        bps.sort((a, b) -> Integer.compare(a.line, b.line));
        StringBuilder sb = new StringBuilder();
        for (Breakpoint b : bps) {
            sb.append(b.line);
            String flags = (b.enabled ? "" : "D") + (b.verified ? "" : "U")
                    + (b.logMessage.isEmpty() ? "" : "L");
            if (!flags.isEmpty()) sb.append(',').append(flags);
            sb.append(';');
        }
        return sb.toString();
    }

    // --------------------------------------------------------------- paths

    public Path workspaceRoot() { return workspaceRoot; }

    /** Canonical Vfs path from an absolute path under the workspace or a workspace-relative one. */
    public String canonical(String path) {
        if (path == null || path.isEmpty()) return "";
        String p = path.replace('\\', '/');
        Path root = workspaceRoot;
        if (root != null) {
            String r = root.toString().replace('\\', '/');
            if (p.equals(r)) return "/";
            if (p.startsWith(r + "/")) p = p.substring(r.length());
        }
        if (!p.startsWith("/")) p = "/" + p;
        return p;
    }

    /** Absolute filesystem path for gdb, or the canonical path when the root is unknown. */
    public String diskPath(String path) {
        String key = canonical(path);
        Path root = workspaceRoot;
        if (root == null) return key;
        return root.resolve(key.startsWith("/") ? key.substring(1) : key).toString();
    }

    // --------------------------------------------------------------- persistence

    private void changedAndPersist() {
        persist();
        for (Runnable l : structureListeners) {
            try { l.run(); } catch (RuntimeException ignored) { }
        }
        notifyState();
    }

    private void notifyState() {
        for (Runnable l : stateListeners) {
            try { l.run(); } catch (RuntimeException ignored) { }
        }
    }

    private Path breakpointFile() {
        Path dir = directory;
        return dir == null ? null : dir.resolve("breakpoints");
    }

    private void persist() {
        Path file = breakpointFile();
        if (file == null) return;
        Path dir = directory;
        StringBuilder out = new StringBuilder("# rio-breakpoints 1\n");
        synchronized (byPath) {
            for (LinkedHashMap<Integer, Breakpoint> lines : byPath.values()) {
                for (Breakpoint b : lines.values()) {
                    out.append(Wire.encode(b.path)).append('\t')
                            .append(b.line).append('\t')
                            .append(b.enabled ? "1" : "0").append('\t')
                            .append(Wire.encode(b.condition)).append('\t')
                            .append(Wire.encode(b.logMessage)).append('\n');
                }
            }
        }
        try {
            Files.createDirectories(dir);
            Files.writeString(file, out.toString(), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException ignored) {
            // best effort, like LayoutStore
        }
    }

    private void load() {
        Path file = breakpointFile();
        if (file == null || !Files.exists(file)) return;
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            for (String line : text.split("\n")) {
                if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] f = line.split("\t", -1);
                if (f.length < 5) continue;
                String path = canonical(Wire.decode(f[0]));
                int lineNo;
                try { lineNo = Integer.parseInt(f[1].trim()); } catch (NumberFormatException e) { continue; }
                if (path.isEmpty() || lineNo <= 0) continue;
                Breakpoint b = new Breakpoint(path, lineNo);
                b.enabled = "1".equals(f[2]);
                b.condition = Wire.decode(f[3]);
                b.logMessage = Wire.decode(f[4]);
                byPath.computeIfAbsent(path, k -> new LinkedHashMap<>()).put(lineNo, b);
            }
        } catch (IOException | RuntimeException ignored) {
            // a corrupt file just means starting empty
        }
    }

    /** Read-only snapshot for tests. */
    public List<String> debugLines() {
        List<String> out = new ArrayList<>();
        for (Breakpoint b : all()) {
            out.add(b.path + ":" + b.line + (b.enabled ? "" : " (disabled)")
                    + (b.verified ? " verified" : "") + (b.condition.isEmpty() ? "" : " if " + b.condition));
        }
        Collections.sort(out);
        return out;
    }
}
