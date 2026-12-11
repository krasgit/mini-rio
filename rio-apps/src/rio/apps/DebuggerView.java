package rio.apps;

import rio.ui.ActionList;
import rio.ui.Box;
import rio.ui.Button;
import rio.ui.Label;
import rio.ui.TextBlock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Reusable gdb-backed debugger panel. {@link DebuggerApp} hosts one of these
 * per window; IdeApp can embed the same view in its workbench.
 */
public class DebuggerView implements View {

    private final DebuggerApp.Toolchain tc;
    private Path projectDir;
    private String mainClass;

    private DebuggerApp.LineListener lineListener;
    private Host host;

    private final Map<String, Set<Integer>> breakpoints = new java.util.HashMap<>();

    private GdbMi gdb;
    private volatile String status = "idle";
    private volatile String stopLoc = "";
    /** Just-My-Code: while > 0, a step-into stop in a runtime frame is finished back to Java code. */
    private volatile boolean steppingInto = false;
    private volatile int userFrameBudget = 0;
    private static final int MAX_USER_FRAME_SKIPS = 20;
    private final StringBuilder console = new StringBuilder();

    private Label statusLabel;
    private TextBlock localsBlock;
    private ActionList stackList;
    private TextBlock consoleBlock;

    public DebuggerView(DebuggerApp.Toolchain tc, Path projectDir, String mainClass) {
        this.tc = tc;
        this.projectDir = projectDir;
        this.mainClass = mainClass;
    }

    public void setLineListener(DebuggerApp.LineListener l) { this.lineListener = l; }

    /** Point this view at another project/main class, resetting any live debug session. */
    public void setTarget(Path projectDir, String mainClass) {
        Path dir = projectDir == null ? this.projectDir : projectDir;
        String main = mainClass == null || mainClass.isEmpty() ? this.mainClass : mainClass;
        if (dir == null || main == null) return;
        if (dir.equals(this.projectDir) && main.equals(this.mainClass)) return;
        if (gdb != null) { gdb.quit(); gdb = null; }
        this.projectDir = dir;
        this.mainClass = main;
        steppingInto = false;
        userFrameBudget = 0;
        status = "idle";
        stopLoc = "";
        synchronized (console) { console.setLength(0); }
        pushLine("", -1);
        pushUpdate();
    }

    /** Replace the breakpoint set (source-file simple name -> 1-based lines) and push to gdb if running. */
    public void setBreakpoints(Map<String, Set<Integer>> bps) {
        breakpoints.clear();
        for (Map.Entry<String, Set<Integer>> e : bps.entrySet()) {
            HashSet<Integer> copy = new HashSet<Integer>();
            copy.addAll(e.getValue());
            breakpoints.put(simpleName(e.getKey()), copy);
        }
        if (gdb != null && gdb.alive()) applyBreakpoints();
    }

    @Override public String id() { return "debug"; }
    @Override public String title() { return "Debugger"; }

    @Override
    public void mount(Host host) { this.host = host; }

    @Override
    public void build(Box root, Host host) {
        this.host = host;
        root.gap(6);
        root.style("padding", "8px");

        statusLabel = new Label(0, 0, "debugger: idle");

        Button run = new Button(0, 0, "Build & Run", () -> {
            new Thread(new Runnable() { @Override public void run() { buildAndRun(); } }).start();
        });
        Button cont = new Button(0, 0, "Continue", this::doContinue);
        Button step = new Button(0, 0, "Step Into", this::doStep);
        Button next = new Button(0, 0, "Next", this::doNext);
        Button stepOut = new Button(0, 0, "Step Out", this::doStepOut);
        Button stop = new Button(0, 0, "Stop", this::doStop);

        Box row1 = new Box("row", 6);
        row1.add(run, 1);
        row1.add(cont, 1);
        row1.add(step, 1);

        Box row2 = new Box("row", 6);
        row2.add(next, 1);
        row2.add(stepOut, 1);
        row2.add(stop, 1);

        localsBlock = new TextBlock(0, 0, 60, 8, "");
        localsBlock.style("width", "100%").style("height", "auto").style("min-height", "0");

        stackList = new ActionList(0, 0, 60, 6);
        stackList.style("width", "100%").style("height", "auto").style("min-height", "0");

        consoleBlock = new TextBlock(0, 0, 70, 10, "");
        consoleBlock.style("width", "100%").style("height", "auto").style("min-height", "0");

        root.add(statusLabel, 0);
        root.add(row1, 0);
        root.add(row2, 0);
        root.add(new Label(0, 0, "Next: next line  |  Step Into: enter call"), 0);
        root.add(new Label(0, 0, "Step Out: finish method  |  Continue: next breakpoint"), 0);
        root.add(new Label(0, 0, "locals:"), 0);
        root.add(localsBlock, 3);
        root.add(new Label(0, 0, "call stack:"), 0);
        root.add(stackList, 2);
        root.add(new Label(0, 0, "console:"), 0);
        root.add(consoleBlock, 2);

        refreshWidgets();
    }

