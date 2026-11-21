package rio.ui;

import rio.core.KeyEvent;
import rio.core.Surface;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A nested flex-like layout container for DOM-mode windows.
 *
 * A Box holds an ordered list of child widgets. Each child has a grow
 * weight; the client maps these to CSS flex-grow values. Boxes can be
 * nested arbitrarily, which is what turns rio-ui from a flat, absolute
 * Panel into a real workbench layout tree.
 *
 * ASCII mode is intentionally shallow: paint/click/key are forwarded to
 * the children in order, but no coordinate layout is computed. The DOM
 * client is the authoritative renderer for nested layouts.
 */
public class Box extends AbstractWidget {

    public static final class Child {
        private final Widget widget;
        private final int grow;

        private Child(Widget widget, int grow) {
            this.widget = widget;
            this.grow = grow;
        }

        public Widget widget() { return widget; }
        public int grow() { return grow; }
    }

    private final String direction;
    private final List<Child> children = new ArrayList<>();
    private int gap;

    public Box(String direction) {
        this(direction, 0);
    }

    public Box(String direction, int gap) {
        this.direction = normalizeDirection(direction);
        this.gap = Math.max(0, gap);
    }

    private static String normalizeDirection(String direction) {
        if (direction == null) return "column";
        String d = direction.trim().toLowerCase();
        if (d.equals("row") || d.equals("horizontal") || d.equals("h")) return "row";
        return "column";
    }

    public Box add(Widget widget) {
        return add(widget, 1);
    }

    public Box add(Widget widget, int grow) {
        if (widget != null) children.add(new Child(widget, Math.max(0, grow)));
        return this;
    }

    public Box gap(int gap) {
        this.gap = Math.max(0, gap);
        return this;
    }

    public String direction() { return direction; }

    public int gap() { return gap; }

    public List<Child> children() { return Collections.unmodifiableList(children); }

    protected String typeName() { return "box"; }

    @Override public int row() { return 0; }
    @Override public int col() { return 0; }
    @Override public int width() { return 0; }

    @Override
    public void paint(Surface s) {
        for (Child c : children) c.widget.paint(s);
    }

    @Override
    public boolean click(int row, int col) {
        for (Child c : children) {
            if (c.widget.click(row, col)) return true;
        }
        return false;
    }

    @Override
    public void onKey(KeyEvent e) {
        for (Child c : children) c.widget.onKey(e);
    }

    @Override
    public String describe(int id) {
        return typeName() + " id=" + id
                + " dir=" + direction
                + " gap=" + gap
                + " style=" + encodeStyles();
    }
}
