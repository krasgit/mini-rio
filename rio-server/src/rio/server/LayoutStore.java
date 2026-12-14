package rio.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import rio.core.Wire;

/**
 * Per-client-id window layout, so a reconnecting browser gets its
 * windows back instead of a fresh default desktop. Keyed by a
 * client-generated id sent at connect time (see RioSession), not by
 * session -- a RioSession dies with its socket, but the layout should
 * survive a reconnect (network blip, mobile tab suspend, server
 * restart).
 *
 * Layouts are also written under {@code <workspace>/.rio-layouts/} so
 * stopping and starting the server keeps the last desktop as it was.
 */
public final class LayoutStore {

    public static final LayoutStore INSTANCE = new LayoutStore();
    private LayoutStore() { }

    public static final class WinSnapshot {
        public final String app;
        public final String title;
        public final int x, y, w, h;
        public final String boundPath; // only meaningful for "zed" windows; empty otherwise
        public final String layout;    // optional app-specific state (e.g. IdeApp panel sizes)

        public WinSnapshot(String app, int x, int y, int w, int h, String boundPath) {
            this(app, app, x, y, w, h, boundPath);
        }

        public WinSnapshot(String app, String title, int x, int y, int w, int h, String boundPath) {
            this(app, title, x, y, w, h, boundPath, "");
        }

        public WinSnapshot(String app, String title, int x, int y, int w, int h,
                           String boundPath, String layout) {
            this.app = app;
            this.title = title == null || title.isEmpty() ? app : title;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
            this.boundPath = boundPath == null ? "" : boundPath;
            this.layout = layout == null ? "" : layout;
        }
    }

    private final Map<String, List<WinSnapshot>> byClient = new ConcurrentHashMap<>();
    private volatile Path directory;

    /** Set once per session; layouts then live under the workspace they belong to. */
    public void init(Path workspaceRoot) {
        if (workspaceRoot == null) return;
        directory = workspaceRoot.toAbsolutePath().normalize().resolve(".rio-layouts");
    }

    public synchronized void reinit(Path workspaceRoot) {
        byClient.clear();
        directory = workspaceRoot == null ? null : workspaceRoot.toAbsolutePath().normalize().resolve(".rio-layouts");
    }

    public synchronized void save(String clientId, List<WinSnapshot> snaps) {
        if (clientId == null || clientId.isEmpty()) return;
        byClient.put(clientId, snaps);
        Path file = layoutFile(clientId);
        if (file == null) return;
        try {
            Files.createDirectories(directory);
            StringBuilder out = new StringBuilder("# rio-layout 3\n");
            for (WinSnapshot snap : snaps) {
                out.append(Wire.encode(snap.app)).append(' ')
                        .append(snap.x).append(' ')
                        .append(snap.y).append(' ')
                        .append(snap.w).append(' ')
                        .append(snap.h).append(' ')
                        .append(Wire.encode(snap.boundPath)).append(' ')
                        .append(Wire.encode(snap.title)).append(' ')
                        .append(Wire.encode(snap.layout)).append('\n');
            }
            Files.writeString(file, out.toString(), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException ignored) {
            // Layout persistence is best-effort; the in-memory copy still works.
        }
    }

    public synchronized List<WinSnapshot> load(String clientId) {
        if (clientId == null || clientId.isEmpty()) return List.of();
        List<WinSnapshot> cached = byClient.get(clientId);
        if (cached != null) return cached;
        Path file = layoutFile(clientId);
        if (file == null || !Files.exists(file)) return List.of();
        List<WinSnapshot> loaded = read(file);
        byClient.put(clientId, loaded);
        return loaded;
    }

    /** True when this client had a layout on disk, including an intentionally empty one. */
    public synchronized boolean hasSaved(String clientId) {
        if (clientId == null || clientId.isEmpty()) return false;
        if (byClient.containsKey(clientId)) return true;
        Path file = layoutFile(clientId);
        return file != null && Files.exists(file);
    }

    private List<WinSnapshot> read(Path file) {
        List<WinSnapshot> out = new ArrayList<>();
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            for (String line : text.split("\n")) {
                if (!line.isEmpty() && line.charAt(line.length() - 1) == '\r') {
                    line = line.substring(0, line.length() - 1);
                }
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split(" ", 8);
                if (parts.length < 5) continue;
                String boundPath = parts.length >= 6 ? parts[5] : "";
                String app = Wire.decode(parts[0]);
                String title = parts.length >= 7 ? Wire.decode(parts[6]) : app;
                String layout = parts.length >= 8 ? Wire.decode(parts[7]) : "";
                try {
                    out.add(new WinSnapshot(app, title,
                            Integer.parseInt(parts[1]), Integer.parseInt(parts[2]),
                            Integer.parseInt(parts[3]), Integer.parseInt(parts[4]),
                            Wire.decode(boundPath), layout));
                } catch (RuntimeException ignored) {
                    // skip a corrupt row, keep the rest of the desktop
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // unreadable layout -> treat as missing
        }
        return out;
    }

    private Path layoutFile(String clientId) {
        Path dir = directory;
        if (dir == null) return null;
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < clientId.length(); i++) {
            char c = clientId.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '.') name.append(c);
            else name.append('_');
        }
        if (name.length() == 0) return null;
        return dir.resolve(name + ".layout");
    }
}
