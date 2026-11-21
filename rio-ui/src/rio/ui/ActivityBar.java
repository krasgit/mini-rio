package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A compact icon/label rail (Explorer, Search, Git, Debug, Chat, ...).
 * Direction is server-controlled: row on mobile, column on desktop.
 * Clicking an item sends op=select with its stable value.
 */
public class ActivityBar extends AbstractWidget {

    public static final class Item {
        private final String value;
        private final String label;
        private final String title;

        public Item(String value, String label) { this(value, label, label); }

        public Item(String value, String label, String title) {
            this.value = value == null ? "" : value;
            this.label = label == null ? "" : label;
            this.title = title == null ? this.label : title;
        }

        public String value() { return value; }
        public String label() { return label; }
        public String title() { return title; }
    }

    private final String direction;
    private final List<Item> items = new ArrayList<>();
    private String active = "";
    private Consumer<String> selectListener;

    public ActivityBar(String direction) {
        String d = direction == null ? "column" : direction.trim().toLowerCase();
        this.direction = (d.equals("row") || d.equals("horizontal") || d.equals("h")) ? "row" : "column";
    }

    public ActivityBar add(Item item) {
        if (item != null) items.add(item);
        return this;
    }

    public ActivityBar add(String value, String label, String title) {
        return add(new Item(value, label, title));
    }

    public ActivityBar setActive(String value) {
        this.active = value == null ? "" : value;
        return this;
    }

    public String active() { return active; }

    public String direction() { return direction; }

    public List<Item> items() { return items; }

    public ActivityBar onSelect(Consumer<String> listener) {
        this.selectListener = listener;
        return this;
    }

    @Override public int row() { return 0; }
    @Override public int col() { return 0; }
    @Override public int width() { return 0; }

    @Override
    public void paint(Surface s) {
        if (direction.equals("row")) {
            StringBuilder sb = new StringBuilder();
            for (Item it : items) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(it.label);
            }
            s.writeAt(0, 0, sb.toString(), false);
        } else {
            for (int i = 0; i < items.size(); i++) {
                s.writeAt(i, 0, items.get(i).label, items.get(i).value.equals(active));
            }
        }
    }

    @Override public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        StringBuilder sb = new StringBuilder();
        sb.append("activitybar id=").append(id)
                .append(" dir=").append(direction)
                .append(" active=").append(Wire.encode(active))
                .append(" items=");
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            sb.append(Wire.encode(it.value)).append('\u0001')
                    .append(Wire.encode(it.label)).append('\u0001')
                    .append(Wire.encode(it.title));
            if (i < items.size() - 1) sb.append(';');
        }
        return sb.toString() + " style=" + encodeStyles();
    }

    @Override
    public void onAction(String op, String value) {
        if ("select".equals(op)) {
            active = value == null ? "" : value;
            if (selectListener != null) selectListener.accept(active);
        }
    }
}
