package org.rlplayer.android;

/** C bridge for the optional AGPL OpenList module. UTF-8 avoids JNI's modified UTF-8 paths. */
final class OpenListBridge {
    static final boolean available = load();
    private static boolean load(){
        try {System.loadLibrary("rlcloud");return names()!=null;}
        catch(LinkageError unavailable){return false;}
    }
    static native int mount(byte[] config);
    static native void drop(int handle);
    static native byte[] names();
    static native byte[] snapshot(int handle);
    static native byte[] directory(int handle,byte[] path);
    static native long[] open(int handle,byte[] path);
    static native void release(int reader);
    static native boolean read(int reader,long position,byte[] bytes,int count);
}
