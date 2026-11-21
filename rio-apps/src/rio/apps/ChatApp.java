package rio.apps;

import rio.core.KeyEvent;
import rio.core.MouseEvent;
import rio.core.Window;
import rio.ui.Box;
import rio.ui.Scene;

import java.util.HashMap;
import java.util.Map;

/**
 * Standalone chat window. All chat state lives in ChatView so the same
 * panel can be embedded inside IdeApp.
 */
public class ChatApp implements App, DomApp {

    private final Collab collab;
    private final Collab.ChangeListener listener;
    private final long sessionId;
    private final String color;

    private final Map<Long, ChatView> views = new HashMap<>();
    private final Map<Long, Scene> scenes = new HashMap<>();

    public ChatApp(Collab collab, Collab.ChangeListener listener, long sessionId, String color) {
        this.collab = collab;
        this.listener = listener;
        this.sessionId = sessionId;
        this.color = color;
    }

    @Override public String name() { return "chat"; }

    @Override
    public void onOpen(Window w) {
        View.Host host = new View.Host() {
            @Override public long windowId() { return w.id; }
            @Override public void repaint() { /* ACTION always triggers sendWidgets in standalone mode */ }
        };
        ChatView view = new ChatView(collab, listener, sessionId, color);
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
        ChatView view = views.remove(w.id);
        if (view != null) view.unmount();
        scenes.remove(w.id);
    }

    @Override
    public String describeWidgets(Window w) {
        ChatView view = views.get(w.id);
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
