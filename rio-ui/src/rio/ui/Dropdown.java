package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

import java.util.List;
import java.util.function.IntConsumer;

/** Single-choice dropdown. ASCII click cycles to the next option (no popup); DOM renders a real &lt;select&gt;. */
public class Dropdown extends AbstractWidget {

    private final int row, col, w;
    private final List<String> options;
    private int selected;
    private final IntConsumer onChange;

    public Dropdown(int row, int col, int width, List<String> options, int initial, IntConsumer onChange) {
        this.row = row;
        this.col = col;
        this.w = width;
        this.options = options;
        this.selected = initial;
        this.onChange = onChange;
    }

    public int selectedIndex() { return selected; }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() { return w; }

    @Override
    public void paint(Surface s) {
        String text = options.isEmpty() ? "" : options.get(selected);
        StringBuilder sb = new StringBuilder(text);
        while (sb.length() < w - 3) sb.append(' ');
        sb.append(" \u25be");
        s.writeAt(row, col, sb.toString(), false);
    }

    @Override
    public boolean click(int r, int c) {
        if (r != row || c < col || c >= col + width() || options.isEmpty()) return false;
        selected = (selected + 1) % options.size();
        if (onChange != null) onChange.accept(selected);
        return true;
    }

    @Override
    public String describe(int id) {
        StringBuilder sb = new StringBuilder();
        sb.append("dropdown id=").append(id).append(" row=").append(row).append(" col=").append(col)
                .append(" w=").append(w).append(" selected=").append(selected).append(" options=");
        for (int i = 0; i < options.size(); i++) {
            sb.append(Wire.encode(options.get(i)));
            if (i < options.size() - 1) sb.append(',');
        }
        return sb.toString()
                + " style=" + encodeStyles() + encodeEvents();
    }

    @Override
    public void onAction(String op, String value) {
        fireAction(op, value);
        if ("select".equals(op)) {
            try {
                int idx = Integer.parseInt(value);
                if (idx >= 0 && idx < options.size()) {
                    selected = idx;
                    if (onChange != null) onChange.accept(idx);
                }
            } catch (NumberFormatException ignored) { }
        }
    }
}
