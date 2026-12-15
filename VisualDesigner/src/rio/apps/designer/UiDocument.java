package rio.apps.designer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The design: one form (id 0) plus an ordered list of widgets. List order is z-order, last is on top.
 * Widgets may sit inside a container (GroupBox, TabWidget); their x/y are then relative to it, and the
 * list keeps every container's descendants directly after it (so a container is always drawn below its
 * children). All edits that need validation go through {@link #setProperty}; geometry helpers snap
 * nothing by themselves, callers (the canvas) decide about the grid.
 */
public final class UiDocument {
    private final UiComponent form = new UiComponent(0, "Form", "MainForm");
    private final List<UiComponent> widgets = new ArrayList<>();
    private int nextId = 1;

    public UiComponent form() { return form; }
    public List<UiComponent> components() { return Collections.unmodifiableList(widgets); }
    public int size() { return widgets.size(); }

    public UiComponent byId(int id) {
        if (id == 0) return form;
        for (UiComponent c : widgets) if (c.id() == id) return c;
        return null;
    }
    public UiComponent byName(String name) {
        if (form.name().equals(name)) return form;
        for (UiComponent c : widgets) if (c.name().equals(name)) return c;
        return null;
    }

    /** First free name like button1, button2 ... based on the type's base name. */
    public String freeName(String base) {
        for (int i = 1; ; i++) {
            String n = base + i;
            if (byName(n) == null) return n;
        }
    }

    public UiComponent add(String type, int x, int y) {
        UiTypes.Spec s = UiTypes.get(type);
        if (s == null) throw new IllegalArgumentException("unknown type " + type);
        UiComponent c = new UiComponent(nextId++, type, freeName(s.base));
        c.setBounds(x, y, s.defW, s.defH);
        widgets.add(c);
        return c;
    }

    /** Adds a parsed component, keeping its id. */
    void addLoaded(UiComponent c) { widgets.add(c); nextId = Math.max(nextId, c.id() + 1); }
    int takeId() { return nextId++; }
    void clear() { widgets.clear(); nextId = 1; }

    /** Removes the widgets and everything inside them. */
    public void remove(Collection<Integer> ids) {
        final Set<Integer> all = withDescendants(ids);
        widgets.removeIf(c -> all.contains(c.id()));
    }

    /** Validated property write. Name uniqueness is enforced here. */
    public void setProperty(UiComponent c, String key, String raw) {
        UiTypes.Prop p = c.spec().prop(key);
        if (p == null) throw new IllegalArgumentException("unknown property " + key);
        String v = UiTypes.normalize(p, raw);
        if (key.equals("name")) {
            UiComponent other = byName(v);
            if (other != null && other != c) throw new IllegalArgumentException("name '" + v + "' is already used");
        }
        c.setRaw(key, v);
        if (c.type().equals("TabWidget") && key.equals("items")) {
            int n = pageCount(c);
            for (UiComponent k : widgets) if (k.parentId() == c.id() && k.page() >= n) k.setParent(c.id(), n - 1);
        }
    }

    public void setGeometry(UiComponent c, int x, int y, int w, int h) { c.setBounds(x, y, w, h); }

    /**
     * Moves widgets together (children follow their container automatically); the whole group stops at
     * the edge of its container so relative positions are kept.
     */
    public void move(Collection<Integer> ids, int dx, int dy) {
        List<UiComponent> roots = roots(ids);
        if (roots.isEmpty()) return;
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE;
        for (UiComponent c : roots) { minX = Math.min(minX, c.x()); minY = Math.min(minY, c.y()); }
        int ddx = Math.max(dx, -minX), ddy = Math.max(dy, -minY);
        for (UiComponent c : roots) c.setBounds(c.x() + ddx, c.y() + ddy, c.width(), c.height());
    }

    /** Copies the widgets with everything inside them, offset by dx,dy, in the same parent. Returns the new root ids. */
    public List<Integer> duplicate(Collection<Integer> ids, int dx, int dy) {
        List<UiComponent> roots = roots(ids);
        List<Integer> out = new ArrayList<>();
        for (UiComponent r : roots) {
            List<UiComponent> tree = subtree(r);
            List<UiComponent> copies = copyTree(tree, r.parentId(), r.page());
            UiComponent nr = copies.get(0);
            nr.setBounds(nr.x() + dx, nr.y() + dy, nr.width(), nr.height());
            insertSubtree(copies);
            out.add(nr.id());
        }
        return out;
    }

    /** Detached copies for the clipboard: each selected widget with its contents, as a top-level tree. */
    public List<UiComponent> snapshot(Collection<Integer> ids) {
        List<UiComponent> out = new ArrayList<>();
        for (UiComponent r : roots(ids)) {
            int ax = absX(r), ay = absY(r);
            List<UiComponent> tree = subtree(r);
            for (int i = 0; i < tree.size(); i++) {
                UiComponent c = tree.get(i).copy(tree.get(i).id(), tree.get(i).name());
                if (i == 0) { c.setParent(0, 0); c.setBounds(ax, ay, c.width(), c.height()); }
                out.add(c);
            }
        }
        return out;
    }

    /** Adds the clipboard trees on the form, offset by dx,dy, with fresh ids and unique names. Returns the new root ids. */
    public List<Integer> paste(List<UiComponent> clip, int dx, int dy) {
        List<Integer> out = new ArrayList<>();
        int i = 0;
        while (i < clip.size()) {
            // a clipboard root is a component whose parent is not in the clipboard
            List<UiComponent> tree = new ArrayList<>();
            tree.add(clip.get(i));
            Set<Integer> inTree = new HashSet<>();
            inTree.add(Integer.valueOf(clip.get(i).id()));
            int j = i + 1;
            while (j < clip.size() && inTree.contains(Integer.valueOf(clip.get(j).parentId()))) {
                tree.add(clip.get(j));
                inTree.add(Integer.valueOf(clip.get(j).id()));
                j++;
            }
            List<UiComponent> copies = copyTree(tree, 0, 0);
            UiComponent nr = copies.get(0);
            nr.setBounds(nr.x() + dx, nr.y() + dy, nr.width(), nr.height());
            widgets.addAll(copies);
            out.add(nr.id());
            i = j;
        }
        return out;
    }

    /** Copies a subtree (root first, DFS order), giving fresh ids and unique names and rewiring parents. */
    private List<UiComponent> copyTree(List<UiComponent> tree, int rootParent, int rootPage) {
        java.util.Map<Integer, Integer> idMap = new java.util.HashMap<>();
        List<UiComponent> out = new ArrayList<>();
        Set<String> taken = new HashSet<>();
        for (UiComponent c : tree) {
            String base = stripDigits(c.name());
            if (base.isEmpty()) base = c.spec().base;
            String name = null;
            for (int k = 1; name == null; k++) {
                String cand = base + k;
                if (byName(cand) == null && !taken.contains(cand)) name = cand;
            }
            taken.add(name);
            UiComponent n = c.copy(nextId++, name);
            idMap.put(Integer.valueOf(c.id()), Integer.valueOf(n.id()));
            if (out.isEmpty()) n.setParent(rootParent, rootPage);
            else n.setParent(idMap.get(Integer.valueOf(c.parentId())).intValue(), c.page());
            out.add(n);
        }
        return out;
    }

    /** Inserts a copied subtree right after the last descendant of its parent, so the order stays DFS. */
    private void insertSubtree(List<UiComponent> copies) {
        int parent = copies.get(0).parentId();
        int at = widgets.size();
        if (parent != 0) {
            UiComponent p = byId(parent);
            List<UiComponent> st = subtree(p);
            at = widgets.indexOf(st.get(st.size() - 1)) + 1;
        }
        widgets.addAll(at, copies);
    }

    // ---- z-order (among siblings; a container always moves with its contents) ----
    public void bringToFront(Collection<Integer> ids) { reorder(ids, 2); }
    public void sendToBack(Collection<Integer> ids) { reorder(ids, -2); }
    public void raise(Collection<Integer> ids) { reorder(ids, 1); }
    public void lower(Collection<Integer> ids) { reorder(ids, -1); }

    /** how: 2 = to front, -2 = to back, 1 = one step up, -1 = one step down. */
    private void reorder(Collection<Integer> ids, int how) {
        Set<Integer> want = new HashSet<>();
        for (UiComponent r : roots(ids)) want.add(Integer.valueOf(r.id()));
        if (want.isEmpty()) return;
        Set<Integer> parents = new HashSet<>();
        for (Integer id : want) parents.add(Integer.valueOf(byId(id.intValue()).parentId()));
        java.util.Map<Integer, List<Integer>> kids = new java.util.HashMap<>();
        for (UiComponent c : widgets) {
            Integer key = Integer.valueOf(c.parentId());
            List<Integer> l = kids.get(key);
            if (l == null) { l = new ArrayList<>(); kids.put(key, l); }
            l.add(Integer.valueOf(c.id()));
        }
        for (Integer par : parents) {
            List<Integer> l = kids.get(par);
            if (how == 2 || how == -2) {
                List<Integer> sel = new ArrayList<>(), rest = new ArrayList<>();
                for (Integer id : l) (want.contains(id) ? sel : rest).add(id);
                l.clear();
                if (how == 2) { l.addAll(rest); l.addAll(sel); } else { l.addAll(sel); l.addAll(rest); }
            } else if (how == 1) {
                for (int i = l.size() - 2; i >= 0; i--)
                    if (want.contains(l.get(i)) && !want.contains(l.get(i + 1))) { Integer a = l.get(i); l.set(i, l.get(i + 1)); l.set(i + 1, a); }
            } else {
                for (int i = 1; i < l.size(); i++)
                    if (want.contains(l.get(i)) && !want.contains(l.get(i - 1))) { Integer a = l.get(i); l.set(i, l.get(i - 1)); l.set(i - 1, a); }
            }
        }
        rebuildOrder(kids);
    }

    /** Puts the list in DFS order following the given child order per parent (form = 0). */
    private void rebuildOrder(java.util.Map<Integer, List<Integer>> kids) {
        List<UiComponent> out = new ArrayList<>();
        dfs(Integer.valueOf(0), kids, out);
        widgets.clear();
        widgets.addAll(out);
    }
    private void dfs(Integer parent, java.util.Map<Integer, List<Integer>> kids, List<UiComponent> out) {
        List<Integer> l = kids.get(parent);
        if (l == null) return;
        for (Integer id : l) {
            UiComponent c = byIdIn(id.intValue());
            if (c == null) continue;
            out.add(c);
            dfs(id, kids, out);
        }
    }
    private UiComponent byIdIn(int id) {
        for (UiComponent c : widgets) if (c.id() == id) return c;
        return null;
    }
    /** Restores DFS order (children right after their container), keeping the relative order of siblings. */
    void normalize() {
        java.util.Map<Integer, List<Integer>> kids = new java.util.HashMap<>();
        for (UiComponent c : widgets) {
            Integer key = Integer.valueOf(c.parentId());
            List<Integer> l = kids.get(key);
            if (l == null) { l = new ArrayList<>(); kids.put(key, l); }
            l.add(Integer.valueOf(c.id()));
        }
        rebuildOrder(kids);
    }

    // ---- hierarchy ----

    public UiComponent parentOf(UiComponent c) { return c.parentId() == 0 ? null : byId(c.parentId()); }

    /** Absolute position inside the form. */
    public int absX(UiComponent c) { int x = 0; for (UiComponent p = c; p != null && p.id() != 0; p = parentOf(p)) x += p.x() + contentX(parentOf(p)); return x; }
    public int absY(UiComponent c) { int y = 0; for (UiComponent p = c; p != null && p.id() != 0; p = parentOf(p)) y += p.y() + contentY(parentOf(p)); return y; }
    /** Offset of a container's content area from its own top-left (0 for the form and group boxes). */
    private static int contentX(UiComponent parent) { return 0; }
    private static int contentY(UiComponent parent) { return 0; }

    public int depth(UiComponent c) { int d = 0; for (UiComponent p = parentOf(c); p != null; p = parentOf(p)) d++; return d; }

    public boolean isAncestor(UiComponent maybeAncestor, UiComponent c) {
        for (UiComponent p = parentOf(c); p != null; p = parentOf(p)) if (p == maybeAncestor) return true;
        return false;
    }

    /** The widget and everything inside it, in list (DFS) order. */
    public List<UiComponent> subtree(UiComponent root) {
        List<UiComponent> out = new ArrayList<>();
        for (UiComponent c : widgets) if (c == root || isAncestor(root, c)) out.add(c);
        return out;
    }

    /** Selected widgets that are not inside another selected widget. */
    public List<UiComponent> roots(Collection<Integer> ids) {
        List<UiComponent> out = new ArrayList<>();
        for (UiComponent c : widgets) {
            if (!ids.contains(Integer.valueOf(c.id()))) continue;
            boolean nested = false;
            for (UiComponent p = parentOf(c); p != null; p = parentOf(p)) if (ids.contains(Integer.valueOf(p.id()))) { nested = true; break; }
            if (!nested) out.add(c);
        }
        return out;
    }

    private Set<Integer> withDescendants(Collection<Integer> ids) {
        Set<Integer> out = new HashSet<>();
        for (UiComponent r : roots(ids)) for (UiComponent c : subtree(r)) out.add(Integer.valueOf(c.id()));
        return out;
    }

    /** Number of pages of a TabWidget (at least 1). */
    public static int pageCount(UiComponent tabs) {
        int n = 0;
        for (String s : tabs.get("items").split(",")) if (!s.trim().isEmpty()) n++;
        return Math.max(1, n);
    }

    /** Visible on the canvas: every TabWidget above it shows the page that leads to it. */
    public boolean isVisible(UiComponent c) {
        UiComponent child = c;
        for (UiComponent p = parentOf(c); p != null; child = p, p = parentOf(p)) {
            if (p.type().equals("TabWidget") && Math.min(p.getInt("currentIndex"), pageCount(p) - 1) != child.page()) return false;
        }
        return true;
    }

    /** Makes a hidden widget visible by switching the tabs above it. Returns true if anything changed. */
    public boolean reveal(UiComponent c) {
        boolean changed = false;
        UiComponent child = c;
        for (UiComponent p = parentOf(c); p != null; child = p, p = parentOf(p)) {
            if (p.type().equals("TabWidget") && p.getInt("currentIndex") != child.page()) {
                p.setRaw("currentIndex", String.valueOf(child.page()));
                changed = true;
            }
        }
        return changed;
    }

    /**
     * Moves a widget into a new parent (0 = form) at the given absolute position, keeping it on screen
     * where it was dropped. Refuses to put a container into itself or its own contents.
     */
    public void reparent(UiComponent c, int newParent, int page, int absX, int absY) {
        UiComponent p = newParent == 0 ? null : byId(newParent);
        if (newParent != 0 && (p == null || !p.isContainer())) throw new IllegalArgumentException("not a container");
        if (p != null && c.parentId() != newParent) checkRoom(p);
        if (p != null && (p == c || isAncestor(c, p))) throw new IllegalArgumentException("cannot put a container inside itself");
        int px = p == null ? 0 : absX(p) + contentX(p), py = p == null ? 0 : absY(p) + contentY(p);
        int pg = p != null && p.type().equals("TabWidget") ? Math.max(0, Math.min(page, pageCount(p) - 1)) : 0;
        boolean moved = c.parentId() != newParent || c.page() != pg;
        c.setParent(newParent, pg);
        c.setBounds(absX - px, absY - py, c.width(), c.height());
        if (moved) {
            // the widget goes on top of its new siblings
            List<UiComponent> tree = subtree(c);
            widgets.removeAll(tree);
            if (newParent == 0) widgets.addAll(tree);
            else {
                List<UiComponent> st = subtree(p);
                widgets.addAll(widgets.indexOf(st.get(st.size() - 1)) + 1, tree);
            }
        }
    }

    /** Adds a widget inside a container (0 = form) at a position relative to it. */
    public UiComponent addTo(String type, int parent, int page, int x, int y) {
        UiComponent c = add(type, x, y);
        if (parent != 0) {
            UiComponent p = byId(parent);
            if (p == null || !p.isContainer()) { widgets.remove(c); throw new IllegalArgumentException("not a container"); }
            try { checkRoom(p); } catch (IllegalArgumentException e) { widgets.remove(c); throw e; }
            int pg = p.type().equals("TabWidget") ? Math.max(0, Math.min(page, pageCount(p) - 1)) : 0;
            widgets.remove(c);
            c.setParent(parent, pg);
            List<UiComponent> st = subtree(p);
            widgets.add(widgets.indexOf(st.get(st.size() - 1)) + 1, c);
        }
        return c;
    }

    /** A Split holds exactly two panes; refuses a third. */
    private void checkRoom(UiComponent box) {
        if (!box.type().equals("Split")) return;
        int n = 0;
        for (UiComponent k : widgets) if (k.parentId() == box.id()) n++;
        if (n >= 2) throw new IllegalArgumentException(box.name() + " already has two panes; put a GroupBox with a layout in a pane to hold more");
    }

    /** Re-arranges the children of every container that has a layout. */
    public void applyLayouts() { UiLayout.apply(this); }

    /**
     * Puts widgets into a container (0 = form) at a position among its children on one page, e.g. after a
     * drag into a layout. Their geometry is then set by the next {@link #applyLayouts}.
     */
    public void placeAt(List<UiComponent> roots, int parent, int page, int index) {
        for (UiComponent c : roots) reparent(c, parent, page, absX(c), absY(c));
        UiComponent box = parent == 0 ? form : byId(parent);
        int pg = roots.isEmpty() ? page : roots.get(0).page();
        Set<Integer> moving = new HashSet<>();
        for (UiComponent c : roots) moving.add(Integer.valueOf(c.id()));
        List<Integer> samePage = new ArrayList<>(), otherPages = new ArrayList<>();
        for (UiComponent c : widgets) {
            if (c.parentId() != box.id() || moving.contains(Integer.valueOf(c.id()))) continue;
            (c.page() == pg ? samePage : otherPages).add(Integer.valueOf(c.id()));
        }
        int at = Math.max(0, Math.min(index, samePage.size()));
        List<Integer> ordered = new ArrayList<>(samePage.subList(0, at));
        for (UiComponent c : roots) ordered.add(Integer.valueOf(c.id()));
        ordered.addAll(samePage.subList(at, samePage.size()));
        java.util.Map<Integer, List<Integer>> kids = new java.util.HashMap<>();
        for (UiComponent c : widgets) {
            Integer key = Integer.valueOf(c.parentId());
            List<Integer> l = kids.get(key);
            if (l == null) { l = new ArrayList<>(); kids.put(key, l); }
            l.add(Integer.valueOf(c.id()));
        }
        List<Integer> mine = new ArrayList<>(otherPages);
        mine.addAll(ordered);
        kids.put(Integer.valueOf(box.id()), mine);
        rebuildOrder(kids);
    }

    /** A borderless, titleless GroupBox: what "Lay Out" creates around a selection (Qt's layout item). */
    public static boolean isLayoutWrapper(UiComponent c) {
        return c != null && c.type().equals("GroupBox") && !c.getBool("border") && c.get("title").isEmpty();
    }

    /**
     * Wraps sibling widgets in a new borderless GroupBox with the given layout, sized to their bounding box.
     * Children go in in the order they appear on screen. Returns the new container.
     */
    public UiComponent wrapInLayout(Collection<Integer> ids, String kind) {
        List<UiComponent> roots = roots(ids);
        if (roots.isEmpty()) throw new IllegalArgumentException("nothing selected");
        int parent = roots.get(0).parentId(), page = roots.get(0).page();
        for (UiComponent c : roots) {
            if (c.parentId() != parent || c.page() != page) throw new IllegalArgumentException("select widgets that have the same parent");
        }
        int l = Integer.MAX_VALUE, t = Integer.MAX_VALUE, r = Integer.MIN_VALUE, b = Integer.MIN_VALUE;
        for (UiComponent c : roots) {
            l = Math.min(l, absX(c)); t = Math.min(t, absY(c));
            r = Math.max(r, absX(c) + c.width()); b = Math.max(b, absY(c) + c.height());
        }
        // visual order: rows top to bottom (a widget starting above the middle of the row's first one is in that row)
        List<UiComponent> byY = new ArrayList<>(roots);
        byY.sort((p1, p2) -> Integer.compare(absY(p1), absY(p2)));
        List<List<UiComponent>> rows = new ArrayList<>();
        for (UiComponent c : byY) {
            List<UiComponent> last = rows.isEmpty() ? null : rows.get(rows.size() - 1);
            if (last != null && absY(c) < absY(last.get(0)) + last.get(0).height() / 2) last.add(c);
            else { List<UiComponent> nr = new ArrayList<>(); nr.add(c); rows.add(nr); }
        }
        List<UiComponent> ordered = new ArrayList<>();
        int cols = 1;
        if (kind.equals("horizontal")) {
            ordered.addAll(roots);
            ordered.sort((p1, p2) -> Integer.compare(absX(p1), absX(p2)));
        } else if (kind.equals("vertical")) {
            ordered.addAll(byY);
        } else {
            for (List<UiComponent> row : rows) {
                row.sort((p1, p2) -> Integer.compare(absX(p1), absX(p2)));
                ordered.addAll(row);
                cols = Math.max(cols, row.size());
            }
        }
        UiComponent box = parentOf(roots.get(0));
        int px = box == null ? 0 : absX(box), py = box == null ? 0 : absY(box);
        UiComponent w = addTo("GroupBox", parent, page, l - px, t - py);
        String base = kind.equals("horizontal") ? "horizontalLayout" : kind.equals("vertical") ? "verticalLayout" : "gridLayout";
        w.setRaw("name", freeName(base));
        w.setRaw("title", "");
        w.setRaw("border", "false");
        w.setRaw("margin", "0");
        w.setRaw("layout", kind);
        w.setRaw("columns", String.valueOf(cols));
        // Never smaller than what the contents need, or the layout would squeeze them below their height.
        int sp = w.getInt("spacing"), needH;
        if (kind.equals("horizontal")) {
            needH = 0;
            for (UiComponent c : ordered) needH = Math.max(needH, c.spec().defH);
        } else if (kind.equals("vertical")) {
            needH = sp * (ordered.size() - 1);
            for (UiComponent c : ordered) needH += c.spec().defH;
        } else {
            needH = sp * ((ordered.size() + cols - 1) / cols - 1);
            for (int i = 0; i < ordered.size(); i += cols) {
                int rowH = 0;
                for (int k = i; k < Math.min(ordered.size(), i + cols); k++) rowH = Math.max(rowH, ordered.get(k).spec().defH);
                needH += rowH;
            }
        }
        w.setBounds(l - px, t - py, r - l, Math.max(b - t, needH));
        for (UiComponent c : ordered) reparent(c, w.id(), 0, absX(c), absY(c));
        return w;
    }

    /** Removes a layout wrapper, leaving its children where they are on screen. */
    public void unwrap(UiComponent wrapper) {
        List<UiComponent> kids = new ArrayList<>();
        for (UiComponent c : widgets) if (c.parentId() == wrapper.id()) kids.add(c);
        for (UiComponent c : kids) reparent(c, wrapper.parentId(), wrapper.page(), absX(c), absY(c));
        widgets.remove(wrapper);
    }

    /** Sets the page of a TabWidget child (moves it to another tab). */
    public void setPage(UiComponent c, int page) {
        UiComponent p = parentOf(c);
        if (p == null || !p.type().equals("TabWidget")) throw new IllegalArgumentException("only widgets inside a TabWidget have a page");
        c.setParent(p.id(), Math.max(0, Math.min(page, pageCount(p) - 1)));
    }

    // ---- layout ----
    public enum Align { LEFT, RIGHT, TOP, BOTTOM, HCENTER, VCENTER, SAME_WIDTH, SAME_HEIGHT, DISTRIBUTE_H, DISTRIBUTE_V }

    /** Aligns relative to the whole selection (Qt behaviour); needs at least 2 widgets (3 for distribute). */
    public void align(Collection<Integer> ids, Align mode) {
        List<UiComponent> sel = roots(ids);
        if (sel.size() < 2) return;
        int l = Integer.MAX_VALUE, t = Integer.MAX_VALUE, r = Integer.MIN_VALUE, b = Integer.MIN_VALUE;
        for (UiComponent c : sel) {
            l = Math.min(l, absX(c)); t = Math.min(t, absY(c));
            r = Math.max(r, absX(c) + c.width()); b = Math.max(b, absY(c) + c.height());
        }
        UiComponent first = sel.get(0);
        switch (mode) {
            case LEFT: for (UiComponent c : sel) setAbs(c, l, absY(c)); break;
            case RIGHT: for (UiComponent c : sel) setAbs(c, r - c.width(), absY(c)); break;
            case TOP: for (UiComponent c : sel) setAbs(c, absX(c), t); break;
            case BOTTOM: for (UiComponent c : sel) setAbs(c, absX(c), b - c.height()); break;
            case HCENTER: for (UiComponent c : sel) setAbs(c, (l + r - c.width()) / 2, absY(c)); break;
            case VCENTER: for (UiComponent c : sel) setAbs(c, absX(c), (t + b - c.height()) / 2); break;
            case SAME_WIDTH: for (UiComponent c : sel) c.setBounds(c.x(), c.y(), first.width(), c.height()); break;
            case SAME_HEIGHT: for (UiComponent c : sel) c.setBounds(c.x(), c.y(), c.width(), first.height()); break;
            case DISTRIBUTE_H: distribute(sel, true); break;
            case DISTRIBUTE_V: distribute(sel, false); break;
            default: break;
        }
    }

    /** Places a widget at an absolute form position without changing its parent. */
    public void setAbs(UiComponent c, int ax, int ay) {
        UiComponent p = parentOf(c);
        int px = p == null ? 0 : absX(p) + contentX(p), py = p == null ? 0 : absY(p) + contentY(p);
        c.setBounds(ax - px, ay - py, c.width(), c.height());
    }

    private void distribute(List<UiComponent> sel, final boolean horizontal) {
        if (sel.size() < 3) return;
        List<UiComponent> s = new ArrayList<>(sel);
        s.sort((a, b) -> horizontal ? Integer.compare(absX(a), absX(b)) : Integer.compare(absY(a), absY(b)));
        UiComponent a = s.get(0), z = s.get(s.size() - 1);
        int total = 0;
        for (UiComponent c : s) total += horizontal ? c.width() : c.height();
        int span = horizontal ? (absX(z) + z.width() - absX(a)) : (absY(z) + z.height() - absY(a));
        int gap = (span - total) / (s.size() - 1);
        int pos = horizontal ? absX(a) : absY(a);
        for (UiComponent c : s) {
            if (horizontal) setAbs(c, pos, absY(c)); else setAbs(c, absX(c), pos);
            pos += (horizontal ? c.width() : c.height()) + gap;
        }
    }

    private static String stripDigits(String s) {
        int e = s.length();
        while (e > 0 && Character.isDigit(s.charAt(e - 1))) e--;
        return s.substring(0, e);
    }

    private void swap(int i, int j) {
        UiComponent a = widgets.get(i);
        widgets.set(i, widgets.get(j));
        widgets.set(j, a);
    }

    /** Replaces the whole content with a copy of another document (used by undo/redo and Load). */
    public void replaceWith(UiDocument other) {
        for (UiTypes.Prop p : form.spec().props()) form.setRaw(p.key, other.form.get(p.key));
        widgets.clear();
        nextId = 1;
        java.util.Map<Integer, Integer> idMap = new java.util.HashMap<>();
        for (UiComponent c : other.widgets) {
            UiComponent n = c.copy(nextId++, c.name());
            idMap.put(Integer.valueOf(c.id()), Integer.valueOf(n.id()));
            if (c.parentId() != 0) n.setParent(idMap.get(Integer.valueOf(c.parentId())).intValue(), c.page());
            widgets.add(n);
        }
        applyLayouts();
    }

    /** Names must be unique; used by the parser and tests. */
    public boolean namesUnique() {
        Set<String> seen = new HashSet<>();
        seen.add(form.name());
        for (UiComponent c : widgets) if (!seen.add(c.name())) return false;
        return true;
    }
}
