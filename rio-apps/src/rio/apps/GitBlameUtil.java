package rio.apps;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Shells `git blame --line-porcelain` for one file and reduces it to a
 * compact per-line record that the editor can paint in a blame column.
 *
 * The record format is deliberately flat and delimiter-safe:
 *   line,hash,author,authorTime,summary;...
 * Author/summary have commas, semicolons, and newlines replaced with
 * spaces. The whole string is percent-encoded once by the widget wire
 * encoder, so non-ASCII names still survive the trip to the browser.
 *
 * Results are cached briefly because describe() can run on every
 * keystroke while blame is visible; git blame itself is far too slow
 * to invoke per repaint.
 */
final class GitBlameUtil {

    private GitBlameUtil() { }

    private static final long TTL_MS = 1500L;
    private static final int MAX_CACHE = 64;

    private static final class Cached {
        final String blob;
        final long at;
        Cached(String blob, long at) { this.blob = blob; this.at = at; }
    }

    private static final Map<String, Cached> cache = new HashMap<>();

    static String blameBlob(Path root, String relPath) {
        if (root == null || relPath == null || relPath.isEmpty()) return "";
        String key = root.toString() + "\u0000" + relPath;
        long now = System.currentTimeMillis();
        synchronized (cache) {
            Cached c = cache.get(key);
            if (c != null && now - c.at < TTL_MS) return c.blob;
        }
        String blob = runBlame(root, relPath);
        synchronized (cache) {
            if (cache.size() >= MAX_CACHE) cache.clear();
            cache.put(key, new Cached(blob, System.currentTimeMillis()));
        }
        return blob;
    }

    private static String runBlame(Path root, String relPath) {
        StringBuilder out = new StringBuilder();
        try {
            Process p = new ProcessBuilder(
                    "git", "-C", root.toString(), "blame", "--line-porcelain", "--", relPath
            ).start();
            String text = readAll(p.getInputStream());
            p.waitFor(3, TimeUnit.SECONDS);
            parse(text, out);
        } catch (Exception e) {
            // no git, not a repo, untracked file, shallow checkout, etc.
        }
        return out.toString();
    }

    private static void parse(String text, StringBuilder out) {
        int line = 0;
        String hash = "";
        String author = "?";
        String time = "0";
        String summary = "";
        for (String row : text.split("\n", -1)) {
            int header = headerLine(row);
            if (header > 0) {
                line = header;
                hash = row.substring(0, row.indexOf(" "));
                author = "?";
                time = "0";
                summary = "";
                continue;
            }
            if (row.startsWith("author ")) {
                author = clean(row.substring(7));
            } else if (row.startsWith("author-time ")) {
                time = row.substring(12).trim();
            } else if (row.startsWith("summary ")) {
                summary = clean(row.substring(8));
            } else if (row.startsWith("\t")) {
                if (line > 0) {
                    out.append(line).append(',')
                       .append(hash).append(',')
                       .append(clean(author)).append(',')
                       .append(time).append(',')
                       .append(clean(summary)).append(';');
                }
                line = 0;
            }
        }
    }

    /** Parses the "<sha> <orig-line> <final-line> [<count>]" porcelain header. */
    private static int headerLine(String row) {
        int sp = row.indexOf(" ");
        if (sp < 7 || sp > 64) return -1;
        for (int i = 0; i < sp; i++) {
            char c = row.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) return -1;
        }
        String rest = row.substring(sp + 1).trim();
        int first = rest.indexOf(" ");
        if (first <= 0) return -1;
        int second = rest.indexOf(" ", first + 1);
        String finalField = second < 0 ? rest.substring(first + 1) : rest.substring(first + 1, second);
        if (finalField.isEmpty()) return -1;
        for (int i = 0; i < finalField.length(); i++) {
            char c = finalField.charAt(i);
            if (c < '0' || c > '9') return -1;
        }
        try {
            return Integer.parseInt(finalField);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String clean(String s) {
        if (s == null) return "";
        return s.replace('\n', ' ').replace('\r', ' ')
                .replace(',', ' ').replace(';', ' ').trim();
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = in.read(chunk)) != -1) buf.write(chunk, 0, n);
        return buf.toString(StandardCharsets.UTF_8);
    }
}