    @Override
    public void beforeDescribe() {
        refreshWidgets();
    }

    @Override
    public void unmount() {
        if (gdb != null) {
            gdb.quit();
            gdb = null;
        }
    }

    // --------------------------------------------------------------- controls

    private void buildAndRun() {
        appendConsole("[build] compiling " + mainClass + " ...\n");
        status = "building";
        pushUpdate();
        String problem = toolchainProblemForBuild();
        if (problem != null) {
            status = "build failed";
            appendConsole("[build] FAILED:\n" + problem + "\n");
            toast("build failed", "error");
            pushUpdate();
            return;
        }
        String binary;
        try {
            binary = compile();
        } catch (BuildException e) {
            status = "build failed";
            appendConsole("[build] FAILED:\n" + e.getMessage() + "\n");
            toast("build failed", "error");
            pushUpdate();
            return;
        }
        appendConsole("[build] ok: " + binary + "\n[gdb] launching ...\n");
        startGdb(binary);
    }

    private void startGdb(String binary) {
        if (gdb != null) gdb.quit();
        String problem = toolchainProblemForDebug();
        if (problem != null) {
            status = "gdb launch failed";
            appendConsole("[gdb] " + problem + "\n");
            toast("gdb missing", "error");
            pushUpdate();
            return;
        }
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(tc.gdb);
            cmd.add("--interpreter=mi2");
            cmd.add("--nx");
            cmd.add("-iex"); cmd.add("set debuginfod enabled off");
            cmd.add(binary);
            gdb = new GdbMi(cmd, new GdbMi.Listener() {
                @Override public void onStopped(GdbMi.Stop s) { handleStop(s); }
                @Override public void onRunning() { status = "running"; stopLoc = ""; pushLine("", -1); pushUpdate(); }
                @Override public void onExited(String detail) {
                    steppingInto = false; userFrameBudget = 0;
                    status = "exited (" + detail + ")"; stopLoc = "";
                    pushLine("", -1); appendConsole("[gdb] " + detail + "\n"); pushUpdate();
                }
                @Override public void onConsole(String text) { appendConsole(text); pushUpdate(); }
                @Override public void onError(String msg) {
                    steppingInto = false; userFrameBudget = 0;
                    appendConsole("[gdb error] " + msg + "\n"); pushUpdate();
                }
                @Override public void onData() { pushUpdate(); }
            });
        } catch (IOException e) {
            status = "gdb launch failed";
            appendConsole("[gdb] cannot start: " + e.getMessage() + "\n");
            pushUpdate();
            return;
        }
        gdb.awaitReady(5000);
        gdb.send("-gdb-set mi-async off");
        applyBreakpoints();
        status = "starting";
        gdb.run();
        pushUpdate();
    }

    private void applyBreakpoints() {
        if (gdb == null) return;
        gdb.send("-break-delete");
        for (Map.Entry<String, Set<Integer>> e : breakpoints.entrySet()) {
            for (int line : e.getValue()) gdb.breakInsert(e.getKey(), line);
        }
    }

    private void handleStop(GdbMi.Stop s) {
        // Step Into should not strand the user in the C runtime (e.g. mini_alloc_class):
        // finish those frames automatically until a .java frame is reached.
        if (steppingInto && userFrameBudget > 0) {
            userFrameBudget--;
            if (!isUserFrame(s) && !isRootFrame(s)) {
                appendConsole("[gdb] step into: skipped runtime frame " + describeStop(s) + "\n");
                if (gdb != null && gdb.alive()) { gdb.send("-exec-finish"); return; }
            }
        }
        steppingInto = false;
        userFrameBudget = 0;
        status = "stopped: " + s.reason;
        stopLoc = describeStop(s);
        appendConsole("[stopped] " + s.reason + " at " + stopLoc + "\n");
        pushLine(s.fullname.isEmpty() ? s.file : s.fullname, s.line);
        if (gdb != null) { gdb.send("-stack-list-variables --simple-values"); gdb.send("-stack-list-frames"); }
        pushUpdate();
    }

    private static boolean isUserFrame(GdbMi.Stop s) {
        return s.file != null && s.file.endsWith(".java");
    }

    /** Frames with no caller to finish back to. */
    private static boolean isRootFrame(GdbMi.Stop s) {
        return "main".equals(s.func) || "__libc_start_main".equals(s.func);
    }

    private static String describeStop(GdbMi.Stop s) {
        String where = s.file == null || s.file.isEmpty() ? s.func : simpleName(s.file) + ":" + s.line;
        return where;
    }

    private void doContinue() { if (requireStopped("continue")) { steppingInto = false; gdb.cont(); } }
    private void doStep() {
        if (!requireStopped("step into")) return;
        steppingInto = true;
        userFrameBudget = MAX_USER_FRAME_SKIPS;
        gdb.stepInto();
    }
    private void doNext()     { if (requireStopped("next")) { steppingInto = false; gdb.stepOver(); } }
    private void doStepOut()  { if (requireStopped("step out")) { steppingInto = false; gdb.stepOut(); } }
    private void doStop() {
        steppingInto = false;
        userFrameBudget = 0;
        if (gdb != null) { gdb.quit(); gdb = null; }
        status = "idle"; stopLoc = "";
        pushLine("", -1);
        appendConsole("[gdb] stopped by user\n");
        pushUpdate();
    }

    /** Step/continue commands are only valid while the debuggee is stopped and gdb is alive. */
    private boolean isStopped() {
        return gdb != null && gdb.alive() && status.startsWith("stopped");
    }

    private boolean requireStopped(String action) {
        if (isStopped()) return true;
        String state = gdb == null || !gdb.alive() ? "not running" : status;
        appendConsole("[gdb] " + action + " ignored: debuggee is not stopped (status: " + state + ")\n");
        pushUpdate();
        return false;
    }

    private void pushLine(String file, int line) {
        if (lineListener != null) lineListener.onDebugLine(file, line);
    }

    // --------------------------------------------------------------- compile

    private String compile() throws BuildException {
        Path src = projectDir.resolve("src");
        Path out = projectDir.resolve("out");
        List<String> javaFiles = new ArrayList<>();
        if (Files.isDirectory(src)) collectJava(src, javaFiles);
        if (javaFiles.isEmpty()) throw new BuildException("no .java files under " + src);

        List<String> cmd = new ArrayList<>();
        cmd.add(tc.java);
        cmd.add("-cp");
        cmd.add(tc.compilerClasspath());
        cmd.add("-Dkava.root=" + tc.kavaRoot);
        cmd.add("mini.MiniCompiler");
        cmd.add("--target"); cmd.add("x86-64");
        cmd.add("--runtime"); cmd.add("static");
        cmd.add("--gc"); cmd.add("marksweep");
        cmd.add("--corelib"); cmd.add(tc.corelib);
        cmd.add("--main"); cmd.add(mainClass);
        cmd.add("--no-opt");
        cmd.add("-sourcepath"); cmd.add(src.toString());
        cmd.add("-d"); cmd.add(out.toString());
        cmd.addAll(javaFiles);

        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            Process p = pb.start();
            String stdout = readAll(p.getInputStream());
            String stderr = readAll(p.getErrorStream());
            String log = stdout + (stderr.isEmpty() ? "" : "\n" + stderr);
            boolean done = p.waitFor(60, TimeUnit.SECONDS);
            if (!done) { p.destroyForcibly(); throw new BuildException("compiler timed out\n" + log); }
            if (p.exitValue() != 0) throw new BuildException("compiler exit " + p.exitValue() + "\n" + log);
        } catch (IOException e) {
            throw new BuildException("cannot run compiler: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BuildException("interrupted");
        }
        Path binary = out.resolve(mainClass);
        if (!Files.exists(binary)) throw new BuildException("expected binary not produced: " + binary);
        return binary.toString();
    }

    // --------------------------------------------------------------- UI glue

    private void appendConsole(String text) {
        synchronized (console) {
            console.append(text);
            if (console.length() > 20000) {
                String tail = console.toString().substring(console.length() - 16000);
                console.setLength(0);
                console.append(tail);
            }
        }
    }

    private void refreshWidgets() {
        if (statusLabel != null) {
            statusLabel.setText("debugger: " + status + (stopLoc.isEmpty() ? "" : "  @ " + stopLoc));
        }
        if (localsBlock != null) localsBlock.setText(localsText());
        if (stackList != null) stackList.setItems(stackItems());
        if (consoleBlock != null) {
            synchronized (console) { consoleBlock.setText(console.toString()); }
        }
    }

    private void pushUpdate() {
        refreshWidgets();
        if (host != null) host.repaint();
    }

    private String localsText() {
        if (!isStopped()) return "(not stopped)";
        List<GdbMi.Var> vars = gdb.cachedVars();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < vars.size(); i++) sb.append(vars.get(i).name).append(" = ").append(vars.get(i).value).append('\n');
        return sb.length() == 0 ? "(no locals)" : sb.toString();
    }

    private List<ActionList.Item> stackItems() {
        List<ActionList.Item> items = new ArrayList<>();
        if (isStopped()) {
            List<GdbMi.Frame> fr = gdb.cachedStack();
            for (int i = 0; i < fr.size(); i++) {
                GdbMi.Frame f = fr.get(i);
                String loc = f.file.isEmpty() ? f.func : simpleName(f.file) + ":" + f.line;
                items.add(ActionList.Item.plain("#" + f.level, "#" + f.level + "  " + demangle(f.func) + "  (" + loc + ")"));
            }
        }
        return items;
    }

    private void toast(String text, String kind) {
        if (host != null) host.toast(text, kind);
    }

    private String toolchainProblemForBuild() {
        StringBuilder sb = new StringBuilder();
        if (tc == null) return "toolchain is not configured";
        if (tc.java == null || tc.java.isEmpty() || !Files.exists(Path.of(tc.java))) {
            sb.append("- java not found (set JAVA_HOME or install JDK)\n");
        }
        if (tc.compilerJar == null || tc.compilerJar.isEmpty() || !Files.exists(Path.of(tc.compilerJar))) {
            sb.append("- mini-compiler jar not found (set MINI_HOME to the dist and source $MINI_HOME/env)\n");
        }
        if (tc.corelib == null || tc.corelib.isEmpty() || !Files.isDirectory(Path.of(tc.corelib))) {
            sb.append("- corelib not found (set MINI_HOME to the dist and source $MINI_HOME/env)\n");
        }
        if (tc.kavaRoot == null || tc.kavaRoot.isEmpty()) {
            sb.append("- kava root is empty (set MINI_HOME to the dist)\n");
        }
        if (sb.length() == 0) return null;
        return "missing toolchain configuration:\n" + sb;
    }

    private String toolchainProblemForDebug() {
        if (tc == null) return "toolchain is not configured";
        if (tc.gdb == null || tc.gdb.isEmpty() || !Files.exists(Path.of(tc.gdb))) {
            return "gdb not found (install gdb or set toolchain path)";
        }
        return null;
    }

    // --------------------------------------------------------------- helpers

    private static String simpleName(String path) {
        if (path == null) return "";
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static String demangle(String sym) {
        if (sym == null || sym.isEmpty()) return "?";
        int cut = indexOfMarker(sym, "_c_");
        String head = cut > 0 ? sym.substring(0, cut) : sym;
        int lastUnderscore = head.lastIndexOf('_');
        if (lastUnderscore > 0) return head.substring(0, lastUnderscore) + "." + head.substring(lastUnderscore + 1);
        return head;
    }

    private static int indexOfMarker(String s, String needle) {
        int n = needle.length();
        for (int i = 0; i + n <= s.length(); i++) {
            boolean match = true;
            for (int j = 0; j < n; j++) {
                if (s.charAt(i + j) != needle.charAt(j)) { match = false; break; }
            }
            if (match) return i;
        }
        return -1;
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = in.read(chunk)) != -1) buf.write(chunk, 0, n);
        return buf.toString(StandardCharsets.UTF_8);
    }

    private static void collectJava(Path dir, List<String> out) {
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                if (Files.isDirectory(p)) collectJava(p, out);
                else if (p.toString().endsWith(".java")) out.add(p.toString());
            }
        } catch (IOException ignored) { }
    }

    private static final class BuildException extends Exception {
        BuildException(String m) { super(m); }
    }
}
