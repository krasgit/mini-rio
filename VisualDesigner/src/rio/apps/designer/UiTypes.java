package rio.apps.designer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Registry of widget types and their property schema. The palette (Widget Box), the Property Editor, the
 * file format and the code generator are all driven from this one table. Geometry is in pixels.
 */
public final class UiTypes {
    private UiTypes() {}

    public enum Kind { TEXT, INT, BOOL, LIST, COLOR, CHOICE, NAME, HANDLER, URL }

    /** Placeholder picture used by a new Image until a real src is set. */
    public static final String IMAGE_PLACEHOLDER = "data:image/svg+xml;base64,PHN2ZyB4bWxucz0iaHR0cDovL3d3dy53My5vcmcvMjAwMC9zdmciIHdpZHRoPSIxNjAiIGhlaWdodD0iMTAwIiB2aWV3Qm94PSIwIDAgMTYwIDEwMCI+PHJlY3Qgd2lkdGg9IjE2MCIgaGVpZ2h0PSIxMDAiIHJ4PSI2IiBmaWxsPSIjMmEyZjNhIi8+PHBhdGggZD0iTTIwIDgwbDM1LTQwIDI1IDI4IDE1LTE2IDQ1IDI4eiIgZmlsbD0iIzRhNTU2OCIvPjxjaXJjbGUgY3g9IjEyMCIgY3k9IjMwIiByPSIxMCIgZmlsbD0iIzZjOGNmZiIvPjwvc3ZnPg==";

    public static final class Prop {
        public final String key, label, group, def;
        public final Kind kind;
        public final int min, max;
        public final List<String> choices;

        Prop(String key, String label, String group, Kind kind, String def, int min, int max, List<String> choices) {
            this.key = key; this.label = label; this.group = group; this.kind = kind;
            this.def = def; this.min = min; this.max = max; this.choices = choices;
        }
    }

    public static final class Spec {
        public final String name, group, icon, base;
        public final int defW, defH, minW, minH;
        /** Property edited in place by double-click on the canvas, or null. */
        public final String textKey;
        /** True for widgets that hold children (GroupBox, TabWidget). */
        public final boolean container;
        private final List<Prop> props;
        private final Map<String, Prop> byKey = new LinkedHashMap<>();

        Spec(String name, String group, String icon, String base, int defW, int defH, int minW, int minH,
             String textKey, boolean container, List<Prop> props) {
            this.name = name; this.group = group; this.icon = icon; this.base = base;
            this.defW = defW; this.defH = defH; this.minW = minW; this.minH = minH;
            this.textKey = textKey; this.container = container; this.props = Collections.unmodifiableList(props);
            for (Prop p : props) byKey.put(p.key, p);
        }

        public List<Prop> props() { return props; }
        public Prop prop(String key) { return byKey.get(key); }
        public boolean isForm() { return "Form".equals(name); }
    }

    /** Builds one Spec. */
    private static final class B {
        final List<Prop> props = new ArrayList<>();
        final String name, group, icon, base; final int defW, defH, minW, minH; String textKey; boolean container;

