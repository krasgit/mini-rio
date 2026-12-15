package rio.apps;

import rio.apps.designer.JavaGenerator;
import rio.apps.designer.JavaImport;
import rio.apps.designer.UiComponent;
import rio.apps.designer.UiDocument;
import rio.apps.designer.UiLayout;
import rio.apps.designer.UiParser;
import rio.apps.designer.UiSerializer;
import rio.apps.designer.UiTypes;
import rio.apps.designer.UndoHistory;
import rio.apps.designer.WidgetFactory;
import rio.core.KeyEvent;
import rio.core.MouseEvent;
import rio.core.Window;
import rio.ui.ActionList;
import rio.ui.Box;
import rio.ui.Button;
import rio.ui.DesignCanvas;
import rio.ui.Label;
import rio.ui.PropertyGrid;
import rio.ui.Scene;
import rio.ui.TextBlock;
import rio.ui.TextField;
import rio.ui.WidgetBox;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Visual form designer in the style of Qt Designer: a WYSIWYG form canvas (drag, resize, rubber-band and
 * multi-select, grid and snap), an Object Inspector, a schema-driven Property Editor, align / z-order /
 * clipboard commands, undo and redo, preview, and save/load of {@code <workspace>/designs/<name>.rio-ui}
 * plus Java code generation. The Widget Box on the left holds the palette: drag a type onto the form, or
 * double-click it to add at the next free spot.
 *
 * The document is the only state. The widgets are rebuilt from it by {@link #sync} before every describe.
 */
public final class VisualDesignerApp implements App, DomApp {

    private enum View { DESIGN, RIOUI, JAVA }

    private static final class State {
        final UiDocument doc = new UiDocument();
        final UndoHistory history = new UndoHistory();
        Window win;
        Scene scene;
        List<Integer> sel = new ArrayList<Integer>();
        View view = View.DESIGN;
        boolean preview;
        String msg = "";
        int pasteCount;

        TextField fileName;
        DesignCanvas canvas;
        TextBlock code;
        ActionList inspector;
        PropertyGrid props;
        Label status;
        Button undo, redo, cut, copy, paste, delete, duplicate, previewBtn, gridBtn, snapBtn;
        WidgetBox box;
        Button layoutH, layoutV, layoutG, layoutBreak;
        Button viewDesign, viewRio, viewJava;
        final Map<String, Button> layoutButtons = new HashMap<String, Button>();
    }

    private final Path workspaceRoot;
    private final DesignerHub hub;
    private final Map<Long, State> states = new HashMap<Long, State>();

    public VisualDesignerApp(Path workspaceRoot, DesignerHub hub) {
        this.workspaceRoot = workspaceRoot;
        this.hub = hub;
    }

    @Override public String name() { return "designer"; }
    @Override public void onKey(Window w, KeyEvent e) { }
    @Override public void onMouse(Window w, MouseEvent e) { }

    @Override
    public void onOpen(Window w) {
        State s = new State();
        s.win = w;
        states.put(Long.valueOf(w.id), s);
        buildScene(s);
        // A small starting form so there is something to select, move and resize straight away.
        UiComponent l = s.doc.add("Label", 24, 24);
        s.doc.setProperty(l, "text", "Name:");
        s.doc.setGeometry(l, 24, 24, 48, 20); // narrower than the default so it does not overlap the field
        UiComponent t = s.doc.add("TextField", 80, 20);
        s.doc.setProperty(t, "name", "nameEdit");
        UiComponent b = s.doc.add("Button", 80, 64);
        s.doc.setProperty(b, "text", "OK");
        s.doc.setProperty(b, "name", "okButton");
        s.doc.setProperty(b, "onClick", "onOk");
        s.msg = "Drag widgets from the Widget Box onto the form, or double-click them.";
    }

    @Override
    public void onClose(Window w) {
        states.remove(Long.valueOf(w.id));
    }

    @Override
    public String describeWidgets(Window w) {
        State s = states.get(Long.valueOf(w.id));
        if (s == null) return "";
        sync(s);
        return s.scene.describeAll();
    }

    @Override
    public void action(Window w, int widgetId, String op, String value) {
        State s = states.get(Long.valueOf(w.id));
        if (s == null) return;
        if (!"change".equals(op)) s.msg = "";
        s.scene.action(widgetId, op, value);
    }

    /** Double-click in the Widget Box: adds at the next free spot, cascading so widgets do not stack exactly. */
    private void addAtNextSpot(State s, String type) {
        if (!UiTypes.exists(type)) { s.msg = "Unknown widget type " + type; return; }
        int n = s.doc.size();
        int step = Math.max(8, s.doc.form().getInt("grid"));
        add(s, type, 16 + (n % 10) * step * 2, 16 + (n % 10) * step * 2);
    }

    // =====================================================================================
    // Model edits. Every change goes through mutate() so it can be undone.
    // =====================================================================================

    private void mutate(State s, Runnable edit) {
        String before = UiSerializer.serialize(s.doc);
        try {
            edit.run();
            s.doc.applyLayouts();
        } catch (RuntimeException e) {
            restore(s, before); // leave nothing half applied
            throw e;
        }
        if (!before.equals(UiSerializer.serialize(s.doc))) s.history.record(before);
    }

    /** Ids are not stored in files, so a restore renumbers them; the selection is carried over by name. */
    private void restore(State s, String text) {
        List<String> names = new ArrayList<String>();
        for (Integer id : s.sel) {
            UiComponent c = s.doc.byId(id.intValue());
            if (c != null) names.add(c.name());
        }
        s.doc.replaceWith(UiParser.parse(text));
        s.sel = new ArrayList<Integer>();
        for (String n : names) {
            UiComponent c = s.doc.byName(n);
            if (c != null && c.id() != 0) s.sel.add(Integer.valueOf(c.id()));
        }
    }

    private void guarded(State s, Runnable edit) {
        try {
            mutate(s, edit);
        } catch (IllegalArgumentException e) {
            s.msg = e.getMessage();
        }
    }

    /** Topmost visible container whose box contains the absolute point, ignoring the given ids. */
    private UiComponent containerAt(State s, int x, int y, java.util.Set<Integer> exclude) {
        UiComponent best = null;
        for (UiComponent c : s.doc.components()) {
            if (!c.isContainer() || exclude.contains(Integer.valueOf(c.id())) || !s.doc.isVisible(c)) continue;
            int ax = s.doc.absX(c), ay = s.doc.absY(c);
            if (x >= ax && x < ax + c.width() && y >= ay && y < ay + c.height()) best = c; // later in the list = drawn on top
        }
        return best;
    }

    private void addInto(final State s, final String type, final UiComponent parent, final int x, final int y) {
        guarded(s, new Runnable() {
            public void run() {
                UiComponent c = s.doc.addTo(type, parent.id(), parent.getInt("currentIndex"), Math.max(0, x), Math.max(0, y));
                s.sel = new ArrayList<Integer>();
                s.sel.add(Integer.valueOf(c.id()));
            }
        });
    }

    private void add(final State s, final String type, final int x, final int y) {
        guarded(s, new Runnable() {
            public void run() {
                UiComponent c = s.doc.add(type, Math.max(0, x), Math.max(0, y));
                s.sel = new ArrayList<Integer>();
                s.sel.add(Integer.valueOf(c.id()));
            }
        });
    }

    private List<UiComponent> selected(State s) {
        List<UiComponent> out = new ArrayList<UiComponent>();
        for (Integer id : s.sel) {
            UiComponent c = s.doc.byId(id.intValue());
            if (c != null && c.id() != 0) out.add(c);
        }
        return out;
    }

    /** What the Property Editor edits: the selection, or the form when nothing is selected. */
    private List<UiComponent> targets(State s) {
        List<UiComponent> t = selected(s);
        if (t.isEmpty()) t.add(s.doc.form());
        return t;
    }

    private void cmdDelete(final State s) {
        if (s.sel.isEmpty()) return;
        guarded(s, new Runnable() {
            public void run() {
                s.doc.remove(s.sel);
                s.sel = new ArrayList<Integer>();
            }
        });
    }

    private void cmdCopy(State s) {
        List<UiComponent> sel = selected(s);
        if (sel.isEmpty()) return;
        hub.setClipboard(s.doc.snapshot(s.sel));
        s.pasteCount = 0;
        s.msg = "Copied " + sel.size() + " widget(s)";
    }

    private void cmdPaste(final State s) {
        final List<UiComponent> clip = hub.clipboard();
        if (clip.isEmpty()) { s.msg = "Clipboard is empty"; return; }
        s.pasteCount++;
        final int off = 16 * s.pasteCount;
        guarded(s, new Runnable() {
            public void run() { s.sel = s.doc.paste(clip, off, off); }
        });
    }

    private void cmdDuplicate(final State s) {
        if (s.sel.isEmpty()) return;
        guarded(s, new Runnable() {
            public void run() { s.sel = s.doc.duplicate(s.sel, 16, 16); }
        });
    }

    private void cmdAlign(final State s, final UiDocument.Align mode) {
        int need = (mode == UiDocument.Align.DISTRIBUTE_H || mode == UiDocument.Align.DISTRIBUTE_V) ? 3 : 2;
        if (selected(s).size() < need) { s.msg = "Select at least " + need + " widgets"; return; }
        guarded(s, new Runnable() {
            public void run() {
                for (UiComponent c : s.doc.roots(s.sel)) checkFree(s.doc, c);
                s.doc.align(s.sel, mode);
            }
        });
    }

    private void cmdOrder(final State s, final String which) {
        if (s.sel.isEmpty()) return;
        guarded(s, new Runnable() {
            public void run() {
                if (which.equals("front")) s.doc.bringToFront(s.sel);
                else if (which.equals("back")) s.doc.sendToBack(s.sel);
                else if (which.equals("raise")) s.doc.raise(s.sel);
                else s.doc.lower(s.sel);
            }
        });
    }

    private void cmdUndo(State s) {
        String prev = s.history.undo(UiSerializer.serialize(s.doc));
        if (prev == null) { s.msg = "Nothing to undo"; return; }
        restore(s, prev);
    }

    private void cmdRedo(State s) {
        String next = s.history.redo(UiSerializer.serialize(s.doc));
        if (next == null) { s.msg = "Nothing to redo"; return; }
        restore(s, next);
    }

    private void cmdSelectAll(State s) {
        s.sel = new ArrayList<Integer>();
        for (UiComponent c : s.doc.components()) s.sel.add(Integer.valueOf(c.id()));
    }

    private void cmdNew(final State s) {
        guarded(s, new Runnable() {
            public void run() {
                s.doc.replaceWith(new UiDocument());
                s.sel = new ArrayList<Integer>();
            }
        });
        s.msg = "New form (Undo brings the old one back)";
    }

    private void toggleFormFlag(State s, String key) {
        UiComponent f = s.doc.form();
        s.doc.setProperty(f, key, f.getBool(key) ? "false" : "true"); // view setting: not an undo step
    }

    /** Refuses a geometry edit on a widget whose layout places it. */
    private static void checkFree(UiDocument d, UiComponent c) {
        if (!UiLayout.managed(d, c)) return;
        UiComponent p = c.parentId() == 0 ? d.form() : d.byId(c.parentId());
        if (p.type().equals("Split")) throw new IllegalArgumentException(c.name() + " is a pane of " + p.name()
            + ": change the split's firstSize, or drag the pane out");
        throw new IllegalArgumentException(c.name() + " is in a " + p.get("layout") + " layout of " + p.name()
            + ": use Break Layout to place it freely");
    }

    /**
     * Lay Out (Qt): with nothing selected the form gets the layout; one selected container gets it; several
     * sibling widgets are wrapped in a new borderless group box that has the layout.
     */
    private void cmdLayout(final State s, final String kind) {
        final List<UiComponent> sel = selected(s);
        guarded(s, new Runnable() {
            public void run() {
                if (sel.isEmpty()) {
                    s.doc.setProperty(s.doc.form(), "layout", kind);
                } else if (sel.size() == 1 && sel.get(0).isContainer()) {
                    s.doc.setProperty(sel.get(0), "layout", kind);
                } else {
                    UiComponent w = s.doc.wrapInLayout(s.sel, kind);
                    s.sel = new ArrayList<Integer>();
                    s.sel.add(Integer.valueOf(w.id()));
                }
            }
        });
    }

    /** Break Layout: a wrapper made by Lay Out disappears; any other container just loses its layout. */
    private void cmdBreakLayout(final State s) {
        final List<UiComponent> sel = selected(s);
        UiComponent target = sel.isEmpty() ? s.doc.form() : sel.size() == 1 ? sel.get(0) : null;
        if (target != null && !UiLayout.hasLayout(target)) {
            UiComponent p = target.id() == 0 ? null : (target.parentId() == 0 ? s.doc.form() : s.doc.byId(target.parentId()));
            if (p != null && UiLayout.hasLayout(p)) target = p; // a widget inside a layout: break its parent's layout
        }
        if (target == null || !UiLayout.hasLayout(target)) { s.msg = "Select a container that has a layout (or nothing, for the form)"; return; }
        final UiComponent box = target;
        guarded(s, new Runnable() {
            public void run() {
                if (UiDocument.isLayoutWrapper(box)) {
                    List<UiComponent> kids = new ArrayList<UiComponent>();
                    for (UiComponent c : s.doc.components()) if (c.parentId() == box.id()) kids.add(c);
                    s.doc.unwrap(box);
                    s.sel = new ArrayList<Integer>();
                    for (UiComponent c : kids) s.sel.add(Integer.valueOf(c.id()));
                } else {
                    s.doc.setProperty(box, "layout", "none");
                }
            }
        });
    }

    private void command(State s, String name) {
        if (name.equals("delete")) cmdDelete(s);
        else if (name.equals("layout-h")) cmdLayout(s, "horizontal");
        else if (name.equals("layout-v")) cmdLayout(s, "vertical");
        else if (name.equals("layout-grid")) cmdLayout(s, "grid");
        else if (name.equals("layout-break")) cmdBreakLayout(s);
        else if (name.equals("cut")) { cmdCopy(s); cmdDelete(s); }
        else if (name.equals("copy")) cmdCopy(s);
        else if (name.equals("paste")) cmdPaste(s);
        else if (name.equals("duplicate")) cmdDuplicate(s);
        else if (name.equals("front") || name.equals("back") || name.equals("raise") || name.equals("lower")) cmdOrder(s, name);
        else if (name.equals("align-left")) cmdAlign(s, UiDocument.Align.LEFT);
        else if (name.equals("align-right")) cmdAlign(s, UiDocument.Align.RIGHT);
        else if (name.equals("align-top")) cmdAlign(s, UiDocument.Align.TOP);
        else if (name.equals("align-bottom")) cmdAlign(s, UiDocument.Align.BOTTOM);
        else if (name.equals("align-hcenter")) cmdAlign(s, UiDocument.Align.HCENTER);
        else if (name.equals("align-vcenter")) cmdAlign(s, UiDocument.Align.VCENTER);
        else if (name.equals("same-width")) cmdAlign(s, UiDocument.Align.SAME_WIDTH);
        else if (name.equals("same-height")) cmdAlign(s, UiDocument.Align.SAME_HEIGHT);
        else if (name.equals("dist-h")) cmdAlign(s, UiDocument.Align.DISTRIBUTE_H);
        else if (name.equals("dist-v")) cmdAlign(s, UiDocument.Align.DISTRIBUTE_V);
        else if (name.equals("select-all")) cmdSelectAll(s);
        else if (name.equals("preview")) s.preview = !s.preview;
    }

    private void keyCombo(State s, String combo) {
        if (combo.equals("ctrl+z")) cmdUndo(s);
        else if (combo.equals("ctrl+shift+z") || combo.equals("ctrl+y")) cmdRedo(s);
        else if (combo.equals("ctrl+x")) command(s, "cut");
        else if (combo.equals("ctrl+c")) command(s, "copy");
        else if (combo.equals("ctrl+v")) command(s, "paste");
        else if (combo.equals("ctrl+d")) command(s, "duplicate");
        else if (combo.equals("ctrl+a")) command(s, "select-all");
        else if (combo.equals("ctrl+s")) save(s);
        else if (combo.equals("f4")) command(s, "preview");
        else if (combo.equals("ctrl+1")) command(s, "layout-h");
        else if (combo.equals("ctrl+2")) command(s, "layout-v");
        else if (combo.equals("ctrl+5")) command(s, "layout-grid");
        else if (combo.equals("ctrl+0")) command(s, "layout-break");
    }

    // =====================================================================================
    // Canvas events
    // =====================================================================================

    private final class CanvasEvents implements DesignCanvas.Listener {
        private final State s;
        CanvasEvents(State s) { this.s = s; }

        public void select(List<Integer> ids) {
            List<Integer> ok = new ArrayList<Integer>();
            for (Integer id : ids) if (id.intValue() != 0 && s.doc.byId(id.intValue()) != null) ok.add(id);
            s.sel = ok;
        }

        public void geometry(final List<int[]> boxes) {
            guarded(s, new Runnable() {
                public void run() {
                    for (int[] b : boxes) {
                        UiComponent c = s.doc.byId(b[0]);
                        if (c == null || c.id() == 0) continue;
                        checkFree(s.doc, c);
                        s.doc.setGeometry(c, c.x(), c.y(), b[3], b[4]);
                        s.doc.setAbs(c, b[1], b[2]);
                    }
                }
            });
        }

        public void move(final int px, final int py, final List<int[]> boxes) {
            guarded(s, new Runnable() {
                public void run() {
                    java.util.Set<Integer> moving = new java.util.HashSet<Integer>();
                    for (int[] b : boxes) {
                        UiComponent c = s.doc.byId(b[0]);
                        if (c != null && c.id() != 0) for (UiComponent k : s.doc.subtree(c)) moving.add(Integer.valueOf(k.id()));
                    }
                    UiComponent target = containerAt(s, px, py, moving);
                    int parent = target == null ? 0 : target.id();
                    int page = target == null ? 0 : target.getInt("currentIndex");
                    UiComponent box = target == null ? s.doc.form() : target;
                    if (UiLayout.arranges(box)) {
                        // dropping into a layout picks a slot among its children instead of a position
                        List<UiComponent> roots = new ArrayList<UiComponent>();
                        for (int[] b : boxes) {
                            UiComponent c = s.doc.byId(b[0]);
                            if (c != null && c.id() != 0) { roots.add(c); s.doc.setAbs(c, b[1], b[2]); }
                        }
                        int index = UiLayout.index(s.doc, box, page, px, py, moving);
                        s.doc.placeAt(roots, parent, page, index);
                        return;
                    }
                    for (int[] b : boxes) {
                        UiComponent c = s.doc.byId(b[0]);
                        if (c == null || c.id() == 0) continue;
                        s.doc.reparent(c, parent, page, b[1], b[2]);
                    }
                }
            });
        }

        public void drop(final String type, int x, int y) {
            if (!UiTypes.exists(type)) { s.msg = "Unknown widget type " + type; return; }
            final UiComponent target = containerAt(s, x, y, java.util.Collections.<Integer>emptySet());
            final UiComponent box = target == null ? s.doc.form() : target;
            if (UiLayout.arranges(box)) {
                final int page = target == null ? 0 : target.getInt("currentIndex");
                final int index = UiLayout.index(s.doc, box, page, x, y, null);
                final int fx = x, fy = y;
                guarded(s, new Runnable() {
                    public void run() {
                        UiComponent c = target == null ? s.doc.add(type, fx, fy) : s.doc.addTo(type, target.id(), page, 0, 0);
                        List<UiComponent> one = new ArrayList<UiComponent>();
                        one.add(c);
                        s.doc.placeAt(one, box.id(), page, index);
                        s.sel = new ArrayList<Integer>();
                        s.sel.add(Integer.valueOf(c.id()));
                    }
                });
                return;
            }
            if (target == null) { add(s, type, x, y); return; }
            addInto(s, type, target, x - s.doc.absX(target), y - s.doc.absY(target));
        }

        public void nudge(final int dx, final int dy, final int dw, final int dh) {
            if (s.sel.isEmpty()) return;
            guarded(s, new Runnable() {
                public void run() {
                    for (UiComponent c : s.doc.roots(s.sel)) checkFree(s.doc, c);
                    if (dw != 0 || dh != 0) {
                        for (UiComponent c : selected(s)) s.doc.setGeometry(c, c.x(), c.y(), c.width() + dw, c.height() + dh);
                    } else {
                        s.doc.move(s.sel, dx, dy);
                    }
                }
            });
        }

        public void edit(final int id, final String text) {
            final UiComponent c = s.doc.byId(id);
            if (c == null || c.id() == 0 || c.spec().textKey == null) return;
            guarded(s, new Runnable() {
                public void run() { s.doc.setProperty(c, c.spec().textKey, text); }
            });
        }

        public void formSize(final int w, final int h) {
            guarded(s, new Runnable() {
                public void run() {
                    s.doc.setProperty(s.doc.form(), "width", String.valueOf(w));
                    s.doc.setProperty(s.doc.form(), "height", String.valueOf(h));
                }
            });
        }

        public void key(String combo) { keyCombo(s, combo); }

        /** Shows another page of a TabWidget while designing. Like Qt Designer this edits currentIndex. */
        public void tab(final int id, final int index) {
            final UiComponent c = s.doc.byId(id);
            if (c == null || !c.type().equals("TabWidget") || index < 0 || index >= UiDocument.pageCount(c)) return;
            guarded(s, new Runnable() {
                public void run() { s.doc.setProperty(c, "currentIndex", String.valueOf(index)); }
            });
        }
        public void command(String name) { VisualDesignerApp.this.command(s, name); }
    }

    // =====================================================================================
    // Property Editor
    // =====================================================================================

    private void setProperty(final State s, final String key, final String value) {
        final List<UiComponent> targets = targets(s);
        if (key.equals("$parent")) { s.msg = "To change the parent, drag the widget into another container"; return; }
        if (key.equals("$page")) {
            final UiComponent c = targets.get(0);
            int colon = value.indexOf(':');
            final int page;
            try { page = Integer.parseInt(colon < 0 ? value.trim() : value.substring(0, colon).trim()); }
            catch (NumberFormatException e) { s.msg = "page must be a tab number"; return; }
            guarded(s, new Runnable() {
                public void run() {
                    s.doc.setPage(c, page);
                    s.doc.reveal(c);
                }
            });
            return;
        }
        guarded(s, new Runnable() {
            public void run() {
                for (UiComponent c : targets) {
                    if (UiTypes.isCore(key) && !key.equals("name")) checkFree(s.doc, c);
                    s.doc.setProperty(c, key, value);
                }
            }
        });
    }

    private List<PropertyGrid.Row> rows(State s) {
        List<UiComponent> t = targets(s);
        UiComponent primary = t.get(t.size() - 1);
        List<PropertyGrid.Row> out = new ArrayList<PropertyGrid.Row>();
        for (UiTypes.Prop p : primary.spec().props()) {
            if (t.size() > 1) {
                if (p.key.equals("name")) continue; // names must stay unique, so never set in bulk
                boolean common = true;
                for (UiComponent c : t) {
                    UiTypes.Prop q = c.spec().prop(p.key);
                    if (q == null || q.kind != p.kind) { common = false; break; }
                }
                if (!common) continue;
            }
            out.add(new PropertyGrid.Row(p.key, p.label, p.group, p.kind.name(), primary.get(p.key), p.min, p.max, p.choices));
        }
        UiComponent parent = s.doc.parentOf(primary);
        if (t.size() == 1 && parent != null) {
            out.add(1, new PropertyGrid.Row("$parent", "parent", "Object", "TEXT", parent.name(), 0, 0, null));
            if (parent.type().equals("TabWidget")) {
                List<String> tabs = WidgetFactory.items(parent.get("items"));
                List<String> choices = new ArrayList<String>();
                for (int i = 0; i < Math.max(1, tabs.size()); i++) choices.add(i + ": " + (i < tabs.size() ? tabs.get(i) : ""));
                int pg = Math.min(primary.page(), choices.size() - 1);
                out.add(2, new PropertyGrid.Row("$page", "page (tab)", "Object", "CHOICE", choices.get(pg), 0, 0, choices));
            }
        }
        return out;
    }

    private String targetId(State s) {
        List<Integer> ids = new ArrayList<Integer>();
        for (UiComponent c : selected(s)) ids.add(Integer.valueOf(c.id()));
        if (ids.isEmpty()) return "form";
        StringBuilder sb = new StringBuilder(ids.size() == 1 ? "o" : "m");
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) sb.append('_');
            sb.append(ids.get(i).intValue());
        }
        return sb.toString();
    }

    // =====================================================================================
    // Files
    // =====================================================================================

    private static boolean validFileName(String n) {
        if (n.isEmpty() || n.length() > 40) return false;
        for (int i = 0; i < n.length(); i++) {
            char ch = n.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '_' || ch == '-';
            if (!ok) return false;
        }
        return true;
    }

    private Path designFile(String name, String ext) throws IOException {
        if (!validFileName(name)) throw new IOException("file name must be 1-40 letters, digits, _ or -");
        Path dir = workspaceRoot.resolve("designs").normalize();
        Path f = dir.resolve(name + ext).normalize();
        if (!f.startsWith(dir)) throw new IOException("bad path");
        Files.createDirectories(dir);
        return f;
    }

    private String rel(Path f) { return workspaceRoot.relativize(f).toString(); }

    private void save(State s) {
        try {
            Path f = designFile(s.fileName.value().trim(), ".rio-ui");
            Files.write(f, UiSerializer.serialize(s.doc).getBytes(StandardCharsets.UTF_8));
            s.msg = "Saved " + rel(f);
        } catch (IOException e) {
            s.msg = "Save failed: " + e.getMessage();
        }
    }

    /** Writes <Form>Base.java (always) and <Form>.java (only when it does not exist yet). */
    private void saveJava(State s) {
        try {
            String base = JavaGenerator.generate(s.doc);
            String stub = JavaGenerator.generateStub(s.doc);
            Path fb = designFile(JavaGenerator.baseName(s.doc), ".java");
            Path fs = designFile(s.doc.form().name(), ".java");
            Files.write(fb, base.getBytes(StandardCharsets.UTF_8));
            if (Files.exists(fs)) {
                s.msg = "Saved " + rel(fb) + modeNote(s) + "  (" + fs.getFileName() + " already exists and was left alone)";
            } else {
                Files.write(fs, stub.getBytes(StandardCharsets.UTF_8));
                s.msg = "Saved " + rel(fb) + modeNote(s) + " and created " + rel(fs);
            }
        } catch (IOException e) {
            s.msg = "Save failed: " + e.getMessage();
        } catch (IllegalArgumentException e) {
            s.msg = "Cannot generate: " + e.getMessage();
        }
    }

    private static String modeNote(State s) {
        return JavaGenerator.usesFlex(s.doc) ? " [flex]" : " [absolute: " + JavaGenerator.flexProblem(s.doc) + "]";
    }

    /** Opens a generated <Form>Base.java: the design is read from its @RioForm annotation. */
    private void openJava(final State s) {
        String name = s.fileName.value().trim();
        if (name.endsWith(".java")) name = name.substring(0, name.length() - 5);
        try {
            Path f = designFile(name, ".java");
            if (!Files.exists(f)) {
                s.msg = "No such file. Type the name of a generated *Base class in the file box, e.g. MainFormBase";
                return;
            }
            final UiDocument loaded = JavaImport.parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
            guarded(s, new Runnable() {
                public void run() {
                    s.doc.replaceWith(loaded);
                    s.sel = new ArrayList<Integer>();
                }
            });
            s.msg = "Opened " + rel(f);
        } catch (IOException e) {
            s.msg = "Open failed: " + e.getMessage();
        } catch (IllegalArgumentException e) {
            s.msg = "Open failed: " + e.getMessage();
        }
    }

    private void load(final State s) {
        String name = s.fileName.value().trim();
        try {
            Path f = designFile(name, ".rio-ui");
            if (!Files.exists(f)) {
                s.msg = "No such design. Available: " + listDesigns();
                return;
            }
            final UiDocument loaded = UiParser.parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)); // parse first: a bad file must not touch the open design
            guarded(s, new Runnable() {
                public void run() {
                    s.doc.replaceWith(loaded);
                    s.sel = new ArrayList<Integer>();
                }
            });
            s.msg = "Loaded " + rel(f);
        } catch (IOException e) {
            s.msg = "Load failed: " + e.getMessage();
        } catch (IllegalArgumentException e) {
            s.msg = "Load failed: " + e.getMessage();
        }
    }

    private String listDesigns() {
        String[] names = workspaceRoot.resolve("designs").toFile().list();
        if (names == null) return "(none)";
        StringBuilder sb = new StringBuilder();
        java.util.Arrays.sort(names);
        for (String n : names) {
            if (!n.endsWith(".rio-ui")) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(n.substring(0, n.length() - 7));
        }
        return sb.length() == 0 ? "(none)" : sb.toString();
    }

    // =====================================================================================
    // Widgets
    // =====================================================================================

    private Button tool(State s, Box row, String label, String tip, Runnable r) {
        Button b = new Button(0, 0, label, r);
        b.tip(tip);
        row.add(b, 0);
        return b;
    }

    private Label sep() {
        Label l = new Label(0, 0, "|");
        l.style("color", "var(--border-active)");
        l.style("padding", "0 2px");
        return l;
    }

    private Box toolbar() {
        Box b = new Box("row", 4);
        b.style("flex-wrap", "wrap");
        b.style("align-items", "center");
        b.style("padding", "4px 6px");
        b.style("box-sizing", "border-box");
        b.style("border-bottom", "1px solid var(--border)");
        b.style("overflow", "visible");
        return b;
    }

    private void buildScene(final State s) {
        // ---- file and edit toolbar ----
        Box t1 = toolbar();
        s.fileName = new TextField(0, 0, 14);
        s.fileName.setValue("main");
        s.fileName.style("width", "130px");
        t1.add(new Label(0, 0, "file"), 0);
        t1.add(s.fileName, 0);
        tool(s, t1, "New", "New empty form", new Runnable() { public void run() { cmdNew(s); } });
        tool(s, t1, "Load", "Load designs/<file>.rio-ui", new Runnable() { public void run() { load(s); } });
        tool(s, t1, "Save", "Save designs/<file>.rio-ui (Ctrl+S)", new Runnable() { public void run() { save(s); } });
        tool(s, t1, "Open Java", "Open designs/<file>.java (a generated ...Base class)", new Runnable() { public void run() { openJava(s); } });
        tool(s, t1, "Save Java", "Write <Form>Base.java (always) and <Form>.java (only if missing)", new Runnable() { public void run() { saveJava(s); } });
        t1.add(sep(), 0);
        s.undo = tool(s, t1, "Undo", "Undo (Ctrl+Z)", new Runnable() { public void run() { cmdUndo(s); } });
        s.redo = tool(s, t1, "Redo", "Redo (Ctrl+Shift+Z)", new Runnable() { public void run() { cmdRedo(s); } });
        t1.add(sep(), 0);
        s.cut = tool(s, t1, "Cut", "Cut (Ctrl+X)", new Runnable() { public void run() { command(s, "cut"); } });
        s.copy = tool(s, t1, "Copy", "Copy (Ctrl+C)", new Runnable() { public void run() { command(s, "copy"); } });
        s.paste = tool(s, t1, "Paste", "Paste (Ctrl+V)", new Runnable() { public void run() { command(s, "paste"); } });
        s.duplicate = tool(s, t1, "Duplicate", "Duplicate (Ctrl+D)", new Runnable() { public void run() { command(s, "duplicate"); } });
        s.delete = tool(s, t1, "Delete", "Delete (Del)", new Runnable() { public void run() { command(s, "delete"); } });
        t1.add(sep(), 0);
        s.previewBtn = tool(s, t1, "Preview", "Try the form without edit handles (F4)", new Runnable() { public void run() { command(s, "preview"); } });
        s.gridBtn = tool(s, t1, "Grid", "Show or hide the grid", new Runnable() { public void run() { toggleFormFlag(s, "showGrid"); } });
        s.snapBtn = tool(s, t1, "Snap", "Snap to the grid while dragging (hold Alt to bypass)", new Runnable() { public void run() { toggleFormFlag(s, "snap"); } });
        t1.add(sep(), 0);
        s.viewDesign = tool(s, t1, "Design", "Edit the form", new Runnable() { public void run() { s.view = View.DESIGN; } });
        s.viewRio = tool(s, t1, ".rio-ui", "Show the saved file format", new Runnable() { public void run() { s.view = View.RIOUI; } });
        s.viewJava = tool(s, t1, "Java", "Show the generated Java class", new Runnable() { public void run() { s.view = View.JAVA; } });

        // ---- layout toolbar ----
        Box t2 = toolbar();
        t2.add(new Label(0, 0, "align"), 0);
        layoutTool(s, t2, "|<", "Align left", "align-left");
        layoutTool(s, t2, ">|", "Align right", "align-right");
        layoutTool(s, t2, "T", "Align top", "align-top");
        layoutTool(s, t2, "_", "Align bottom", "align-bottom");
        layoutTool(s, t2, "-|-", "Center horizontally", "align-hcenter");
        layoutTool(s, t2, "-+-", "Center vertically", "align-vcenter");
        layoutTool(s, t2, "=W", "Same width (as first selected)", "same-width");
        layoutTool(s, t2, "=H", "Same height (as first selected)", "same-height");
        layoutTool(s, t2, "|||", "Distribute horizontally", "dist-h");
        layoutTool(s, t2, "===", "Distribute vertically", "dist-v");
        t2.add(sep(), 0);
        t2.add(new Label(0, 0, "layout"), 0);
        s.layoutH = tool(s, t2, "H", "Lay out horizontally (Ctrl+1). Nothing selected: the form", new Runnable() { public void run() { command(s, "layout-h"); } });
        s.layoutV = tool(s, t2, "V", "Lay out vertically (Ctrl+2). Nothing selected: the form", new Runnable() { public void run() { command(s, "layout-v"); } });
        s.layoutG = tool(s, t2, "Grid", "Lay out in a grid (Ctrl+5). Nothing selected: the form", new Runnable() { public void run() { command(s, "layout-grid"); } });
        s.layoutBreak = tool(s, t2, "Break", "Break layout (Ctrl+0)", new Runnable() { public void run() { command(s, "layout-break"); } });
        t2.add(sep(), 0);
        t2.add(new Label(0, 0, "order"), 0);
        layoutTool(s, t2, "Front", "Bring to front", "front");
        layoutTool(s, t2, "Raise", "Raise one step", "raise");
        layoutTool(s, t2, "Lower", "Lower one step", "lower");
        layoutTool(s, t2, "Back", "Send to back", "back");

        // ---- canvas, code view, side panel ----
        s.canvas = new DesignCanvas(0, 0).listener(new CanvasEvents(s));
        s.code = new TextBlock(0, 0, 40, 10, "");
        s.code.style("height", "auto");
        s.code.style("white-space", "pre");
        s.code.style("overflow", "auto");
        s.code.style("border-radius", "0");

        s.inspector = new ActionList(0, 0, 36, 9);
        s.inspector.style("width", "100%");
        s.inspector.style("height", "190px");
        s.inspector.style("flex", "none");
        s.inspector.style("border-bottom", "1px solid var(--border)");
        s.inspector.onSelect(new java.util.function.Consumer<String>() {
            public void accept(String value) {
                s.sel = new ArrayList<Integer>();
                try {
                    int id = Integer.parseInt(value);
                    UiComponent c = s.doc.byId(id);
                    if (id != 0 && c != null) {
                        s.sel.add(Integer.valueOf(id));
                        s.doc.reveal(c); // switching a tab to show it is a view change, not an undo step
                    }
                } catch (NumberFormatException e) { /* ignore */ }
            }
        });
        s.props = new PropertyGrid(0, 0).listener(new PropertyGrid.Listener() {
            public void set(String key, String value) { setProperty(s, key, value); }
        });

        Box side = new Box("column", 0);
        side.style("width", "300px");
        side.style("border-left", "1px solid var(--border)");
        side.style("box-sizing", "border-box");
        side.add(s.inspector, 0);
        side.add(s.props, 1);

        s.box = new WidgetBox(0, 0);
        for (UiTypes.Spec spec : UiTypes.all()) {
            s.box.add(new WidgetBox.Entry(spec.name, spec.name, spec.icon, spec.group, "", spec.defW, spec.defH));
        }
        s.box.listener(new WidgetBox.Listener() {
            public void activate(String type) { addAtNextSpot(s, type); }
        });
        s.box.style("width", "170px");
        s.box.style("flex", "none");
        s.box.style("border-right", "1px solid var(--border)");
        s.box.style("box-sizing", "border-box");

        Box main = new Box("row", 0);
        main.add(s.box, 0);
        main.add(s.canvas, 1);
        main.add(s.code, 1);
        main.add(side, 0);

        s.status = new Label(0, 0, "");
        s.status.style("padding", "3px 8px");
        s.status.style("border-top", "1px solid var(--border)");
        s.status.style("overflow", "hidden");
        s.status.style("text-overflow", "ellipsis");

        Box root = new Box("column", 0);
        root.add(t1, 0);
        root.add(t2, 0);
        root.add(main, 1);
        root.add(s.status, 0);
        s.scene = new Scene().setRoot(root);
    }

    private void layoutTool(State s, Box row, String label, String tip, final String cmd) {
        final State st = s;
        Button b = tool(s, row, label, tip, new Runnable() { public void run() { command(st, cmd); } });
        s.layoutButtons.put(cmd, b);
    }

    private static String layoutTag(UiComponent c) {
        String k = c.get("layout");
        return k.equals("horizontal") ? "hbox" : k.equals("vertical") ? "vbox" : "grid " + c.getInt("columns");
    }

    private static String mark(String label, boolean on) { return on ? "[" + label + "]" : label; }

    /** Pushes the document into the widgets. Runs before every describe. */
    private void sync(State s) {
        UiComponent form = s.doc.form();
        boolean design = s.view == View.DESIGN;
        List<UiComponent> sel = selected(s);
        s.sel = new ArrayList<Integer>();
        for (UiComponent c : sel) s.sel.add(Integer.valueOf(c.id()));
        boolean live = design && !s.preview;

        // canvas
        List<DesignCanvas.Item> items = new ArrayList<DesignCanvas.Item>();
        for (UiComponent c : s.doc.components()) {
            if (!s.doc.isVisible(c)) continue; // on another tab of a TabWidget
            String key = c.spec().textKey;
            items.add(new DesignCanvas.Item(c.id(), s.doc.absX(c), s.doc.absY(c), c.width(), c.height(), c.spec().minW, c.spec().minH,
                    c.name(), c.type(), key != null, key == null ? "" : c.get(key), WidgetFactory.describe(c),
                    c.parentId(), c.isContainer(), c.spec().prop("layout") == null ? "none" : c.get("layout"),
                    UiLayout.managed(s.doc, c)));
        }
        List<Integer> visibleSel = new ArrayList<Integer>();
        for (Integer id : s.sel) if (s.doc.isVisible(s.doc.byId(id.intValue()))) visibleSel.add(id);
        s.canvas.form(form.get("title"), form.width(), form.height(), form.getInt("grid"),
                form.getBool("showGrid"), form.getBool("snap"))
                .items(items).selection(visibleSel).preview(s.preview).formLayout(form.get("layout"));
        s.canvas.style("display", design ? "block" : "none");
        s.box.style("display", design ? "flex" : "none");

        // code view
        s.code.style("display", design ? "none" : "block");
        if (s.view == View.RIOUI) s.code.setText(UiSerializer.serialize(s.doc));
        else if (s.view == View.JAVA) {
            try {
                String why = JavaGenerator.flexProblem(s.doc);
                String note = why == null
                    ? "// Flex output: nested Box/Split, grows with the window.\n\n"
                    : "// Absolute output (flat Panel): " + why + ".\n// Give the form and every container a layout to get nested Box/Split that grow with the window.\n\n";
                s.code.setText(note + JavaGenerator.generate(s.doc));
            }
            catch (IllegalArgumentException e) { s.code.setText("// Cannot generate Java:\n// " + e.getMessage() + "\n"); }
        }

        // object inspector
        List<ActionList.Item> tree = new ArrayList<ActionList.Item>();
        tree.add(ActionList.Item.plain("0", form.name() + "  (Form)" + (UiLayout.hasLayout(form) ? "  [" + layoutTag(form) + "]" : "")));
        for (UiComponent c : s.doc.components()) {
            StringBuilder ind = new StringBuilder();
            for (int i = s.doc.depth(c); i > 0; i--) ind.append("\u00a0\u00a0\u00a0");
            UiComponent par = s.doc.parentOf(c);
            String where = par != null && par.type().equals("TabWidget") ? "  [tab " + c.page() + "]" : "";
            if (UiLayout.hasLayout(c)) where += "  [" + layoutTag(c) + "]";
            if (c.type().equals("Split")) where += "  [" + c.get("orientation") + " split]";
            tree.add(new ActionList.Item(String.valueOf(c.id()), ind + c.name() + "  (" + c.type() + ")" + where, c.spec().icon, "", null));
        }
        s.inspector.setItems(tree);
        s.inspector.setSelected(sel.isEmpty() ? "0" : String.valueOf(sel.get(sel.size() - 1).id()));

        // property editor
        List<UiComponent> t = targets(s);
        UiComponent primary = t.get(t.size() - 1);
        s.props.target(targetId(s));
        s.props.title(t.size() > 1 ? t.size() + " objects selected (editing common properties)" : primary.name() + " : " + primary.type());
        s.props.rows(rows(s));

        // toolbar state
        boolean any = !sel.isEmpty();
        s.undo.setEnabled(s.history.canUndo());
        s.redo.setEnabled(s.history.canRedo());
        s.cut.setEnabled(any);
        s.copy.setEnabled(any);
        s.delete.setEnabled(any);
        s.duplicate.setEnabled(any);
        s.paste.setEnabled(!hub.clipboard().isEmpty());
        for (Map.Entry<String, Button> e : s.layoutButtons.entrySet()) {
            String k = e.getKey();
            int need = k.equals("dist-h") || k.equals("dist-v") ? 3 : k.startsWith("align") || k.startsWith("same") ? 2 : 1;
            e.getValue().setEnabled(live && sel.size() >= need);
        }
        s.previewBtn.setLabel(s.preview ? "Edit" : "Preview");
        boolean canLayout = sel.isEmpty() || sel.size() >= 1;
        s.layoutH.setEnabled(live && canLayout);
        s.layoutV.setEnabled(live && canLayout);
        s.layoutG.setEnabled(live && canLayout);
        boolean canBreak = sel.isEmpty() ? UiLayout.hasLayout(form)
            : sel.size() == 1 && (UiLayout.hasLayout(sel.get(0)) || UiLayout.managed(s.doc, sel.get(0)));
        s.layoutBreak.setEnabled(live && canBreak);
        s.gridBtn.setLabel(mark("Grid", form.getBool("showGrid")));
        s.snapBtn.setLabel(mark("Snap", form.getBool("snap")));
        s.viewDesign.setLabel(mark("Design", s.view == View.DESIGN));
        s.viewRio.setLabel(mark(".rio-ui", s.view == View.RIOUI));
        s.viewJava.setLabel(mark("Java", s.view == View.JAVA));

        // status line
        String line = s.msg;
        if (line.isEmpty()) {
            if (sel.size() == 1) {
                UiComponent c = sel.get(0);
                line = c.name() + "   x " + c.x() + "  y " + c.y() + "   " + c.width() + " x " + c.height()
                    + (UiLayout.managed(s.doc, c) ? "   (placed by layout)" : "");
            } else if (sel.size() > 1) {
                line = sel.size() + " widgets selected";
            } else {
                line = form.name() + "   " + form.width() + " x " + form.height() + "   " + s.doc.size() + " widgets";
            }
        }
        s.status.setText(line);
    }
}
