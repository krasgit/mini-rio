package rio.apps;

import rio.core.KeyEvent;
import rio.core.MouseEvent;
import rio.core.Window;
import rio.ui.Box;
import rio.ui.Scene;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Standalone Agents window. All observability logic lives in
 * {@link AgentsView}, which IdeApp can embed in its workbench.
 */
public class AgentsApp implements App, DomApp {

    public interface Host {
        void repaint(Window w);
    }

    private final DebuggerApp.Toolchain tc;
    private final Path workspaceRoot;
    private final Host host;
    private ToastSink toastSink;

    private final Map<Long, AgentsView> views = new HashMap<>();
    private final Map<Long, Scene> scenes = new HashMap<>();

    public AgentsApp(DebuggerApp.Toolchain tc, Path workspaceRoot, Host host) {
        this.tc = tc;
        this.workspaceRoot = workspaceRoot;
        this.host = host;
    }

    public void setToastSink(ToastSink s) { this.toastSink = s; }

    @Override public String name() { return "agents"; }

    @Override
    public void onOpen(final Window w) {
        AgentsView view = new AgentsView(tc, workspaceRoot);
        View.Host viewHost = new View.Host() {
            @Override public long windowId() { return w.id; }
            @Override public void repaint() {
                if (host != null) host.repaint(w);
            }
            @Override public void toast(String text, String kind) {
                if (toastSink != null) toastSink.toast(w, text, kind);
            }
        };
        view.mount(viewHost);
        Box root = new Box("column", 0);
        view.build(root, viewHost);
        views.put(w.id, view);
        scenes.put(w.id, new Scene().setRoot(root));
    }

    @Override public void onKey(Window w, KeyEvent e) { }
    @Override public void onMouse(Window w, MouseEvent e) { }

    @Override
    public void onClose(Window w) {
        AgentsView view = views.remove(w.id);
        if (view != null) view.unmount();
        scenes.remove(w.id);
    }

    @Override
    public String describeWidgets(Window w) {
        AgentsView view = views.get(w.id);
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
}
