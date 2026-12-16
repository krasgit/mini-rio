package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

import java.util.List;
import java.util.function.IntConsumer;

/** Mutually-exclusive options, one per row: ASCII "(*) label" / "( ) label"; DOM real radio inputs. */
public class RadioGroup extends AbstractWidget {

    private final int row, col;
    private final List<String> options;
    private int selected;
    private final IntConsumer onChange;

    public RadioGroup(int row, int col, List<String> options, int initialSelected, IntConsumer onChange) {
        this.row = row;
        this.col = col;
        this.options = options;
        this.selected = initialSelected;
        this.onChange = onChange;
    }

    public int selectedIndex() { return selected; }

    @Override public int row() { return row; }
    @Override public int col() { return col; }

    @Override
    public int width() {
        int w = 0;
        for (String o : options) w = Math.max(w, o.length() + 4);
        return w;
    }

    @Override
    public void paint(Surface s) {
        for (int i = 0; i < options.size(); i++) {
            String mark = i == selected ? "(*) " : "( ) ";
            s.writeAt(row + i, col, mark + options.get(i), false);
        }
    }

    @Override
    public boolean click(int r, int c) {
        int idx = r - row;
        if (idx < 0 || idx >= options.size() || c < col || c >= col + width()) return false;
        selected = idx;
        if (onChange != null) onChange.accept(idx);
        return true;
    }

    @Override
    public String describe(int id) {
        StringBuilder sb = new StringBuilder();
        sb.append("radiogroup id=").append(id).append(" row=").append(row).append(" col=").append(col)
                .append(" selected=").append(selected).append(" options=");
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
