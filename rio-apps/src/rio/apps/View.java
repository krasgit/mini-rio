package rio.apps;

import rio.ui.Box;

/**
 * A reusable, window-independent workbench panel.
 *
 * Views own their widgets and state, and build themselves into a nested
 * Box tree. The same view can be hosted by a standalone App window or
 * embedded inside IdeApp; the Host supplies the only window-specific
 * operations (repaint, toast, open-file).
 *
 * Action routing is handled by the widget tree itself: widgets already
 * carry their own callbacks, so no per-view widgetId dispatch is needed.
 */
public interface View {

    String id();

    String title();

    void build(Box root, Host host);

    /** Called when the view becomes visible/subscribed (e.g. Chat subscribes to Collab). */
    default void mount(Host host) {}

    /** Called before the host serializes widgets -- refresh async state here. */
    default void beforeDescribe() {}

    /** Called when the hosting window closes or the view is removed. */
    default void unmount() {}

    interface Host {
        long windowId();

        /** Push fresh widgets to the client. Standalone apps can leave this a no-op. */
        void repaint();

        default void toast(String text, String kind) {}

        default void openFile(Vfs.Node file, int line) {}

        /** Reveal a source location (absolute or workspace-relative) without changing debug state. */
        default void revealFile(String path, int line) {}

        /** Show inline debugger values for one source line ("" clears them). */
        default void setInlineValues(String path, int line, String text) {}
    }
}
