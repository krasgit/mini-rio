package rio.ui;

import rio.core.KeyEvent;
import rio.core.Surface;

import java.util.ArrayList;
import java.util.List;

/** Holds a flat list of widgets and dispatches paint/click/key to them. */
public class Panel {

    private final List<Widget> widgets = new ArrayList<>();

    public Panel add(Widget w) {
        widgets.add(w);
        return this;
    }

    public void paint(Surface s) {
        for (Widget w : widgets) w.paint(s);
    }

    /** Returns true if some widget consumed the click. */
    public boolean click(int row, int col) {
        for (Widget w : widgets) {
            if (w.click(row, col)) return true;
        }
        return false;
    }

    public void key(KeyEvent e) {
        for (Widget w : widgets) w.onKey(e);
    }

    /** One descriptor line per widget, index-based ids, joined by '\n' -- used by DomApp windows. */
    public String describeAll() {
        StringBuilder sb = new StringBuilder();
        for (int idx = 0; idx < widgets.size(); idx++) {
            sb.append(widgets.get(idx).describe(idx));
            if (idx < widgets.size() - 1) sb.append('\n');
        }
        return sb.toString();
    }

    /** Routes a DOM-mode action (click/toggle/change) to the widget at that index. */
    public void action(int widgetId, String op, String value) {
        if (widgetId < 0 || widgetId >= widgets.size()) return;
        widgets.get(widgetId).onAction(op, value);
    }
}
