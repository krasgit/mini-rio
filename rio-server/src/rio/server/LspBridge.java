package rio.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

/**
 * Bridges the browser's WebSocket to a stdio LSP server.
 *
 * The native rio server spawns {@code java -jar mini-lsp.jar} and relays
 * complete LSP messages in both directions. The browser owns the LSP client
 * side (initialize, didOpen/didChange, diagnostics, completion), so the
 * native runtime only has to deal with the Content-Length framing -- no JSON
 * parsing in Kava.
 *
 * The first WebSocket message is a small rio notification carrying the
 * absolute workspace root, because the browser cannot discover it from the
 * URL. After that the channel is pure LSP.
 */
final class LspBridge {

    private static final java.util.concurrent.atomic.AtomicLong SEQ =
            new java.util.concurrent.atomic.AtomicLong(1);

    private final Socket socket;
    private final HttpServer server;
    private volatile Path workspaceRoot;
    private final String logTag = "lsp#" + SEQ.getAndIncrement();
    private final Object writeLock = new byte[0];
    private volatile boolean closed;
    private volatile OutputStream wsOut;
    private Process process;
    private OutputStream lspIn;

    LspBridge(Socket socket, Path workspaceRoot) {
        this.socket = socket;
        this.server = null;
        this.workspaceRoot = workspaceRoot;
    }

    LspBridge(Socket socket, HttpServer server) {
        this.socket = socket;
        this.server = server;
        this.workspaceRoot = server.workspaceRoot();
    }

    private Path currentRoot() {
        return server != null ? server.workspaceRoot() : workspaceRoot;
    }

    void run() {
        try {
            wsOut = socket.getOutputStream();
            InputStream wsIn = socket.getInputStream();
            Path root = currentRoot();
            this.workspaceRoot = root;
            WireLog.event(logTag, "open workspace=" + root);

            String java = findJava();
            String jar = findLspJar(root);
            if (jar == null) {
                sendWs(error("mini-lsp jar not found; build it with 'make lsp'"));
                return;
            }

            ProcessBuilder pb = new ProcessBuilder(java, "-jar", jar);
            pb.directory(new java.io.File(root.toString()));
            applyCorelibEnv(pb.environment());
            process = pb.start();
            lspIn = process.getOutputStream();

            // The browser cannot discover these, so it gets them alongside the
            // workspace root and passes corelib back as initializationOptions.
            String corelib = pb.environment().get("MINI_CORELIB");
            String workspaceMessage = "{\"jsonrpc\":\"2.0\",\"method\":\"rio/workspace\",\"params\":{\"root\":\""
                    + jsonEscape(root.toString()) + "\"";
            if (corelib != null && !corelib.isBlank()) {
                workspaceMessage += ",\"corelib\":\"" + jsonEscape(corelib) + "\"";
            }
            sendWs(workspaceMessage + "}}");

            Thread stderr = new Thread(this::drainStderr);
            stderr.start();
            Thread reader = new Thread(this::readLsp);
            reader.start();

            String message;
            while (!closed && (message = WebSocketServer.readTextFrame(wsIn)) != null) {
                if (!message.isEmpty()) {
                    WireLog.in(logTag, message);
                    writeLsp(message);
                }
            }
        } catch (IOException e) {
            sendWs(error("cannot start mini-lsp: " + e.getMessage()));
        } finally {
            closed = true;
            WireLog.event(logTag, "close");
            if (process != null) process.destroy();
        }
    }

