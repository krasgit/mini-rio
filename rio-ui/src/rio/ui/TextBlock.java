package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

/**
 * Read-only multi-line text block (diff output, logs, chat transcripts,
 * anything that's just text to look at). ASCII paints each line into
 * the grid starting at (row,col); DOM renders a scrollable &lt;pre&gt;.
 * Sizing/overflow/whitespace behavior are instance styles (see
 * AbstractWidget), not a shared CSS class, so one TextBlock can be a
 * tall log viewer and another a short one-line status strip.
 */
public class TextBlock extends AbstractWidget {

    private final int row, col, w, visibleRows;
    private String text;
    private String kind = "plain"; // "plain" | "diff" -- "diff" tells the client to colorize +/-/@@ lines

    public TextBlock(int row, int col, int width, int visibleRows, String text) {
        this.row = row;
        this.col = col;
        this.w = width;
        this.visibleRows = visibleRows;
        this.text = text == null ? "" : text;
        style("width", (width * 8) + "px");
        style("height", (visibleRows * 18) + "px");
        style("overflow", "auto");
        style("white-space", "pre-wrap");
    }

    public void setText(String text) { this.text = text == null ? "" : text; }
    public String getText() { return text; }
    public TextBlock kind(String kind) { this.kind = kind; return this; }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() { return w; }

    @Override
    public void paint(Surface s) {
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < Math.min(lines.length, visibleRows); i++) {
            s.writeAt(row + i, col, lines[i], false);
        }
    }

    @Override public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        return "textblock id=" + id + " row=" + row + " col=" + col + " w=" + w
                + " text=" + Wire.encode(text)
                + " kind=" + kind
                + " style=" + encodeStyles();
    }
}
