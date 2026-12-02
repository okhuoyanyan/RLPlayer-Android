package org.rlplayer.android;

import java.io.IOException;
import java.util.List;

interface NetworkMusicTransport extends AutoCloseable {
    record Entry(String name, boolean directory, long size, long modified) {}
    final class TransportFailure extends IOException {
        TransportFailure(String message) { super(message); }
    }

    List<Entry> list(List<String> path) throws IOException;
    Entry stat(List<String> path) throws IOException;
    Reader open(List<String> path) throws IOException;
    @Override void close() throws IOException;

    interface Reader extends AutoCloseable {
        long size();
        int read(long position, byte[] data, int size) throws IOException;
        @Override void close() throws IOException;
    }
}
