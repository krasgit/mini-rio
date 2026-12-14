package rio.apps;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Process-wide shared state: one {@link Vfs} for every connected
 * session (not one-per-session), backed by real files under
 * {@link #root} so edits persist across restarts, plus a subscriber
 * registry so an edit to a file broadcasts live to everyone else who
 * has that file open -- real-time collaboration, Google-Docs-style,
 * without a CRDT.
 *
 * Trade-off worth being explicit about: this is last-write-wins on the
 * whole buffer, not an operational-transform / CRDT merge. If two
 * people type in the same file at the exact same moment, whichever
 * "change" action the server processes last wins and the other's
 * concurrent keystrokes are overwritten. The client mitigates the
 * worst of it by only pulling in remote updates while the local
 * textarea isn't focused, so a person actively typing never gets their
 * own buffer clobbered mid-keystroke, but two people typing in the
 * same file at once can still lose one side's edits.
 *
 * CAUTION: edits stay in the in-memory VFS until the client presses
 * Ctrl+S (or an explicit save action). Only {@link #persist} writes
 * straight through to real files on disk; {@link #isDirty} tracks the
 * paths whose buffer differs from what is on disk. There is no
 * confirmation step before a save.
 */
public final class Collab {

    public static final Collab INSTANCE = new Collab();

    public volatile Vfs vfs = Vfs.loadFromDisk(null); // demo content until init() runs
    public volatile Path root;

    /** Virtual "path" used with the existing subscribe/broadcast machinery for chat, since
     *  chat isn't tied to any file -- reusing that machinery avoids a second pub/sub system. */
    public static final String CHAT_CHANNEL = "\u0000chat";

    public static final class ChatMessage {
        public final long sessionId;
        public final String color;
        public final String text;
        public ChatMessage(long sessionId, String color, String text) {
            this.sessionId = sessionId;
            this.color = color;
            this.text = text;
        }
    }

    public final List<ChatMessage> chatHistory = Collections.synchronizedList(new ArrayList<>());

    private Collab() { }

    /** Called once, at server startup, with the real workspace directory. Idempotent. */
    public synchronized void init(Path workspaceRoot) {
        if (this.root != null) return;
        this.root = workspaceRoot;
        this.vfs = Vfs.loadFromDisk(workspaceRoot);
    }

    /**
     * Switch the shared workspace at runtime (desktop "Open Folder" / recent workspace).
     * Replaces the in-memory VFS and clears dirty markers. Subscribers remain registered;
     * callers should rebuild open windows/editors for the new tree.
     */
    public synchronized void switchWorkspace(Path workspaceRoot) {
        this.root = workspaceRoot == null ? null : workspaceRoot.toAbsolutePath().normalize();
        this.vfs = Vfs.loadFromDisk(this.root);
        this.dirty.clear();
        this.chatHistory.clear();
    }

    // ---------------- disk persistence ----------------

    /** Paths whose in-memory content has changes that are not written to disk yet. */
    private final Set<String> dirty = ConcurrentHashMap.newKeySet();

    public void markDirty(String vfsPath) {
        if (vfsPath != null && !vfsPath.isEmpty()) dirty.add(vfsPath);
    }

    public boolean isDirty(String vfsPath) {
        return vfsPath != null && dirty.contains(vfsPath);
    }

    public void clearDirty(String vfsPath) {
        if (vfsPath != null) dirty.remove(vfsPath);
    }

    /** Writes a file's current content straight through to disk. Best-effort; logs on failure. */
    public void persist(String vfsPath, String content) {
        if (root == null) return;
        try {
            Files.writeString(resolveDiskPath(vfsPath), content, StandardCharsets.UTF_8);
            dirty.remove(vfsPath);
        } catch (IOException e) {
            System.err.println("rio: failed to persist " + vfsPath + ": " + e.getMessage());
        }
    }

    /**
     * Throw away unsaved changes for one file: reload the disk copy into the
     * shared VFS and notify every other viewer. Returns false if the file
     * cannot be read back.
     */
    public boolean reload(String vfsPath, ChangeListener exceptListener, long exceptWindowId) {
        if (root == null || vfsPath == null || vfsPath.isEmpty()) return false;
        try {
            String content = Files.readString(resolveDiskPath(vfsPath), StandardCharsets.UTF_8);
            Vfs.Node n = nodeAt(vfsPath);
            if (n == null || n.dir) return false;
            n.content = content;
            dirty.remove(vfsPath);
            broadcastChange(vfsPath, exceptListener, exceptWindowId);
            return true;
        } catch (IOException e) {
            System.err.println("rio: failed to reload " + vfsPath + ": " + e.getMessage());
            return false;
        }
    }

    private Vfs.Node nodeAt(String vfsPath) {
        Vfs.Node cur = vfs.root;
        for (String seg : vfsPath.split("/")) {
            if (seg.isEmpty()) continue;
            if (cur.children == null) return null;
            cur = cur.children.get(seg);
            if (cur == null) return null;
        }
        return cur;
    }

    public void mkdir(String vfsPath) {
        if (root == null) return;
        try { Files.createDirectories(resolveDiskPath(vfsPath)); }
        catch (IOException e) { System.err.println("rio: mkdir failed for " + vfsPath + ": " + e.getMessage()); }
    }

    public void touch(String vfsPath) {
        if (root == null) return;
        try {
            Path p = resolveDiskPath(vfsPath);
            if (!Files.exists(p)) Files.createFile(p);
        } catch (IOException e) {
            System.err.println("rio: touch failed for " + vfsPath + ": " + e.getMessage());
        }
    }

    private Path resolveDiskPath(String vfsPath) {
        String rel = vfsPath.startsWith("/") ? vfsPath.substring(1) : vfsPath;
        return root.resolve(rel);
    }

    // ---------------- live collaboration (subscribe/broadcast) ----------------

    /** Implemented by whatever owns a window (RioSession) so it can be told to refresh. */
    public interface ChangeListener {
        void onExternalChange(long windowId);
    }

    public static final class Viewer {
        public final long sessionId;
        public final String color;
        Viewer(long sessionId, String color) { this.sessionId = sessionId; this.color = color; }
    }

    private static final class SubKey {
        final ChangeListener listener;
        final long windowId;
        final long sessionId;
        final String color;

        SubKey(ChangeListener listener, long windowId, long sessionId, String color) {
            this.listener = listener;
            this.windowId = windowId;
            this.sessionId = sessionId;
            this.color = color;
        }

        @Override public boolean equals(Object o) {
            if (!(o instanceof SubKey)) return false;
            SubKey other = (SubKey) o;
            return listener == other.listener && windowId == other.windowId;
        }

        @Override public int hashCode() {
            return System.identityHashCode(listener) * 31 + Long.hashCode(windowId);
        }
    }

    private final Map<String, Set<SubKey>> subs = new ConcurrentHashMap<>();

    public void subscribe(String path, ChangeListener listener, long windowId, long sessionId, String color) {
        subs.computeIfAbsent(path, k -> ConcurrentHashMap.newKeySet())
                .add(new SubKey(listener, windowId, sessionId, color));
    }

    public void unsubscribe(String path, ChangeListener listener, long windowId) {
        Set<SubKey> s = subs.get(path);
        if (s != null) s.remove(new SubKey(listener, windowId, 0, null));
    }

    /** Call when a whole session disconnects, to clean up every subscription it held. */
    public void unsubscribeAll(ChangeListener listener) {
        for (Set<SubKey> s : subs.values()) {
            s.removeIf(k -> k.listener == listener);
        }
    }

    /** Notifies every other subscriber of this path that its content changed. */
    public void broadcastChange(String path, ChangeListener exceptListener, long exceptWindowId) {
        Set<SubKey> s = subs.get(path);
        if (s == null) return;
        for (SubKey k : s) {
            if (k.listener == exceptListener && k.windowId == exceptWindowId) continue;
            k.listener.onExternalChange(k.windowId);
        }
    }

    /** Distinct other sessions (by sessionId) currently viewing this path -- for presence badges. */
    public List<Viewer> viewers(String path, long excludeSessionId) {
        Set<SubKey> s = subs.get(path);
        if (s == null) return List.of();
        Map<Long, String> bySession = new LinkedHashMap<>();
        for (SubKey k : s) {
            if (k.sessionId == excludeSessionId) continue;
            bySession.putIfAbsent(k.sessionId, k.color);
        }
        List<Viewer> out = new ArrayList<>();
        for (Map.Entry<Long, String> e : bySession.entrySet()) out.add(new Viewer(e.getKey(), e.getValue()));
        return out;
    }
}
