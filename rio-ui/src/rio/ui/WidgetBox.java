package rio.ui;

import rio.core.Wire;

import java.util.ArrayList;
import java.util.List;

/**
 * A grouped, filterable list of widget types that can be dragged onto a {@link DesignCanvas}, or added with a
 * double click. The browser starts the drag; the drop itself arrives at the canvas, so this widget only
 * reports double-click activation.
 */
public class WidgetBox extends AbstractWidget {

    public static final class Entry {
        public final String type, label, icon, group, tip;
        /** Default size in pixels, used by the browser to draw the drop preview. */
        public final int w, h;
        public Entry(String type, String label, String icon, String group, String tip, int w, int h) {
            this.type = type; this.label = label; this.icon = icon; this.group = group; this.tip = tip == null ? "" : tip;
            this.w = w; this.h = h;
        }
    }

    public interface Listener { void activate(String type); }

    private final int row, col;
    private final List<Entry> entries = new ArrayList<Entry>();
    private Listener listener;

    public WidgetBox(int row, int col) { this.row = row; this.col = col; }

    public WidgetBox add(Entry e) { entries.add(e); return this; }
    public WidgetBox listener(Listener l) { this.listener = l; return this; }
    public List<Entry> entries() { return entries; }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() { return 0; }
    @Override public void paint(rio.core.Surface s) { }
    @Override public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        StringBuilder sb = new StringBuilder();
        sb.append("widgetbox id=").append(id).append(" row=").append(row).append(" col=").append(col).append(" entries=");
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            if (i > 0) sb.append(';');
            sb.append(Wire.encode(e.type)).append('\u0001').append(Wire.encode(e.label)).append('\u0001')
              .append(Wire.encode(e.icon)).append('\u0001').append(Wire.encode(e.group)).append('\u0001')
              .append(Wire.encode(e.tip)).append('\u0001').append(e.w).append('\u0001').append(e.h);
        }
        sb.append(" style=").append(encodeStyles());
        return sb.toString();
    }

    @Override
    public void onAction(String op, String value) {
        if (!"add".equals(op) || listener == null) return;
        for (Entry e : entries) if (e.type.equals(value)) { listener.activate(value); return; }
    }
}
