package rio.apps;

import java.util.Arrays;
import java.util.Date;

/**
 * Window-independent state and command interpreter for a rio terminal.
 *
 * Terminal (the ASCII Surface app) uses this today; a future
 * TerminalWidget-backed DOM terminal can share exactly the same command
 * semantics without duplicating the Vfs/collab logic.
 */
public class TerminalModel {

    public static final class Result {
        private final String output;
        private final boolean clear;

        private Result(String output, boolean clear) {
            this.output = output == null ? "" : output;
            this.clear = clear;
        }

        public static Result text(String output) { return new Result(output, false); }
        public static Result clear() { return new Result("", true); }

        public String output() { return output; }
        public boolean isClear() { return clear; }
    }

    private final Collab collab;
    private final Vfs vfs;
    private Vfs.Node cwd;
    private final StringBuilder transcript = new StringBuilder();

    public TerminalModel(Collab collab) {
        this.collab = collab;
        this.vfs = collab.vfs;
        this.cwd = vfs.root;
    }

    public String banner() {
        return "rio9 term -- 'help' za spisyk s komandi";
    }

    public String prompt() { return "% "; }

    public String cwdPath() { return Vfs.path(cwd); }

    public Vfs.Node cwd() { return cwd; }

    public void setCwd(Vfs.Node cwd) {
        this.cwd = cwd == null ? vfs.root : cwd;
    }

    public String transcript() { return transcript.toString(); }

    public void clearTranscript() { transcript.setLength(0); }

    public void appendTranscript(String text) {
        if (text == null || text.isEmpty()) return;
        if (transcript.length() > 0) transcript.append('\n');
        transcript.append(text);
    }

    /** Runs one command, updates the transcript, and returns the output + clear flag. */
    public Result execute(String cmdline) {
        Result result = run(cmdline == null ? "" : cmdline);
        if (result.isClear()) {
            transcript.setLength(0);
        } else {
            appendTranscript(result.output());
        }
        return result;
    }

    private Result run(String cmdline) {
        String[] parts = cmdline.trim().split("\\s+");
        if (parts.length == 0 || parts[0].isEmpty()) return Result.text("");
        String cmd = parts[0];
        String[] args = Arrays.copyOfRange(parts, 1, parts.length);

        switch (cmd) {
            case "help":
                return Result.text("komandi: ls, cd <dir>, pwd, cat <file>, mkdir <name>, " +
                        "touch <name>, echo <text>, clear, whoami, date");
            case "pwd":
                return Result.text(Vfs.path(cwd));
            case "ls": {
                StringBuilder sb = new StringBuilder();
                synchronized (cwd.children) {
                    for (Vfs.Node c : cwd.children.values()) {
                        sb.append(c.dir ? c.name + "/" : c.name).append("  ");
                    }
                }
                return Result.text(sb.length() == 0 ? "(prazno)" : sb.toString().trim());
            }
            case "cd": {
                if (args.length == 0) {
                    cwd = vfs.root;
                    return Result.text("");
                }
                if (args[0].equals("..")) {
                    if (cwd.parent != null) cwd = cwd.parent;
                    return Result.text("");
                }
                Vfs.Node next = cwd.children.get(args[0]);
                if (next != null && next.dir) {
                    cwd = next;
                    return Result.text("");
                }
                return Result.text("cd: nqma taka direktoriq: " + args[0]);
            }
            case "cat": {
                if (args.length == 0) return Result.text("cat: lipsva fayl");
                Vfs.Node f = cwd.children.get(args[0]);
                if (f != null && !f.dir) return Result.text(f.content);
                return Result.text("cat: nqma takyv fayl: " + args[0]);
            }
            case "mkdir":
                if (args.length == 0) return Result.text("mkdir: lipsva ime");
                Vfs.Node nd = cwd.addChild(new Vfs.Node(args[0], true));
                collab.mkdir(Vfs.path(nd));
                return Result.text("sazdadena " + args[0]);
            case "touch":
                if (args.length == 0) return Result.text("touch: lipsva ime");
                Vfs.Node nf = cwd.addChild(new Vfs.Node(args[0], false));
                collab.touch(Vfs.path(nf));
                return Result.text("sazdaden " + args[0]);
            case "echo":
                return Result.text(String.join(" ", args));
            case "whoami":
                return Result.text("glenda");
            case "date":
                return Result.text(new Date().toString());
            case "clear":
                return Result.clear();
            default:
                return Result.text(cmd + ": komandata ne e namerena (vij 'help')");
        }
    }
}
