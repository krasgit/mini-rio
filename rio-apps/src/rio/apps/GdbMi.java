package rio.apps;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A thin driver around {@code gdb --interpreter=mi2}. It owns the gdb
 * process, writes MI commands to its stdin, and reads MI output lines on
 * a background thread, classifying each line and handing it to callbacks.
 *
 * <p>Commands that expect a result record use a numeric token
 * ({@code 42-break-list}); the matching {@code 42^done} is routed back to
 * the caller of {@link #request(String, long)} instead of being guessed
 * from the shape of the reply. Older fire-and-forget sends still work and
 * feed the cached stack/variable lists.
 *
 * <p>All callbacks fire on the reader thread; callers must marshal them
 * into UI updates. Do not call {@code request} from a callback.
 */
public final class GdbMi {

    /** A parsed {@code *stopped} event. */
    public static final class Stop {
        public final String reason, func, file, fullname;
        public final int line;
        public final int threadId;
        public final int bkptno;          // -1 when not a breakpoint stop
        public final String signal;       // signal-name, or ""
        public final String signalMeaning;
        public final String exitCode;     // "exited-normally" detail, or ""

        Stop(String reason, String func, String file, String fullname, int line,
             int threadId, int bkptno, String signal, String signalMeaning, String exitCode) {
            this.reason = reason; this.func = func; this.file = file;
            this.fullname = fullname; this.line = line;
            this.threadId = threadId; this.bkptno = bkptno;
            this.signal = signal == null ? "" : signal;
            this.signalMeaning = signalMeaning == null ? "" : signalMeaning;
            this.exitCode = exitCode == null ? "" : exitCode;
        }
    }

    public static final class Frame {
        public final int level;
        public final String func, file, fullname;
        public final int line;
        Frame(int level, String func, String file, int line) {
            this(level, func, file, "", line);
        }
        Frame(int level, String func, String file, String fullname, int line) {
            this.level = level; this.func = func; this.file = file;
            this.fullname = fullname == null ? "" : fullname; this.line = line;
        }
    }

    public static final class Var {
        public final String name, value, type;
        public final int numChild;
        Var(String name, String value) { this(name, value, "", 0); }
        Var(String name, String value, String type) { this(name, value, type, 0); }
        Var(String name, String value, String type, int numChild) {
            this.name = name; this.value = value; this.type = type == null ? "" : type;
            this.numChild = numChild;
        }
    }

    /** One child of a gdb variable object ({@code -var-list-children}). */
    public static final class VarChild {
        public final String name, exp, value, type;
        public final int numChild;
        VarChild(String name, String exp, String value, String type, int numChild) {
            this.name = name == null ? "" : name;
            this.exp = exp == null ? "" : exp;
            this.value = value == null ? "" : value;
            this.type = type == null ? "" : type;
            this.numChild = numChild;
        }
    }

    /** A live object rendered by {@code rio_gdb.py}: class name, kind and display text. */
    public static final class RioInfo {
        public final String className, kind, rendered;
        RioInfo(String className, String kind, String rendered) {
            this.className = className == null ? "" : className;
            this.kind = kind == null ? "" : kind;
            this.rendered = rendered == null ? "" : rendered;
        }
        public boolean expandable() { return "object".equals(kind) || "array".equals(kind); }
    }

    /** One child field/element produced by {@code $rio_fields}. */
    public static final class RioField {
        public final String name, type, kind, value, ptr, className;
        /** Byte offset from the object's start, or -1 when unknown. */
        public final long offset;
        RioField(String name, String type, String kind, String value, String ptr, String className,
                 long offset) {
            this.name = name == null ? "" : name;
            this.type = type == null ? "" : type;
            this.kind = kind == null ? "" : kind;
            this.value = value == null ? "" : value;
            this.ptr = ptr == null ? "" : ptr;
            this.className = className == null ? "" : className;
            this.offset = offset;
        }
    }

    /** One inferior thread ({@code -thread-info}). */
    public static final class ThreadInfo {
        public final int id, targetId;
        public final String state, name, func, file;
        public final int line;
        public final boolean current;
        ThreadInfo(int id, int targetId, String state, String name, String func, String file,
                   int line, boolean current) {
            this.id = id; this.targetId = targetId;
            this.state = state == null ? "" : state;
            this.name = name == null ? "" : name;
            this.func = func == null ? "" : func;
            this.file = file == null ? "" : file;
            this.line = line; this.current = current;
        }
    }

    /** A breakpoint record from {@code -break-list} or a breakpoint notification. */
    public static final class BreakpointInfo {
        public final int number;
        public final String file, fullname, func, condition, addr;
        public final int line;
        public final boolean enabled, verified;
        public final int hitCount;

        BreakpointInfo(int number, String file, String fullname, String func, String condition,
                       String addr, int line, boolean enabled, boolean verified, int hitCount) {
            this.number = number;
            this.file = file == null ? "" : file;
            this.fullname = fullname == null ? "" : fullname;
            this.func = func == null ? "" : func;
            this.condition = condition == null ? "" : condition;
            this.addr = addr == null ? "" : addr;
            this.line = line;
            this.enabled = enabled;
            this.verified = verified;
            this.hitCount = hitCount;
        }
    }

    /** A result record ({@code ^done}, {@code ^error}, {@code ^running} ...). */
    public static final class Reply {
        public final String kind;
        public final boolean ok;
        public final Map map;
        public final String raw;

        Reply(String kind, boolean ok, Map map, String raw) {
            this.kind = kind; this.ok = ok; this.map = map; this.raw = raw;
        }

        public String msg() {
            String m = map.str("msg");
            return m == null || m.isEmpty() ? raw : m;
        }
    }

    public interface Listener {
        void onStopped(Stop stop);
        void onRunning();
        void onExited(String detail);
        void onConsole(String text);      // ~ stream and inferior stdout
        void onError(String msg);
        /** Fired after a -stack-list-variables / -stack-list-frames reply has been parsed. */
        void onData();

        /** gdb console/log stream (defaults to {@link #onConsole}). */
        default void onGdbLog(String text) { onConsole(text); }
        /** Inferior program output (defaults to {@link #onConsole}). */
        default void onProgramOutput(String text) { onConsole(text); }
        /** A breakpoint was created/modified/removed on the gdb side. */
        default void onBreakpointChanged(BreakpointInfo info) { }
    }

    private final Process proc;
    private final OutputStream in;
    private final Listener listener;
    private final Thread readerThread;

    private volatile List<Frame> lastStack = new ArrayList<>();
    private volatile List<Var> lastVars = new ArrayList<>();
    private final Object replyLock = new byte[0];
    private volatile boolean sawStackReply, sawVarsReply;
    private final Object readyLock = new byte[0];
    private volatile boolean ready;

    private final AtomicLong tokenSeq = new AtomicLong();
    private final java.util.Map<Long, Pending> pending = new ConcurrentHashMap<>();

    /** 0 = untested, 1 = helper loaded, -1 = helper missing/unusable. */
    private volatile int rioHelper = 0;

    private static final class Pending {
        final Object lock = new byte[0];
        volatile Reply reply;
    }

    public GdbMi(List<String> command, Listener listener) throws IOException {
        this.listener = listener;
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(false);
        this.proc = pb.start();
        this.in = proc.getOutputStream();
        this.readerThread = new Thread(this::readLoop, "gdb-mi-reader");
        this.readerThread.setDaemon(true);
        this.readerThread.start();
    }

    public boolean alive() { return proc.isAlive(); }

    /** Block until gdb's MI loop has produced its first prompt, up to {@code timeoutMs}. */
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
            in.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
            in.flush();
        } catch (IOException e) {
            listener.onError("gdb write failed: " + e.getMessage());
        }
    }

    /**
     * Send {@code cmd} with a numeric token and wait for its result record.
     * Safe to call from any thread except the gdb reader thread.
     */
    public Reply request(String cmd, long timeoutMs) {
        long token = tokenSeq.incrementAndGet();
        Pending p = new Pending();
        pending.put(token, p);
        // MI token syntax is "42-command"; every command already starts with '-'.
        send(token + cmd);
        long deadline = System.currentTimeMillis() + Math.max(200, timeoutMs);
        synchronized (p.lock) {
            while (p.reply == null && System.currentTimeMillis() < deadline && alive()) {
                try { p.lock.wait(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            pending.remove(token);
            if (p.reply != null) return p.reply;
        }
        return new Reply("error", false, new Map(), "timeout: " + cmd);
    }

    // ------------------------------------------------------------- commands

    public Reply breakInsert(String file, int line) {
        return request("-break-insert " + cquote(file + ":" + line), 6000);
    }

    /** Temporary breakpoint: gdb deletes it when it is hit (run-to-cursor). */
    public Reply breakInsertTemp(String file, int line) {
        return request("-break-insert -t " + cquote(file + ":" + line), 6000);
    }

    public Reply breakInsertFunction(String function) {
        return request("-break-insert " + cquote(function), 6000);
    }

    public Reply breakDelete(int number) { return request("-break-delete " + number, 4000); }
    public Reply breakDeleteAll() {
        // MI has no "delete every breakpoint" form; ask for the table and delete each.
        Reply listed = breakList();
        Reply last = listed;
        for (BreakpointInfo info : breakpointsOf(listed)) {
            if (info.number > 0) last = breakDelete(info.number);
        }
        return last;
    }
    public Reply breakDisable(int number) { return request("-break-disable " + number, 4000); }
    public Reply breakEnable(int number) { return request("-break-enable " + number, 4000); }
    public Reply breakCondition(int number, String expr) {
        return request("-break-condition " + number + " " + cquote(expr), 4000);
    }
    public Reply breakCommands(int number, String... commands) {
        StringBuilder sb = new StringBuilder("-break-commands ").append(number);
        for (String c : commands) sb.append(' ').append(cquote(c));
        return request(sb.toString(), 4000);
    }
    public Reply breakList() { return request("-break-list", 6000); }

    public void breakInsert(String file, int line, boolean ignoredAsync) { send("-break-insert " + cquote(file + ":" + line)); }

    public void run()      { send("-exec-run"); }
    /** Run with the inferior's stdin redirected from {@code path} (a fifo, usually). */
    public void runWithStdin(String path, String args) {
        String quoted = path.replace("\\", "\\\\").replace("\"", "\\\"");
        // CLI "run < file" ignores -exec-arguments, so the arguments go in the
        // command itself: run -- a b < fifo.
        String tail = (args == null || args.isEmpty()) ? "" : " " + args;
        send("-interpreter-exec console " + cquote("run" + tail + " < \"" + quoted + "\""));
    }
    public void cont()     { send("-exec-continue"); }
    public void stepInto() { send("-exec-step"); }
    public void stepOver() { send("-exec-next"); }
    public void stepOut()  { send("-exec-finish"); }
    public void interrupt(){ send("-exec-interrupt"); }
    public Reply selectFrame(int level) { return request("-stack-select-frame " + level, 4000); }
    public Reply threadSelect(int id) { return request("-thread-select " + id, 4000); }
    public Reply threadInfo() { return request("-thread-info", 6000); }

    public Reply dataEvaluate(String expr) {
        return request("-data-evaluate-expression " + cquote(expr), 6000);
    }

    public Reply varCreate(String name, int frame, String expr) {
        String frameArg = frame < 0 ? "*" : String.valueOf(frame);
        // "-" asks gdb for an automatic variable-object name.
        String objName = "-".equals(name) ? "-" : safeName(name);
        return request("-var-create " + objName + " " + frameArg + " " + cquote(expr), 6000);
    }
    public Reply varListChildren(String name, boolean allValues) {
        return request("-var-list-children" + (allValues ? " --all-values " : " ") + safeName(name), 6000);
    }
    public Reply varUpdate(String name) { return request("-var-update --all-values " + safeName(name), 6000); }
    public Reply varDelete(String name) { return request("-var-delete " + safeName(name), 4000); }
    /** Assign a new value through an existing variable object (type-aware). */
    public Reply varAssign(String name, String value) {
        return request("-var-assign " + safeName(name) + " " + cquote(value), 6000);
    }
    /** Assign an lvalue expression (for fields/elements not backed by a var object). */
    public Reply setVar(String expr, String value) {
        return request("-interpreter-exec console " + cquote("set var " + expr + " = " + value), 6000);
    }

    // ------------------------------------------------------- object rendering

    /** True while a value looks like a raw pointer (the only shape the helper accepts). */
    public static boolean pointerValue(String value) {
        return value != null && value.matches("0x[0-9a-fA-F]+");
    }

    /** A decoded result from a rio helper call, or null when the helper is unavailable. */
    private String rioEval(String expr) {
        Reply r = dataEvaluate(expr);
        if (r == null || !r.ok) {
            // Only a missing helper disables rendering for good; a bad pointer for
            // one variable must not turn the feature off for the whole session.
            String msg = r == null ? "" : r.msg();
            if (msg.contains("No symbol") || msg.contains("Undefined command")
                    || msg.contains("not defined")) {
                rioHelper = -1;
            }
            return null;
        }
        String raw = r.map.str("value");
        if (raw == null) return null;
        String b64 = unquote(raw.trim());
        try {
            return new String(java.util.Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Class name, kind (object/array/string/null/unknown) and display text for an object pointer. */
    public RioInfo rioInfo(String ptr) {
        if (ptr == null || ptr.isEmpty() || rioHelper < 0) return null;
        String text = rioEval("$rio_info((void*)" + ptr + ")");
        if (text == null) return null;
        rioHelper = 1;
        String[] parts = text.split("\u0001", -1);
        if (parts.length < 3) return null;
        return new RioInfo(parts[0], parts[1], parts[2]);
    }

    /** Instance fields (objects) or elements (arrays) for an object pointer. */
    public List<RioField> rioFields(String ptr) {
        if (ptr == null || ptr.isEmpty() || rioHelper < 0) return new ArrayList<>();
        String text = rioEval("$rio_fields((void*)" + ptr + ")");
        if (text == null) return new ArrayList<>();
        rioHelper = 1;
        List<RioField> out = new ArrayList<>();
        if (text.isEmpty() || text.startsWith("[rio error")) return out;
        for (String row : text.split("\u0002", -1)) {
            if (row.isEmpty()) continue;
            String[] c = row.split("\u0001", -1);
            if (c.length < 6) continue;
            long offset = -1;
            if (c.length >= 7) {
                try { offset = Long.parseLong(c[6].trim()); } catch (NumberFormatException ignored) { }
            }
            out.add(new RioField(c[0], c[1], c[2], c[3], c[4], c[5], offset));
        }
        return out;
    }

    /** The bundled gdb helper, resolved from the class path or a dev tree. */
    public static String helperPath() {
        String env = System.getenv("RIO_GDB_HELPER");
        if (env != null && !env.isEmpty() && java.nio.file.Files.exists(java.nio.file.Path.of(env))) return env;
        try {
            java.net.URL location = GdbMi.class.getProtectionDomain().getCodeSource().getLocation();
            if (location != null) {
                java.nio.file.Path base = java.nio.file.Path.of(location.toURI());
                java.nio.file.Path candidate = java.nio.file.Files.isDirectory(base)
                        ? base.resolve("rio_gdb.py")
                        : base.getParent() == null ? null : base.getParent().resolve("rio_gdb.py");
                if (candidate != null && java.nio.file.Files.exists(candidate)) return candidate.toString();
            }
        } catch (Exception ignored) { }
        for (String p : new String[]{"out/rio_gdb.py", "rio-apps/src/rio/apps/rio_gdb.py"}) {
            if (java.nio.file.Files.exists(java.nio.file.Path.of(p))) return p;
        }
        return "";
    }

    // --------------------------------------------------------------- parsing replies

    /** Frames from a {@code -stack-list-frames} reply. */
    public static List<Frame> framesOf(Reply r) {
        List<Frame> out = new ArrayList<>();
        if (r == null || r.map == null) return out;
        List<Object> stack = r.map.list("stack");
        if (stack == null) return out;
        for (Object o : stack) {
            if (!(o instanceof Map)) continue;
            Map f = (Map) o;
            out.add(new Frame(intOr(f.str("level"), 0), orEmpty(f.str("func")),
                    orEmpty(f.str("file")), intOr(f.str("line"), -1)));
        }
        return out;
    }

    /** Variables from a {@code -stack-list-variables --simple-values} reply. */
    public static List<Var> varsOf(Reply r) {
        List<Var> out = new ArrayList<>();
        if (r == null || r.map == null) return out;
        List<Object> vars = r.map.list("variables");
        if (vars == null) return out;
        for (Object o : vars) {
            if (!(o instanceof Map)) continue;
            Map v = (Map) o;
            out.add(new Var(orEmpty(v.str("name")), v.str("value") == null ? "" : v.str("value"),
                    orEmpty(v.str("type"))));
        }
        return out;
    }

    /** The single breakpoint from a {@code -break-insert} reply, or null. */
    public static BreakpointInfo singleBreakpoint(Reply r) {
        if (r == null || r.map == null) return null;
        Map b = r.map.tuple("bkpt");
        return b == null ? null : infoOfFull(b);
    }

    /** Breakpoints from a {@code -break-list} reply. */
    public static List<BreakpointInfo> breakpointsOf(Reply r) {
        List<BreakpointInfo> out = new ArrayList<>();
        if (r == null || r.map == null) return out;
        Map table = r.map.tuple("BreakpointTable");
        if (table == null) return out;
        // The MI reply stores rows under "body"; older gdb builds used "tbl".
        List<Object> rows = table.list("body");
        if (rows == null) rows = table.list("tbl");
        if (rows == null) return out;
        for (Object row : rows) {
            Map bkpt = null;
            if (row instanceof Map) bkpt = (Map) row;
            else if (row instanceof List) {
                for (Object o : (List<?>) row) {
                    if (o instanceof Map) { bkpt = (Map) o; break; }
                }
            }
            if (bkpt == null) continue;
            if (bkpt.tuple("bkpt") != null) bkpt = bkpt.tuple("bkpt");
            out.add(infoOfFull(bkpt));
        }
        return out;
    }

    private static boolean isVerified(Map b) {
        String v = b.str("verified");
        // gdb omits "verified" for verified breakpoints and says verified="n" otherwise.
        return v == null || !"n".equals(v);
    }

    /** Children from a {@code -var-list-children} reply. */
    public static List<VarChild> varChildrenOf(Reply r) {
        List<VarChild> out = new ArrayList<>();
        if (r == null || r.map == null) return out;
        List<Object> children = r.map.list("children");
        if (children == null) return out;
        for (Object o : children) {
            Map v = asTuple(o);
            if (v == null) continue;
            out.add(new VarChild(v.str("name"), v.str("exp"), v.str("value"),
                    v.str("type"), intOr(v.str("numchild"), 0)));
        }
        return out;
    }

    /** A {@code -var-create} reply as a root variable. */
    public static Var varOf(Reply r) {
        if (r == null || r.map == null || !r.ok) return null;
        return new Var(orEmpty(r.map.str("name")), orEmpty(r.map.str("value")),
                orEmpty(r.map.str("type")), intOr(r.map.str("numchild"), 0));
    }

    /** Threads from a {@code -thread-info} reply. */
    public static List<ThreadInfo> threadsOf(Reply r) {
        List<ThreadInfo> out = new ArrayList<>();
        if (r == null || r.map == null) return out;
        int current = intOr(r.map.str("current-thread-id"), -1);
        List<Object> threads = r.map.list("threads");
        if (threads == null) return out;
        for (Object o : threads) {
            Map t = asTuple(o);
            if (t == null) continue;
            Map frame = t.tuple("frame");
            out.add(new ThreadInfo(intOr(t.str("id"), -1), intOr(t.str("target-id"), -1),
                    t.str("state"), t.str("name"),
                    frame == null ? "" : orEmpty(frame.str("func")),
                    frame == null ? "" : orEmpty(frame.str("file")),
                    frame == null ? -1 : intOr(frame.str("line"), -1),
                    intOr(t.str("id"), -1) == current));
        }
        return out;
    }

    /** Unwrap gdb's occasional "one-element list containing a tuple" shape. */
    private static Map asTuple(Object o) {
        if (o instanceof Map) return (Map) o;
        if (o instanceof List) {
            for (Object inner : (List<?>) o) if (inner instanceof Map) return (Map) inner;
        }
        return null;
    }

    private static BreakpointInfo infoOfFull(Map b) {
        return new BreakpointInfo(
                intOr(b.str("number"), -1),
                orEmpty(b.str("file")), orEmpty(b.str("fullname")), orEmpty(b.str("func")),
                orEmpty(b.str("cond")), orEmpty(b.str("addr")),
                intOr(b.str("line"), -1),
                !"n".equals(b.str("enabled")), isVerified(b),
                intOr(b.str("hit-count"), -1));
    }

    // ---- statistical sampling profiler support ----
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
     */
    public java.util.Map<String, Integer> sampleProfile(long durationMs, long intervalMs) {
        java.util.Map<String, Integer> hits = new LinkedHashMap<>();
        send("-gdb-set mi-async on");
        send("-exec-run");
        long end = System.currentTimeMillis() + durationMs;
        while (System.currentTimeMillis() < end && alive() && !exitedFlag) {
            try { Thread.sleep(intervalMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            if (exitedFlag) break;
            synchronized (stopLatch) { stopped = false; }
            send("-exec-interrupt");
            if (!awaitStop(1000)) break;
            if (exitedFlag) break;
            Reply r = request("-stack-list-frames", 3000);
            String where = topJavaFrame(framesOf(r));
            if (where != null) hits.merge(where, 1, Integer::sum);
            send("-exec-continue");
        }
        return hits;
    }

    private volatile boolean exitedFlag;

    private static String topJavaFrame(List<Frame> frames) {
        for (Frame f : frames) {
            if (f.file != null && f.file.endsWith(".java") && f.func != null && !f.func.isEmpty()) {
                return f.func;
            }
        }
        return frames.isEmpty() ? null : frames.get(0).func;
    }

    /** Request the current stack; returns the frames from the matching reply. */
    public List<Frame> stack() {
        Reply r = request("-stack-list-frames", 5000);
        List<Frame> frames = framesOf(r);
        if (!frames.isEmpty()) cacheStack(frames);
        return frames;
    }

    /** Request locals+args for the current frame. */
    public List<Var> variables() {
        Reply r = request("-stack-list-variables --simple-values", 5000);
        List<Var> vars = varsOf(r);
        if (!vars.isEmpty()) cacheVars(vars);
        return vars;
    }

    public void quit() {
        send("-gdb-exit");
        try { if (!proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) proc.destroy(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); proc.destroy(); }
        proc.destroy();
    }

    public List<Frame> cachedStack() {
        synchronized (replyLock) { return new ArrayList<>(lastStack); }
    }
    public List<Var> cachedVars() {
        synchronized (replyLock) { return new ArrayList<>(lastVars); }
    }

    private void cacheStack(List<Frame> frames) {
        synchronized (replyLock) { lastStack = new ArrayList<>(frames); sawStackReply = true; replyLock.notifyAll(); }
    }
    private void cacheVars(List<Var> vars) {
        synchronized (replyLock) { lastVars = new ArrayList<>(vars); sawVarsReply = true; replyLock.notifyAll(); }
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
        failPending("gdb terminated");
        listener.onExited("gdb terminated");
    }

    private void failPending(String reason) {
        for (java.util.Map.Entry<Long, Pending> e : pending.entrySet()) {
            Pending p = e.getValue();
            synchronized (p.lock) { p.reply = new Reply("error", false, new Map(), reason); p.lock.notifyAll(); }
        }
    }

    private void handleLine(String raw) {
        try {
            long token = 0;
            String line = raw;
            int digits = 0;
            while (digits < raw.length() && Character.isDigit(raw.charAt(digits))) digits++;
            if (digits > 0 && digits < raw.length() && "^+*=@&~".indexOf(raw.charAt(digits)) >= 0) {
                token = Long.parseLong(raw.substring(0, digits));
                line = raw.substring(digits);
            }
            handleLineUnsafe(line, token);
        } catch (RuntimeException e) {
            listener.onConsole("[mi-parse-error] " + e + " on: " + raw + "\n");
        }
    }

    private void handleLineUnsafe(String line, long token) {
        if (line.isEmpty()) return;
        if (line.equals("(gdb)") || line.equals("(gdb) ")) { markReady(); return; }
        char c = line.charAt(0);
        String rest = line.substring(1);
        switch (c) {
            case '~':   // console stream
                listener.onGdbLog(unquote(rest));
                break;
            case '@':   // target stream
                listener.onConsole(unquote(rest));
                break;
            case '&':   // log stream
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
                handleResult(kind, body, token);
                break;
            }
            case '=': { // notify async: breakpoint-modified, library-loaded, ...
                int comma = rest.indexOf(',');
                String kind = comma < 0 ? rest : rest.substring(0, comma);
                String body = comma < 0 ? "" : rest.substring(comma + 1);
                if (kind.startsWith("breakpoint-")) handleBreakpointNotify(kind, body);
                break;
            }
            default:
                // A bare line (not prefixed) is the inferior's own stdout.
                listener.onProgramOutput(line + "\n");
        }
    }

    private void handleBreakpointNotify(String kind, String body) {
        Map m = parseTuple("{" + body + "}");
        Map b = m.tuple("bkpt");
        if (b == null) return;
        BreakpointInfo info = infoOfFull(b);
        if ("breakpoint-deleted".equals(kind)) {
            info = new BreakpointInfo(info.number, info.file, info.fullname, info.func,
                    info.condition, info.addr, info.line, false, false, info.hitCount);
        }
        listener.onBreakpointChanged(info);
    }

    private void handleStopped(String body) {
        Map m = parseTuple("{" + body + "}");
        String reason = m.str("reason");
        int threadId = intOr(m.str("thread-id"), -1);
        int bkptno = intOr(m.str("bkptno"), -1);
        String signal = orEmpty(m.str("signal-name"));
        String signalMeaning = orEmpty(m.str("signal-meaning"));
        String exitCode = orEmpty(m.str("exit-code"));
        if (reason != null && reason.startsWith("exited")) {
            exitedFlag = true; signalStop();
            String detail = reason + (exitCode.isEmpty() ? "" : " (" + exitCode + ")");
            listener.onExited(detail);
            return;
        }
        Map frame = m.tuple("frame");
        String func = frame == null ? "" : orEmpty(frame.str("func"));
        String file = frame == null ? "" : orEmpty(frame.str("file"));
        String full = frame == null ? "" : orEmpty(frame.str("fullname"));
        int line = frame == null ? -1 : intOr(frame.str("line"), -1);
        signalStop();
        listener.onStopped(new Stop(reason == null ? "stopped" : reason, func, file, full, line,
                threadId, bkptno, signal, signalMeaning, exitCode));
    }

    private void handleResult(String kind, String body, long token) {
        Map m = parseTuple("{" + body + "}");
        if ("error".equals(kind)) {
            if (token > 0) {
                complete(token, new Reply(kind, false, m, body));
            } else {
                listener.onError(orEmpty(m.str("msg")));
            }
            return;
        }
        if ("done".equals(kind)) {
            List<Object> stack = m.list("stack");
            if (stack != null) {
                List<Frame> frames = new ArrayList<>();
                for (Object o : stack) {
                    if (!(o instanceof Map)) continue;
                    Map f = (Map) o;
                    frames.add(new Frame(intOr(f.str("level"), 0), orEmpty(f.str("func")),
                            orEmpty(f.str("file")), orEmpty(f.str("fullname")), intOr(f.str("line"), -1)));
                }
                cacheStack(frames);
                listener.onData();
            }
            List<Object> vars = m.list("variables");
            if (vars != null) {
                List<Var> out = new ArrayList<>();
                for (Object o : vars) {
                    if (!(o instanceof Map)) continue;
                    Map v = (Map) o;
                    out.add(new Var(orEmpty(v.str("name")), v.str("value") == null ? "" : v.str("value"),
                            orEmpty(v.str("type"))));
                }
                cacheVars(out);
                listener.onData();
            }
        }
        if (token > 0) complete(token, new Reply(kind, "done".equals(kind) || "running".equals(kind)
                || "exit".equals(kind) || "connected".equals(kind), m, body));
    }

    private void complete(long token, Reply reply) {
        Pending p = pending.get(token);
        if (p == null) return;
        synchronized (p.lock) { p.reply = reply; p.lock.notifyAll(); }
    }

    // --------------------------------------------------- tiny MI value parser

    /** A parsed MI tuple ({k=v,...}); values are String, Map, or List<Object>. */
    static final class Map {
        final LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        String str(String k)  { Object o = m.get(k); return o instanceof String ? (String) o : null; }
        Map tuple(String k)   { Object o = m.get(k); return o instanceof Map ? (Map) o : null; }
        @SuppressWarnings("unchecked")
        List<Object> list(String k) { Object o = m.get(k); return o instanceof List ? (List<Object>) o : null; }
    }

    private int pos;
    private String src;

    /** Parse a top-level tuple string "{...}" into a Map. Reader-thread only. */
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
            int save = pos;
            int k = pos;
            while (k < src.length() && "={[\"],".indexOf(src.charAt(k)) < 0) k++;
            if (k < src.length() && src.charAt(k) == '=') pos = k + 1;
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

    /** MI C-string quoting. */
    public static String cquote(String s) {
        if (s == null) s = "";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default: sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    private static String safeName(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '_') sb.append(c);
            else sb.append('_');
        }
        return sb.length() == 0 ? "_rio" : sb.toString();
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
