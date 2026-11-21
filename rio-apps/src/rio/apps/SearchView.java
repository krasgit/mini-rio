package rio.apps;

import rio.ui.ActionList;
import rio.ui.Box;
import rio.ui.Button;
import rio.ui.TextField;

import java.util.ArrayList;
import java.util.List;

/** Reusable project-wide search/replace panel. */
public class SearchView implements View {

    private static final class Hit {
        final Vfs.Node file;
        final String path;
        final int line;
        final String snippet;

        Hit(Vfs.Node file, String path, int line, String snippet) {
            this.file = file;
            this.path = path;
            this.line = line;
            this.snippet = snippet;
        }
    }

    private final Collab collab;
    private Host host;

    private TextField queryInput;
    private TextField replaceInput;
    private ActionList resultList;
    private List<Hit> lastResults = List.of();
    private String scopePath = "/";

    public SearchView(Collab collab) {
        this.collab = collab;
    }

    /** Restrict searches to a folder (explorer "Find in Folder"). */
    public void setScope(String path) {
        scopePath = path == null || path.isEmpty() ? "/" : path;
        if (queryInput != null && !queryInput.value().isBlank()) {
            lastResults = search(queryInput.value());
        } else {
            lastResults = List.of();
        }
        refreshResults();
        repaint();
    }

    @Override public String id() { return "search"; }
    @Override public String title() { return "Search"; }

    @Override
    public void build(Box root, Host host) {
        this.host = host;
        root.gap(6);
        root.style("padding", "8px");

        queryInput = new TextField(0, 0, 30);
        queryInput.style("width", "100%").style("min-width", "0");
        replaceInput = new TextField(0, 0, 30);
        replaceInput.style("width", "100%").style("min-width", "0");
        resultList = new ActionList(0, 0, 60, 14);
        resultList.style("width", "100%").style("height", "auto").style("min-height", "0");

        resultList.onSelect(value -> {
            String[] parts = value.split("\u0001", 2);
            Vfs.Node file = resolvePath(parts[0]);
            int line = parts.length > 1 ? parseIntSafe(parts[1]) : 0;
            if (file != null && !file.dir && this.host != null) this.host.openFile(file, line);
        });

        Button search = new Button(0, 0, "Search", () -> {
            lastResults = queryInput.value().isBlank() ? List.of() : search(queryInput.value());
            refreshResults();
            repaint();
        });
        Button replaceAll = new Button(0, 0, "Replace All",
                () -> doReplaceAll(queryInput.value(), replaceInput.value()))
                .confirm("Replace all matches across every matched file? This can't be undone from here.");

        Box queryRow = new Box("row", 6);
        queryRow.add(queryInput, 1);
        queryRow.add(search, 0);

        Box replaceRow = new Box("row", 6);
        replaceRow.add(replaceInput, 1);
        replaceRow.add(replaceAll, 0);

        root.add(queryRow, 0);
        root.add(replaceRow, 0);
        root.add(resultList, 1);
    }

    @Override
    public void beforeDescribe() {
        refreshResults();
    }

    private void repaint() {
        if (host != null) host.repaint();
    }

    private void doReplaceAll(String find, String replace) {
        if (find.isEmpty()) return;
        int changedFiles = 0;
        for (Hit h : lastResults) {
            String content = h.file.content == null ? "" : h.file.content;
            if (content.contains(find)) {
                h.file.content = content.replace(find, replace);
                collab.persist(h.path, h.file.content);
                collab.broadcastChange(h.path, null, -1);
                changedFiles++;
            }
        }
        if (host != null) {
            host.toast(changedFiles == 0 ? "no matches to replace" : "replaced in " + changedFiles + " file(s)",
                    changedFiles == 0 ? "info" : "success");
        }
        lastResults = search(queryInput.value());
        refreshResults();
        repaint();
    }

    private void refreshResults() {
        if (resultList == null) return;
        List<ActionList.Item> items = new ArrayList<>();
        for (Hit h : lastResults) {
            String label = h.path + ":" + h.line + "  " + h.snippet;
            items.add(ActionList.Item.plain(h.path + "\u0001" + h.line, label));
        }
        resultList.setItems(items);
    }

    private List<Hit> search(String query) {
        List<Hit> out = new ArrayList<>();
        Vfs.Node scope = resolvePath(scopePath);
        if (scope == null || !scope.dir) scope = collab.vfs.root;
        walk(scope, query, out);
        return out;
    }

    private void walk(Vfs.Node node, String query, List<Hit> out) {
        List<Vfs.Node> kids;
        synchronized (node.children) {
            kids = new ArrayList<>(node.children.values());
        }
        for (Vfs.Node c : kids) {
            if (c.dir) {
                walk(c, query, out);
            } else if (c.content != null) {
                String[] lines = c.content.split("\n", -1);
                for (int i = 0; i < lines.length; i++) {
                    if (lines[i].toLowerCase().contains(query.toLowerCase())) {
                        String snippet = lines[i].trim();
                        if (snippet.length() > 80) snippet = snippet.substring(0, 80) + "...";
                        out.add(new Hit(c, Vfs.path(c), i + 1, snippet));
                        if (out.size() >= 200) return;
                    }
                }
            }
        }
    }

    private Vfs.Node resolvePath(String path) {
        Vfs.Node cur = collab.vfs.root;
        for (String seg : path.split("/")) {
            if (seg.isEmpty()) continue;
            if (cur.children == null) return null;
            cur = cur.children.get(seg);
            if (cur == null) return null;
        }
        return cur;
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s); } catch (Exception e) { return 0; }
    }
}
