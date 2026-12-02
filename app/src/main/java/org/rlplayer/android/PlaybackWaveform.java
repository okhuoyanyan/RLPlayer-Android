package org.rlplayer.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.view.View;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;

final class PlaybackWaveform extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final PlayerUi ui;
    private float[] samples;
    private int position;

    PlaybackWaveform(PlayerUi ui) {
        super(ui.context);
        this.ui = ui;
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void position(int value) { position = value; invalidate(); }
    void data(float[] measured) { samples = measured; invalidate(); }

    @Override protected void onDraw(Canvas canvas) {
        if (samples == null || samples.length == 0) return;
        float width = getWidth(), height = getHeight(), middle = height * .5f;
        float xStep = width / samples.length;
        paint.setStrokeWidth(Math.max(1f, xStep * .54f));
        paint.setStrokeCap(Paint.Cap.ROUND);
        for (int i=0; i<samples.length; i++) {
            float x = (i + .5f) * xStep;
            float size = Math.max(1f, samples[i] * height * .43f);
            paint.setColor(x * 1000 <= width * position ? ui.accent : ui.line);
            canvas.drawLine(x, middle - size, x, middle + size, paint);
        }
    }

    static float[] extract(MusicLibrary.Track track, Context context, LocalAudio local, File cache) throws Exception {
        return extract(track,context,local,cache,132);
    }

    static float[] extract(MusicLibrary.Track track, Context context, LocalAudio local, File cache, int columns) throws Exception {
        String type = track.mimeType.toLowerCase(java.util.Locale.ROOT);
        boolean flac = type.contains("flac") || track.uri.toString().toLowerCase(java.util.Locale.ROOT).endsWith(".flac");
        if (flac && track.isCueTrack()) return CueTrackSource.waveform(context, track, columns);
        if (flac && !NetworkMusicSource.owns(context,track.uri)) {
            try (ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(track.uri, "r")) {
                if (fd != null) return CueTrackSource.sparseFlacWaveform(fd.getFd(), 0, -1, track.sampleRate, columns);
            } catch (IOException unsupported) { /* Bounded fallback for an unseekable provider. */ }
        }
        File staged = null, decoded = null;
        try {
            Uri uri = track.uri;
            if (flac) {
                // Limit extra decoding and cache usage for optional visual analysis.
                staged = local.stage(uri, 24L * 1024 * 1024);
                decoded = File.createTempFile("wave-shape-", ".wav", cache);
                FlacPcm.decode(staged, decoded);
                uri = Uri.fromFile(decoded);
            }
            ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "r");
            if (fd == null) return new float[0];
            try (ParcelFileDescriptor.AutoCloseInputStream stream = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
                return fromWav(stream.getChannel(), track, columns);
            }
        } finally {
            if (staged != null) staged.delete();
            if (decoded != null) decoded.delete();
        }
    }

    private static float[] fromWav(FileChannel channel, MusicLibrary.Track track, int columns) throws IOException {
        ByteBuffer header = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN);
        if (!at(channel, header, 0, 12) || header.getInt() != 0x46464952) return new float[0];
        long total = Integer.toUnsignedLong(header.getInt()) + 8;
        if (header.getInt() != 0x45564157) return new float[0];
        int bits = 0, stride = 0, channels = 0, rate = 0;
        long data = -1, dataLength = 0;
        for (long start = 12; start + 8 <= total && start < 2 * 1024 * 1024; ) {
            if (!at(channel, header, start, 8)) break;
            int type = header.getInt();
            long size = Integer.toUnsignedLong(header.getInt());
            if (type == 0x20746d66 && size >= 16 && at(channel, header, start + 8, (int) Math.min(size, 40))) {
                int format = Short.toUnsignedInt(header.getShort());
                if (format != 1 && (format != 0xfffe || size < 40 || header.getInt(24) != 1)) return new float[0];
                channels = Short.toUnsignedInt(header.getShort());
                rate = header.getInt();
                header.position(12); stride = Short.toUnsignedInt(header.getShort()); bits = Short.toUnsignedInt(header.getShort());
            }
            if (type == 0x61746164) { data = start + 8; dataLength = size; }
            if (bits > 0 && data >= 0) break;
            start += 8 + size + (size & 1);
        }
        if (data < 0 || channels < 1 || channels > 8 || (bits != 16 && bits != 24 && bits != 32)
                || stride != (bits / 8) * channels || dataLength < stride) return new float[0];
        long totalFrames = dataLength / stride;
        long first = track.isCueTrack() ? CueTimeline.frame(track.cueStart75, rate) : 0;
        long last = track.cueEnd75 >= 0 ? CueTimeline.frame(track.cueEnd75, rate) : totalFrames;
        if (first >= last || last > totalFrames) return new float[0];
        long count = last - first;
        int n = (int) Math.min(columns, count);
        float[] peaks = new float[n]; float max = 0;
        ByteBuffer block = ByteBuffer.allocate(200 * stride).order(ByteOrder.LITTLE_ENDIAN);
        for (int i=0; i<n; i++) {
            if (Thread.currentThread().isInterrupted()) return new float[0];
            long center = count * (2 * i + 1) / (2 * n);
            int frames = (int) Math.min(200L, count - center);
            if (!at(channel, block, data + (first + center) * stride, frames * stride)) continue;
            double peak = 0;
            while (block.hasRemaining()) {
                int value;
                if (bits == 16) value = block.getShort();
                else if (bits == 32) value = block.getInt();
                else value = (block.get() & 0xff) | ((block.get() & 0xff) << 8) | (block.get() << 16);
                peak = Math.max(peak, Math.abs((double) value) / (1L << (bits-1)));
            }
            peaks[i] = (float) peak; max = Math.max(peaks[i], max);
        }
        if (max > 0) for (int i=0; i<n; i++) peaks[i] = (float) Math.sqrt(peaks[i] / max);
        return peaks;
    }

    private static boolean at(FileChannel channel, ByteBuffer buffer, long offset, int count) throws IOException {
        buffer.clear(); buffer.limit(count);
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer, offset + buffer.position());
            if (read <= 0) return false;
        }
        buffer.flip();
        return true;
    }
}
