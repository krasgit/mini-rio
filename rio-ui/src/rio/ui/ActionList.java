package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * A vertical list of rows -- each with an opaque value, a label, an
 * optional colored badge, and up to a couple of small per-row action
 * buttons. General enough to cover: a git status list (badge=M/??/A,
 * actions=stage/unstage/revert), search results (no badge, no
 * actions, click=open), or a chat transcript (badge=sender color dot,
 * no actions). One widget, three apps -- no per-app custom wire type
 * or client-side renderer needed.
 */
public class ActionList extends AbstractWidget {

    public static final class Item {
        final String value;
        final String label;
        final String badge;
        final String badgeColor;
        final List<String[]> actions; // each: {label, op, confirmMessage}

        public Item(String value, String label, String badge, String badgeColor, List<String[]> actions) {
            this.value = value;
            this.label = label;
            this.badge = badge == null ? "" : badge;
            this.badgeColor = badgeColor == null ? "" : badgeColor;
            this.actions = actions == null ? List.of() : actions;
        }

        public static Item plain(String value, String label) {
            return new Item(value, label, "", "", List.of());
        }

        /** Builds an {label, op, confirmMessage} action tuple; pass confirmMessage="" for no confirmation. */
        public static String[] action(String label, String op, String confirmMessage) {
            return new String[]{ label, op, confirmMessage == null ? "" : confirmMessage };
        }
    }

    private final int row, col, w, visibleRows;
    private List<Item> items = List.of();
    private String selected = "";
    private Consumer<String> selectListener;
    private BiConsumer<String, String> actionListener; // (itemValue, actionOp)

    public ActionList(int row, int col, int width, int visibleRows) {
        this.row = row;
        this.col = col;
        this.w = width;
        this.visibleRows = visibleRows;
        style("width", (width * 8) + "px");
        style("height", (visibleRows * 20) + "px");
        style("overflow", "auto");
    }

    public void setItems(List<Item> items) { this.items = items; }
    public List<Item> getItems() { return items; }
    public void setSelected(String value) { this.selected = value; }
    public String getSelected() { return selected; }
    public void onSelect(Consumer<String> l) { this.selectListener = l; }
    public void onItemAction(BiConsumer<String, String> l) { this.actionListener = l; }

    @Override public int row() { return row; }
    @Override public int col() { return col; }
    @Override public int width() { return w; }

    @Override
    public void paint(Surface s) {
        for (int i = 0; i < Math.min(items.size(), visibleRows); i++) {
            Item it = items.get(i);
            String prefix = it.badge.isEmpty() ? "  " : "[" + it.badge + "]";
            s.writeAt(row + i, col, prefix + " " + it.label, it.value.equals(selected));
        }
    }

    @Override
    public boolean click(int r, int c) {
        int idx = r - row;
        if (idx < 0 || idx >= items.size() || c < col || c >= col + width()) return false;
        selected = items.get(idx).value;
        if (selectListener != null) selectListener.accept(selected);
        return true;
    }

    @Override
    public String describe(int id) {
        StringBuilder sb = new StringBuilder();
        sb.append("actionlist id=").append(id).append(" row=").append(row).append(" col=").append(col)
                .append(" selected=").append(Wire.encode(selected)).append(" items=");
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            sb.append(Wire.encode(it.value)).append('\u0001')
                    .append(Wire.encode(it.label)).append('\u0001')
                    .append(Wire.encode(it.badge)).append('\u0001')
                    .append(Wire.encode(it.badgeColor)).append('\u0001');
            for (int a = 0; a < it.actions.size(); a++) {
                String[] act = it.actions.get(a);
                String confirmMsg = act.length > 2 ? act[2] : "";
                sb.append(Wire.encode(act[0])).append('\u0003')
                        .append(Wire.encode(act[1])).append('\u0003')
                        .append(Wire.encode(confirmMsg));
                if (a < it.actions.size() - 1) sb.append(',');
            }
            if (i < items.size() - 1) sb.append(';');
        }
        sb.append(" style=").append(encodeStyles()).append(encodeEvents());
        return sb.toString();
    }

    @Override
    public void onAction(String op, String value) {
        fireAction(op, value);
        if ("select".equals(op)) {
            selected = value;
            if (selectListener != null) selectListener.accept(value);
        } else if ("itemaction".equals(op)) {
            int sep = value.indexOf('\u0002');
            if (sep < 0) return;
            String itemValue = value.substring(0, sep);
            String actOp = value.substring(sep + 1);
            if (actionListener != null) actionListener.accept(itemValue, actOp);
        }
    }
}
