package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

import java.util.List;
import java.util.function.IntConsumer;

/**
 * Generic horizontal tab strip, reusable by any Panel-based app -- not
 * tied to ZedEditor's own bespoke tab bar (which predates this and has
 * its own file-binding semantics; this is the general-purpose version
 * for switching between arbitrary labeled views).
 */
public class Tabs extends AbstractWidget {

    private final int row, col;
    private final List<String> labels;
    private int active;
    private final IntConsumer onSwitch;

    public Tabs(int row, int col, List<String> labels, int initialActive, IntConsumer onSwitch) {
        this.row = row;
        this.col = col;
        this.labels = labels;
        this.active = initialActive;
        this.onSwitch = onSwitch;
    }

    public int activeIndex() { return active; }

    @Override public int row() { return row; }
    @Override public int col() { return col; }

    @Override
    public int width() {
        int w = 0;
        for (String l : labels) w += l.length() + 3;
        return w;
    }

    private int[] offsets() {
        int[] off = new int[labels.size()];
        int c = col;
        for (int i = 0; i < labels.size(); i++) {
            off[i] = c;
            c += labels.get(i).length() + 3;
        }
        return off;
    }

    @Override
    public void paint(Surface s) {
        int[] off = offsets();
        for (int i = 0; i < labels.size(); i++) {
            String text = (i == active ? "[" : " ") + labels.get(i) + (i == active ? "]" : " ");
            s.writeAt(row, off[i], text, i == active);
        }
    }

    @Override
    public boolean click(int r, int c) {
        if (r != row) return false;
        int[] off = offsets();
        for (int i = 0; i < labels.size(); i++) {
            int w = labels.get(i).length() + 3;
            if (c >= off[i] && c < off[i] + w) {
                active = i;
                if (onSwitch != null) onSwitch.accept(i);
                return true;
            }
        }
        return false;
    }

    @Override
    public String describe(int id) {
        StringBuilder sb = new StringBuilder();
        sb.append("tabs id=").append(id).append(" row=").append(row).append(" col=").append(col)
                .append(" active=").append(active).append(" labels=");
        for (int i = 0; i < labels.size(); i++) {
            sb.append(Wire.encode(labels.get(i)));
            if (i < labels.size() - 1) sb.append(',');
        }
        return sb.toString()
                + " style=" + encodeStyles() + encodeEvents();
    }

    @Override
    public void onAction(String op, String value) {
        fireAction(op, value);
        if ("switch".equals(op)) {
            try {
                int idx = Integer.parseInt(value);
                if (idx >= 0 && idx < labels.size()) {
                    active = idx;
                    if (onSwitch != null) onSwitch.accept(idx);
                }
            } catch (NumberFormatException ignored) { }
        }
    }
}
