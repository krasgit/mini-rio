package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

import java.util.List;
import java.util.function.IntConsumer;

/**
 * A tab strip on top of a framed page area (Qt's QTabWidget). Like {@link Frame} it only draws the chrome;
 * the widgets of each page are siblings that the owner shows or hides when the active tab changes.
 */
public class TabWidget extends AbstractWidget {
    private final int row, col;
    private final List<String> labels;
    private int active;
    private IntConsumer onSwitch;

    public TabWidget(int row, int col, List<String> labels, int active, IntConsumer onSwitch) {
        this.row = row;
        this.col = col;
        this.labels = labels;
        this.active = Math.max(0, Math.min(active, labels.size() - 1));
        this.onSwitch = onSwitch;
    }

    public int activeIndex() { return active; }
    public int count() { return labels.size(); }
    /** Replaces the switch listener (used by generated code to show/hide pages). */
    public TabWidget onSwitch(IntConsumer l) { this.onSwitch = l; return this; }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() {
        int w = 0;
        for (String l : labels) w += l.length() + 3;
        return w;
    }
    @Override public void paint(Surface s) {
        int c = col;
        for (int i = 0; i < labels.size(); i++) {
            String l = i == active ? "[" + labels.get(i) + "]" : " " + labels.get(i) + " ";
            s.writeAt(row, c, l, i == active);
            c += l.length() + 1;
        }
    }
    @Override public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        StringBuilder sb = new StringBuilder();
        sb.append("tabwidget id=").append(id).append(" row=").append(row).append(" col=").append(col)
          .append(" active=").append(active).append(" labels=");
        for (int i = 0; i < labels.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(Wire.encode(labels.get(i)));
        }
        return sb.append(" style=").append(encodeStyles()).append(encodeEvents()).toString();
    }

    @Override
    public void onAction(String op, String value) {
        if (!"switch".equals(op)) { fireAction(op, value); return; }
        try {
            int i = Integer.parseInt(value);
            if (i < 0 || i >= labels.size()) return;
            active = i;
            if (onSwitch != null) onSwitch.accept(i);
        } catch (NumberFormatException ignored) { }
    }
}
