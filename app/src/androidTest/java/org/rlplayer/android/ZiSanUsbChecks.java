package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashSet;
import java.util.Set;

final class ZiSanUsbChecks {
    private static final int SOURCE_RATE = 44100;
    private static final int DSD_RATE = 45158400;
    private static final double AMPLITUDE = 0.000125;
    private static final AudioAttributes MEDIA = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();

    static String run(Instrumentation test, Bundle args) throws Exception {
        Context context = test.getTargetContext();
        String mode = args.getString("zisan_usb_check", "probe");
        UsbManager manager = context.getSystemService(UsbManager.class);
        UsbDevice device = null;
        for (UsbDevice candidate : UsbExclusive.devices(manager)) {
            if (candidate.getVendorId() != 0x152a || candidate.getProductId() != 0x8807) continue;
            require(device == null, "multiple identical ZiSan devices");
            device = candidate;
        }
        require(device != null, "ZiSan 152a:8807 unavailable");
        if ("shared".equals(mode)) return shared();
        require(manager.hasPermission(device), "ZiSan USB authorization is required");
        return switch (mode) {
            case "probe" -> probe(manager, device);
            case "pcm44" -> pcm(manager, device, 44100, 16, 16);
            case "pcm44-24" -> pcm(manager, device, 44100, 24, 6);
            case "pcm1536" -> pcm(manager, device, 1536000, 32, 3);
            case "dsd1024" -> raw(context, manager, device);
            default -> throw new IllegalArgumentException("ZiSan mode: probe/shared/pcm44/pcm1536/dsd1024");
        };
    }

    private static String probe(UsbManager manager, UsbDevice device) throws Exception {
        Set<String> declared = new HashSet<>(), candidates = new HashSet<>();
        UsbDeviceConnection connection = manager.openDevice(device);
        try {
            require(connection != null, "authorized USB connection");
            byte[] range = new byte[14], clock = new byte[4];
            int rangeCount = connection.controlTransfer(0xa1, 2, 0x100, 0x400, range, range.length, 250);
            int clockCount = connection.controlTransfer(0xa1, 1, 0x100, 0x400, clock, clock.length, 250);
            android.util.Log.i("ZiSanUsbChecks", "GET_RANGE count=" + rangeCount + " "
                    + java.util.Arrays.toString(range) + " GET_CUR count=" + clockCount + " "
                    + java.util.Arrays.toString(clock));
        } finally {
            if (connection != null) connection.close();
        }
        for (UsbExclusive.Format format : UsbExclusive.formats(manager, device)) {
            if (format.channels != 2) continue;
            String formatText = format.rate + "/" + format.bits;
            candidates.add(formatText);
            if (format.clockVerified) declared.add(formatText);
        }
        require(candidates.contains("44100/24") && candidates.contains("1536000/32")
                && candidates.contains("1411200/32"), "UAC2 descriptors did not offer expected candidates: " + candidates);
        return "ZISAN_USB_PROBE rangeVerified=" + declared + " candidatesRequiringClockReadback=" + candidates;
    }

    private static String pcm(UsbManager manager, UsbDevice device, int rate, int bits, int seconds) throws Exception {
        int frameBytes = 2 * bits / 8;
        int block = rate / 100;
        byte[] frames = new byte[block * frameBytes];
        long expected = (long) rate * seconds;
        long started = SystemClock.elapsedRealtime();
        JSONObject facts;
        try (UsbExclusive.Session session = UsbExclusive.open(manager, device, rate, 2, bits)) {
            for (long position = 0; position < expected; ) {
                int count = (int)Math.min(block, expected - position);
                tone(frames, rate, bits, position, count, expected);
                session.write(frames, 0, count * frameBytes);
                position += count;
                if (position % (rate / 2) == 0)
                    android.util.Log.i("ZiSanUsbChecks", "pcm t=" + (SystemClock.elapsedRealtime() - started) + " " + session.stats());
            }
            session.finish();
            facts = new JSONObject(session.stats());
        }
        require(facts.getInt("subslotBytes") == 4 && facts.getInt("alt") == (bits == 16 ? 3 : bits == 24 ? 2 : 1), facts.toString());
        transport(facts, rate, expected, false);
        return "ZISAN_PCM gainDb=" + (20 * Math.log10(AMPLITUDE)) + " elapsedMs="
                + (SystemClock.elapsedRealtime() - started) + " " + facts;
    }

