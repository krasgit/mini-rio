package rio.apps;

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
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import mini.platform.Sys;

/**
 * Reusable Agents panel: GC monitor, sampling profiler, and tracer.
 * {@link AgentsApp} hosts one per window; IdeApp can embed it in a dock.
 */
public class AgentsView implements View {

    private final DebuggerApp.Toolchain tc;
    private final Path workspaceRoot;
    private Host host;

    private Label gcLabel;
    private TextBlock profBlock;
    private TextBlock traceBlock;

    private volatile boolean monitoring;
    private volatile String profStatus = "idle";
    private final StringBuilder hotspots = new StringBuilder();
    private volatile String traceStatus = "idle";
    private final StringBuilder traceLog = new StringBuilder();

    public AgentsView(DebuggerApp.Toolchain tc, Path workspaceRoot) {
        this.tc = tc;
        this.workspaceRoot = workspaceRoot;
    }

    @Override public String id() { return "agents"; }
    @Override public String title() { return "Agents"; }

    @Override
    public void mount(Host host) { this.host = host; }

    @Override
    public void build(Box root, Host host) {
        this.host = host;
        root.gap(6);
        root.style("padding", "8px");

        gcLabel = new Label(0, 0, gcText());
        Button start = new Button(0, 0, "Start", this::startMonitor);
        Button stop = new Button(0, 0, "Stop", () -> { monitoring = false; setGc(); });
        Box gcRow = new Box("row", 6);
        gcRow.add(start, 1);
        gcRow.add(stop, 1);

        Button profile = new Button(0, 0, "Profile", this::profileAsync);

        profBlock = new TextBlock(0, 0, 70, 8, "(no samples yet)");
        profBlock.style("width", "100%").style("height", "auto").style("min-height", "0");

        Button traced = new Button(0, 0, "Run traced", this::traceAsync);

        traceBlock = new TextBlock(0, 0, 70, 8, "(run a project built with @Trace)");
        traceBlock.style("width", "100%").style("height", "auto").style("min-height", "0");

        root.add(new Label(0, 0, "GC monitor (server runtime)"), 0);
        root.add(gcLabel, 0);
        root.add(gcRow, 0);
        root.add(new Label(0, 0, "Profiler (sampling; auto-creates .playground sample)"), 0);
        root.add(profile, 0);
        root.add(profBlock, 3);
        root.add(new Label(0, 0, "Tracer (@Trace output; auto-creates .playground sample)"), 0);
        root.add(traced, 0);
        root.add(traceBlock, 3);
    }

    @Override
    public void beforeDescribe() {
        if (gcLabel != null) gcLabel.setText(gcText());
    }

    @Override
    public void unmount() {
        monitoring = false;
    }

    // ---------------------------------------------------------------- GC monitor

