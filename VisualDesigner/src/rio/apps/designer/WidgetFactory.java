package rio.apps.designer;

import rio.ui.ActionList;
import rio.ui.ActivityBar;
import rio.ui.Button;
import rio.ui.CodeEditorWidget;
import rio.ui.Checkbox;
import rio.ui.Divider;
import rio.ui.Dropdown;
import rio.ui.FileTreeWidget;
import rio.ui.Frame;
import rio.ui.TabWidget;
import rio.ui.Label;
import rio.ui.ProgressBar;
import rio.ui.RadioGroup;
import rio.ui.ImageWidget;
import rio.ui.Slider;
import rio.ui.StatusBar;
import rio.ui.Table;
import rio.ui.TerminalWidget;
import rio.ui.Tabs;
import rio.ui.TextBlock;
import rio.ui.TextField;
import rio.ui.Widget;
import rio.ui.AbstractWidget;

import java.util.ArrayList;
import java.util.List;

/**
 * Builds the real rio-ui widget for a design component. The canvas shows exactly what this returns
 * (its describe line is sent to the browser), so the design and the running UI cannot drift apart.
 */
public final class WidgetFactory {
    private WidgetFactory() {}

    public static List<String> items(String csv) {
        List<String> out = new ArrayList<String>();
        for (String s : csv.split(",")) {
            String t = s.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /** Activity bar entries are "value|label|title", separated by commas. */
    public static List<ActivityBar.Item> activityItems(String csv) {
        List<ActivityBar.Item> out = new ArrayList<ActivityBar.Item>();
        for (String s : items(csv)) {
            String[] f = s.split("\\|", -1);
            String value = f[0].trim();
            String label = f.length > 1 && !f[1].trim().isEmpty() ? f[1].trim() : value;
            String title = f.length > 2 && !f[2].trim().isEmpty() ? f[2].trim() : label;
            out.add(new ActivityBar.Item(value, label, title));
        }
        return out;
    }

    /** Rows are separated by ';' and cells by ','. Empty rows are dropped; cells are trimmed. */
    public static List<List<String>> tableRows(String text) {
        List<List<String>> out = new ArrayList<List<String>>();
        for (String r : text.split(";")) {
            if (r.trim().isEmpty()) continue;
            List<String> cells = new ArrayList<String>();
            for (String cell : r.split(",", -1)) cells.add(cell.trim());
            out.add(cells);
        }
        return out;
    }

    /** The wire line the browser renders for this component (position is handled by the canvas). */
    public static String describe(UiComponent c) {
        return build(c).describe(0);
    }

    public static Widget build(UiComponent c) {
        AbstractWidget w;
        String type = c.type();
        if (type.equals("GroupBox")) {
            w = new Frame(0, 0, c.get("title"));
        } else if (type.equals("Split")) {
            // in the designer a Split is drawn as a borderless frame with a gutter line between the panes
            Frame f = new Frame(0, 0, "");
            int first = c.getInt("firstSize"), g = c.getInt("spacing");
            boolean h = c.get("orientation").equals("horizontal");
            String pos = (first + g / 2) + "px";
            f.style("border", "1px dashed var(--border)");
            f.style("background", h
                ? "linear-gradient(90deg, transparent " + pos + ", var(--border-active) " + pos + ", var(--border-active) calc(" + pos + " + 1px), transparent calc(" + pos + " + 1px))"
                : "linear-gradient(180deg, transparent " + pos + ", var(--border-active) " + pos + ", var(--border-active) calc(" + pos + " + 1px), transparent calc(" + pos + " + 1px))");
            w = f;
        } else if (type.equals("TabWidget")) {
            List<String> it = items(c.get("items"));
            if (it.isEmpty()) it.add("(empty)");
            w = new TabWidget(0, 0, it, Math.min(c.getInt("currentIndex"), it.size() - 1), null);
        } else if (type.equals("Button")) {
            Button b = new Button(0, 0, c.get("text"), null);
            b.setEnabled(c.getBool("enabled"));
            if (!c.get("confirm").isEmpty()) b.confirm(c.get("confirm"));
            if (!c.get("hotkey").isEmpty()) b.hotkey(c.get("hotkey"));
            b.tip(c.name() + " : Button");
            w = b;
        } else if (type.equals("Checkbox")) {
            w = new Checkbox(0, 0, c.get("text"), c.getBool("checked"), null);
        } else if (type.equals("RadioGroup")) {
            List<String> it = items(c.get("items"));
            if (it.isEmpty()) it.add("(empty)");
            w = new RadioGroup(0, 0, it, Math.min(c.getInt("currentIndex"), it.size() - 1), null);
        } else if (type.equals("TextField")) {
            TextField t = new TextField(0, 0, Math.max(1, c.width() / 8));
            t.setValue(c.get("text"));
            w = t;
        } else if (type.equals("Dropdown")) {
            List<String> it = items(c.get("items"));
            if (it.isEmpty()) it.add("(empty)");
            w = new Dropdown(0, 0, Math.max(1, c.width() / 8), it, Math.min(c.getInt("currentIndex"), it.size() - 1), null);
        } else if (type.equals("Slider")) {
            int min = c.getInt("minimum"), max = c.getInt("maximum");
            if (max <= min) max = min + 1;
            w = new Slider(0, 0, Math.max(1, c.width() / 8), min, max, c.getInt("value"), c.get("text"), null);
        } else if (type.equals("ListBox")) {
            ActionList l = new ActionList(0, 0, Math.max(1, c.width() / 8), Math.max(1, c.height() / 20));
            List<ActionList.Item> rows = new ArrayList<ActionList.Item>();
            for (String s : items(c.get("items"))) rows.add(ActionList.Item.plain(s, s));
            l.setItems(rows);
            w = l;
        } else if (type.equals("ProgressBar")) {
            w = new ProgressBar(0, 0, Math.max(1, c.width() / 8), c.getInt("value"));
        } else if (type.equals("TextBlock")) {
            w = new TextBlock(0, 0, Math.max(1, c.width() / 8), Math.max(1, c.height() / 18), c.get("text"));
        } else if (type.equals("Divider")) {
            w = new Divider(0, 0, Math.max(1, c.width() / 8));
        } else if (type.equals("Image")) {
            w = new ImageWidget(0, 0, Math.max(1, c.width() / 8), c.get("src")).alt(c.get("alt"));
        } else if (type.equals("Tabs")) {
            List<String> it = items(c.get("items"));
            if (it.isEmpty()) it.add("(empty)");
            w = new Tabs(0, 0, it, Math.min(c.getInt("currentIndex"), it.size() - 1), null);
        } else if (type.equals("StatusBar")) {
            StatusBar sb = new StatusBar();
            for (String s : items(c.get("left"))) sb.addLeft(s, "plain");
            for (String s : items(c.get("right"))) sb.addRight(s, "plain");
            w = sb;
        } else if (type.equals("Table")) {
            w = new Table(0, 0, items(c.get("columns")), tableRows(c.get("rows")));
        } else if (type.equals("ActivityBar")) {
            ActivityBar bar = new ActivityBar(c.get("direction"));
            for (ActivityBar.Item it : activityItems(c.get("items"))) bar.add(it);
            bar.setActive(c.get("active"));
            w = bar;
        } else if (type.equals("Terminal")) {
            String tr = c.get("transcript");
            if (tr.isEmpty()) tr = DEMO_TERMINAL;
            w = new TerminalWidget().setTranscript(tr).setPrompt(c.get("prompt")).setCwd(c.get("cwd"));
        } else if (type.equals("CodeEditor")) {
            // Design-time demo: the canvas shows the real Zed editor widget with sample code,
            // so what you arrange here looks exactly like the running app. No real FS is touched.
            CodeEditorWidget ed = new CodeEditorWidget(new DemoCollab());
            ed.openFile("/designs/" + c.name() + ".java", c.name() + ".java");
            w = ed;
        } else if (type.equals("FileTree")) {
            // Design-time demo: real filetree renderer with a sample workspace tree.
            FileTreeWidget tree = new FileTreeWidget(demoTree(), path -> { }, null);
            tree.setSelected("/src/rio/apps/ZedEditor.java");
            w = tree;
        } else {
            w = new Label(0, 0, c.get("text"));
        }
        applyAppearance(w, c);
        return w;
    }

    /** Demo data for the design canvas only: makes IDE widgets look like the running ZedEditor. */
    private static final String DEMO_TERMINAL =
        "rio terminal  ·  /workspace\n"
        + "$ ls designs\n"
        + "MainForm.java  ZedEditor.java  ZedEditor.rio-ui  ZedEditorBase.java\n"
        + "$ ";
    private static final String DEMO_CODE =
        "package rio.apps;\n\n"
        + "import rio.ui.CodeEditorWidget;\n"
        + "import rio.ui.FileTreeWidget;\n\n"
        + "public class ZedEditorDemo {\n"
        + "    private final CodeEditorWidget editor;\n\n"
        + "    public ZedEditorDemo(CodeEditorWidget editor) {\n"
        + "        this.editor = editor;\n"
        + "    }\n\n"
        + "    public String describe() {\n"
        + "        return editor.getBoundPath();\n"
        + "    }\n}\n";

    private static final class DemoCollab implements CodeEditorWidget.CollabPort {
        private final java.util.Set<Integer> bps = new java.util.HashSet<>();
        private String content = DEMO_CODE;
        @Override public String getContent(String path) { return content; }
        @Override public void setContent(String path, String value) { content = value == null ? "" : value; }
        @Override public boolean isDirty(String path) { return false; }
        @Override public void save(String path) { }
        @Override public void discard(String path) { content = DEMO_CODE; }
        @Override public void subscribe(String path) { }
        @Override public void unsubscribe(String path) { }
        @Override public String language(String path) { return "java"; }
        @Override public String gutterMarks(String path) { return "3,M;7,A;12,D;"; }
        @Override public String viewers(String path) { return "7,#6c8cff;"; }
        @Override public String blame(String path) { return ""; }
        @Override public java.util.Set<Integer> breakpoints(String path) { return bps; }
        @Override public String breakpointBlob(String path) { return "10,DU;"; }
        @Override public boolean toggleBreakpoint(String path, int line) {
            if (!bps.remove(line)) bps.add(line);
            return true;
        }
    }

    private static final class DemoNode implements FileTreeWidget.TreeNode {
        private final String name, path;
        private final boolean dir;
        private final List<FileTreeWidget.TreeNode> kids;
        DemoNode(String name, String path, boolean dir, FileTreeWidget.TreeNode... kids) {
            this.name = name; this.path = path; this.dir = dir;
            this.kids = java.util.Arrays.asList(kids);
        }
        @Override public String name() { return name; }
        @Override public boolean isDir() { return dir; }
        @Override public String path() { return path; }
        @Override public Iterable<? extends FileTreeWidget.TreeNode> children() { return kids; }
    }

    private static FileTreeWidget.TreeNode demoTree() {
        return new DemoNode("/", "/", true,
            new DemoNode("src", "/src", true,
                new DemoNode("rio", "/src/rio", true,
                    new DemoNode("apps", "/src/rio/apps", true,
                        new DemoNode("ZedEditor.java", "/src/rio/apps/ZedEditor.java", false),
                        new DemoNode("IdeApp.java", "/src/rio/apps/IdeApp.java", false)))),
            new DemoNode("designs", "/designs", true,
                new DemoNode("ZedEditor.rio-ui", "/designs/ZedEditor.rio-ui", false),
                new DemoNode("ZedEditorBase.java", "/designs/ZedEditorBase.java", false)),
            new DemoNode("README.md", "/README.md", false),
            new DemoNode("pom.xml", "/pom.xml", false));
    }

    /**
     * Inline CSS pairs {property, value} that a component adds on top of its widget's default look.
     * Shared by the canvas and the Java generator so both produce the same result.
     */
    public static List<String[]> styles(UiComponent c) {
        List<String[]> out = new ArrayList<String[]>();
        if (c.type().equals("GroupBox") && !c.getBool("border")) out.add(new String[]{"border", "none"});
        if (c.type().equals("Label") && !c.get("alignment").equals("left")) out.add(new String[]{"text-align", c.get("alignment")});
        if (c.spec().prop("color") != null) {
            if (!c.get("color").isEmpty()) out.add(new String[]{"color", c.get("color")});
            if (!c.get("background").isEmpty()) out.add(new String[]{"background", c.get("background")});
            int fs = c.getInt("fontSize");
            if (fs > 0) out.add(new String[]{"font-size", fs + "px"});
        }
        return out;
    }

    static void applyAppearance(AbstractWidget w, UiComponent c) {
        for (String[] s : styles(c)) w.style(s[0], s[1]);
    }
}