    private static String raw(Context context, UsbManager manager, UsbDevice device) throws Exception {
        File wav = File.createTempFile("zisan-original-quiet-", ".wav", context.getCacheDir());
        LocalAudio.Rendered output = null;
        File check = File.createTempFile("zisan-quiet-check-", ".wav", context.getCacheDir());
        try {
            writeQuietWav(wav, 1);
            LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
            output = audio.renderDsd(Uri.fromFile(wav), 1024);
            double peak = verifyDecodedPeak(output.wav, check);
            try (UsbDsfSource source = new UsbDsfSource(output.wav)) {
                require(source.dsdRate == DSD_RATE && source.samples >= DSD_RATE && source.samples < DSD_RATE * 1.2,
                        "generated true 45.1584 MHz DSF content");
                long began = SystemClock.elapsedRealtime();
                JSONObject stats;
                byte[] frames = new byte[32768];
                try (UsbExclusive.Session session = UsbExclusive.openNativeDsd(manager, device, source.dsdRate)) {
                    for (int count; (count = source.read(frames, 0, frames.length)) > 0; )
                        session.write(frames, 0, count);
                    session.finish();
                    stats = new JSONObject(session.stats());
                }
                transport(stats, 1411200, source.frames, true);
                return "ZISAN_RAW_DSD1024 sourceDsdRate=" + source.dsdRate + " samplesPerChannel=" + source.samples
                        + " verifiedLowPassPeak=" + peak + " elapsedMs=" + (SystemClock.elapsedRealtime() - began)
                        + " " + stats;
            }
        } finally {
            wav.delete();
            check.delete();
            if (output != null) output.wav.delete();
        }
    }

    static File writeQuietWav(File wav, int seconds) throws IOException {
        return writeQuietWav(wav, SOURCE_RATE, seconds);
    }

    static File writeQuietWav(File wav, int rate, int seconds) throws IOException {
        int total = Math.multiplyExact(rate, seconds);
        byte[] waveform = new byte[rate * 2 * 2];
        try (RandomAccessFile file = new RandomAccessFile(wav, "rw")) {
            ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            header.put(new byte[]{'R','I','F','F'}).putInt(36 + total * 4)
                    .put(new byte[]{'W','A','V','E','f','m','t',' '}).putInt(16)
                    .putShort((short)1).putShort((short)2).putInt(rate).putInt(rate * 4)
                    .putShort((short)4).putShort((short)16)
                    .put(new byte[]{'d','a','t','a'}).putInt(total * 4);
            file.write(header.array());
            for (int offset = 0; offset < total; offset += rate) {
                tone(waveform, rate, 16, offset, rate, total);
                file.write(waveform);
            }
        }
        return wav;
    }

    static double verifyDecodedPeak(File dsf, File wav) throws Exception {
        return verifyDecodedPeak(dsf, wav, .001);
    }