        B(String name, String group, String icon, String base, int defW, int defH, int minW, int minH) {
            this.name = name; this.group = group; this.icon = icon; this.base = base;
            this.defW = defW; this.defH = defH; this.minW = minW; this.minH = minH;
        }
        B add(String key, String label, String grp, Kind k, String def, int min, int max, String... choices) {
            props.add(new Prop(key, label, grp, k, def, min, max, Arrays.asList(choices))); return this;
        }
        B object() { return add("name", "objectName", "Object", Kind.NAME, "", 0, 0); }
        B geometry(boolean position) {
            if (position) { add("x", "x", "Geometry", Kind.INT, "0", 0, UiComponent.MAX);
                            add("y", "y", "Geometry", Kind.INT, "0", 0, UiComponent.MAX); }
            add("width", "width", "Geometry", Kind.INT, String.valueOf(defW), minW, UiComponent.MAX);
            add("height", "height", "Geometry", Kind.INT, String.valueOf(defH), minH, UiComponent.MAX);
            if (position) sizePolicy();
            return this;
        }
        /**
         * Qt-style size policy, used when the widget is inside a layout: "preferred" (the default: grow
         * across the layout, keep the natural size along it unless the type expands), "fixed" (keep
         * width/height exactly) or "expanding" (take a share of the free room, by stretch weight).
         */
        B sizePolicy() {
            add("hPolicy", "horizontal policy", "Size policy", Kind.CHOICE, "preferred", 0, 0, "preferred", "fixed", "expanding");
            add("vPolicy", "vertical policy", "Size policy", Kind.CHOICE, "preferred", 0, 0, "preferred", "fixed", "expanding");
            return add("stretch", "stretch (weight)", "Size policy", Kind.INT, "1", 1, 100);
        }
        B text(String key, String label, String def) { return add(key, label, "Text", Kind.TEXT, def, 0, 0); }
        B editable(String key) { this.textKey = key; return this; }
        B container() { this.container = true; return this; }
        /** Qt-style layout of the direct children: none (absolute), horizontal, vertical or grid. */
        B layout() {
            add("layout", "layout", "Layout", Kind.CHOICE, "none", 0, 0, "none", "horizontal", "vertical", "grid");
            add("spacing", "spacing (px)", "Layout", Kind.INT, "6", 0, 200);
            add("margin", "margin (px)", "Layout", Kind.INT, "9", 0, 200);
            return add("columns", "columns (grid)", "Layout", Kind.INT, "2", 1, 20);
        }
        B appearance() {
            add("color", "color", "Appearance", Kind.COLOR, "", 0, 0);
            add("background", "background", "Appearance", Kind.COLOR, "", 0, 0);
            return add("fontSize", "fontSize (px, 0 = default)", "Appearance", Kind.INT, "0", 0, 72);
        }
        Spec build() { return new Spec(name, group, icon, base, defW, defH, minW, minH, textKey, container, props); }
    }

    private static final Map<String, Spec> WIDGETS = new LinkedHashMap<>();
    private static final Spec FORM;

