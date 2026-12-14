package rio.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Small per-user recent-workspace list stored under ~/.mini-rio/.
 * Keeps the local IDE usable like a normal desktop app: reopen/switch
 * projects without restarting the server manually.
 */
public final class RecentWorkspaces {

    private static final int MAX = 12;
    private final Path file;

    public RecentWorkspaces() {
        String home = System.getProperty("user.home", "");
        Path dir = home.isEmpty() ? Paths.get(".mini-rio") : Paths.get(home, ".mini-rio");
        this.file = dir.resolve("recent-workspaces.txt");
    }

    public synchronized List<String> list() {
        List<String> out = new ArrayList<>();
        if (!Files.exists(file)) return out;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String v = line == null ? "" : line.trim();
                if (v.isEmpty()) continue;
                out.add(v);
            }
        } catch (IOException ignored) {}
        return dedupe(out);
    }

    public synchronized void add(String path) {
        if (path == null || path.isBlank()) return;
        String norm = Paths.get(path).toAbsolutePath().normalize().toString();
        List<String> cur = list();
        cur.remove(norm);
        cur.add(0, norm);
        if (cur.size() > MAX) cur = new ArrayList<>(cur.subList(0, MAX));
        save(cur);
    }

    private void save(List<String> items) {
        try {
            Path dir = file.getParent();
            if (dir != null) Files.createDirectories(dir);
            Files.write(file, items, StandardCharsets.UTF_8);
        } catch (IOException ignored) {}
    }

    private static List<String> dedupe(List<String> in) {
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String s : in) {
            if (s == null || s.isBlank()) continue;
            seen.add(Paths.get(s).toAbsolutePath().normalize().toString());
        }
        return new ArrayList<>(seen);
    }
}
