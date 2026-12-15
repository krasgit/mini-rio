package rio.apps;

import rio.apps.designer.UiComponent;

import java.util.ArrayList;
import java.util.List;

/** Per-session state shared by the Designer windows: the clipboard, so Copy in one window can Paste in another. */
public final class DesignerHub {
    private List<UiComponent> clipboard = new ArrayList<UiComponent>();

    public synchronized List<UiComponent> clipboard() { return new ArrayList<UiComponent>(clipboard); }
    public synchronized void setClipboard(List<UiComponent> items) { clipboard = new ArrayList<UiComponent>(items); }
}
