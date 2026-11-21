package rio.apps;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * A thin driver around {@code gdb --interpreter=mi2}. It owns the gdb
 * process, writes MI commands to its stdin, and reads MI output lines on
 * a background thread, classifying each line and handing it to callbacks.
 *
 * Only the records the debugger UI needs are parsed: stop events (with the
 * stop frame), the stack-frame list, the variable list, console/stdout text,
 * and program exit. The parser is a small hand-rolled reader for the MI
 * "tuple/list/c-string" grammar -- enough for these records, not a full MI
 * implementation.
 *
 * All callbacks fire on the reader thread; the DebugController marshals them
 * into UI updates.
 */
public final class GdbMi {

    /** A parsed {@code *stopped} event. */
    public static final class Stop {
        public final String reason, func, file, fullname;
        public final int line;
        Stop(String reason, String func, String file, String fullname, int line) {
            this.reason = reason; this.func = func; this.file = file;
            this.fullname = fullname; this.line = line;
        }
    }

    public static final class Frame {
        public final int level; public final String func, file; public final int line;
        Frame(int level, String func, String file, int line) {
            this.level = level; this.func = func; this.file = file; this.line = line;
        }
    }

    public static final class Var {
        public final String name, value;
        Var(String name, String value) { this.name = name; this.value = value; }
    }

    public interface Listener {
        void onStopped(Stop stop);
        void onRunning();
        void onExited(String detail);
        void onConsole(String text);      // ~ stream and inferior stdout
        void onError(String msg);
        /** Fired after a -stack-list-variables / -stack-list-frames reply has been parsed. */
        void onData();
    }

    private final Process proc;
    private final OutputStream in;
    private final Listener listener;
    private final Thread readerThread;

    // The most recent stack/variables replies, filled by the reader and read by callers
    // after they issue -stack-list-frames / -stack-list-variables (simple, since the UI
    // is single-user and requests are serialized).
    private volatile List<Frame> lastStack = new ArrayList<>();
    private volatile List<Var> lastVars = new ArrayList<>();
    private final Object replyLock = new byte[0]; // monitor for stack/variables replies (array = allocatable lock)
    private volatile boolean sawStackReply, sawVarsReply;
    private final Object readyLock = new byte[0];
    private volatile boolean ready;

    public GdbMi(List<String> command, Listener listener) throws IOException {
        this.listener = listener;
        ProcessBuilder pb = new ProcessBuilder(command);
        this.proc = pb.start();
        this.in = proc.getOutputStream();
        this.readerThread = new Thread(this::readLoop);
        this.readerThread.start();
    }

    public boolean alive() { return proc.isAlive(); }

