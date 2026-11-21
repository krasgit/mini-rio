package rio.apps;

import rio.core.KeyEvent;
import rio.core.MouseEvent;
import rio.core.Window;

import java.util.*;

/**
 * A minimal modeless text editor. Whole-buffer redraw on every keystroke
 * keeps this simple; a real implementation would diff and only touch
 * changed cells of the Surface.
 */
public class Editor implements App {

    private final Map<Long, StringBuilder> buffers = new HashMap<>();
    private final Map<Long, Vfs.Node> boundFile = new HashMap<>();

    public void openFile(Window w, Vfs.Node file) {
        boundFile.put(w.id, file);
        buffers.put(w.id, new StringBuilder(file.content == null ? "" : file.content));
        redraw(w);
    }

    @Override public String name() { return "edit"; }

    @Override
    public void onOpen(Window w) {
        buffers.put(w.id, new StringBuilder());
        redraw(w);
    }

    @Override
    public void onKey(Window w, KeyEvent e) {
        if (e.type != KeyEvent.Type.DOWN) return;
        StringBuilder buf = buffers.computeIfAbsent(w.id, k -> new StringBuilder());

        if ("Enter".equals(e.key)) {
            buf.append('\n');
        } else if ("Backspace".equals(e.key)) {
            if (buf.length() > 0) buf.deleteCharAt(buf.length() - 1);
        } else if ("Tab".equals(e.key)) {
            buf.append('\t');
        } else if (e.ctrl && "s".equals(e.key)) {
            Vfs.Node f = boundFile.get(w.id);
            if (f != null) f.content = buf.toString();
            w.surface.writeText("\n-- saved --");
            return;
        } else if (e.key != null && e.key.length() == 1) {
            buf.append(e.key);
        }
        redraw(w);
    }

    @Override
    public void onMouse(Window w, MouseEvent e) {
        // caret placement by click could be added by mapping e.x/e.y to
        // surface col/row (col = e.x/8, row = e.y/16); omitted for brevity.
    }

    private void redraw(Window w) {
        w.surface.clear();
        w.surface.writeText(buffers.getOrDefault(w.id, new StringBuilder()).toString());
    }
}