    private void startMonitor() {
        if (monitoring) return;
        monitoring = true;
        new Thread(new Runnable() {
            @Override public void run() {
                while (monitoring) {
                    setGc();
                    try { Thread.sleep(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
            }
        }).start();
    }

    private String gcText() {
        try {
            long col = Sys.gcCollections();
            long com = Sys.gcCommitted();
            long max = Sys.gcHeapMax();
            int kind = Sys.gcKind();
            String name = kind == 1 ? "marksweep" : kind == 2 ? "semispace" : "nogc";
            return "collector=" + name + "  collections=" + col
                    + "  committed=" + mb(com) + "  heapMax=" + mb(max)
                    + (monitoring ? "  [live]" : "");
        } catch (Throwable e) {
            // The JVM-hosted server has the corelib's Sys class but not the native
            // runtime behind it; show why instead of tearing down the session.
            monitoring = false;
            return "GC monitor unavailable (run the native server to read runtime GC stats)";
        }
    }

    private void setGc() {
        if (gcLabel != null) gcLabel.setText(gcText());
        if (host != null) host.repaint();
    }

    private static String mb(long bytes) { return (bytes / (1024 * 1024)) + "M"; }

    // ---------------------------------------------------------------- profiler

    /** Shared guard: without a compiler jar the build would hang on a null classpath. */
    private boolean toolchainReady(String who, boolean profiler) {
        if (tc != null && tc.usable()) return true;
        String msg = "[" + who + "] compiler toolchain not found; "
                + "start the server with MINI_HOME pointing at a mini-compiler dist\n";
        if (profiler) setHotspots(msg); else setTrace(msg);
        return false;
    }

    private void profileAsync() {
        new Thread(new Runnable() {
            @Override public void run() { profile(); }
        }).start();
    }

    private void profile() {
        if (!toolchainReady("profiler", true)) return;
        Path project = PlaygroundProject.dir(workspaceRoot);
        String note = "";
        try {
            if (PlaygroundProject.ensure(workspaceRoot)) {
                note = "[profiler] no .playground project; created sample at " + project + "\n";
            }
        } catch (IOException e) {
            profStatus = "error";
            setHotspots("[profiler] cannot prepare " + project + ": " + e.getMessage());
            return;
        }
        profStatus = "building";
        setHotspots(note + "[profiler] compiling project ...\n");
        String binary;
        try {
            binary = compile(project);
        } catch (RunException e) {
            setHotspots(note + "[profiler] build failed:\n" + e.getMessage());
            return;
        } catch (RuntimeException e) {
            setHotspots(note + "[profiler] build failed: " + e);
            return;
        }
        profStatus = "sampling";
        setHotspots(note + "[profiler] sampling " + binary + " for ~3s ...\n");
        GdbMi g;
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(tc.gdb); cmd.add("--interpreter=mi2"); cmd.add("--nx");
            cmd.add("-iex"); cmd.add("set debuginfod enabled off");
            cmd.add(binary);
            g = new GdbMi(cmd, new GdbMi.Listener() {
                @Override public void onStopped(GdbMi.Stop s) { }
                @Override public void onRunning() { }
                @Override public void onExited(String d) { }
                @Override public void onConsole(String t) { }
                @Override public void onError(String m) { }
                @Override public void onData() { }
            });
            g.awaitReady(5000);
        } catch (IOException e) {
            setHotspots(note + "[profiler] cannot launch gdb: " + e.getMessage());
            return;
        }
        Map<String, Integer> hits = g.sampleProfile(3000, 50);
        g.quit();
        StringBuilder sb = new StringBuilder();
        sb.append(note);
        sb.append("hotspots (samples):\n");
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(hits.entrySet());
        entries.sort((a, b) -> b.getValue().intValue() - a.getValue().intValue());
        int shown = 0;
        for (int i = 0; i < entries.size() && shown < 15; i++, shown++) {
            Map.Entry<String, Integer> e = entries.get(i);
            sb.append("  ").append(e.getValue()).append("  ").append(demangle(e.getKey())).append('\n');
        }
        if (entries.isEmpty()) sb.append("  (no samples; program may have been too short)\n");
        profStatus = "done";
        setHotspots(sb.toString());
    }

    private void setHotspots(String text) {
        synchronized (hotspots) { hotspots.setLength(0); hotspots.append(text); }
        if (profBlock != null) profBlock.setText(text);
        if (host != null) host.repaint();
    }

    // ---------------------------------------------------------------- tracer

    private void traceAsync() {
        new Thread(new Runnable() {
            @Override public void run() { trace(); }
        }).start();
    }

    private void trace() {
        if (!toolchainReady("tracer", false)) return;
        Path project = PlaygroundProject.dir(workspaceRoot);
        String note = "";
        try {
            if (PlaygroundProject.ensure(workspaceRoot)) {
                note = "[tracer] no .playground project; created sample at " + project + "\n";
            }
        } catch (IOException e) {
            traceStatus = "error";
            setTrace("[tracer] cannot prepare " + project + ": " + e.getMessage());
            return;
        }
        traceStatus = "building";
        setTrace(note + "[tracer] compiling + running .playground ...\n");
        String binary;
        try {
            binary = compile(project);
        } catch (RunException e) {
            setTrace(note + "[tracer] build failed:\n" + e.getMessage());
            return;
        } catch (RuntimeException e) {
            setTrace(note + "[tracer] build failed: " + e);
            return;
        }
        StringBuilder out = new StringBuilder();
        out.append(note);
        boolean traced = false;
        try {
            Process p = new ProcessBuilder(binary).start();
            String so = readAll(p.getInputStream());
            p.waitFor(30, TimeUnit.SECONDS);
            for (String line : so.split("\n")) {
                if (line.contains("[trace")) { out.append(line).append('\n'); traced = true; }
            }
            if (!traced) out.append("(no @Trace output; annotate a method with @Trace and rebuild)\n");
        } catch (IOException e) {
            out.append("[tracer] run failed: ").append(e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        traceStatus = "done";
        setTrace(out.toString());
    }

    private void setTrace(String text) {
        synchronized (traceLog) { traceLog.setLength(0); traceLog.append(text); }
        if (traceBlock != null) traceBlock.setText(text);
        if (host != null) host.repaint();
    }

    // ---------------------------------------------------------------- shared compile

    private String compile(Path project) throws RunException {
        Path src = project.resolve("src");
        Path out = project.resolve("out");
        if (!Files.isDirectory(src)) {
            throw new RunException("no project at " + project + " (create one in the Playground first)");
        }
        List<String> files = new ArrayList<>();
        collectJava(src, files);
        if (files.isEmpty()) throw new RunException("no .java under " + src);
        List<String> cmd = new ArrayList<>();
        cmd.add(tc.java); cmd.add("-cp"); cmd.add(tc.compilerClasspath());
        cmd.add("-Dkava.root=" + tc.kavaRoot);
        cmd.add("mini.MiniCompiler");
        cmd.add("--target"); cmd.add("x86-64");
        cmd.add("--runtime"); cmd.add("static");
        cmd.add("--gc"); cmd.add("marksweep");
        cmd.add("--corelib"); cmd.add(tc.corelib);
        cmd.add("--main"); cmd.add("Main");
        cmd.add("-sourcepath"); cmd.add(src.toString());
        cmd.add("-d"); cmd.add(out.toString());
        cmd.addAll(files);
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String so = readAll(p.getInputStream());
            boolean done = p.waitFor(60, TimeUnit.SECONDS);
            if (!done) { p.destroyForcibly(); throw new RunException("compiler timed out"); }
            if (p.exitValue() != 0) throw new RunException("compiler exit " + p.exitValue() + "\n" + so);
        } catch (IOException e) {
            throw new RunException("cannot run compiler: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); throw new RunException("interrupted");
        }
        Path binary = out.resolve("Main");
        if (!Files.exists(binary)) throw new RunException("binary not produced");
        return binary.toString();
    }

    private static void collectJava(Path dir, List<String> out) {
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                if (Files.isDirectory(p)) collectJava(p, out);
                else if (p.toString().endsWith(".java")) out.add(p.toString());
            }
        } catch (IOException ignored) { }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = in.read(chunk)) != -1) buf.write(chunk, 0, n);
        return buf.toString(StandardCharsets.UTF_8);
    }

    private static String demangle(String sym) {
        if (sym == null || sym.isEmpty()) return "?";
        int cut = indexOfMarker(sym, "_c_");
        String head = cut > 0 ? sym.substring(0, cut) : sym;
        int u = head.lastIndexOf('_');
        if (u > 0) return head.substring(0, u) + "." + head.substring(u + 1);
        return head;
    }

    private static int indexOfMarker(String s, String needle) {
        int n = needle.length();
        for (int i = 0; i + n <= s.length(); i++) {
            boolean m = true;
            for (int j = 0; j < n; j++) if (s.charAt(i + j) != needle.charAt(j)) { m = false; break; }
            if (m) return i;
        }
        return -1;
    }

    private static final class RunException extends Exception {
        RunException(String m) { super(m); }
    }
}
