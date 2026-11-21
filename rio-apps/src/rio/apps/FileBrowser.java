package rio.apps;

import rio.core.KeyEvent;
import rio.core.MouseEvent;
import rio.core.Window;

import java.util.*;

/**
 * Lists a Vfs directory as text rows and supports mouse clicks by
 * mapping pixel (x,y) back to (row,col) in the character grid --
 * genuine hit-testing against a server-owned Surface, no DOM involved.
 */
public class FileBrowser implements App {

    /** Called when the user opens a file (used by RioSession to spawn an Editor window). */
    public interface OpenFileListener {
        void onOpenFile(Window browserWindow, Vfs.Node file);
    }

    private final Vfs vfs;
    private final Map<Long, Vfs.Node> cwd = new HashMap<>();
    private final Map<Long, List<Vfs.Node>> rows = new HashMap<>();
    private OpenFileListener listener;

    public FileBrowser(Vfs vfs) { this.vfs = vfs; }

    public void setOpenFileListener(OpenFileListener l) { this.listener = l; }

    @Override public String name() { return "files"; }

    @Override
    public void onOpen(Window w) {
        cwd.put(w.id, vfs.root);
        render(w);
    }

    @Override
    public void onKey(Window w, KeyEvent e) {
        if (e.type != KeyEvent.Type.DOWN) return;
        if ("Backspace".equals(e.key)) {
            Vfs.Node d = cwd.get(w.id);
            if (d.parent != null) cwd.put(w.id, d.parent);
            render(w);
        }
    }

    @Override
    public void onMouse(Window w, MouseEvent e) {
        if (e.type != MouseEvent.Type.DOWN) return;
        int row = e.y / 16; // Window sizes its Surface with 16px rows, see Window ctor
        List<Vfs.Node> currentRows = rows.get(w.id);
        if (currentRows == null) return;
        int idx = row - 1; // row 0 is the header line
        if (idx == -1 && cwd.get(w.id).parent != null) {
            cwd.put(w.id, cwd.get(w.id).parent);
            render(w);
            return;
        }
        int offset = cwd.get(w.id).parent != null ? 1 : 0;
        int listIdx = idx - offset;
        if (listIdx < 0 || listIdx >= currentRows.size()) return;
        Vfs.Node picked = currentRows.get(listIdx);
        if (picked.dir) {
            cwd.put(w.id, picked);
            render(w);
        } else if (listener != null) {
            listener.onOpenFile(w, picked);
        }
    }

    private void render(Window w) {
        Vfs.Node dir = cwd.get(w.id);
        w.surface.clear();
        StringBuilder sb = new StringBuilder();
        sb.append("files: ").append(Vfs.path(dir)).append('\n');
        if (dir.parent != null) sb.append("..\n");
        List<Vfs.Node> list;
        synchronized (dir.children) {
            list = new ArrayList<>(dir.children.values());
        }
        list.sort((a, b) -> a.dir != b.dir ? (a.dir ? -1 : 1) : a.name.compareTo(b.name));
        rows.put(w.id, list);
        for (Vfs.Node n : list) sb.append(n.dir ? "> " : "  ").append(n.name).append('\n');
        w.surface.writeText(sb.toString());
    }
}
