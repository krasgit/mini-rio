package rio.core;

/**
 * A Resource is the fundamental unit of rio's namespace, modeled after
 * Plan 9's "everything is a file" philosophy. Windows, event streams and
 * draw surfaces are all Resources mounted somewhere under /rio in a
 * {@link Namespace}. Reading a resource returns a textual snapshot;
 * writing to it sends a control command (mirroring Plan 9's /dev/wctl
 * style control files).
 */
public interface Resource {

    /** Canonical path this resource is mounted at, e.g. "/rio/win/3". */
    String path();

    /** Snapshot the resource's current state as bytes. */
    byte[] read();

    /** Send a control command / write data to the resource. */
    void write(byte[] data);
}
