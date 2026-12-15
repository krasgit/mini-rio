package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

/**
 * A titled box drawn around a group of widgets (Qt's QGroupBox). It is purely visual: the widgets that
 * appear inside it are ordinary siblings positioned over it, which keeps every layout absolute and flat.
 */
public class Frame extends AbstractWidget {
    private final int row, col;
    private String title;

    public Frame(int row, int col, String title) {
        this.row = row;
        this.col = col;
        this.title = title == null ? "" : title;
    }

    public Frame setTitle(String t) { this.title = t == null ? "" : t; return this; }
    public String title() { return title; }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() { return title.length() + 4; }
    @Override public void paint(Surface s) { s.writeAt(row, col, "+- " + title + " -+", false); }
    @Override public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        return "frame id=" + id + " row=" + row + " col=" + col + " title=" + Wire.encode(title) + " style=" + encodeStyles();
    }
}
