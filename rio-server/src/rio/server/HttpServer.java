package rio.server;

import rio.apps.Collab;
import rio.core.Resource;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Single listening socket that serves:
 *   1. static files for rio-browser (index.html, rio.js, rio.css)
 *   2. a generic REST view of the resource namespace: GET/POST /res?path=/rio/win/1
 *   3. GET /auth?pass=... -- passcode pre-check, used by the client before it
 *      even attempts the WebSocket connection (see class doc on the check itself)
 *   4. GET /export -- zips the workspace root and offers it as a download
 *   5. WebSocket upgrades, handed off to a new RioSession (the realtime channel)
 *
 * This directly realizes the diagram: /rio/win, /rio/event, /rio/draw are all
 * just paths resolved through Registry.GLOBAL / each session's own Namespace.
 */
public class HttpServer {

    private static final Set<String> EXPORT_SKIP = Set.of("out", "out-test", "node_modules", "target", "build", ".git");
    private static final int MAX_UPLOAD_BYTES = 32 * 1024 * 1024;

    private final int port;
    private final Path staticRoot;
    private volatile Path workspaceRoot;
    private final String passcode; // "" = auth disabled, anyone can connect
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final RecentWorkspaces recent = new RecentWorkspaces();

    public HttpServer(int port, Path staticRoot, Path workspaceRoot, String passcode) {
        this.port = port;
        this.staticRoot = staticRoot;
        this.workspaceRoot = workspaceRoot;
        this.passcode = passcode == null ? "" : passcode;
        this.recent.add(this.workspaceRoot.toString());
    }

    public Path workspaceRoot() { return workspaceRoot; }
    public RecentWorkspaces recent() { return recent; }

    public synchronized Path switchWorkspace(String path) throws IOException {
        if (path == null || path.isBlank()) throw new IOException("empty path");
        Path next = Paths.get(path).toAbsolutePath().normalize();
        if (!Files.exists(next) || !Files.isDirectory(next)) {
            throw new IOException("not a directory: " + next);
        }
        this.workspaceRoot = next;
        this.recent.add(next.toString());
        return next;
    }

    public void start() throws IOException {
        ServerSocket server;
        try {
            server = new ServerSocket(port);
        } catch (IOException bindFailure) {
            // A bind failure (almost always the port already in use) otherwise surfaces
            // as a messageless BindException, which the native runtime prints as a bare
            // "uncaught exception". Report it clearly and stop with a non-zero status.
            System.err.println("mini-rio: cannot bind port " + port
                    + " (already in use?). Pick another port or stop the process using it.");
            throw bindFailure;
        }
        try (server) {
            System.out.println("mini-rio listening on http://localhost:" + port + "  (Ctrl+C to stop)");
            if (!passcode.isEmpty()) System.out.println("passcode auth is ON");
            while (true) {
                Socket socket = server.accept();
                pool.submit(() -> handle(socket));
            }
        }
    }

