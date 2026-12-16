package rio.apps.designer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Generates Java from a design, in the style of Qt's uic: a base class that is always rewritten (public final
 * named members, one empty protected method per signal, pixel geometry, and the whole design in a @RioForm
 * annotation so the designer can open it again) and a stub subclass for your code, created once.
 * Both only use rio-ui.
 */
public final class JavaGenerator {
    private JavaGenerator() {}

    /** Java field type for a component type. */
    static String fieldType(String type) {
        if (type.equals("ListBox")) return "ActionList";
        if (type.equals("Image")) return "ImageWidget";
        if (type.equals("GroupBox")) return "Frame";
        if (type.equals("CodeEditor")) return "CodeEditorWidget";
        if (type.equals("FileTree")) return "FileTreeWidget";
        if (type.equals("Terminal")) return "TerminalWidget";
        return type;
    }

    /** Parameter list of the handler a signal needs, or null if the type has no such signal. */
    static String signature(String type, String key) {
        if (type.equals("Button") && key.equals("onClick")) return "";
        if (type.equals("Checkbox") && key.equals("onToggle")) return "boolean checked";
        if (type.equals("RadioGroup") && key.equals("onChange")) return "int index";
        if (type.equals("Dropdown") && key.equals("onChange")) return "int index";
        if (type.equals("Slider") && key.equals("onChange")) return "int value";
        if (type.equals("ListBox") && key.equals("onSelect")) return "String item";
        if (type.equals("ListBox") && key.equals("onItemAction")) return "String item, String act";
        if (type.equals("Tabs") && key.equals("onChange")) return "int index";
        if (type.equals("TabWidget") && key.equals("onChange")) return "int index";
        if (type.equals("TextField") && key.equals("onChange")) return "String text";
        if (type.equals("StatusBar") && key.equals("onAction")) return "String action";
        if (type.equals("ActivityBar") && key.equals("onSelect")) return "String value";
        if (type.equals("Terminal") && key.equals("onCommand")) return "String command";
        if (key.equals("onKeyDown")) return "String key";
        if (key.equals("onPress") || key.equals("onRelease") || key.equals("onFocus")
                || key.equals("onDoubleClick") || key.equals("onContextMenu")) return "";
        return null;
    }

    private static String argNames(String sig) {
        if (sig.isEmpty()) return "";
        return sig.substring(sig.indexOf(' ') + 1);
    }

