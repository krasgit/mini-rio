package rio.apps;

import rio.core.KeyEvent;
import rio.core.MouseEvent;
import rio.core.Window;

/**
 * An App only ever touches its Window's Surface. It has no idea a
 * browser exists on the other end -- that is rio-server's job. This
 * mirrors how real Plan 9 clients draw through /dev/draw without
 * knowing whether the display is local or over drawterm.
 */
public interface App {
    String name();
    void onOpen(Window window);
    void onKey(Window window, KeyEvent e);
    void onMouse(Window window, MouseEvent e);

    /** Called right before a window closes, so an app can release resources (e.g. Collab subscriptions). */
    default void onClose(Window window) {}

    /** App-specific state to persist with this window's layout snapshot (empty = none). */
    default String layoutState(Window window) { return ""; }

    /** Restore state previously returned by {@link #layoutState(Window)}; called after onOpen. */
    default void restoreLayout(Window window, String state) { }
}
