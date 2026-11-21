package rio.server;

import rio.core.Namespace;

/** Process-wide namespace root; each RioSession mounts itself under /rio/session/<id>. */
public final class Registry {
    public static final Namespace GLOBAL = new Namespace();
    private Registry() {}
}
