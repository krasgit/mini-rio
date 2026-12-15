package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

import java.util.ArrayList;
import java.util.List;

/**
 * A WYSIWYG form surface for visual designers. The server owns the document; this widget only describes it
 * (form size, grid, selection and one entry per child) and reports what the user did with the mouse and
 * keyboard through {@link Listener}. The browser draws every child with the real Rio widget renderer and
 * handles dragging, resizing and rubber-band selection locally, then sends one message when the gesture ends.
 *
 * Wire ops (ACTION op=... value=...):
 *   select  "1,2,3"            ids, empty = nothing (the form)
 *   geom    "id:x:y:w:h;..."   final boxes after a drag/resize
 *   drop    "Type:x:y"         a palette entry was dropped
 *   nudge   "dx:dy:dw:dh"       arrow keys: move and/or resize the selection by these pixels
 *   edit    "id:text"          in-place text edit committed
 *   form    "w:h"              the form itself was resized
 *   key     "ctrl+shift+z"     a keyboard shortcut pressed on the canvas
 *   cmd     "delete"           a context-menu command
 */
public class DesignCanvas extends AbstractWidget {

    public static final class Item {
        public final int id;
        public final int x, y, w, h, minW, minH;
        public final String name, type, text, line;
        public final boolean editable;

        public Item(int id, int x, int y, int w, int h, int minW, int minH,
                    String name, String type, boolean editable, String text, String line) {
            this.id = id; this.x = x; this.y = y; this.w = w; this.h = h; this.minW = minW; this.minH = minH;
            this.name = name; this.type = type; this.editable = editable;
            this.text = text == null ? "" : text; this.line = line == null ? "" : line;
        }
    }

    public interface Listener {
        void select(List<Integer> ids);
        /** Each entry is {id, x, y, w, h}. */
        void geometry(List<int[]> boxes);
        void drop(String type, int x, int y);
        /** Keyboard move/resize relative to the current boxes, in pixels. */
        void nudge(int dx, int dy, int dw, int dh);
        void edit(int id, String text);
        void formSize(int w, int h);
        void key(String combo);
        void command(String name);
    }

    private final int row, col;
    private int formW = 480, formH = 320, grid = 8;
    private boolean showGrid = true, snap = true, preview;
    private String title = "Form";
    private List<Item> items = new ArrayList<Item>();
    private List<Integer> selected = new ArrayList<Integer>();
    private Listener listener;

    public DesignCanvas(int row, int col) { this.row = row; this.col = col; }

    public DesignCanvas listener(Listener l) { this.listener = l; return this; }
    public DesignCanvas form(String title, int w, int h, int grid, boolean showGrid, boolean snap) {
        this.title = title == null ? "" : title;
        this.formW = w; this.formH = h; this.grid = Math.max(1, grid);
        this.showGrid = showGrid; this.snap = snap;
        return this;
    }
    public DesignCanvas items(List<Item> items) { this.items = items; return this; }
    public DesignCanvas selection(List<Integer> ids) { this.selected = ids; return this; }
    public DesignCanvas preview(boolean on) { this.preview = on; return this; }
    public boolean isPreview() { return preview; }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() { return 0; }
    @Override public void paint(Surface s) { }
    @Override public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        StringBuilder sb = new StringBuilder();
        sb.append("designcanvas id=").append(id).append(" row=").append(row).append(" col=").append(col)
          .append(" formw=").append(formW).append(" formh=").append(formH)
          .append(" grid=").append(grid).append(" showgrid=").append(showGrid ? 1 : 0)
          .append(" snap=").append(snap ? 1 : 0).append(" preview=").append(preview ? 1 : 0)
          .append(" title=").append(Wire.encode(title)).append(" sel=");
        for (int i = 0; i < selected.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(selected.get(i).intValue());
        }
        sb.append(" items=");
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            if (i > 0) sb.append(';');
            sb.append(it.id).append('\u0001').append(it.x).append('\u0001').append(it.y).append('\u0001')
              .append(it.w).append('\u0001').append(it.h).append('\u0001')
              .append(it.minW).append('\u0001').append(it.minH).append('\u0001')
              .append(Wire.encode(it.name)).append('\u0001').append(Wire.encode(it.type)).append('\u0001')
              .append(it.editable ? 1 : 0).append('\u0001').append(Wire.encode(it.text)).append('\u0001')
              .append(Wire.encode(it.line));
        }
        sb.append(" style=").append(encodeStyles());
        return sb.toString();
    }

    @Override
    public void onAction(String op, String value) {
        if (listener == null || op == null) return;
        String v = value == null ? "" : value;
        if ("select".equals(op)) {
            List<Integer> ids = new ArrayList<Integer>();
            for (String p : v.split(",")) {
                Integer n = parseInt(p);
                if (n != null && !ids.contains(n)) ids.add(n);
            }
            listener.select(ids);
        } else if ("geom".equals(op)) {
            List<int[]> boxes = new ArrayList<int[]>();
            for (String entry : v.split(";")) {
                String[] f = entry.split(":");
                if (f.length != 5) continue;
                int[] box = new int[5];
                boolean ok = true;
                for (int i = 0; i < 5; i++) {
                    Integer n = parseInt(f[i]);
                    if (n == null) { ok = false; break; }
                    box[i] = n.intValue();
                }
                if (ok) boxes.add(box);
            }
            if (!boxes.isEmpty()) listener.geometry(boxes);
        } else if ("drop".equals(op)) {
            String[] f = v.split(":");
            if (f.length != 3) return;
            Integer x = parseInt(f[1]), y = parseInt(f[2]);
            if (x != null && y != null) listener.drop(f[0], x.intValue(), y.intValue());
        } else if ("nudge".equals(op)) {
            String[] f = v.split(":");
            if (f.length != 4) return;
            Integer a = parseInt(f[0]), b = parseInt(f[1]), c = parseInt(f[2]), d = parseInt(f[3]);
            if (a != null && b != null && c != null && d != null) listener.nudge(a.intValue(), b.intValue(), c.intValue(), d.intValue());
        } else if ("edit".equals(op)) {
            int c = v.indexOf(':');
            if (c <= 0) return;
            Integer id = parseInt(v.substring(0, c));
            if (id != null) listener.edit(id.intValue(), v.substring(c + 1));
        } else if ("form".equals(op)) {
            String[] f = v.split(":");
            if (f.length != 2) return;
            Integer w = parseInt(f[0]), h = parseInt(f[1]);
            if (w != null && h != null) listener.formSize(w.intValue(), h.intValue());
        } else if ("key".equals(op)) {
            listener.key(v);
        } else if ("cmd".equals(op)) {
            listener.command(v);
        }
    }

    private static Integer parseInt(String s) {
        try { return Integer.valueOf(Integer.parseInt(s.trim())); } catch (NumberFormatException e) { return null; }
    }
}
