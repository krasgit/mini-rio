package rio.apps.designer;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One widget in a design (or the form itself, type "Form", id 0). Position and size are pixels.
 * Values are read and written by property key so the Property Editor, the file format and the code
 * generator all share the schema in {@link UiTypes}.
 */
public final class UiComponent {
    public static final int MAX = 4000;

    private final int id;
    private final String type;
    private String name;
    private int x, y, width, height;
    /** Id of the containing GroupBox/TabWidget, or 0 for the form. x/y are relative to it. */
    private int parentId;
    /** For children of a TabWidget: the tab index they belong to. */
    private int page;
    private final Map<String, String> props = new LinkedHashMap<>();

    public UiComponent(int id, String type, String name) {
        UiTypes.Spec s = UiTypes.spec(type);
        if (s == null) throw new IllegalArgumentException("unknown type " + type);
        this.id = id; this.type = type; this.name = name;
        this.width = s.defW; this.height = s.defH;
        for (UiTypes.Prop p : s.props()) if (!UiTypes.isCore(p.key)) props.put(p.key, p.def);
    }

    public int id() { return id; }
    public String type() { return type; }
    public String name() { return name; }
    public int x() { return x; }
    public int y() { return y; }
    public int width() { return width; }
    public int height() { return height; }
    public UiTypes.Spec spec() { return UiTypes.spec(type); }
    public int parentId() { return parentId; }
    public int page() { return page; }
    public boolean isContainer() { return spec().container; }

    public String get(String key) {
        switch (key) {
            case "name": return name;
            case "x": return String.valueOf(x);
            case "y": return String.valueOf(y);
            case "width": return String.valueOf(width);
            case "height": return String.valueOf(height);
            default: {
                String v = props.get(key);
                if (v != null) return v;
                UiTypes.Prop p = spec().prop(key);
                return p == null ? "" : p.def;
            }
        }
    }

    public int getInt(String key) {
        try { return Integer.parseInt(get(key)); } catch (NumberFormatException e) { return 0; }
    }
    public boolean getBool(String key) { return "true".equals(get(key)); }
    public String text() { return get("text"); }

    /** Stores an already-validated value (see {@link UiDocument#setProperty}). */
    void setRaw(String key, String v) {
        switch (key) {
            case "name": name = v; break;
            case "x": x = clamp(Integer.parseInt(v), 0, MAX); break;
            case "y": y = clamp(Integer.parseInt(v), 0, MAX); break;
            case "width": width = clamp(Integer.parseInt(v), spec().minW, MAX); break;
            case "height": height = clamp(Integer.parseInt(v), spec().minH, MAX); break;
            default: props.put(key, v);
        }
    }

    void setBounds(int nx, int ny, int nw, int nh) {
        UiTypes.Spec s = spec();
        x = clamp(nx, 0, MAX); y = clamp(ny, 0, MAX);
        width = clamp(nw, s.minW, MAX); height = clamp(nh, s.minH, MAX);
    }

    /** Copy with a new id and name; z-order and form membership are the document's concern. */
    UiComponent copy(int newId, String newName) {
        UiComponent c = new UiComponent(newId, type, newName);
        c.x = x; c.y = y; c.width = width; c.height = height;
        c.parentId = parentId; c.page = page;
        c.props.putAll(props);
        return c;
    }

    void setParent(int parentId, int page) { this.parentId = parentId; this.page = Math.max(0, page); }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
}