    /** Reads Content-Length framed messages from the child and forwards their JSON bodies. */
    private void readLsp() {
        try {
            InputStream in = process.getInputStream();
            while (!closed) {
                String header = WebSocketServer.readLine(in);
                if (header == null) break;

                int length = -1;
                String line = header;
                while (line != null && !line.isEmpty()) {
                    int colon = line.indexOf(':');
                    if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                        try {
                            length = Integer.parseInt(line.substring(colon + 1).trim());
                        } catch (NumberFormatException ignored) {
                            length = -1;
                        }
                    }
                    line = WebSocketServer.readLine(in);
                }
                if (length < 0) continue;

                byte[] body = new byte[length];
                int off = 0;
                while (off < length) {
                    int n = in.read(body, off, length - off);
                    if (n < 0) return;
                    off += n;
                }
                sendWs(new String(body, StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) {
            // child exited or the browser went away
        }
    }

    /** Writes one JSON body to the child using LSP's Content-Length framing. */
    private void writeLsp(String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        byte[] head = ("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        synchronized (writeLock) {
            lspIn.write(head);
            lspIn.write(body);
            lspIn.flush();
        }
    }

    private void sendWs(String json) {
        OutputStream out = wsOut;
        if (out == null || closed) return;
        WireLog.out(logTag, json);
        try {
            WebSocketServer.sendText(out, json);
        } catch (IOException ignored) {
            closed = true;
        }
    }

    /** Keep the child's stderr pipe drained so a chatty JVM can never block on it. */
    private void drainStderr() {
        try {
            InputStream err = process.getErrorStream();
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int b;
            while ((b = err.read()) != -1) {
                if (b == '\n') {
                    String text = line.toString(StandardCharsets.UTF_8).trim();
                    if (!text.isEmpty()) System.err.println("rio-lsp: " + text);
                    line = new ByteArrayOutputStream();
                } else if (b != '\r') {
                    line.write(b);
                }
            }
        } catch (IOException ignored) {
            // child exited
        }
    }

    private static String error(String message) {
        return "{\"jsonrpc\":\"2.0\",\"method\":\"rio/error\",\"params\":{\"message\":\""
                + jsonEscape(message) + "\"}}";
    }

    private static String findJava() {
        String home = System.getProperty("java.home");
        if (home != null) {
            String j = home + "/bin/java";
            if (Files.exists(Paths.get(j))) return j;
        }
        String[] candidates = {
                "/usr/lib/jvm/java-17-openjdk-amd64/bin/java",
                "/usr/lib/jvm/java-21-openjdk-amd64/bin/java",
                "/usr/bin/java", "/usr/local/bin/java", "/bin/java"
        };
        for (String c : candidates) if (Files.exists(Paths.get(c))) return c;
        return "java";
    }

    /** mini-lsp reads MINI_CORELIB, else walks up from the workspace looking for corelib. */
    private static void applyCorelibEnv(Map<String, String> env) {
        String configured = env.get("MINI_CORELIB");
        if (configured != null && !configured.isBlank()) return;
        for (String name : new String[]{"MINI_HOME", "RIO_KAVA_HOME", "KAVA_HOME"}) {
            String home = env.get(name);
            if (home == null || home.isBlank()) continue;
            for (String rel : new String[]{"corelib/src", "corelib"}) {
                Path path = Paths.get(home, rel);
                if (Files.isRegularFile(path.resolve("java/lang/String.java"))) {
                    env.put("MINI_CORELIB", path.toString());
                    return;
                }
            }
        }
    }

    private static String envFirst(String... names) {
        for (String name : names) {
            String value = System.getenv(name);
            if (value != null && !value.isEmpty()) return value;
        }
        return null;
    }

    private static String firstExisting(String... candidates) {
        for (String candidate : candidates) {
            if (candidate == null || candidate.isEmpty()) continue;
            Path path = Paths.get(candidate);
            if (Files.exists(path) && !Files.isDirectory(path)) return candidate;
        }
        return null;
    }

    /** Use a configured jar first, then Kava env paths, then walk up from the workspace. */
    private static String findLspJar(Path workspaceRoot) {
        String configured = firstExisting(envFirst("RIO_LSP_JAR", "MINI_LSP_JAR"));
        if (configured != null) return configured;

        String home = envFirst("RIO_KAVA_HOME", "MINI_HOME", "KAVA_HOME");
        if (home != null) {
            String jar = firstExisting(
                    home + "/bin/mini-lsp.jar",
                    home + "/target/lsp-server/mini-lsp.jar",
                    home + "/lsp-server/target/mini-lsp.jar",
                    home + "/lsp-server/target/mini-lsp-0.1.0.jar");
            if (jar != null) return jar;
        }

        String src = envFirst("RIO_KAVA_SRC", "KAVA_SRC");
        if (src != null) {
            String jar = firstExisting(
                    src + "/target/lsp-server/mini-lsp.jar",
                    src + "/lsp-server/target/mini-lsp.jar",
                    src + "/lsp-server/target/mini-lsp-0.1.0.jar");
            if (jar != null) return jar;
        }

        Path dir = workspaceRoot.toAbsolutePath().normalize();
        for (int i = 0; i < 8 && dir != null; i++) {
            String[] fixed = {
                    "lsp-server/target/mini-lsp.jar",
                    "lsp-server/target/mini-lsp-0.1.0.jar",
                    "target/lsp-server/mini-lsp.jar",
                    "mini-lsp/target/lsp-server/mini-lsp.jar",
                    "mini-lsp/lsp-server/target/mini-lsp.jar"
            };
            for (String rel : fixed) {
                Path p = dir.resolve(rel);
                if (Files.exists(p)) return p.toString();
            }
            Path target = dir.resolve("lsp-server/target");
            if (Files.isDirectory(target)) {
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(target)) {
                    for (Path p : ds) {
                        String name = p.getFileName().toString();
                        if (name.startsWith("mini-lsp") && name.endsWith(".jar")) return p.toString();
                    }
                } catch (IOException ignored) {
                    // keep walking
                }
            }
            dir = dir.getParent();
        }
        return null;
    }

    private static String jsonEscape(String value) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (c == '\t') {
                sb.append("\\t");
            } else if (c < 0x20) {
                sb.append("\\u00");
                String hex = Integer.toHexString(c);
                if (hex.length() == 1) sb.append('0');
                sb.append(hex);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
