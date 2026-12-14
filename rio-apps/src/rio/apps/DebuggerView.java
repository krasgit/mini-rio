package rio.apps;

import rio.ui.ActionList;
import rio.ui.Box;
import rio.ui.Button;
import rio.ui.Label;
import rio.ui.Tabs;
import rio.ui.TextBlock;
import rio.ui.TextField;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reusable gdb-backed debugger panel. {@link DebuggerApp} hosts one of these
 * per window; IdeApp can embed the same view in its workbench.
 *
 * <p>Breakpoints live in {@link BreakpointStore}, shared with every editor,
 * so points set before the debugger opens (or in another file) still apply.
 *
 * <p>Inspection data (frames, locals, threads, watches) is refreshed by a
 * background thread after every stop. GdbMi requests must never run on gdb's
 * reader thread, which is why {@link #handleStop} only records state and
 * schedules {@link #refreshInspect()}.
 */
public class DebuggerView implements View {

    private static final int MAX_USER_FRAME_SKIPS = 20;

    private final DebuggerApp.Toolchain tc;
    private Path projectDir;
    private String mainClass;

    private DebuggerApp.LineListener lineListener;
    private Host host;

    private final BreakpointStore store = BreakpointStore.INSTANCE;
    private final Runnable structureListener = this::onBreakpointsChanged;
    private final Runnable stateListener = this::pushUpdate;
    private final Runnable settingsListener = this::onProgramSettingsChanged;
    private final Runnable watchStoreListener = this::onWatchStoreChanged;

    private volatile ClassSource classSource;

    private GdbMi gdb;
    private volatile String binaryPath = "";
    private volatile String status = "idle";
    private volatile String stopLoc = "";
    private volatile String stopDetail = "";
    private volatile String stopFile = "";
    private volatile int stopLine = -1;
    private volatile int selectedFrame = 0;
    private volatile long startedAt = 0;

    /** Live inspection model; replaced wholesale on every refresh. */
    private volatile List<GdbMi.Frame> frames = new ArrayList<>();
    private volatile List<VarNode> rootNodes = new ArrayList<>();
    private volatile List<GdbMi.ThreadInfo> threads = new ArrayList<>();
    private final Map<String, VarNode> nodeByKey = new HashMap<>();

    private final List<String> watches = new ArrayList<>();
    private final Map<String, String> watchValues = new HashMap<>();
    private final Map<String, String> watchClass = new HashMap<>();

    /** Just-My-Code: while > 0, a step-into stop in a runtime frame is finished back to Java code. */
    private volatile boolean steppingInto = false;
    private volatile int userFrameBudget = 0;

    private final StringBuilder console = new StringBuilder();
    private final Object bpLock = new Object();
    private final AtomicBoolean applyingBreakpoints = new AtomicBoolean(false);
    private final Map<Integer, BreakpointStore.Breakpoint> gdbNumbers = new HashMap<>();

    private volatile String selectedBpKey = "";
    private volatile String selectedLocalKey = "";
    private volatile String editBaseline = "";
    private volatile boolean catchThrow = false;
    private volatile boolean catchSigsegv = false;
    private volatile int catchThrowNumber = -1;

    private volatile OutputStream stdinStream;
    private volatile String stdinFifo = "";

    private Label statusLabel;
    private Label detailLabel;
    private Label watchResult;
    private Label bpInfoLabel;
    private Label threadInfoLabel;
    private Label editLabel;
    private Label programInfoLabel;
    private ActionList localsList;
    private ActionList stackList;
    private ActionList threadList;
    private ActionList breakpointList;
    private ActionList watchList;
    private TextBlock consoleBlock;
    private Box localsPane;
    private Box watchPane;
    private Box breakpointPane;
    private Box threadsPane;
    private Box stackPane;
    private Box editRow;
    private Box launchEditPane;
    private Tabs tabStrip;
    private volatile int activeTab = 0;
    private volatile boolean launchEditing = false;
    private TextField conditionField;
    private TextField logField;
    private TextField watchField;
    private TextField stdinField;
    private TextField editValueField;
    private TextField argsField;
    private TextField envField;
    private TextField cwdField;
    private TextField consoleFilterField;
    private volatile String consoleFilter = "";
    private Button runBtn;
    private Button stepBtn;
    private Button nextBtn;
    private Button stepOutBtn;
    private Button pauseBtn;
    private Button stopBtn;
    private Button restartBtn;
    private Button editSetBtn;
    private Button applySettingsBtn;
    private Button catchThrowBtn;
    private Button catchSignalBtn;

    public DebuggerView(DebuggerApp.Toolchain tc, Path projectDir, String mainClass) {
        this.tc = tc;
        this.projectDir = projectDir;
        this.mainClass = mainClass;
        this.classSource = newClassSource(projectDir);
    }

    private ClassSource newClassSource(Path dir) {
        return new ClassSource(dir, tc == null ? null : tc.corelib, tc == null ? null : tc.kavaRoot);
    }

    public void setLineListener(DebuggerApp.LineListener l) { this.lineListener = l; }

    /** Point this view at another project/main class, resetting any live debug session. */
    public void setTarget(Path projectDir, String mainClass) {
        Path dir = projectDir == null ? this.projectDir : projectDir;
        String main = mainClass == null || mainClass.isEmpty() ? this.mainClass : mainClass;
        if (dir == null || main == null) return;
        if (dir.equals(this.projectDir) && main.equals(this.mainClass)) return;
        stopGdb();
        this.projectDir = dir;
        this.mainClass = main;
        this.classSource = newClassSource(dir);
        this.binaryPath = "";
        steppingInto = false;
        userFrameBudget = 0;
        status = "idle";
        stopLoc = "";
        stopDetail = "";
        stopFile = "";
        stopLine = -1;
        frames = new ArrayList<>();
        rootNodes = new ArrayList<>();
        threads = new ArrayList<>();
        synchronized (console) { console.setLength(0); }
        clearInline();
        reloadProgramSettings();
        reloadWatches();
        pushLine("", -1);
        pushUpdate();
    }

    /** Compatibility: older call sites push a (path -> lines) map. Merge into the shared store. */
    public void setBreakpoints(Map<String, Set<Integer>> bps) {
        store.mergeLegacy(bps);
    }

    @Override public String id() { return "debug"; }
    @Override public String title() { return "Debugger"; }

    @Override
    public void mount(Host host) { this.host = host; }

    @Override
    public void build(Box root, Host host) {
        this.host = host;
        root.gap(6);
        root.style("padding", "8px");

        statusLabel = new Label(0, 0, "debugger: idle");
        detailLabel = new Label(0, 0, "");

        runBtn = new Button(0, 0, "Build & Run", () -> {
            if (isStopped()) doContinue();
            else runAsync(this::buildAndRun);
        }).hotkey("F5");

        pauseBtn = new Button(0, 0, "Pause", this::doPause).hotkey("Ctrl+Shift+F8");
        stopBtn = new Button(0, 0, "Stop", this::doStop).hotkey("Shift+F5");
        restartBtn = new Button(0, 0, "Restart", this::doRestart).hotkey("Ctrl+Shift+F5");

        stepBtn = new Button(0, 0, "Step Into", this::doStep).hotkey("F11");
        nextBtn = new Button(0, 0, "Next", this::doNext).hotkey("F10");
        stepOutBtn = new Button(0, 0, "Step Out", this::doStepOut).hotkey("Shift+F11");
        Button clearBtn = new Button(0, 0, "Clear", this::clearConsole);

        catchThrowBtn = new Button(0, 0, "Catch throw", this::toggleCatchThrow);
        catchSignalBtn = new Button(0, 0, "Catch SIGSEGV", this::toggleCatchSignal);

        Box row1 = new Box("row", 6);
        row1.add(runBtn, 1);
        row1.add(pauseBtn, 1);
        row1.add(stopBtn, 1);
        row1.add(restartBtn, 1);

        Box row2 = new Box("row", 6);
        row2.add(stepBtn, 1);
        row2.add(nextBtn, 1);
        row2.add(stepOutBtn, 1);

        localsList = new ActionList(0, 0, 70, 7);
        localsList.style("width", "100%").style("height", "auto").style("min-height", "0");
        localsList.onSelect(this::onLocalSelected);
        localsList.onItemAction(this::onLocalAction);

        stackList = new ActionList(0, 0, 70, 5);
        stackList.style("width", "100%").style("height", "auto").style("min-height", "0");
        stackList.onSelect(value -> {
            try { selectFrame(Integer.parseInt(value.trim())); } catch (NumberFormatException ignored) { }
        });

        threadList = new ActionList(0, 0, 70, 3);
        threadList.style("width", "100%").style("height", "auto").style("min-height", "0");
        threadList.onSelect(value -> {
            try { selectThread(Integer.parseInt(value.trim())); } catch (NumberFormatException ignored) { }
        });

        breakpointList = new ActionList(0, 0, 70, 5);
        breakpointList.style("width", "100%").style("height", "auto").style("min-height", "0");
        breakpointList.onSelect(this::onBreakpointSelected);
        breakpointList.onItemAction(this::onBreakpointAction);

        watchList = new ActionList(0, 0, 70, 3);
        watchList.style("width", "100%").style("height", "auto").style("min-height", "0");
        watchList.onItemAction((expr, op) -> {
            if ("remove".equals(op)) {
                synchronized (watches) { watches.remove(expr); }
                watchValues.remove(expr);
                watchClass.remove(expr);
                WatchStore.INSTANCE.remove(projectDir, mainClass, expr);
                pushUpdate();
            } else if ("src".equals(op)) {
                openClassSource(watchClass.getOrDefault(expr, ""));
            }
        });

        consoleBlock = new TextBlock(0, 0, 70, 10, "");
        consoleBlock.kind("console");
        consoleBlock.style("width", "100%").style("height", "auto").style("min-height", "0");

        conditionField = new TextField(0, 0, 30);
        logField = new TextField(0, 0, 30);
        watchField = new TextField(0, 0, 30);
        stdinField = new TextField(0, 0, 30);
        editValueField = new TextField(0, 0, 30);
        argsField = new TextField(0, 0, 30);
        envField = new TextField(0, 0, 30);
        cwdField = new TextField(0, 0, 30);
        consoleFilterField = new TextField(0, 0, 24) {
            @Override public void onAction(String op, String value) {
                super.onAction(op, value);
                if ("change".equals(op)) {
                    consoleFilter = value;
                    refreshWidgets();
                    if (host != null) host.repaint();
                }
            }
        };

        watchResult = new Label(0, 0, "");
        bpInfoLabel = new Label(0, 0, "");
        threadInfoLabel = new Label(0, 0, "");
        editLabel = new Label(0, 0, "set value:");
        programInfoLabel = new Label(0, 0, "");

        Box bpEdit = new Box("row", 6);
        bpEdit.add(new Label(0, 0, "condition:"), 0);
        bpEdit.add(conditionField, 2);
        bpEdit.add(new Button(0, 0, "Set condition", this::applyCondition), 0);
        bpEdit.add(new Button(0, 0, "Set logpoint", this::applyLogMessage), 0);
        bpEdit.add(new Button(0, 0, "Toggle", this::toggleSelectedBreakpoint), 0);
        bpEdit.add(new Button(0, 0, "Remove", this::removeSelectedBreakpoint), 0);

        Box bpEdit2 = new Box("row", 6);
        bpEdit2.add(new Label(0, 0, "log:"), 0);
        bpEdit2.add(logField, 2);
        bpEdit2.add(new Label(0, 0, "hint: logpoints print and continue"), 0);

        Box catchRow = new Box("row", 6);
        catchRow.add(catchThrowBtn, 0);
        catchRow.add(catchSignalBtn, 0);

        Box watchRow = new Box("row", 6);
        watchRow.add(new Label(0, 0, "evaluate:"), 0);
        watchRow.add(watchField, 2);
        watchRow.add(new Button(0, 0, "Evaluate", this::evaluateWatch), 0);
        watchRow.add(new Button(0, 0, "Watch", this::addWatch), 0);
        watchRow.add(new Button(0, 0, "Clear", this::clearWatches), 0);

        // One I/O row: stdin and gdb share the field, so the panel keeps a single
        // line for input. Send feeds the inferior; Run interprets the line as gdb.
        Box ioRow = new Box("row", 6);
        ioRow.add(new Label(0, 0, "stdin:"), 0);
        ioRow.add(new Label(0, 0, "gdb:"), 0);
        ioRow.add(stdinField, 2);
        ioRow.add(new Button(0, 0, "Send", this::sendStdin), 0);
        ioRow.add(new Button(0, 0, "Run", this::sendGdbCommand), 0);
        ioRow.add(new Label(0, 0, "CLI, or MI with a leading -"), 0);

        applySettingsBtn = new Button(0, 0, "Apply", this::applyProgramSettings);
        Box argsRow = new Box("row", 6);
        argsRow.add(new Label(0, 0, "program args:"), 0);
        argsRow.add(argsField, 2);

        Box envRow = new Box("row", 6);
        envRow.add(new Label(0, 0, "env (K=V;K2=V2):"), 0);
        envRow.add(envField, 2);

        Box cwdRow = new Box("row", 6);
        cwdRow.add(new Label(0, 0, "cwd (blank = project):"), 0);
        cwdRow.add(cwdField, 2);
        cwdRow.add(applySettingsBtn, 0);

        editSetBtn = new Button(0, 0, "Set", this::applyValueEdit);
        editRow = new Box("row", 6);
        editRow.add(editLabel, 0);
        editRow.add(editValueField, 2);
        editRow.add(editSetBtn, 0);

        localsPane = new Box("column", 6);
        localsPane.add(localsList, 1);
        localsPane.add(editRow, 0);

        watchPane = new Box("column", 6);
        watchPane.add(watchRow, 0);
        watchPane.add(watchList, 1);
        watchPane.add(watchResult, 0);

        breakpointPane = new Box("column", 6);
        breakpointPane.add(breakpointList, 1);
        breakpointPane.add(bpInfoLabel, 0);
        breakpointPane.add(bpEdit, 0);
        breakpointPane.add(bpEdit2, 0);
        breakpointPane.add(catchRow, 0);

        threadsPane = new Box("column", 6);
        threadsPane.add(threadInfoLabel, 0);
        threadsPane.add(threadList, 1);

        stackPane = new Box("column", 6);
        stackPane.add(stackList, 1);

        tabStrip = new Tabs(0, 0,
                List.of("Locals", "Watch", "Breakpoints", "Threads", "Stack"),
                activeTab, idx -> {
                    activeTab = idx;
                    refreshWidgets();
                    if (host != null) host.repaint();
                });
        tabStrip.style("width", "100%");

        Box tabHost = new Box("column", 6);
        // Preorder follows the old panel order (breakpoints, watch, locals), so
        // input indexes used by older clients stay stable; only one pane is shown.
        tabHost.add(breakpointPane, 1);
        tabHost.add(watchPane, 1);
        tabHost.add(localsPane, 1);
        tabHost.add(threadsPane, 1);
        tabHost.add(stackPane, 1);

        Box launchSummaryRow = new Box("row", 6);
        launchSummaryRow.add(programInfoLabel, 2);
        launchSummaryRow.add(new Button(0, 0, "Edit", this::toggleLaunchEdit), 0);

        launchEditPane = new Box("column", 6);
        launchEditPane.add(argsRow, 0);
        launchEditPane.add(envRow, 0);
        launchEditPane.add(cwdRow, 0);

        Box consoleRow = new Box("row", 6);
        consoleRow.add(new Label(0, 0, "console:"), 0);
        consoleRow.add(consoleFilterField, 2);
        consoleRow.add(new Label(0, 0, "filter (substring)"), 0);
        consoleRow.add(clearBtn, 0);

        // Preorder decides wire ids and DOM order (stdin stays the fifth input);
        // CSS order puts the launch editor back under its summary row.
        launchSummaryRow.style("order", "1");
        launchEditPane.style("order", "2");
        tabStrip.style("order", "3");
        tabHost.style("order", "4");
        ioRow.style("order", "5");
        consoleRow.style("order", "6");
        consoleBlock.style("order", "7");

        root.add(statusLabel, 0);
        root.add(detailLabel, 0);
        root.add(row1, 0);
        root.add(row2, 0);
        root.add(launchSummaryRow, 0);
        root.add(tabStrip, 0);
        root.add(tabHost, 3);
        root.add(ioRow, 0);
        root.add(launchEditPane, 0);
        root.add(consoleRow, 0);
        root.add(consoleBlock, 2);

        store.addListener(structureListener);
        store.addStateListener(stateListener);
        DebugSettingsStore.INSTANCE.addListener(settingsListener);
        WatchStore.INSTANCE.addListener(watchStoreListener);
        reloadProgramSettings();
        reloadWatches();
        refreshWidgets();
    }

    @Override
    public void beforeDescribe() {
        refreshWidgets();
    }

    @Override
    public void unmount() {
        store.removeListener(structureListener);
        store.removeStateListener(stateListener);
        DebugSettingsStore.INSTANCE.removeListener(settingsListener);
        WatchStore.INSTANCE.removeListener(watchStoreListener);
        stopGdb();
    }

    // --------------------------------------------------------------- controls

    private void runAsync(Runnable r) {
        Thread t = new Thread(r, "rio-debug-action");
        t.setDaemon(true);
        t.start();
    }

    private void buildAndRun() {
        appendConsole("[build] compiling " + mainClass + " ...\n");
        status = "building";
        pushUpdate();
        String problem = toolchainProblemForBuild();
        if (problem != null) {
            status = "build failed";
            appendConsole("[build] FAILED:\n" + problem + "\n");
            toast("build failed", "error");
            pushUpdate();
            return;
        }
        String binary;
        try {
            binary = compile();
        } catch (BuildException e) {
            status = "build failed";
            appendConsole("[build] FAILED:\n" + e.getMessage() + "\n");
            toast("build failed", "error");
            pushUpdate();
            return;
        }
        binaryPath = binary;
        appendConsole("[build] ok: " + binary + "\n[gdb] launching ...\n");
        startGdb(binary);
    }

    private void startGdb(String binary) {
        stopGdb();
        String problem = toolchainProblemForDebug();
        if (problem != null) {
            status = "gdb launch failed";
            appendConsole("[gdb] " + problem + "\n");
            toast("gdb missing", "error");
            pushUpdate();
            return;
        }
        String fifo = createStdinFifo();
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(tc.gdb);
            cmd.add("--interpreter=mi2");
            cmd.add("--nx");
            cmd.add("-iex"); cmd.add("set debuginfod enabled off");
            cmd.add("-iex"); cmd.add("set print elements 0");
            cmd.add("-iex"); cmd.add("set max-value-size unlimited");
            String helper = GdbMi.helperPath();
            if (helper != null && !helper.isEmpty()) {
                // -x takes the file as its own argv token, so paths with spaces need no quoting.
                cmd.add("-x"); cmd.add(helper);
            }
            cmd.add(binary);
            gdb = new GdbMi(cmd, new GdbMi.Listener() {
                @Override public void onStopped(GdbMi.Stop s) { handleStop(s); }
                @Override public void onRunning() {
                    status = "running"; stopLoc = ""; stopDetail = elapsedText();
                    invalidateWatchValues();
                    pushLine("", -1); clearInline(); pushUpdate();
                }
                @Override public void onExited(String detail) {
                    steppingInto = false; userFrameBudget = 0;
                    status = "exited (" + detail + ")"; stopLoc = ""; stopDetail = "";
                    stopFile = ""; stopLine = -1;
                    frames = new ArrayList<>(); rootNodes = new ArrayList<>(); threads = new ArrayList<>();
                    invalidateWatchValues();
                    pushLine("", -1); clearInline(); appendConsole("[gdb] " + detail + "\n"); pushUpdate();
                }
                @Override public void onConsole(String text) { appendConsole(text); pushUpdate(); }
                @Override public void onGdbLog(String text) { appendConsole(text); pushUpdate(); }
                @Override public void onProgramOutput(String text) { appendConsole(text); pushUpdate(); }
                @Override public void onError(String msg) {
                    steppingInto = false; userFrameBudget = 0;
                    appendConsole("[gdb error] " + msg + "\n"); pushUpdate();
                }
                @Override public void onData() { pushUpdate(); }
                @Override public void onBreakpointChanged(GdbMi.BreakpointInfo info) {
                    handleBpChanged(info);
                }
            });
        } catch (IOException e) {
            status = "gdb launch failed";
            appendConsole("[gdb] cannot start: " + e.getMessage() + "\n");
            pushUpdate();
            return;
        }
        gdb.awaitReady(5000);
        gdb.send("-gdb-set mi-async on");
        startedAt = System.currentTimeMillis();
        applyBreakpoints();
        applyRuntimeSettings(gdb);
        status = "starting";
        if (fifo != null && !fifo.isEmpty()) {
            stdinFifo = fifo;
            openStdinWriter(fifo);
            gdb.runWithStdin(fifo, programArgs());
        } else {
            gdb.run();
        }
        pushUpdate();
    }

    private void stopGdb() {
        closeStdin();
        if (gdb != null) {
            gdb.quit();
            gdb = null;
        }
        synchronized (gdbNumbers) { gdbNumbers.clear(); }
        store.clearGdbState();
        frames = new ArrayList<>();
        rootNodes = new ArrayList<>();
        threads = new ArrayList<>();
        catchThrowNumber = -1;
        catchThrow = false;
        catchSigsegv = false;
    }

    private void onBreakpointsChanged() {
        if (gdb != null && gdb.alive()) {
            if (applyingBreakpoints.compareAndSet(false, true)) {
                runAsync(() -> {
                    try { applyBreakpoints(); }
                    finally { applyingBreakpoints.set(false); }
                });
            }
        }
        pushUpdate();
    }

    /** Delete and re-create every gdb breakpoint from the shared store. Background thread only. */
    private void applyBreakpoints() {
        synchronized (bpLock) {
            GdbMi g = gdb;
            if (g == null || !g.alive()) return;
            g.breakDeleteAll();
            synchronized (gdbNumbers) { gdbNumbers.clear(); }
            store.clearGdbState();
            for (BreakpointStore.Breakpoint bp : store.all()) {
                if (gdb != g) return;
                GdbMi.Reply r = g.breakInsert(store.diskPath(bp.path), bp.line);
                GdbMi.BreakpointInfo info = GdbMi.singleBreakpoint(r);
                if (info == null) {
                    appendConsole("[gdb] breakpoint " + bp.path + ":" + bp.line
                            + " not accepted: " + r.msg() + "\n");
                    continue;
                }
                int number = info.number;
                bp.gdbNumber = number;
                synchronized (gdbNumbers) { gdbNumbers.put(number, bp); }
                if (!bp.condition.isEmpty()) g.breakCondition(number, bp.condition);
                if (!bp.logMessage.isEmpty()) {
                    g.breakCommands(number, logpointCommand(bp.logMessage), "continue");
                }
                if (!bp.enabled) g.breakDisable(number);
                store.applyGdbState(bp.path, bp.line, number, info.verified, info.hitCount,
                        info.condition);
            }
            pushUpdate();
        }
    }

    private static String logpointCommand(String message) {
        String msg = message.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n");
        return "printf \"%s\\n\", \"" + msg + "\"";
    }

    private void handleBpChanged(GdbMi.BreakpointInfo info) {
        if (info.number <= 0) return;
        BreakpointStore.Breakpoint bp;
        synchronized (gdbNumbers) { bp = gdbNumbers.get(info.number); }
        if (bp == null) return;
        store.applyGdbState(bp.path, bp.line, info.number, info.verified, info.hitCount, info.condition);
    }

    private void handleStop(GdbMi.Stop s) {
        // Step Into should not strand the user in the C runtime (e.g. mini_alloc_class):
        // finish those frames automatically until a .java frame is reached.
        if (steppingInto && userFrameBudget > 0) {
            userFrameBudget--;
            if (!isUserFrame(s) && !isRootFrame(s)) {
                appendConsole("[gdb] step into: skipped runtime frame " + describeStop(s) + "\n");
                if (gdb != null && gdb.alive()) { gdb.send("-exec-finish"); return; }
            }
        }
        steppingInto = false;
        userFrameBudget = 0;
        selectedFrame = 0;
        status = "stopped";
        stopLoc = describeStop(s);
        stopDetail = stopDetail(s);
        stopFile = s.fullname.isEmpty() ? s.file : s.fullname;
        stopLine = s.line;
        invalidateWatchValues();
        appendConsole("[stopped] " + s.reason + " at " + stopLoc
                + (stopDetail.isEmpty() ? "" : "  (" + stopDetail + ")") + "\n");
        pushLine(stopFile, s.line);
        // Requests must not run on gdb's reader thread; schedule the inspection refresh.
        runAsync(this::refreshInspect);
        pushUpdate();
    }

    /** Ask gdb for frames, variables, threads and watches. Background thread only. */
    private void refreshInspect() {
        GdbMi g = gdb;
        if (g == null || !g.alive() || !isStopped()) return;
        int frame = selectedFrame;
        if (frame != 0) g.selectFrame(frame);
        List<GdbMi.Frame> fs = g.stack();
        GdbMi.Reply vr = g.request("-stack-list-variables --all-values", 5000);
        List<GdbMi.Var> roots = GdbMi.varsOf(vr);
        List<VarNode> old;
        Map<String, VarNode> oldByKey;
        synchronized (nodeByKey) {
            old = new ArrayList<>(rootNodes);
            oldByKey = new HashMap<>(nodeByKey);
            nodeByKey.clear();
        }
        for (VarNode n : old) if (n.gdbName != null && !n.gdbName.isEmpty()) g.varDelete(n.gdbName);
        List<VarNode> next = new ArrayList<>();
        Set<String> used = new HashSet<>();
        for (GdbMi.Var v : roots) {
            GdbMi.Reply cr = g.varCreate("-", -1, v.name);
            GdbMi.Var created = GdbMi.varOf(cr);
            VarNode node = created == null
                    ? new VarNode("", v.name, v.value, v.type, 0, 0)
                    : new VarNode(created.name, v.name, created.value, created.type,
                            created.numChild, 0);
            node.key = uniqueKey("v:" + v.name, used);
            applyRioInfo(g, node);
            restoreState(g, node, oldByKey.get(node.key));
            next.add(node);
        }
        GdbMi.Reply tr = g.threadInfo();
        List<GdbMi.ThreadInfo> ts = GdbMi.threadsOf(tr);

        synchronized (nodeByKey) { indexTree(nodeByKey, next); }
        frames = fs;
        rootNodes = next;
        threads = ts;
        evaluateWatches(g);
        String inline = inlineValuesForCard();
        pushInline(inline);
        pushUpdate();
    }

    /** Give a re-created node the expansion state of its previous incarnation. */
    private static void restoreState(GdbMi g, VarNode fresh, VarNode old) {
        if (old == null) return;
        fresh.expanded = old.expanded;
        fresh.loaded = old.loaded;
        if (!fresh.expanded || !fresh.loaded || !fresh.expandable() || fresh.ptr.isEmpty()) return;
        List<VarNode> kids = buildRioChildren(g, fresh);
        fresh.children = kids;
        Map<String, VarNode> oldKids = new HashMap<>();
        for (VarNode k : old.children) oldKids.put(k.key, k);
        for (VarNode k : kids) restoreState(g, k, oldKids.get(k.key));
    }

    private static void indexTree(Map<String, VarNode> map, List<VarNode> nodes) {
        for (VarNode n : nodes) {
            map.put(n.key, n);
            indexTree(map, n.children);
        }
    }

    /** Stable keys (by expression path) so refresh keeps the tree open. */
    private static String uniqueKey(String base, Set<String> used) {
        String key = base;
        int n = 2;
        while (!used.add(key)) key = base + "#" + (n++);
        return key;
    }

    /** Replace a raw pointer value with the runtime class/toString-style rendering. */
    private static void applyRioInfo(GdbMi g, VarNode node) {
        if (g == null || node == null || !GdbMi.pointerValue(node.value)) return;
        GdbMi.RioInfo info = g.rioInfo(node.value);
        if (info == null) return;
        node.ptr = node.value;
        node.className = info.className;
        node.kind = info.kind;
        node.value = renderInfo(info);
    }

    private static String renderInfo(GdbMi.RioInfo info) {
        if (info == null) return "";
        String rendered = info.rendered.isEmpty() ? "null" : info.rendered;
        if ("string".equals(info.kind) && !info.className.isEmpty()) {
            return info.className + " " + rendered;
        }
        return rendered;
    }

    private static final class VarNode {
        final String gdbName, expr, type;
        final int numChild, depth;
        String value;
        String key;
        String className = "";
        String kind = "";
        String ptr = "";
        String editExpr = "";
        boolean expanded;
        boolean loaded;
        List<VarNode> children = new ArrayList<>();

        VarNode(String gdbName, String expr, String value, String type, int numChild, int depth) {
            this.gdbName = gdbName == null ? "" : gdbName;
            this.expr = expr == null ? "" : expr;
            this.value = value == null ? "" : value;
            this.type = type == null ? "" : type;
            this.numChild = numChild;
            this.depth = depth;
        }

        boolean expandable() {
            return "object".equals(kind) || "array".equals(kind);
        }

        /** Primitive values we can write back through {@code -var-assign} or {@code set var}. */
        boolean editable() {
            return className.isEmpty() && !expandable()
                    && (kind.isEmpty() || "prim".equals(kind))
                    && (!gdbName.isEmpty() || !editExpr.isEmpty());
        }

        String displayValue() {
            if (value == null || value.isEmpty()) return "?";
            return value;
        }
    }

    private void onLocalSelected(String key) {
        VarNode node;
        synchronized (nodeByKey) { node = nodeByKey.get(key); }
        if (node == null) return;
        if (node.editable()) setEditTarget(node);
        else clearEditTarget();
        if (node.expandable()) {
            loadRioChildren(node);
            return;
        }
        if (node.numChild <= 0 && node.children.isEmpty()) return;
        if (node.loaded) {
            node.expanded = !node.expanded;
            pushUpdate();
            return;
        }
        GdbMi g = gdb;
        if (g == null || !g.alive()) return;
        runAsync(() -> {
            GdbMi.Reply r = g.varListChildren(node.gdbName, true);
            List<VarNode> kids = new ArrayList<>();
            Set<String> used = new HashSet<>();
            int seq = 0;
            for (GdbMi.VarChild c : GdbMi.varChildrenOf(r)) {
                VarNode n = new VarNode(c.name, c.exp, c.value, c.type, c.numChild, node.depth + 1);
                n.key = uniqueKey(node.key + "/" + (c.exp.isEmpty() ? "#" + seq : c.exp), used);
                seq++;
                applyRioInfo(g, n);
                kids.add(n);
            }
            node.children = kids;
            node.loaded = true;
            node.expanded = true;
            synchronized (nodeByKey) { indexTree(nodeByKey, kids); }
            pushUpdate();
        });
    }

    /** Expand an object/array through the runtime descriptors instead of gdb's C view. */
    private void loadRioChildren(VarNode node) {
        if (node.loaded) {
            node.expanded = !node.expanded;
            pushUpdate();
            return;
        }
        GdbMi g = gdb;
        if (g == null || !g.alive()) return;
        runAsync(() -> {
            List<VarNode> kids = buildRioChildren(g, node);
            node.children = kids;
            node.loaded = true;
            node.expanded = true;
            synchronized (nodeByKey) { indexTree(nodeByKey, kids); }
            pushUpdate();
        });
    }

    /** Descriptor-driven children; values are fresh, keys stay stable across refreshes. */
    private static List<VarNode> buildRioChildren(GdbMi g, VarNode parent) {
        List<VarNode> kids = new ArrayList<>();
        if (g == null || parent.ptr.isEmpty()) return kids;
        Set<String> used = new HashSet<>();
        int seq = 0;
        for (GdbMi.RioField f : g.rioFields(parent.ptr)) {
            String type = f.type == null ? "" : f.type;
            String kind = f.kind.isEmpty()
                    ? (type.startsWith("[") ? "array" : type.startsWith("L") ? "object" : "prim")
                    : ("obj".equals(f.kind) ? "object" : f.kind);
            VarNode n = new VarNode("", f.name, f.value, prettyType(type), 0, parent.depth + 1);
            n.key = uniqueKey(parent.key + "/" + (f.name.isEmpty() ? "#" + seq : f.name), used);
            seq++;
            n.className = "object".equals(kind) ? f.className : "";
            n.kind = kind;
            n.ptr = f.ptr;
            if ("prim".equals(kind) && f.offset >= 0) {
                n.editExpr = scalarLValue(type, parent.ptr, f.offset);
            }
            if ("object".equals(kind) && "java.lang.String".equals(f.className)
                    && !f.value.isEmpty()) {
                n.value = f.className + " " + f.value;
            }
            kids.add(n);
        }
        return kids;
    }

    /** Source declaration of a runtime class, opened in the editor (read-only for corelib). */
    private void openClassSource(String className) {
        ClassSource cs = classSource;
        if (cs == null || className == null || className.isEmpty()) return;
        ClassSource.Decl decl = cs.resolveClass(className);
        if (decl == null) {
            toast("no source found for " + className, "error");
            appendConsole("[src] no source for " + className + "\n");
            pushUpdate();
            return;
        }
        appendConsole("[src] " + className + " -> " + decl.path + ":" + decl.line + "\n");
        if (host != null) host.revealFile(decl.path.toString(), decl.line);
        pushUpdate();
    }

    private void onLocalAction(String key, String op) {
        VarNode node;
        synchronized (nodeByKey) { node = nodeByKey.get(key); }
        if (node == null) return;
        if ("src".equals(op)) {
            openClassSource(node.className);
        } else if ("edit".equals(op)) {
            setEditTarget(node);
        } else if ("watch".equals(op)) {
            addWatchExpr(node.expr);
        }
    }

    /** Load a local into the inline editor row without expanding it. */
    private void setEditTarget(VarNode node) {
        selectedLocalKey = node.key;
        editBaseline = node.editable() ? node.value : "";
        if (editLabel != null) {
            editLabel.setText(node.editable() ? "set " + node.expr + ":" : "not editable: " + node.expr);
        }
        if (editValueField != null) {
            editValueField.setValue(editBaseline);
        }
        if (editSetBtn != null) editSetBtn.setEnabled(node.editable());
    }

    /** Hide the inline editor and forget the selected row. */
    private void clearEditTarget() {
        selectedLocalKey = "";
        editBaseline = "";
        if (editLabel != null) editLabel.setText("set value:");
        if (editValueField != null) editValueField.setValue("");
        if (editSetBtn != null) editSetBtn.setEnabled(false);
    }

    private void applyValueEdit() {
        String key = selectedLocalKey;
        VarNode node;
        synchronized (nodeByKey) { node = nodeByKey.get(key); }
        if (node == null || !node.editable()) {
            appendConsole("[assign] select a primitive local first\n");
            pushUpdate();
            return;
        }
        String raw = editValueField == null ? "" : editValueField.value().trim();
        if (raw.isEmpty()) {
            appendConsole("[assign] empty value\n");
            pushUpdate();
            return;
        }
        GdbMi g = gdb;
        if (g == null || !g.alive() || !isStopped()) {
            appendConsole("[assign] not stopped\n");
            pushUpdate();
            return;
        }
        final String value = gdbLiteral(raw);
        if (value == null) {
            appendConsole("[assign] " + node.expr + ": invalid value\n");
            pushUpdate();
            return;
        }
        final VarNode target = node;
        runAsync(() -> {
            GdbMi.Reply r = target.gdbName.isEmpty()
                    ? g.setVar(target.editExpr, value)
                    : g.varAssign(target.gdbName, value);
            if (r == null || !r.ok) {
                appendConsole("[assign] " + target.expr + ": "
                        + (r == null ? "gdb unavailable" : orEmpty(r.msg())) + "\n");
                pushUpdate();
                return;
            }
            appendConsole("[assign] " + target.expr + " = " + value + "\n");
            editBaseline = value;
            refreshInspect();
        });
    }

    /** C literal for a primitive assignment; accepts true/false, numbers and char literals. */
    private static String gdbLiteral(String raw) {
        String v = raw.trim();
        if ("true".equalsIgnoreCase(v)) return "1";
        if ("false".equalsIgnoreCase(v)) return "0";
        if (v.matches("[-+]?(0[xX][0-9a-fA-F]+|\\d+(?:\\.\\d+)?(?:[eE][-+]?\\d+)?|\\.\\d+(?:[eE][-+]?\\d+)?)")) {
            return v;
        }
        if (v.matches("'([^'\\\\]|\\\\.)'")) return v;
        return null;
    }

    /** Lvalue for a primitive field/element: *((int*)((char*)0x... + off)). */
    private static String scalarLValue(String type, String ptr, long offset) {
        String c = cTypeFor(type);
        if (c.isEmpty() || ptr == null || ptr.isEmpty() || !GdbMi.pointerValue(ptr)) return "";
        return "*((" + c + "*)((char*)" + ptr + " + " + offset + "))";
    }

    /** JVM descriptor or demangled array base -> the matching C type. */
    private static String cTypeFor(String type) {
        if (type == null) return "";
        switch (type) {
            case "Z": case "boolean": return "unsigned char";
            case "B": case "byte": return "signed char";
            case "C": case "char": return "unsigned short";
            case "S": case "short": return "short";
            case "I": case "int": return "int";
            case "J": case "long": return "long long";
            case "F": case "float": return "float";
            case "D": case "double": return "double";
            default: return "";
        }
    }

    // ------------------------------------------------------ launch settings

    /** Push the saved args/env/cwd into gdb before {@code -exec-run}. */
    private void applyRuntimeSettings(GdbMi g) {
        if (g == null) return;
        DebugSettingsStore.Settings s = DebugSettingsStore.INSTANCE.get(projectDir, mainClass);
        if (!s.args.isEmpty()) {
            // The mini runtime treats options before a bare "--" as its own and hands
            // everything after it to main(String[]). Insert the separator unless the
            // user already added one (so runtime options still work: "--gc immix -- x").
            GdbMi.Reply r = g.request("-exec-arguments " + GdbMi.cquote(programArgs()), 4000);
            if (r != null && r.ok) appendConsole("[run] args: " + s.args + "\n");
            else appendConsole("[run] args failed: " + replyError(r) + "\n");
        }
        for (String[] kv : envPairs(s.env)) {
            GdbMi.Reply r = g.request("-interpreter-exec console "
                    + GdbMi.cquote("set environment " + kv[0] + " " + kv[1]), 4000);
            if (r != null && r.ok) appendConsole("[run] env " + kv[0] + "=" + kv[1] + "\n");
            else appendConsole("[run] env " + kv[0] + " failed: " + replyError(r) + "\n");
        }
        Path cwd = resolveCwd(s.cwd);
        if (cwd != null) {
            GdbMi.Reply r = g.request("-environment-cd " + GdbMi.cquote(cwd.toString()), 4000);
            if (r != null && r.ok) appendConsole("[run] cwd: " + cwd + "\n");
            else appendConsole("[run] cwd failed: " + replyError(r) + "\n");
        }
    }

    private static String replyError(GdbMi.Reply r) {
        return r == null ? "gdb unavailable" : orEmpty(r.msg());
    }

    /** True when the argument string already has the runtime/program "--" split. */
    private static boolean hasArgSeparator(String raw) {
        if (raw == null) return false;
        for (String tok : raw.trim().split("\\s+")) {
            if ("--".equals(tok)) return true;
        }
        return false;
    }

    /** Command-line argv for the inferior, with the runtime's "--" separator when needed. */
    private String programArgs() {
        String raw = DebugSettingsStore.INSTANCE.get(projectDir, mainClass).args;
        if (raw.isEmpty()) return "";
        return hasArgSeparator(raw) ? raw : "-- " + raw;
    }

    private void applyProgramSettings() {
        if (argsField == null) return;
        String args = argsField.value().trim();
        String env = envField.value().trim();
        String cwd = cwdField.value().trim();
        DebugSettingsStore.INSTANCE.set(projectDir, mainClass, args, env, cwd);
        int bad = invalidEnvCount(env);
        StringBuilder saved = new StringBuilder("[run] settings saved");
        if (!args.isEmpty()) saved.append("  args=\"").append(args).append('"');
        saved.append("  env=").append(envPairs(env).size()).append(" var(s)");
        saved.append("  cwd=").append(cwd.isEmpty() ? "project dir" : cwd).append('\n');
        appendConsole(saved.toString());
        if (bad > 0) {
            appendConsole("[run] " + bad + " invalid env entr" + (bad == 1 ? "y" : "ies")
                    + " ignored (use K=V;K2=V2)\n");
        }
        if (gdb != null && gdb.alive()) {
            appendConsole("[run] applies on the next Build & Run / Restart\n");
        }
        launchEditing = false;
        reloadProgramSettings();
        pushUpdate();
    }

    /** Show/hide the args/env/cwd editor behind the one-line launch summary. */
    private void toggleLaunchEdit() {
        launchEditing = !launchEditing;
        reloadProgramSettings();
        pushUpdate();
    }

    private void onProgramSettingsChanged() {
        reloadProgramSettings();
        pushUpdate();
    }

    private void reloadProgramSettings() {
        DebugSettingsStore.Settings s = DebugSettingsStore.INSTANCE.get(projectDir, mainClass);
        if (argsField != null) argsField.setValue(s.args);
        if (envField != null) envField.setValue(s.env);
        if (cwdField != null) cwdField.setValue(s.cwd);
        if (programInfoLabel != null) {
            programInfoLabel.setText("saved  args: " + (s.args.isEmpty() ? "(none)" : s.args)
                    + "  ·  env: " + envPairs(s.env).size()
                    + "  ·  cwd: " + (s.cwd.isEmpty() ? "project dir" : s.cwd));
        }
    }

    /** "K=V;K2=V2" -> pairs; blank and malformed entries are skipped. */
    private static List<String[]> envPairs(String raw) {
        List<String[]> out = new ArrayList<>();
        if (raw == null) return out;
        for (String part : raw.split("[;\\n]")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            int eq = p.indexOf('=');
            if (eq <= 0) continue;
            String k = p.substring(0, eq).trim();
            if (!k.matches("[A-Za-z_][A-Za-z0-9_]*")) continue;
            out.add(new String[]{k, p.substring(eq + 1).trim()});
        }
        return out;
    }

    private static int invalidEnvCount(String raw) {
        if (raw == null) return 0;
        int n = 0;
        for (String part : raw.split("[;\\n]")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            int eq = p.indexOf('=');
            if (eq <= 0) { n++; continue; }
            String k = p.substring(0, eq).trim();
            if (!k.matches("[A-Za-z_][A-Za-z0-9_]*")) n++;
        }
        return n;
    }

    /** Blank cwd means the project directory; missing directories fall back there too. */
    private Path resolveCwd(String raw) {
        Path base = projectDir;
        if (base == null) return null;
        Path baseAbs = base.toAbsolutePath().normalize();
        String c = raw == null ? "" : raw.trim();
        Path p = baseAbs;
        if (!c.isEmpty()) {
            if (c.equals("~") || c.startsWith("~/")) {
                c = System.getProperty("user.home", "") + c.substring(1);
            }
            try {
                Path given = Path.of(c);
                p = (given.isAbsolute() ? given : baseAbs.resolve(given)).toAbsolutePath().normalize();
            } catch (RuntimeException e) {
                p = baseAbs;
            }
        }
        if (!Files.isDirectory(p)) {
            appendConsole("[run] cwd not a directory: " + p + " (using " + baseAbs + ")\n");
            return baseAbs;
        }
        return p;
    }

    private static boolean isUserFrame(GdbMi.Stop s) {
        return s.file != null && s.file.endsWith(".java");
    }

    /** Frames with no caller to finish back to. */
    private static boolean isRootFrame(GdbMi.Stop s) {
        return "main".equals(s.func) || "__libc_start_main".equals(s.func);
    }

    private static String describeStop(GdbMi.Stop s) {
        String where = s.file == null || s.file.isEmpty() ? s.func : simpleName(s.file) + ":" + s.line;
        return where;
    }

    private String stopDetail(GdbMi.Stop s) {
        StringBuilder sb = new StringBuilder();
        if (s.reason.startsWith("breakpoint-hit")) {
            sb.append(s.bkptno > 0 ? "breakpoint #" + s.bkptno : "breakpoint");
        } else if (s.reason.startsWith("end-stepping") || s.reason.startsWith("end-stepping-range")) {
            sb.append("step complete");
        } else if (s.reason.startsWith("signal")) {
            sb.append("signal ").append(s.signal.isEmpty() ? "?" : s.signal);
            if (!s.signalMeaning.isEmpty()) sb.append(" (").append(s.signalMeaning).append(')');
        } else if (s.reason.startsWith("function-finished")) {
            sb.append("returned from ").append(demangle(s.func));
        } else {
            sb.append(s.reason);
        }
        if (s.threadId > 0) sb.append("  ·  thread ").append(s.threadId);
        String elapsed = elapsedText();
        if (!elapsed.isEmpty()) sb.append("  ·  ").append(elapsed);
        return sb.toString();
    }

    private String elapsedText() {
        if (startedAt <= 0) return "";
        long ms = System.currentTimeMillis() - startedAt;
        return String.format(Locale.ROOT, "%.1fs", ms / 1000.0);
    }

    private void doContinue() {
        if (requireStopped("continue")) { steppingInto = false; gdb.cont(); }
    }

    private void doPause() {
        GdbMi g = gdb;
        if (g == null || !g.alive() || isStopped()) {
            appendConsole("[gdb] pause ignored: debuggee is not running\n");
            pushUpdate();
            return;
        }
        status = "pausing";
        appendConsole("[gdb] interrupting ...\n");
        g.interrupt();
        pushUpdate();
    }

    private void doStep() {
        if (!requireStopped("step into")) return;
        steppingInto = true;
        userFrameBudget = MAX_USER_FRAME_SKIPS;
        gdb.stepInto();
    }

    private void doNext()     { if (requireStopped("next")) { steppingInto = false; gdb.stepOver(); } }
    private void doStepOut()  { if (requireStopped("step out")) { steppingInto = false; gdb.stepOut(); } }

    private void doRestart() {
        final String binary = binaryPath;
        if (binary == null || binary.isEmpty()) {
            runAsync(this::buildAndRun);
            return;
        }
        appendConsole("[gdb] restarting " + simpleName(binary) + " ...\n");
        runAsync(() -> {
            stopGdb();
            startGdb(binary);
        });
    }

    private void doStop() {
        steppingInto = false;
        userFrameBudget = 0;
        stopGdb();
        status = "idle"; stopLoc = ""; stopDetail = ""; stopFile = ""; stopLine = -1;
        pushLine("", -1);
        clearInline();
        appendConsole("[gdb] stopped by user\n");
        pushUpdate();
    }

    /** Step/continue commands are only valid while the debuggee is stopped and gdb is alive. */
    private boolean isStopped() {
        return gdb != null && gdb.alive() && status.startsWith("stopped");
    }

    private boolean requireStopped(String action) {
        if (isStopped()) return true;
        String state = gdb == null || !gdb.alive() ? "not running" : status;
        appendConsole("[gdb] " + action + " ignored: debuggee is not stopped (status: " + state + ")\n");
        pushUpdate();
        return false;
    }

    private void pushLine(String file, int line) {
        if (lineListener != null) lineListener.onDebugLine(file, line);
    }

    // --------------------------------------------------------------- inspection

    private void selectFrame(int level) {
        selectedFrame = level;
        GdbMi.Frame frame = null;
        for (GdbMi.Frame f : frames) {
            if (f.level == level) { frame = f; break; }
        }
        if (frame != null && frame.line > 0 && (!frame.file.isEmpty() || (frame.fullname != null && !frame.fullname.isEmpty()))) {
            String path = resolveFrameSource(frame);
            if (path == null || path.isEmpty()) {
                toast("source not found for " + simpleName(frame.file.isEmpty() ? frame.fullname : frame.file), "warn");
            } else if (host != null) {
                host.revealFile(path, frame.line);
                stopFile = path;
                stopLine = frame.line;
                pushLine(path, frame.line);
                pushInline(inlineValuesForCard());
            }
        } else if (frame != null && (frame.file == null || frame.file.isEmpty()) && (frame.fullname == null || frame.fullname.isEmpty())) {
            toast("no source location for frame #" + level, "info");
        }
        GdbMi g = gdb;
        if (g != null && g.alive()) runAsync(this::refreshInspect);
        pushUpdate();
    }

    private String resolveFrameSource(GdbMi.Frame frame) {
        if (frame == null) return null;
        java.util.LinkedHashSet<String> candidates = new java.util.LinkedHashSet<>();
        addFrameCandidate(candidates, frame.fullname);
        addFrameCandidate(candidates, frame.file);
        // relative names from gdb are often relative to the build/project dir
        if (frame.file != null && !frame.file.isEmpty() && !frame.file.startsWith("/")) {
            if (projectDir != null) {
                addFrameCandidate(candidates, projectDir.resolve(frame.file).toString());
                addFrameCandidate(candidates, projectDir.resolve("src").resolve(frame.file).toString());
            }
        }
        for (String c : candidates) {
            if (Files.isRegularFile(Path.of(c))) return Path.of(c).toAbsolutePath().normalize().toString();
        }
        String needle = frame.file == null || frame.file.isEmpty() ? frame.fullname : frame.file;
        String base = simpleName(needle);
        if (base == null || base.isEmpty()) return null;
        // search common source roots (workspace/project/corelib/kava src)
        java.util.List<Path> roots = new java.util.ArrayList<>();
        if (projectDir != null) {
            roots.add(projectDir);
            roots.add(projectDir.resolve("src"));
        }
        if (tc != null) {
            if (tc.corelib != null && !tc.corelib.isEmpty()) roots.add(Path.of(tc.corelib));
            if (tc.kavaRoot != null && !tc.kavaRoot.isEmpty()) {
                roots.add(Path.of(tc.kavaRoot, "corelib", "src"));
                roots.add(Path.of(tc.kavaRoot, "src"));
                roots.add(Path.of(tc.kavaRoot));
            }
        }
        for (Path root : roots) {
            String found = findSourceFile(root, base, needle);
            if (found != null) return found;
        }
        return null;
    }

    private static void addFrameCandidate(java.util.Set<String> out, String path) {
        if (path == null) return;
        String p = path.trim();
        if (p.isEmpty()) return;
        out.add(p);
    }

    private static String findSourceFile(Path root, String baseName, String tailHint) {
        if (root == null || !Files.isDirectory(root)) return null;
        String hint = tailHint == null ? "" : tailHint.replace('\\', '/');
        String best = null;
        try (java.util.stream.Stream<Path> walk = Files.walk(root, 10)) {
            for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                String name = p.getFileName() == null ? "" : p.getFileName().toString();
                if (!name.equals(baseName)) continue;
                String norm = p.toAbsolutePath().normalize().toString().replace('\\', '/');
                if (!hint.isEmpty() && (norm.endsWith(hint) || hint.endsWith(name))) return norm;
                if (best == null) best = norm;
                // prefer src/ paths
                if (best != null && !best.contains("/src/") && norm.contains("/src/")) best = norm;
            }
        } catch (Exception ignored) { }
        return best;
    }

    private void selectThread(int id) {
        GdbMi g = gdb;
        if (g == null || !g.alive() || id <= 0) return;
        runAsync(() -> {
            g.threadSelect(id);
            selectedFrame = 0;
            refreshInspect();
        });
        pushUpdate();
    }

    /** Insert a temporary breakpoint on {@code path:line} and continue. Requires a stopped session. */
    public void runToCursor(String path, int line) {
        if (gdb == null || !gdb.alive() || !isStopped()) {
            toast("run to cursor needs a stopped debug session", "error");
            return;
        }
        if (path == null || path.isEmpty() || line <= 0) return;
        final String disk = store.diskPath(path);
        appendConsole("[gdb] run to " + simpleName(disk) + ":" + line + "\n");
        runAsync(() -> {
            GdbMi g = gdb;
            if (g == null || !g.alive()) return;
            GdbMi.Reply r = g.breakInsertTemp(disk, line);
            if (!r.ok) {
                appendConsole("[gdb error] run to cursor: " + r.msg() + "\n");
                pushUpdate();
                return;
            }
            g.cont();
        });
    }

    // --------------------------------------------------------------- evaluate / watch

    /** Value of an expression for a hover tooltip; null when not stopped. */
    public String evaluateHover(String expr) {
        if (expr == null || expr.trim().isEmpty()) return null;
        GdbMi g = gdb;
        if (g == null || !g.alive() || !isStopped()) return null;
        GdbMi.Reply r = g.dataEvaluate(expr.trim());
        if (r == null || !r.ok) return null;
        return displayValue(g, orEmpty(r.map.str("value")));
    }

    private static String displayValue(GdbMi g, String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if (g == null || !GdbMi.pointerValue(raw)) return raw;
        GdbMi.RioInfo info = g.rioInfo(raw);
        return info == null ? raw : renderInfo(info);
    }

    private void evaluateWatch() {
        String expr = watchField == null ? "" : watchField.value().trim();
        if (expr.isEmpty()) return;
        evaluateExprAsync(expr);
    }

    private void evaluateExprAsync(String expr) {
        GdbMi g = gdb;
        if (g == null || !g.alive() || !isStopped()) {
            watchResult.setText("not stopped");
            return;
        }
        runAsync(() -> {
            String out = evaluateWatchValue(g, expr);
            watchResult.setText(expr + " = " + out);
            appendConsole("[eval] " + expr + " = " + out + "\n");
            pushUpdate();
        });
    }

    /** Evaluate one watch expression and remember its rendered value and class. */
    private String evaluateWatchValue(GdbMi g, String expr) {
        GdbMi.Reply r = g.dataEvaluate(expr);
        if (r == null || !r.ok) {
            String msg = r == null ? "gdb unavailable" : orEmpty(r.msg());
            watchValues.put(expr, msg);
            watchClass.remove(expr);
            return msg;
        }
        String raw = orEmpty(r.map.str("value"));
        String rendered = displayValue(g, raw);
        watchValues.put(expr, rendered);
        String cls = "";
        if (GdbMi.pointerValue(raw)) {
            GdbMi.RioInfo info = g.rioInfo(raw);
            if (info != null) cls = info.className;
        }
        if (cls.isEmpty()) watchClass.remove(expr);
        else watchClass.put(expr, cls);
        return rendered;
    }

    private void addWatch() {
        String expr = watchField == null ? "" : watchField.value().trim();
        if (expr.isEmpty()) return;
        addWatchExpr(expr);
    }

    private void addWatchExpr(String expr) {
        String e = expr == null ? "" : expr.trim();
        if (e.isEmpty()) return;
        synchronized (watches) { if (!watches.contains(e)) watches.add(e); }
        WatchStore.INSTANCE.add(projectDir, mainClass, e);
        evaluateExprAsync(e);
        pushUpdate();
    }

    private void clearWatches() {
        synchronized (watches) { watches.clear(); }
        watchValues.clear();
        watchClass.clear();
        WatchStore.INSTANCE.clear(projectDir, mainClass);
        if (watchResult != null) watchResult.setText("");
        pushUpdate();
    }

    private void onWatchStoreChanged() {
        reloadWatches();
        pushUpdate();
    }

    /** Replace the in-memory list with the persisted one for this project. */
    private void reloadWatches() {
        List<String> saved = WatchStore.INSTANCE.list(projectDir, mainClass);
        synchronized (watches) {
            watches.clear();
            watches.addAll(saved);
        }
    }

    /** Watches belong to the stopped frame; drop rendered values when it moves. */
    private void invalidateWatchValues() {
        watchValues.clear();
        watchClass.clear();
    }

    private void evaluateWatches(GdbMi g) {
        List<String> copy;
        synchronized (watches) { copy = new ArrayList<>(watches); }
        for (String expr : copy) evaluateWatchValue(g, expr);
    }

    // --------------------------------------------------------------- breakpoint panel

    private void onBreakpointSelected(String key) {
        selectedBpKey = key;
        BreakpointStore.Breakpoint bp = bpFromKey(key);
        if (bp == null) return;
        conditionField.setValue(bp.condition);
        logField.setValue(bp.logMessage);
        if (host != null) host.revealFile(store.diskPath(bp.path), bp.line);
        pushUpdate();
    }

    private void onBreakpointAction(String key, String op) {
        BreakpointStore.Breakpoint bp = bpFromKey(key);
        if (bp == null) return;
        switch (op) {
            case "toggle": store.setEnabled(bp.path, bp.line, !bp.enabled); break;
            case "remove": store.remove(bp.path, bp.line); break;
            case "cond":
            case "log":
                selectedBpKey = key;
                conditionField.setValue(bp.condition);
                logField.setValue(bp.logMessage);
                break;
            default: break;
        }
        pushUpdate();
    }

    private void applyCondition() {
        BreakpointStore.Breakpoint bp = bpFromKey(selectedBpKey);
        if (bp == null) { toast("select a breakpoint first", "error"); return; }
        store.setCondition(bp.path, bp.line, conditionField.value());
        appendConsole("[bp] condition for " + simpleName(bp.path) + ":" + bp.line
                + " = " + conditionField.value() + "\n");
        pushUpdate();
    }

    private void applyLogMessage() {
        BreakpointStore.Breakpoint bp = bpFromKey(selectedBpKey);
        if (bp == null) { toast("select a breakpoint first", "error"); return; }
        store.setLogMessage(bp.path, bp.line, logField.value());
        appendConsole("[bp] log message for " + simpleName(bp.path) + ":" + bp.line
                + " = " + logField.value() + "\n");
        pushUpdate();
    }

    private void toggleSelectedBreakpoint() {
        BreakpointStore.Breakpoint bp = bpFromKey(selectedBpKey);
        if (bp == null) { toast("select a breakpoint first", "error"); return; }
        store.setEnabled(bp.path, bp.line, !bp.enabled);
        pushUpdate();
    }

    private void removeSelectedBreakpoint() {
        BreakpointStore.Breakpoint bp = bpFromKey(selectedBpKey);
        if (bp == null) { toast("select a breakpoint first", "error"); return; }
        store.remove(bp.path, bp.line);
        selectedBpKey = "";
        pushUpdate();
    }

    private BreakpointStore.Breakpoint bpFromKey(String key) {
        if (key == null || key.isEmpty()) return null;
        int sep = key.lastIndexOf('#');
        if (sep <= 0) return null;
        int line;
        try { line = Integer.parseInt(key.substring(sep + 1)); } catch (NumberFormatException e) { return null; }
        return store.get(key.substring(0, sep), line);
    }

    private static String bpKey(BreakpointStore.Breakpoint bp) { return bp.path + "#" + bp.line; }

    // --------------------------------------------------------------- catchpoints

    private void toggleCatchThrow() {
        GdbMi g = gdb;
        if (g == null || !g.alive()) { toast("start a debug session first", "error"); return; }
        if (!catchThrow) {
            runAsync(() -> {
                GdbMi.Reply r = g.request("-catch-throw", 5000);
                GdbMi.BreakpointInfo info = GdbMi.singleBreakpoint(r);
                catchThrow = r.ok;
                catchThrowNumber = info == null ? -1 : info.number;
                appendConsole("[gdb] catch throw " + (r.ok ? "enabled" : "failed: " + r.msg()) + "\n");
                pushUpdate();
            });
        } else {
            final int number = catchThrowNumber;
            runAsync(() -> {
                if (number > 0) g.breakDelete(number);
                catchThrow = false;
                catchThrowNumber = -1;
                appendConsole("[gdb] catch throw disabled\n");
                pushUpdate();
            });
        }
    }

    private void toggleCatchSignal() {
        GdbMi g = gdb;
        if (g == null || !g.alive()) { toast("start a debug session first", "error"); return; }
        boolean on = !catchSigsegv;
        String cmd = on ? "handle SIGSEGV stop print" : "handle SIGSEGV nostop noprint";
        runAsync(() -> {
            g.request("-interpreter-exec console " + GdbMi.cquote(cmd), 5000);
            catchSigsegv = on;
            appendConsole("[gdb] " + cmd + "\n");
            pushUpdate();
        });
    }

    // --------------------------------------------------------------- stdin REPL

    private String createStdinFifo() {
        try {
            Path dir = (projectDir == null ? Path.of(".") : projectDir).resolve(".rio-debug");
            Files.createDirectories(dir);
            Path fifo = dir.resolve("stdin.fifo");
            Files.deleteIfExists(fifo);
            Process p = new ProcessBuilder("mkfifo", "-m", "600", fifo.toString())
                    .redirectErrorStream(true).start();
            if (!p.waitFor(3, TimeUnit.SECONDS) || p.exitValue() != 0) return "";
            return fifo.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private void openStdinWriter(String fifo) {
        Thread t = new Thread(() -> {
            try {
                FileOutputStream out = new FileOutputStream(fifo, true);
                stdinStream = out;
            } catch (IOException ignored) { }
        }, "rio-debug-stdin");
        t.setDaemon(true);
        t.start();
    }

    private void sendStdin() {
        String text = stdinField == null ? "" : stdinField.value();
        OutputStream out = stdinStream;
        if (out == null) {
            toast("inferior stdin is not connected", "error");
            return;
        }
        try {
            out.write((text + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            appendConsole("[stdin] " + text + "\n");
            stdinField.setValue("");
            pushUpdate();
        } catch (IOException e) {
            toast("stdin write failed: " + e.getMessage(), "error");
        }
    }

    /** Raw gdb command box: CLI by default, MI when the line starts with '-'. */
    private void sendGdbCommand() {
        String cmd = stdinField == null ? "" : stdinField.value().trim();
        if (cmd.isEmpty()) return;
        GdbMi g = gdb;
        if (g == null || !g.alive()) {
            appendConsole("[gdb] no live session\n");
            pushUpdate();
            return;
        }
        stdinField.setValue("");
        appendConsole("[gdb] > " + cmd + "\n");
        final boolean mi = cmd.startsWith("-");
        if (!mi) {
            // CLI output (and errors) stream back through the console; a request would
            // block until the next prompt and time out for commands like continue/run.
            g.send("-interpreter-exec console " + GdbMi.cquote(cmd));
            return;
        }
        runAsync(() -> {
            GdbMi.Reply r = g.request(cmd, 15000);
            if (r == null) {
                appendConsole("[gdb] ! no reply\n");
            } else if (!r.ok) {
                appendConsole("[gdb] ! " + orEmpty(r.msg()) + "\n");
            } else if (r.map != null) {
                String value = r.map.str("value");
                if (value != null && !value.isEmpty()) appendConsole("[gdb] = " + value + "\n");
            }
            pushUpdate();
        });
    }

    private void closeStdin() {
        OutputStream out = stdinStream;
        stdinStream = null;
        if (out != null) try { out.close(); } catch (IOException ignored) { }
        if (!stdinFifo.isEmpty()) try { Files.deleteIfExists(Path.of(stdinFifo)); } catch (Exception ignored) { }
        stdinFifo = "";
    }

    // --------------------------------------------------------------- inline values

    private String inlineValuesForCard() {
        if (stopFile.isEmpty() || stopLine <= 0) return "";
        String lineText = "";
        try {
            List<String> lines = Files.readAllLines(Path.of(stopFile), StandardCharsets.UTF_8);
            if (stopLine <= lines.size()) lineText = lines.get(stopLine - 1);
        } catch (Exception ignored) { }
        if (lineText.isEmpty()) return "";
        List<VarNode> roots = rootNodes;
        StringBuilder sb = new StringBuilder();
        Set<String> seen = new HashSet<>();
        for (VarNode n : roots) {
            String shown = n.displayValue();
            if (n.expr.isEmpty() || shown.isEmpty() || shown.length() > 80) continue;
            if (!containsWord(lineText, n.expr) || !seen.add(n.expr)) continue;
            if (sb.length() > 0) sb.append("  ·  ");
            sb.append(n.expr).append(" = ").append(shown);
        }
        return sb.toString();
    }

    private void pushInline(String text) {
        if (host != null) host.setInlineValues(stopFile, stopLine, text == null ? "" : text);
    }

    private void clearInline() {
        if (host != null) host.setInlineValues("", -1, "");
    }

    private static boolean containsWord(String text, String word) {
        int from = 0;
        while (true) {
            int i = text.indexOf(word, from);
            if (i < 0) return false;
            int before = i - 1;
            int after = i + word.length();
            boolean leftOk = before < 0 || !Character.isJavaIdentifierPart(text.charAt(before));
            boolean rightOk = after >= text.length() || !Character.isJavaIdentifierPart(text.charAt(after));
            if (leftOk && rightOk) return true;
            from = i + 1;
        }
    }

    // --------------------------------------------------------------- compile

    private String compile() throws BuildException {
        Path src = projectDir.resolve("src");
        Path out = projectDir.resolve("out");
        List<String> javaFiles = new ArrayList<>();
        if (Files.isDirectory(src)) collectJava(src, javaFiles);
        if (javaFiles.isEmpty()) throw new BuildException("no .java files under " + src);

        List<String> cmd = new ArrayList<>();
        cmd.add(tc.java);
        cmd.add("-cp");
        cmd.add(tc.compilerClasspath());
        cmd.add("-Dkava.root=" + tc.kavaRoot);
        cmd.add("mini.MiniCompiler");
        cmd.add("--target"); cmd.add("x86-64");
        cmd.add("--runtime"); cmd.add("static");
        cmd.add("--gc"); cmd.add("marksweep");
        cmd.add("--corelib"); cmd.add(tc.corelib);
        cmd.add("--main"); cmd.add(mainClass);
        cmd.add("--no-opt");
        cmd.add("-sourcepath"); cmd.add(src.toString());
        cmd.add("-d"); cmd.add(out.toString());
        cmd.addAll(javaFiles);

        try {
            // Merge stderr into stdout so reading one stream can never deadlock on
            // the other's full pipe (same fix as AgentsView).
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
            Process p = pb.start();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try { copy(p.getInputStream(), buf); } catch (IOException ignored) { }
            }, "rio-debug-compile-reader");
            reader.setDaemon(true);
            reader.start();
            boolean done = p.waitFor(120, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                throw new BuildException("compiler timed out\n" + buf.toString(StandardCharsets.UTF_8));
            }
            try { reader.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            String log = buf.toString(StandardCharsets.UTF_8);
            if (p.exitValue() != 0) throw new BuildException("compiler exit " + p.exitValue() + "\n" + log);
            if (!log.isEmpty()) appendConsole(log.endsWith("\n") ? log : log + "\n");
        } catch (IOException e) {
            throw new BuildException("cannot run compiler: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BuildException("interrupted");
        }
        Path binary = out.resolve(mainClass);
        if (!Files.exists(binary)) throw new BuildException("expected binary not produced: " + binary);
        return binary.toString();
    }

    // --------------------------------------------------------------- UI glue

    private void appendConsole(String text) {
        synchronized (console) {
            console.append(text);
            if (console.length() > 20000) {
                String tail = console.toString().substring(console.length() - 16000);
                console.setLength(0);
                console.append(tail);
            }
        }
    }

    private void clearConsole() {
        synchronized (console) { console.setLength(0); }
        pushUpdate();
    }

    /** Display-only console filter: substring, case-insensitive, one line at a time. */
    private String filteredConsole(String text) {
        String f = consoleFilter == null ? "" : consoleFilter.trim();
        if (f.isEmpty()) return text;
        String needle = f.toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            if (line.toLowerCase(Locale.ROOT).contains(needle)) out.append(line).append('\n');
        }
        if (out.length() == 0) return "(no console lines match \"" + f + "\")\n";
        return out.toString();
    }

    private void refreshWidgets() {
        boolean stopped = isStopped();
        boolean live = gdb != null && gdb.alive();
        if (statusLabel != null) {
            statusLabel.setText("debugger: " + status + (stopLoc.isEmpty() ? "" : "  @ " + stopLoc));
        }
        if (detailLabel != null) detailLabel.setText(stopDetail);
        if (localsList != null) {
            localsList.setItems(localItems());
            localsList.setSelected("");
        }
        if (editValueField != null) {
            VarNode sel = null;
            synchronized (nodeByKey) { sel = nodeByKey.get(selectedLocalKey); }
            if (sel != null && sel.editable()) {
                // Keep user typing intact; only adopt model changes when the field is clean.
                if (editValueField.value().equals(editBaseline)) {
                    editBaseline = sel.value;
                    editValueField.setValue(sel.value);
                }
                if (editLabel != null) editLabel.setText("set " + sel.expr + ":");
                if (editSetBtn != null) editSetBtn.setEnabled(true);
                if (editRow != null) editRow.style("display", "flex");
            } else {
                selectedLocalKey = "";
                editBaseline = "";
                if (editLabel != null) editLabel.setText("set value:");
                editValueField.setValue("");
                if (editSetBtn != null) editSetBtn.setEnabled(false);
                if (editRow != null) editRow.style("display", "none");
            }
        }
        if (localsPane != null) {
            Box[] panes = {localsPane, watchPane, breakpointPane, threadsPane, stackPane};
            for (int i = 0; i < panes.length; i++) {
                panes[i].style("display", i == activeTab ? "flex" : "none");
            }
        }
        if (launchEditPane != null) {
            launchEditPane.style("display", launchEditing ? "flex" : "none");
        }
        if (stackList != null) {
            stackList.setItems(stackItems());
            stackList.setSelected(String.valueOf(selectedFrame));
        }
        if (threadList != null) {
            threadList.setItems(threadItems());
            String current = "";
            for (GdbMi.ThreadInfo t : threads) if (t.current) current = String.valueOf(t.id);
            threadList.setSelected(current);
        }
        if (threadInfoLabel != null) {
            threadInfoLabel.setText(threads.isEmpty() ? "threads:" : "threads (" + threads.size() + "):");
        }
        if (breakpointList != null) {
            breakpointList.setItems(breakpointItems());
            breakpointList.setSelected(selectedBpKey);
        }
        if (bpInfoLabel != null) {
            BreakpointStore.Breakpoint bp = bpFromKey(selectedBpKey);
            bpInfoLabel.setText(bp == null ? "no breakpoint selected"
                    : "selected: " + bp.path + ":" + bp.line
                    + (bp.verified ? "  verified" : "  unverified")
                    + (bp.hitCount >= 0 ? "  hits " + bp.hitCount : "")
                    + (bp.enabled ? "" : "  [disabled]"));
        }
        if (watchList != null) {
            List<ActionList.Item> items = new ArrayList<>();
            synchronized (watches) {
                for (String expr : watches) {
                    String value = watchValues.getOrDefault(expr, "?");
                    List<String[]> actions = new ArrayList<>();
                    actions.add(ActionList.Item.action("copy", "copy", ""));
                    if (!watchClass.getOrDefault(expr, "").isEmpty()) {
                        actions.add(ActionList.Item.action("src", "src", ""));
                    }
                    actions.add(ActionList.Item.action("x", "remove", ""));
                    items.add(new ActionList.Item(expr, expr + " = " + value, "", "", actions));
                }
            }
            watchList.setItems(items);
        }
        if (consoleBlock != null) {
            String text;
            synchronized (console) { text = console.toString(); }
            consoleBlock.setText(filteredConsole(text));
        }
        if (catchThrowBtn != null) catchThrowBtn.setLabel(catchThrow ? "Catch throw ✓" : "Catch throw");
        if (catchSignalBtn != null) catchSignalBtn.setLabel(catchSigsegv ? "Catch SIGSEGV ✓" : "Catch SIGSEGV");
        if (runBtn != null) {
            runBtn.setLabel(stopped || live ? "Continue" : "Build & Run");
            runBtn.setEnabled(!live || stopped);
        }
        if (pauseBtn != null) pauseBtn.setEnabled(live && !stopped);
        if (stopBtn != null) stopBtn.setEnabled(live);
        if (restartBtn != null) restartBtn.setEnabled(!binaryPath.isEmpty() || !live);
        if (stepBtn != null) stepBtn.setEnabled(stopped);
        if (nextBtn != null) nextBtn.setEnabled(stopped);
        if (stepOutBtn != null) stepOutBtn.setEnabled(stopped);
    }

    private void pushUpdate() {
        refreshWidgets();
        if (host != null) host.repaint();
    }

    private List<ActionList.Item> localItems() {
        List<ActionList.Item> items = new ArrayList<>();
        if (!isStopped() || rootNodes.isEmpty()) {
            items.add(ActionList.Item.plain("", isStopped() ? "(no locals)" : "(not stopped)"));
            return items;
        }
        for (VarNode n : rootNodes) addVarRows(items, n);
        return items;
    }

    private void addVarRows(List<ActionList.Item> items, VarNode n) {
        StringBuilder label = new StringBuilder();
        for (int i = 0; i < n.depth; i++) label.append("    ");
        boolean hasKids = n.expandable() || n.numChild > 0 || !n.children.isEmpty();
        if (hasKids) label.append(n.expanded ? "▾ " : "▸ ");
        else label.append("  ");
        label.append(n.expr).append(" = ").append(n.displayValue());
        if (!n.type.isEmpty() && n.className.isEmpty() && !"void *".equals(n.type)) {
            label.append("  (").append(n.type).append(')');
        }
        List<String[]> actions = new ArrayList<>();
        if (n.editable()) actions.add(ActionList.Item.action("edit", "edit", ""));
        if (!n.className.isEmpty()) actions.add(ActionList.Item.action("src", "src", ""));
        if (n.depth == 0 && !n.expr.isEmpty()) actions.add(ActionList.Item.action("watch", "watch", ""));
        actions.add(ActionList.Item.action("copy", "copy", ""));
        items.add(new ActionList.Item(n.key, label.toString(), "", "", actions));
        if (n.expanded) {
            if (n.children.isEmpty()) {
                String pad = "    ".repeat(n.depth + 1);
                items.add(ActionList.Item.plain("", pad + "(no fields)"));
            } else {
                for (VarNode c : n.children) addVarRows(items, c);
            }
        }
    }

    private List<ActionList.Item> stackItems() {
        List<ActionList.Item> items = new ArrayList<>();
        if (isStopped()) {
            for (GdbMi.Frame f : frames) {
                String loc = f.file.isEmpty() ? "" : "  (" + simpleName(f.file) + ":" + f.line + ")";
                items.add(new ActionList.Item(String.valueOf(f.level),
                        "#" + f.level + "  " + demangle(f.func) + loc, "", "", List.of()));
            }
        }
        return items;
    }

    private List<ActionList.Item> threadItems() {
        List<ActionList.Item> items = new ArrayList<>();
        for (GdbMi.ThreadInfo t : threads) {
            String loc = t.file.isEmpty() ? t.func : simpleName(t.file) + ":" + t.line;
            String label = "#" + t.id + "  " + (t.name.isEmpty() ? "thread" : t.name)
                    + "  " + t.state + (loc.isEmpty() ? "" : "  @ " + loc);
            items.add(new ActionList.Item(String.valueOf(t.id), label, t.current ? "*" : "", "",
                    List.of()));
        }
        return items;
    }

    private List<ActionList.Item> breakpointItems() {
        List<ActionList.Item> items = new ArrayList<>();
        for (BreakpointStore.Breakpoint bp : store.all()) {
            StringBuilder label = new StringBuilder(simpleName(bp.path)).append(':').append(bp.line);
            if (!bp.condition.isEmpty()) label.append("  if ").append(bp.condition);
            if (!bp.logMessage.isEmpty()) label.append("  log: ").append(bp.logMessage);
            if (bp.hitCount >= 0) label.append("  hits ").append(bp.hitCount);
            List<String[]> actions = new ArrayList<>();
            actions.add(ActionList.Item.action(bp.enabled ? "disable" : "enable",
                    "toggle", ""));
            actions.add(ActionList.Item.action("cond", "cond", ""));
            actions.add(ActionList.Item.action("log", "log", ""));
            actions.add(ActionList.Item.action("copy", "copy", ""));
            actions.add(ActionList.Item.action("del", "remove", "Remove breakpoint?"));
            items.add(new ActionList.Item(bpKey(bp), label.toString(),
                    bp.enabled ? "●" : "○", bp.enabled ? "#e51400" : "#888888", actions));
        }
        if (items.isEmpty()) items.add(ActionList.Item.plain("", "(no breakpoints)"));
        return items;
    }

    private void toast(String text, String kind) {
        if (host != null) host.toast(text, kind);
    }

    private String toolchainProblemForBuild() {
        StringBuilder sb = new StringBuilder();
        if (tc == null) return "toolchain is not configured";
        if (tc.java == null || tc.java.isEmpty() || !Files.exists(Path.of(tc.java))) {
            sb.append("- java not found (set JAVA_HOME or install JDK)\n");
        }
        if (tc.compilerJar == null || tc.compilerJar.isEmpty() || !Files.exists(Path.of(tc.compilerJar))) {
            sb.append("- mini-compiler jar not found (set MINI_HOME to the dist and source $MINI_HOME/env)\n");
        }
        if (tc.corelib == null || tc.corelib.isEmpty() || !Files.isDirectory(Path.of(tc.corelib))) {
            sb.append("- corelib not found (set MINI_HOME to the dist and source $MINI_HOME/env)\n");
        }
        if (tc.kavaRoot == null || tc.kavaRoot.isEmpty()) {
            sb.append("- kava root is empty (set MINI_HOME to the dist)\n");
        }
        if (sb.length() == 0) return null;
        return "missing toolchain configuration:\n" + sb;
    }

    private String toolchainProblemForDebug() {
        if (tc == null) return "toolchain is not configured";
        if (tc.gdb == null || tc.gdb.isEmpty() || !Files.exists(Path.of(tc.gdb))) {
            return "gdb not found (install gdb or set toolchain path)";
        }
        return null;
    }

    // --------------------------------------------------------------- helpers

    private static String simpleName(String path) {
        if (path == null) return "";
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static String demangle(String sym) {
        if (sym == null || sym.isEmpty()) return "?";
        int cut = indexOfMarker(sym, "_c_");
        String head = cut > 0 ? sym.substring(0, cut) : sym;
        int lastUnderscore = head.lastIndexOf('_');
        if (lastUnderscore > 0) return head.substring(0, lastUnderscore) + "." + head.substring(lastUnderscore + 1);
        return head;
    }

    private static int indexOfMarker(String s, String needle) {
        int n = needle.length();
        for (int i = 0; i + n <= s.length(); i++) {
            boolean match = true;
            for (int j = 0; j < n; j++) {
                if (s.charAt(i + j) != needle.charAt(j)) { match = false; break; }
            }
            if (match) return i;
        }
        return -1;
    }

    private static String orEmpty(String s) { return s == null ? "" : s; }

    /** Turn a JVM field descriptor ("I", "[Ljava/lang/String;") into a Java type name. */
    private static String prettyType(String desc) {
        if (desc == null || desc.isEmpty()) return "";
        switch (desc) {
            case "Z": return "boolean";
            case "B": return "byte";
            case "C": return "char";
            case "S": return "short";
            case "I": return "int";
            case "J": return "long";
            case "F": return "float";
            case "D": return "double";
            case "V": return "void";
            default: break;
        }
        if (desc.startsWith("[")) return prettyType(desc.substring(1)) + "[]";
        if (desc.startsWith("L") && desc.endsWith(";")) {
            return desc.substring(1, desc.length() - 1).replace('/', '.');
        }
        return desc;
    }

    private static void copy(InputStream in, ByteArrayOutputStream out) throws IOException {
        byte[] chunk = new byte[4096];
        int n;
        while ((n = in.read(chunk)) != -1) out.write(chunk, 0, n);
    }

    private static void collectJava(Path dir, List<String> out) {
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                if (Files.isDirectory(p)) collectJava(p, out);
                else if (p.toString().endsWith(".java")) out.add(p.toString());
            }
        } catch (IOException ignored) { }
    }

    private static final class BuildException extends Exception {
        BuildException(String m) { super(m); }
    }
}
