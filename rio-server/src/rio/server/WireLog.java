package rio.server;

import java.io.FileWriter;
import java.nio.file.Paths;
import java.util.Date;

final class WireLog {

    private static final long START = System.currentTimeMillis();
    private static FileWriter writer;
    private static boolean stderr;

    private WireLog() {}

    static synchronized void init(String path) {
        if (path == null || path.isEmpty() || path.equalsIgnoreCase("off")) {
            return;
        }
        if (path.equals("-")) {
            stderr = true;
            System.out.println("mini-rio: websocket log -> stderr");
            return;
        }
        try {
            writer = new FileWriter(path);
            System.out.println("mini-rio: websocket log -> "
                    + Paths.get(path).toAbsolutePath().normalize());
        } catch (Exception e) {
            stderr = true;
            System.err.println("mini-rio: cannot open websocket log " + path + ": " + e);
            System.err.println("mini-rio: websocket log -> stderr");
        }
    }

    static void event(String tag, String text) {
        write(tag, "··", text);
    }

    static void in(String tag, String text) {
        write(tag, "<-", text);
    }

    static void out(String tag, String text) {
        write(tag, "->", text);
    }

    private static synchronized void write(String tag, String direction, String text) {
        if (writer == null && !stderr) return;
        String line = stamp() + " [" + tag + "] " + direction + " " + text;
        if (writer == null) {
            System.err.println(line);
            return;
        }
        try {
            writer.write(line);
            writer.write("\n");
            writer.flush();
        } catch (Exception ignored) {
            stderr = true;
        }
    }

    private static String stamp() {
        long now = System.currentTimeMillis();
        if (now > 1000000000000L) {
            int ms = (int) (now % 1000);
            String suffix = ms < 10 ? "00" + ms : ms < 100 ? "0" + ms : "" + ms;
            return "[" + new Date(now).toString() + "." + suffix + "]";
        }
        long elapsed = now - START;
        long sec = elapsed / 1000L;
        int ms = (int) (elapsed % 1000L);
        String suffix = ms < 10 ? "00" + ms : ms < 100 ? "0" + ms : "" + ms;
        return "[t+" + sec + "." + suffix + "s]";
    }
}
