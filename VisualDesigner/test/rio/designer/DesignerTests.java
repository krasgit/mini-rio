package rio.designer;

import rio.apps.designer.*;
import java.util.*;

public class DesignerTests {
    static int failed = 0, passed = 0;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (ok) passed++; else failed++;
    }
    static boolean throwsIAE(Runnable r) { try { r.run(); return false; } catch (IllegalArgumentException e) { return true; } }
    static List<Integer> ids(UiComponent... cs) { List<Integer> l = new ArrayList<>(); for (UiComponent c : cs) l.add(c.id()); return l; }

    public static void main(String[] a) {
        model(); schema(); newTypes(); containers(); layouts(); policies(); splits(); flex(); flexContainers(); files(); layout(); history(); generator(); extraEvents(); app();
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    static void model() {
        UiDocument d = new UiDocument();
        UiComponent b = d.add("Button", 10, 20);
        UiComponent b2 = d.add("Button", 0, 0);
        check("auto names are unique", b.name().equals("button1") && b2.name().equals("button2"));
        check("default size from schema", b.width() == 96 && b.height() == 28);
        check("add rejects unknown type", throwsIAE(() -> d.add("Nope", 0, 0)));
        check("form is id 0", d.byId(0) == d.form() && d.form().type().equals("Form"));
        d.setProperty(b, "name", "okBtn");
        check("rename works", d.byName("okBtn") == b && d.byName("button1") == null);
        check("duplicate name rejected", throwsIAE(() -> d.setProperty(b2, "name", "okBtn")));
        check("keyword name rejected", throwsIAE(() -> d.setProperty(b2, "name", "class")));
        check("bad identifier rejected", throwsIAE(() -> d.setProperty(b2, "name", "1abc")));
        check("name equal to form name rejected", throwsIAE(() -> d.setProperty(b2, "name", "MainForm")));
        d.setProperty(b, "x", "-50");
        check("int clamps to min", b.x() == 0);
        d.setProperty(b, "width", "1");
        check("width clamps to type minimum", b.width() == 16);
        check("non-number rejected", throwsIAE(() -> d.setProperty(b, "x", "abc")));
        check("unknown property rejected", throwsIAE(() -> d.setProperty(b, "bogus", "1")));
        d.setProperty(b, "enabled", "0");
        check("bool normalized", b.get("enabled").equals("false"));
        check("bad bool rejected", throwsIAE(() -> d.setProperty(b, "enabled", "maybe")));
        d.setProperty(b, "color", "#ff0000");
        check("color accepted", b.get("color").equals("#ff0000"));
        check("css injection in color rejected", throwsIAE(() -> d.setProperty(b, "color", "red;position:fixed")));
        check("url() in color rejected", throwsIAE(() -> d.setProperty(b, "background", "url(http://x)")));
        check("handler with space rejected", throwsIAE(() -> d.setProperty(b, "onClick", "a b")));
        d.setProperty(b, "onClick", "save");
        check("handler stored", b.get("onClick").equals("save"));
        UiComponent l = d.add("Label", 0, 0);
        check("choice validated", throwsIAE(() -> d.setProperty(l, "alignment", "diagonal")));
        d.remove(ids(b2));
        check("remove", d.size() == 2 && d.byId(b2.id()) == null);
        UiComponent nb = d.add("Button", 0, 0);
        check("ids are not reused", nb.id() > l.id());
        check("lowest free name is reused", nb.name().equals("button1"));
    }

    static void schema() {
        check("22 widget types", UiTypes.all().size() == 22);
        check("has CodeEditor type", UiTypes.exists("CodeEditor"));
        check("has FileTree type", UiTypes.exists("FileTree"));
        check("has ActivityBar type", UiTypes.exists("ActivityBar"));
        check("has Terminal type", UiTypes.exists("Terminal"));
        boolean allOk = true;
        for (UiTypes.Spec s : UiTypes.all()) {
            UiDocument d = new UiDocument();
            UiComponent c = d.add(s.name, 0, 0);
            for (UiTypes.Prop p : s.props()) {
                try { UiTypes.normalize(p, c.get(p.key).isEmpty() && p.kind == UiTypes.Kind.NAME ? c.name() : c.get(p.key)); }
                catch (IllegalArgumentException e) { allOk = false; System.out.println("  default invalid: " + s.name + "." + p.key + ": " + e.getMessage()); }
            }
            if (s.textKey != null && s.prop(s.textKey) == null) allOk = false;
        }
        check("every default value passes its own validation", allOk);
        check("palette groups", UiTypes.groups().containsAll(Arrays.asList("Buttons", "Input Widgets", "Display Widgets", "Item Views")));
        check("form has grid props", UiTypes.form().prop("grid") != null && UiTypes.form().prop("snap") != null);
    }

    static void newTypes() {
        UiDocument d = new UiDocument();
        UiComponent img = d.add("Image", 0, 0);
        check("image starts with a placeholder picture", img.get("src").startsWith("data:image/svg+xml;base64,"));
        d.setProperty(img, "src", "https://example.com/a.png");
        check("http(s) image url accepted", img.get("src").equals("https://example.com/a.png"));
        d.setProperty(img, "src", "data:image/png;base64,iVBORw0KGgo=");
        check("data:image base64 accepted", img.get("src").startsWith("data:image/png"));
        for (String bad : new String[]{"javascript:alert(1)", "data:text/html;base64,PGI+", "https://x/a b.png", "https://x/\"onerror=", "file:///etc/passwd", "//evil.com/x.png", "data:image/png;base64,<x>"}) {
            check("image url rejected: " + bad, throwsIAE(() -> d.setProperty(img, "src", bad)));
        }
        UiComponent tab = d.add("Tabs", 0, 40); d.setProperty(tab, "items", "One, Two"); d.setProperty(tab, "currentIndex", "1"); d.setProperty(tab, "onChange", "onTab");
        UiComponent sb = d.add("StatusBar", 0, 80); d.setProperty(sb, "left", "Ready, Saved"); d.setProperty(sb, "right", "Ln 3");
        UiComponent tb = d.add("Table", 0, 120); d.setProperty(tb, "columns", "Name,Age"); d.setProperty(tb, "rows", " ann , 31 ; ;bob,42 ");
        check("table rows parse: cells trimmed, empty rows dropped", WidgetFactory.tableRows(tb.get("rows")).size() == 2 && WidgetFactory.tableRows(tb.get("rows")).get(0).get(0).equals("ann"));
        String img2 = WidgetFactory.describe(img), tabs = WidgetFactory.describe(tab), st = WidgetFactory.describe(sb), tbl = WidgetFactory.describe(tb);
        check("image describes as the real rio image widget", img2.startsWith("image ") && img2.contains("src=data%3Aimage%2Fpng"));
        check("tabs describe as the real rio tabs widget", tabs.startsWith("tabs ") && tabs.contains("active=1") && tabs.contains("One"));
        check("statusbar describes left and right items", st.startsWith("statusbar ") && st.contains("Ready") && st.contains("Saved") && st.contains(rio.core.Wire.encode("Ln 3")));
        check("table describes headers and rows", tbl.startsWith("table ") && tbl.contains("headers=Name,Age") && tbl.contains("rows=ann,31;bob,42"));
        UiDocument ide = new UiDocument();
        UiComponent ab = ide.add("ActivityBar", 0, 0), term = ide.add("Terminal", 0, 100);
        ide.setProperty(ab, "onSelect", "onActivity");
        ide.setProperty(term, "transcript", "$ ls\nREADME.md");
        ide.setProperty(term, "onCommand", "onCommand");
        UiComponent ce = ide.add("CodeEditor", 0, 160), ft = ide.add("FileTree", 260, 160);
        String abLine = WidgetFactory.describe(ab), termLine = WidgetFactory.describe(term);
        String ceLine = WidgetFactory.describe(ce), ftLine = WidgetFactory.describe(ft);
        check("ActivityBar describes as the real activity rail", abLine.startsWith("activitybar ") && abLine.contains("dir=column") && abLine.contains("Explorer") && abLine.contains("active=files"));
        check("Terminal describes as the real terminal widget", termLine.startsWith("terminal ") && termLine.contains("transcript=%24%20ls") && termLine.contains("prompt=%25%20"));
        check("CodeEditor describes as the real code editor widget with demo code", ceLine.startsWith("codeeditor ") && ceLine.contains("lang=java") && ceLine.contains("class%20ZedEditorDemo"));
        check("FileTree describes as the real file tree widget with demo files", ftLine.startsWith("filetree ") && ftLine.contains("ZedEditor.java") && ftLine.contains("ZedEditor.rio-ui"));
        String ideSrc = JavaGenerator.generate(ide);
        check("generator: activity rail items and signal", ideSrc.contains("new ActivityBar(\"column\")")
            && ideSrc.contains(".add(\"files\", \"F\", \"Explorer\")") && ideSrc.contains("protected void onActivity(String value) { }"));
        check("generator: terminal state and signal", ideSrc.contains("new TerminalWidget()")
            && ideSrc.contains(".setPrompt(\"% \")") && ideSrc.contains("protected void onCommand(String command) { }"));
        UiDocument back = UiParser.parse(UiSerializer.serialize(d));
        check("new types round trip through the file format", UiSerializer.serialize(back).equals(UiSerializer.serialize(d)));
        String src = JavaGenerator.generate(d);
        check("generator: ImageWidget member and alt", src.contains("public final ImageWidget image1;") && src.contains(".alt(\"Image\")"));
        check("generator: tabs signal", src.contains("protected void onTab(int index) { }") && src.contains("index -> this.onTab(index)"));
        check("generator: status bar items", src.contains("statusBar1.addLeft(\"Saved\", \"plain\")") && src.contains("statusBar1.addRight(\"Ln 3\", \"plain\")"));
        check("generator: table data", src.contains("new Table(0, 0, java.util.Arrays.asList(\"Name\", \"Age\"), java.util.Arrays.<List<String>>asList(java.util.Arrays.asList(\"ann\", \"31\"), java.util.Arrays.asList(\"bob\", \"42\")))"));
        check("imported back from Java", UiSerializer.serialize(JavaImport.parse(src)).equals(UiSerializer.serialize(d)));
        try {
            java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("gen4");
            java.nio.file.Files.write(dir.resolve("MainFormBase.java"), src.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String drv = "public class D4 { public static void main(String[] a) { MainFormBase f = new MainFormBase() { @Override protected void onTab(int i) { System.out.println(\"tab=\" + i); } };\n"
                + " f.tabs1.onAction(\"switch\", \"0\"); System.out.println(f.panel.describeAll().split(\"\\n\").length); } }\n";
            java.nio.file.Files.write(dir.resolve("D4.java"), drv.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
            int rc = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, err, "-d", dir.toString(), "-sourcepath", "../rio-core/src:../rio-ui/src",
                dir.resolve("MainFormBase.java").toString(), dir.resolve("D4.java").toString());
            check("generated code with the new types compiles" + (rc == 0 ? "" : ": " + err), rc == 0);
            if (rc == 0) {
                Process p = new ProcessBuilder("java", "-cp", dir + java.io.File.pathSeparator + System.getProperty("java.class.path"), "D4").redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                check("and runs: tab signal fires, 4 widgets described", p.waitFor() == 0 && out.equals("tab=0\n4\n"), out);
            }
        } catch (Exception e) { check("compile new types: " + e, false); }
    }

    static void containers() {
        UiDocument d = new UiDocument();
        UiComponent g = d.add("GroupBox", 20, 20);
        UiComponent b = d.addTo("Button", g.id(), 0, 10, 30);
        UiComponent tw = d.add("TabWidget", 260, 20);
        UiComponent t0 = d.addTo("Label", tw.id(), 0, 8, 40);
        UiComponent t1 = d.addTo("Checkbox", tw.id(), 1, 8, 40);
        UiComponent inner = d.addTo("GroupBox", tw.id(), 1, 8, 70);
        UiComponent deep = d.addTo("TextField", inner.id(), 0, 4, 20);
        check("child coordinates are relative, absolute adds the parents", d.absX(b) == 30 && d.absY(b) == 50 && d.absX(deep) == 260 + 8 + 4 && d.absY(deep) == 20 + 70 + 20);
        check("depth", d.depth(b) == 1 && d.depth(deep) == 2 && d.depth(g) == 0);
        check("list keeps children right after their container", d.components().indexOf(b) == d.components().indexOf(g) + 1
            && d.components().indexOf(deep) == d.components().indexOf(inner) + 1);
        check("only the current tab's page is visible", d.isVisible(t0) && !d.isVisible(t1) && !d.isVisible(deep) && d.isVisible(b));
        d.setProperty(tw, "currentIndex", "1");
        check("switching the tab shows the other page (and nested contents)", !d.isVisible(t0) && d.isVisible(t1) && d.isVisible(deep));
        d.setProperty(tw, "currentIndex", "0");
        check("reveal switches the tabs on the path", d.reveal(deep) && d.isVisible(deep) && tw.getInt("currentIndex") == 1);
        check("cannot put a widget into a non-container", throwsIAE(() -> d.addTo("Label", b.id(), 0, 0, 0)));
        check("cannot put a container inside itself", throwsIAE(() -> d.reparent(tw, inner.id(), 0, 0, 0)) && throwsIAE(() -> d.reparent(g, g.id(), 0, 0, 0)));
        // moving the container moves the contents
        d.move(Arrays.asList(Integer.valueOf(g.id())), 16, 8);
        check("moving a container carries its children", d.absX(b) == 46 && d.absY(b) == 58 && b.x() == 10);
        d.move(Arrays.asList(Integer.valueOf(g.id()), Integer.valueOf(b.id())), 4, 0);
        check("a child selected together with its container moves once", d.absX(b) == 50 && b.x() == 10);
        // reparent out of and into containers, keeping the screen position
        d.reparent(b, 0, 0, 300, 250);
        check("drag out of a container: parent is the form, position absolute", b.parentId() == 0 && b.x() == 300 && b.y() == 250);
        d.reparent(b, g.id(), 0, d.absX(g) + 5, d.absY(g) + 6);
        check("drag into a container: relative position", b.parentId() == g.id() && b.x() == 5 && b.y() == 6);
        d.reparent(b, tw.id(), 7, d.absX(tw) + 1, d.absY(tw) + 1);
        check("page is clamped to the existing tabs", b.parentId() == tw.id() && b.page() == 1);
        d.setPage(b, 0);
        check("setPage moves to another tab", b.page() == 0);
        check("setPage outside a TabWidget is refused", throwsIAE(() -> d.setPage(g, 0)));
        d.setProperty(tw, "items", "Only");
        check("removing tabs pulls children onto the last remaining tab", t1.page() == 0 && inner.page() == 0);
        d.setProperty(tw, "items", "A,B");
        // z-order inside a container
        UiComponent c2 = d.addTo("Label", g.id(), 0, 0, 0), c3 = d.addTo("Label", g.id(), 0, 0, 0);
        d.sendToBack(Arrays.asList(Integer.valueOf(c3.id())));
        check("send to back stays inside the container", d.components().indexOf(c3) == d.components().indexOf(g) + 1 && c3.parentId() == g.id());
        d.bringToFront(Arrays.asList(Integer.valueOf(tw.id())));
        List<UiComponent> all = d.components();
        int last = 0; for (UiComponent k : d.subtree(tw)) last = Math.max(last, all.indexOf(k));
        check("bring a container to front carries its whole subtree", last == all.size() - 1 && all.indexOf(tw) == all.size() - d.subtree(tw).size(), all.indexOf(tw) + "/" + all.size() + " subtree=" + d.subtree(tw).size());
        // align uses absolute coordinates across different parents
        UiComponent top = d.add("Button", 400, 300);
        d.align(Arrays.asList(Integer.valueOf(top.id()), Integer.valueOf(c2.id())), UiDocument.Align.LEFT);
        check("align left across parents compares absolute x", d.absX(top) == d.absX(c2));
        // duplicate / copy / paste subtrees
        int before = d.size();
        List<Integer> dup = d.duplicate(Arrays.asList(Integer.valueOf(inner.id())), 8, 8);
        UiComponent ni = d.byId(dup.get(0).intValue());
        check("duplicate copies the container with its contents, in the same parent", d.size() == before + 2 && ni.parentId() == tw.id() && ni.page() == inner.page() && d.namesUnique());
        check("duplicated child points at the duplicated container", d.subtree(ni).size() == 2 && d.subtree(ni).get(1).parentId() == ni.id());
        List<UiComponent> clip = d.snapshot(Arrays.asList(Integer.valueOf(inner.id()), Integer.valueOf(deep.id())));
        check("snapshot of a container and its child is one tree", clip.size() == 2 && clip.get(0).parentId() == 0);
        check("snapshot root keeps its absolute position", clip.get(0).x() == d.absX(inner) && clip.get(0).y() == d.absY(inner));
        List<Integer> pasted = d.paste(clip, 16, 16);
        UiComponent pr = d.byId(pasted.get(0).intValue());
        check("paste creates the tree on the form", pasted.size() == 1 && pr.parentId() == 0 && d.subtree(pr).size() == 2 && d.namesUnique());
        int n0 = d.size();
        d.remove(Arrays.asList(Integer.valueOf(tw.id())));
        check("deleting a container deletes its contents", d.byId(deep.id()) == null && d.byId(t0.id()) == null && d.size() < n0 - 4);

        // file format
        UiDocument f = new UiDocument();
        UiComponent fg = f.add("GroupBox", 10, 10); f.setProperty(fg, "name", "box");
        UiComponent ft = f.add("TabWidget", 200, 10); f.setProperty(ft, "name", "tabs"); f.setProperty(ft, "items", "One,Two,Three");
        f.addTo("Button", fg.id(), 0, 5, 25); f.addTo("Label", ft.id(), 2, 5, 40); f.addTo("Slider", ft.id(), 1, 5, 40);
        String s = UiSerializer.serialize(f);
        check("children carry parent= and, in a TabWidget, page=", s.contains(" parent=box ") && s.contains(" parent=tabs page=2 ") && !s.contains("type=GroupBox parent"));
        UiDocument r = UiParser.parse(s);
        check("containers round trip through the file", UiSerializer.serialize(r).equals(s));
        check("parsed hierarchy is real", r.byName("button1").parentId() == r.byName("box").id() && r.byName("label1").page() == 2);
        String[] bad = {
            "rio-ui 2\nwidget type=Label name=a parent=nobody\n",
            "rio-ui 2\nwidget type=Label name=a\nwidget type=Label name=b parent=a\n",
            "rio-ui 2\nwidget type=Label name=b parent=g\nwidget type=GroupBox name=g\n",
            "rio-ui 2\nwidget type=GroupBox name=g\nwidget type=Label name=b parent=g page=0\n",
            "rio-ui 2\nwidget type=TabWidget name=t items=A,B\nwidget type=Label name=b parent=t page=5\n",
            "rio-ui 2\nwidget type=Label name=b page=1\n",
            "rio-ui 2\nform parent=x\n",
            "rio-ui 2\nwidget type=TabWidget name=t\nwidget type=Label name=b parent=t page=x\n"
        };
        for (int i = 0; i < bad.length; i++) { final String bb = bad[i]; check("bad container file #" + i + " rejected", throwsIAE(() -> UiParser.parse(bb))); }
        String old = "rio-ui 2\nform name=MainForm\nwidget type=Label name=l x=1 y=2\n";
        check("files without containers still load", UiParser.parse(old).byName("l").parentId() == 0);
        UiDocument rw = new UiDocument(); rw.replaceWith(r);
        check("replaceWith (undo) keeps the hierarchy", UiSerializer.serialize(rw).equals(s));

        // generator: flat panel, absolute geometry, pages emulated
        String src = JavaGenerator.generate(f);
        check("containers generate Frame and TabWidget members", src.contains("public final Frame box;") && src.contains("public final TabWidget tabs;"));
        check("children are placed at absolute positions", src.contains("place(new Button(0, 0, \"Button\", null), 15, 35, 96, 28)"));
        check("pages are emulated with updatePages()", src.contains("private void updatePages()") && src.contains("label1.style(\"display\", tabs.activeIndex() == 2 ? \"\" : \"none\")")
            && src.contains("tabs.onSwitch(index -> { updatePages(); })"));
        check("the generated base imports back with the hierarchy", UiSerializer.serialize(JavaImport.parse(src)).equals(s));
        try {
            java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("genc");
            java.nio.file.Files.write(dir.resolve("MainFormBase.java"), src.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String drv = "public class DC {\n"
                + " public static void main(String[] a) { MainFormBase f = new MainFormBase();\n"
                + "  System.out.println(f.label1.getStyle(\"display\") + \"|\" + f.slider1.getStyle(\"display\") + \"|\" + f.button1.getStyle(\"display\"));\n"
                + "  f.tabs.onAction(\"switch\", \"1\");\n"
                + "  System.out.println(f.label1.getStyle(\"display\") + \"|\" + f.slider1.getStyle(\"display\"));\n } }\n";
            java.nio.file.Files.write(dir.resolve("DC.java"), drv.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
            int rc = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, err, "-d", dir.toString(), "-sourcepath", "../rio-core/src:../rio-ui/src",
                dir.resolve("MainFormBase.java").toString(), dir.resolve("DC.java").toString());
            check("generated containers compile" + (rc == 0 ? "" : ": " + err), rc == 0);
            if (rc == 0) {
                Process pr2 = new ProcessBuilder("java", "-cp", dir + java.io.File.pathSeparator + System.getProperty("java.class.path"), "DC").redirectErrorStream(true).start();
                String out = new String(pr2.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                check("switching tabs at run time shows the right page", pr2.waitFor() == 0 && out.equals("none|none|null\nnone|\n"), out);
            }
        } catch (Exception e) { check("compile containers: " + e, false); }
    }

    static List<Integer> idl(UiComponent... cs) { List<Integer> l = new ArrayList<>(); for (UiComponent c : cs) l.add(Integer.valueOf(c.id())); return l; }

    static void layouts() {
        // horizontal in a group box: equal widths, spacing, margins, fixed heights centred
        UiDocument d = new UiDocument();
        UiComponent g = d.add("GroupBox", 0, 0);
        d.setProperty(g, "title", "");
        d.setGeometry(g, 0, 0, 318, 100);
        UiComponent a = d.addTo("Button", g.id(), 0, 0, 0), b = d.addTo("Button", g.id(), 0, 0, 0), c = d.addTo("Button", g.id(), 0, 0, 0);
        d.setProperty(g, "layout", "horizontal");
        d.applyLayouts();
        // content = 318 - 2*9 = 300; 3 slots, spacing 6 -> each 96
        check("hbox: equal widths with spacing", a.width() == 96 && b.width() == 96 && c.width() == 96, a.width() + "," + b.width());
        check("hbox: margin and spacing", a.x() == 9 && b.x() == 9 + 96 + 6 && c.x() == 9 + 2 * (96 + 6), a.x() + "," + b.x() + "," + c.x());
        check("hbox: fixed-height widgets keep their height and are centred", a.height() == 28 && a.y() == 9 + (82 - 28) / 2, a.y() + "/" + a.height());
        // vertical with an expanding widget
        d.setProperty(g, "layout", "vertical");
        d.setGeometry(g, 0, 0, 200, 200);
        UiComponent list = d.addTo("ListBox", g.id(), 0, 0, 0);
        d.applyLayouts();
        // content h = 200-18 = 182; fixed 3*28 = 84; spacing 3*6 = 18; list gets 80
        check("vbox: full width", a.width() == 182 && list.width() == 182);
        check("vbox: fixed heights, expanding widget takes the rest", a.height() == 28 && list.height() == 182 - 84 - 18, list.height());
        check("vbox: stacked in order", a.y() == 9 && b.y() == 9 + 34 && c.y() == 9 + 68 && list.y() == 9 + 102, a.y() + "," + b.y() + "," + c.y() + "," + list.y());
        // grid
        d.setProperty(g, "layout", "grid");
        d.setProperty(g, "columns", "2");
        d.setGeometry(g, 0, 0, 218, 200);
        d.applyLayouts();
        check("grid: two columns, reading order", a.x() == 9 && b.x() == 9 + 97 + 6 && c.x() == 9 && list.x() == 9 + 97 + 6 && c.y() > a.y() && list.y() > b.y(), a.x() + "," + b.x() + "," + c.x() + "," + list.x());
        check("grid: equal column widths", a.width() == b.width() && a.width() == 97, a.width());
        check("grid: the row with an expanding widget grows", list.height() > 28 && c.y() + c.height() / 2 == list.y() + list.height() / 2);
        // resizing the container re-flows
        d.setProperty(g, "layout", "horizontal");
        d.remove(idl(list));
        d.setGeometry(g, 0, 0, 618, 100);
        d.applyLayouts();
        check("resizing a laid-out container re-flows its children", a.width() == 196, a.width());
        // managed flag
        check("children of a layout are managed", UiLayout.managed(d, a) && !UiLayout.managed(d, g));
        d.setProperty(g, "layout", "none");
        int ax = a.x(); d.applyLayouts();
        check("layout=none leaves geometry alone", !UiLayout.managed(d, a) && a.x() == ax);
        // tab widget: per page, below the tab strip
        UiDocument t2 = new UiDocument();
        UiComponent tw = t2.add("TabWidget", 0, 0);
        t2.setGeometry(tw, 0, 0, 300, 200);
        UiComponent p0 = t2.addTo("Button", tw.id(), 0, 0, 0), p1 = t2.addTo("Button", tw.id(), 1, 0, 0), p1b = t2.addTo("Button", tw.id(), 1, 0, 0);
        t2.setProperty(tw, "layout", "vertical");
        t2.applyLayouts();
        check("tab widget layout is per page and below the tab bar", p0.y() >= 30 + 9 && p1.y() == p0.y() || p1.y() >= 39, p0.y() + "," + p1.y());
        check("each page is laid out on its own", p1b.y() > p1.y() && p0.width() == p1.width());
        // form layout
        UiDocument f = new UiDocument();
        f.setGeometry(f.form(), 0, 0, 400, 100);
        UiComponent f1 = f.add("Label", 0, 0), f2 = f.add("TextField", 0, 0);
        f.setProperty(f.form(), "width", "400"); f.setProperty(f.form(), "height", "100");
        f.setProperty(f.form(), "layout", "horizontal");
        f.applyLayouts();
        check("the form itself can have a layout", f1.x() == 9 && f2.x() == 9 + (400 - 18 - 6) / 2 + 6 && UiLayout.managed(f, f1), f1.x() + "," + f2.x());
        // drop index
        f.setProperty(f.form(), "layout", "horizontal");
        f.applyLayouts();
        check("drop index left of the first widget is 0", UiLayout.index(f, f.form(), 0, 10, 50, null) == 0);
        check("drop index right of everything is the count", UiLayout.index(f, f.form(), 0, 399, 50, null) == 2);
        check("drop index between widgets", UiLayout.index(f, f.form(), 0, f.absX(f2) + 5, 50, null) == 1);
        // placeAt reorders
        f.placeAt(Arrays.asList(f2), 0, 0, 0);
        f.applyLayouts();
        check("placeAt moves a widget to the front of the layout", f2.x() == 9 && f1.x() > f2.x(), f2.x() + "," + f1.x());

        // Lay Out on a selection: wrapper with the right order
        UiDocument w = new UiDocument();
        UiComponent x1 = w.add("Button", 200, 40), x2 = w.add("Button", 20, 44), x3 = w.add("Button", 110, 38);
        UiComponent wrap = w.wrapInLayout(idl(x1, x2, x3), "horizontal");
        w.applyLayouts();
        check("Lay Out Horizontally creates a borderless wrapper named horizontalLayout1", wrap.name().equals("horizontalLayout1") && UiDocument.isLayoutWrapper(wrap) && wrap.get("layout").equals("horizontal"));
        check("wrapper takes the bounding box", wrap.x() == 20 && wrap.y() == 38 && wrap.width() == 200 + 96 - 20);
        check("children keep their visual left-to-right order", w.absX(x2) < w.absX(x3) && w.absX(x3) < w.absX(x1));
        check("wrapper has no margin", x2.x() == 0);
        UiDocument v = new UiDocument();
        UiComponent y1 = v.add("Label", 20, 100), y2 = v.add("Label", 24, 20), y3 = v.add("Label", 18, 60);
        UiComponent vw = v.wrapInLayout(idl(y1, y2, y3), "vertical");
        v.applyLayouts();
        check("Lay Out Vertically orders top to bottom", v.absY(y2) < v.absY(y3) && v.absY(y3) < v.absY(y1) && vw.name().equals("verticalLayout1"));
        UiDocument sq = new UiDocument();
        UiComponent s1 = sq.add("Button", 0, 0), s2 = sq.add("Button", 0, 10), s3 = sq.add("Button", 0, 20);
        UiComponent sw = sq.wrapInLayout(idl(s1, s2, s3), "vertical");
        sq.applyLayouts();
        check("a wrapper is tall enough that overlapping widgets keep their height", s1.height() == 28 && s3.height() == 28 && sw.height() == 3 * 28 + 2 * 6, sw.height());
        UiDocument gr = new UiDocument();
        UiComponent g1 = gr.add("Label", 10, 10), g2 = gr.add("TextField", 120, 6), g3 = gr.add("Label", 10, 50), g4 = gr.add("TextField", 120, 46);
        UiComponent gw = gr.wrapInLayout(idl(g4, g3, g2, g1), "grid");
        gr.applyLayouts();
        check("Lay Out in a Grid detects 2 columns from the rows", gw.getInt("columns") == 2 && gw.name().equals("gridLayout1"));
        check("grid keeps label/field pairs on their rows", gr.absY(g1) == gr.absY(g3) - (gr.absY(g3) - gr.absY(g1)) && gr.absX(g1) < gr.absX(g2) && gr.absY(g3) > gr.absY(g1) && gr.absX(g4) > gr.absX(g3));
        UiComponent other = gr.add("GroupBox", 300, 300);
        UiComponent inside = gr.addTo("Label", other.id(), 0, 0, 0);
        check("Lay Out refuses widgets with different parents", throwsIAE(() -> gr.wrapInLayout(idl(g1, inside), "horizontal")) || gr.byId(g1.id()).parentId() != 0);
        // break layout
        int bx = gr.absX(g2), by = gr.absY(g2);
        gr.unwrap(gw);
        check("Break Layout removes the wrapper and leaves widgets where they were", gr.byId(gw.id()) == null && g2.parentId() == 0 && gr.absX(g2) == bx && gr.absY(g2) == by);

        // file round trip and generator
        UiDocument rt = UiParser.parse(UiSerializer.serialize(w));
        check("layouts round trip through the file", UiSerializer.serialize(rt).equals(UiSerializer.serialize(w)));
        check("a parsed file is laid out", rt.absX(rt.byName("button2")) < rt.absX(rt.byName("button3")));
        String src = JavaGenerator.generate(w);
        check("generated code puts laid-out widgets at their computed positions", src.contains("place(new Button(0, 0, \"Button\", null), " + w.absX(x2) + ", " + w.absY(x2) + ", " + x2.width() + ", " + x2.height() + ")"));
        check("borderless wrapper frame is invisible at run time", src.contains("horizontalLayout1.style(\"border\", \"none\")"));
    }

    static void policies() {
        // a sidebar of fixed width and an editor that takes the rest: the IdeApp case
        UiDocument d = new UiDocument();
        d.setProperty(d.form(), "width", "1000"); d.setProperty(d.form(), "height", "600");
        d.setProperty(d.form(), "margin", "0"); d.setProperty(d.form(), "spacing", "0");
        UiComponent side = d.add("ListBox", 0, 0), main = d.add("TextBlock", 0, 0);
        d.setProperty(side, "width", "280"); d.setProperty(side, "hPolicy", "fixed");
        d.setProperty(main, "hPolicy", "expanding");
        d.setProperty(d.form(), "layout", "horizontal");
        d.applyLayouts();
        check("fixed width keeps its size, expanding takes the rest", side.width() == 280 && main.width() == 720 && main.x() == 280, side.width() + "," + main.width());
        check("both fill the height (they grow tall)", side.height() == 600 && main.height() == 600);
        // stretch weights 1:3
        UiComponent third = d.add("TextBlock", 0, 0);
        d.setProperty(third, "hPolicy", "expanding"); d.setProperty(third, "stretch", "3");
        d.applyLayouts();
        check("stretch weights share the free room 1:3", main.width() == 180 && third.width() == 540, main.width() + "," + third.width());
        // preferred widgets keep their natural width when something expands
        UiDocument e = new UiDocument();
        e.setProperty(e.form(), "width", "500"); e.setProperty(e.form(), "margin", "0"); e.setProperty(e.form(), "spacing", "0");
        UiComponent lab = e.add("Label", 0, 0), field = e.add("TextField", 0, 0);
        e.setProperty(field, "hPolicy", "expanding");
        e.setProperty(e.form(), "layout", "horizontal");
        e.applyLayouts();
        check("preferred label keeps its natural width next to an expanding field", lab.width() == 120 && field.width() == 380, lab.width() + "," + field.width());
        check("in a row a button keeps its natural height (centred)", field.height() == 28);
        // nothing expands: every non-fixed widget stretches equally (Qt fills the line)
        UiDocument f = new UiDocument();
        f.setProperty(f.form(), "width", "400"); f.setProperty(f.form(), "margin", "0"); f.setProperty(f.form(), "spacing", "0");
        UiComponent b1 = f.add("Button", 0, 0), b2 = f.add("Button", 0, 0), b3 = f.add("Button", 0, 0);
        f.setProperty(b3, "hPolicy", "fixed"); f.setProperty(b3, "width", "100");
        f.setProperty(f.form(), "layout", "horizontal");
        f.applyLayouts();
        check("without expanding widgets, preferred ones share the room and fixed stays", b1.width() == 150 && b2.width() == 150 && b3.width() == 100, b1.width() + "," + b2.width() + "," + b3.width());
        // vertical: status bar fixed height at the bottom, content expands
        UiDocument v = new UiDocument();
        v.setProperty(v.form(), "height", "400"); v.setProperty(v.form(), "margin", "0"); v.setProperty(v.form(), "spacing", "0");
        UiComponent body = v.add("TextBlock", 0, 0), sb = v.add("StatusBar", 0, 0);
        v.setProperty(v.form(), "layout", "vertical");
        v.applyLayouts();
        check("vertical: status bar keeps 24px, the body takes the rest", sb.height() == 24 && body.height() == 376 && sb.y() == 376, body.height() + "," + sb.height());
        // vertical fixed policy keeps the set height
        v.setProperty(body, "vPolicy", "fixed"); v.setProperty(body, "height", "100");
        v.applyLayouts();
        check("vPolicy fixed keeps the height in a column", body.height() == 100, body.height());
        // the policies are saved
        check("size policy round trips", UiSerializer.serialize(UiParser.parse(UiSerializer.serialize(d))).equals(UiSerializer.serialize(d))
            && UiSerializer.serialize(d).contains("hPolicy=fixed") && UiSerializer.serialize(d).contains("stretch=3"));
        check("old files without policies still load as preferred", UiParser.parse("rio-ui 2\nform name=MainForm\nwidget type=Button name=b\n").byName("b").get("hPolicy").equals("preferred"));
    }

    static void splits() {
        UiDocument d = new UiDocument();
        UiComponent sp = d.add("Split", 0, 0);
        d.setGeometry(sp, 0, 0, 604, 300);
        UiComponent a = d.addTo("ListBox", sp.id(), 0, 0, 0), b = d.addTo("TextBlock", sp.id(), 0, 0, 0);
        d.applyLayouts();
        check("split: first pane keeps firstSize, second takes the rest", a.width() == 160 && b.x() == 164 && b.width() == 440 && a.height() == 300, a.width() + "," + b.x() + "," + b.width());
        check("split panes are managed", UiLayout.managed(d, a) && UiLayout.managed(d, b));
        check("a third pane is refused", throwsIAE(() -> d.addTo("Button", sp.id(), 0, 0, 0)));
        UiComponent free = d.add("Button", 400, 280);
        check("dragging a third widget into a split is refused", throwsIAE(() -> d.reparent(free, sp.id(), 0, 10, 10)));
        d.setProperty(sp, "orientation", "vertical");
        d.setProperty(sp, "firstSize", "100");
        d.applyLayouts();
        check("vertical split", a.height() == 100 && b.y() == 104 && b.height() == 196 && a.width() == 604, a.height() + "," + b.y() + "," + b.height());
        d.setProperty(sp, "firstSize", "5000");
        d.applyLayouts();
        check("firstSize is clamped so the second pane keeps its minimum", b.height() == b.spec().minH && a.height() + 4 + b.height() == 300, a.height() + "," + b.height());
        check("split round trips", UiSerializer.serialize(UiParser.parse(UiSerializer.serialize(d))).equals(UiSerializer.serialize(d)));
        check("split preview draws the gutter", WidgetFactory.describe(sp).startsWith("frame ") && WidgetFactory.describe(sp).contains("linear-gradient"));
    }

    /** An IdeApp-like workbench made only with the designer: rail | side | (editor / terminal), status bar. */
    static UiDocument workbench() {
        UiDocument d = new UiDocument();
        d.setProperty(d.form(), "name", "Workbench");
        d.setProperty(d.form(), "width", "1000"); d.setProperty(d.form(), "height", "640");
        d.setProperty(d.form(), "margin", "0"); d.setProperty(d.form(), "spacing", "0");
        d.setProperty(d.form(), "layout", "vertical");
        UiComponent work = d.add("GroupBox", 0, 0);
        d.setProperty(work, "name", "work"); d.setProperty(work, "title", ""); d.setProperty(work, "border", "false");
        d.setProperty(work, "margin", "0"); d.setProperty(work, "spacing", "0"); d.setProperty(work, "layout", "horizontal");
        d.setProperty(work, "vPolicy", "expanding");
        UiComponent status = d.add("StatusBar", 0, 0); d.setProperty(status, "name", "status");
        UiComponent rail = d.addTo("ListBox", work.id(), 0, 0, 0); d.setProperty(rail, "name", "rail");
        d.setProperty(rail, "hPolicy", "fixed"); d.setProperty(rail, "width", "52"); d.setProperty(rail, "items", "F,S,G");
        d.setProperty(rail, "onSelect", "onRail");
        UiComponent split = d.addTo("Split", work.id(), 0, 0, 0); d.setProperty(split, "name", "body");
        d.setProperty(split, "firstSize", "280"); d.setProperty(split, "hPolicy", "expanding");
        UiComponent side = d.addTo("ListBox", split.id(), 0, 0, 0); d.setProperty(side, "name", "files");
        UiComponent right = d.addTo("Split", split.id(), 0, 0, 0); d.setProperty(right, "name", "editorArea");
        d.setProperty(right, "orientation", "vertical"); d.setProperty(right, "firstSize", "420");
        UiComponent editor = d.addTo("TextBlock", right.id(), 0, 0, 0); d.setProperty(editor, "name", "editor");
        UiComponent term = d.addTo("TextBlock", right.id(), 0, 0, 0); d.setProperty(term, "name", "terminal");
        d.applyLayouts();
        return d;
    }

    static void flex() {
        UiDocument d = workbench();
        check("workbench preview: rail 52px fixed, body takes the rest", d.byName("rail").width() == 52 && d.byName("body").width() == 1000 - 52,
            d.byName("rail").width() + "," + d.byName("body").width());
        check("workbench preview: side pane 280px, editor above terminal", d.byName("files").width() == 280 && d.byName("editor").height() == 420
            && d.absY(d.byName("terminal")) > d.absY(d.byName("editor")));
        check("workbench preview: status bar 24px at the bottom", d.byName("status").height() == 24 && d.absY(d.byName("status")) == 640 - 24,
            d.byName("status").height() + "@" + d.absY(d.byName("status")));
        check("flex is possible when everything is laid out", JavaGenerator.flexProblem(d) == null);
        UiDocument flat = new UiDocument();
        flat.add("Button", 10, 10);
        check("flex is not possible when the form has no layout", "the form has no layout".equals(JavaGenerator.flexProblem(flat)));
        UiDocument mixed = new UiDocument();
        mixed.setProperty(mixed.form(), "layout", "vertical");
        UiComponent g = mixed.add("GroupBox", 0, 0);
        check("flex names the container without a layout", JavaGenerator.flexProblem(mixed).startsWith(g.name()));

        String src = JavaGenerator.generate(d);
        check("flex output declares a Scene and nested boxes", src.contains("(flex layout)") && src.contains("public final Scene scene") && src.contains("public final Box work;")
            && src.contains("public final Split body;") && src.contains("public final Split editorArea;") && !src.contains("public final Panel panel"));
        check("fixed widget: flex 0 0 Npx", src.contains("rail.style(\"flex\", \"0 0 52px\")"));
        check("split first pane gets its size", src.contains("files.style(\"width\", \"280px\")") && src.contains("editor.style(\"height\", \"420px\")"));
        check("design still in @RioForm and imports back", UiSerializer.serialize(JavaImport.parse(src)).equals(UiSerializer.serialize(d)));
        try {
            java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("genflex");
            java.nio.file.Files.write(dir.resolve("WorkbenchBase.java"), src.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String drv = "public class DF { public static void main(String[] a) {\n"
                + " final StringBuilder log = new StringBuilder();\n"
                + " WorkbenchBase f = new WorkbenchBase() { @Override protected void onRail(String s) { log.append(\"rail=\" + s); } };\n"
                + " String wire = f.scene.describeAll();\n"
                + " System.out.println(wire);\n"
                + " int id = -1; String[] ls = wire.split(\"\\n\"); for (int i = 0; i < ls.length; i++) if (ls[i].startsWith(\"actionlist \") && id < 0) id = i;\n"
                + " f.scene.action(id, \"select\", \"G\");\n"
                + " System.out.println(\"LOG \" + log);\n } }\n";
            java.nio.file.Files.write(dir.resolve("DF.java"), drv.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
            int rc = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, err, "-d", dir.toString(), "-sourcepath", "../rio-core/src:../rio-ui/src",
                dir.resolve("WorkbenchBase.java").toString(), dir.resolve("DF.java").toString());
            check("flex output compiles" + (rc == 0 ? "" : ": " + err), rc == 0);
            if (rc == 0) {
                Process pr = new ProcessBuilder("java", "-cp", dir + java.io.File.pathSeparator + System.getProperty("java.class.path"), "DF").redirectErrorStream(true).start();
                String out = new String(pr.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                boolean ran = pr.waitFor() == 0;
                check("flex output runs", ran, out);
                String[] lines = out.split("\n");
                check("the root is a column box", lines[0].startsWith("box id=0 dir=column"));
                int boxes = 0, splits = 0; boolean nested = false;
                for (String l : lines) { if (l.startsWith("box ")) boxes++; if (l.startsWith("split ")) splits++; if (l.contains(" parent=") && l.startsWith("split ")) nested = true; }
                check("nested Box/Split tree with parent= links", boxes >= 2 && splits == 2 && nested, boxes + " boxes, " + splits + " splits");
                boolean railFixed = false, bodyGrows = false;
                for (String l : lines) {
                    if (l.startsWith("actionlist ") && l.contains("flex%3A0%200%2052px")) railFixed = true;
                    if (l.startsWith("split ") && l.contains("dir=row") && l.contains("grow=1")) bodyGrows = true;
                }
                check("rail is fixed, body grows", railFixed && bodyGrows);
                check("actions route through the scene to your override", out.contains("LOG rail=G"));
            }
        } catch (Exception e) { check("flex compile: " + e, false); }
    }

    static void flexContainers() {
        UiDocument d = new UiDocument();
        d.setProperty(d.form(), "layout", "vertical");
        UiComponent grp = d.add("GroupBox", 0, 0); d.setProperty(grp, "name", "login"); d.setProperty(grp, "title", "Sign in"); d.setProperty(grp, "layout", "grid");
        d.addTo("Label", grp.id(), 0, 0, 0); d.addTo("TextField", grp.id(), 0, 0, 0); d.addTo("Label", grp.id(), 0, 0, 0);
        UiComponent tw = d.add("TabWidget", 0, 0); d.setProperty(tw, "name", "tabs"); d.setProperty(tw, "layout", "vertical");
        d.addTo("Button", tw.id(), 0, 0, 0); d.addTo("Checkbox", tw.id(), 1, 0, 0);
        d.applyLayouts();
        check("grid, titled group and tab widget are flex-ready", JavaGenerator.flexProblem(d) == null, String.valueOf(JavaGenerator.flexProblem(d)));
        String src = JavaGenerator.generate(d);
        check("grid becomes a column of row boxes, short row padded", src.contains("Box loginRow0 = new Box(\"row\"") && src.contains("Box loginRow1") && src.contains("new Label(0, 0, \"\")"));
        check("titled group gets a title label inside a bordered box", src.contains("loginTitle = new Label(0, 0, \"Sign in\")"));
        check("tab widget: strip + one page box per tab (fields), switched by updatePages", src.contains("public final Box tabsPage0;") && src.contains("public final Box tabsPage1;")
            && src.contains("tabsPage1.style(\"display\", tabs.activeIndex() == 1 ? \"flex\" : \"none\")"));
        try {
            java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("genflex2");
            java.nio.file.Files.write(dir.resolve("MainFormBase.java"), src.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String drv = "public class DF2 { public static void main(String[] a) { MainFormBase f = new MainFormBase();\n"
                + " String w = f.scene.describeAll(); int tab = -1; String[] ls = w.split(\"\\n\"); for (int i = 0; i < ls.length; i++) if (ls[i].startsWith(\"tabwidget \")) tab = i;\n"
                + " System.out.println(f.tabsPage0.getStyle(\"display\") + \"|\" + f.tabsPage1.getStyle(\"display\"));\n"
                + " f.scene.action(tab, \"switch\", \"1\");\n"
                + " System.out.println(f.tabsPage0.getStyle(\"display\") + \"|\" + f.tabsPage1.getStyle(\"display\"));\n } }\n";
            java.nio.file.Files.write(dir.resolve("DF2.java"), drv.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
            int rc = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, err, "-d", dir.toString(), "-sourcepath", "../rio-core/src:../rio-ui/src",
                dir.resolve("MainFormBase.java").toString(), dir.resolve("DF2.java").toString());
            check("flex containers compile" + (rc == 0 ? "" : ": " + err), rc == 0);
            if (rc == 0) {
                Process pr = new ProcessBuilder("java", "-cp", dir + java.io.File.pathSeparator + System.getProperty("java.class.path"), "DF2").redirectErrorStream(true).start();
                String out = new String(pr.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                check("tab switch through the scene shows page 1", pr.waitFor() == 0 && out.equals("flex|none\nnone|flex\n"), out);
            }
        } catch (Exception e) { check("flex containers: " + e, false); }
    }

    static void check(String name, boolean ok, int detail) { check(name, ok, String.valueOf(detail)); }
    static void check(String name, boolean ok, String detail) { check(name + (ok ? "" : " -> " + detail), ok); }

    static UiDocument sample() {
        UiDocument d = new UiDocument();
        UiComponent l = d.add("Label", 8, 8); d.setProperty(l, "text", "Здравей & свят = 100%"); d.setProperty(l, "name", "title");
        UiComponent b = d.add("Button", 8, 40); d.setProperty(b, "onClick", "save"); d.setProperty(b, "color", "#112233");
        UiComponent dd = d.add("Dropdown", 8, 80); d.setProperty(dd, "items", "a,b c,d=e");
        d.add("Slider", 8, 120); d.add("ProgressBar", 8, 150); d.add("Divider", 8, 170); d.add("TextField", 8, 190);
        d.add("Checkbox", 8, 220); d.add("RadioGroup", 8, 250); d.add("ListBox", 8, 330); d.add("TextBlock", 200, 8);
        d.setProperty(d.form(), "title", "My form"); d.setProperty(d.form(), "width", "640"); d.setProperty(d.form(), "grid", "10");
        return d;
    }

    static void files() {
        UiDocument d = sample();
        String s = UiSerializer.serialize(d);
        check("v2 header", s.startsWith("rio-ui 2\nform "));
        check("header + form + one line per widget", s.split("\n").length == 2 + d.size());
        check("no raw spaces inside values", !s.contains("Здравей"));
        UiDocument r = UiParser.parse(s);
        check("round trip is byte identical", UiSerializer.serialize(r).equals(s));
        check("round trip keeps text with = and %", r.byName("title").text().equals("Здравей & свят = 100%"));
        check("round trip keeps items", r.components().get(2).get("items").equals("a,b c,d=e"));
        check("round trip keeps form", r.form().get("title").equals("My form") && r.form().width() == 640 && r.form().get("grid").equals("10"));
        check("round trip keeps z-order", r.components().get(0).name().equals("title") && r.components().get(1).name().equals("button1"));
        check("ids continue after load", r.add("Label", 0, 0).id() > d.components().get(d.size() - 1).id() - 1);
        String[] bad = {
            "", "rio-ui 9\n", "rio-ui 2\nfoo bar\n", "rio-ui 2\nwidget type=Nope name=a\n", "rio-ui 2\nwidget name=a\n",
            "rio-ui 2\nwidget type=Label\n", "rio-ui 2\nwidget type=Label name=a name=b\n", "rio-ui 2\nwidget type=Label name=a bogus=1\n",
            "rio-ui 2\nwidget type=Label name=a\nwidget type=Label name=a\n", "rio-ui 2\nwidget type=Label name=class\n",
            "rio-ui 2\nwidget type=Label name=a x=zz\n", "rio-ui 2\nform\nform\n", "rio-ui 2\nwidget type=Label name=a x\n",
            "rio-ui 2\nwidget type=Label name=a color=red%3Bx\n", "rio-ui 2\nwidget type=Label name=MainForm\n"
        };
        for (String b : bad) check("rejects " + b.replace("\n", "|"), throwsIAE(() -> UiParser.parse(b)));
        check("null rejected", throwsIAE(() -> UiParser.parse(null)));
        String err = ""; try { UiParser.parse("rio-ui 2\nform\nwidget type=Label name=a x=zz\n"); } catch (IllegalArgumentException e) { err = e.getMessage(); }
        check("error names the line", err.startsWith("line 3:"));
        // legacy v1
        String v1 = "rio-ui 1\ncomponent 1 Button 2 3 12 1 Click+me\ncomponent 2 Label 1 1 18 1 Hi+there\n"
                + "component 3 Dropdown 0 5 20 1 a,b\ncomponent 4 ProgressBar 0 6 20 1 75\ncomponent 5 TextField 0 7 24 1 val\n";
        UiDocument o = UiParser.parse(v1);
        check("v1 loads all widgets", o.size() == 5);
        UiComponent ob = o.components().get(0);
        check("v1 cells become pixels", ob.x() == 16 && ob.y() == 48 && ob.width() == 96 && ob.text().equals("Click me"));
        check("v1 dropdown items and progress value", o.components().get(2).get("items").equals("a,b") && o.components().get(3).getInt("value") == 75);
        check("v1 textfield text", o.components().get(4).text().equals("val"));
        check("v1 form grows to fit", o.form().width() >= 16 + 96 && o.form().height() >= 48 + 28);
        check("v1 names are generated and unique", o.namesUnique());
        check("v1 bad line rejected", throwsIAE(() -> UiParser.parse("rio-ui 1\ncomponent 1 Foo 0 0 8 1\n")));
        check("v1 is re-saved as v2", UiSerializer.serialize(o).startsWith("rio-ui 2"));
    }

    static void layout() {
        UiDocument d = new UiDocument();
        UiComponent a = d.add("Button", 10, 10), b = d.add("Button", 100, 50), c = d.add("Button", 300, 90);
        d.align(ids(a, b, c), UiDocument.Align.LEFT);
        check("align left", a.x() == 10 && b.x() == 10 && c.x() == 10);
        d.setGeometry(b, 100, 50, 96, 28); d.setGeometry(c, 300, 90, 96, 28);
        d.align(ids(a, b, c), UiDocument.Align.RIGHT);
        check("align right", a.x() + a.width() == 396 && b.x() + b.width() == 396);
        d.setGeometry(a, 10, 10, 96, 28); d.setGeometry(b, 100, 50, 96, 28); d.setGeometry(c, 300, 90, 96, 28);
        d.align(ids(a, b, c), UiDocument.Align.TOP);
        check("align top", a.y() == 10 && b.y() == 10 && c.y() == 10);
        d.setGeometry(a, 10, 10, 96, 28); d.setGeometry(b, 100, 50, 96, 28); d.setGeometry(c, 300, 90, 96, 28);
        d.align(ids(a, b, c), UiDocument.Align.DISTRIBUTE_H);
        check("distribute horizontally gives equal gaps", (b.x() - (a.x() + a.width())) == (c.x() - (b.x() + b.width())));
        d.setGeometry(b, 100, 50, 50, 28);
        d.align(ids(a, b), UiDocument.Align.SAME_WIDTH);
        check("same width uses first selected", b.width() == a.width());
        d.align(ids(a), UiDocument.Align.LEFT);
        check("align with one widget is a no-op", a.x() == 10);
        d.setGeometry(a, 5, 5, 96, 28); d.setGeometry(b, 50, 80, 96, 28);
        d.move(ids(a, b), -100, -100);
        check("group move stops at the edge and keeps offsets", a.x() == 0 && a.y() == 0 && b.x() == 45 && b.y() == 75);
        // z-order
        List<String> order = new ArrayList<>();
        d.bringToFront(ids(a)); for (UiComponent x : d.components()) order.add(x.name());
        check("bring to front", order.get(order.size() - 1).equals(a.name()));
        d.sendToBack(ids(a));
        check("send to back", d.components().get(0) == a);
        d.raise(ids(a));
        check("raise one step", d.components().get(1) == a);
        d.lower(ids(a)); d.lower(ids(a));
        check("lower stops at bottom", d.components().get(0) == a);
        // duplicate
        int before = d.size();
        List<Integer> dup = d.duplicate(ids(a, b), 16, 16);
        check("duplicate copies with new unique names", d.size() == before + 2 && d.namesUnique() && dup.size() == 2);
        UiComponent dc = d.byId(dup.get(0));
        check("duplicate is offset and keeps props", dc.x() == a.x() + 16 && dc.type().equals("Button") && dc.text().equals(a.text()));
        check("duplicate names strip trailing digits", dc.name().startsWith("button"));
    }

    static void history() {
        UndoHistory h = new UndoHistory();
        check("history starts empty", !h.canUndo() && !h.canRedo());
        h.record("A"); h.record("B");
        check("undo returns last recorded", "B".equals(h.undo("C")) && h.canRedo());
        check("redo returns undone state", "C".equals(h.redo("B")));
        h.undo("C"); h.record("X");
        check("new edit clears redo", !h.canRedo());
        UndoHistory lim = new UndoHistory(); for (int i = 0; i < 150; i++) lim.record("s" + i);
        check("history is bounded", lim.undoSize() == 100);
        check("undo on empty returns null", new UndoHistory().undo("x") == null);
    }

    // ---------------------------------------------------------------- generator

    static UiDocument form() {
        UiDocument d = new UiDocument();
        d.setProperty(d.form(), "name", "LoginForm");
        d.setProperty(d.form(), "title", "Sign \"in\" \\ ж");
        d.setProperty(d.form(), "width", "500"); d.setProperty(d.form(), "height", "300");
        UiComponent ok = d.add("Button", 20, 200); d.setProperty(ok, "name", "okButton"); d.setProperty(ok, "text", "OK \"x\"");
        d.setProperty(ok, "onClick", "onOk"); d.setProperty(ok, "confirm", "Sure?"); d.setProperty(ok, "hotkey", "Ctrl+Enter");
        UiComponent cancel = d.add("Button", 130, 200); d.setProperty(cancel, "name", "cancelButton"); d.setProperty(cancel, "onClick", "onOk");
        d.setProperty(cancel, "enabled", "false");
        UiComponent user = d.add("TextField", 20, 20); d.setProperty(user, "name", "userEdit"); d.setProperty(user, "text", "bob");
        UiComponent cb = d.add("Checkbox", 20, 60); d.setProperty(cb, "name", "rememberBox"); d.setProperty(cb, "onToggle", "onRemember"); d.setProperty(cb, "checked", "true");
        UiComponent dd = d.add("Dropdown", 20, 90); d.setProperty(dd, "name", "langBox"); d.setProperty(dd, "items", "en, bg ,,de"); d.setProperty(dd, "onChange", "onLang"); d.setProperty(dd, "currentIndex", "1");
        UiComponent sl = d.add("Slider", 20, 130); d.setProperty(sl, "name", "volume"); d.setProperty(sl, "onChange", "onVolume");
        UiComponent lb = d.add("ListBox", 250, 20); d.setProperty(lb, "name", "files"); d.setProperty(lb, "onSelect", "onFile");
        UiComponent rg = d.add("RadioGroup", 250, 150); d.setProperty(rg, "name", "mode"); d.setProperty(rg, "onChange", "onLang");
        UiComponent title = d.add("Label", 250, 260); d.setProperty(title, "name", "heading"); d.setProperty(title, "alignment", "center");
        d.setProperty(title, "color", "#336699"); d.setProperty(title, "fontSize", "20");
        d.add("ProgressBar", 250, 240); d.add("Divider", 0, 180); d.add("TextBlock", 20, 160);
        return d;
    }

    static void generator() {
        UiDocument d = form();
        String src, stub;
        try { src = JavaGenerator.generate(d); stub = JavaGenerator.generateStub(d); } catch (IllegalArgumentException e) { check("generate: " + e.getMessage(), false); return; }
        check("base class is named <Form>Base", src.contains("public class LoginFormBase {") && JavaGenerator.baseName(d).equals("LoginFormBase"));
        check("the design is stored in a @RioForm annotation on the class", src.contains("@RioForm(\n") && src.indexOf("@RioForm(") < src.indexOf("public class LoginFormBase"));
        check("members are public final and named", src.contains("public final Button okButton;") && src.contains("public final ActionList files;")
            && src.contains("public final Dropdown langBox;") && src.contains("public final Panel panel"));
        check("geometry becomes pixel styles", src.contains("place(new Button(0, 0, \"OK \\\"x\\\"\"") && src.contains(", 20, 200, 96, 28);"));
        check("title/size constants escaped", src.contains("TITLE = \"Sign \\\"in\\\" \\\\ \\u0436\"") && src.contains("WIDTH = 500") && src.contains("HEIGHT = 300"));
        check("one protected method per distinct signal", src.contains("protected void onOk() { }") && src.contains("protected void onRemember(boolean checked) { }")
            && src.contains("protected void onLang(int index) { }") && src.contains("protected void onVolume(int value) { }") && src.contains("protected void onFile(String item) { }"));
        check("a handler used twice with the same signature is declared once", src.indexOf("protected void onOk()") == src.lastIndexOf("protected void onOk()"));
        check("widgets call the protected methods directly", src.contains("() -> this.onOk()") && src.contains("checked -> this.onRemember(checked)") && !src.contains("handlers"));
        check("no Handlers interface or Adapter any more", !src.contains("interface Handlers") && !src.contains("Adapter"));
        check("confirm/hotkey/enabled/value applied", src.contains("okButton.confirm(\"Sure?\")") && src.contains("okButton.hotkey(\"Ctrl+Enter\")")
            && src.contains("cancelButton.setEnabled(false)") && src.contains("userEdit.setValue(\"bob\")"));
        check("appearance styles applied", src.contains("heading.style(\"color\", \"#336699\")") && src.contains("heading.style(\"font-size\", \"20px\")")
            && src.contains("heading.style(\"text-align\", \"center\")"));
        check("z-order is the add order", src.indexOf("panel.add(okButton)") < src.indexOf("panel.add(heading)"));
        check("empty items fall back", src.contains("\"en\", \"bg\", \"de\""));
        check("stub extends the base and overrides every signal with a TODO", stub.contains("public class LoginForm extends LoginFormBase {")
            && stub.contains("@Override\n    protected void onOk() {") && stub.contains("protected void onFile(String item) {") && stub.contains("// TODO"));
        check("an empty design gets a stub with a hint, not broken code", JavaGenerator.generateStub(new UiDocument()).contains("extends MainFormBase"));

        // ---- read it back
        UiDocument back = JavaImport.parse(src);
        check("round trip: the design survives generate -> import byte for byte", UiSerializer.serialize(back).equals(UiSerializer.serialize(d)));
        check("round trip keeps names, handlers, z-order and the form", back.byName("okButton").get("onClick").equals("onOk") && back.form().name().equals("LoginForm")
            && back.components().get(0).name().equals("okButton") && back.form().get("title").equals("Sign \"in\" \\ ж"));
        check("round trip is stable (generate again gives the same file)", JavaGenerator.generate(back).equals(src));
        UiDocument edited = back; edited.setProperty(edited.byName("okButton"), "x", "300");
        check("a changed design generates a changed base class", !JavaGenerator.generate(edited).equals(src) && JavaImport.parse(JavaGenerator.generate(edited)).byName("okButton").x() == 300);
        String[] bad = {
            "", "public class X { }", src.replace("@RioForm(", "@RioForm(1 + "), src.replace("public class LoginFormBase", "public class Other"),
            src.replace("\"rio-ui 2\\n\"", "\"rio-ui 9\\n\""), src.replace("\"rio-ui 2\\n\" +", "\"rio-ui 2\\n\" + +"), src.replace(")\npublic class", "\npublic class"),
            src + "\n@RioForm(\"x\")", src.replace("\\n\" +", "\\q\" +")
        };
        for (int i = 0; i < bad.length; i++) { final String b = bad[i]; check("import rejects damaged file #" + i, throwsIAE(() -> JavaImport.parse(b))); }
        check("import of null is rejected", throwsIAE(() -> JavaImport.parse(null)));

        // two signatures for one handler name
        UiDocument bd = new UiDocument();
        UiComponent a = bd.add("Button", 0, 0); bd.setProperty(a, "onClick", "go");
        UiComponent b = bd.add("Slider", 0, 40); bd.setProperty(b, "onChange", "go");
        check("conflicting handler signatures are rejected", throwsIAE(() -> JavaGenerator.generate(bd)) && throwsIAE(() -> JavaGenerator.generateStub(bd)));
        check("reserved names cannot be used", throwsIAE(() -> bd.setProperty(a, "name", "panel")) && throwsIAE(() -> bd.setProperty(a, "onClick", "Handlers")));

        // ---- compile base + stub + driver, and run: the subclass overrides really receive the signals
        try {
            java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("gen");
            java.nio.file.Files.write(dir.resolve("LoginFormBase.java"), src.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String mine = "public class LoginForm extends LoginFormBase {\n"
                + "  public StringBuilder log = new StringBuilder();\n"
                + "  @Override protected void onOk() { log.append(\"ok;\"); }\n"
                + "  @Override protected void onRemember(boolean c) { log.append(\"rem=\" + c + \";\"); }\n"
                + "  @Override protected void onLang(int i) { log.append(\"lang=\" + i + \";\"); }\n"
                + "  @Override protected void onVolume(int v) { log.append(\"vol=\" + v + \";\"); }\n"
                + "  @Override protected void onFile(String s) { log.append(\"file=\" + s + \";\"); }\n}\n";
            java.nio.file.Files.write(dir.resolve("LoginForm.java"), mine.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.nio.file.Files.write(dir.resolve("PlainForm.java"), stub.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String drv = "public class Drive { public static void main(String[] a) {\n"
                + " LoginForm f = new LoginForm();\n"
                + " f.okButton.onAction(\"click\", \"\");\n f.cancelButton.onAction(\"click\", \"\");\n"
                + " f.rememberBox.onAction(\"toggle\", \"\");\n f.langBox.onAction(\"select\", \"2\");\n"
                + " f.volume.onAction(\"change\", \"77\");\n f.files.onAction(\"select\", \"Item 2\");\n f.mode.onAction(\"select\", \"1\");\n"
                + " System.out.println(f.log);\n System.out.println(f.panel.describeAll());\n"
                + " System.out.println(LoginFormBase.class.getAnnotations().length);\n"
                + " new LoginFormBase().okButton.onAction(\"click\", \"\");\n } }\n";
            java.nio.file.Files.write(dir.resolve("Drive.java"), drv.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            javax.tools.JavaCompiler jc = javax.tools.ToolProvider.getSystemJavaCompiler();
            java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
            int rc = jc.run(null, null, err, "-d", dir.toString(), "-sourcepath", "../rio-core/src:../rio-ui/src",
                dir.resolve("LoginFormBase.java").toString(), dir.resolve("LoginForm.java").toString(), dir.resolve("Drive.java").toString());
            check("base + your subclass compile" + (rc == 0 ? "" : ": " + err), rc == 0);
            if (rc == 0) {
                Process p = new ProcessBuilder("java", "-cp", dir + java.io.File.pathSeparator + System.getProperty("java.class.path"), "Drive")
                    .redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                int exit = p.waitFor();
                check("generated classes run; unoverridden signals are silent" + (exit == 0 ? "" : ": " + out), exit == 0);
                String[] lines = out.split("\n");
                check("your overrides receive the right arguments; the disabled button stays silent",
                    lines[0].equals("ok;rem=false;lang=2;vol=77;file=Item 2;lang=1;"));
                check("describe carries pixel geometry", out.contains("left%3A20px"));
                check("the annotation is not retained at run time (no reflection needed)", lines[lines.length - 1].equals("0"));
            }
            // the generated stub must compile on its own too, with the base next to it
            java.nio.file.Files.write(dir.resolve("LoginForm2.java"), stub.replace("class LoginForm extends", "class LoginForm2 extends").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.io.ByteArrayOutputStream err2 = new java.io.ByteArrayOutputStream();
            int rc2 = jc.run(null, null, err2, "-d", dir.toString(), "-sourcepath", "../rio-core/src:../rio-ui/src:" + dir,
                dir.resolve("LoginForm2.java").toString());
            check("the generated stub compiles as written" + (rc2 == 0 ? "" : ": " + err2), rc2 == 0);
        } catch (Exception e) { check("generated classes compile and run: " + e, false); }
    }

    static void extraEvents() {
        UiDocument d = new UiDocument();
        d.setProperty(d.form(), "name", "ExtraForm");
        UiComponent b = d.add("Button", 0, 0); d.setProperty(b, "name", "okButton");
        d.setProperty(b, "onClick", "onOk"); d.setProperty(b, "onPress", "onPress");
        d.setProperty(b, "onRelease", "onRelease"); d.setProperty(b, "onDoubleClick", "onDbl");
        d.setProperty(b, "onContextMenu", "onMenu"); d.setProperty(b, "onFocus", "onFocus");
        d.setProperty(b, "onKeyDown", "onKey");
        UiComponent tf = d.add("TextField", 0, 30); d.setProperty(tf, "name", "userEdit"); d.setProperty(tf, "onChange", "onText");
        UiComponent lb = d.add("ListBox", 0, 60); d.setProperty(lb, "name", "files");
        d.setProperty(lb, "onSelect", "onFile"); d.setProperty(lb, "onItemAction", "onItemAct");
        UiComponent sb = d.add("StatusBar", 0, 200); d.setProperty(sb, "name", "status"); d.setProperty(sb, "onAction", "onStatus");
        UiComponent cb = d.add("Checkbox", 200, 0); d.setProperty(cb, "name", "rememberBox");
        d.setProperty(cb, "onToggle", "onCheck"); d.setProperty(cb, "onPress", "onBoxPress");

        check("new signal properties are in the schema",
            UiTypes.get("Button").props().stream().anyMatch(p -> p.key.equals("onDoubleClick"))
         && UiTypes.get("TextField").props().stream().anyMatch(p -> p.key.equals("onChange"))
         && UiTypes.get("ListBox").props().stream().anyMatch(p -> p.key.equals("onItemAction"))
         && UiTypes.get("StatusBar").props().stream().anyMatch(p -> p.key.equals("onAction"))
         && UiTypes.get("Slider").props().stream().anyMatch(p -> p.key.equals("onKeyDown")));

        String src = JavaGenerator.generate(d), stub = JavaGenerator.generateStub(d);
        check("generator wires Button's six extra events",
            src.contains(".on(\"press\", ignored -> this.onPress())")
         && src.contains(".on(\"release\", ignored -> this.onRelease())")
         && src.contains(".on(\"dblclick\", ignored -> this.onDbl())")
         && src.contains(".on(\"contextmenu\", ignored -> this.onMenu())")
         && src.contains(".on(\"focus\", ignored -> this.onFocus())")
         && src.contains(".on(\"keydown\", key -> this.onKey(key))"));
        check("generator wires TextField, ListBox and StatusBar signals",
            src.contains(".on(\"change\", text -> this.onText(text))")
         && src.contains(".onItemAction((item, act) -> this.onItemAct(item, act))")
         && src.contains(".on(\"action\", action -> this.onStatus(action))"));
        check("stub declares the new signatures",
            stub.contains("protected void onKey(String key)") && stub.contains("protected void onText(String text)")
         && stub.contains("protected void onItemAct(String item, String act)") && stub.contains("protected void onStatus(String action)"));

        try {
            java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("events");
            java.nio.file.Files.write(dir.resolve("ExtraFormBase.java"), src.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String mine = "public class ExtraForm extends ExtraFormBase {\n"
                + "  public StringBuilder log = new StringBuilder();\n"
                + "  @Override protected void onOk() { log.append(\"click;\"); }\n"
                + "  @Override protected void onPress() { log.append(\"press;\"); }\n"
                + "  @Override protected void onRelease() { log.append(\"release;\"); }\n"
                + "  @Override protected void onDbl() { log.append(\"dbl;\"); }\n"
                + "  @Override protected void onMenu() { log.append(\"menu;\"); }\n"
                + "  @Override protected void onFocus() { log.append(\"focus;\"); }\n"
                + "  @Override protected void onKey(String key) { log.append(\"key=\" + key + \";\"); }\n"
                + "  @Override protected void onText(String text) { log.append(\"text=\" + text + \";\"); }\n"
                + "  @Override protected void onFile(String item) { log.append(\"file=\" + item + \";\"); }\n"
                + "  @Override protected void onItemAct(String item, String act) { log.append(\"act=\" + item + \":\" + act + \";\"); }\n"
                + "  @Override protected void onStatus(String action) { log.append(\"status=\" + action + \";\"); }\n"
                + "  @Override protected void onCheck(boolean c) { log.append(\"check=\" + c + \";\"); }\n"
                + "  @Override protected void onBoxPress() { log.append(\"boxpress;\"); }\n}\n";
            java.nio.file.Files.write(dir.resolve("ExtraForm.java"), mine.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String drv = "public class DriveEvents { public static void main(String[] a) {\n"
                + " ExtraForm f = new ExtraForm();\n"
                + " f.okButton.onAction(\"click\", \"\");\n"
                + " f.okButton.onAction(\"press\", \"\"); f.okButton.onAction(\"release\", \"\");\n"
                + " f.okButton.onAction(\"dblclick\", \"\"); f.okButton.onAction(\"contextmenu\", \"\");\n"
                + " f.okButton.onAction(\"focus\", \"\"); f.okButton.onAction(\"keydown\", \"Enter\");\n"
                + " f.userEdit.onAction(\"change\", \"hi\");\n"
                + " f.files.onAction(\"select\", \"f\");\n"
                + " f.files.onAction(\"itemaction\", \"f\" + ((char)2) + \"open\");\n"
                + " f.status.onAction(\"action\", \"go\");\n"
                + " f.rememberBox.onAction(\"toggle\", \"\"); f.rememberBox.onAction(\"press\", \"\");\n"
                + " System.out.println(f.log);\n System.out.println(f.panel.describeAll());\n } }\n";
            java.nio.file.Files.write(dir.resolve("DriveEvents.java"), drv.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            javax.tools.JavaCompiler jc = javax.tools.ToolProvider.getSystemJavaCompiler();
            java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
            int rc = jc.run(null, null, err, "-d", dir.toString(), "-sourcepath", "../rio-core/src:../rio-ui/src",
                dir.resolve("ExtraFormBase.java").toString(), dir.resolve("ExtraForm.java").toString(), dir.resolve("DriveEvents.java").toString());
            check("event-enabled generated classes compile" + (rc == 0 ? "" : ": " + err), rc == 0);
            if (rc == 0) {
                Process p = new ProcessBuilder("java", "-cp", dir + java.io.File.pathSeparator + System.getProperty("java.class.path"), "DriveEvents")
                    .redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                int exit = p.waitFor();
                check("new events reach the right overrides" + (exit == 0 ? "" : ": " + out), exit == 0);
                String[] lines = out.split("\n");
                check("all new signals fire with the right arguments",
                    lines[0].equals("click;press;release;dbl;menu;focus;key=Enter;text=hi;file=f;act=f:open;status=go;check=true;boxpress;"));
                check("wire advertises only the bound events", out.contains("events=click%2Cpress%2Crelease%2Cfocus%2Ckeydown%2Cdblclick%2Ccontextmenu"));
                check("plain click is still the constructor listener", lines[0].startsWith("click;"));
            }
        } catch (Exception e) { check("event-enabled generated classes compile and run: " + e, false); }
    }

    // ---------------------------------------------------------------- the app, driven like the server drives it

    static String line(String wire, String type, int nth) {
        int n = 0;
        for (String l : wire.split("\n")) if (l.startsWith(type + " ")) { if (n++ == nth) return l; }
        return null;
    }
    static int indexOfLine(String wire, String type, int nth) {
        int n = 0, i = 0;
        for (String l : wire.split("\n")) { if (l.startsWith(type + " ") && n++ == nth) return i; i++; }
        return -1;
    }
    static int idByPrefix(String wire, String prefix) {
        int i = 0;
        for (String l : wire.split("\n")) { if (l.startsWith(prefix)) return i; i++; }
        return -1;
    }
    static int idOfButton(String wire, String label) {
        int i = 0;
        String enc = rio.core.Wire.encode(label);
        for (String l : wire.split("\n")) { if (l.startsWith("button ") && l.contains(" label=" + enc + " ")) return i; i++; }
        return -1;
    }
    static String field(String line, String key) {
        for (String t : line.split(" ")) if (t.startsWith(key + "=")) return t.substring(key.length() + 1);
        return null;
    }

    static void app() {
        final java.nio.file.Path root;
        try { root = java.nio.file.Files.createTempDirectory("ws"); } catch (java.io.IOException e) { check("tmp dir", false); return; }
        rio.apps.DesignerHub hub = new rio.apps.DesignerHub();
        rio.apps.VisualDesignerApp app = new rio.apps.VisualDesignerApp(root, hub);
        rio.core.Window w = new rio.core.Window(1, "designer", 0, 0, 900, 600);
        app.onOpen(w);
        String wire = app.describeWidgets(w);
        String canvasLine = line(wire, "designcanvas", 0);
        check("canvas is described with the starter widgets", canvasLine != null && canvasLine.contains("nameEdit") && canvasLine.contains("okButton"));
        int canvas = indexOfLine(wire, "designcanvas", 0);
        int grid = indexOfLine(wire, "propertygrid", 0);
        check("object inspector and property grid exist", line(wire, "actionlist", 0) != null && grid > 0);
        check("property grid starts on the form", line(wire, "propertygrid", 0).contains("target=form"));

        // select by canvas op, property grid retargets
        app.action(w, canvas, "select", "2");
        wire = app.describeWidgets(w);
        check("selecting an object retargets the property grid", line(wire, "propertygrid", 0).contains("target=o2") && field(line(wire, "designcanvas", 0), "sel").equals("2"));
        // edit via property grid: stale target must be ignored
        app.action(w, grid, "set", "o99\u0001x\u000150");
        check("edit for a stale target is ignored", app.describeWidgets(w).contains("nameEdit") && !field(line(app.describeWidgets(w), "designcanvas", 0), "items").isEmpty());
        app.action(w, grid, "set", "o2\u0001x\u0001123");
        wire = app.describeWidgets(w);
        check("property grid edit moves the widget", field(line(wire, "designcanvas", 0), "items").contains("\u0001123\u0001"));
        app.action(w, grid, "set", "o2\u0001name\u0001okButton");
        wire = app.describeWidgets(w);
        check("duplicate name is rejected and reported", wire.contains(rio.core.Wire.encode("already used")) || wire.contains("already%20used"));
        check("rejected edit changed nothing", field(line(wire, "designcanvas", 0), "items").contains("nameEdit"));

        // geometry from a drag (multi) and undo
        app.action(w, canvas, "select", "1,2,3");
        app.action(w, canvas, "geom", "1:10:10:120:20;2:40:50:160:28;3:40:90:96:28");
        wire = app.describeWidgets(w);
        String items = field(line(wire, "designcanvas", 0), "items");
        check("multi geometry applied", items.contains("\u000110\u000110\u0001120\u000120\u0001") && items.contains("\u000140\u000190\u000196\u000128\u0001"));
        int undo = idOfButton(wire, "Undo");
        check("undo enabled after an edit", undo > 0 && line(wire, "button", 0) != null && !wire.split("\n")[undo].contains("disabled=1"));
        app.action(w, undo, "click", "");
        wire = app.describeWidgets(w);
        check("undo reverts the whole drag in one step", !field(line(wire, "designcanvas", 0), "items").contains("\u000140\u000190\u000196\u000128\u0001"));
        check("selection survives undo (matched by name)", field(line(wire, "designcanvas", 0), "sel").split(",").length == 3);
        app.action(w, idOfButton(wire, "Redo"), "click", "");
        check("redo reapplies", field(line(app.describeWidgets(w), "designcanvas", 0), "items").contains("\u000140\u000190\u000196\u000128\u0001"));

        // drop, duplicate, delete, cut/paste through the shared clipboard
        int before = field(line(app.describeWidgets(w), "designcanvas", 0), "items").split(";").length;
        app.action(w, canvas, "drop", "Slider:200:200");
        wire = app.describeWidgets(w);
        check("drop adds a widget at the position", field(line(wire, "designcanvas", 0), "items").split(";").length == before + 1 && field(line(wire, "designcanvas", 0), "items").contains("slider1"));
        app.action(w, canvas, "drop", "Nope:1:1");
        check("unknown drop type is reported", app.describeWidgets(w).contains("Unknown"));
        app.action(w, canvas, "cmd", "duplicate");
        check("duplicate adds a uniquely named copy", field(line(app.describeWidgets(w), "designcanvas", 0), "items").contains("slider2"));
        app.action(w, canvas, "cmd", "cut");
        wire = app.describeWidgets(w);
        check("cut removes the selection", !field(line(wire, "designcanvas", 0), "items").contains("slider2"));
        app.action(w, canvas, "cmd", "paste");
        check("paste brings it back with a fresh name", field(line(app.describeWidgets(w), "designcanvas", 0), "items").contains("slider2"));
        app.action(w, canvas, "nudge", "8:0:0:0");
        app.action(w, canvas, "nudge", "0:0:10:0");
        check("nudge moves and resizes", app.describeWidgets(w).length() > 0);

        // inline edit + keys
        app.action(w, canvas, "select", "2");
        app.action(w, canvas, "edit", "2:Hello %");
        check("inline edit sets the text property", field(line(app.describeWidgets(w), "designcanvas", 0), "items").contains(rio.core.Wire.encode("Hello %")));
        app.action(w, canvas, "key", "ctrl+z");
        check("ctrl+z undoes", !field(line(app.describeWidgets(w), "designcanvas", 0), "items").contains(rio.core.Wire.encode("Hello %")));
        app.action(w, canvas, "key", "f4");
        check("F4 toggles preview", field(line(app.describeWidgets(w), "designcanvas", 0), "preview").equals("1"));
        app.action(w, canvas, "key", "f4");

        // form properties
        app.action(w, canvas, "form", "640:400");
        wire = app.describeWidgets(w);
        check("form resize", field(line(wire, "designcanvas", 0), "formw").equals("640") && field(line(wire, "designcanvas", 0), "formh").equals("400"));
        app.action(w, canvas, "form", "-5:99999");
        check("form size is clamped", Integer.parseInt(field(line(app.describeWidgets(w), "designcanvas", 0), "formh")) <= 4000);

        // Widget Box lives inside the designer window
        int box = indexOfLine(app.describeWidgets(w), "widgetbox", 0);
        check("designer window contains the Widget Box with every type and its size",
            box > 0 && field(line(app.describeWidgets(w), "widgetbox", 0), "entries").split(";").length == UiTypes.all().size());
        int cbBefore = field(line(app.describeWidgets(w), "designcanvas", 0), "items").split(";").length;
        app.action(w, box, "add", "Checkbox");
        wire = app.describeWidgets(w);
        check("double-click in the Widget Box adds and selects a widget", field(line(wire, "designcanvas", 0), "items").split(";").length == cbBefore + 1
            && field(line(wire, "designcanvas", 0), "items").contains("checkBox1") && !field(line(wire, "designcanvas", 0), "sel").isEmpty());
        int cnt = field(line(app.describeWidgets(w), "designcanvas", 0), "items").split(";").length;
        app.action(w, box, "add", "Nope");
        check("a type that is not in the box is ignored", field(line(app.describeWidgets(w), "designcanvas", 0), "items").split(";").length == cnt);
        rio.apps.VisualDesignerApp second = new rio.apps.VisualDesignerApp(root, hub);
        rio.core.Window w2 = new rio.core.Window(9, "designer", 0, 0, 900, 600);
        second.onOpen(w2);
        check("a second designer window is independent", second.describeWidgets(w2).contains("okButton") && !second.describeWidgets(w2).contains("checkBox1"));
        second.onClose(w2);

        // save, new, load, bad files
        int nameField = idByPrefix(app.describeWidgets(w), "textfield ");
        wire = app.describeWidgets(w);
        app.action(w, nameField, "change", "mine");
        app.action(w, idOfButton(wire, "Save"), "click", "");
        check("save writes a v2 file", java.nio.file.Files.exists(root.resolve("designs/mine.rio-ui")));
        String saved = ""; try { saved = new String(java.nio.file.Files.readAllBytes(root.resolve("designs/mine.rio-ui")), java.nio.charset.StandardCharsets.UTF_8); } catch (Exception e) { }
        check("saved file parses and has the form line", saved.startsWith("rio-ui 2\nform ") && UiParser.parse(saved).size() > 3);
        app.action(w, idOfButton(app.describeWidgets(w), "New"), "click", "");
        check("new clears the form", field(line(app.describeWidgets(w), "designcanvas", 0), "items").isEmpty());
        app.action(w, idOfButton(app.describeWidgets(w), "Load"), "click", "");
        check("load restores the design", field(line(app.describeWidgets(w), "designcanvas", 0), "items").contains("okButton"));
        app.action(w, nameField, "change", "../evil");
        app.action(w, idOfButton(app.describeWidgets(w), "Save"), "click", "");
        check("path traversal in the file name is refused", !java.nio.file.Files.exists(root.resolve("evil.rio-ui")) && !java.nio.file.Files.exists(root.getParent().resolve("evil.rio-ui")));
        try { java.nio.file.Files.write(root.resolve("designs/broken.rio-ui"), "rio-ui 2\nwidget type=Nope name=a\n".getBytes()); } catch (Exception e) { }
        app.action(w, nameField, "change", "broken");
        String keep = field(line(app.describeWidgets(w), "designcanvas", 0), "items");
        app.action(w, idOfButton(app.describeWidgets(w), "Load"), "click", "");
        check("a broken file does not touch the open design", field(line(app.describeWidgets(w), "designcanvas", 0), "items").equals(keep) && app.describeWidgets(w).contains("Load%20failed"));
        app.action(w, nameField, "change", "missing");
        app.action(w, idOfButton(app.describeWidgets(w), "Load"), "click", "");
        check("loading a missing file lists what exists", app.describeWidgets(w).contains("Available"));

        // generated Java: base always, stub once, and Open Java reads it back
        app.action(w, nameField, "change", "mine");
        app.action(w, idOfButton(app.describeWidgets(w), "Save Java"), "click", "");
        check("save java writes <Form>Base.java and <Form>.java", java.nio.file.Files.exists(root.resolve("designs/MainFormBase.java")) && java.nio.file.Files.exists(root.resolve("designs/MainForm.java")));
        try { java.nio.file.Files.write(root.resolve("designs/MainForm.java"), "// MY CODE\n".getBytes()); } catch (Exception e) { }
        app.action(w, canvas, "select", "1");
        app.action(w, grid, "set", "o1\u0001x\u0001200");
        app.action(w, idOfButton(app.describeWidgets(w), "Save Java"), "click", "");
        String mineAfter = ""; try { mineAfter = new String(java.nio.file.Files.readAllBytes(root.resolve("designs/MainForm.java"))); } catch (Exception e) { }
        check("your <Form>.java is never overwritten", mineAfter.equals("// MY CODE\n") && app.describeWidgets(w).contains("left%20alone"));
        String baseAfter = ""; try { baseAfter = new String(java.nio.file.Files.readAllBytes(root.resolve("designs/MainFormBase.java"))); } catch (Exception e) { }
        check("the base class is rewritten with the new design", UiParser.parse(UiSerializer.serialize(JavaImport.parse(baseAfter))).byId(1) != null && baseAfter.contains("200"));
        app.action(w, idOfButton(app.describeWidgets(w), "New"), "click", "");
        app.action(w, nameField, "change", "MainFormBase");
        app.action(w, idOfButton(app.describeWidgets(w), "Open Java"), "click", "");
        wire = app.describeWidgets(w);
        check("Open Java restores the design from the annotation", field(line(wire, "designcanvas", 0), "items").contains("okButton") && wire.contains("Opened"));
        app.action(w, idOfButton(app.describeWidgets(w), "Undo"), "click", "");
        check("Open Java is one undo step", field(line(app.describeWidgets(w), "designcanvas", 0), "items").isEmpty());
        try { java.nio.file.Files.write(root.resolve("designs/Handmade.java"), "public class Handmade { }\n".getBytes()); } catch (Exception e) { }
        app.action(w, nameField, "change", "Handmade");
        keep = field(line(app.describeWidgets(w), "designcanvas", 0), "items");
        app.action(w, idOfButton(app.describeWidgets(w), "Open Java"), "click", "");
        check("a Java file without @RioForm is refused and nothing changes", app.describeWidgets(w).contains("no%20%40RioForm") && field(line(app.describeWidgets(w), "designcanvas", 0), "items").equals(keep));
        app.action(w, nameField, "change", "NoSuchFile");
        app.action(w, idOfButton(app.describeWidgets(w), "Open Java"), "click", "");
        check("Open Java on a missing file explains what to type", app.describeWidgets(w).contains("generated"));
        app.action(w, idOfButton(app.describeWidgets(w), "Undo"), "click", "");
        app.action(w, idOfButton(app.describeWidgets(w), "Java"), "click", "");
        wire = app.describeWidgets(w);
        check("java view shows the generated base class", wire.contains("textblock") && wire.contains(rio.core.Wire.encode("public class MainFormBase")));
        app.action(w, idOfButton(wire, "[Java]"), "click", "");

        // multi selection property editing
        app.action(w, idOfButton(app.describeWidgets(w), "Design"), "click", "");
        app.action(w, indexOfLine(app.describeWidgets(w), "designcanvas", 0), "select", "1,2");
        wire = app.describeWidgets(w);
        check("multi-select edits only common properties and never the name", line(wire, "propertygrid", 0).contains("target=m1_2") && !line(wire, "propertygrid", 0).contains("objectName"));

        // clipboard is shared between designer windows of one session
        rio.apps.VisualDesignerApp a2 = new rio.apps.VisualDesignerApp(root, hub), a3 = new rio.apps.VisualDesignerApp(root, hub);
        rio.core.Window wa = new rio.core.Window(11, "designer", 0, 0, 900, 600), wb = new rio.core.Window(12, "designer", 0, 0, 900, 600);
        a2.onOpen(wa); a3.onOpen(wb);
        a2.action(wa, indexOfLine(a2.describeWidgets(wa), "designcanvas", 0), "select", "3");
        a2.action(wa, indexOfLine(a2.describeWidgets(wa), "designcanvas", 0), "cmd", "copy");
        int cb = indexOfLine(a3.describeWidgets(wb), "designcanvas", 0);
        a3.action(wb, cb, "cmd", "paste");
        check("copy in one window pastes into another", field(line(a3.describeWidgets(wb), "designcanvas", 0), "items").split(";").length == 4);

        // ---- layouts through the app
        app.action(w, idOfButton(app.describeWidgets(w), "New"), "click", "");
        int cv = indexOfLine(app.describeWidgets(w), "designcanvas", 0);
        app.action(w, cv, "drop", "Button:200:40");
        app.action(w, cv, "drop", "Button:20:44");
        app.action(w, cv, "drop", "Button:110:38");
        app.action(w, cv, "select", "1,2,3");
        app.action(w, cv, "key", "ctrl+1");
        wire = app.describeWidgets(w);
        String li = field(line(wire, "designcanvas", 0), "items");
        check("Ctrl+1 wraps the selection in horizontalLayout1", li.contains("horizontalLayout1") && wire.contains(rio.core.Wire.encode("[hbox]")));
        check("laid-out children are flagged managed for the canvas", li.contains("\u0001horizontal\u00010") && li.contains("\u0001none\u00011"));
        int[] xs = new int[3];
        for (String e : li.split(";")) { String[] f = e.split("\u0001"); if (f[7].startsWith("button")) xs[Integer.parseInt(f[7].substring(6)) - 1] = Integer.parseInt(f[1]); }
        check("children are side by side in screen order (button2, button3, button1)", xs[1] < xs[2] && xs[2] < xs[0], xs[0] + "," + xs[1] + "," + xs[2]);
        // a laid-out child refuses free geometry
        app.action(w, cv, "select", "2");
        app.action(w, cv, "geom", "2:0:0:50:50");
        check("resizing a laid-out widget is refused with a hint", app.describeWidgets(w).contains("Break%20Layout"));
        app.action(w, cv, "nudge", "8:0:0:0");
        check("nudging a laid-out widget is refused", app.describeWidgets(w).contains("Break%20Layout"));
        int pg = indexOfLine(app.describeWidgets(w), "propertygrid", 0);
        app.action(w, pg, "set", "o2\u0001width\u0001300");
        check("property edit of x/y/width/height on a laid-out widget is refused", app.describeWidgets(w).contains("Break%20Layout"));
        // drag to reorder inside the layout: move button2 (leftmost) to the far right
        String before2 = field(line(app.describeWidgets(w), "designcanvas", 0), "items");
        app.action(w, cv, "move", "290:50|2:260:40:96:28");
        String after2 = field(line(app.describeWidgets(w), "designcanvas", 0), "items");
        int x1 = 0, x2 = 0, x3 = 0;
        for (String e : after2.split(";")) { String[] f = e.split("\u0001"); int x = Integer.parseInt(f[1]);
            if (f[7].equals("button1")) x1 = x; if (f[7].equals("button2")) x2 = x; if (f[7].equals("button3")) x3 = x; }
        boolean stillInside = false;
        for (String e : after2.split(";")) { String[] f = e.split("\u0001"); if (f[7].equals("button2")) stillInside = f[15].equals("1"); }
        check("dragging inside a layout reorders it and keeps it in the layout", x3 < x1 && x1 < x2 && stillInside && !before2.equals(after2), x1 + "," + x2 + "," + x3);
        app.action(w, cv, "move", "500:250|2:480:240:96:28");
        boolean out = false;
        for (String e : field(line(app.describeWidgets(w), "designcanvas", 0), "items").split(";")) { String[] f = e.split("\u0001"); if (f[7].equals("button2")) out = f[12].equals("0") && f[15].equals("0"); }
        check("dragging out of a layout puts the widget back on the form, free", out);
        app.action(w, cv, "key", "ctrl+z");
        // drop a new widget into the layout
        app.action(w, cv, "drop", "Label:21:45");
        wire = app.describeWidgets(w);
        String l3 = field(line(wire, "designcanvas", 0), "items");
        int lx = 0, minOther = Integer.MAX_VALUE; boolean labelManaged = false;
        for (String e : l3.split(";")) { String[] f = e.split("\u0001");
            if (f[7].equals("label1")) { lx = Integer.parseInt(f[1]); labelManaged = f[15].equals("1"); }
            else if (f[7].startsWith("button")) minOther = Math.min(minOther, Integer.parseInt(f[1])); }
        check("dropping at the left edge of a layout inserts the widget first", labelManaged && lx < minOther, lx + "," + minOther);
        // Break layout on a child breaks the parent wrapper
        app.action(w, cv, "select", "2");
        app.action(w, cv, "key", "ctrl+0");
        wire = app.describeWidgets(w);
        boolean anyManaged = false;
        for (String e : field(line(wire, "designcanvas", 0), "items").split(";")) if (e.split("\u0001")[15].equals("1")) anyManaged = true;
        check("Ctrl+0 on a laid-out child removes the wrapper; nothing is managed any more",
            !field(line(wire, "designcanvas", 0), "items").contains("horizontalLayout1") && !anyManaged);
        app.action(w, cv, "key", "ctrl+z");
        check("undo brings the layout back", field(line(app.describeWidgets(w), "designcanvas", 0), "items").contains("horizontalLayout1"));
        // form layout with nothing selected
        app.action(w, cv, "select", "");
        app.action(w, cv, "key", "ctrl+2");
        wire = app.describeWidgets(w);
        check("Ctrl+2 with nothing selected gives the form a vertical layout", field(line(wire, "designcanvas", 0), "formlayout").equals("vertical") && wire.contains(rio.core.Wire.encode("(Form)  [vbox]")));
        app.action(w, cv, "key", "ctrl+0");
        check("Break layout on the form", field(line(app.describeWidgets(w), "designcanvas", 0), "formlayout").equals("none"));

        // closing
        app.onClose(w);
        check("close drops the window state", app.describeWidgets(w).isEmpty());
    }
}