    /** Escapes a string as a Java literal; everything outside printable ASCII becomes \\uXXXX. */
    public static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '"') sb.append("\\\"");
            else if (ch == '\\') sb.append("\\\\");
            else if (ch == '\n') sb.append("\\n");
            else if (ch == '\r') sb.append("\\r");
            else if (ch == '\t') sb.append("\\t");
            else if (ch < 32 || ch > 126) {
                String hex = Integer.toHexString(ch);
                sb.append("\\u");
                for (int k = hex.length(); k < 4; k++) sb.append('0');
                sb.append(hex);
            } else sb.append(ch);
        }
        return sb.append('"').toString();
    }

    /** The handlers a design needs: name to parameter list, and who uses each one. */
    private static final class Handlers {
        final Map<String, String> sigs = new LinkedHashMap<String, String>();
        final Map<String, String> users = new LinkedHashMap<String, String>();
    }

    /** @throws IllegalArgumentException if one handler name is used with two different signatures */
    private static Handlers collect(UiDocument d) {
        Handlers h = new Handlers();
        for (UiComponent c : d.components()) {
            for (UiTypes.Prop p : c.spec().props()) {
                if (p.kind != UiTypes.Kind.HANDLER) continue;
                String name = c.get(p.key);
                if (name.isEmpty()) continue;
                String sig = signature(c.type(), p.key);
                if (sig == null) continue;
                String old = h.sigs.get(name);
                if (old != null && !old.equals(sig)) {
                    throw new IllegalArgumentException("handler '" + name + "' is used with two different signatures: ("
                        + old + ") by " + h.users.get(name) + " and (" + sig + ") by " + c.name());
                }
                String who = c.name() + " (" + c.type() + "." + p.key + ")";
                if (old == null) { h.sigs.put(name, sig); h.users.put(name, who); }
                else h.users.put(name, h.users.get(name) + ", " + c.name());
            }
        }
        return h;
    }

    /** Name of the generated, always-overwritten class. */
    public static String baseName(UiDocument d) { return d.form().name() + "Base"; }

    /**
     * Why a design cannot be generated as nested flex boxes, or null if it can: the form and every
     * container must arrange their children (a layout, or a Split), so no widget is placed by pixels.
     */
    public static String flexProblem(UiDocument d) {
        if (!UiLayout.hasLayout(d.form())) return "the form has no layout";
        for (UiComponent c : d.components()) {
            if (c.isContainer() && !UiLayout.arranges(c)) return c.name() + " (" + c.type() + ") has no layout";
        }
        return null;
    }

    /** Flex output when the design allows it, the flat Panel otherwise. */
    public static boolean usesFlex(UiDocument d) { return flexProblem(d) == null; }

    /** The generated base class. It carries the whole design in its @RioForm annotation. */
    public static String generate(UiDocument d) {
        if (usesFlex(d)) return generateFlex(d);
        return generateFlat(d);
    }

    private static void header(StringBuilder o, UiDocument d, String mode) {
        String cls = d.form().name();
        o.append("// Generated by the Rio Visual Designer (").append(mode).append("). Do not edit: open this file in the designer instead.\n");
        o.append("// Write your code in ").append(cls).append(".java, which extends this class and is never overwritten.\n");
        o.append("import rio.ui.*;\nimport java.util.ArrayList;\nimport java.util.List;\n\n");
        String[] lines = UiSerializer.serialize(d).split("\n");
        o.append("@RioForm(\n");
        for (int i = 0; i < lines.length; i++) {
            o.append("    ").append(quote(lines[i] + "\n")).append(i < lines.length - 1 ? " +\n" : ")\n");
        }
        o.append("public class ").append(baseName(d)).append(" {\n");
        o.append("    public static final String TITLE = ").append(quote(d.form().get("title"))).append(";\n");
        o.append("    public static final int WIDTH = ").append(d.form().width()).append(";\n");
        o.append("    public static final int HEIGHT = ").append(d.form().height()).append(";\n\n");
    }

    private static void signals(StringBuilder o, UiDocument d, Handlers h) {
        if (!h.sigs.isEmpty()) o.append("    // Signals. Override these in ").append(d.form().name()).append(".\n");
        for (Map.Entry<String, String> e : h.sigs.entrySet()) {
            o.append("    protected void ").append(e.getKey()).append('(').append(e.getValue()).append(") { } // ")
             .append(h.users.get(e.getKey())).append('\n');
        }
        if (!h.sigs.isEmpty()) o.append('\n');
        hooks(o, d);
    }

    /**
     * Hook methods for widgets that need runtime wiring (IDE/workbench widgets). The Base
     * constructs the widgets through these hooks so the subclass can supply real backends.
     */
    private static void hooks(StringBuilder o, UiDocument d) {
        boolean any = false;
        for (UiComponent c : d.components()) {
            String t = c.type();
            if (t.equals("CodeEditor")) {
                if (!any) { o.append("    // Wiring hooks. Override in ").append(d.form().name()).append(".java to connect real backends.\n"); any = true; }
                o.append("    protected CodeEditorWidget.CollabPort ").append(c.name()).append("Port() {\n");
                o.append("        throw new UnsupportedOperationException(\"Override ").append(c.name()).append("Port() to supply a CodeEditorWidget.CollabPort\");\n");
                o.append("    }\n");
            } else if (t.equals("FileTree")) {
                if (!any) { o.append("    // Wiring hooks. Override in ").append(d.form().name()).append(".java to connect real backends.\n"); any = true; }
                String n = c.name();
                o.append("    protected FileTreeWidget.TreeNode ").append(n).append("Root() {\n");
                o.append("        return new FileTreeWidget.TreeNode() {\n");
                o.append("            public String name() { return \"/\"; }\n");
                o.append("            public boolean isDir() { return true; }\n");
                o.append("            public String path() { return \"/\"; }\n");
                o.append("            public Iterable<? extends FileTreeWidget.TreeNode> children() { return java.util.Collections.emptyList(); }\n");
                o.append("        };\n");
                o.append("    }\n");
                o.append("    protected void ").append(n).append("OnOpen(String path) { }\n");
                o.append("    protected FileTreeWidget.Handler ").append(n).append("Handler() {\n");
                o.append("        return new FileTreeWidget.Handler() {\n");
                o.append("            public void create(String parentPath, String name, boolean dir) { }\n");
                o.append("            public void rename(String path, String newName) { }\n");
                o.append("            public void duplicate(String path) { }\n");
                o.append("            public void remove(String path) { }\n");
                o.append("            public void paste(String source, String target, boolean move) { }\n");
                o.append("            public void external(String path, String how) { }\n");
                o.append("            public void find(String path) { }\n");
                o.append("            public void addFolder(String path) { }\n");
                o.append("            public void undo() { }\n");
                o.append("            public void redo() { }\n");
                o.append("            public boolean canUndo() { return false; }\n");
                o.append("            public boolean canRedo() { return false; }\n");
                o.append("        };\n");
                o.append("    }\n");
            }
        }
        if (any) o.append('\n');
    }

    // =====================================================================================
    // Flex output: one Scene, a Box per layout, a Split per splitter. Grows with the window.
    // =====================================================================================

    private static String generateFlex(UiDocument d) {
        Handlers h = collect(d);
        StringBuilder o = new StringBuilder();
        header(o, d, "flex layout");
        o.append("    /** Describe and route actions through this: scene.describeAll(), scene.action(id, op, value). */\n");
        o.append("    public final Scene scene = new Scene();\n");
        for (UiComponent c : d.components()) {
            o.append("    public final ").append(flexFieldType(c)).append(' ').append(c.name()).append(";\n");
            // each tab page is a field too: updatePages() switches them
            if (c.type().equals("TabWidget")) {
                for (int p = 0; p < UiDocument.pageCount(c); p++) o.append("    public final Box ").append(c.name()).append("Page").append(p).append(";\n");
            }
        }
        o.append('\n');
        signals(o, d, h);
        StringBuilder body = new StringBuilder();
        String root = box(body, d, d.form(), 0, new int[]{0});
        boolean tabs = false;
        for (UiComponent c : d.components()) if (c.type().equals("TabWidget")) tabs = true;
        o.append("    public ").append(baseName(d)).append("() {\n");
        o.append(body);
        o.append("        scene.setRoot(").append(root).append(");\n");
        if (tabs) o.append("        updatePages();\n");
        o.append("    }\n\n");
        if (tabs) flexPages(o, d);
        o.append("    private static <T extends AbstractWidget> T size(T w, String width, String height) {\n");
        o.append("        if (width != null) w.style(\"width\", width);\n");
        o.append("        if (height != null) w.style(\"height\", height);\n");
        o.append("        w.style(\"box-sizing\", \"border-box\");\n        return w;\n    }\n}\n");
        return o.toString();
    }

    /** Containers become Boxes in flex mode; a TabWidget keeps its tab strip in a TabWidget member. */
    static String flexFieldType(UiComponent c) {
        if (c.type().equals("GroupBox")) return "Box";
        if (c.type().equals("Split")) return "Split";
        return fieldType(c.type());
    }

    private static String flexDir(String kind) { return kind.equals("horizontal") ? "row" : "column"; }

    /**
     * Writes the statements that build the Box for one container (or the form) and returns the Java
     * expression naming it. 'n' gives fresh local names.
     */
    private static String box(StringBuilder o, UiDocument d, UiComponent box, int page, int[] n) {
        String kind = UiLayout.kind(box);
        List<UiComponent> kids = UiLayout.children(d, box, page, null);
        String var;
        if (box.id() == 0) var = "form";
        else if (box.type().equals("TabWidget")) var = box.name() + "Page" + page;
        else var = box.name();
        String decl = box.id() == 0 ? "Box " + var : var;
        if (box.type().equals("Split")) return split(o, d, box, kids, var, kind, n);
        if (kind.equals("grid")) {
            o.append("        ").append(decl).append(" = new Box(\"column\", ").append(box.getInt("spacing")).append(");\n");
        } else {
            o.append("        ").append(decl).append(" = new Box(\"").append(flexDir(kind)).append("\", ").append(box.getInt("spacing")).append(");\n");
        }
        int m = box.getInt("margin");
        if (m > 0) o.append("        ").append(var).append(".style(\"padding\", \"").append(m).append("px\");\n");
        o.append("        ").append(var).append(".style(\"box-sizing\", \"border-box\");\n");
        if (box.type().equals("GroupBox")) {
            if (box.getBool("border")) {
                o.append("        ").append(var).append(".style(\"border\", \"1px solid var(--border-active)\");\n");
                o.append("        ").append(var).append(".style(\"border-radius\", \"5px\");\n");
            }
        }
        if (kind.equals("grid")) {
            int cols = Math.max(1, Math.min(box.getInt("columns"), Math.max(1, kids.size())));
            List<List<UiComponent>> rows = UiLayout.rows(kids, cols);
            boolean anyRowGrows = false;
            boolean[] rowGrows = new boolean[rows.size()];
            for (int i = 0; i < rows.size(); i++) for (UiComponent c : rows.get(i)) if (UiLayout.expands(c, false)) { rowGrows[i] = true; anyRowGrows = true; }
            for (int i = 0; i < rows.size(); i++) {
                String rv = var + "Row" + i;
                o.append("        Box ").append(rv).append(" = new Box(\"row\", ").append(box.getInt("spacing")).append(");\n");
                for (int k = 0; k < cols; k++) {
                    if (k < rows.get(i).size()) {
                        UiComponent c = rows.get(i).get(k);
                        String cv = child(o, d, c, n, true, true);
                        o.append("        ").append(rv).append(".add(").append(cv).append(", 1);\n");
                    } else {
                        // keep the columns aligned when the last row is short
                        String sv = "spacer" + (n[0]++);
                        o.append("        Label ").append(sv).append(" = new Label(0, 0, \"\");\n");
                        o.append("        ").append(rv).append(".add(").append(sv).append(", 1);\n");
                    }
                }
                int rowGrow = anyRowGrows ? (rowGrows[i] ? 1 : 0) : 1;
                o.append("        ").append(var).append(".add(").append(rv).append(", ").append(rowGrow).append(");\n");
            }
            return var;
        }
        boolean horizontal = kind.equals("horizontal");
        boolean anyExpands = false;
        for (UiComponent c : kids) if (UiLayout.expands(c, horizontal)) anyExpands = true;
        boolean spread = UiLayout.spreads(kids, horizontal);
        if (spread) o.append("        ").append(var).append(".style(\"justify-content\", \"space-around\");\n");
        for (UiComponent c : kids) {
            String cv = child(o, d, c, n, horizontal, !horizontal);
            String pol = UiLayout.policy(c, horizontal);
            int grow;
            if (anyExpands) grow = UiLayout.expands(c, horizontal) ? UiLayout.weight(c) : 0;
            else if (spread) grow = 0;
            else grow = pol.equals("fixed") ? 0 : 1;
            o.append("        ").append(var).append(".add(").append(cv).append(", ").append(grow).append(");\n");
            if (grow == 0) {
                int size = UiLayout.natural(c, horizontal);
                o.append("        ").append(cv).append(".style(\"flex\", \"0 0 ").append(size).append("px\");\n");
                o.append("        ").append(cv).append(".style(\"").append(horizontal ? "width" : "height").append("\", \"").append(size).append("px\");\n");
            }
        }
        return var;
    }

    /** A Split is built from its two panes, so it is created after them. */
    private static String split(StringBuilder o, UiDocument d, UiComponent box, List<UiComponent> kids, String var, String kind, int[] n) {
        boolean horizontal = kind.equals("horizontal");
        String first = kids.size() > 0 ? child(o, d, kids.get(0), n, false, false) : emptyPane(o, n);
        String second = kids.size() > 1 ? child(o, d, kids.get(1), n, false, false) : emptyPane(o, n);
        String dim = horizontal ? "width" : "height";
        int fs = box.getInt("firstSize");
        o.append("        ").append(first).append(".style(\"").append(dim).append("\", \"").append(fs).append("px\");\n");
        o.append("        ").append(first).append(".style(\"flex\", \"0 0 ").append(fs).append("px\");\n");
        o.append("        ").append(var).append(" = new Split(\"").append(flexDir(kind)).append("\", ").append(first).append(", 0, ").append(second).append(", 1);\n");
        o.append("        ").append(var).append(".gap(").append(box.getInt("spacing")).append(");\n");
        return var;
    }

    private static String emptyPane(StringBuilder o, int[] n) {
        String v = "pane" + (n[0]++);
        o.append("        Box ").append(v).append(" = new Box(\"column\", 0);\n");
        return v;
    }

    /**
     * Creates one child (a widget or a nested container) and sets its cross-axis size: a widget that does
     * not fill the cross direction keeps its natural size and is centred. Returns the expression to add.
     */
    private static String child(StringBuilder o, UiDocument d, UiComponent c, int[] n, boolean crossVertical, boolean crossHorizontal) {
        String name = c.name();
        if (c.type().equals("GroupBox") || c.type().equals("Split")) {
            String v = box(o, d, c, 0, n);
            if (c.type().equals("GroupBox") && !c.get("title").isEmpty()) {
                // a titled group: the title above the box contents, inside the border
                String outer = name + "Group";
                o.append("        Box ").append(outer).append(" = new Box(\"column\", 4);\n");
                o.append("        ").append(outer).append(".style(\"border\", \"1px solid var(--border-active)\");\n");
                o.append("        ").append(outer).append(".style(\"border-radius\", \"5px\");\n");
                o.append("        ").append(outer).append(".style(\"padding\", \"6px 0 0 0\");\n");
                o.append("        ").append(outer).append(".style(\"box-sizing\", \"border-box\");\n");
                o.append("        Label ").append(name).append("Title = new Label(0, 0, ").append(quote(c.get("title"))).append(");\n");
                o.append("        ").append(name).append("Title.style(\"padding\", \"0 10px\");\n");
                o.append("        ").append(outer).append(".add(").append(name).append("Title, 0);\n");
                o.append("        ").append(outer).append(".add(").append(v).append(", 1);\n");
                o.append("        ").append(v).append(".style(\"border\", \"none\");\n");
                return outer;
            }
            return v;
        }
        if (c.type().equals("TabWidget")) {
            // tab strip on top, one Box per page below it; updatePages() shows the current page
            String outer = name + "Box";
            o.append("        ").append(name).append(" = new TabWidget(0, 0, ").append(list(c.get("items"))).append(", ").append(c.getInt("currentIndex")).append(", null);\n");
            extra(o, c);
            String hh = call(c, "onChange");
            o.append("        ").append(name).append(".onSwitch(index -> { updatePages();").append(hh == null ? "" : " this." + hh + "(index);").append(" });\n");
            o.append("        ").append(name).append(".style(\"height\", \"").append(UiLayout.TAB_BAR).append("px\");\n");
            o.append("        ").append(name).append(".style(\"flex\", \"0 0 ").append(UiLayout.TAB_BAR).append("px\");\n");
            o.append("        Box ").append(outer).append(" = new Box(\"column\", 0);\n");
            o.append("        ").append(outer).append(".add(").append(name).append(", 0);\n");
            int pagesN = UiDocument.pageCount(c);
            for (int p = 0; p < pagesN; p++) {
                String pv = box(o, d, c, p, n);
                o.append("        ").append(pv).append(".style(\"border\", \"1px solid var(--border-active)\");\n");
                o.append("        ").append(outer).append(".add(").append(pv).append(", 1);\n");
            }
            return outer;
        }
        o.append("        ").append(name).append(" = ").append(expr(c)).append(";\n");
        StringBuilder post = new StringBuilder();
        after(post, c);
        o.append(post);
        // Some widgets set a width/height in their constructor; in a flex box the layout decides, so both
        // are reset to auto, except in the cross direction of a widget that does not fill it (natural size,
        // centred). The main direction is set by flex (see box()).
        if (crossVertical && !UiLayout.fillsCross(c, false)) {
            o.append("        size(").append(name).append(", \"auto\", \"").append(UiLayout.natural(c, false)).append("px\");\n");
            o.append("        ").append(name).append(".style(\"align-self\", \"center\");\n");
        } else if (crossHorizontal && !UiLayout.fillsCross(c, true)) {
            o.append("        size(").append(name).append(", \"").append(UiLayout.natural(c, true)).append("px\", \"auto\");\n");
            o.append("        ").append(name).append(".style(\"align-self\", \"center\");\n");
        } else {
            o.append("        size(").append(name).append(", \"auto\", \"auto\");\n");
        }
        return name;
    }

    /** Shows the current page of every TabWidget. Pages are siblings in a column; the others are hidden. */
    private static void flexPages(StringBuilder o, UiDocument d) {
        o.append("    /** Shows the current page of every TabWidget and hides the others. */\n");
        o.append("    private void updatePages() {\n");
        for (UiComponent c : d.components()) {
            if (!c.type().equals("TabWidget")) continue;
            for (int p = 0; p < UiDocument.pageCount(c); p++) {
                o.append("        ").append(c.name()).append("Page").append(p).append(".style(\"display\", ").append(c.name())
                 .append(".activeIndex() == ").append(p).append(" ? \"flex\" : \"none\");\n");
            }
        }
        o.append("    }\n\n");
    }

    // =====================================================================================
    // Flat output: one Panel, every widget at its absolute position.
    // =====================================================================================

    private static String generateFlat(UiDocument d) {
        Handlers h = collect(d);
        StringBuilder o = new StringBuilder();
        header(o, d, "absolute positions");
        o.append("    public final Panel panel = new Panel();\n");
        for (UiComponent c : d.components()) {
            o.append("    public final ").append(fieldType(c.type())).append(' ').append(c.name()).append(";\n");
        }
        o.append('\n');

        signals(o, d, h);

        o.append("    public ").append(baseName(d)).append("() {\n");
        for (UiComponent c : d.components()) construct(o, d, c);
        for (UiComponent c : d.components()) o.append("        panel.add(").append(c.name()).append(");\n");
        boolean tabs = false;
        for (UiComponent c : d.components()) if (c.type().equals("TabWidget")) tabs = true;
        if (tabs) o.append("        updatePages();\n");
        o.append("    }\n\n");
        if (tabs) pages(o, d);

        o.append("    private static <T extends AbstractWidget> T place(T w, int x, int y, int width, int height) {\n");
        o.append("        w.style(\"left\", x + \"px\");\n        w.style(\"top\", y + \"px\");\n");
        o.append("        w.style(\"width\", width + \"px\");\n        w.style(\"height\", height + \"px\");\n");
        o.append("        w.style(\"box-sizing\", \"border-box\");\n        return w;\n    }\n}\n");
        return o.toString();
    }

    /** Your class: extends the base, written once and never overwritten. Has an empty override per signal. */
    public static String generateStub(UiDocument d) {
        String cls = d.form().name();
        Handlers h = collect(d);
        StringBuilder o = new StringBuilder();
        o.append("// Your code. The Rio Visual Designer creates this file once and never overwrites it.\n");
        o.append("// To change the layout, open ").append(baseName(d)).append(".java in the designer.\n\n");
        o.append("public class ").append(cls).append(" extends ").append(baseName(d)).append(" {\n");
        for (Map.Entry<String, String> e : h.sigs.entrySet()) {
            o.append("    // ").append(h.users.get(e.getKey())).append('\n');
            o.append("    @Override\n    protected void ").append(e.getKey()).append('(').append(e.getValue()).append(") {\n");
            o.append("        // TODO\n    }\n\n");
        }
        if (h.sigs.isEmpty()) o.append("    // Set a handler name in the Property Editor (Signals) to get a method to override here.\n");
        o.append("}\n");
        return o.toString();
    }

    private static String call(UiComponent c, String key) {
        String h = c.get(key);
        if (h.isEmpty()) return null;
        return h;
    }

    /** Extra DOM events that every widget can handle through AbstractWidget.on(...). */
    private static void extra(StringBuilder o, UiComponent c) {
        String n = c.name();
        wire(o, n, c, "onPress", "press", false);
        wire(o, n, c, "onRelease", "release", false);
        wire(o, n, c, "onFocus", "focus", false);
        wire(o, n, c, "onKeyDown", "keydown", true);
        if (c.type().equals("Button")) {
            wire(o, n, c, "onDoubleClick", "dblclick", false);
            wire(o, n, c, "onContextMenu", "contextmenu", false);
        }
    }

    private static void wire(StringBuilder o, String n, UiComponent c, String key, String op, boolean withKey) {
        String h = call(c, key);
        if (h == null) return;
        o.append("        ").append(n).append(".on(").append(quote(op)).append(", ")
         .append(withKey ? "key" : "ignored").append(" -> this.").append(h)
         .append(withKey ? "(key)" : "()").append(");\n");
    }

    /**
     * The runtime is one flat Panel, so a TabWidget's pages are emulated: every widget below a TabWidget
     * is shown only while the tabs on its path point at its page. Called once and on every tab switch.
     */
    private static void pages(StringBuilder o, UiDocument d) {
        o.append("    /** Shows the widgets of the current tab of every TabWidget and hides the rest. */\n");
        o.append("    private void updatePages() {\n");
        for (UiComponent c : d.components()) {
            StringBuilder cond = new StringBuilder();
            UiComponent child = c;
            for (UiComponent p = d.parentOf(c); p != null; child = p, p = d.parentOf(p)) {
                if (!p.type().equals("TabWidget")) continue;
                if (cond.length() > 0) cond.append(" && ");
                cond.append(p.name()).append(".activeIndex() == ").append(child.page());
            }
            if (cond.length() == 0) continue;
            o.append("        ").append(c.name()).append(".style(\"display\", ").append(cond).append(" ? \"\" : \"none\");\n");
        }
        o.append("    }\n\n");
    }

    /** The constructor call that creates the rio-ui widget for a component (no geometry). */
    static String expr(UiComponent c) {
        String type = c.type();
        String expr;
        if (type.equals("GroupBox")) {
            expr = "new Frame(0, 0, " + quote(c.get("title")) + ")";
        } else if (type.equals("TabWidget")) {
            expr = "new TabWidget(0, 0, " + list(c.get("items")) + ", " + c.getInt("currentIndex") + ", null)";
        } else if (type.equals("Button")) {
            String h = call(c, "onClick");
            expr = "new Button(0, 0, " + quote(c.get("text")) + ", " + (h == null ? "null" : "() -> this." + h + "()") + ")";
        } else if (type.equals("Checkbox")) {
            String h = call(c, "onToggle");
            expr = "new Checkbox(0, 0, " + quote(c.get("text")) + ", " + c.getBool("checked") + ", "
                + (h == null ? "null" : "checked -> this." + h + "(checked)") + ")";
        } else if (type.equals("RadioGroup")) {
            String h = call(c, "onChange");
            expr = "new RadioGroup(0, 0, " + list(c.get("items")) + ", " + c.getInt("currentIndex") + ", "
                + (h == null ? "null" : "index -> this." + h + "(index)") + ")";
        } else if (type.equals("TextField")) {
            expr = "new TextField(0, 0, " + Math.max(1, c.width() / 8) + ")";
        } else if (type.equals("Dropdown")) {
            String h = call(c, "onChange");
            expr = "new Dropdown(0, 0, " + Math.max(1, c.width() / 8) + ", " + list(c.get("items")) + ", " + c.getInt("currentIndex") + ", "
                + (h == null ? "null" : "index -> this." + h + "(index)") + ")";
        } else if (type.equals("Slider")) {
            String h = call(c, "onChange");
            int min = c.getInt("minimum"), max = c.getInt("maximum");
            if (max <= min) max = min + 1;
            expr = "new Slider(0, 0, " + Math.max(1, c.width() / 8) + ", " + min + ", " + max + ", " + c.getInt("value") + ", "
                + quote(c.get("text")) + ", " + (h == null ? "null" : "value -> this." + h + "(value)") + ")";
        } else if (type.equals("ListBox")) {
            expr = "new ActionList(0, 0, " + Math.max(1, c.width() / 8) + ", " + Math.max(1, c.height() / 20) + ")";
        } else if (type.equals("ProgressBar")) {
            expr = "new ProgressBar(0, 0, " + Math.max(1, c.width() / 8) + ", " + c.getInt("value") + ")";
        } else if (type.equals("TextBlock")) {
            expr = "new TextBlock(0, 0, " + Math.max(1, c.width() / 8) + ", " + Math.max(1, c.height() / 18) + ", " + quote(c.get("text")) + ")";
        } else if (type.equals("Divider")) {
            expr = "new Divider(0, 0, " + Math.max(1, c.width() / 8) + ")";
        } else if (type.equals("Image")) {
            expr = "new ImageWidget(0, 0, " + Math.max(1, c.width() / 8) + ", " + quote(c.get("src")) + ").alt(" + quote(c.get("alt")) + ")";
        } else if (type.equals("Tabs")) {
            String h = call(c, "onChange");
            expr = "new Tabs(0, 0, " + list(c.get("items")) + ", " + c.getInt("currentIndex") + ", "
                + (h == null ? "null" : "index -> this." + h + "(index)") + ")";
        } else if (type.equals("StatusBar")) {
            expr = "new StatusBar()";
        } else if (type.equals("Table")) {
            expr = "new Table(0, 0, " + plainList(c.get("columns")) + ", " + rowsExpr(c.get("rows")) + ")";
        } else if (type.equals("ActivityBar")) {
            expr = "new ActivityBar(" + quote(c.get("direction")) + ")";
        } else if (type.equals("Terminal")) {
            expr = "new TerminalWidget()";
        } else if (type.equals("CodeEditor")) {
            expr = "new CodeEditorWidget(" + c.name() + "Port())";
        } else if (type.equals("FileTree")) {
            expr = "new FileTreeWidget(" + c.name() + "Root(), path -> this." + c.name() + "OnOpen(path), " + c.name() + "Handler())";
        } else {
            expr = "new Label(0, 0, " + quote(c.get("text")) + ")";
        }
        return expr;
    }

    private static void construct(StringBuilder o, UiDocument d, UiComponent c) {
        String type = c.type(), n = c.name();
        String expr = expr(c);
        o.append("        ").append(n).append(" = place(").append(expr).append(", ")
         .append(d.absX(c)).append(", ").append(d.absY(c)).append(", ").append(c.width()).append(", ").append(c.height()).append(");\n");
        if (type.equals("TabWidget")) {
            String h = call(c, "onChange");
            o.append("        ").append(n).append(".onSwitch(index -> { updatePages();").append(h == null ? "" : " this." + h + "(index);").append(" });\n");
        }
        after(o, c);
    }

    /** Settings applied after construction: state, items and appearance. */
    static void after(StringBuilder o, UiComponent c) {
        String type = c.type(), n = c.name();
        extra(o, c);
        if (type.equals("TextField")) {
            String h = call(c, "onChange");
            if (h != null) o.append("        ").append(n).append(".on(\"change\", text -> this.").append(h).append("(text));\n");
        }
        if (type.equals("Button") && !c.getBool("enabled")) o.append("        ").append(n).append(".setEnabled(false);\n");
        if (type.equals("Button") && !c.get("confirm").isEmpty()) o.append("        ").append(n).append(".confirm(").append(quote(c.get("confirm"))).append(");\n");
        if (type.equals("Button") && !c.get("hotkey").isEmpty()) o.append("        ").append(n).append(".hotkey(").append(quote(c.get("hotkey"))).append(");\n");
        if (type.equals("TextField") && !c.get("text").isEmpty()) o.append("        ").append(n).append(".setValue(").append(quote(c.get("text"))).append(");\n");
        if (type.equals("StatusBar")) {
            for (String s : WidgetFactory.items(c.get("left"))) o.append("        ").append(n).append(".addLeft(").append(quote(s)).append(", \"plain\");\n");
            for (String s : WidgetFactory.items(c.get("right"))) o.append("        ").append(n).append(".addRight(").append(quote(s)).append(", \"plain\");\n");
            String h = call(c, "onAction");
            if (h != null) o.append("        ").append(n).append(".on(\"action\", action -> this.").append(h).append("(action));\n");
        }
        if (type.equals("ActivityBar")) {
            for (rio.ui.ActivityBar.Item it : WidgetFactory.activityItems(c.get("items"))) {
                o.append("        ").append(n).append(".add(").append(JavaGenerator.quote(it.value())).append(", ")
                 .append(JavaGenerator.quote(it.label())).append(", ").append(JavaGenerator.quote(it.title())).append(");\n");
            }
            o.append("        ").append(n).append(".setActive(").append(quote(c.get("active"))).append(");\n");
            String h = call(c, "onSelect");
            if (h != null) o.append("        ").append(n).append(".onSelect(value -> this.").append(h).append("(value));\n");
        }
        if (type.equals("Terminal")) {
            o.append("        ").append(n).append(".setTranscript(").append(quote(c.get("transcript"))).append(");\n");
            o.append("        ").append(n).append(".setPrompt(").append(quote(c.get("prompt"))).append(");\n");
            o.append("        ").append(n).append(".setCwd(").append(quote(c.get("cwd"))).append(");\n");
            String h = call(c, "onCommand");
            if (h != null) o.append("        ").append(n).append(".onCommand(command -> this.").append(h).append("(command));\n");
        }
        if (type.equals("ListBox")) {
            List<String> items = WidgetFactory.items(c.get("items"));
            o.append("        {\n            List<ActionList.Item> rows = new ArrayList<ActionList.Item>();\n");
            for (String s : items) o.append("            rows.add(ActionList.Item.plain(").append(quote(s)).append(", ").append(quote(s)).append("));\n");
            o.append("            ").append(n).append(".setItems(rows);\n");
            String h = call(c, "onSelect");
            if (h != null) o.append("            ").append(n).append(".onSelect(item -> this.").append(h).append("(item));\n");
            String ha = call(c, "onItemAction");
            if (ha != null) o.append("            ").append(n).append(".onItemAction((item, act) -> this.").append(ha).append("(item, act));\n");
            o.append("        }\n");
        }
        for (String[] s : WidgetFactory.styles(c)) {
            o.append("        ").append(n).append(".style(").append(quote(s[0])).append(", ").append(quote(s[1])).append(");\n");
        }
    }

    /** A List literal of the items, possibly empty (unlike list(), which never is). */
    private static String plainList(String csv) {
        List<String> it = WidgetFactory.items(csv);
        StringBuilder sb = new StringBuilder("java.util.Arrays.asList(");
        for (int i = 0; i < it.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(quote(it.get(i)));
        }
        return sb.append(')').toString();
    }

    private static String rowsExpr(String text) {
        List<List<String>> rows = WidgetFactory.tableRows(text);
        StringBuilder sb = new StringBuilder("java.util.Arrays.<List<String>>asList(");
        for (int r = 0; r < rows.size(); r++) {
            if (r > 0) sb.append(", ");
            sb.append("java.util.Arrays.asList(");
            List<String> cells = rows.get(r);
            for (int i = 0; i < cells.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(quote(cells.get(i)));
            }
            sb.append(')');
        }
        return sb.append(')').toString();
    }

    private static String list(String csv) {
        List<String> it = WidgetFactory.items(csv);
        if (it.isEmpty()) it = new ArrayList<String>(java.util.Arrays.asList("(empty)"));
        StringBuilder sb = new StringBuilder("java.util.Arrays.asList(");
        for (int i = 0; i < it.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(quote(it.get(i)));
        }
        return sb.append(')').toString();
    }
}
