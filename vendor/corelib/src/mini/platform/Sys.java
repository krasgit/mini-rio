package mini.platform;

public final class Sys {

    private Sys() {
    }

    public static native void exit(int status);

    public static native long nanoTime();

    public static native String cwd();

    public static native long gcCollections();

    public static native long gcCommitted();

    public static native long gcHeapMax();

    public static native int gcKind();
}
