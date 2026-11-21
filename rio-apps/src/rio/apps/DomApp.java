package rio.apps;

import rio.core.Window;

/**
 * Implemented by apps that also want native DOM/CSS rendering on the
 * client, as an alternative to the ASCII text-grid Surface. RioSession
 * checks "app instanceof DomApp" to decide whether to push a WIDGETS
 * message and tag the window as kind=dom for the browser.
 */
public interface DomApp {
    /** Wire-format widget descriptors for this window, one per line (see Widget#describe). */
    String describeWidgets(Window w);

    /** Route a client-side DOM action (click/toggle/change) back into the app. */
    void action(Window w, int widgetId, String op, String value);
}
