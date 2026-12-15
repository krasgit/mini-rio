package rio.apps.designer;

import rio.core.Wire;

/**
 * Text format "rio-ui 2": one line for the form, then one line per widget in z-order (bottom first).
 * A widget inside a GroupBox/TabWidget has parent=<name> (and page=<tab>), its x/y are relative to the
 * parent, and it is written after the parent.
 * Every line is space separated key=value tokens; values are percent-encoded so they never contain
 * spaces. Everything except the line's first word is in the schema ({@link UiTypes}).
 */
public final class UiSerializer {
    private UiSerializer() {}

    public static String serialize(UiDocument d) {
        StringBuilder out = new StringBuilder("rio-ui 2\n");
        line(out, "form", d.form(), null);
        for (UiComponent c : d.components()) line(out, "widget", c, d.parentOf(c));
        return out.toString();
    }

    /** parent=<name> (and page=<n> inside a TabWidget) appear only for widgets inside a container. */
    private static void line(StringBuilder out, String kind, UiComponent c, UiComponent parent) {
        out.append(kind);
        if (!c.spec().isForm()) out.append(" type=").append(c.type());
        if (parent != null) {
            out.append(" parent=").append(Wire.encode(parent.name()));
            if (parent.type().equals("TabWidget")) out.append(" page=").append(c.page());
        }
        for (UiTypes.Prop p : c.spec().props()) {
            out.append(' ').append(p.key).append('=').append(Wire.encode(c.get(p.key)));
        }
        out.append('\n');
    }
}