    static {
        put(new B("GroupBox", "Containers", "▢", "groupBox", 220, 140, 40, 40).object().geometry(true).container()
            .text("title", "title", "Group").editable("title")
            .add("border", "border", "Frame", Kind.BOOL, "true", 0, 0).layout().build());
        put(new B("TabWidget", "Containers", "⊓", "tabWidget", 300, 200, 80, 60).object().geometry(true).container()
            .add("items", "tabs (comma separated)", "Items", Kind.LIST, "Tab 1,Tab 2", 0, 0)
            .add("currentIndex", "currentIndex", "State", Kind.INT, "0", 0, 999)
            .add("onChange", "onChange handler", "Signals", Kind.HANDLER, "", 0, 0).layout().build());
        put(new B("Split", "Containers", "◫", "splitter", 400, 240, 40, 40).object().geometry(true).container()
            .add("orientation", "orientation", "Split", Kind.CHOICE, "horizontal", 0, 0, "horizontal", "vertical")
            .add("firstSize", "first pane size (px)", "Split", Kind.INT, "160", 0, UiComponent.MAX)
            .add("spacing", "gutter (px)", "Split", Kind.INT, "4", 0, 40).build());
        put(new B("Button", "Buttons", "▭", "button", 96, 28, 16, 12).object().geometry(true)
            .text("text", "text", "Button").editable("text")
            .add("enabled", "enabled", "State", Kind.BOOL, "true", 0, 0)
            .add("confirm", "confirm message", "Behavior", Kind.TEXT, "", 0, 0)
            .add("hotkey", "hotkey", "Behavior", Kind.TEXT, "", 0, 0)
            .add("onClick", "onClick handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onPress", "onPress handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onRelease", "onRelease handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onDoubleClick", "onDoubleClick handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onContextMenu", "onContextMenu handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onFocus", "onFocus handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onKeyDown", "onKeyDown handler", "Signals", Kind.HANDLER, "", 0, 0).appearance().build());
        put(new B("Checkbox", "Buttons", "☑", "checkBox", 140, 22, 16, 12).object().geometry(true)
            .text("text", "text", "Check box").editable("text")
            .add("checked", "checked", "State", Kind.BOOL, "false", 0, 0)
            .add("onToggle", "onToggle handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onPress", "onPress handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onRelease", "onRelease handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onFocus", "onFocus handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onKeyDown", "onKeyDown handler", "Signals", Kind.HANDLER, "", 0, 0).appearance().build());
        put(new B("RadioGroup", "Buttons", "◉", "radioGroup", 140, 66, 16, 16).object().geometry(true)
            .add("items", "items (comma separated)", "Items", Kind.LIST, "Option 1,Option 2,Option 3", 0, 0)
            .add("currentIndex", "currentIndex", "State", Kind.INT, "0", 0, 999)
            .add("onChange", "onChange handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onPress", "onPress handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onRelease", "onRelease handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onFocus", "onFocus handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onKeyDown", "onKeyDown handler", "Signals", Kind.HANDLER, "", 0, 0).appearance().build());
        put(new B("TextField", "Input Widgets", "I", "textField", 160, 28, 16, 12).object().geometry(true)
            .text("text", "text", "").editable("text")
            .add("onChange", "onChange handler (text)", "Signals", Kind.HANDLER, "", 0, 0).appearance().build());
        put(new B("Dropdown", "Input Widgets", "▾", "comboBox", 160, 28, 24, 12).object().geometry(true)
            .add("items", "items (comma separated)", "Items", Kind.LIST, "Item 1,Item 2,Item 3", 0, 0)
            .add("currentIndex", "currentIndex", "State", Kind.INT, "0", 0, 999)
            .add("onChange", "onChange handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onPress", "onPress handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onRelease", "onRelease handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onFocus", "onFocus handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onKeyDown", "onKeyDown handler", "Signals", Kind.HANDLER, "", 0, 0).appearance().build());
        put(new B("Slider", "Input Widgets", "⇔", "slider", 200, 24, 40, 12).object().geometry(true)
            .text("text", "label", "").editable("text")
            .add("minimum", "minimum", "Range", Kind.INT, "0", -100000, 100000)
            .add("maximum", "maximum", "Range", Kind.INT, "100", -100000, 100000)
            .add("value", "value", "State", Kind.INT, "50", -100000, 100000)
            .add("onChange", "onChange handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onPress", "onPress handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onRelease", "onRelease handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onFocus", "onFocus handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onKeyDown", "onKeyDown handler", "Signals", Kind.HANDLER, "", 0, 0).build());
        put(new B("ListBox", "Input Widgets", "☰", "listBox", 160, 120, 40, 40).object().geometry(true)
            .add("items", "items (comma separated)", "Items", Kind.LIST, "Item 1,Item 2,Item 3", 0, 0)
            .add("onSelect", "onSelect handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onItemAction", "onItemAction handler (item, action)", "Signals", Kind.HANDLER, "", 0, 0).appearance().build());
        put(new B("Label", "Display Widgets", "T", "label", 120, 20, 8, 8).object().geometry(true)
            .text("text", "text", "Label").editable("text")
            .add("alignment", "alignment", "Text", Kind.CHOICE, "left", 0, 0, "left", "center", "right")
            .appearance().build());
        put(new B("ProgressBar", "Display Widgets", "▰", "progressBar", 160, 16, 24, 8).object().geometry(true)
            .add("value", "value", "State", Kind.INT, "50", 0, 100).build());
        put(new B("TextBlock", "Display Widgets", "¶", "textBlock", 240, 100, 40, 24).object().geometry(true)
            .text("text", "text", "Text block").editable("text").appearance().build());
        put(new B("Divider", "Display Widgets", "―", "line", 200, 8, 8, 2).object().geometry(true).build());
        put(new B("Image", "Display Widgets", "▣", "image", 160, 100, 16, 16).object().geometry(true)
            .add("src", "src (http(s) or data:image URL)", "Image", Kind.URL, IMAGE_PLACEHOLDER, 0, 0)
            .text("alt", "alt text", "Image").build());
        put(new B("Tabs", "Display Widgets", "⊓", "tabs", 240, 30, 40, 20).object().geometry(true)
            .add("items", "tabs (comma separated)", "Items", Kind.LIST, "Tab 1,Tab 2,Tab 3", 0, 0)
            .add("currentIndex", "currentIndex", "State", Kind.INT, "0", 0, 999)
            .add("onChange", "onChange handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onPress", "onPress handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onRelease", "onRelease handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onFocus", "onFocus handler", "Signals", Kind.HANDLER, "", 0, 0)
            .add("onKeyDown", "onKeyDown handler", "Signals", Kind.HANDLER, "", 0, 0).build());
        put(new B("StatusBar", "Display Widgets", "▁", "statusBar", 400, 24, 60, 16).object().geometry(true)
            .add("left", "left items (comma separated)", "Items", Kind.LIST, "Ready", 0, 0)
            .add("right", "right items (comma separated)", "Items", Kind.LIST, "Ln 1, Col 1", 0, 0)
            .add("onAction", "onAction handler (action)", "Signals", Kind.HANDLER, "", 0, 0).build());
        put(new B("Table", "Item Views", "▦", "table", 280, 120, 60, 40).object().geometry(true)
            .add("columns", "columns (comma separated)", "Items", Kind.LIST, "Name,Value", 0, 0)
            .add("rows", "rows (cells by ',', rows by ';')", "Items", Kind.TEXT, "alpha,1;beta,2;gamma,3", 0, 0).build());

        // IDE / workbench widgets. They need runtime wiring (Collab port / VFS handlers),
        // so the generated Base class exposes protected hook methods to override in the subclass.
        put(new B("ActivityBar", "IDE", "▥", "activityBar", 52, 480, 32, 80).object().geometry(true)
            .add("direction", "direction", "Activity bar", Kind.CHOICE, "column", 0, 0, "column", "row")
            .add("items", "items (value|label|title, ...)", "Items", Kind.LIST,
                 "files|F|Explorer,search|S|Search,git|G|Source Control,chat|C|Chat,debug|D|Debugger,agents|A|Agents", 0, 0)
            .add("active", "active value", "State", Kind.TEXT, "files", 0, 0)
            .add("onSelect", "onSelect handler", "Signals", Kind.HANDLER, "", 0, 0).build());
        put(new B("CodeEditor", "IDE", "✎", "codeEditor", 520, 360, 120, 80).object().geometry(true).build());
        put(new B("FileTree", "IDE", "▤", "fileTree", 220, 360, 80, 80).object().geometry(true).build());
        put(new B("Terminal", "IDE", "▣", "terminal", 400, 190, 120, 80).object().geometry(true)
            .text("transcript", "transcript", "").editable("transcript")
            .text("prompt", "prompt", "% ").text("cwd", "cwd", "")
            .add("onCommand", "onCommand handler", "Signals", Kind.HANDLER, "", 0, 0).build());

        FORM = new B("Form", "", "▢", "form", 480, 320, 120, 80).object().geometry(false)
            .text("title", "windowTitle", "Form")
            .add("grid", "gridSize (px)", "Grid", Kind.INT, "8", 1, 64)
            .add("showGrid", "showGrid", "Grid", Kind.BOOL, "true", 0, 0)
            .add("snap", "snapToGrid", "Grid", Kind.BOOL, "true", 0, 0).layout().build();
        // Form class name needs a real default; "name" has def "" in the builder.
    }

