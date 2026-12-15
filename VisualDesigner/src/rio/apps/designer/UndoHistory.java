package rio.apps.designer;
import java.util.ArrayDeque; import java.util.Deque;
/** Snapshot-based undo/redo over serialized documents. Bounded; a new edit clears the redo stack. */
public final class UndoHistory {
    private static final int LIMIT = 100;
    private final Deque<String> undo = new ArrayDeque<>(), redo = new ArrayDeque<>();
    /** Record the state as it was before an edit. */
    public void record(String before){ undo.push(before); if(undo.size()>LIMIT) undo.removeLast(); redo.clear(); }
    public boolean canUndo(){ return !undo.isEmpty(); }
    public boolean canRedo(){ return !redo.isEmpty(); }
    public int undoSize(){ return undo.size(); }
    public int redoSize(){ return redo.size(); }
    /** @param current serialized current state; returns the state to restore, or null if empty. */
    public String undo(String current){ if(undo.isEmpty()) return null; redo.push(current); return undo.pop(); }
    public String redo(String current){ if(redo.isEmpty()) return null; undo.push(current); return redo.pop(); }
    public void clear(){ undo.clear(); redo.clear(); }
}
