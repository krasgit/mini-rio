package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Full-pane code editor: real client-side &lt;textarea&gt; with syntax
 * highlighting, tabs, git-diff gutter markers, and live presence dots
 * -- the same wire format ZedEditor originally hand-built, now a
 * first-class rio-ui widget. Talks to a small CollabPort rather than
 * depending on rio-apps.Collab directly (rio-ui must not depend on
 * rio-apps).
 */
public class CodeEditorWidget extends AbstractWidget {

    /** What this widget needs from a collaboration backend. */
    public interface CollabPort {
        String getContent(String path);
        /** Update the shared in-memory buffer; disk is only written by {@link #save}. */
        void setContent(String path, String value);
        /** True when the buffer has changes not yet written to disk. */
        boolean isDirty(String path);
        /** Write the current buffer for {@code path} to disk and clear the dirty flag. */
        void save(String path);
        /** Discard unsaved changes by reloading {@code path} from disk. */
        void discard(String path);
        void subscribe(String path);
        void unsubscribe(String path);
        String language(String path);
        /** "line,type;line,type;..." gutter marks (type: A/M/D), or "" if unavailable. */
        String gutterMarks(String path);
        /** "sessionId,color;sessionId,color;..." of other current viewers, or "" if none. */
        String viewers(String path);
        /** "line,hash,author,time,summary;..." git blame rows, or "" if unavailable. */
        String blame(String path);
    }

    private static final class Tab {
        final String path, name;
        Tab(String path, String name) { this.path = path; this.name = name; }
    }

    private final CollabPort collab;
    private final List<Tab> tabs = new ArrayList<>();
    private String boundPath = "";
    private String boundName = "untitled";
    private String untitledBuffer = "";
    private Integer pendingJump;
    private Consumer<String> openRequestListener;

    /** Breakpoint lines per file path (1-based). A debugger app reads/updates these. */
    private final java.util.Map<String, HashSet<Integer>> breakpoints = new java.util.HashMap<>();
    /** Current debug stop: path and 1-based line, or "" / -1 when not stopped. */
    private String debugPath = "";
    private int debugLine = -1;
    /** Whether the client currently wants the git-blame column for this editor. */
    private boolean blameOn = false;
    /** Fired when the user toggles a breakpoint: (path, line) -- line is 1-based. */
    private BiConsumer<String, Integer> breakpointListener;
    /** Fired when the user asks to debug the current file (path of the bound file). */
    private Consumer<String> debugListener;

    public CodeEditorWidget(CollabPort collab) {
        this.collab = collab;
    }

    public void openFile(String path, String name) {
        int idx = indexOf(path);
        if (idx == -1) {
            tabs.add(new Tab(path, name));
            idx = tabs.size() - 1;
        }
        switchTo(idx);
    }

    public void jumpToLine(int line) { this.pendingJump = line; }

    public String getBoundPath() { return boundPath; }

    /** Fired when the client asks to open a file this widget doesn't yet know about (e.g. from a
     *  sibling FileTreeWidget) -- the owning app resolves the path and calls openFile() back. */
    public void onOpenRequest(Consumer<String> listener) { this.openRequestListener = listener; }

    /** Register a breakpoint-toggle listener (path, 1-based line). */
    public void onBreakpointToggle(BiConsumer<String, Integer> listener) { this.breakpointListener = listener; }

    /** Register a "debug this file" listener (the bound file path). */
    public void onDebugRequest(Consumer<String> listener) { this.debugListener = listener; }

    /** The breakpoint lines (1-based, sorted) currently set on {@code path}. */
    public Set<Integer> breakpointsFor(String path) {
        HashSet<Integer> s = breakpoints.get(path);
        HashSet<Integer> copy = new HashSet<Integer>();
        if (s != null) copy.addAll(s);
        return copy;
    }

    /** Highlight the current execution line (1-based) in {@code path}; pass line &lt;= 0 to clear. */
    public void setDebugLine(String path, int line) {
        this.debugPath = path == null ? "" : path;
        this.debugLine = line;
        if (line > 0 && !path.isEmpty() && indexOf(path) != -1) openFile(path, nameOf(path));
    }

    /** Clear the current-execution highlight (e.g. the debuggee exited). */
    public void clearDebugLine() { this.debugPath = ""; this.debugLine = -1; }

