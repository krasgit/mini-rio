package rio.apps.designer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Qt-style layouts. A container (or the form) with layout=horizontal|vertical|grid owns the geometry of its
 * direct children: {@link #apply} recomputes it from the container's size, margin and spacing. Runs after
 * every edit, so moving or resizing a container re-arranges its contents. The result is plain absolute
 * geometry, which is what the file stores and the generated code uses.
 *
 * Size policy, simplified from Qt: in the direction a widget cannot grow it keeps its default height and is
 * centred; GroupBox, TabWidget, ListBox, TextBlock, Table and Image grow vertically, everything grows
 * horizontally.
 */
public final class UiLayout {
    private UiLayout() {}

    /** Height of the TabWidget tab strip and the extra top space a GroupBox title needs. */
    static final int TAB_BAR = 30, TITLE = 8;

    public static boolean hasLayout(UiComponent box) {
        return box != null && box.spec().prop("layout") != null && !box.get("layout").equals("none");
    }

    /** True if the widget's geometry is set by its parent's layout. */
    public static boolean managed(UiDocument d, UiComponent c) {
        if (c == null || c.id() == 0) return false;
        UiComponent p = c.parentId() == 0 ? d.form() : d.byId(c.parentId());
        return hasLayout(p);
    }

    static boolean growsVertically(UiComponent c) {
        String t = c.type();
        return t.equals("GroupBox") || t.equals("TabWidget") || t.equals("ListBox") || t.equals("TextBlock")
            || t.equals("Table") || t.equals("Image");
    }

    /** Content rectangle of a container, relative to its top-left: {x, y, w, h}. */
    static int[] content(UiComponent box) {
        int m = box.getInt("margin");
        int x = m, y = m, w = box.width() - 2 * m, h = box.height() - 2 * m;
        if (box.type().equals("GroupBox") && !box.get("title").isEmpty()) { y += TITLE; h -= TITLE; }
        if (box.type().equals("TabWidget")) { y += TAB_BAR; h -= TAB_BAR; }
        return new int[]{x, y, Math.max(0, w), Math.max(0, h)};
    }

    /** Direct children of a container on one page, in list (z) order. */
    static List<UiComponent> children(UiDocument d, UiComponent box, int page, Collection<Integer> exclude) {
        List<UiComponent> out = new ArrayList<UiComponent>();
        for (UiComponent c : d.components()) {
            if (c.parentId() != box.id() || c.page() != page) continue;
            if (exclude != null && exclude.contains(Integer.valueOf(c.id()))) continue;
            out.add(c);
        }
        return out;
    }

    static int pages(UiComponent box) {
        return box.type().equals("TabWidget") ? UiDocument.pageCount(box) : 1;
    }

    /** Lays out the form and every container, parents before their children. */
    public static void apply(UiDocument d) {
        arrange(d, d.form());
        for (UiComponent c : d.components()) if (c.isContainer()) arrange(d, c);
    }

    private static void arrange(UiDocument d, UiComponent box) {
        if (!hasLayout(box)) return;
        String kind = box.get("layout");
        int[] r = content(box);
        int sp = box.getInt("spacing");
        for (int page = 0; page < pages(box); page++) {
            List<UiComponent> kids = children(d, box, page, null);
            if (kids.isEmpty()) continue;
            if (kind.equals("horizontal")) row(kids, r, sp);
            else if (kind.equals("vertical")) column(kids, r, sp);
            else grid(kids, r, sp, Math.max(1, box.getInt("columns")));
        }
    }

    /** Start of slot i when n slots share 'avail' pixels with 'sp' between them. */
    private static int slot(int start, int avail, int sp, int i, int n) {
        return start + (int) ((long) avail * i / n) + i * sp;
    }

    private static int fixedHeight(UiComponent c, int room) {
        return Math.min(c.spec().defH, Math.max(room, c.spec().minH));
    }

    private static void row(List<UiComponent> kids, int[] r, int sp) {
        int n = kids.size(), avail = r[2] - sp * (n - 1);
        for (int i = 0; i < n; i++) {
            UiComponent c = kids.get(i);
            int x = slot(r[0], avail, sp, i, n), w = slot(r[0], avail, sp, i + 1, n) - sp - x;
            int h = growsVertically(c) ? r[3] : fixedHeight(c, r[3]);
            c.setBounds(x, r[1] + (r[3] - h) / 2, w, h);
        }
    }

    private static void column(List<UiComponent> kids, int[] r, int sp) {
        int n = kids.size(), fixed = 0, grow = 0;
        for (UiComponent c : kids) { if (growsVertically(c)) grow++; else fixed += c.spec().defH; }
        if (grow == 0) {
            // nothing can grow: each widget keeps its height and the spare room is shared out evenly
            // between the slots, each widget centred in its slot (how Qt spreads fixed-size widgets)
            int spare = Math.max(0, r[3] - sp * (n - 1) - fixed), y = r[1];
            for (int i = 0; i < n; i++) {
                UiComponent c = kids.get(i);
                int extra = (int) ((long) spare * (i + 1) / n) - (int) ((long) spare * i / n);
                int h = c.spec().defH, sh = h + extra;
                c.setBounds(r[0], y + extra / 2, r[2], h);
                y += sh + sp;
            }
            return;
        }
        int rest = r[3] - sp * (n - 1) - fixed, y = r[1], k = 0;
        for (UiComponent c : kids) {
            int h;
            if (growsVertically(c)) { h = (int) ((long) rest * (k + 1) / grow) - (int) ((long) rest * k / grow); k++; }
            else h = c.spec().defH;
            c.setBounds(r[0], y, r[2], h);
            y += Math.max(h, c.spec().minH) + sp;
        }
    }

    private static void grid(List<UiComponent> kids, int[] r, int sp, int cols) {
        int n = kids.size();
        cols = Math.min(cols, n);
        int rows = (n + cols - 1) / cols;
        int[] rowH = new int[rows];
        boolean[] rowGrows = new boolean[rows];
        int fixed = 0, grow = 0;
        for (int row = 0; row < rows; row++) {
            for (int i = row * cols; i < Math.min(n, row * cols + cols); i++) {
                UiComponent c = kids.get(i);
                if (growsVertically(c)) rowGrows[row] = true;
                rowH[row] = Math.max(rowH[row], c.spec().defH);
            }
            if (rowGrows[row]) grow++; else fixed += rowH[row];
        }
        int availH = r[3] - sp * (rows - 1);
        int[] top = new int[rows];
        if (grow == 0) {
            int spare = Math.max(0, availH - fixed), y = r[1];
            for (int row = 0; row < rows; row++) {
                int extra = (int) ((long) spare * (row + 1) / rows) - (int) ((long) spare * row / rows);
                top[row] = y;
                rowH[row] += extra;
                y += rowH[row] + sp;
            }
        } else {
            int rest = availH - fixed, y = r[1], k = 0;
            for (int row = 0; row < rows; row++) {
                if (rowGrows[row]) { rowH[row] = (int) ((long) rest * (k + 1) / grow) - (int) ((long) rest * k / grow); k++; }
                top[row] = y;
                y += rowH[row] + sp;
            }
        }
        int availW = r[2] - sp * (cols - 1);
        for (int i = 0; i < n; i++) {
            UiComponent c = kids.get(i);
            int row = i / cols, col = i % cols;
            int x = slot(r[0], availW, sp, col, cols), w = slot(r[0], availW, sp, col + 1, cols) - sp - x;
            int h = growsVertically(c) ? rowH[row] : fixedHeight(c, rowH[row]);
            c.setBounds(x, top[row] + (rowH[row] - h) / 2, w, h);
        }
    }

    /**
     * Where a widget dropped at the absolute point (px, py) goes among the laid-out children of a container:
     * the number of children (excluding the moved ones) that come before the point in the layout's order.
     */
    public static int index(UiDocument d, UiComponent box, int page, int px, int py, Collection<Integer> exclude) {
        String kind = box.get("layout");
        List<UiComponent> kids = children(d, box, page, exclude);
        int idx = 0;
        for (int i = 0; i < kids.size(); i++) {
            UiComponent c = kids.get(i);
            int x = d.absX(c), y = d.absY(c), cx = x + c.width() / 2, cy = y + c.height() / 2;
            boolean after;
            if (kind.equals("horizontal")) after = px > cx;
            else if (kind.equals("vertical")) after = py > cy;
            else after = py >= y + c.height() || (py >= y && px > cx);
            if (after) idx = i + 1;
        }
        return idx;
    }
}
