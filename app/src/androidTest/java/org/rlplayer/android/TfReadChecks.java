package org.rlplayer.android;

import android.content.ContentResolver;
import android.content.Context;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;

final class TfReadChecks {
    private static final String TARGET = "4A21-0000:Music/TEST站测评曲";
    private static final String PROVIDER = "com.android.externalstorage.documents";
    private static final int FRAMES = 8192;

    static String run(Context context) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        ArrayList<Uri> wavFiles = new ArrayList<>(), flacFiles = new ArrayList<>();
        boolean authorized = false;
        for (UriPermission permission : resolver.getPersistedUriPermissions()) {
            if (!permission.isReadPermission()) continue;
            Uri grant = permission.getUri();
            if (!PROVIDER.equals(grant.getAuthority())) continue;
            if (DocumentsContract.isTreeUri(grant)) {
                String tree = DocumentsContract.getTreeDocumentId(grant);
                if (tree.equals(TARGET) || TARGET.startsWith(tree.endsWith(":") ? tree : tree + "/")) {
                    authorized = true;
                    collect(resolver, grant, TARGET, wavFiles, flacFiles, 0, 24);
                    break;
                }
            } else if (DocumentsContract.isDocumentUri(context, grant)) {
                String id = DocumentsContract.getDocumentId(grant);
                if (id.startsWith(TARGET + "/")) {
                    authorized = true;
                    add(grant, id, wavFiles, flacFiles);
                }
            }
        }
        if (!authorized) return "SKIP: target TF directory has no existing read grant";
        if (wavFiles.isEmpty() && flacFiles.isEmpty()) return "SKIP: no readable WAV or FLAC in the authorized TF directory";
        File temp = Files.createTempDirectory(context.getCacheDir().toPath(), "tf-read-check-").toFile();
        try {
            LocalAudio audio = new LocalAudio(resolver, temp);
            ArrayList<Uri> candidates = new ArrayList<>(wavFiles);
            candidates.addAll(flacFiles);
            Uri source = null;
            LocalAudio.PcmSource nativeFormat = null;
            for (Uri uri : candidates) {
                LocalAudio.PcmSource candidate = audio.sourcePcm(uri);
                if (candidate != null && (candidate.rate == 44100 || candidate.rate == 48000)
                        && candidate.channels <= 2 && (candidate.bits == 16 || candidate.bits == 24 || candidate.bits == 32)) {
                    source = uri;
                    nativeFormat = candidate;
                    break;
                }
            }
            if (source == null) return "SKIP: authorized TF directory has no 44.1/48 kHz 16/24/32-bit mono or stereo PCM WAV/FLAC";
            File clip = new File(temp, "prefix.wav");
            boolean wav = wavFiles.contains(source);
            String preparation;
            if (wav) {
                copyWavPrefix(resolver, source, clip);
                preparation = "original integer PCM bytes";
            } else {
                PlatformPcmDecoder.Decoded decoded = PlatformPcmDecoder.decodePrefix(context, source, clip, FRAMES);
                preparation = "Android decoder prefix, " + decoded.bits + "-bit PCM";
            }
            Uri input = Uri.fromFile(clip);
            LocalAudio.PcmSource format = audio.sourcePcm(input);
            if (format == null || format.frames < 1 || format.frames > FRAMES) throw new AssertionError("bounded TF prefix");
            int rate = Math.multiplyExact(format.rate, 32);
            String preset = fixedPreset(format, rate);
            if (preset == null) throw new AssertionError("no validated fixed-point 32x preset for the TF sample");
            LocalAudio.Rendered cpu = audio.render(input, rate, preset, new JSONObject().put("pcmBackend", "cpu"));
            LocalAudio.Rendered gpu = audio.render(input, rate, preset, new JSONObject().put("pcmBackend", "adreno"));
            if (!gpu.facts.optBoolean("usedGpu") || gpu.facts.optLong("gpuDispatchBlocks") < 1) {
                throw new AssertionError("TF clip did not dispatch GPU: " + gpu.facts.optString("gpuFallbackReason"));
            }
            if (!Arrays.equals(Files.readAllBytes(cpu.wav.toPath()), Files.readAllBytes(gpu.wav.toPath()))) {
                throw new AssertionError("TF clip CPU/GPU WAV outputs differ");
            }
            if (cpu.facts.getInt("outputRate") != rate || gpu.facts.getInt("outputRate") != rate) {
                throw new AssertionError("TF clip output rate changed");
            }
            return "PASS: TF read-only prefix / " + (wav ? "WAV" : "FLAC") + " / " + preparation
                    + " / source " + nativeFormat.rate + " Hz / " + format.frames
                    + " frames / 32x " + rate + " Hz / " + preset + " / "
                    + gpu.facts.getLong("gpuDispatchBlocks") + " GPU blocks / CPU/GPU complete WAV byte-identical";
        } finally {
            File[] children = temp.listFiles();
            if (children != null) for (File child : children) child.delete();
            temp.delete();
        }
    }

    static String runAuto(Context context, String expectedSha) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        ArrayList<Uri> waves = new ArrayList<>(), ignoredFlacs = new ArrayList<>();
        for (UriPermission permission : resolver.getPersistedUriPermissions()) {
            Uri grant = permission.getUri();
            if (!permission.isReadPermission() || !PROVIDER.equals(grant.getAuthority())) continue;
            if (DocumentsContract.isTreeUri(grant)) {
                String tree = DocumentsContract.getTreeDocumentId(grant);
                if (tree.equals(TARGET) || TARGET.startsWith(tree.endsWith(":") ? tree : tree + "/")) {
                    collect(resolver, grant, TARGET, waves, ignoredFlacs, 0, 512);
                    break;
                }
            } else if (DocumentsContract.isDocumentUri(context, grant)) {
                String id = DocumentsContract.getDocumentId(grant);
                if (id.startsWith(TARGET + "/")) add(grant, id, waves, ignoredFlacs);
            }
        }
        if (waves.isEmpty()) throw new AssertionError("测试目录没有已授权的 WAV");
        File temp = Files.createTempDirectory(context.getCacheDir().toPath(), "tf-auto-check-").toFile();
        try {
            LocalAudio audio = new LocalAudio(resolver, temp);
            Uri selected = null;
            LocalAudio.PcmSource source = null;
            ArrayList<Uri> matchingDuration = new ArrayList<>();
            for (Uri wave : waves) {
                LocalAudio.PcmSource pcm = audio.sourcePcm(wave);
                if (pcm == null || pcm.rate != 44100 || pcm.bits != 16 || pcm.channels != 2) continue;
                double seconds = pcm.frames / 44100.0;
                if (seconds < 90.0 || seconds >= 93.0) continue;
                String name = documentName(wave);
                if (name.contains("威廉退尔") || name.contains("威廉退爾")
                        || name.toLowerCase(Locale.ROOT).contains("william tell")) {
                    selected = wave;
                    source = pcm;
                    break;
                }
                matchingDuration.add(wave);
            }
            if (selected == null && matchingDuration.size() == 1) {
                selected = matchingDuration.get(0);
                source = audio.sourcePcm(selected);
            }
            if (selected == null || source == null) throw new AssertionError("没有找到 91 秒的 44.1 kHz / 16 位 / 双声道威廉退尔测试曲");
            String name = documentName(selected);
            String preset = "poly-sinc-short-2s";
            LocalAudio.Rendered result = audio.render(selected, 1411200, preset,
                    new JSONObject().put("outputBits", 24).put("pcmBackend", "auto"));
            JSONObject facts = result.facts;
            String hash = sha256(result.wav);
            long blocks = facts.optLong("gpuDispatchBlocks", 0);
            if (!facts.optBoolean("usedGpu") || facts.optInt("gpuStageMask") != 1 || blocks < 2
                    || !"auto".equals(facts.optString("requestedBackend"))
                    || facts.optInt("inputRate") != 44100 || facts.optInt("bits") != 24
                    || facts.optInt("outputRate") != 1411200 || facts.optLong("inputFrames") != source.frames) {
                throw new AssertionError("TF 整曲自动档未达到预期： " + name + " SHA-256=" + hash + " facts=" + facts);
            }
            String reference = expectedSha == null || expectedSha.isEmpty() ? "4b4916b5bcda" : expectedSha.toLowerCase(Locale.ROOT);
            if (!reference.matches("[a-f0-9]{12,64}") || !hash.startsWith(reference)) {
                throw new AssertionError("TF 整曲 CPU 参考摘要不匹配：" + name + " SHA-256=" + hash + " expected=" + reference);
            }
            return "TF_AUTO_PASS source=" + name + " inputFrames=" + source.frames + " outputRate=1411200 outputBits=24"
                    + " stageMask=1 gpuBlocks=" + blocks + " outputBytes=" + result.wav.length() + " sha256=" + hash;
        } finally {
            File[] children = temp.listFiles();
            if (children != null) for (File child : children) Files.deleteIfExists(child.toPath());
            Files.deleteIfExists(temp.toPath());
        }
    }

    static String documentName(Uri uri) {
        String id = DocumentsContract.getDocumentId(uri);
        return id.substring(id.lastIndexOf('/') + 1);
    }

    private static String sha256(File file) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file.toPath())) {
            byte[] bytes = new byte[256 * 1024];
            for (int count; (count = input.read(bytes)) >= 0;) hash.update(bytes, 0, count);
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte value : hash.digest()) hex.append(String.format(Locale.ROOT, "%02x", value & 255));
        return hex.toString();
    }

    private static void collect(ContentResolver resolver, Uri tree, String id, ArrayList<Uri> wav,
                                ArrayList<Uri> flac, int depth, int limit) {
        if (depth > 2 || wav.size() + flac.size() >= limit) return;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id);
        ArrayList<String> nested = new ArrayList<>();
        try (Cursor rows = resolver.query(children, new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
            if (rows == null) return;
            while (rows.moveToNext() && wav.size() + flac.size() < limit) {
                String child = rows.getString(0);
                if (child == null || !child.startsWith(TARGET + "/")) continue;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(rows.getString(1))) nested.add(child);
                else add(DocumentsContract.buildDocumentUriUsingTree(tree, child), child, wav, flac);
            }
        }
        for (String directory : nested) collect(resolver, tree, directory, wav, flac, depth + 1, limit);
    }

    private static void add(Uri uri, String id, ArrayList<Uri> wav, ArrayList<Uri> flac) {
        String path = id.toLowerCase(Locale.ROOT);
        if (path.endsWith(".wav") || path.endsWith(".wave")) wav.add(uri);
        else if (path.endsWith(".flac")) flac.add(uri);
    }

    private static String fixedPreset(LocalAudio.PcmSource format, int rate) throws Exception {
        String[] names = NativeDsp.supportedPresetNamesForRates(format.rate, rate);
        ArrayList<String> ordered = new ArrayList<>(Arrays.asList(names));
        for (String preferred : new String[]{"gauss-short", "poly-sinc-short-lp"}) {
            if (ordered.remove(preferred)) ordered.add(0, preferred);
        }
        for (String preset : ordered) {
            try {
                JSONObject plan = new JSONObject(NativeDsp.pcmFilterInfo(format.rate, rate, format.channels, format.bits, preset, 0));
                org.json.JSONArray stages = plan.optJSONArray("stages");
                if (stages != null && stages.length() > 0 && stages.getJSONObject(0).optBoolean("usesFixed")) return preset;
            } catch (IOException ignored) {}
        }
        return null;
    }

    static ArrayList<Uri> authorizedWaves(Context context) {
        ContentResolver resolver = context.getContentResolver();
        ArrayList<Uri> waves = new ArrayList<>(), ignoredFlacs = new ArrayList<>();
        for (UriPermission permission : resolver.getPersistedUriPermissions()) {
            Uri grant = permission.getUri();
            if (!permission.isReadPermission() || !PROVIDER.equals(grant.getAuthority())) continue;
            if (DocumentsContract.isTreeUri(grant)) {
                String tree = DocumentsContract.getTreeDocumentId(grant);
                if (tree.equals(TARGET) || TARGET.startsWith(tree.endsWith(":") ? tree : tree + "/")) {
                    collect(resolver, grant, TARGET, waves, ignoredFlacs, 0, 512);
                    break;
                }
            } else if (DocumentsContract.isDocumentUri(context, grant)) {
                String id = DocumentsContract.getDocumentId(grant);
                if (id.startsWith(TARGET + "/")) add(grant, id, waves, ignoredFlacs);
            }
        }
        return waves;
    }

    private static void copyWavPrefix(ContentResolver resolver, Uri uri, File destination) throws IOException {
        copyWavSlice(resolver, uri, destination, 0, FRAMES);
    }

    static void copyWavSlice(ContentResolver resolver, Uri uri, File destination, long first, int frames) throws IOException {
        try (InputStream raw = resolver.openInputStream(uri);
             RandomAccessFile out = new RandomAccessFile(destination, "rw")) {
            if (raw == null) throw new IOException("TF source cannot be opened");
            DataInputStream input = new DataInputStream(new java.io.BufferedInputStream(raw, 8192));
            if (input.readInt() != 0x52494646) throw new IOException("TF input is not RIFF");
            input.readInt();
            if (input.readInt() != 0x57415645) throw new IOException("TF input is not WAV");
            byte[] format = null;
            int bytesLeft = 1024 * 1024;
            while (bytesLeft > 8) {
                int chunk = input.readInt();
                long declared = Integer.toUnsignedLong(Integer.reverseBytes(input.readInt()));
                int padding = (int) (declared & 1);
                bytesLeft -= 8;
                if (chunk == 0x64617461 && format != null) {
                    int stride = ByteBuffer.wrap(format).order(ByteOrder.LITTLE_ENDIAN).getShort(12) & 65535;
                    if (stride <= 0 || stride > 8) throw new IOException("Invalid WAV stride");
                    long start = Math.multiplyExact(first, stride);
                    int bytes = (int) Math.min((long) frames * stride, declared - declared % stride - start);
                    if (bytes <= 0) throw new IOException("Empty WAV data");
                    long left = start;
                    while (left > 0) {
                        long skipped = input.skip(left);
                        if (skipped == 0) {
                            input.readByte();
                            skipped = 1;
                        }
                        left -= skipped;
                    }
                    byte[] pcm = new byte[bytes];
                    input.readFully(pcm);
                    int pad = bytes & 1;
                    out.setLength(0);
                    out.writeInt(0x52494646);
                    out.writeInt(Integer.reverseBytes(4 + 8 + format.length + (format.length & 1) + 8 + bytes + pad));
                    out.writeInt(0x57415645); out.writeInt(0x666d7420); out.writeInt(Integer.reverseBytes(format.length));
                    out.write(format); if ((format.length & 1) != 0) out.writeByte(0);
                    out.writeInt(0x64617461); out.writeInt(Integer.reverseBytes(bytes)); out.write(pcm);
                    if (pad != 0) out.writeByte(0);
                    return;
                }
                if (declared + padding > bytesLeft) break;
                if (chunk == 0x666d7420 && declared >= 16 && declared <= 512) {
                    format = new byte[(int) declared];
                    input.readFully(format);
                    if (padding != 0) input.readByte();
                } else if (input.skipBytes((int) declared + padding) != declared + padding) break;
                bytesLeft -= (int) declared + padding;
            }
            throw new IOException("无法在 WAV 头部找到可读取的音频帧");
        }
    }
}