    static double verifyDecodedPeak(File dsf, File wav, double safetyPeak) throws Exception {
        try (ParcelFileDescriptor in = ParcelFileDescriptor.open(dsf, ParcelFileDescriptor.MODE_READ_ONLY);
             ParcelFileDescriptor out = ParcelFileDescriptor.open(wav, ParcelFileDescriptor.MODE_READ_WRITE)) {
            NativeDsp.decodeDsdPcm(in.getFd(), out.getFd());
        }
        try (RandomAccessFile input = new RandomAccessFile(wav, "r")) {
            PcmTrackOutput.Wave layout = PcmTrackOutput.Wave.readInput(input);
            require(layout.bits == 32 && layout.channels == 2 && layout.frames > 0, "DSF low-level verification format");
            input.seek(layout.offset);
            double alpha = 1 - Math.exp(-2 * Math.PI * 7000 / layout.rate);
            double[][] low = new double[2][4];
            double peak = 0;
            ByteBuffer block = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN);
            for (long n = 0; n < layout.frames;) {
                int frames = (int)Math.min(block.capacity() / 8, layout.frames - n);
                input.readFully(block.array(), 0, frames * 8);
                block.clear();
                for (int sample = 0; sample < frames * 2; ++sample) {
                    int ch = sample & 1;
                    double x = Math.scalb((double)block.getInt(), -31);
                    for (int p = 0; p < 4; ++p) {
                        low[ch][p] += alpha * (x - low[ch][p]);
                        x = low[ch][p];
                    }
                    peak = Math.max(peak, Math.abs(x));
                }
                n += frames;
            }
            require(peak > 0.00001 && peak < safetyPeak, "decoded low-pass peak outside safety window: " + peak);
            return peak;
        }
    }

    private static String shared() throws Exception {
        int rate = SOURCE_RATE, frames = rate * 16;
        int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        require(min > 0, "AudioTrack does not accept 44.1 kHz stereo PCM");
        AudioTrack audio = new AudioTrack.Builder().setAudioAttributes(MEDIA)
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(Math.max(min, rate * 4 / 10)).build();
        try {
            byte[] block = new byte[rate * 4 / 100];
            long maxWrite = 0;
            int route = -1, previousHead = 0, minWindowFrames = Integer.MAX_VALUE;
            long previousSample = SystemClock.elapsedRealtime();
            audio.play();
            for (int frame = 0; frame < frames; frame += block.length / 4) {
                tone(block, rate, 16, frame, block.length / 4, frames);
                long began = SystemClock.elapsedRealtime();
                require(audio.write(block, 0, block.length, AudioTrack.WRITE_BLOCKING) == block.length, "AudioTrack write failed");
                maxWrite = Math.max(maxWrite, SystemClock.elapsedRealtime() - began);
                long sampleAt = SystemClock.elapsedRealtime();
                if (sampleAt - previousSample >= 500) {
                    int head = audio.getPlaybackHeadPosition();
                    if (previousHead != 0) minWindowFrames = Math.min(minWindowFrames, head - previousHead);
                    android.util.Log.i("ZiSanUsbChecks", "shared head=" + head + " delta="+ (head - previousHead)
                            + " windowMs=" + (sampleAt - previousSample) + " xruns=" + audio.getUnderrunCount());
                    previousHead = head; previousSample = sampleAt;
                }
                AudioDeviceInfo actual = audio.getRoutedDevice();
                if (actual != null) route = actual.getType();
            }
            long end = SystemClock.elapsedRealtime() + 1000;
            while (audio.getPlaybackHeadPosition() < frames && SystemClock.elapsedRealtime() < end)
                SystemClock.sleep(10);
            require(route >= 0 && audio.getPlaybackHeadPosition() >= frames, "shared playback reached the full sample count");
            return "ZISAN_SHARED sourceRate=44100 trackRate=" + audio.getSampleRate() + " androidRouteType=" + route
                    + " head=" + audio.getPlaybackHeadPosition() + " underruns=" + audio.getUnderrunCount()
                    + " minHalfSecondFrames=" + minWindowFrames + " maxBlockingWriteMs=" + maxWrite + " audioSession=" + audio.getAudioSessionId();
        } finally {
            audio.release();
        }
    }

    private static void transport(JSONObject stats, int rate, long frames, boolean dsd) throws Exception {
        require(stats.getInt("clockRate") == rate && stats.getBoolean("clockVerified")
                && stats.getInt("outEndpoint") == 1 && stats.getInt("feedbackEndpoint") == 0x82
                && stats.getInt("packetsPerSecond") == 8000 && stats.getLong("feedbackPackets") > 0
                && stats.getLong("submittedFrames") == frames && stats.getLong("completedFrames") == frames
                && stats.getLong("errors") == 0, stats.toString());
        if (dsd) require("DSD_U32_BE".equals(stats.getString("format")) && stats.getInt("alt") == 4
                && stats.getInt("dsdRate") == DSD_RATE, stats.toString());
    }

    private static void tone(byte[] out, int rate, int bits, long offset, int frames, long total) throws IOException {
        int bytes = bits / 8;
        if (out.length < bytes * 2 * frames) throw new IOException("tone buffer");
        double scale = Math.scalb(AMPLITUDE, bits - 1);
        for (int f = 0; f < frames; ++f) {
            long pos = offset + f;
            double fade = Math.max(0, Math.min(1, Math.min(pos, total - 1 - pos) * 10.0 / rate));
            for (int ch = 0; ch < 2; ++ch) {
                int sample = (int)Math.round(scale * fade * Math.sin(2 * Math.PI * (ch == 0 ? 997 : 1499) * pos / rate));
                for (int b = 0; b < bytes; b++) out[(f * 2 + ch) * bytes + b] = (byte)(sample >> (8 * b));
            }
        }
    }

    private static void require(boolean condition, String evidence) {
        if (!condition) throw new AssertionError(evidence);
    }
}

