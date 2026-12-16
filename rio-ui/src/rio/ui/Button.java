package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

/** Renders as "[ Label ]"; clicking anywhere on that span fires onClick. */
public class Button extends AbstractWidget {

    private final int row, col;
    private String label;
    private final Runnable onClick;
    private String confirmMessage = "";
    private String hotkey = "";
    private String tip = "";
    private boolean enabled = true;

    public Button(int row, int col, String label, Runnable onClick) {
        this.row = row;
        this.col = col;
        this.label = label == null ? "" : label;
        this.onClick = onClick;
        // Keep the legacy constructor but make click an ordinary action listener, like every other event.
        if (onClick != null) on("click", ignored -> { if (enabled) onClick.run(); });
    }

    /** If set, the client shows a confirm dialog before sending the click -- declarative, no custom JS needed. */
    public Button confirm(String message) {
        this.confirmMessage = message == null ? "" : message;
        return this;
    }

    /**
     * A keyboard shortcut that clicks this button, e.g. "F5", "Shift+F11",
     * "Ctrl+Shift+F5". The client matches it against the focused/visible window.
     */
    public Button hotkey(String combo) {
        this.hotkey = combo == null ? "" : combo;
        return this;
    }

    public String hotkey() { return hotkey; }

    /** Tooltip text shown by the browser on hover. */
    public Button tip(String text) {
        this.tip = text == null ? "" : text;
        return this;
    }

    public Button setLabel(String text) {
        this.label = text == null ? "" : text;
        return this;
    }

    public String label() { return label; }

    public Button setEnabled(boolean on) {
        this.enabled = on;
        return this;
    }

    public boolean isEnabled() { return enabled; }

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
        onAction("click", "");
        return true;
    }

    @Override
    public String describe(int id) {
        return "button id=" + id + " row=" + row + " col=" + col + " w=" + width()
                + " label=" + Wire.encode(label)
                + " confirm=" + Wire.encode(confirmMessage)
                + " hotkey=" + Wire.encode(hotkey)
                + " disabled=" + (enabled ? "0" : "1")
                + (tip.isEmpty() ? "" : " tip=" + Wire.encode(tip))
                + " style=" + encodeStyles() + encodeEvents();
    }

    @Override
    public void onAction(String op, String value) {
        fireAction(op, value);
    }
}
