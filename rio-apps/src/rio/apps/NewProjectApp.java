package rio.apps;

import rio.core.KeyEvent;
import rio.core.MouseEvent;
import rio.core.Window;
import rio.ui.Button;
import rio.ui.Label;
import rio.ui.Panel;
import rio.ui.TextBlock;
import rio.ui.TextField;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * "New Project" wizard. Creates a minimal Kava (Java-subset) project on
 * disk under the workspace root -- a {@code src/Main.java} with a small
 * sample that is interesting to debug -- registers it in the shared Vfs
 * so it appears in the file tree, and offers "Open in Zed" and "Debug"
 * actions. The debug target is exactly the project this wizard created.
 *
 * Same DomApp shape as GitApp/DebuggerApp: a Panel of rio-ui widgets, no
 * custom wire type.
 */
public class NewProjectApp implements App, DomApp {

    /** Host hooks: the wizard asks RioSession to open editor/debugger windows and refresh the tree. */
    public interface Host {
        void openProjectInZed(Path projectDir, String mainClass);
        void debugProject(Path projectDir, String mainClass);
        void refreshFileTree();
    }

    private final Path workspaceRoot;
    private final Host host;
    private ToastSink toastSink;

    private final Map<Long, Panel> panels = new HashMap<>();
    private final Map<Long, TextField> nameFields = new HashMap<>();
    private final Map<Long, Label> statusLabels = new HashMap<>();
    private final Map<Long, TextBlock> hints = new HashMap<>();

    // set after a successful create, so Open/Debug know the target
    private volatile Path createdDir;
    private volatile String createdMain = "Main";

    public NewProjectApp(Path workspaceRoot, Host host) {
        this.workspaceRoot = workspaceRoot;
        this.host = host;
    }

    public void setToastSink(ToastSink s) { this.toastSink = s; }

    @Override public String name() { return "newproject"; }

    @Override
    public void onOpen(Window w) {
        Label title = new Label(0, 0, "New Kava Project");
        Label nameLabel = new Label(2, 0, "name:");
        TextField name = new TextField(2, 7, 30);
        name.setValue("demo");
        Label status = new Label(8, 0, "");
        TextBlock hint = new TextBlock(4, 0, 64, 3,
                "A native Java-subset project. Create writes src/Main.java into\n"
                + "the workspace, then Debug compiles it and runs it under gdb.");

        Panel panel = new Panel();
        panel.add(title);                                               // 0
        panel.add(nameLabel);                                           // 1
        panel.add(name);                                                // 2
        panel.add(hint);                                                // 3
        panel.add(new Button(6, 0, "Create", () -> doCreate(w)));       // 4
        panel.add(new Button(6, 12, "Open in Zed", () -> doOpen(w)));   // 5
        panel.add(new Button(6, 28, "Debug", () -> doDebug(w)));        // 6
        panel.add(status);                                              // 7

        panels.put(w.id, panel);
        nameFields.put(w.id, name);
        statusLabels.put(w.id, status);
        hints.put(w.id, hint);
    }

    private void doCreate(Window w) {
        TextField nf = nameFields.get(w.id);
        String raw = nf == null ? "" : nf.value().trim();
        String name = sanitize(raw);
        if (name.isEmpty()) { setStatus(w, "pick a project name"); return; }
        Path dir = workspaceRoot.resolve(name);
        try {
            if (Files.exists(dir)) { setStatus(w, "already exists: " + name); return; }
            Path src = dir.resolve("src");
            Files.createDirectories(src);
            Files.writeString(src.resolve("Main.java"), template(), StandardCharsets.UTF_8);
            createdDir = dir;
            createdMain = "Main";
            setStatus(w, "created " + name + "/src/Main.java -- now Open or Debug");
            toast(w, "project created: " + name, "success");
            if (host != null) host.refreshFileTree();
        } catch (IOException e) {
            setStatus(w, "create failed: " + e.getMessage());
            toast(w, "create failed", "error");
        }
    }

    private void doOpen(Window w) {
        if (createdDir == null) { setStatus(w, "create a project first"); return; }
        if (host != null) host.openProjectInZed(createdDir, createdMain);
    }

    private void doDebug(Window w) {
        if (createdDir == null) { setStatus(w, "create a project first"); return; }
        if (host != null) host.debugProject(createdDir, createdMain);
    }

    private static String template() {
        return "public class Main {\n"
                + "    public static void main(String[] args) {\n"
                + "        int a = 2;\n"
                + "        int b = 3;\n"
                + "        int sum = add(a, b);\n"
                + "        System.out.println(\"sum = \" + sum);\n"
                + "        for (int i = 0; i < 3; i++) {\n"
                + "            System.out.println(\"i = \" + i);\n"
                + "        }\n"
                + "    }\n"
                + "\n"
                + "    static int add(int x, int y) {\n"
                + "        int result = x + y;\n"
                + "        return result;\n"
                + "    }\n"
                + "}\n";
    }

    private static String sanitize(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '-' || c == '_') sb.append(c);
        }
        return sb.toString();
    }

    private void setStatus(Window w, String text) {
        Label l = statusLabels.get(w.id);
        if (l != null) l.setText(text);
    }

    private void toast(Window w, String text, String kind) {
        if (toastSink != null) toastSink.toast(w, text, kind);
    }

    @Override public void onKey(Window w, KeyEvent e) { }
    @Override public void onMouse(Window w, MouseEvent e) { }

    @Override
    public void onClose(Window w) {
        panels.remove(w.id);
        nameFields.remove(w.id);
        statusLabels.remove(w.id);
        hints.remove(w.id);
    }

    @Override
    public String describeWidgets(Window w) {
        Panel p = panels.get(w.id);
        return p == null ? "" : p.describeAll();
    }

    @Override
    public void action(Window w, int widgetId, String op, String value) {
        Panel p = panels.get(w.id);
        if (p != null) p.action(widgetId, op, value);
    }
}
