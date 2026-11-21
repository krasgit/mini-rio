package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

/** Static (or updatable) text, not clickable. */
public class Label extends AbstractWidget {

    private final int row, col;
    private String text;

    public Label(int row, int col, String text) {
        this.row = row;
        this.col = col;
        this.text = text;
    }

    public void setText(String text) { this.text = text; }
    public String getText() { return text; }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() { return text.length(); }

    @Override
    public void paint(Surface s) {
        s.writeAt(row, col, text, false);
    }

    @Override
    public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        return "label id=" + id + " row=" + row + " col=" + col + " w=" + width()
                + " text=" + Wire.encode(text)
                + " style=" + encodeStyles();
    }
}
