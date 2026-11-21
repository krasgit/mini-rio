package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

/**
 * Displays an image from a data: URL or a regular http(s) URL. ASCII
 * mode can't render actual pixels, so it paints a bracketed alt-text
 * placeholder instead; DOM mode renders a real &lt;img&gt;.
 *
 * All visual sizing/shape comes through the instance style map (see
 * AbstractWidget), not a shared CSS class -- so one Image can have
 * border-radius:12px while another has none, without touching any
 * stylesheet.
 */
public class ImageWidget extends AbstractWidget {

    private final int row, col, w;
    private String src;
    private String alt = "";

    public ImageWidget(int row, int col, int width, String src) {
        this.row = row;
        this.col = col;
        this.w = width;
        this.src = src;
        // sensible defaults; override any of these per-instance via style(...)
        style("width", (width * 8) + "px");
        style("height", "80px");
        style("object-fit", "contain");
        style("border-radius", "4px");
    }

    public ImageWidget alt(String alt) {
        this.alt = alt;
        return this;
    }

    public void setSrc(String src) { this.src = src; }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() { return w; }

    @Override
    public void paint(Surface s) {
        s.writeAt(row, col, "[img: " + (alt.isEmpty() ? "image" : alt) + "]", false);
    }

    @Override public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        return "image id=" + id + " row=" + row + " col=" + col + " w=" + w
                + " src=" + Wire.encode(src) + " alt=" + Wire.encode(alt)
                + " style=" + encodeStyles();
    }
}
