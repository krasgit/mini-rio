package rio.apps.designer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Qt-style layouts. A container (or the form) with layout=horizontal|vertical|grid owns the geometry of its
 * direct children: {@link #apply} recomputes it from the container's size, margin and spacing. Runs after
 * every edit, so moving or resizing a container re-arranges its contents.
 *
 * Every widget has a size policy per direction:
 *   fixed      keeps its width/height exactly;
 *   preferred  keeps its natural size along the layout and fills the cross direction (vertical: only
 *              for types that naturally grow tall, see {@link #growsTall});
 *   expanding  shares the free room along the layout by its stretch weight, and fills the cross direction.
 * In a row a preferred widget is also stretched when nothing in the row expands, so the row is always
 * filled. In a column it keeps its natural height and the spare room is spread between the widgets
 * (a vertical stack of buttons does not turn into tall buttons), like in Qt.
 *
 * These are exactly the rules a CSS flex row/column uses (flex: grow 1 basis / flex: 0 0 size), which is
 * what lets the generator emit nested Box containers that behave the same at run time.
 */
public final class UiLayout {
    private UiLayout() {}

    /** Height of the TabWidget tab strip and the extra top space a GroupBox title needs. */
    static final int TAB_BAR = 30, TITLE = 8;

    public static boolean hasLayout(UiComponent box) {
        return box != null && box.spec().prop("layout") != null && !box.get("layout").equals("none");
    }

    /** True if the widget's geometry is set by its parent's layout (a Split always sets it). */
    public static boolean managed(UiDocument d, UiComponent c) {
        if (c == null || c.id() == 0) return false;
        UiComponent p = c.parentId() == 0 ? d.form() : d.byId(c.parentId());
        return hasLayout(p) || (p != null && p.type().equals("Split"));
    }

    /** Laid out by its own layout, or a Split. */
    public static boolean arranges(UiComponent box) { return hasLayout(box) || (box != null && box.type().equals("Split")); }

    /** Types whose natural vertical behaviour is to take the available height. */
    static boolean growsTall(UiComponent c) {
        String t = c.type();
        return t.equals("GroupBox") || t.equals("TabWidget") || t.equals("Split") || t.equals("ListBox") || t.equals("TextBlock")
            || t.equals("Table") || t.equals("Image");
    }

    static String policy(UiComponent c, boolean horizontal) {
        if (c.spec().prop("hPolicy") == null) return "preferred";
        return c.get(horizontal ? "hPolicy" : "vPolicy");
    }

    /** Size along the main axis when the widget does not expand. */
    static int natural(UiComponent c, boolean horizontal) {
        if (policy(c, horizontal).equals("fixed")) return horizontal ? c.width() : c.height();
        return horizontal ? c.spec().defW : c.spec().defH;
    }

    /** Does the widget take a share of the free room along this axis? */
    static boolean expands(UiComponent c, boolean horizontal) {
        String p = policy(c, horizontal);
        if (p.equals("expanding")) return true;
        if (p.equals("fixed")) return false;
        return !horizontal && growsTall(c);
    }

    /** Does the widget fill the cross direction? */
    static boolean fillsCross(UiComponent c, boolean horizontalCross) {
        String p = policy(c, horizontalCross);
        if (p.equals("fixed")) return false;
        if (p.equals("expanding")) return true;
        return horizontalCross || growsTall(c);
    }

    static int weight(UiComponent c) { return c.spec().prop("stretch") == null ? 1 : Math.max(1, c.getInt("stretch")); }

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

    /** "horizontal", "vertical" or "grid" for containers that lay out; a Split is always laid out. */
    static String kind(UiComponent box) {
        if (box.type().equals("Split")) return box.get("orientation");
        return box.get("layout");
    }

    private static void arrange(UiDocument d, UiComponent box) {
        if (!hasLayout(box) && !box.type().equals("Split")) return;
        String kind = kind(box);
        int[] r = content(box);
        int sp = box.getInt("spacing");
        for (int page = 0; page < pages(box); page++) {
            List<UiComponent> kids = children(d, box, page, null);
            if (kids.isEmpty()) continue;
            if (box.type().equals("Split")) split(box, kids, r, sp);
            else if (kind.equals("horizontal")) line(kids, r, sp, true);
            else if (kind.equals("vertical")) line(kids, r, sp, false);
            else grid(kids, r, sp, Math.max(1, box.getInt("columns")));
        }
    }

    /**
     * Sizes along the main axis for one row (horizontal) or column. 'avail' is the room without spacing.
     * Shared with the code generator through {@link #sizes}.
     */
    static int[] sizes(List<UiComponent> kids, int avail, boolean horizontal) {
        int n = kids.size();
        int[] s = new int[n];
        int fixed = 0, weights = 0;
        boolean any = false;
        for (UiComponent c : kids) if (expands(c, horizontal)) { any = true; weights += weight(c); }
        // nothing expands: every non-fixed widget stretches (Qt fills the line), weight 1 each
        if (!any) for (UiComponent c : kids) if (!policy(c, horizontal).equals("fixed")) weights += 1;
        for (int i = 0; i < n; i++) {
            UiComponent c = kids.get(i);
            boolean grows = any ? expands(c, horizontal) : !policy(c, horizontal).equals("fixed");
            if (!grows) { s[i] = natural(c, horizontal); fixed += s[i]; }
        }
        int rest = Math.max(0, avail - fixed), done = 0, acc = 0;
        for (int i = 0; i < n; i++) {
            UiComponent c = kids.get(i);
            boolean grows = any ? expands(c, horizontal) : !policy(c, horizontal).equals("fixed");
            if (!grows) continue;
            int w = any ? weight(c) : 1;
            int a = (int) ((long) rest * acc / Math.max(1, weights));
            acc += w;
            int b = (int) ((long) rest * acc / Math.max(1, weights));
            s[i] = b - a;
            done += s[i];
        }
        return s;
    }

    /** A column where nothing expands: natural heights, spare room spread evenly around them. */
    static boolean spreads(List<UiComponent> kids, boolean horizontal) {
        if (horizontal) return false;
        for (UiComponent c : kids) if (expands(c, false)) return false;
        return true;
    }

    private static void line(List<UiComponent> kids, int[] r, int sp, boolean horizontal) {
        int n = kids.size();
        int main = horizontal ? r[2] : r[3], cross = horizontal ? r[3] : r[2];
        int[] s;
        int[] gap = new int[n];
        if (spreads(kids, horizontal)) {
            s = new int[n];
            int fixed = 0;
            for (int i = 0; i < n; i++) { s[i] = natural(kids.get(i), false); fixed += s[i]; }
            int spare = Math.max(0, main - sp * (n - 1) - fixed);
            for (int i = 0; i < n; i++) gap[i] = (int) ((long) spare * (i + 1) / n) - (int) ((long) spare * i / n);
        } else {
            s = sizes(kids, main - sp * (n - 1), horizontal);
        }
        int pos = horizontal ? r[0] : r[1];
        for (int i = 0; i < n; i++) {
            UiComponent c = kids.get(i);
            int cs = fillsCross(c, !horizontal) ? cross : Math.min(cross, natural(c, !horizontal));
            int off = (cross - cs) / 2;
            int at = pos + gap[i] / 2;
            if (horizontal) c.setBounds(at, r[1] + off, s[i], cs);
            else c.setBounds(r[0] + off, at, cs, s[i]);
            pos += Math.max(s[i], horizontal ? c.spec().minW : c.spec().minH) + gap[i] + sp;
        }
    }

    /** A Split: the first pane keeps 'firstSize' pixels, the second takes the rest. */
    private static void split(UiComponent box, List<UiComponent> kids, int[] r, int sp) {
        boolean horizontal = box.get("orientation").equals("horizontal");
        int main = horizontal ? r[2] : r[3];
        int second = kids.size() > 1 ? (horizontal ? kids.get(1).spec().minW : kids.get(1).spec().minH) : 0;
        // keep room for the second pane's minimum size, as a real splitter does
        int first = Math.max(0, Math.min(box.getInt("firstSize"), main - sp - second));
        int pos = horizontal ? r[0] : r[1];
        for (int i = 0; i < kids.size(); i++) {
            UiComponent c = kids.get(i);
            int size = i == 0 ? first : (i == 1 ? Math.max(0, main - first - sp) : 0);
            if (horizontal) c.setBounds(pos, r[1], size, r[3]);
            else c.setBounds(r[0], pos, r[2], size);
            pos += size + sp;
        }
    }

    /** Grid = a column of rows; every row is a horizontal line, rows share the height like a vertical line. */
    private static void grid(List<UiComponent> kids, int[] r, int sp, int cols) {
        List<List<UiComponent>> rows = rows(kids, cols);
        int n = rows.size();
        int[] rowH = rowHeights(rows, r[3] - sp * (n - 1));
        int y = r[1];
        int colsUsed = Math.min(cols, kids.size());
        for (int i = 0; i < n; i++) {
            List<UiComponent> row = rows.get(i);
            int availW = r[2] - sp * (colsUsed - 1);
            for (int k = 0; k < row.size(); k++) {
                UiComponent c = row.get(k);
                int x = r[0] + (int) ((long) availW * k / colsUsed) + k * sp;
                int w = r[0] + (int) ((long) availW * (k + 1) / colsUsed) + k * sp - x;
                if (policy(c, true).equals("fixed")) w = Math.min(w, c.width());
                int h = fillsCross(c, false) ? rowH[i] : Math.min(rowH[i], natural(c, false));
                c.setBounds(x, y + (rowH[i] - h) / 2, w, h);
            }
            y += rowH[i] + sp;
        }
    }

    static List<List<UiComponent>> rows(List<UiComponent> kids, int cols) {
        List<List<UiComponent>> rows = new ArrayList<List<UiComponent>>();
        for (int i = 0; i < kids.size(); i += cols) rows.add(new ArrayList<UiComponent>(kids.subList(i, Math.min(kids.size(), i + cols))));
        return rows;
    }

    /** Row heights: a row expands if any widget in it does; otherwise it keeps the tallest natural height. */
    static int[] rowHeights(List<List<UiComponent>> rows, int avail) {
        int n = rows.size();
        int[] h = new int[n];
        boolean[] grows = new boolean[n];
        int fixed = 0, growing = 0;
        for (int i = 0; i < n; i++) {
            for (UiComponent c : rows.get(i)) {
                if (expands(c, false)) grows[i] = true;
                h[i] = Math.max(h[i], natural(c, false));
            }
            if (grows[i]) growing++; else fixed += h[i];
        }
        int rest = Math.max(0, avail - fixed);
        if (growing == 0) {
            // spread the spare room evenly, as in a vertical line where nothing expands
            for (int i = 0; i < n; i++) h[i] += (int) ((long) rest * (i + 1) / n) - (int) ((long) rest * i / n);
            return h;
        }
        int k = 0;
        for (int i = 0; i < n; i++) if (grows[i]) { h[i] = (int) ((long) rest * (k + 1) / growing) - (int) ((long) rest * k / growing); k++; }
        return h;
    }

    /**
     * Where a widget dropped at the absolute point (px, py) goes among the laid-out children of a container:
     * the number of children (excluding the moved ones) that come before the point in the layout's order.
     */
    public static int index(UiDocument d, UiComponent box, int page, int px, int py, Collection<Integer> exclude) {
        String kind = kind(box);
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
