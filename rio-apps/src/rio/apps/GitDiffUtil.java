package rio.apps;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shells `git diff` for a single file and reduces the unified-diff
 * output to a per-new-file-line marker map, so ZedEditor can paint a
 * VSCode-style colored gutter strip. This only works because Vfs is
 * now backed by real files under the same root GitApp operates on --
 * without that alignment there'd be no path to diff against.
 *
 * The block-classification heuristic here is intentionally simple: the
 * first added line right after a run of removed lines is marked
 * "modified", any further added lines in that block are marked
 * "added", and a pure removal with no following addition leaves a
 * "deleted" marker on the line it now sits in front of. It doesn't try
 * to align individual old/new lines within a block (a real diff-gutter
 * implementation would use a proper line-level diff, not just count
 * +/- runs) -- good enough to see *that* something changed, not
 * pixel-perfect about *which* old line became which new line.
 */
final class GitDiffUtil {

    private GitDiffUtil() { }

    private static final Pattern HUNK = Pattern.compile("^@@ -\\d+(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@");

    /** newLineNumber (1-based) -> 'A' added, 'M' modified, 'D' deletion-marker. */
    static Map<Integer, Character> gutterMarks(Path root, String relPath) {
        Map<Integer, Character> marks = new LinkedHashMap<>();
        if (root == null || relPath == null || relPath.isEmpty()) return marks;
        try {
            Process p = new ProcessBuilder("git", "-C", root.toString(), "diff", "--", relPath).start();
            String diff = readAll(p.getInputStream());
            p.waitFor(3, TimeUnit.SECONDS);
            parse(diff, marks);
        } catch (Exception e) {
            // no git, not a repo, file untracked-but-clean, etc -- just show no markers
        }
        return marks;
    }

    private static void parse(String diff, Map<Integer, Character> marks) {
        int newLine = 0;
        boolean pendingDeletion = false;
        for (String line : diff.split("\n", -1)) {
            Matcher m = HUNK.matcher(line);
            if (m.find()) {
                newLine = Integer.parseInt(m.group(1)) - 1; // will be incremented on first body line
                pendingDeletion = false;
                continue;
            }
            if (line.startsWith("+++") || line.startsWith("---") || line.startsWith("diff ")
                    || line.startsWith("index ") || line.isEmpty()) {
                continue;
            }
            char c = line.charAt(0);
            if (c == ' ') {
                if (pendingDeletion) marks.putIfAbsent(newLine + 1, 'D');
                newLine++;
                pendingDeletion = false;
            } else if (c == '-') {
                pendingDeletion = true;
            } else if (c == '+') {
                newLine++;
                marks.put(newLine, pendingDeletion ? 'M' : 'A');
                pendingDeletion = false;
            }
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = in.read(chunk)) != -1) buf.write(chunk, 0, n);
        return buf.toString(StandardCharsets.UTF_8);
    }
}
