package rio.apps;

import rio.core.KeyEvent;
import rio.core.MouseEvent;
import rio.core.Window;
import rio.ui.Box;
import rio.ui.Scene;

import java.util.HashMap;
import java.util.Map;

/**
 * Standalone search window. All search/replace logic lives in
 * SearchView so the same panel can be embedded inside IdeApp.
 */
public class SearchApp implements App, DomApp {

    public interface OpenResultListener {
        void onOpenResult(Window w, Vfs.Node file, int line);
    }

    private final Collab collab;
    private OpenResultListener listener;
    private ToastSink toastSink;

    private final Map<Long, SearchView> views = new HashMap<>();
    private final Map<Long, Scene> scenes = new HashMap<>();

    public SearchApp(Collab collab) { this.collab = collab; }

    public void setOpenResultListener(OpenResultListener l) { this.listener = l; }
    public void setToastSink(ToastSink sink) { this.toastSink = sink; }

    @Override public String name() { return "search"; }

    @Override
    public void onOpen(Window w) {
        View.Host host = new View.Host() {
            @Override public long windowId() { return w.id; }
            @Override public void repaint() { /* ACTION always triggers sendWidgets in standalone mode */ }
            @Override public void toast(String text, String kind) {
                if (toastSink != null) toastSink.toast(w, text, kind);
            }
            @Override public void openFile(Vfs.Node file, int line) {
                if (listener != null) listener.onOpenResult(w, file, line);
            }
        };
        SearchView view = new SearchView(collab);
        Box rootBox = new Box("column");
        view.mount(host);
        view.build(rootBox, host);
        views.put(w.id, view);
        scenes.put(w.id, new Scene().setRoot(rootBox));
    }

    @Override public void onKey(Window w, KeyEvent e) { }
    @Override public void onMouse(Window w, MouseEvent e) { }

    @Override
    public void onClose(Window w) {
        SearchView view = views.remove(w.id);
        if (view != null) view.unmount();
        scenes.remove(w.id);
    }

    @Override
    public String describeWidgets(Window w) {
        SearchView view = views.get(w.id);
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
