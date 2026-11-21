package rio.apps;

import rio.core.Window;

/** Lets an App push a short-lived toast notification to the client without owning the socket. */
public interface ToastSink {
    /** kind: "info" | "success" | "error" */
    void toast(Window w, String text, String kind);
}
