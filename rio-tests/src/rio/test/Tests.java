package rio.test;

import rio.apps.Collab;
import rio.apps.IdeApp;
import rio.apps.TerminalModel;
import rio.core.Namespace;
import rio.core.Resource;
import rio.core.Surface;
import rio.core.Window;
import rio.core.WindowManager;
import rio.core.Wire;
import rio.ui.ActivityBar;
import rio.ui.Box;
import rio.ui.Button;
import rio.ui.Label;
import rio.ui.Scene;
import rio.ui.Split;
import rio.ui.StatusBar;
import rio.ui.TerminalWidget;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Minimal, dependency-free test harness -- no JUnit, since this project
 * has no network access to fetch it and deliberately has zero runtime
 * dependencies. Run with:
 *
 *   ./test.sh
 *
 * Exits with a non-zero status if any check fails, so it's usable in CI.
 */
public class Tests {

    static int passed = 0, failed = 0;

    public static void main(String[] args) {
        testNamespace();
        testWire();
        testSurface();
        testWindowManager();
        testCollab();
        testSceneLayout();
        testWorkbenchWidgets();
        testIdeWorkbench();
        testTerminalModel();

        System.out.println();
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    static void check(String name, boolean cond) {
        if (cond) {
            passed++;
            System.out.println("  ok  " + name);
        } else {
            failed++;
            System.out.println("FAIL  " + name);
        }
    }

    static void testNamespace() {
        System.out.println("Namespace:");
        Namespace ns = new Namespace();
        Resource r = new Resource() {
            @Override public String path() { return "/a/b"; }
            @Override public byte[] read() { return "hello".getBytes(); }
            @Override public void write(byte[] d) { }
        };
        ns.mount("/a/b", r);
        check("resolve returns the mounted resource", ns.resolve("/a/b") == r);
        check("resolve of an unmounted path is null", ns.resolve("/x/y") == null);
        check("list shows the mounted child", ns.list("/a").contains("b"));
        ns.unmount("/a/b");
        check("resolve after unmount is null", ns.resolve("/a/b") == null);
        check("list after unmount no longer shows the child", !ns.list("/a").contains("b"));
    }

    static void testWire() {
        System.out.println("Wire (percent-encoding, must round-trip and match JS decodeURIComponent):");
        String[] samples = {
                "hello world", "a,b;c", "unicode: \u0442\u0435\u0441\u0442",
                "special !@#$%^&*()", "", "line1\nline2", "quote\"inside",
        };
        for (String s : samples) {
            String enc = Wire.encode(s);
            String dec = Wire.decode(enc);
            String label = s.isEmpty() ? "(empty string)" : s.replace("\n", "\\n");
            check("round-trip: " + label, dec.equals(s));
        }
        check("encoded output has no raw spaces (so token-splitting on ' ' is safe)",
                !Wire.encode("a b c").contains(" "));
        check("encoded output has no raw commas (so ',' can be used as a sub-delimiter)",
                !Wire.encode("a,b,c").contains(","));
        check("encoded output has no raw semicolons (so ';' can be used as a sub-delimiter)",
                !Wire.encode("a;b;c").contains(";"));
    }

    static void testSurface() {
        System.out.println("Surface:");
        Surface s = new Surface(1, 10, 3);
        s.writeText("hi\nyo");
        String dump = s.dump();
        check("dump's first line starts with written text", dump.split("\n")[0].startsWith("hi"));
        check("dump's second line starts with written text", dump.split("\n")[1].startsWith("yo"));
        s.setReverse(0, 0, true);
        check("dumpAttr marks the reverse cell with '1'", s.dumpAttr().charAt(0) == '1');
        check("dumpAttr leaves an untouched cell as '0'", s.dumpAttr().charAt(1) == '0');
        s.clear();
        check("clear() blanks the grid back to spaces", s.dump().trim().isEmpty());
        check("clear() also resets reverse-video attributes", s.dumpAttr().charAt(0) == '0');

        Surface wrap = new Surface(2, 3, 3); // 3 cols, 3 rows -- enough headroom to avoid triggering a scroll
        wrap.writeText("abcd"); // "abc" fills row 0 exactly, "d" should wrap onto row 1
        String[] wrapLines = wrap.dump().split("\n");
        check("writeText wraps at the surface width", wrapLines[0].equals("abc") && wrapLines[1].startsWith("d"));
    }

    static void testWindowManager() {
        System.out.println("WindowManager:");
        Namespace ns = new Namespace();
        WindowManager wm = new WindowManager(ns);
        Window w = wm.open("test", 0, 0, 100, 100);
        check("newly opened window is retrievable by id", wm.get(w.id) == w);
        check("window mounts itself in the namespace at /rio/win/<id>", ns.resolve("/rio/win/" + w.id) == w);
        check("window's surface mounts at /rio/draw/<id>", ns.resolve("/rio/draw/" + w.id) != null);

        w.write("resize 50 60".getBytes());
        check("wctl-style 'resize' control command updates w/h", w.w == 50 && w.h == 60);
        w.write("move 5 7".getBytes());
        check("wctl-style 'move' control command updates x/y", w.x == 5 && w.y == 7);

        wm.close(w.id);
        check("window is gone from WindowManager after close", wm.get(w.id) == null);
        check("namespace entry is unmounted after close", ns.resolve("/rio/win/" + w.id) == null);
    }

    static void testCollab() {
        System.out.println("Collab (subscribe/broadcast, using the process-wide INSTANCE with unique test paths):");
        Collab collab = Collab.INSTANCE;
        String path = "/__test__/" + System.nanoTime() + ".txt"; // unlikely to collide with anything else

        AtomicInteger aNotified = new AtomicInteger(0);
        AtomicInteger bNotified = new AtomicInteger(0);
        Collab.ChangeListener a = windowId -> aNotified.incrementAndGet();
        Collab.ChangeListener b = windowId -> bNotified.incrementAndGet();

        collab.subscribe(path, a, 1, 100, "#fff");
        collab.subscribe(path, b, 2, 200, "#000");

        collab.broadcastChange(path, a, 1); // a's own (listener, windowId) pair is excluded
        check("broadcast excludes only the originating (listener, window) pair",
                aNotified.get() == 0 && bNotified.get() == 1);

        aNotified.set(0);
        bNotified.set(0);
        collab.broadcastChange(path, null, -1); // nobody excluded
        check("broadcast with no exclusion notifies every subscriber",
                aNotified.get() == 1 && bNotified.get() == 1);

        check("viewers() excludes the requesting session, includes the other",
                collab.viewers(path, 100).size() == 1 && collab.viewers(path, 100).get(0).sessionId == 200);

        collab.unsubscribe(path, a, 1);
        aNotified.set(0);
        bNotified.set(0);
        collab.broadcastChange(path, null, -1);
        check("after unsubscribe, that listener no longer receives broadcasts",
                aNotified.get() == 0 && bNotified.get() == 1);

        collab.unsubscribe(path, b, 2); // cleanup so a stray subscription doesn't leak into other test runs
    }

    static void testSceneLayout() {
        System.out.println("Scene / Box / Split:");

        AtomicInteger clicks = new AtomicInteger();
        Button button = new Button(0, 0, "go", clicks::incrementAndGet);
        Label first = new Label(0, 0, "one");
        Label second = new Label(0, 0, "two");
        Split split = new Split("row", first, 1, second, 3);
        Box root = new Box("column", 4).add(button, 0).add(split, 1);
        Scene scene = new Scene().setRoot(root);

        String[] lines = scene.describeAll().split("\n");
        check("scene flattens the nested tree in preorder", lines.length == 5);
        check("scene root is a box with direction and gap",
                lines[0].startsWith("box id=0 dir=column gap=4"));
        check("box children carry parent and grow",
                lines[1].contains("button id=1")
                        && lines[1].contains("parent=0")
                        && lines[1].contains("grow=0"));
        check("split is emitted before its children",
                lines[2].startsWith("split id=2")
                        && lines[2].contains("parent=0")
                        && lines[2].contains("grow=1")
                        && lines[2].contains("dir=row"));
        check("split children carry their own weights",
                lines[3].contains("parent=2") && lines[3].contains("grow=1")
                        && lines[4].contains("parent=2") && lines[4].contains("grow=3"));

        scene.action(1, "click", "");
        check("scene routes actions by preorder id", clicks.get() == 1);
        check("scene finds widgets by id", scene.find(4) == second);

        Scene flat = new Scene().setRoot(new Button(0, 0, "x", null));
        String flatLine = flat.describeAll();
        check("plain Scene root stays flat (no parent/grow)",
                flatLine.startsWith("button id=0") && !flatLine.contains("parent="));
    }

    static void testWorkbenchWidgets() {
        System.out.println("Terminal / StatusBar / ActivityBar widgets:");

        AtomicReference<String> command = new AtomicReference<>();
        TerminalWidget term = new TerminalWidget()
                .setTranscript("hello\nworld")
                .setPrompt("$ ")
                .setCwd("/work")
                .onCommand(command::set);
        String termDesc = term.describe(7);
        check("terminal descriptor carries transcript/prompt/cwd",
                termDesc.startsWith("terminal id=7")
                        && termDesc.contains("transcript=hello%0Aworld")
                        && termDesc.contains("cwd=%2Fwork"));
        term.onAction("command", "ls -l");
        check("terminal forwards the submitted command", "ls -l".equals(command.get()));
        term.append("next");
        check("terminal append adds a new transcript line", term.transcript().equals("hello\nworld\nnext"));
        term.clear();
        check("terminal clear empties the transcript", term.transcript().isEmpty());

        AtomicReference<String> selected = new AtomicReference<>();
        ActivityBar activity = new ActivityBar("row")
                .add("files", "F", "Explorer")
                .add("git", "G", "Git")
                .setActive("files")
                .onSelect(selected::set);
        String activityDesc = activity.describe(3);
        check("activity bar descriptor carries direction/active/items",
                activityDesc.startsWith("activitybar id=3 dir=row")
                        && activityDesc.contains("active=files")
                        && activityDesc.contains("items=files"));
        activity.onAction("select", "git");
        check("activity bar select updates active and notifies",
                "git".equals(activity.active()) && "git".equals(selected.get()));

        AtomicReference<String> statusAction = new AtomicReference<>();
        StatusBar status = new StatusBar()
                .addLeft(new StatusBar.Item("main*", "branch"))
                .addLeft("0 errors", "error")
                .addRight("Ln 1, Col 1", "dim")
                .onAction(statusAction::set);
        String statusDesc = status.describe(4);
        check("status bar descriptor carries left and right groups",
                statusDesc.startsWith("statusbar id=4")
                        && statusDesc.contains("main*")
                        && statusDesc.contains("Ln%201%2C%20Col%201"));
        status.onAction("action", "open-problems");
        check("status bar forwards item actions", "open-problems".equals(statusAction.get()));
    }

    static void testIdeWorkbench() {
        System.out.println("IdeApp workbench:");

        Path workspace = null;
        try {
            workspace = Files.createTempDirectory("rio-ide-test");
        } catch (IOException e) {
            check("create temporary IDE workspace", false);
            return;
        }

        IdeApp ide = new IdeApp(workspace, Collab.INSTANCE, id -> {}, 9001, "#abc",
                () -> null, id -> {});
        Window w = new Window(9001, "ide", 0, 0, 1100, 720);
        ide.onOpen(w);

        String desc = ide.describeWidgets(w);
        check("ide scene has an activity rail and status bar",
                desc.contains("activitybar") && desc.contains("statusbar"));
        check("ide scene has editor, file tree, and terminal",
                desc.contains("codeeditor") && desc.contains("filetree") && desc.contains("terminal"));
        check("ide scene uses nested boxes and a split", desc.contains("\nbox ") && desc.contains("split "));
        check("ide starts on the explorer with no dock",
                desc.contains("Explorer") && !desc.contains("debugger%3A%20idle"));

        int activity = widgetId(desc, "activitybar");
        check("activity bar has a routable id", activity >= 0);

        ide.action(w, activity, "select", "git");
        desc = ide.describeWidgets(w);
        check("activity rail switches the sidebar to git",
                desc.contains("on branch") || desc.contains("Commit"));

        activity = widgetId(desc, "activitybar");
        ide.action(w, activity, "select", "debug");
        desc = ide.describeWidgets(w);
        check("activity rail docks the debugger",
                desc.contains("debugger%3A%20idle") && desc.contains("Build%20%26%20Run"));

        activity = widgetId(desc, "activitybar");
        ide.action(w, activity, "select", "agents");
        desc = ide.describeWidgets(w);
        check("activity rail docks agents without native GC support",
                desc.contains("GC%20monitor") && desc.contains("unavailable"));

        activity = widgetId(desc, "activitybar");
        ide.action(w, activity, "select", "files");
        desc = ide.describeWidgets(w);
        int tree = widgetId(desc, "filetree");
        ide.action(w, tree, "createfile", "/\tMenuTest.txt");
        desc = ide.describeWidgets(w);
        check("explorer creates a file and exposes undo", desc.contains("MenuTest.txt") && desc.contains("canundo=1"));
        ide.action(w, tree, "undo", "");
        desc = ide.describeWidgets(w);
        check("explorer undo removes the created file", !desc.contains("MenuTest.txt"));

        ide.onClose(w);
        try {
            Files.deleteIfExists(workspace);
        } catch (IOException ignored) { }
    }

    private static int widgetId(String desc, String type) {
        for (String line : desc.split("\n")) {
            if (!line.startsWith(type + " ")) continue;
            int start = line.indexOf(" id=");
            if (start < 0) continue;
            int i = start + 4;
            int end = i;
            while (end < line.length() && Character.isDigit(line.charAt(end))) end++;
            if (end > i) return Integer.parseInt(line.substring(i, end));
        }
        return -1;
    }

    static void testTerminalModel() {
        System.out.println("TerminalModel:");

        TerminalModel model = new TerminalModel(Collab.INSTANCE);
        check("terminal starts at the Vfs root", "/".equals(model.cwdPath()));
        check("pwd prints the current directory", "/".equals(model.execute("pwd").output()));

        String dir = "__termtest_" + System.nanoTime();
        TerminalModel.Result mkdir = model.execute("mkdir " + dir);
        check("mkdir reports success and mutates the Vfs",
                mkdir.output().contains(dir));
        model.execute("cd " + dir);
        check("cd changes the model's cwd", ("/" + dir).equals(model.cwdPath()));

        model.execute("touch note.txt");
        check("touch adds a file visible to ls", model.execute("ls").output().contains("note.txt"));
        check("cat reports a missing file", model.execute("cat nope.txt").output().startsWith("cat:"));

        check("unknown commands are reported",
                model.execute("does-not-exist").output().contains("ne e namerena"));
        check("clear returns the clear flag", model.execute("clear").isClear());
        check("clear also empties the transcript", model.transcript().isEmpty());
    }
}
