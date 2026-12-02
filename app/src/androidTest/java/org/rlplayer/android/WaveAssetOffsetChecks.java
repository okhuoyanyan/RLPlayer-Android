package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.res.AssetFileDescriptor;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

final class WaveAssetOffsetChecks {
    static String run(Instrumentation test) throws Exception {
        File file = File.createTempFile("wave-asset-offset-", ".bin", test.getTargetContext().getCacheDir());
        byte[] prefix = new byte[4096];
        final int wavLength = 68;
        ByteBuffer wave = ByteBuffer.allocate(wavLength).order(ByteOrder.LITTLE_ENDIAN);
        tag(wave, "RIFF"); wave.putInt(wavLength - 8);
        tag(wave, "WAVE"); tag(wave, "fmt "); wave.putInt(16);
        wave.putShort((short)1).putShort((short)1).putInt(48000).putInt(96000).putShort((short)2).putShort((short)16);
        tag(wave, "data"); wave.putInt(2).putShort((short)0);
        tag(wave, "LIST"); wave.putInt(14); tag(wave, "INFO"); tag(wave, "INAM"); wave.putInt(2);
        wave.put((byte)'Z').put((byte)0);
        try {
            try (FileOutputStream output = new FileOutputStream(file)) {
                output.write(prefix);
                output.write(wave.array());
                output.write(new byte[1024]);
            }
            try (AssetFileDescriptor asset = open(file, prefix.length, wavLength)) {
                // dup shares the caller's current pointer. The reader must use
                // positional reads and leave that pointer and original FD intact.
                Os.lseek(asset.getFileDescriptor(), 37, OsConstants.SEEK_SET);
                WaveMetadata found = AudioMetadata.readWaveAsset(asset);
                if (found == null || !found.complete || found.sampleRate != 48000 || found.bits != 16
                        || !"Z".equals(found.info.get("TIT2"))
                        || Os.lseek(asset.getFileDescriptor(), 0, OsConstants.SEEK_CUR) != 37)
                    throw new AssertionError("Nonzero AssetFileDescriptor offset or ownership");
            }
            try (AssetFileDescriptor asset = open(file, prefix.length, wavLength - 1L)) {
                WaveMetadata truncated = AudioMetadata.readWaveAsset(asset);
                if (truncated == null || truncated.complete || truncated.info.containsKey("TIT2"))
                    throw new AssertionError("WAV parser crossed the declared asset boundary");
            }
            return "WAV_ASSET_OFFSET_PASS nonzero start, independent seek position, truncated range";
        } finally {
            file.delete();
        }
    }

    private static AssetFileDescriptor open(File file, long start, long length) throws Exception {
        return new AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), start, length);
    }

    private static void tag(ByteBuffer buffer, String tag) {
        buffer.put(tag.getBytes(StandardCharsets.US_ASCII));
    }
}
