package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A two-sided status strip. Items are simple labeled segments with an
 * optional visual kind (branch/error/warning/accent/dim) and an optional
 * action value forwarded back to the app when clicked.
 */
public class StatusBar extends AbstractWidget {

    public static final class Item {
        private final String label;
        private final String kind;
        private final String action;

        public Item(String label) { this(label, "plain", ""); }

        public Item(String label, String kind) { this(label, kind, ""); }

        public Item(String label, String kind, String action) {
            this.label = label == null ? "" : label;
            this.kind = kind == null || kind.isEmpty() ? "plain" : kind;
            this.action = action == null ? "" : action;
        }

        public String label() { return label; }
        public String kind() { return kind; }
        public String action() { return action; }
    }

    private final List<Item> left = new ArrayList<>();
    private final List<Item> right = new ArrayList<>();
    private Consumer<String> actionListener;

    public StatusBar addLeft(Item item) {
        if (item != null) left.add(item);
        return this;
    }

    public StatusBar addLeft(String label, String kind) {
        return addLeft(new Item(label, kind));
    }

    public StatusBar addRight(Item item) {
        if (item != null) right.add(item);
        return this;
    }

    public StatusBar addRight(String label, String kind) {
        return addRight(new Item(label, kind));
    }

    public StatusBar onAction(Consumer<String> listener) {
        this.actionListener = listener;
        return this;
    }

    public StatusBar clear() {
        left.clear();
        right.clear();
        return this;
    }

    public List<Item> leftItems() { return left; }
    public List<Item> rightItems() { return right; }

    @Override public int row() { return 0; }
    @Override public int col() { return 0; }
    @Override public int width() { return 0; }

    @Override
    public void paint(Surface s) {
        int row = Math.max(0, s.rows - 1);
        StringBuilder sb = new StringBuilder();
        for (Item it : left) {
            if (sb.length() > 0) sb.append("  ");
            sb.append(it.label);
        }
        for (Item it : right) {
            if (sb.length() > 0) sb.append("  ");
            sb.append(it.label);
        }
        s.writeAt(row, 0, sb.toString(), false);
    }

    @Override public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        return "statusbar id=" + id
                + " left=" + encodeItems(left)
                + " right=" + encodeItems(right)
                + " style=" + encodeStyles() + encodeEvents();
    }

    private String encodeItems(List<Item> items) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            sb.append(Wire.encode(it.label)).append('\u0001')
                    .append(Wire.encode(it.kind)).append('\u0001')
                    .append(Wire.encode(it.action));
            if (i < items.size() - 1) sb.append(';');
        }
        return sb.toString();
    }

    @Override
    public void onAction(String op, String value) {
        fireAction(op, value);
        if ("action".equals(op) && actionListener != null) actionListener.accept(value);
    }
}
