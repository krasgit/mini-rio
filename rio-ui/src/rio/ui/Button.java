package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

/** Renders as "[ Label ]"; clicking anywhere on that span fires onClick. */
public class Button extends AbstractWidget {

    private final int row, col;
    private final String label;
    private final Runnable onClick;
    private String confirmMessage = "";

    public Button(int row, int col, String label, Runnable onClick) {
        this.row = row;
        this.col = col;
        this.label = label;
        this.onClick = onClick;
    }

    /** If set, the client shows a confirm dialog before sending the click -- declarative, no custom JS needed. */
    public Button confirm(String message) {
        this.confirmMessage = message == null ? "" : message;
        return this;
    }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() { return label.length() + 4; } // "[ " + label + " ]"

    @Override
    public void paint(Surface s) {
        s.writeAt(row, col, "[ " + label + " ]", false);
    }

    @Override
    public boolean click(int r, int c) {
        if (r != row || c < col || c >= col + width()) return false;
        if (onClick != null) onClick.run();
        return true;
    }

    @Override
    public String describe(int id) {
        return "button id=" + id + " row=" + row + " col=" + col + " w=" + width()
                + " label=" + Wire.encode(label)
                + " confirm=" + Wire.encode(confirmMessage)
                + " style=" + encodeStyles();
    }

    @Override
    public void onAction(String op, String value) {
        if ("click".equals(op) && onClick != null) onClick.run();
    }
}
