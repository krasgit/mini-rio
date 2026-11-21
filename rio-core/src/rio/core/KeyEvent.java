package rio.core;

public class KeyEvent extends Event {

    public enum Type { DOWN, UP }

    public final Type type;
    /** Textual key value, e.g. "a", "Enter", "Backspace", "ArrowLeft". */
    public final String key;
    public final boolean shift, ctrl, alt;

    public KeyEvent(long windowId, Type type, String key, boolean shift, boolean ctrl, boolean alt) {
        super(windowId);
        this.type = type;
        this.key = key;
        this.shift = shift;
        this.ctrl = ctrl;
        this.alt = alt;
    }

    @Override
    public String encode() {
        return "KEY id=" + windowId + " type=" + type + " key=" + key
                + " shift=" + (shift ? 1 : 0) + " ctrl=" + (ctrl ? 1 : 0) + " alt=" + (alt ? 1 : 0);
    }
}