    private static void put(Spec s) { WIDGETS.put(s.name, s); }

    public static List<Spec> all() { return Collections.unmodifiableList(new ArrayList<>(WIDGETS.values())); }
    public static Spec get(String name) { return WIDGETS.get(name); }
    public static boolean exists(String name) { return WIDGETS.containsKey(name); }
    public static Spec form() { return FORM; }
    /** Spec for a widget type or "Form"; null if unknown. */
    public static Spec spec(String type) { return "Form".equals(type) ? FORM : WIDGETS.get(type); }
    public static boolean isCore(String key) {
        return key.equals("name") || key.equals("x") || key.equals("y") || key.equals("width") || key.equals("height");
    }

    /** Palette groups, in display order. */
    public static List<String> groups() {
        Set<String> g = new LinkedHashSet<>();
        for (Spec s : WIDGETS.values()) g.add(s.group);
        return new ArrayList<>(g);
    }

    private static final Set<String> KEYWORDS = new LinkedHashSet<>(Arrays.asList(
        "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const", "continue",
        "default", "do", "double", "else", "enum", "extends", "final", "finally", "float", "for", "goto", "if",
        "implements", "import", "instanceof", "int", "interface", "long", "native", "new", "package", "private",
        "protected", "public", "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
        "throw", "throws", "transient", "try", "void", "volatile", "while", "true", "false", "null", "var", "record"));
    private static final Pattern IDENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    /** Safe inside the "prop:value;" style grammar: no ';' or ':' can get through. */
    private static final Pattern COLOR = Pattern.compile(
        "#[0-9a-fA-F]{3,8}|[a-zA-Z]{3,25}|rgba?\\([0-9., %]{1,40}\\)");