    /** Block until gdb's MI loop has produced its first prompt (so stdin writes are not
     *  raced against a not-yet-listening gdb), up to {@code timeoutMs}. */
    public void awaitReady(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (readyLock) {
            while (!ready && System.currentTimeMillis() < deadline) {
                try { readyLock.wait(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
        }
    }

    private void markReady() {
        synchronized (readyLock) { ready = true; readyLock.notifyAll(); }
    }

    /** Send a raw MI/CLI command (no trailing newline needed). */
    public synchronized void send(String cmd) {
        try {
            in.write((cmd + "\n").getBytes());
            in.flush();
        } catch (IOException e) {
            listener.onError("gdb write failed: " + e.getMessage());
        }
    }

    public void breakInsert(String file, int line) { send("-break-insert " + file + ":" + line); }
    public void breakDelete(int number) { send("-break-delete " + number); }
    public void run()      { send("-exec-run"); }
    public void cont()     { send("-exec-continue"); }
    public void stepInto() { send("-exec-step"); }
    public void stepOver() { send("-exec-next"); }
    public void stepOut()  { send("-exec-finish"); }
    public void interrupt(){ send("-exec-interrupt"); }

    // ---- statistical sampling profiler support ----
    // A sample stop is signalled through this latch; the profiler waits on it.
    private final Object stopLatch = new byte[0];
    private volatile boolean stopped;

    private void signalStop() { synchronized (stopLatch) { stopped = true; stopLatch.notifyAll(); } }

    /** Wait until the inferior next reports stopped, up to {@code timeoutMs}; returns true if it did. */
    public boolean awaitStop(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (stopLatch) {
            while (!stopped && System.currentTimeMillis() < deadline) {
                try { stopLatch.wait(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            }
            boolean was = stopped; stopped = false; return was;
        }
    }

    /**
     * Statistical sampling profile of a freshly-launched program: run it, then repeatedly
     * interrupt, snapshot the innermost source frame, and continue, until the program exits
     * or {@code durationMs} elapses. Returns a function -> hit-count map (the hotspots).
     * Uses async mode so -exec-interrupt works. The caller owns this GdbMi (not the debugger's).
     */
    public java.util.Map<String, Integer> sampleProfile(long durationMs, long intervalMs) {
        java.util.Map<String, Integer> hits = new java.util.LinkedHashMap<String, Integer>();
        send("-gdb-set mi-async on");
        send("-exec-run");
        long end = System.currentTimeMillis() + durationMs;
        while (System.currentTimeMillis() < end && alive() && !exitedFlag) {
            try { Thread.sleep(intervalMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            if (exitedFlag) break;
            synchronized (stopLatch) { stopped = false; }
            send("-exec-interrupt");
            if (!awaitStop(1000)) break;                 // program likely exited
            if (exitedFlag) break;
            send("-stack-list-frames");
            List<Frame> st = awaitStack();
            String where = topJavaFrame(st);
            if (where != null) hits.merge(where, 1, Integer::sum);
            send("-exec-continue");
        }
        return hits;
    }

    private volatile boolean exitedFlag;

    /** The innermost frame that has source (a .java file), demangled to Class.method, or null. */
    private static String topJavaFrame(List<Frame> frames) {
        for (int i = 0; i < frames.size(); i++) {
            Frame f = frames.get(i);
            if (f.file != null && f.file.endsWith(".java") && f.func != null && !f.func.isEmpty()) {
                return f.func;
            }
        }
        return frames.isEmpty() ? null : frames.get(0).func;
    }

    /** Request the current stack; returns the frames from the matching ^done reply (blocking, with timeout). */
    public List<Frame> stack() {
        synchronized (replyLock) { sawStackReply = false; }
        send("-stack-list-frames");
        return awaitStack();
    }

    /** Request locals+args for the current frame. */
    public List<Var> variables() {
        synchronized (replyLock) { sawVarsReply = false; }
        send("-stack-list-variables --simple-values");
        return awaitVars();
    }

    private List<Frame> awaitStack() {
        long deadline = System.currentTimeMillis() + 2000;
        synchronized (replyLock) {
            while (!sawStackReply && System.currentTimeMillis() < deadline) {
                try { replyLock.wait(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            List<Frame> copy = new ArrayList<Frame>();
            copy.addAll(lastStack);
            return copy;
        }
    }

    private List<Var> awaitVars() {
        long deadline = System.currentTimeMillis() + 2000;
        synchronized (replyLock) {
            while (!sawVarsReply && System.currentTimeMillis() < deadline) {
                try { replyLock.wait(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            List<Var> copy = new ArrayList<Var>();
            copy.addAll(lastVars);
            return copy;
        }
    }

    public void quit() {
        send("-gdb-exit");
        try { proc.waitFor(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        proc.destroy();
    }

    /** The most recently parsed stack/locals (non-blocking); filled by the reader thread. */
    public List<Frame> cachedStack() {
        synchronized (replyLock) {
            List<Frame> c = new ArrayList<Frame>(); c.addAll(lastStack); return c;
        }
    }
    public List<Var> cachedVars() {
        synchronized (replyLock) {
            List<Var> c = new ArrayList<Var>(); c.addAll(lastVars); return c;
        }
    }

    // ------------------------------------------------------------- reader

    private void readLoop() {
        InputStream in = proc.getInputStream();
        StringBuilder line = new StringBuilder();
        try {
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    String s = line.toString();
                    if (s.endsWith("\r")) s = s.substring(0, s.length() - 1);
                    handleLine(s);
                    line.setLength(0);
                } else {
                    line.append((char) b);
                }
            }
        } catch (IOException ignored) {
            // gdb closed its stdout -- process is gone
        }
        if (line.length() > 0) handleLine(line.toString());
        exitedFlag = true; signalStop();
        listener.onExited("gdb terminated");
    }

    private void handleLine(String line) {
        try {
            handleLineUnsafe(line);
        } catch (RuntimeException e) {
            // Surface instead of swallow, so a parser gap is visible in the console.
            listener.onConsole("[mi-parse-error] " + e + " on: " + line + "\n");
        }
    }

    private void handleLineUnsafe(String line) {
        if (line.isEmpty()) return;
        if (line.equals("(gdb)") || line.equals("(gdb) ")) { markReady(); return; }
        char c = line.charAt(0);
        String rest = line.substring(1);
        switch (c) {
            case '~':   // console stream  ~"...."
            case '@':   // target stream
                listener.onConsole(unquote(rest));
                break;
            case '&':   // log stream -- ignore
                break;
            case '*': { // async exec record: *stopped / *running
                int comma = rest.indexOf(',');
                String kind = comma < 0 ? rest : rest.substring(0, comma);
                String body = comma < 0 ? "" : rest.substring(comma + 1);
                if (kind.equals("stopped")) handleStopped(body);
                else if (kind.equals("running")) listener.onRunning();
                break;
            }
            case '^': { // result record: ^done / ^error / ^running / ^exit
                int comma = rest.indexOf(',');
                String kind = comma < 0 ? rest : rest.substring(0, comma);
                String body = comma < 0 ? "" : rest.substring(comma + 1);
                handleResult(kind, body);
                break;
            }
            case '=':   // notify async (breakpoint-modified, library-loaded, ...) -- ignore
                break;
            default:
                // A bare line (not prefixed) is the inferior's own stdout.
                listener.onConsole(line + "\n");
        }
    }

    private void handleStopped(String body) {
        Map m = parseTuple("{" + body + "}");
        String reason = m.str("reason");
        if (reason != null && reason.startsWith("exited")) { exitedFlag = true; signalStop(); listener.onExited(reason); return; }
        Map frame = m.tuple("frame");
        String func = frame == null ? "" : orEmpty(frame.str("func"));
        String file = frame == null ? "" : orEmpty(frame.str("file"));
        String full = frame == null ? "" : orEmpty(frame.str("fullname"));
        int line = frame == null ? -1 : intOr(frame.str("line"), -1);
        signalStop();                 // wake the sampling profiler, if one is running
        listener.onStopped(new Stop(reason == null ? "stopped" : reason, func, file, full, line));
    }

    private void handleResult(String kind, String body) {
        if (kind.equals("error")) {
            Map m = parseTuple("{" + body + "}");
            listener.onError(orEmpty(m.str("msg")));
            return;
        }
        if (!kind.equals("done")) return;
        Map m = parseTuple("{" + body + "}");
        List<Object> stack = m.list("stack");
        if (stack != null) {
            List<Frame> frames = new ArrayList<>();
            for (int i = 0; i < stack.size(); i++) {
                Object o = stack.get(i);
                if (!(o instanceof Map)) continue;
                Map f = (Map) o;
                frames.add(new Frame(intOr(f.str("level"), 0), orEmpty(f.str("func")),
                        orEmpty(f.str("file")), intOr(f.str("line"), -1)));
            }
            synchronized (replyLock) { lastStack = frames; sawStackReply = true; replyLock.notifyAll(); }
            listener.onData();
            return;
        }
        List<Object> vars = m.list("variables");
        if (vars != null) {
            List<Var> out = new ArrayList<>();
            for (int i = 0; i < vars.size(); i++) {
                Object o = vars.get(i);
                if (!(o instanceof Map)) continue;
                Map v = (Map) o;
                out.add(new Var(orEmpty(v.str("name")), v.str("value") == null ? "" : v.str("value")));
            }
            synchronized (replyLock) { lastVars = out; sawVarsReply = true; replyLock.notifyAll(); }
            listener.onData();
        }
    }

    // --------------------------------------------------- tiny MI value parser

    /** A parsed MI tuple ({k=v,...}); values are String, Map, or List<Object>. */
    static final class Map {
        final java.util.LinkedHashMap<String, Object> m = new java.util.LinkedHashMap<>();
        String str(String k)  { Object o = m.get(k); return o instanceof String ? (String) o : null; }
        Map tuple(String k)   { Object o = m.get(k); return o instanceof Map ? (Map) o : null; }
        @SuppressWarnings("unchecked")
        List<Object> list(String k) { Object o = m.get(k); return o instanceof List ? (List<Object>) o : null; }
    }

    private int pos;
    private String src;

    /** Parse a top-level tuple string "{...}" into a Map. Not thread-safe; callers are the reader thread. */
    private synchronized Map parseTuple(String s) {
        this.src = s; this.pos = 0;
        Object v = parseValue();
        return v instanceof Map ? (Map) v : new Map();
    }

    private Object parseValue() {
        if (pos >= src.length()) return "";
        char c = src.charAt(pos);
        if (c == '{') return parseMap();
        if (c == '[') return parseList();
        if (c == '"') return parseCString();
        // bareword (rare) -- read until , ] }
        int start = pos;
        while (pos < src.length() && "]},".indexOf(src.charAt(pos)) < 0) pos++;
        return src.substring(start, pos);
    }

    private Map parseMap() {
        Map map = new Map();
        pos++; // {
        while (pos < src.length() && src.charAt(pos) != '}') {
            int keyStart = pos;
            while (pos < src.length() && src.charAt(pos) != '=' && src.charAt(pos) != '}' && src.charAt(pos) != ',') pos++;
            if (pos >= src.length()) break;
            if (src.charAt(pos) == ',') { pos++; continue; }
            String key = src.substring(keyStart, pos);
            if (src.charAt(pos) == '=') pos++;
            Object val = parseValue();
            map.m.put(key, val);
            if (pos < src.length() && src.charAt(pos) == ',') pos++;
        }
        if (pos < src.length() && src.charAt(pos) == '}') pos++;
        return map;
    }

    private List<Object> parseList() {
        List<Object> list = new ArrayList<>();
        pos++; // [
        while (pos < src.length() && src.charAt(pos) != ']') {
            // list elements may be "key=value" (named) or bare values; strip a leading "key="
            int save = pos;
            int k = pos;
            while (k < src.length() && "={[\"],".indexOf(src.charAt(k)) < 0) k++;
            if (k < src.length() && src.charAt(k) == '=') { pos = k + 1; }
            else pos = save;
            Object val = parseValue();
            list.add(val);
            if (pos < src.length() && src.charAt(pos) == ',') pos++;
        }
        if (pos < src.length() && src.charAt(pos) == ']') pos++;
        return list;
    }

    private String parseCString() {
        StringBuilder sb = new StringBuilder();
        pos++; // opening "
        while (pos < src.length()) {
            char c = src.charAt(pos);
            pos++;
            if (c == '\\' && pos < src.length()) {
                char e = src.charAt(pos);
                pos++;
                switch (e) {
                    case 'n': sb.append('\n'); break;
                    case 't': sb.append('\t'); break;
                    case 'r': sb.append('\r'); break;
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    default: sb.append(e);
                }
            } else if (c == '"') {
                break;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String unquote(String s) {
        if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
            String body = s.substring(1, s.length() - 1);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < body.length(); i++) {
                char c = body.charAt(i);
                if (c == '\\' && i + 1 < body.length()) {
                    i++;
                    char e = body.charAt(i);
                    switch (e) {
                        case 'n': sb.append('\n'); break;
                        case 't': sb.append('\t'); break;
                        case 'r': sb.append('\r'); break;
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        default: sb.append(e);
                    }
                } else sb.append(c);
            }
            return sb.toString();
        }
        return s;
    }

    private static String orEmpty(String s) { return s == null ? "" : s; }
    private static int intOr(String s, int def) {
        if (s == null) return def;
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return def; }
    }
}
