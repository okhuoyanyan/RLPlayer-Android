package org.rlplayer.android;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

public final class RtaNetWavChecks {
    public static void main(String[] args) throws Exception {
        Path evidence = Path.of(args[0]);
        Files.createDirectories(evidence);
        for (int bits : new int[]{16, 24, 32}) {
            Path dir = Files.createDirectory(evidence.resolve(Integer.toString(bits)));
            byte[] pcm = new byte[25003 * 2 * (bits / 8)];
            new Random(11540 + bits).nextBytes(pcm);
            byte[] wav = wav(bits, pcm);
            RtaNetWav stream = RtaNetWav.read(new ByteArrayInputStream(wav));
            if (stream.seek(.015625) != 750) throw new AssertionError("wrong seek");
            byte[] expected = Arrays.copyOfRange(pcm, 750 * stream.frameBytes, pcm.length);
            Files.write(dir.resolve("fixture.wav"), wav);
            Files.write(dir.resolve("pcm.raw"), expected);
            Files.write(dir.resolve("start.rta"), stream.marker(124, 1, 0, 0));
            ByteArrayOutputStream captured = new ByteArrayOutputStream();
            ByteBuffer batch = ByteBuffer.allocate(RtaNetWav.BATCH).order(ByteOrder.LITTLE_ENDIAN);
            int sequence = 0, start = 0, batchNumber = 0;
            while (captured.size() < expected.length) {
                batch.clear();
                for (int frames; (frames = stream.fill(batch, 124, sequence, start)) > 0;) {
                    int bytes = frames * stream.frameBytes;
                    captured.write(batch.array(), batch.position() - bytes, bytes);
                    start += frames;
                    ++sequence;
                }
                if (batch.position() == 0) throw new AssertionError("empty batch");
                Files.write(dir.resolve(String.format("frames-%03d.rta", batchNumber++)),
                        Arrays.copyOf(batch.array(), batch.position()));
            }
            Files.write(dir.resolve("end.rta"), stream.marker(124, 2, sequence, start));
            if (!Arrays.equals(captured.toByteArray(), expected)) throw new AssertionError("altered PCM: " + bits);
            byte[] bad = wav.clone();
            bad[20] = 3;
            try {
                RtaNetWav.read(new ByteArrayInputStream(bad));
                throw new AssertionError("accepted float");
            } catch (IOException expectedFailure) { }
            if (start != 24253) throw new AssertionError("wrong frame count");
            System.out.println("WAV_PASS bits=" + bits + " frames=" + start + " batches=" + batchNumber);
        }
    }

    private static byte[] wav(int bits, byte[] pcm) {
        int frameBytes = 2 * (bits / 8);
        ByteBuffer b = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0x46464952).putInt(36 + pcm.length).putInt(0x45564157)
                .putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 2)
                .putInt(48000).putInt(48000 * frameBytes).putShort((short) frameBytes).putShort((short) bits)
                .putInt(0x61746164).putInt(pcm.length).put(pcm);
        return b.array();
    }
}
