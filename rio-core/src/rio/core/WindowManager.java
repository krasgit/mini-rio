package rio.core;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Owns the set of open windows for one rio session, and mounts them
 * (and their draw surfaces) into a {@link Namespace} at /rio/win/<id>
 * and /rio/draw/<id>. This is the "rio" of mini-rio: the piece that,
 * in real Plan 9, both draws window borders and owns the tiling policy.
 */
public class WindowManager {

    public interface WMListener {
        void windowOpened(Window w);
        void windowClosed(Window w);
        void windowChanged(Window w);
    }

    private final Namespace ns;
    private final AtomicLong nextId = new AtomicLong(1);
    private final Map<Long, Window> windows = new ConcurrentHashMap<>();
    private final List<WMListener> listeners = new ArrayList<>();

    public WindowManager(Namespace ns) {
        this.ns = ns;
        ns.mount("/rio/win", new Resource() {
            @Override public String path() { return "/rio/win"; }

            @Override public byte[] read() {
                StringBuilder sb = new StringBuilder();
                for (Window w : windows.values()) {
                    sb.append(w.id).append(' ').append(w.title).append('\n');
                }
                return sb.toString().getBytes(StandardCharsets.UTF_8);
            }

            @Override public void write(byte[] data) {
                // "open <title> <x> <y> <w> <h>"
                String cmd = new String(data, StandardCharsets.UTF_8).trim();
                String[] p = cmd.split("\\s+");
                if (p.length >= 6 && p[0].equals("open")) {
                    open(p[1], Integer.parseInt(p[2]), Integer.parseInt(p[3]),
                            Integer.parseInt(p[4]), Integer.parseInt(p[5]));
                }
            }
        });
    }

    public void addListener(WMListener l) { listeners.add(l); }

    public synchronized Window open(String title, int x, int y, int w, int h) {
        long id = nextId.getAndIncrement();
        Window win = new Window(id, title, x, y, w, h);
        win.onChange(() -> { for (WMListener l : listeners) l.windowChanged(win); });
        windows.put(id, win);
        ns.mount("/rio/win/" + id, win);
        ns.mount("/rio/draw/" + id, win.surface);
        for (WMListener l : listeners) l.windowOpened(win);
        return win;
    }

    public synchronized void close(long id) {
        Window w = windows.remove(id);
        if (w != null) {
            w.closed = true;
            ns.unmount("/rio/win/" + id);
            ns.unmount("/rio/draw/" + id);
            for (WMListener l : listeners) l.windowClosed(w);
        }
    }

    public Window get(long id) { return windows.get(id); }
    public Collection<Window> all() { return windows.values(); }
}
