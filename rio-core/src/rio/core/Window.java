package rio.core;

import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * A Window is itself a Resource mounted at /rio/win/<id>. Reading it
 * returns its metadata; writing to it sends wctl-style control text
 * ("resize 400 300", "move 10 10", "close", "rename foo"), directly
 * mirroring Plan 9's /dev/wctl control file.
 */
public class Window implements Resource {

    public final long id;
    public volatile String title;
    public volatile int x, y, w, h;
    public volatile boolean closed = false;
    public final Surface surface;

    private Consumer<MouseEvent> mouseHandler;
    private Consumer<KeyEvent> keyHandler;
    private Runnable changeListener;

    public Window(long id, String title, int x, int y, int w, int h) {
        this.id = id;
        this.title = title;
        this.x = x;
        this.y = y;
        this.w = w;
        this.h = h;
        int cols = Math.max(10, w / 8);
        int rows = Math.max(4, h / 16);
        this.surface = new Surface(id, cols, rows);
    }

    public void onMouse(Consumer<MouseEvent> handler) { this.mouseHandler = handler; }
    public void onKey(Consumer<KeyEvent> handler) { this.keyHandler = handler; }
    public void onChange(Runnable listener) { this.changeListener = listener; }

    public void dispatchMouse(MouseEvent e) { if (mouseHandler != null) mouseHandler.accept(e); }
    public void dispatchKey(KeyEvent e) { if (keyHandler != null) keyHandler.accept(e); }

    public void resize(int w, int h) {
        this.w = w;
        this.h = h;
        fireChange();
    }

    public void move(int x, int y) {
        this.x = x;
        this.y = y;
        fireChange();
    }

    private void fireChange() {
        if (changeListener != null) changeListener.run();
    }

    @Override
    public String path() { return "/rio/win/" + id; }

    @Override
    public byte[] read() {
        String s = "id=" + id + " title=" + title + " x=" + x + " y=" + y
                + " w=" + w + " h=" + h + " closed=" + closed;
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** wctl-style control writes: "resize W H", "move X Y", "close", "rename NAME". */
    @Override
    public void write(byte[] data) {
        String cmd = new String(data, StandardCharsets.UTF_8).trim();
        if (cmd.isEmpty()) return;
        String[] parts = cmd.split("\\s+", 3);
        switch (parts[0]) {
            case "resize":
                if (parts.length >= 3) resize(Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
                break;
            case "move":
                if (parts.length >= 3) move(Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
                break;
            case "close":
                closed = true;
                fireChange();
                break;
            case "rename":
                if (parts.length >= 2) title = cmd.substring("rename ".length());
                fireChange();
                break;
            default:
                // unknown control command, ignored
        }
    }
}
