package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

import java.util.function.IntConsumer;

/** Horizontal numeric slider. ASCII renders as "[----•-----] 42"; DOM renders a real range input. */
public class Slider extends AbstractWidget {

    private final int row, col, w;
    private final int min, max;
    private int value;
    private final String label;
    private final IntConsumer onChange;

    public Slider(int row, int col, int width, int min, int max, int initial, String label, IntConsumer onChange) {
        this.row = row;
        this.col = col;
        this.w = width;
        this.min = min;
        this.max = max;
        this.value = clamp(initial);
        this.label = label;
        this.onChange = onChange;
    }

    private int clamp(int v) { return Math.max(min, Math.min(max, v)); }

    public int value() { return value; }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() { return w; }

    @Override
    public void paint(Surface s) {
        int trackW = Math.max(4, w - 6);
        int span = Math.max(1, max - min);
        int pos = (int) Math.round((double) (value - min) / span * (trackW - 1));
        StringBuilder track = new StringBuilder();
        for (int i = 0; i < trackW; i++) track.append(i == pos ? '\u2022' : '-');
        s.writeAt(row, col, "[" + track + "] " + value, false);
    }

    @Override
    public boolean click(int r, int c) {
        if (r != row || c < col || c >= col + width()) return false;
        int trackW = Math.max(4, w - 6);
        int rel = Math.max(0, Math.min(trackW - 1, c - col - 1));
        value = clamp(min + (int) Math.round((double) rel / Math.max(1, trackW - 1) * (max - min)));
        if (onChange != null) onChange.accept(value);
        return true;
    }

    @Override
    public String describe(int id) {
        return "slider id=" + id + " row=" + row + " col=" + col + " w=" + w
                + " min=" + min + " max=" + max + " value=" + value
                + " label=" + Wire.encode(label == null ? "" : label)
                + " style=" + encodeStyles() + encodeEvents();
    }

    @Override
    public void onAction(String op, String value2) {
        fireAction(op, value2);
        if ("change".equals(op)) {
            try {
                value = clamp(Integer.parseInt(value2));
                if (onChange != null) onChange.accept(value);
            } catch (NumberFormatException ignored) { }
        }
    }
}
