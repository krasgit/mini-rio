package rio.apps;

import rio.ui.ActionList;
import rio.ui.Box;
import rio.ui.Button;
import rio.ui.Label;
import rio.ui.TextBlock;
import rio.ui.TextField;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Reusable git status/diff/log panel, independent of any specific Window. */
public class GitView implements View {

    private final Path root;
    private final Collab collab;
    private Host host;

    private Label branchLabel;
    private ActionList statusList;
    private TextField commitInput;
    private TextBlock diffBlock;
    private TextBlock logBlock;
    private String selectedPath = "";

    public GitView(Path root, Collab collab) {
        this.root = root;
        this.collab = collab;
    }

    @Override public String id() { return "git"; }
    @Override public String title() { return "Git"; }

    @Override
    public void build(Box rootBox, Host host) {
        this.host = host;
        rootBox.gap(6);
        rootBox.style("padding", "8px");

        branchLabel = new Label(0, 0, "on branch ?");

        statusList = new ActionList(0, 0, 60, 8);
        statusList.style("width", "100%").style("height", "auto").style("min-height", "0");
        statusList.onSelect(path -> {
            selectedPath = path;
            refresh();
            repaint();
        });
        statusList.onItemAction((path, op) -> {
            if ("stage".equals(op)) {
                run("add", "--", path);
            } else if ("unstage".equals(op)) {
                run("restore", "--staged", "--", path);
            } else if ("revert".equals(op)) {
                GitResult r = run("checkout", "HEAD", "--", path);
                if (r.ok) reloadIntoVfs(path);
                toast(r.ok ? "reverted " + path : "revert failed: " + r.error(),
                        r.ok ? "success" : "error");
            }
            refresh();
            repaint();
        });

        commitInput = new TextField(0, 0, 40);
        commitInput.style("width", "100%").style("min-width", "0");
        Button commit = new Button(0, 0, "Commit", () -> {
            String msg = commitInput.value();
            if (!msg.isBlank()) {
                GitResult r = run("commit", "-m", msg);
                toast(r.ok ? "committed" : "commit failed: " + r.error(),
                        r.ok ? "success" : "error");
                commitInput.setValue("");
                refresh();
                repaint();
            }
        });

        Box commitRow = new Box("row", 6);
        commitRow.add(commitInput, 1);
        commitRow.add(commit, 0);

        diffBlock = new TextBlock(0, 0, 60, 8, "");
        diffBlock.kind("diff");
        diffBlock.style("width", "100%").style("height", "auto").style("min-height", "0");

        logBlock = new TextBlock(0, 0, 60, 6, "");
        logBlock.style("width", "100%").style("height", "auto").style("min-height", "0");

        rootBox.add(branchLabel, 0);
        rootBox.add(statusList, 3);
        rootBox.add(commitRow, 0);
        rootBox.add(new Label(0, 0, "diff:"), 0);
        rootBox.add(diffBlock, 3);
        rootBox.add(new Label(0, 0, "log:"), 0);
        rootBox.add(logBlock, 2);

        refresh();
    }

    @Override
    public void beforeDescribe() {
        refresh();
    }

    private void repaint() {
        if (host != null) host.repaint();
    }

    private void toast(String text, String kind) {
        if (host != null) host.toast(text, kind);
    }

    private void refresh() {
        if (branchLabel == null) return;

        GitResult status = run("status", "--porcelain=v1", "--branch");
        if (!status.ok) {
            branchLabel.setText("git error: " + status.error());
            statusList.setItems(List.of());
            diffBlock.setText("");
            logBlock.setText("");
            return;
        }

        String branch = "?";
        List<ActionList.Item> items = new ArrayList<>();
        for (String raw : status.stdout.split("\n", -1)) {
            String line = raw.replace("\r", "");
            if (line.isEmpty()) continue;
            if (line.startsWith("##")) {
                branch = line.substring(2).trim();
                continue;
            }
            if (line.length() < 4) continue;
            String xy = line.substring(0, 2);
            String path = line.substring(3);
            boolean staged = xy.charAt(0) != ' ' && xy.charAt(0) != '?';
            List<String[]> actions = new ArrayList<>();
            actions.add(ActionList.Item.action(staged ? "unstage" : "stage",
                    staged ? "unstage" : "stage", ""));
            actions.add(ActionList.Item.action("revert", "revert",
                    "Discard all changes to \"" + path + "\" and restore it to the last commit?"));
            String badge = xy.trim().isEmpty() ? "?" : xy.trim();
            items.add(new ActionList.Item(path, path, badge, badgeColor(xy), actions));
        }
        branchLabel.setText("on branch " + branch);
        statusList.setItems(items);

        GitResult log = run("log", "--oneline", "-20");
        logBlock.setText(log.ok ? log.stdout : "");

        if (!selectedPath.isEmpty()) {
            GitResult staged = run("diff", "--cached", "--", selectedPath);
            GitResult unstaged = run("diff", "--", selectedPath);
            diffBlock.setText((staged.ok && !staged.stdout.isEmpty()) ? staged.stdout
                    : (unstaged.ok ? unstaged.stdout : ""));
        } else {
            diffBlock.setText("");
        }
    }

    private static String badgeColor(String xy) {
        if (xy.indexOf('?') != -1) return "#8a8a8a";
        if (xy.indexOf('D') != -1) return "#e06c75";
        if (xy.charAt(0) != ' ' && xy.charAt(0) != '?') return "#8fd19e";
        return "#e5c07b";
    }

    /** After a revert changes a file on disk outside the editor, sync the shared Vfs + notify viewers. */
    private void reloadIntoVfs(String vfsPath) {
        if (collab == null || collab.vfs == null) return;
        Vfs.Node node = resolveVfsPath(vfsPath);
        if (node == null || node.dir) return;
        try {
            String rel = vfsPath.startsWith("/") ? vfsPath.substring(1) : vfsPath;
            node.content = Files.readString(root.resolve(rel), StandardCharsets.UTF_8);
            collab.persist(vfsPath, node.content);
            collab.broadcastChange(vfsPath, null, -1);
        } catch (IOException ignored) {
            // file may have been deleted by the revert (e.g. it was newly added); leave Vfs as-is
        }
    }

    private Vfs.Node resolveVfsPath(String path) {
        Vfs.Node cur = collab.vfs.root;
        for (String seg : path.split("/")) {
            if (seg.isEmpty()) continue;
            if (cur.children == null) return null;
            cur = cur.children.get(seg);
            if (cur == null) return null;
        }
        return cur;
    }

    private GitResult run(String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(root.toString());
        cmd.addAll(Arrays.asList(args));
        try {
            Process p = new ProcessBuilder(cmd).start();
            String out = readAll(p.getInputStream());
            String err = readAll(p.getErrorStream());
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return new GitResult(false, "", "git timed out");
            }
            return new GitResult(p.exitValue() == 0, out, err);
        } catch (IOException e) {
            return new GitResult(false, "", "git not found on PATH: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new GitResult(false, "", "interrupted");
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = in.read(chunk)) != -1) buf.write(chunk, 0, n);
        String s = buf.toString(StandardCharsets.UTF_8);
        while (s.endsWith("\n") || s.endsWith("\r")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static final class GitResult {
        final boolean ok;
        final String stdout;
        final String stderrText;

        GitResult(boolean ok, String stdout, String stderrText) {
            this.ok = ok;
            this.stdout = stdout;
            this.stderrText = stderrText;
        }

        String error() { return stderrText.isEmpty() ? "git command failed" : stderrText; }
    }
}
