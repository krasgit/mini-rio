package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

import java.util.function.Consumer;

/** Renders as "[x] Label" / "[ ] Label"; click toggles and fires onChange. */
public class Checkbox extends AbstractWidget {

    private final int row, col;
    private final String label;
    private boolean checked;
    private final Consumer<Boolean> onChange;

    public Checkbox(int row, int col, String label, boolean initial, Consumer<Boolean> onChange) {
        this.row = row;
        this.col = col;
        this.label = label;
        this.checked = initial;
        this.onChange = onChange;
    }

    public boolean isChecked() { return checked; }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() { return label.length() + 4; } // "[x] " + label

    @Override
    public void paint(Surface s) {
        s.writeAt(row, col, (checked ? "[x] " : "[ ] ") + label, false);
    }

    @Override
    public boolean click(int r, int c) {
        if (r != row || c < col || c >= col + width()) return false;
        checked = !checked;
        if (onChange != null) onChange.accept(checked);
        return true;
    }

    @Override
    public String describe(int id) {
        return "checkbox id=" + id + " row=" + row + " col=" + col + " w=" + width()
                + " label=" + Wire.encode(label) + " checked=" + (checked ? 1 : 0)
                + " style=" + encodeStyles() + encodeEvents();
    }

    @Override
    public void onAction(String op, String value) {
        fireAction(op, value);
        if ("toggle".equals(op)) {
            checked = !checked;
            if (onChange != null) onChange.accept(checked);
        }
    }
}
