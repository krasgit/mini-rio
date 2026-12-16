package rio.ui;

import rio.core.Wire;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Common base for widgets that support per-instance inline style
 * overrides. Solves two problems the static rio.css approach had:
 *
 *   1. Non-modular -- widget CSS lived apart from widget code; every
 *      new widget type meant a manual edit to the shared stylesheet
 *      just to look like anything at all.
 *   2. No per-instance styling -- two instances of the same widget
 *      type always looked identical (e.g. every Image had the exact
 *      same border-radius), because a shared CSS class can't express
 *      "this one is different".
 *
 * Concrete widgets extend this, call style(prop, value) in their
 * constructor for sensible defaults, and append encodeStyles() to
 * their own describe() output as a "style=" field. The client decodes
 * that field and applies it as real inline CSS on the widget's root
 * DOM element -- inline styles always win over the rw-* CSS classes,
 * so this augments the static stylesheet rather than replacing it:
 * anything NOT explicitly styled here still falls back to rio.css.
 *
 * Usage:
 *   ImageWidget img = new ImageWidget(0, 0, 20, dataUrl);
 *   img.style("border-radius", "12px");   // overrides the 4px default
 *   img.style("border", "2px solid blue");
 *   img.style("object-fit", "cover");     // overrides the "contain" default
 */
public abstract class AbstractWidget implements Widget {

    private final Map<String, String> styles = new LinkedHashMap<>();
    private final Map<String, Consumer<String>> actions = new LinkedHashMap<>();

    /**
     * Attaches a listener for a DOM action (press, release, keydown, ...). Widgets call
     * {@link #fireAction} from their own onAction so extra events do not need a new subclass.
     */
    public AbstractWidget on(String op, Consumer<String> listener) {
        if (op != null && listener != null) actions.put(op, listener);
        return this;
    }

    /** True when an extra listener handled this action; widgets call it alongside their own logic. */
    protected boolean fireAction(String op, String value) {
        Consumer<String> l = actions.get(op);
        if (l == null) return false;
        l.accept(value == null ? "" : value);
        return true;
    }

    /** Sets (or overrides) one inline CSS property for this instance only. Returns this for chaining. */
    public AbstractWidget style(String property, String value) {
        styles.put(property, value);
        return this;
    }

    public String getStyle(String property) { return styles.get(property); }

    /** Wire-encoded "prop:value;prop:value;..." -- append as this widget's "style=" descriptor field. */
    protected String encodeStyles() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : styles.entrySet()) {
            sb.append(e.getKey()).append(':').append(e.getValue()).append(';');
        }
        return Wire.encode(sb.toString());
    }

    /**
     * Wire field listing the ops with a listener, e.g. " events=press%2Ckeydown". The client
     * binds DOM listeners only for these ops, so ordinary clicks do not generate extra actions.
     */
    protected String encodeEvents() {
        if (actions.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String op : actions.keySet()) {
            if (sb.length() > 0) sb.append(',');
            sb.append(op);
        }
        return " events=" + Wire.encode(sb.toString());
    }
}