    /** Names the generated class already uses for its own members, plus type names it imports. */
    private static final Set<String> RESERVED = new LinkedHashSet<>(Arrays.asList(
        "panel", "handlers", "Handlers", "Adapter", "WIDTH", "HEIGHT", "TITLE",
        "toString", "hashCode", "equals", "getClass", "notify", "notifyAll", "wait", "clone", "finalize",
        "Panel", "Button", "Label", "TextField", "Checkbox", "Dropdown", "RadioGroup", "Slider", "ProgressBar",
        "Divider", "TextBlock", "ActionList", "ImageWidget", "Tabs", "StatusBar", "Table", "Frame", "TabWidget", "CodeEditorWidget", "FileTreeWidget", "ActivityBar", "TerminalWidget", "Scene", "Box", "Split", "size", "updatePages", "List", "Arrays", "ArrayList", "Runnable", "String", "Object",
        "Integer", "Boolean", "Math", "System"));

    private static final Pattern DATA_IMAGE = Pattern.compile(
        "data:image/(png|jpeg|gif|webp|svg\\+xml);base64,[A-Za-z0-9+/]+=*");

    public static boolean isIdent(String s) { return s != null && IDENT.matcher(s).matches() && !KEYWORDS.contains(s); }

    /** Validates and normalizes a raw value for a property. Throws IllegalArgumentException with a user message. */
    public static String normalize(Prop p, String raw) {
        String v = raw == null ? "" : raw;
        switch (p.kind) {
            case INT: {
                int n;
                try { n = Integer.parseInt(v.trim()); }
                catch (NumberFormatException e) { throw new IllegalArgumentException(p.label + " must be a whole number"); }
                return String.valueOf(Math.max(p.min, Math.min(p.max, n)));
            }
            case BOOL: {
                String t = v.trim().toLowerCase();
                if (t.equals("true") || t.equals("1")) return "true";
                if (t.equals("false") || t.equals("0")) return "false";
                throw new IllegalArgumentException(p.label + " must be true or false");
            }
            case COLOR: {
                String t = v.trim();
                if (t.isEmpty() || COLOR.matcher(t).matches()) return t;
                throw new IllegalArgumentException(p.label + " must be #rgb, #rrggbb, a color name or rgb(r,g,b)");
            }
            case CHOICE:
                if (p.choices.contains(v)) return v;
                throw new IllegalArgumentException(p.label + " must be one of " + p.choices);
            case NAME:
                if (!isIdent(v)) throw new IllegalArgumentException(p.label + " must be a Java identifier (letters, digits, _; not a keyword)");
                if (RESERVED.contains(v)) throw new IllegalArgumentException("'" + v + "' is reserved by the generated code");
                return v;
            case HANDLER:
                if (v.isEmpty()) return v;
                if (!isIdent(v)) throw new IllegalArgumentException(p.label + " must be empty or a Java identifier");
                if (RESERVED.contains(v)) throw new IllegalArgumentException("'" + v + "' is reserved by the generated code");
                return v;
            case LIST:
                return v.replace("\r", "").replace("\n", " ");
            case URL: {
                String u = v.trim();
                if (u.isEmpty()) return u;
                if (u.length() > 200000) throw new IllegalArgumentException(p.label + " is too long (max 200000 characters)");
                for (int i = 0; i < u.length(); i++) {
                    char ch = u.charAt(i);
                    if (ch <= ' ' || ch == '"' || ch == '\'' || ch == '<' || ch == '>' || ch == '\\' || ch > 126)
                        throw new IllegalArgumentException(p.label + " must not contain spaces, quotes or angle brackets");
                }
                if (u.startsWith("https://") || u.startsWith("http://")) return u;
                if (DATA_IMAGE.matcher(u).matches()) return u;
                throw new IllegalArgumentException(p.label + " must be an http(s) URL or data:image/png|jpeg|gif|webp|svg+xml;base64,...");
            }
            default:
                return v;
        }
    }
}
