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
        /**
         * Breakpoint lines for {@code path}, or null to let the widget keep its own
         * private map (legacy behaviour). When a shared store is used, toggles go
         * through {@link #toggleBreakpoint} and are visible to every editor.
         */
        default Set<Integer> breakpoints(String path) { return null; }
        /** Optional richer gutter blob ("line,DU;...") when a shared store is used. */
        default String breakpointBlob(String path) { return null; }
        /** Toggle a breakpoint in the shared store; false means "not handled". */
        default boolean toggleBreakpoint(String path, int line) { return false; }
        /** True for a read-only buffer (e.g. a corelib source opened from the debugger). */
        default boolean readOnly(String path) { return false; }
    }

    /** Resolves the identifier under the caret to a declaration (F12 / Ctrl+Click). */
    public interface DefinitionListener {
        void onDefinition(String word, String path, int line, int col);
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
    private String inlineValues = "";
    private String inlinePath = "";
    private int inlineLine = -1;
    private java.util.function.Function<String, String> hoverEvaluator;
    private String debugTip = "";
    private int debugTipLine = -1;
    private int debugTipCol = -1;
    private long debugTipUntil = 0;
    /** Whether the client currently wants the git-blame column for this editor. */
    private boolean blameOn = false;
    /** Fired when the user toggles a breakpoint: (path, line) -- line is 1-based. */
    private BiConsumer<String, Integer> breakpointListener;
    /** Fired when the user asks to debug the current file (path of the bound file). */
    private Consumer<String> debugListener;
    /** Fired when the user asks to run to a line (1-based) in the bound file. */
    private Consumer<Integer> runToCursorListener;
    /** Fired for F12 / Ctrl+Click on an identifier in the bound file. */
    private DefinitionListener definitionListener;
    private BiConsumer<String, Integer> revealListener;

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

    /** Serialised tab list for layout snapshots: {@code encPath,encName;...}. */
    public String tabsState() {
        StringBuilder out = new StringBuilder();
        for (Tab t : tabs) {
            if (out.length() > 0) out.append(';');
            out.append(Wire.encode(t.path)).append(',').append(Wire.encode(t.name));
        }
        return out.toString();
    }

    /** Restore tabs and active file from a {@link #tabsState()} blob. */
    public void restoreTabs(String blob, String activePath) {
        tabs.clear();
        boundPath = "";
        boundName = "untitled";
        if (blob != null && !blob.isEmpty()) {
            for (String entry : blob.split(";")) {
                if (entry.isEmpty()) continue;
                int comma = entry.indexOf(',');
                String path = Wire.decode(comma < 0 ? entry : entry.substring(0, comma));
                String name = comma < 0 ? nameOf(path) : Wire.decode(entry.substring(comma + 1));
                if (!path.isEmpty()) tabs.add(new Tab(path, name));
            }
        }
        int idx = activePath == null ? -1 : indexOf(activePath);
        if (idx < 0 && !tabs.isEmpty()) idx = 0;
        if (idx >= 0) switchTo(idx);
    }

    /** Fired when the client asks to open a file this widget doesn't yet know about (e.g. from a
     *  sibling FileTreeWidget) -- the owning app resolves the path and calls openFile() back. */
    public void onOpenRequest(Consumer<String> listener) { this.openRequestListener = listener; }

    /** Register a breakpoint-toggle listener (path, 1-based line). */
    public void onBreakpointToggle(BiConsumer<String, Integer> listener) { this.breakpointListener = listener; }

    /** Register a "debug this file" listener (the bound file path). */
    public void onDebugRequest(Consumer<String> listener) { this.debugListener = listener; }

    /** Register a "run to this line" listener (1-based line in the bound file). */
    public void onRunToCursor(Consumer<Integer> listener) { this.runToCursorListener = listener; }

    /** Register an F12 / Ctrl+Click declaration listener. */
    public void onDefinitionRequest(DefinitionListener listener) { this.definitionListener = listener; }
    public void onRevealRequest(BiConsumer<String, Integer> listener) { this.revealListener = listener; }

    /** The breakpoint lines (1-based, sorted) currently set on {@code path}. */
    public Set<Integer> breakpointsFor(String path) {
        Set<Integer> shared = collab == null ? null : collab.breakpoints(path);
        if (shared != null) return new HashSet<Integer>(shared);
        HashSet<Integer> s = breakpoints.get(path);
        HashSet<Integer> copy = new HashSet<Integer>();
        if (s != null) copy.addAll(s);
        return copy;
    }

    /** Highlight the current execution line (1-based) in {@code path}; pass line &lt;= 0 to clear. */
    public void setDebugLine(String path, int line) {
        this.debugPath = path == null ? "" : path;
        this.debugLine = line;
        if (line <= 0) this.inlineValues = "";
        if (line > 0 && !path.isEmpty() && !path.equals(boundPath)) openFile(path, nameOf(path));
    }

    /** Inline debugger values shown next to the current line ("" clears them). */
    public void setInlineValues(String path, int line, String text) {
        this.inlinePath = path == null ? "" : path;
        this.inlineLine = line;
        this.inlineValues = text == null ? "" : text;
    }

    /** Called with an identifier under the mouse; returns the value to show, or null. */
    public void setHoverEvaluator(java.util.function.Function<String, String> f) {
        this.hoverEvaluator = f;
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

    private static int parseIntOr(String s, int fallback) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return fallback; }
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
            String sharedBlob = collab.breakpointBlob(boundPath);
            if (sharedBlob != null) {
                bpBlob.append(sharedBlob);
            } else {
                Set<Integer> shared = collab.breakpoints(boundPath);
                Set<Integer> keys = shared != null ? shared : breakpoints.get(boundPath);
                if (keys != null) {
                    List<Integer> sorted = new ArrayList<Integer>(keys);
                    Collections.sort(sorted);
                    for (int ln : sorted) bpBlob.append(ln).append(';');
                }
            }
        }
        int dbgLine = (!debugPath.isEmpty() && debugPath.equals(boundPath)) ? debugLine : -1;
        String inl = "";
        if (dbgLine > 0 && inlineLine == dbgLine && inlinePath.equals(boundPath)) inl = inlineValues;
        String tip = System.currentTimeMillis() < debugTipUntil ? debugTip : "";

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
                + " readonly=" + (collab.readOnly(boundPath) ? "1" : "0")
                + " debugline=" + dbgLine
                + " inlinevals=" + Wire.encode(inl)
                + " debugtip=" + Wire.encode(tip)
                + " debugtipline=" + (tip.isEmpty() ? -1 : debugTipLine)
                + " debugtipcol=" + (tip.isEmpty() ? -1 : debugTipCol)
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
                if (collab.toggleBreakpoint(boundPath, line)) {
                    if (breakpointListener != null) breakpointListener.accept(boundPath, line);
                    break;
                }
                HashSet<Integer> bps = breakpoints.get(boundPath);
                if (bps == null) { bps = new HashSet<>(); breakpoints.put(boundPath, bps); }
                if (!bps.remove(line)) bps.add(line);
                if (breakpointListener != null) breakpointListener.accept(boundPath, line);
                break;
            }
            case "runtocursor": {
                int line;
                try { line = Integer.parseInt(value.trim()); } catch (NumberFormatException e) { break; }
                if (line > 0 && runToCursorListener != null) runToCursorListener.accept(line);
                break;
            }
            case "hover": {
                if (hoverEvaluator == null || value == null || value.isEmpty()) break;
                String[] parts = value.split("\u0001", -1);
                String word = parts.length > 0 ? parts[0] : "";
                int line = parts.length > 1 ? parseIntOr(parts[1], -1) : -1;
                int col = parts.length > 2 ? parseIntOr(parts[2], -1) : -1;
                if (word.isEmpty()) break;
                String result = hoverEvaluator.apply(word);
                if (result == null) {
                    debugTip = "";
                    debugTipUntil = 0;
                } else {
                    debugTip = word + " = " + result;
                    debugTipLine = line;
                    debugTipCol = col;
                    debugTipUntil = System.currentTimeMillis() + 8000;
                }
                break;
            }
            case "definition": {
                if (definitionListener == null || value == null || value.isEmpty()) break;
                String[] parts = value.split("\u0001", -1);
                String word = parts.length > 0 ? parts[0] : "";
                int line = parts.length > 1 ? parseIntOr(parts[1], -1) : -1;
                int col = parts.length > 2 ? parseIntOr(parts[2], -1) : -1;
                if (!word.isEmpty()) definitionListener.onDefinition(word, boundPath, line, col);
                break;
            }
            case "revealfile": {
                if (revealListener == null || value == null || value.isEmpty()) break;
                String[] parts = value.split("\t", -1);
                String path = parts.length > 0 ? parts[0] : "";
                int line = parts.length > 1 ? parseIntOr(parts[1], 0) : 0;
                if (!path.isEmpty()) revealListener.accept(path, line);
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
