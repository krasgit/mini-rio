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
 *   geom    "id:x:y:w:h;..."   final boxes after a resize (absolute)
 *   move    "px:py|id:x:y:w:h;..."  a drag ended at pointer (px,py); boxes are absolute
 *   drop    "Type:x:y"         a palette entry was dropped
 *   nudge   "dx:dy:dw:dh"       arrow keys: move and/or resize the selection by these pixels
 *   edit    "id:text"          in-place text edit committed
 *   form    "w:h"              the form itself was resized
 *   key     "ctrl+shift+z"     a keyboard shortcut pressed on the canvas
 *   tab     "id:index"         a tab of a TabWidget item was clicked
 *   cmd     "delete"           a context-menu command
 */
public class DesignCanvas extends AbstractWidget {

    public static final class Item {
        public final int id;
        public final int x, y, w, h, minW, minH;
        public final String name, type, text, line;
        public final boolean editable;
        /** Id of the containing item (0 = the form) and whether this item can hold others. */
        public final int parent;
        public final boolean container;
        /** The item's own layout ("none", "horizontal", "vertical", "grid"), and whether its parent's layout places it. */
        public final String layout;
        public final boolean managed;

        public Item(int id, int x, int y, int w, int h, int minW, int minH,
                    String name, String type, boolean editable, String text, String line) {
            this(id, x, y, w, h, minW, minH, name, type, editable, text, line, 0, false, "none", false);
        }

        public Item(int id, int x, int y, int w, int h, int minW, int minH,
                    String name, String type, boolean editable, String text, String line, int parent, boolean container) {
            this(id, x, y, w, h, minW, minH, name, type, editable, text, line, parent, container, "none", false);
        }

        /** x/y are absolute form coordinates. */
        public Item(int id, int x, int y, int w, int h, int minW, int minH,
                    String name, String type, boolean editable, String text, String line, int parent, boolean container,
                    String layout, boolean managed) {
            this.id = id; this.x = x; this.y = y; this.w = w; this.h = h; this.minW = minW; this.minH = minH;
            this.name = name; this.type = type; this.editable = editable;
            this.text = text == null ? "" : text; this.line = line == null ? "" : line;
            this.parent = parent; this.container = container;
            this.layout = layout == null ? "none" : layout; this.managed = managed;
        }
    }

    public interface Listener {
        void select(List<Integer> ids);
        /** Each entry is {id, x, y, w, h}. */
        void geometry(List<int[]> boxes);
        /**
         * A drag ended: the widgets in {@code boxes} ({id, x, y, w, h}, absolute) were moved and the pointer
         * was released at (px, py), which decides the container they land in.
         */
        void move(int px, int py, List<int[]> boxes);
        void drop(String type, int x, int y);
        /** Keyboard move/resize relative to the current boxes, in pixels. */
        void nudge(int dx, int dy, int dw, int dh);
        void edit(int id, String text);
        void formSize(int w, int h);
        void key(String combo);
        /** A tab of a TabWidget item was clicked on the canvas. */
        void tab(int id, int index);
        void command(String name);
    }

    private final int row, col;
    private int formW = 480, formH = 320, grid = 8;
    private boolean showGrid = true, snap = true, preview;
    private String title = "Form";
    private String formLayout = "none";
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
    public DesignCanvas formLayout(String l) { this.formLayout = l == null ? "none" : l; return this; }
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
          .append(" title=").append(Wire.encode(title)).append(" formlayout=").append(Wire.encode(formLayout)).append(" sel=");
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
              .append(Wire.encode(it.line)).append('\u0001')
              .append(it.parent).append('\u0001').append(it.container ? 1 : 0).append('\u0001')
              .append(Wire.encode(it.layout)).append('\u0001').append(it.managed ? 1 : 0);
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
            List<int[]> boxes = boxes(v);
            if (!boxes.isEmpty()) listener.geometry(boxes);
        } else if ("move".equals(op)) {
            int bar = v.indexOf('|');
            if (bar < 0) return;
            String[] pt = v.substring(0, bar).split(":");
            if (pt.length != 2) return;
            Integer px = parseInt(pt[0]), py = parseInt(pt[1]);
            List<int[]> boxes = boxes(v.substring(bar + 1));
            if (px != null && py != null && !boxes.isEmpty()) listener.move(px.intValue(), py.intValue(), boxes);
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
        } else if ("tab".equals(op)) {
            String[] f = v.split(":");
            if (f.length != 2) return;
            Integer id = parseInt(f[0]), idx = parseInt(f[1]);
            if (id != null && idx != null) listener.tab(id.intValue(), idx.intValue());
        } else if ("key".equals(op)) {
            listener.key(v);
        } else if ("cmd".equals(op)) {
            listener.command(v);
        }
    }

    private static List<int[]> boxes(String v) {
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
        return boxes;
    }

    private static Integer parseInt(String s) {
        try { return Integer.valueOf(Integer.parseInt(s.trim())); } catch (NumberFormatException e) { return null; }
    }
}
