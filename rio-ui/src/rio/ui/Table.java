package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

import java.util.List;

/** Read-only tabular data. ASCII renders column-aligned text; DOM renders a real &lt;table&gt;. */
public class Table extends AbstractWidget {

    private final int row, col;
    private List<String> headers;
    private List<List<String>> rows;

    public Table(int row, int col, List<String> headers, List<List<String>> rows) {
        this.row = row;
        this.col = col;
        this.headers = headers;
        this.rows = rows;
    }

    public void setData(List<String> headers, List<List<String>> rows) {
        this.headers = headers;
        this.rows = rows;
    }

    @Override public int row() { return row; }
    @Override public int col() { return col; }

    @Override
    public int width() {
        int w = 0;
        for (int cw : colWidths()) w += cw + 2;
        return w;
    }

    private int[] colWidths() {
        int n = headers.size();
        int[] w = new int[n];
        for (int i = 0; i < n; i++) w[i] = headers.get(i).length();
        for (List<String> r : rows) {
            for (int i = 0; i < n && i < r.size(); i++) w[i] = Math.max(w[i], r.get(i).length());
        }
        return w;
    }

    @Override
    public void paint(Surface s) {
        int[] w = colWidths();
        StringBuilder head = new StringBuilder();
        for (int i = 0; i < headers.size(); i++) head.append(pad(headers.get(i), w[i])).append("  ");
        s.writeAt(row, col, head.toString(), true);
        for (int ri = 0; ri < rows.size(); ri++) {
            StringBuilder line = new StringBuilder();
            List<String> r = rows.get(ri);
            for (int i = 0; i < headers.size(); i++) {
                String cell = i < r.size() ? r.get(i) : "";
                line.append(pad(cell, w[i])).append("  ");
            }
            s.writeAt(row + 1 + ri, col, line.toString(), false);
        }
    }

    private static String pad(String s, int w) {
        StringBuilder sb = new StringBuilder(s);
        while (sb.length() < w) sb.append(' ');
        return sb.toString();
    }

    @Override public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        StringBuilder sb = new StringBuilder();
        sb.append("table id=").append(id).append(" row=").append(row).append(" col=").append(col).append(" headers=");
        for (int i = 0; i < headers.size(); i++) {
            sb.append(Wire.encode(headers.get(i)));
            if (i < headers.size() - 1) sb.append(',');
        }
        sb.append(" rows=");
        for (int ri = 0; ri < rows.size(); ri++) {
            List<String> r = rows.get(ri);
            for (int ci = 0; ci < r.size(); ci++) {
                sb.append(Wire.encode(r.get(ci)));
                if (ci < r.size() - 1) sb.append(',');
            }
            if (ri < rows.size() - 1) sb.append(';');
        }
        return sb.toString()
                + " style=" + encodeStyles();
    }
}
