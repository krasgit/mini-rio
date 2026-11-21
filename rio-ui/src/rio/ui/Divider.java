package rio.ui;

import rio.core.Surface;

/** Plain horizontal rule, not interactive. */
public class Divider extends AbstractWidget {

    private final int row, col, w;

    public Divider(int row, int col, int width) {
        this.row = row;
        this.col = col;
        this.w = width;
    }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() { return w; }

    @Override
    public void paint(Surface s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < w; i++) sb.append('\u2500');
        s.writeAt(row, col, sb.toString(), false);
    }

    @Override public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        return "divider id=" + id + " row=" + row + " col=" + col + " w=" + w
                + " style=" + encodeStyles();
    }
}
