package rio.apps.designer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The design: one form (id 0) plus an ordered list of widgets. List order is z-order, last is on top.
 * All edits that need validation go through {@link #setProperty}; geometry helpers snap nothing by
 * themselves, callers (the canvas) decide about the grid.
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

    public void remove(Collection<Integer> ids) {
        widgets.removeIf(c -> ids.contains(c.id()));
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
    }

    public void setGeometry(UiComponent c, int x, int y, int w, int h) { c.setBounds(x, y, w, h); }

    /** Moves widgets together; the whole group stops at the form edge so relative positions are kept. */
    public void move(Collection<Integer> ids, int dx, int dy) {
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE;
        for (UiComponent c : widgets) if (ids.contains(c.id())) { minX = Math.min(minX, c.x()); minY = Math.min(minY, c.y()); }
        if (minX == Integer.MAX_VALUE) return;
        int ddx = Math.max(dx, -minX), ddy = Math.max(dy, -minY);
        for (UiComponent c : widgets) if (ids.contains(c.id())) c.setBounds(c.x() + ddx, c.y() + ddy, c.width(), c.height());
    }

    /** Copies the widgets (keeping their relative z-order), offset by dx,dy. Returns the new ids. */
    public List<Integer> duplicate(Collection<Integer> ids, int dx, int dy) {
        List<UiComponent> src = new ArrayList<>();
        for (UiComponent c : widgets) if (ids.contains(c.id())) src.add(c);
        List<Integer> out = new ArrayList<>();
        for (UiComponent c : src) {
            String base = stripDigits(c.name());
            UiComponent n = c.copy(nextId++, freeName(base.isEmpty() ? c.spec().base : base));
            n.setBounds(n.x() + dx, n.y() + dy, n.width(), n.height());
            widgets.add(n);
            out.add(n.id());
        }
        return out;
    }

    /** Detached copies for the clipboard (ids and names are reassigned on paste). */
    public List<UiComponent> snapshot(Collection<Integer> ids) {
        List<UiComponent> out = new ArrayList<>();
        for (UiComponent c : widgets) if (ids.contains(c.id())) out.add(c.copy(0, c.name()));
        return out;
    }

    /** Adds copies of clipboard widgets, offset by dx,dy, with fresh ids and unique names. */
    public List<Integer> paste(List<UiComponent> clip, int dx, int dy) {
        List<Integer> out = new ArrayList<>();
        for (UiComponent c : clip) {
            String base = stripDigits(c.name());
            UiComponent n = c.copy(nextId++, freeName(base.isEmpty() ? c.spec().base : base));
            n.setBounds(n.x() + dx, n.y() + dy, n.width(), n.height());
            widgets.add(n);
            out.add(n.id());
        }
        return out;
    }

    // ---- z-order ----
    public void bringToFront(Collection<Integer> ids) {
        List<UiComponent> sel = take(ids); widgets.addAll(sel);
    }
    public void sendToBack(Collection<Integer> ids) {
        List<UiComponent> sel = take(ids); widgets.addAll(0, sel);
    }
    public void raise(Collection<Integer> ids) {
        for (int i = widgets.size() - 2; i >= 0; i--)
            if (ids.contains(widgets.get(i).id()) && !ids.contains(widgets.get(i + 1).id())) swap(i, i + 1);
    }
    public void lower(Collection<Integer> ids) {
        for (int i = 1; i < widgets.size(); i++)
            if (ids.contains(widgets.get(i).id()) && !ids.contains(widgets.get(i - 1).id())) swap(i, i - 1);
    }
    private List<UiComponent> take(Collection<Integer> ids) {
        List<UiComponent> sel = new ArrayList<>();
        for (UiComponent c : widgets) if (ids.contains(c.id())) sel.add(c);
        widgets.removeAll(sel);
        return sel;
    }

    // ---- layout ----
    public enum Align { LEFT, RIGHT, TOP, BOTTOM, HCENTER, VCENTER, SAME_WIDTH, SAME_HEIGHT, DISTRIBUTE_H, DISTRIBUTE_V }

    /** Aligns relative to the whole selection (Qt behaviour); needs at least 2 widgets (3 for distribute). */
    public void align(Collection<Integer> ids, Align mode) {
        List<UiComponent> sel = new ArrayList<>();
        for (UiComponent c : widgets) if (ids.contains(c.id())) sel.add(c);
        if (sel.size() < 2) return;
        int l = Integer.MAX_VALUE, t = Integer.MAX_VALUE, r = Integer.MIN_VALUE, b = Integer.MIN_VALUE;
        for (UiComponent c : sel) {
            l = Math.min(l, c.x()); t = Math.min(t, c.y());
            r = Math.max(r, c.x() + c.width()); b = Math.max(b, c.y() + c.height());
        }
        UiComponent first = sel.get(0);
        switch (mode) {
            case LEFT: for (UiComponent c : sel) c.setBounds(l, c.y(), c.width(), c.height()); break;
            case RIGHT: for (UiComponent c : sel) c.setBounds(r - c.width(), c.y(), c.width(), c.height()); break;
            case TOP: for (UiComponent c : sel) c.setBounds(c.x(), t, c.width(), c.height()); break;
            case BOTTOM: for (UiComponent c : sel) c.setBounds(c.x(), b - c.height(), c.width(), c.height()); break;
            case HCENTER: for (UiComponent c : sel) c.setBounds((l + r - c.width()) / 2, c.y(), c.width(), c.height()); break;
            case VCENTER: for (UiComponent c : sel) c.setBounds(c.x(), (t + b - c.height()) / 2, c.width(), c.height()); break;
            case SAME_WIDTH: for (UiComponent c : sel) c.setBounds(c.x(), c.y(), first.width(), c.height()); break;
            case SAME_HEIGHT: for (UiComponent c : sel) c.setBounds(c.x(), c.y(), c.width(), first.height()); break;
            case DISTRIBUTE_H: distribute(sel, true); break;
            case DISTRIBUTE_V: distribute(sel, false); break;
            default: break;
        }
    }

    private static void distribute(List<UiComponent> sel, boolean horizontal) {
        if (sel.size() < 3) return;
        List<UiComponent> s = new ArrayList<>(sel);
        s.sort((a, b) -> horizontal ? Integer.compare(a.x(), b.x()) : Integer.compare(a.y(), b.y()));
        UiComponent a = s.get(0), z = s.get(s.size() - 1);
        int total = 0;
        for (UiComponent c : s) total += horizontal ? c.width() : c.height();
        int span = horizontal ? (z.x() + z.width() - a.x()) : (z.y() + z.height() - a.y());
        int gap = (span - total) / (s.size() - 1);
        int pos = horizontal ? a.x() : a.y();
        for (UiComponent c : s) {
            if (horizontal) c.setBounds(pos, c.y(), c.width(), c.height()); else c.setBounds(c.x(), pos, c.width(), c.height());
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
        for (UiComponent c : other.widgets) {
            UiComponent n = c.copy(nextId++, c.name());
            widgets.add(n);
        }
    }

    /** Names must be unique; used by the parser and tests. */
    public boolean namesUnique() {
        Set<String> seen = new HashSet<>();
        seen.add(form.name());
        for (UiComponent c : widgets) if (!seen.add(c.name())) return false;
        return true;
    }
}
