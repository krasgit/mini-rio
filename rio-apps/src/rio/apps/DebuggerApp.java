package rio.apps;

import rio.core.KeyEvent;
import rio.core.MouseEvent;
import rio.core.Window;
import rio.ui.Box;
import rio.ui.Scene;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Standalone debugger window. All gdb/build logic lives in
 * {@link DebuggerView}, which IdeApp can embed in its workbench.
 */
public class DebuggerApp implements App, DomApp {

    /** Notified when the debuggee stops on (or leaves) a source line, so an editor can highlight it. */
    public interface LineListener {
        void onDebugLine(String file, int line1Based); // line <= 0 clears
    }

    /** Notified whenever the debugger's own state changes on a background (gdb reader) thread,
     *  so the session can push a fresh WIDGETS frame to the client. */
    public interface Repaint {
        void repaint();
    }

    private final Toolchain tc;
    private final Path projectDir;
    private final String mainClass;
    private LineListener lineListener;
    private Repaint repaint;
    private ToastSink toastSink;

    private final Map<String, Set<Integer>> breakpoints = new HashMap<>();
    private final Map<Long, DebuggerView> views = new HashMap<>();
    private final Map<Long, Scene> scenes = new HashMap<>();

    public DebuggerApp(Toolchain tc, Path projectDir, String mainClass) {
        this.tc = tc;
        this.projectDir = projectDir;
        this.mainClass = mainClass;
    }

    public void setLineListener(LineListener l) {
        this.lineListener = l;
        for (DebuggerView v : views.values()) v.setLineListener(l);
    }

    public void setRepaint(Repaint r) { this.repaint = r; }
    public void setToastSink(ToastSink s) { this.toastSink = s; }

    /** Replace the breakpoint set (source-file simple name -> 1-based lines) and push to gdb if running. */
    public void setBreakpoints(Map<String, Set<Integer>> bps) {
        breakpoints.clear();
        for (Map.Entry<String, Set<Integer>> e : bps.entrySet()) {
            HashSet<Integer> copy = new HashSet<Integer>();
            copy.addAll(e.getValue());
            breakpoints.put(e.getKey(), copy);
        }
        for (DebuggerView v : views.values()) v.setBreakpoints(bps);
    }

    /** Run to a source location in every live debugger view owned by this app. */
    public void runToCursor(String path, int line) {
        for (DebuggerView v : views.values()) v.runToCursor(path, line);
    }

    @Override public String name() { return "debug"; }

    @Override
    public void onOpen(final Window w) {
        final DebuggerView view = new DebuggerView(tc, projectDir, mainClass);
        view.setLineListener(lineListener);
        View.Host host = new View.Host() {
            @Override public long windowId() { return w.id; }
            @Override public void repaint() {
                if (repaint != null) repaint.repaint();
            }
            @Override public void toast(String text, String kind) {
                if (toastSink != null) toastSink.toast(w, text, kind);
            }
        };
        view.mount(host);
        Box root = new Box("column", 0);
        view.build(root, host);
        view.setBreakpoints(breakpoints);
        views.put(w.id, view);
        scenes.put(w.id, new Scene().setRoot(root));
    }

    @Override public void onKey(Window w, KeyEvent e) { }
    @Override public void onMouse(Window w, MouseEvent e) { }

    @Override
    public void onClose(Window w) {
        DebuggerView view = views.remove(w.id);
        if (view != null) view.unmount();
        scenes.remove(w.id);
    }

    @Override
    public String describeWidgets(Window w) {
        DebuggerView view = views.get(w.id);
        Scene scene = scenes.get(w.id);
        if (view == null || scene == null) return "";
        view.beforeDescribe();
        return scene.describeAll();
    }

    @Override
    public void action(Window w, int widgetId, String op, String value) {
        Scene scene = scenes.get(w.id);
        if (scene != null) scene.action(widgetId, op, value);
    }

    /**
     * Where the build/debug tools live. Discovered once by RioSession and shared.
     */
    public static final class Toolchain {
        public final String java;
        public final String gdb;
        public final String compilerJar;
        public final String depsClasspath;
        public final String kavaRoot;
        public final String corelib;

        public Toolchain(String java, String gdb, String compilerJar, String depsClasspath,
                         String kavaRoot, String corelib) {
            this.java = java; this.gdb = gdb; this.compilerJar = compilerJar;
            this.depsClasspath = depsClasspath; this.kavaRoot = kavaRoot; this.corelib = corelib;
        }

        String compilerClasspath() {
            if (compilerJar == null) return "";
            return depsClasspath == null || depsClasspath.isEmpty() ? compilerJar : compilerJar + ":" + depsClasspath;
        }

        public boolean usable() {
            return java != null && gdb != null && compilerJar != null
                    && Files.exists(Paths.get(compilerJar)) && Files.exists(Paths.get(gdb));
        }
    }
}
