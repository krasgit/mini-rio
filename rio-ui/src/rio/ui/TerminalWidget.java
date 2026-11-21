package rio.ui;

import rio.core.Surface;
import rio.core.Wire;

import java.util.function.Consumer;

/**
 * DOM-mode terminal: an output transcript plus a one-line command input.
 * The widget is deliberately model-free -- apps (or a TerminalModel) own
 * command execution and call append/setTranscript, then ask the session
 * to push fresh widgets. This keeps rio-ui free of any dependency on
 * rio-apps or the Vfs.
 */
public class TerminalWidget extends AbstractWidget {

    private final StringBuilder transcript = new StringBuilder();
    private String prompt = "% ";
    private String cwd = "";
    private Consumer<String> commandListener;

    public TerminalWidget onCommand(Consumer<String> listener) {
        this.commandListener = listener;
        return this;
    }

    public TerminalWidget setTranscript(String text) {
        transcript.setLength(0);
        if (text != null) transcript.append(text);
        return this;
    }

    public TerminalWidget append(String text) {
        if (text == null || text.isEmpty()) return this;
        if (transcript.length() > 0) transcript.append('\n');
        transcript.append(text);
        return this;
    }

    public TerminalWidget clear() {
        transcript.setLength(0);
        return this;
    }

    public String transcript() { return transcript.toString(); }

    public TerminalWidget setPrompt(String prompt) {
        this.prompt = prompt == null ? "" : prompt;
        return this;
    }

    public String prompt() { return prompt; }

    public TerminalWidget setCwd(String cwd) {
        this.cwd = cwd == null ? "" : cwd;
        return this;
    }

    public String cwd() { return cwd; }

    @Override public int row() { return 0; }
    @Override public int col() { return 0; }
    @Override public int width() { return 0; }

    @Override
    public void paint(Surface s) {
        String[] lines = transcript.toString().split("\n", -1);
        int outputRows = Math.max(0, s.rows - 1);
        int start = Math.max(0, lines.length - outputRows);
        for (int i = 0; i < outputRows && start + i < lines.length; i++) {
            s.writeAt(i, 0, lines[start + i], false);
        }
        if (s.rows > 0) s.writeAt(s.rows - 1, 0, prompt, false);
    }

    @Override public boolean click(int r, int c) { return false; }

    @Override
    public String describe(int id) {
        return "terminal id=" + id
                + " transcript=" + Wire.encode(transcript.toString())
                + " prompt=" + Wire.encode(prompt)
                + " cwd=" + Wire.encode(cwd)
                + " style=" + encodeStyles();
    }

    @Override
    public void onAction(String op, String value) {
        if ("command".equals(op) && commandListener != null) {
            commandListener.accept(value == null ? "" : value);
        }
    }
}
