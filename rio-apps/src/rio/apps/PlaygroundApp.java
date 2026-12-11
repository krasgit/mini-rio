package rio.apps;

import rio.core.KeyEvent;
import rio.core.MouseEvent;
import rio.core.Window;
import rio.ui.Button;
import rio.ui.CodeEditorWidget;
import rio.ui.Label;
import rio.ui.Panel;
import rio.ui.TextBlock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * A Kava Playground: edit a single {@code Main.java} in a code editor, press Run to
 * compile it with the mini-compiler and run the produced native binary, and see its
 * stdout/stderr in an output panel -- like an online "run this snippet" page, but for the
 * Java subset this project compiles. Debug hands the same snippet to the gdb-backed
 * {@link DebuggerApp} through a host hook.
 *
 * Same DomApp shape as GitApp/DebuggerApp: a Panel of rio-ui widgets, no custom wire type.
 * The editor content lives in-memory here (its own CollabPort), so the playground does not
 * touch the shared Vfs; Run snapshots the buffer into a temp project under the workspace.
 */
public class PlaygroundApp implements App, DomApp {

    /** Host hook so Debug can open the gdb debugger on the snapshotted project. */
    public interface Host {
        void debugProject(Path projectDir, String mainClass);
        void repaint(Window w);
    }

    private static final String SAMPLE =
            "public class Main {\n"
            + "    public static void main(String[] args) {\n"
            + "        int sum = 0;\n"
            + "        for (int i = 1; i <= 5; i++) {\n"
            + "            sum = sum + i;\n"
            + "        }\n"
            + "        System.out.println(\"sum 1..5 = \" + sum);\n"
            + "    }\n"
            + "}\n";

    private final DebuggerApp.Toolchain tc;
    private final Path workspaceRoot;
    private final Host host;
    private ToastSink toastSink;

    private final Map<Long, Panel> panels = new HashMap<>();
    private final Map<Long, Label> statusLabels = new HashMap<>();
    private final Map<Long, TextBlock> outputs = new HashMap<>();
    private final Map<Long, CodeEditorWidget> editors = new HashMap<>();
    private final List<Window> windows = new ArrayList<>();

    // the single in-memory source buffer shared by this playground window
    private String buffer = SAMPLE;
    private volatile String status = "ready";
    private final StringBuilder output = new StringBuilder();

    public PlaygroundApp(DebuggerApp.Toolchain tc, Path workspaceRoot, Host host) {
        this.tc = tc;
        this.workspaceRoot = workspaceRoot;
        this.host = host;
    }

    public void setToastSink(ToastSink s) { this.toastSink = s; }

    @Override public String name() { return "playground"; }

    @Override
    public void onOpen(Window w) {
        windows.add(w);
        CodeEditorWidget.CollabPort port = new CodeEditorWidget.CollabPort() {
            @Override public String getContent(String path) { return buffer; }
            @Override public void setContent(String path, String value) { buffer = value; }
            @Override public boolean isDirty(String path) { return false; }
            @Override public void save(String path) { }
            @Override public void discard(String path) { }
            @Override public void subscribe(String path) { }
            @Override public void unsubscribe(String path) { }
            @Override public String language(String path) { return "java"; }
            @Override public String gutterMarks(String path) { return ""; }
            @Override public String viewers(String path) { return ""; }
            @Override public String blame(String path) { return ""; }
        };
        CodeEditorWidget editor = new CodeEditorWidget(port);
        editor.openFile("Main.java", "Main.java");

        Label statusLabel = new Label(0, 0, "playground: ready");
        Panel panel = new Panel();
        panel.add(editor);                                            // 0 -- editor (its own widget id)
        panel.add(statusLabel);                                       // 1
        panel.add(new Button(1, 20, "Run", new Runnable() {           // 2
            @Override public void run() { runAsync(w); }
        }));
        panel.add(new Button(1, 28, "Debug", new Runnable() {         // 3
            @Override public void run() { doDebug(w); }
        }));
        TextBlock out = new TextBlock(3, 0, 80, 12, "");              // 4 -- output
        panel.add(out);

        panels.put(w.id, panel);
        statusLabels.put(w.id, statusLabel);
        outputs.put(w.id, out);
        editors.put(w.id, editor);
    }

    // --------------------------------------------------------------- run

    /** Run on a background thread so the UI stays responsive during compile+run. */
    private void runAsync(Window w) {
        final Window win = w;
        new Thread(new Runnable() {
            @Override public void run() { doRun(win); }
        }).start();
    }

    private void doRun(Window w) {
        setOutput("");
        status = "compiling";
        append("[build] compiling ...\n");
        repaint(w);

        Path projectDir;
        try {
            projectDir = snapshot();
        } catch (IOException e) {
            status = "error"; append("[build] cannot write snapshot: " + e.getMessage() + "\n"); repaint(w); return;
        }

        String binary;
        try {
            binary = compile(projectDir);
        } catch (RunException e) {
            status = "build failed"; append("[build] FAILED:\n" + e.getMessage() + "\n");
            toast(w, "build failed", "error"); repaint(w); return;
        }
        append("[build] ok\n[run] " + binary + "\n\n");
        status = "running";
        repaint(w);

        int code;
        try {
            code = runBinary(binary, w);
        } catch (RunException e) {
            status = "run error"; append("\n[run] " + e.getMessage() + "\n"); repaint(w); return;
        }
        status = "done (exit " + code + ")";
        append("\n[run] exit " + code + "\n");
        repaint(w);
    }