    private String nameOf(String path) {
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    /** Call when the owning window closes, to release the current subscription. */
    public void cleanup() {
        if (!boundPath.isEmpty()) collab.unsubscribe(boundPath);
    }

    private void switchTo(int idx) {
        if (idx < 0 || idx >= tabs.size()) return;
        if (!boundPath.isEmpty()) collab.unsubscribe(boundPath);
        Tab t = tabs.get(idx);
        boundPath = t.path;
        boundName = t.name;
        collab.subscribe(boundPath);
    }

    private int indexOf(String path) {
        for (int i = 0; i < tabs.size(); i++) {
            if (tabs.get(i).path.equals(path)) return i;
        }
        return -1;
    }

    @Override public int row() { return 0; }
    @Override public int col() { return 0; }
    @Override public int width() { return 0; }
    @Override public void paint(Surface s) { /* full-pane widget; ASCII mode not supported */ }
    @Override public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        String content = boundPath.isEmpty() ? untitledBuffer : collab.getContent(boundPath);
        String lang = boundPath.isEmpty() ? "text" : collab.language(boundPath);

        StringBuilder tabsBlob = new StringBuilder();
        for (Tab t : tabs) tabsBlob.append(t.path).append(',').append(t.name).append(';');

        StringBuilder dirtyBlob = new StringBuilder();
        for (Tab t : tabs) {
            if (collab.isDirty(t.path)) dirtyBlob.append(t.path).append(';');
        }

        String marks = boundPath.isEmpty() ? "" : collab.gutterMarks(boundPath);
        String viewers = boundPath.isEmpty() ? "" : collab.viewers(boundPath);
        String blameLines = (blameOn && !boundPath.isEmpty()) ? collab.blame(boundPath) : "";

        String jump = pendingJump == null ? "-1" : String.valueOf(pendingJump);
        pendingJump = null;

        StringBuilder bpBlob = new StringBuilder();
        if (!boundPath.isEmpty()) {
            HashSet<Integer> bps = breakpoints.get(boundPath);
            if (bps != null) {
                List<Integer> sorted = new ArrayList<Integer>();
                sorted.addAll(bps);
                Collections.sort(sorted);
                for (int ln : sorted) bpBlob.append(ln).append(';');
            }
        }
        int dbgLine = (!debugPath.isEmpty() && debugPath.equals(boundPath)) ? debugLine : -1;

        return "codeeditor id=" + id + " lang=" + Wire.encode(lang)
                + " filename=" + Wire.encode(boundPath.isEmpty() ? "untitled" : boundName)
                + " path=" + Wire.encode(boundPath)
                + " content=" + Wire.encode(content == null ? "" : content)
                + " tabs=" + Wire.encode(tabsBlob.toString())
                + " dirty=" + Wire.encode(dirtyBlob.toString())
                + " viewers=" + Wire.encode(viewers)
                + " marks=" + Wire.encode(marks)
                + " blame=" + (blameOn ? "1" : "0")
                + " blamelines=" + Wire.encode(blameLines)
                + " breakpoints=" + Wire.encode(bpBlob.toString())
                + " debugline=" + dbgLine
                + " jump=" + jump
                + " style=" + encodeStyles();
    }

    @Override
    public void onAction(String op, String value) {
        switch (op) {
            case "change":
                // Buffer only: Ctrl+S (or an explicit save action) writes to disk.
                if (!boundPath.isEmpty()) collab.setContent(boundPath, value);
                else untitledBuffer = value;
                break;
            case "save": {
                String path = (value == null || value.isEmpty()) ? boundPath : value;
                if (!path.isEmpty()) collab.save(path);
                break;
            }
            case "discard": {
                String path = (value == null || value.isEmpty()) ? boundPath : value;
                if (!path.isEmpty()) collab.discard(path);
                break;
            }
            case "open":
                if (openRequestListener != null) openRequestListener.accept(value);
                break;
            case "debug":
                if (debugListener != null) debugListener.accept(boundPath);
                break;
            case "blame":
                if ("1".equals(value) || "on".equals(value)) blameOn = true;
                else if ("0".equals(value) || "off".equals(value)) blameOn = false;
                else blameOn = !blameOn;
                break;
            case "breakpoint": {
                if (boundPath.isEmpty()) break;
                int line;
                try { line = Integer.parseInt(value.trim()); } catch (NumberFormatException e) { break; }
                if (line <= 0) break;
                HashSet<Integer> bps = breakpoints.get(boundPath);
                if (bps == null) { bps = new HashSet<>(); breakpoints.put(boundPath, bps); }
                if (!bps.remove(line)) bps.add(line);
                if (breakpointListener != null) breakpointListener.accept(boundPath, line);
                break;
            }
            case "switchtab": {
                int idx = indexOf(value);
                if (idx != -1) switchTo(idx);
                break;
            }
            case "closetab": {
                int idx = indexOf(value);
                if (idx != -1) {
                    boolean wasActive = tabs.get(idx).path.equals(boundPath);
                    collab.unsubscribe(tabs.get(idx).path);
                    tabs.remove(idx);
                    if (wasActive) {
                        boundPath = "";
                        if (!tabs.isEmpty()) switchTo(Math.min(idx, tabs.size() - 1));
                    }
                }
                break;
            }
            default:
                // unknown op -- ignore
        }
    }
}
