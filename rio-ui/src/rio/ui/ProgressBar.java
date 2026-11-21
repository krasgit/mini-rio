package rio.ui;

import rio.core.Surface;

/** Read-only progress indicator, 0-100. ASCII "[####....] 40%"; DOM a filled bar. */
public class ProgressBar extends AbstractWidget {

    private final int row, col, w;
    private int value;

    public ProgressBar(int row, int col, int width, int initial) {
        this.row = row;
        this.col = col;
        this.w = width;
        this.value = clamp(initial);
    }

    private int clamp(int v) { return Math.max(0, Math.min(100, v)); }

    public void setValue(int v) { this.value = clamp(v); }
    public int value() { return value; }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() { return w; }

    @Override
    public void paint(Surface s) {
        int trackW = Math.max(4, w - 6);
        int filled = (int) Math.round(trackW * (value / 100.0));
        StringBuilder track = new StringBuilder();
        for (int i = 0; i < trackW; i++) track.append(i < filled ? '#' : '.');
        s.writeAt(row, col, "[" + track + "] " + value + "%", false);
    }

    @Override public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        return "progress id=" + id + " row=" + row + " col=" + col + " w=" + w + " value=" + value
                + " style=" + encodeStyles();
    }
}
