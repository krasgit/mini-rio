package rio.apps.designer;

import rio.ui.ActionList;
import rio.ui.Button;
import rio.ui.Checkbox;
import rio.ui.Divider;
import rio.ui.Dropdown;
import rio.ui.Frame;
import rio.ui.TabWidget;
import rio.ui.Label;
import rio.ui.ProgressBar;
import rio.ui.RadioGroup;
import rio.ui.ImageWidget;
import rio.ui.Slider;
import rio.ui.StatusBar;
import rio.ui.Table;
import rio.ui.Tabs;
import rio.ui.TextBlock;
import rio.ui.TextField;
import rio.ui.Widget;
import rio.ui.AbstractWidget;

import java.util.ArrayList;
import java.util.List;

/**
 * Builds the real rio-ui widget for a design component. The canvas shows exactly what this returns
 * (its describe line is sent to the browser), so the design and the running UI cannot drift apart.
 */
public final class WidgetFactory {
    private WidgetFactory() {}

    public static List<String> items(String csv) {
        List<String> out = new ArrayList<String>();
        for (String s : csv.split(",")) {
            String t = s.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /** Rows are separated by ';' and cells by ','. Empty rows are dropped; cells are trimmed. */
    public static List<List<String>> tableRows(String text) {
        List<List<String>> out = new ArrayList<List<String>>();
        for (String r : text.split(";")) {
            if (r.trim().isEmpty()) continue;
            List<String> cells = new ArrayList<String>();
            for (String cell : r.split(",", -1)) cells.add(cell.trim());
            out.add(cells);
        }
        return out;
    }

    /** The wire line the browser renders for this component (position is handled by the canvas). */
    public static String describe(UiComponent c) {
        return build(c).describe(0);
    }

    public static Widget build(UiComponent c) {
        AbstractWidget w;
        String type = c.type();
        if (type.equals("GroupBox")) {
            w = new Frame(0, 0, c.get("title"));
        } else if (type.equals("Split")) {
            // in the designer a Split is drawn as a borderless frame with a gutter line between the panes
            Frame f = new Frame(0, 0, "");
            int first = c.getInt("firstSize"), g = c.getInt("spacing");
            boolean h = c.get("orientation").equals("horizontal");
            String pos = (first + g / 2) + "px";
            f.style("border", "1px dashed var(--border)");
            f.style("background", h
                ? "linear-gradient(90deg, transparent " + pos + ", var(--border-active) " + pos + ", var(--border-active) calc(" + pos + " + 1px), transparent calc(" + pos + " + 1px))"
                : "linear-gradient(180deg, transparent " + pos + ", var(--border-active) " + pos + ", var(--border-active) calc(" + pos + " + 1px), transparent calc(" + pos + " + 1px))");
            w = f;
        } else if (type.equals("TabWidget")) {
            List<String> it = items(c.get("items"));
            if (it.isEmpty()) it.add("(empty)");
            w = new TabWidget(0, 0, it, Math.min(c.getInt("currentIndex"), it.size() - 1), null);
        } else if (type.equals("Button")) {
            Button b = new Button(0, 0, c.get("text"), null);
            b.setEnabled(c.getBool("enabled"));
            if (!c.get("confirm").isEmpty()) b.confirm(c.get("confirm"));
            if (!c.get("hotkey").isEmpty()) b.hotkey(c.get("hotkey"));
            b.tip(c.name() + " : Button");
            w = b;
        } else if (type.equals("Checkbox")) {
            w = new Checkbox(0, 0, c.get("text"), c.getBool("checked"), null);
        } else if (type.equals("RadioGroup")) {
            List<String> it = items(c.get("items"));
            if (it.isEmpty()) it.add("(empty)");
            w = new RadioGroup(0, 0, it, Math.min(c.getInt("currentIndex"), it.size() - 1), null);
        } else if (type.equals("TextField")) {
            TextField t = new TextField(0, 0, Math.max(1, c.width() / 8));
            t.setValue(c.get("text"));
            w = t;
        } else if (type.equals("Dropdown")) {
            List<String> it = items(c.get("items"));
            if (it.isEmpty()) it.add("(empty)");
            w = new Dropdown(0, 0, Math.max(1, c.width() / 8), it, Math.min(c.getInt("currentIndex"), it.size() - 1), null);
        } else if (type.equals("Slider")) {
            int min = c.getInt("minimum"), max = c.getInt("maximum");
            if (max <= min) max = min + 1;
            w = new Slider(0, 0, Math.max(1, c.width() / 8), min, max, c.getInt("value"), c.get("text"), null);
        } else if (type.equals("ListBox")) {
            ActionList l = new ActionList(0, 0, Math.max(1, c.width() / 8), Math.max(1, c.height() / 20));
            List<ActionList.Item> rows = new ArrayList<ActionList.Item>();
            for (String s : items(c.get("items"))) rows.add(ActionList.Item.plain(s, s));
            l.setItems(rows);
            w = l;
        } else if (type.equals("ProgressBar")) {
            w = new ProgressBar(0, 0, Math.max(1, c.width() / 8), c.getInt("value"));
        } else if (type.equals("TextBlock")) {
            w = new TextBlock(0, 0, Math.max(1, c.width() / 8), Math.max(1, c.height() / 18), c.get("text"));
        } else if (type.equals("Divider")) {
            w = new Divider(0, 0, Math.max(1, c.width() / 8));
        } else if (type.equals("Image")) {
            w = new ImageWidget(0, 0, Math.max(1, c.width() / 8), c.get("src")).alt(c.get("alt"));
        } else if (type.equals("Tabs")) {
            List<String> it = items(c.get("items"));
            if (it.isEmpty()) it.add("(empty)");
            w = new Tabs(0, 0, it, Math.min(c.getInt("currentIndex"), it.size() - 1), null);
        } else if (type.equals("StatusBar")) {
            StatusBar sb = new StatusBar();
            for (String s : items(c.get("left"))) sb.addLeft(s, "plain");
            for (String s : items(c.get("right"))) sb.addRight(s, "plain");
            w = sb;
        } else if (type.equals("Table")) {
            w = new Table(0, 0, items(c.get("columns")), tableRows(c.get("rows")));
        } else {
            w = new Label(0, 0, c.get("text"));
        }
        applyAppearance(w, c);
        return w;
    }

    /**
     * Inline CSS pairs {property, value} that a component adds on top of its widget's default look.
     * Shared by the canvas and the Java generator so both produce the same result.
     */
    public static List<String[]> styles(UiComponent c) {
        List<String[]> out = new ArrayList<String[]>();
        if (c.type().equals("GroupBox") && !c.getBool("border")) out.add(new String[]{"border", "none"});
        if (c.type().equals("Label") && !c.get("alignment").equals("left")) out.add(new String[]{"text-align", c.get("alignment")});
        if (c.spec().prop("color") != null) {
            if (!c.get("color").isEmpty()) out.add(new String[]{"color", c.get("color")});
            if (!c.get("background").isEmpty()) out.add(new String[]{"background", c.get("background")});
            int fs = c.getInt("fontSize");
            if (fs > 0) out.add(new String[]{"font-size", fs + "px"});
        }
        return out;
    }

    static void applyAppearance(AbstractWidget w, UiComponent c) {
        for (String[] s : styles(c)) w.style(s[0], s[1]);
    }
}
