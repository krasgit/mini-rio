package rio.apps;

import rio.ui.ActionList;
import rio.ui.Box;
import rio.ui.Button;
import rio.ui.TextField;

import java.util.ArrayList;
import java.util.List;

/** Reusable shared-chat panel backed by Collab's pub/sub channel. */
public class ChatView implements View {

    private final Collab collab;
    private final Collab.ChangeListener listener;
    private final long sessionId;
    private final String color;

    private Host host;
    private ActionList list;
    private TextField input;

    public ChatView(Collab collab, Collab.ChangeListener listener, long sessionId, String color) {
        this.collab = collab;
        this.listener = listener;
        this.sessionId = sessionId;
        this.color = color;
    }

    @Override public String id() { return "chat"; }
    @Override public String title() { return "Chat"; }

    @Override
    public void mount(Host host) {
        this.host = host;
        collab.subscribe(Collab.CHAT_CHANNEL, listener, host.windowId(), sessionId, color);
    }

    @Override
    public void unmount() {
        if (host != null) collab.unsubscribe(Collab.CHAT_CHANNEL, listener, host.windowId());
    }

    @Override
    public void build(Box root, Host host) {
        this.host = host;
        root.gap(6);
        root.style("padding", "8px");

        list = new ActionList(0, 0, 40, 14);
        list.style("width", "100%").style("height", "auto").style("min-height", "0");

        input = new TextField(0, 0, 30);
        input.style("width", "100%").style("min-width", "0");

        Button send = new Button(0, 0, "Send", () -> {
            String text = input.value();
            if (!text.isBlank()) {
                collab.chatHistory.add(new Collab.ChatMessage(sessionId, color, text));
                synchronized (collab.chatHistory) {
                    while (collab.chatHistory.size() > 200) collab.chatHistory.remove(0);
                }
                input.setValue("");
                collab.broadcastChange(Collab.CHAT_CHANNEL, listener,
                        host == null ? -1 : host.windowId());
                refreshList();
                repaint();
            }
        });

        Box inputRow = new Box("row", 6);
        inputRow.add(input, 1);
        inputRow.add(send, 0);

        root.add(list, 1);
        root.add(inputRow, 0);

        refreshList();
    }

    @Override
    public void beforeDescribe() {
        refreshList();
    }

    private void repaint() {
        if (host != null) host.repaint();
    }

    private void refreshList() {
        if (list == null) return;
        List<ActionList.Item> items = new ArrayList<>();
        synchronized (collab.chatHistory) {
            for (Collab.ChatMessage m : collab.chatHistory) {
                String label = (m.sessionId == sessionId ? "you: " : "") + m.text;
                items.add(new ActionList.Item(String.valueOf(m.sessionId), label,
                        "\u25cf", m.color, List.of()));
            }
        }
        list.setItems(items);
    }
}
