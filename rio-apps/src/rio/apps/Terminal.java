package rio.apps;

import rio.core.KeyEvent;
import rio.core.MouseEvent;
import rio.core.Window;

import java.util.*;

public class Terminal implements App {

    private final Collab collab;
    private final Map<Long, TerminalModel> models = new HashMap<>();
    private final Map<Long, StringBuilder> line = new HashMap<>();

    public Terminal(Collab collab) {
        this.collab = collab;
    }

    @Override public String name() { return "term"; }

    @Override
    public void onOpen(Window w) {
        TerminalModel model = new TerminalModel(collab);
        models.put(w.id, model);
        line.put(w.id, new StringBuilder());
        w.surface.writeText(model.banner() + "\n% ");
    }

    @Override
    public void onKey(Window w, KeyEvent e) {
        if (e.type != KeyEvent.Type.DOWN) return;
        StringBuilder buf = line.get(w.id);
        if (buf == null) return;

        if ("Enter".equals(e.key)) {
            String cmdline = buf.toString();
            buf.setLength(0);
            w.surface.writeText("\n");
            TerminalModel model = models.get(w.id);
            TerminalModel.Result result = model == null
                    ? TerminalModel.Result.text("")
                    : model.execute(cmdline);
            if (result.isClear()) {
                w.surface.clear();
                w.surface.writeText("% ");
            } else {
                w.surface.writeText(result.output());
                w.surface.writeText("\n% ");
            }
        } else if ("Backspace".equals(e.key)) {
            if (buf.length() > 0) {
                buf.deleteCharAt(buf.length() - 1);
                w.surface.backspace();
            }
        } else if (e.key != null && e.key.length() == 1) {
            buf.append(e.key);
            w.surface.writeText(e.key);
        }
    }

    @Override
    public void onMouse(Window w, MouseEvent e) {
        // terminal ignores mouse for now, mirrors plan9 cons behaviour
    }
}
