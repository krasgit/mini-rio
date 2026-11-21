package rio.ui;

import rio.core.KeyEvent;
import rio.core.Surface;

/**
 * Base contract for a small server-side widget toolkit, in the spirit
 * of Plan 9's libdraw/tk. Widgets support two independent render paths:
 *
 *   1. paint(Surface) -- ASCII rendering into the shared text-grid,
 *      used by "surface" windows (Terminal, Editor, FileBrowser) and
 *      as the row/col hit-testing fallback.
 *   2. describe(id) -- a wire descriptor consumed by DOM-mode clients,
 *      which build real <button>/<input> elements instead of ASCII art.
 *
 * Either path can be used alone; WidgetDemo drives both from the same
 * Panel so the same widget tree works whichever way the client renders.
 */
public interface Widget {
    int row();
    int col();
    int width();

    /** Paint this widget's current state into the surface (ASCII mode). */
    void paint(Surface s);

    /** Return true if (row,col) is inside this widget and it handled the click. */
    boolean click(int row, int col);

    /** Only meaningful for focusable widgets like TextField, in ASCII mode. */
    default void onKey(KeyEvent e) {}

    /** Wire descriptor for DOM-mode rendering, e.g. "button id=2 row=4 col=0 w=13 label=go". */
    String describe(int id);

    /** Handle a DOM-mode action from the client: "click", "toggle", or "change". */
    default void onAction(String op, String value) {}
}