    private void doDebug(Window w) {
        try {
            Path projectDir = snapshot();
            if (host != null) host.debugProject(projectDir, "Main");
        } catch (IOException e) {
            setStatus(w, "cannot snapshot: " + e.getMessage());
        }
    }

    /** Write the current buffer to workspaceRoot/.playground/src/Main.java and return the project dir. */
    private Path snapshot() throws IOException {
        Path dir = workspaceRoot.resolve(".playground");
        Path src = dir.resolve("src");
        Files.createDirectories(src);
        Files.writeString(src.resolve("Main.java"), buffer, StandardCharsets.UTF_8);
        return dir;
    }

    private String compile(Path projectDir) throws RunException {
        Path src = projectDir.resolve("src");
        Path out = projectDir.resolve("out");
        List<String> cmd = new ArrayList<>();
        cmd.add(tc.java);
        cmd.add("-cp"); cmd.add(tc.compilerClasspath());
        cmd.add("-Dkava.root=" + tc.kavaRoot);
        cmd.add("mini.MiniCompiler");
        cmd.add("--target"); cmd.add("x86-64");
        cmd.add("--runtime"); cmd.add("static");
        cmd.add("--gc"); cmd.add("marksweep");
        cmd.add("--corelib"); cmd.add(tc.corelib);
        cmd.add("--main"); cmd.add("Main");
        cmd.add("-sourcepath"); cmd.add(src.toString());
        cmd.add("-d"); cmd.add(out.toString());
        cmd.add(src.resolve("Main.java").toString());
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            Process p = pb.start();
            String so = readAll(p.getInputStream());
            String se = readAll(p.getErrorStream());
            boolean done = p.waitFor(60, TimeUnit.SECONDS);
            String log = so + (se.isEmpty() ? "" : "\n" + se);
            if (!done) { p.destroyForcibly(); throw new RunException("compiler timed out\n" + log); }
            if (p.exitValue() != 0) throw new RunException("compiler exit " + p.exitValue() + "\n" + log);
        } catch (IOException e) {
            throw new RunException("cannot run compiler: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); throw new RunException("interrupted");
        }
        Path binary = out.resolve("Main");
        if (!Files.exists(binary)) throw new RunException("binary not produced: " + binary);
        return binary.toString();
    }

    /** Run the native binary live, streaming its stdout into the output panel; returns the exit code. */
    private int runBinary(String binary, Window w) throws RunException {
        try {
            ProcessBuilder pb = new ProcessBuilder(binary);
            Process p = pb.start();
            // read stdout incrementally so the panel updates as the program prints
            InputStream in = p.getInputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) != -1) {
                append(new String(chunk, 0, n, StandardCharsets.UTF_8));
                repaint(w);
            }
            String err = readAll(p.getErrorStream());
            if (!err.isEmpty()) append("\n[stderr]\n" + err);
            boolean done = p.waitFor(30, TimeUnit.SECONDS);
            if (!done) { p.destroyForcibly(); throw new RunException("program timed out (30s)"); }
            return p.exitValue();
        } catch (IOException e) {
            throw new RunException("cannot run binary: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); throw new RunException("interrupted");
        }
    }

    // --------------------------------------------------------------- UI glue

    private void append(String text) {
        synchronized (output) {
            output.append(text);
            if (output.length() > 40000) {
                String tail = output.toString().substring(output.length() - 32000);
                output.setLength(0); output.append(tail);
            }
        }
    }

    private void setOutput(String text) { synchronized (output) { output.setLength(0); output.append(text); } }

    private void repaint(Window w) {
        Label sl = statusLabels.get(w.id);
        if (sl != null) sl.setText("playground: " + status);
        TextBlock out = outputs.get(w.id);
        if (out != null) { synchronized (output) { out.setText(output.toString()); } }
        if (host != null) host.repaint(w);
    }

    private void setStatus(Window w, String text) {
        status = text;
        Label sl = statusLabels.get(w.id);
        if (sl != null) sl.setText("playground: " + text);
        if (host != null) host.repaint(w);
    }

    private void toast(Window w, String text, String kind) {
        if (toastSink != null) toastSink.toast(w, text, kind);
    }

    @Override public void onKey(Window w, KeyEvent e) { }
    @Override public void onMouse(Window w, MouseEvent e) { }

    @Override
    public void onClose(Window w) {
        windows.remove(w);
        panels.remove(w.id);
        statusLabels.remove(w.id);
        outputs.remove(w.id);
        CodeEditorWidget e = editors.remove(w.id);
        if (e != null) e.cleanup();
    }

    @Override
    public String describeWidgets(Window w) {
        Label sl = statusLabels.get(w.id);
        if (sl != null) sl.setText("playground: " + status);
        TextBlock out = outputs.get(w.id);
        if (out != null) { synchronized (output) { out.setText(output.toString()); } }
        Panel p = panels.get(w.id);
        return p == null ? "" : p.describeAll();
    }

    @Override
    public void action(Window w, int widgetId, String op, String value) {
        Panel p = panels.get(w.id);
        if (p != null) p.action(widgetId, op, value);
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = in.read(chunk)) != -1) buf.write(chunk, 0, n);
        return buf.toString(StandardCharsets.UTF_8);
    }

    private static final class RunException extends Exception {
        RunException(String m) { super(m); }
    }
}