    private void handle(Socket socket) {
        try {
            InputStream rawIn = socket.getInputStream();
            Map<String, String> headers = WebSocketServer.parseHeaders(rawIn);
            if (headers == null) { socket.close(); return; }

            String requestLine = headers.get("__request");
            String[] rl = requestLine.split(" ");
            if (rl.length < 2) { socket.close(); return; }
            String method = rl[0];
            String target = rl[1];

            String upgrade = headers.get("upgrade");
            if (upgrade != null && upgrade.equalsIgnoreCase("websocket")) {
                OutputStream out = socket.getOutputStream();
                String suppliedPass = WebSocketServer.queryParam(requestLine, "pass");
                if (!passcode.isEmpty() && !passcode.equals(suppliedPass)) {
                    writeHttp(out, 403, "text/plain", "forbidden: wrong passcode".getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                String clientId = WebSocketServer.queryParam(requestLine, "client");
                if (WebSocketServer.handshake(headers, out)) {
                    if ("/lsp".equals(requestPath(target))) {
                        new LspBridge(socket, HttpServer.this).run();
                    } else {
                        new RioSession(socket, HttpServer.this, clientId).run();
                    }
                }
                socket.close();
                return;
            }

            if (target.startsWith("/res")) {
                handleRes(socket, method, target);
            } else if (target.startsWith("/ls")) {
                handleLs(socket, target);
            } else if (target.startsWith("/auth")) {
                handleAuth(socket, target);
            } else if (target.startsWith("/export")) {
                handleExport(socket, target);
            } else if (target.startsWith("/upload")) {
                handleUpload(socket, method, target, headers, rawIn);
            } else if (target.startsWith("/download")) {
                handleDownload(socket, target);
            } else {
                handleStatic(socket, target);
            }
        } catch (IOException e) {
            // client disconnected, etc -- nothing to do
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    /**
     * GET /auth?pass=...  A friendly pre-flight check the client uses before opening
     * the WebSocket at all, so it can show "wrong passcode" instead of a generic
     * connection failure -- browsers don't expose HTTP status codes for a rejected
     * WS handshake, so there'd otherwise be no way to distinguish "wrong passcode"
     * from "server unreachable". This endpoint is advisory only: the actual
     * enforcement happens again, independently, on the WS upgrade itself.
     */
    private void handleAuth(Socket socket, String target) throws IOException {
        String supplied = queryParam(target, "pass");
        boolean ok = passcode.isEmpty() || passcode.equals(supplied);
        writeHttp(socket.getOutputStream(), ok ? 200 : 403, "text/plain",
                (ok ? "ok" : "forbidden").getBytes(StandardCharsets.UTF_8));
    }

    /** GET /export?pass=...  Zips the workspace root (skipping build/vcs noise) as a download. */
    private void handleExport(Socket socket, String target) throws IOException {
        OutputStream rawOut = socket.getOutputStream();
        String supplied = queryParam(target, "pass");
        if (!passcode.isEmpty() && !passcode.equals(supplied)) {
            writeHttp(rawOut, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8));
            return;
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(buf)) {
            zipDir(zip, workspaceRoot, workspaceRoot);
        }
        byte[] body = buf.toByteArray();
        String head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/zip\r\n" +
                "Content-Disposition: attachment; filename=\"workspace.zip\"\r\n" +
                "Content-Length: " + body.length + "\r\n" +
                "Connection: close\r\n\r\n";
        rawOut.write(head.getBytes(StandardCharsets.UTF_8));
        rawOut.write(body);
        rawOut.flush();
    }

    /**
     * POST /upload?pass=...&dir=/some/dir&name=file.txt
     * Writes the raw request body to the workspace and refreshes the shared Vfs.
     * Keep this deliberately small: uploads are for the explorer's drag/drop affordance,
     * not a general file server, so no chunked encoding or multipart parsing.
     */
    private void handleUpload(Socket socket, String method, String target,
                              Map<String, String> headers, InputStream rawIn) throws IOException {
        OutputStream out = socket.getOutputStream();
        String supplied = queryParam(target, "pass");
        if (!passcode.isEmpty() && !passcode.equals(supplied)) {
            writeHttp(out, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (!"POST".equals(method)) {
            writeHttp(out, 405, "text/plain", "method not allowed".getBytes(StandardCharsets.UTF_8));
            return;
        }
        String name = queryParam(target, "name");
        if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name)
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            writeHttp(out, 400, "text/plain", "invalid file name".getBytes(StandardCharsets.UTF_8));
            return;
        }
        String dir = queryParam(target, "dir");
        Path targetDir = resolveWorkspacePath(dir == null ? "/" : dir);
        if (targetDir == null || !Files.isDirectory(targetDir)) {
            writeHttp(out, 404, "text/plain", "target directory not found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        long length;
        try {
            length = Long.parseLong(headers.getOrDefault("content-length", ""));
        } catch (Exception e) {
            writeHttp(out, 400, "text/plain", "missing content-length".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (length < 0) {
            writeHttp(out, 400, "text/plain", "invalid content-length".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (length > MAX_UPLOAD_BYTES) {
            writeHttp(out, 413, "text/plain", "upload too large".getBytes(StandardCharsets.UTF_8));
            return;
        }
        byte[] body = new byte[(int) length];
        int off = 0;
        while (off < body.length) {
            int n = rawIn.read(body, off, body.length - off);
            if (n < 0) break;
            off += n;
        }
        if (off != body.length) {
            writeHttp(out, 400, "text/plain", "incomplete upload".getBytes(StandardCharsets.UTF_8));
            return;
        }
        Path file = targetDir.resolve(name).normalize();
        if (!file.startsWith(workspaceRoot) || file.equals(targetDir)) {
            writeHttp(out, 400, "text/plain", "invalid target path".getBytes(StandardCharsets.UTF_8));
            return;
        }
        Files.write(file, body);
        String rel = workspaceRoot.relativize(file).toString().replace('\\', '/');
        Collab.INSTANCE.init(workspaceRoot);
        Collab.INSTANCE.vfs.addFileFromDisk(rel, file);
        writeHttp(out, 200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
    }

    /** GET /download?pass=...&path=/some/file -- raw file download for the explorer. */
    private void handleDownload(Socket socket, String target) throws IOException {
        OutputStream out = socket.getOutputStream();
        String supplied = queryParam(target, "pass");
        if (!passcode.isEmpty() && !passcode.equals(supplied)) {
            writeHttp(out, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8));
            return;
        }
        Path file = resolveWorkspacePath(queryParam(target, "path"));
        if (file == null || !Files.exists(file) || Files.isDirectory(file)) {
            writeHttp(out, 404, "text/plain", "file not found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        byte[] body = Files.readAllBytes(file);
        String name = file.getFileName().toString().replace("\"", "").replace("\r", "").replace("\n", "");
        String head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: " + contentType(name) + "\r\n" +
                "Content-Disposition: attachment; filename=\"" + name + "\"\r\n" +
                "Content-Length: " + body.length + "\r\n" +
                "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private Path resolveWorkspacePath(String raw) {
        if (raw == null) return null;
        String rel = raw.startsWith("/") ? raw.substring(1) : raw;
        Path p = workspaceRoot.resolve(rel).normalize();
        return p.startsWith(workspaceRoot) ? p : null;
    }

    private void zipDir(ZipOutputStream zip, Path root, Path dir) throws IOException {
        List<Path> entries;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            entries = new java.util.ArrayList<>();
            for (Path p : stream) entries.add(p);
        }
        for (Path p : entries) {
            String name = p.getFileName().toString();
            if (name.startsWith(".") || EXPORT_SKIP.contains(name)) continue;
            if (Files.isDirectory(p)) {
                zipDir(zip, root, p);
            } else {
                String rel = root.relativize(p).toString().replace('\\', '/');
                zip.putNextEntry(new ZipEntry(rel));
                Files.copy(p, zip);
                zip.closeEntry();
            }
        }
    }

    /** GET /res?path=/rio/win/1  -> resource.read(); this is a generic "cat" over HTTP. */
    private void handleRes(Socket socket, String method, String target) throws IOException {
        String path = queryParam(target, "path");
        Resource r = path == null ? null : Registry.GLOBAL.resolve(path);
        OutputStream out = socket.getOutputStream();
        if (r == null) {
            writeHttp(out, 404, "text/plain", ("no resource at " + path).getBytes(StandardCharsets.UTF_8));
            return;
        }
        byte[] body = r.read();
        writeHttp(out, 200, "text/plain; charset=utf-8", body);
    }

    /** GET /ls?path=/rio/win  -> directory listing, like Plan 9's `ls`. */
    private void handleLs(Socket socket, String target) throws IOException {
        String path = queryParam(target, "path");
        List<String> entries = Registry.GLOBAL.list(path == null ? "/" : path);
        StringBuilder sb = new StringBuilder();
        for (String e : entries) sb.append(e).append('\n');
        writeHttp(socket.getOutputStream(), 200, "text/plain; charset=utf-8",
                sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void handleStatic(Socket socket, String target) throws IOException {
        String rel = target.equals("/") ? "/index.html" : target;
        int q = rel.indexOf('?');
        if (q >= 0) rel = rel.substring(0, q);
        Path file = staticRoot.resolve("." + rel).normalize();
        OutputStream out = socket.getOutputStream();
        if (!file.startsWith(staticRoot) || !Files.exists(file) || Files.isDirectory(file)) {
            writeHttp(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        byte[] body = Files.readAllBytes(file);
        writeHttp(out, 200, contentType(file.toString()), body);
    }

    private static String contentType(String name) {
        if (name.endsWith(".html")) return "text/html; charset=utf-8";
        if (name.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (name.endsWith(".css")) return "text/css; charset=utf-8";
        return "application/octet-stream";
    }

    private static void writeHttp(OutputStream out, int code, String contentType, byte[] body) throws IOException {
        String status = code == 200 ? "OK"
                : code == 400 ? "Bad Request"
                : code == 403 ? "Forbidden"
                : code == 404 ? "Not Found"
                : code == 405 ? "Method Not Allowed"
                : code == 413 ? "Payload Too Large"
                : code == 500 ? "Internal Server Error"
                : "Error";
        String head = "HTTP/1.1 " + code + " " + status + "\r\n" +
                "Content-Type: " + contentType + "\r\n" +
                "Content-Length: " + body.length + "\r\n" +
                "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private static String requestPath(String target) {
        int q = target.indexOf('?');
        return q < 0 ? target : target.substring(0, q);
    }

    private static String queryParam(String target, String key) {
        int q = target.indexOf('?');
        if (q < 0) return null;
        String qs = target.substring(q + 1);
        for (String pair : qs.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = pair.substring(0, eq);
                if (k.equals(key)) {
                    try {
                        return URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                    } catch (Exception e) {
                        return pair.substring(eq + 1);
                    }
                }
            }
        }
        return null;
    }

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8099;
        Path staticRoot = args.length > 1 ? Paths.get(args[1]) : Paths.get("rio-browser");
        Path workspaceRoot = args.length > 2 ? Paths.get(args[2]) : Paths.get(".");
        String passcode = args.length > 3 ? args[3] : System.getenv().getOrDefault("RIO_PASSCODE", "");
        String wsLog = args.length > 4 ? args[4] : System.getenv().getOrDefault("RIO_WS_LOG", "rio-ws.log");
        WireLog.init(wsLog);
        HttpServer httpServer = new HttpServer(port, staticRoot.toAbsolutePath().normalize(),
                workspaceRoot.toAbsolutePath().normalize(), passcode);
        try {
            httpServer.start();
        } catch (IOException e) {
            // start() already printed a readable reason; exit non-zero without letting the
            // exception bubble to the runtime's opaque "uncaught exception" handler.
            System.exit(1);
        }
    }
}
