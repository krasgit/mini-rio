package rio.ui;

import rio.core.Wire;

import java.util.ArrayList;
import java.util.List;

/**
 * A two column property editor: grouped rows of (label, editor). The editor kind decides the control the
 * browser draws (text, whole number, check box, drop-down, color). Edits are committed on Enter, on blur or
 * on selection, and arrive as op "set" with value "target SOH key SOH newValue".
 */
public class PropertyGrid extends AbstractWidget {

    public static final class Row {
        public final String key, label, group, kind, value;
        public final List<String> choices;
        public final int min, max;
        public Row(String key, String label, String group, String kind, String value, int min, int max, List<String> choices) {
            this.key = key; this.label = label; this.group = group; this.kind = kind;
            this.value = value == null ? "" : value; this.min = min; this.max = max;
            this.choices = choices == null ? new ArrayList<String>() : choices;
        }
    }

    public interface Listener { void set(String key, String value); }

    private final int row, col;
    private String title = "";
    private String target = "";
    private List<Row> rows = new ArrayList<Row>();
    private Listener listener;

    public PropertyGrid(int row, int col) { this.row = row; this.col = col; }

    public PropertyGrid listener(Listener l) { this.listener = l; return this; }
    public PropertyGrid title(String t) { this.title = t == null ? "" : t; return this; }
    /**
     * Identifies what the rows belong to (e.g. the selected object's name). An edit that was typed for a
     * different target, because the selection changed in between, is ignored instead of landing on the
     * wrong object.
     */
    public PropertyGrid target(String t) { this.target = t == null ? "" : t; return this; }
    public PropertyGrid rows(List<Row> rows) { this.rows = rows; return this; }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() { return 0; }
    @Override public void paint(rio.core.Surface s) { }
    @Override public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        StringBuilder sb = new StringBuilder();
        sb.append("propertygrid id=").append(id).append(" row=").append(row).append(" col=").append(col)
          .append(" title=").append(Wire.encode(title)).append(" target=").append(Wire.encode(target)).append(" rows=");
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            if (i > 0) sb.append(';');
            sb.append(Wire.encode(r.key)).append('\u0001').append(Wire.encode(r.label)).append('\u0001')
              .append(Wire.encode(r.group)).append('\u0001').append(r.kind).append('\u0001')
              .append(Wire.encode(r.value)).append('\u0001').append(r.min).append('\u0001').append(r.max).append('\u0001');
            for (int c = 0; c < r.choices.size(); c++) {
                if (c > 0) sb.append(',');
                sb.append(Wire.encode(r.choices.get(c)));
            }
        }
        sb.append(" style=").append(encodeStyles());
        return sb.toString();
    }

    @Override
    public void onAction(String op, String value) {
        if (!"set".equals(op) || listener == null || value == null) return;
        // value = target \u0001 key \u0001 newValue
        int a = value.indexOf('\u0001');
        if (a < 0) return;
        int b = value.indexOf('\u0001', a + 1);
        if (b < 0) return;
        if (!value.substring(0, a).equals(target)) return;
        listener.set(value.substring(a + 1, b), value.substring(b + 1));
    }
}
