package rio.server;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * Minimal RFC 6455 WebSocket implementation using nothing but the JDK
 * (no Netty / Jetty / Java-WebSocket). Handles the HTTP-Upgrade
 * handshake and text-frame read/write. Good enough for our small,
 * text-only rio wire protocol.
 */
public final class WebSocketServer {

    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private WebSocketServer() {}

    /** Reads the HTTP request headers already consumed by HttpServer and completes the WS handshake. */
    public static boolean handshake(Map<String, String> headers, OutputStream out) throws IOException {
        String key = headers.get("sec-websocket-key");
        if (key == null) return false;
        String accept;
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest((key + GUID).getBytes(StandardCharsets.UTF_8));
            accept = Base64.getEncoder().encodeToString(digest);
        } catch (Exception e) {
            return false;
        }
        String response = "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(response.getBytes(StandardCharsets.UTF_8));
        out.flush();
        return true;
    }

    /** Reads one text frame from the client (client frames are always masked). Returns null on close/EOF. */
    public static String readTextFrame(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 == -1) return null;
        int opcode = b0 & 0x0F;
        int b1 = in.read();
        if (b1 == -1) return null;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7F;

        if (len == 126) {
            len = (readByte(in) << 8) | readByte(in);
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) len = (len << 8) | readByte(in);
        }

        byte[] mask = new byte[4];
        if (masked) {
            if (in.read(mask) != 4) return null;
        }

        byte[] payload = new byte[(int) len];
        int off = 0;
        while (off < payload.length) {
            int n = in.read(payload, off, payload.length - off);
            if (n == -1) return null;
            off += n;
        }
        if (masked) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] = (byte) (payload[i] ^ mask[i % 4]);
            }
        }

        if (opcode == 0x8) return null; // close frame
        if (opcode == 0x1) return new String(payload, StandardCharsets.UTF_8);
        if (opcode == 0x9 || opcode == 0xA) return ""; // ping/pong, ignore content
        return "";
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b == -1) throw new EOFException();
        return b;
    }

    /** Writes one unmasked text frame to the client (server frames are never masked). */
    public static synchronized void sendText(OutputStream out, String text) throws IOException {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x81); // FIN + text opcode

        int len = payload.length;
        if (len <= 125) {
            frame.write(len);
        } else if (len <= 65535) {
            frame.write(126);
            frame.write((len >> 8) & 0xFF);
            frame.write(len & 0xFF);
        } else {
            frame.write(127);
            for (int i = 7; i >= 0; i--) frame.write((int) ((long) len >> (8 * i)) & 0xFF);
        }
        frame.write(payload);
        out.write(frame.toByteArray());
        out.flush();
    }

    /**
     * Reads one CRLF-terminated line directly off the raw socket InputStream,
     * byte by byte. Deliberately avoids BufferedReader: a buffered reader can
     * silently swallow bytes belonging to the first WebSocket frame that
     * immediately follows the header block, which would corrupt the frame
     * stream. Header blocks are small, so byte-at-a-time is fine here.
     */
    public static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        boolean sawCr = false;
        while ((b = in.read()) != -1) {
            if (b == '\r') { sawCr = true; continue; }
            if (b == '\n') break;
            if (sawCr) { buf.write('\r'); sawCr = false; }
            buf.write(b);
        }
        if (b == -1 && buf.size() == 0) return null;
        return buf.toString(StandardCharsets.UTF_8);
    }

    /** Reads and parses the full HTTP request (request line + headers) into a lower-cased map. */
    public static Map<String, String> parseHeaders(InputStream in) throws IOException {
        Map<String, String> headers = new HashMap<>();
        String requestLine = readLine(in);
        if (requestLine == null) return null;
        headers.put("__request", requestLine);
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int idx = line.indexOf(':');
            if (idx > 0) {
                headers.put(line.substring(0, idx).trim().toLowerCase(), line.substring(idx + 1).trim());
            }
        }
        return headers;
    }

    /** Extracts a single query-string parameter from an HTTP request line/target, or "" if absent. */
    public static String queryParam(String requestLineOrTarget, String key) {
        int sp1 = requestLineOrTarget.indexOf(' ');
        String rest = sp1 >= 0 ? requestLineOrTarget.substring(sp1 + 1) : requestLineOrTarget;
        int sp2 = rest.indexOf(' ');
        String target = sp2 >= 0 ? rest.substring(0, sp2) : rest;
        int q = target.indexOf('?');
        if (q < 0) return "";
        String qs = target.substring(q + 1);
        for (String pair : qs.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                try {
                    return java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                } catch (Exception e) {
                    return pair.substring(eq + 1);
                }
            }
        }
        return "";
    }
}
