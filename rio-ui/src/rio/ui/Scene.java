package rio.ui;

import rio.core.KeyEvent;
import rio.core.Surface;

/**
 * Root of a nested widget tree. Scene flattens the tree into the same
 * one-line-per-widget wire format Panel uses, while adding two fields:
 *
 *   parent=<id>  the containing Box/Split, omitted for the root
 *   grow=<n>     the child's flex weight inside that container
 *
 * Descriptors are emitted in preorder, so a parent always appears before
 * its children. Panels keep working unchanged: a Scene root can also be
 * a plain widget, which produces exactly the old flat descriptor line.
 */
public class Scene {

    private Widget root;

    public Scene setRoot(Widget root) {
        this.root = root;
        return this;
    }

    public Widget root() { return root; }

    public void paint(Surface s) {
        if (root != null) root.paint(s);
    }

    public boolean click(int row, int col) {
        return root != null && root.click(row, col);
    }

    public void key(KeyEvent e) {
        if (root != null) root.onKey(e);
    }

    public String describeAll() {
        if (root == null) return "";
        StringBuilder sb = new StringBuilder();
        int[] next = {0};
        describe(root, -1, -1, next, sb);
        return sb.toString();
    }

    private void describe(Widget widget, int parentId, int grow,
                          int[] next, StringBuilder sb) {
        int id = next[0]++;
        if (sb.length() > 0) sb.append('\n');
        sb.append(widget.describe(id));
        if (parentId >= 0) {
            sb.append(" parent=").append(parentId);
            sb.append(" grow=").append(grow);
        }
        if (widget instanceof Box) {
            for (Box.Child child : ((Box) widget).children()) {
                describe(child.widget(), id, child.grow(), next, sb);
            }
        }
    }

    /** Route a DOM action to the widget with the same preorder id used by describeAll(). */
    public void action(int widgetId, String op, String value) {
        if (root == null) return;
        action(root, new int[]{0}, widgetId, op, value);
    }

    private boolean action(Widget widget, int[] next, int target,
                           String op, String value) {
        int id = next[0]++;
        if (id == target) {
            widget.onAction(op, value);
            return true;
        }
        if (widget instanceof Box) {
            for (Box.Child child : ((Box) widget).children()) {
                if (action(child.widget(), next, target, op, value)) return true;
            }
        }
        return false;
    }

    /** Find a widget by its preorder id, mainly for tests and diagnostics. */
    public Widget find(int widgetId) {
        if (root == null) return null;
        return find(root, new int[]{0}, widgetId);
    }

    private Widget find(Widget widget, int[] next, int target) {
        int id = next[0]++;
        if (id == target) return widget;
        if (widget instanceof Box) {
            for (Box.Child child : ((Box) widget).children()) {
                Widget found = find(child.widget(), next, target);
                if (found != null) return found;
            }
        }
        return null;
    }
}
