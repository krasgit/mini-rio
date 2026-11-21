package rio.core;

import java.util.Arrays;

/**
 * A monospace character-grid draw surface, mounted under /rio/draw/<id>.
 * This mirrors Plan 9's draw device model: apps never talk to the
 * browser directly, they only mutate their Surface; the server then
 * ships the surface's current contents to the thin client, which does
 * nothing but rasterize it. Apps are oblivious to how (or whether) the
 * client renders it.
 */
public class Surface implements Resource {

    private final long windowId;
    public final int cols, rows;
    private final char[][] grid;
    /** Inverse-video attribute per cell, used by rio-ui widgets (buttons, cursors, checkboxes). */
    private final boolean[][] reverse;
    private volatile boolean dirty = true;
    private int cursorRow = 0, cursorCol = 0;

    public Surface(long windowId, int cols, int rows) {
        this.windowId = windowId;
        this.cols = Math.max(1, cols);
        this.rows = Math.max(1, rows);
        this.grid = new char[this.rows][this.cols];
        this.reverse = new boolean[this.rows][this.cols];
        clear();
    }

    public synchronized void clear() {
        for (char[] row : grid) Arrays.fill(row, ' ');
        for (boolean[] row : reverse) Arrays.fill(row, false);
        cursorRow = 0;
        cursorCol = 0;
        dirty = true;
    }

    public synchronized void put(int row, int col, char c) {
        if (row < 0 || row >= rows || col < 0 || col >= cols) return;
        grid[row][col] = c;
        dirty = true;
    }

    public synchronized void setReverse(int row, int col, boolean on) {
        if (row < 0 || row >= rows || col < 0 || col >= cols) return;
        reverse[row][col] = on;
        dirty = true;
    }

    /**
     * Places text at a fixed (row,col), independent of the streaming
     * cursor -- this is what rio-ui widgets use to paint themselves at
     * their own coordinates without disturbing a terminal's cursor.
     */
    public synchronized void writeAt(int row, int col, String s, boolean rev) {
        for (int i = 0; i < s.length(); i++) {
            int c = col + i;
            if (c >= cols) break;
            put(row, c, s.charAt(i));
            setReverse(row, c, rev);
        }
    }

    public synchronized void moveCursor(int row, int col) {
        cursorRow = Math.max(0, Math.min(row, rows - 1));
        cursorCol = Math.max(0, Math.min(col, cols - 1));
    }

    public int cursorRow() { return cursorRow; }
    public int cursorCol() { return cursorCol; }

    public synchronized void writeText(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n') {
                cursorRow++;
                cursorCol = 0;
            } else if (c == '\r') {
                cursorCol = 0;
            } else {
                put(cursorRow, cursorCol, c);
                cursorCol++;
                if (cursorCol >= cols) {
                    cursorCol = 0;
                    cursorRow++;
                }
            }
            if (cursorRow >= rows) {
                scroll();
                cursorRow = rows - 1;
            }
        }
        dirty = true;
    }

    public synchronized void backspace() {
        if (cursorCol > 0) {
            cursorCol--;
            put(cursorRow, cursorCol, ' ');
        }
        dirty = true;
    }

    private void scroll() {
        for (int r = 0; r < rows - 1; r++) grid[r] = grid[r + 1].clone();
        grid[rows - 1] = new char[cols];
        Arrays.fill(grid[rows - 1], ' ');
    }

    public synchronized String dump() {
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < rows; r++) {
            sb.append(grid[r]);
            if (r < rows - 1) sb.append('\n');
        }
        return sb.toString();
    }

    /** Parallel bitmap to dump(): '1' = inverse-video cell, '0' = normal. */
    public synchronized String dumpAttr() {
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) sb.append(reverse[r][c] ? '1' : '0');
            if (r < rows - 1) sb.append('\n');
        }
        return sb.toString();
    }

    public boolean isDirty() { return dirty; }
    public void markClean() { dirty = false; }

    @Override
    public String path() { return "/rio/draw/" + windowId; }

    @Override
    public byte[] read() {
        return dump().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    @Override
    public void write(byte[] data) {
        // Writing raw text to the draw resource appends it, like echo > surface.
        writeText(new String(data, java.nio.charset.StandardCharsets.UTF_8));
    }
}
