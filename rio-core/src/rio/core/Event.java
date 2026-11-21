package rio.core;

/** Base class for input events routed through /rio/event/*. */
public abstract class Event {
    public final long windowId;
    public final long timestamp;

    protected Event(long windowId) {
        this.windowId = windowId;
        this.timestamp = System.currentTimeMillis();
    }

    /** Single-line wire encoding sent to append-only event resources. */
    public abstract String encode();
}
