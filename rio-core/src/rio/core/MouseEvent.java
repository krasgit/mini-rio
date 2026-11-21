package rio.core;

public class MouseEvent extends Event {

    public enum Type { DOWN, UP, MOVE }

    public final Type type;
    public final int x, y, button;

    public MouseEvent(long windowId, Type type, int x, int y, int button) {
        super(windowId);
        this.type = type;
        this.x = x;
        this.y = y;
        this.button = button;
    }

    @Override
    public String encode() {
        return "MOUSE id=" + windowId + " type=" + type + " x=" + x + " y=" + y + " button=" + button;
    }
}
