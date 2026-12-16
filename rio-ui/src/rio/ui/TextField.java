package rio.ui;

import rio.core.KeyEvent;
import rio.core.Surface;
import rio.core.Wire;

/** Single-line editable field. Click to focus, type to edit, Backspace to delete. */
public class TextField extends AbstractWidget {

    private final int row, col, w;
    private final StringBuilder value = new StringBuilder();
    private boolean focused = false;

    public TextField(int row, int col, int width) {
        this.row = row;
        this.col = col;
        this.w = width;
    }

    public String value() { return value.toString(); }
    public void setValue(String v) {
        value.setLength(0);
        value.append(v);
    }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() { return w; }

    @Override
    public void paint(Surface s) {
        String v = value.toString();
        if (v.length() > w - 1) v = v.substring(v.length() - (w - 1));
        StringBuilder padded = new StringBuilder(v);
        while (padded.length() < w) padded.append(' ');
        s.writeAt(row, col, padded.toString(), false);
        if (focused) {
            int cursorCol = col + Math.min(v.length(), w - 1);
            s.setReverse(row, cursorCol, true);
        }
    }

    @Override
    public boolean click(int r, int c) {
        focused = (r == row && c >= col && c < col + w);
        return focused;
    }

    @Override
    public void onKey(KeyEvent e) {
        if (!focused) return;
        if ("Backspace".equals(e.key)) {
            if (value.length() > 0) value.deleteCharAt(value.length() - 1);
        } else if (e.key != null && e.key.length() == 1) {
            value.append(e.key);
        }
    }

    @Override
    public String describe(int id) {
        return "textfield id=" + id + " row=" + row + " col=" + col + " w=" + w
                + " value=" + Wire.encode(value.toString())
                + " style=" + encodeStyles() + encodeEvents();
    }

    @Override
    public void onAction(String op, String value) {
        fireAction(op, value);
        if ("change".equals(op)) setValue(value);
    }
}
