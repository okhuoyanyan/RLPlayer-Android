package org.rlplayer.android;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.OperationCanceledException;
import android.os.ParcelFileDescriptor;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.Locale;

final class AudioMetadata {
    static String embeddedLyrics(Context context, Uri uri) {
        return MetadataLyricsTags.read(context, uri);
    }

    static MetadataProvider.EditionFacts editionTags(Context context, MusicLibrary.Track track) {
        String year = "", genre = "";
        MediaMetadataRetriever reader = new MediaMetadataRetriever();
        try {
            reader.setDataSource(context, track.uri);
            year = tagYear(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR));
            if (year.isEmpty()) year = tagYear(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE));
            genre = tagGenre(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE));
        } catch (RuntimeException unavailable) {
            // Some Android extractors do not expose WAV text tags.
        } finally {
            try { reader.release(); } catch (IOException | RuntimeException unavailable) { }
        }
        if (Thread.currentThread().isInterrupted()) return null;
        if (track.mimeType.toLowerCase(Locale.ROOT).contains("wav")) {
            WaveMetadata wave = readWave(context, track.uri);
            if (wave != null) {
                String taggedYear = tagYear(wave.id3.get("TDRC"));
                if (taggedYear.isEmpty()) taggedYear = tagYear(wave.id3.get("TYER"));
                if (taggedYear.isEmpty()) taggedYear = tagYear(wave.info.get("TDRC"));
                if (!taggedYear.isEmpty()) year = taggedYear;
                String taggedGenre = tagGenre(mergeTag(wave, "TCON", "", ""));
                if (!taggedGenre.isEmpty()) genre = taggedGenre;
            }
        }
        return year.isEmpty() && genre.isEmpty() ? null : new MetadataProvider.EditionFacts(year, genre, "", "", "");
    }

    private static String tagYear(String value) {
        String text = value == null ? "" : value.trim();
        return text.matches("[12][0-9]{3}(?:[-./T ].*|[0-9]{4}(?:T.*)?)?") ? text.substring(0, 4) : "";
    }

    private static String tagGenre(String value) {
        String text = value == null ? "" : value.trim();
        return text.length() <= 120 && !text.matches("\\(?[0-9]+\\)?")
                && text.codePoints().noneMatch(p -> p == 0xfffd || Character.isISOControl(p)) ? text : "";
    }
    String title = "";
    String artist = "";
    String album = "";
    String albumArtist = "";
    String mime = "";
    long duration;
    int sampleRate;
    int bits;
    int trackNumber;
    int discNumber;
    int dsdRate, dsdLevel;
    boolean compilation;
    boolean wavMetadataRead;
    String artwork = "";

    static AudioMetadata read(Context context, Uri uri, String name, String mime, File artwork) {
        if (NetworkMusicSource.owns(context,uri)) try {
            var place=NetworkMusicSource.location(uri);
            var account=NetworkMusicSource.read(context,place.id()).connection();
            if (account.musicServer() && !place.path().isEmpty()) {
                String leaf=place.path().get(place.path().size()-1);
                AudioMetadata tagged=ServerMusicTransport.metadata(account,leaf,mime);
                if (tagged!=null && !dsdName(leaf,mime) && tagged.sampleRate>0 && tagged.duration>0) {
                    tagged.wavMetadataRead=true;
                    return tagged;
                }
            }
        } catch (java.io.IOException | IllegalArgumentException invalid) { /* ordinary file reader below */ }
        AudioMetadata result = new AudioMetadata();
        result.title = name;
        result.mime = mime;
        String lower = name.toLowerCase(Locale.ROOT);
        boolean waveHint = mime.toLowerCase(Locale.ROOT).contains("wav") || lower.endsWith(".wav") || lower.endsWith(".wave");
        WaveMetadata wave = waveHint ? readWave(context, uri) : null;
        if (wave == null) {
            result.detectPcm(context, uri);
            if (!waveHint && "audio/wav".equals(result.mime)) wave = readWave(context, uri);
        }
        if (wave != null) {
            result.wavMetadataRead = wave.complete;
            result.mime = "audio/wav";
            if (wave.sampleRate > 0) result.sampleRate = wave.sampleRate;
            if (wave.bits > 0) result.bits = wave.bits;
            if (wave.duration > 0) result.duration = wave.duration;
            if (!Thread.currentThread().isInterrupted() &&
                    (tryArtwork(wave.front, artwork) || tryArtwork(wave.other, artwork))) result.artwork = artwork.getName();
        }
        if (dsdName(uri.toString(), mime)) {
            LocalAudio.DsdSource dsd = new LocalAudio(context.getContentResolver(), context.getCacheDir()).sourceDsd(uri);
            if (dsd != null) {
                result.dsdRate = dsd.dsdRate;
                result.dsdLevel = dsd.level;
                result.sampleRate = dsd.pcmRate;
                result.bits = 1;
                result.mime = "audio/x-" + dsd.format.toLowerCase(Locale.ROOT);
            }
        }
        if (Thread.currentThread().isInterrupted()) throw new OperationCanceledException();
        MediaMetadataRetriever metadata = new MediaMetadataRetriever();
        try {
            metadata.setDataSource(context, uri);
            result.title = value(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE), name);
            result.artist = value(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST), "");
            result.album = value(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM), "");
            result.albumArtist = value(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST), "");
            result.trackNumber = ordinal(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER));
            result.discNumber = ordinal(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER));
            String compilation = value(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COMPILATION), "");
            result.compilation = "1".equals(compilation) || "true".equalsIgnoreCase(compilation) || "yes".equalsIgnoreCase(compilation);
            result.mime = value(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE), result.mime);
            long duration = positiveLong(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            if (duration != 0 && result.duration == 0) result.duration = duration;
            if (android.os.Build.VERSION.SDK_INT >= 31 && result.sampleRate == 0) {
                result.sampleRate = (int) positiveLong(
                        metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE));
            }
            if (result.artwork.isEmpty() && !Thread.currentThread().isInterrupted()) {
                byte[] image = metadata.getEmbeddedPicture();
                if (tryArtwork(image, artwork)) result.artwork = artwork.getName();
            }
        } catch (RuntimeException ignored) {
            // PCM headers and the document name still supply metadata for providers with limited support.
        } finally {
            try {
                metadata.release();
            } catch (IOException | RuntimeException ignored) {
                // A provider may already have closed its descriptor.
            }
        }
        if (Thread.currentThread().isInterrupted()) throw new OperationCanceledException();
        if (wave != null) {
            result.title = mergeTag(wave, "TIT2", result.title.equals(name) ? "" : result.title, name);
            result.artist = mergeTag(wave, "TPE1", result.artist, "");
            result.album = mergeTag(wave, "TALB", result.album, "");
            result.albumArtist = mergeTag(wave, "TPE2", result.albumArtist, "");
            result.trackNumber = mergeOrdinal(wave, "TRCK", result.trackNumber);
            result.discNumber = mergeOrdinal(wave, "TPOS", result.discNumber);
            String compilation = wave.id3.get("TCMP");
            if ("1".equals(compilation) || "true".equalsIgnoreCase(compilation)) result.compilation = true;
            else if ("0".equals(compilation) || "false".equalsIgnoreCase(compilation)) result.compilation = false;
        }
        if (ContainerAudio.supports(name,mime) || lower.endsWith(".m4a") || ContainerAudio.supports(uri.toString(),result.mime)) {
            try {
                var info=ContainerAudio.inspect(context,uri,null,0);
                result.sampleRate=info.getInt("rate");
                result.bits=info.getInt("bits");
                if(info.getLong("frames")>0)result.duration=info.getLong("frames")*1000/result.sampleRate;
                result.title=value(info.optString("title"),result.title);
                result.artist=value(info.optString("artist"),result.artist);
                result.album=value(info.optString("album"),result.album);
                result.albumArtist=value(info.optString("albumArtist"),result.albumArtist);
                if(result.trackNumber==0)result.trackNumber=ordinal(info.optString("track"));
                if(result.discNumber==0)result.discNumber=ordinal(info.optString("disc"));
                if(!lower.endsWith(".m4a")||"alac".equals(info.optString("codec")))
                    result.mime="audio/"+info.getString("codec");
            } catch (IOException | org.json.JSONException ignored) { /* Report the exact failure when opening for playback. */ }
        }
        if (result.sampleRate == 0) result.sampleRate = audioSampleRate(context, uri);
        return result;
    }

    private static WaveMetadata readWave(Context context, Uri uri) {
        try (AssetFileDescriptor asset = context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
            return asset == null ? null : readWaveAsset(asset);
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    static WaveMetadata readWaveAsset(AssetFileDescriptor asset) throws IOException {
        // The asset stream can expose a bounded channel with an asset-relative
        // size. Parse on a raw duplicate and apply the asset range exactly once.
        try (ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(
                ParcelFileDescriptor.dup(asset.getFileDescriptor()))) {
            return WaveMetadata.read(input.getChannel(), asset.getStartOffset(), asset.getDeclaredLength());
        }
    }

    private static String mergeTag(WaveMetadata wave, String key, String platform, String fallback) {
        String tagged = wave.id3.get(key);
        if (tagged != null) return tagged;
        if (!platform.isEmpty() && platform.codePoints().noneMatch(p -> p == 0xfffd || Character.isISOControl(p)))
            return platform;
        return wave.info.getOrDefault(key, fallback);
    }

    private static int mergeOrdinal(WaveMetadata wave, String key, int platform) {
        int tagged = ordinal(wave.id3.get(key));
        return tagged > 0 ? tagged : platform > 0 ? platform : ordinal(wave.info.get(key));
    }

    private static boolean tryArtwork(byte[] image, File target) {
        if (target == null) return false;
        try {
            return saveArtwork(image, target);
        } catch (IOException | RuntimeException unusable) {
            return false;
        }
    }

    private void detectPcm(Context context, Uri uri) {
        try (InputStream source = context.getContentResolver().openInputStream(uri)) {
            if (source == null) return;
            DataInputStream input = new DataInputStream(new BufferedInputStream(source));
            int signature = input.readInt();
            if (signature == 0x664c6143 && (input.readInt() & 0x7fffffff) == 34) {
                if (input.skipBytes(10) != 10) return;
                long packed = input.readLong();
                sampleRate = (int) (packed >>> 44);
                bits = (int) ((packed >>> 36) & 31) + 1;
                if (sampleRate > 0) duration = 1000 * (packed & ((1L << 36) - 1)) / sampleRate;
                mime = "audio/flac";
            } else if (signature == 0x52494646) {
                input.readInt();
                if (input.readInt() != 0x57415645) return;
                mime = "audio/wav";
                int budget = 1024 * 1024;
                int frameBytes = 0;
                while (budget >= 8) {
                    int chunk = input.readInt();
                    long bytes = Integer.toUnsignedLong(Integer.reverseBytes(input.readInt()));
                    if (chunk == 0x666d7420 && bytes >= 16) {
                        input.readShort();
                        input.readShort();
                        sampleRate = Integer.reverseBytes(input.readInt());
                        input.readInt();
                        frameBytes = Short.toUnsignedInt(Short.reverseBytes(input.readShort()));
                        bits = Short.toUnsignedInt(Short.reverseBytes(input.readShort()));
                        bytes -= 16;
                        budget -= 16;
                    }
                    if (chunk == 0x64617461 && sampleRate > 0 && frameBytes > 0) {
                        duration = 1000 * (bytes / frameBytes) / sampleRate;
                        return;
                    }
                    long padding = bytes + (bytes & 1);
                    if (padding > budget - 8 || input.skipBytes((int) padding) != padding) break;
                    budget -= 8 + (int) padding;
                }
            }
        } catch (IOException | SecurityException ignored) {
            // The platform retriever gets its own chance to read this file.
        }
    }

    private static int audioSampleRate(Context context, Uri uri) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(context, uri, Collections.emptyMap());
            for (int index = 0; index < extractor.getTrackCount(); index++) {
                MediaFormat info = extractor.getTrackFormat(index);
                String mime = info.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/") && info.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    return info.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Some providers do not expose a seekable descriptor.
        } finally {
            extractor.release();
        }
        return 0;
    }

    private static boolean saveArtwork(byte[] image, File target) throws IOException {
        if (image == null || image.length == 0 || image.length > 12 * 1024 * 1024) return false;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(image, 0, image.length, options);
        if (options.outWidth <= 0 || options.outHeight <= 0) return false;
        options.inSampleSize = 1;
        while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > 640) options.inSampleSize *= 2;
        options.inJustDecodeBounds = false;
        Bitmap bitmap = BitmapFactory.decodeByteArray(image, 0, image.length, options);
        if (bitmap == null) return false;
        return writeArtwork(bitmap, target);
    }

    static boolean sidecarArtwork(Context context, Uri uri, File target) {
        Bitmap bitmap = CoverBitmap.read(context.getContentResolver(), uri, 640);
        if (bitmap == null) return false;
        try { return writeArtwork(bitmap, target); }
        catch (IOException | RuntimeException unavailable) { return false; }
    }

    private static boolean writeArtwork(Bitmap bitmap, File target) throws IOException {
        File temp = null;
        try {
            temp = File.createTempFile("artwork-", ".jpg", target.getParentFile());
            try (FileOutputStream output = new FileOutputStream(temp)) {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 86, output)) return false;
            }
            return temp.renameTo(target);
        } finally {
            bitmap.recycle();
            if (temp != null) temp.delete();
        }
    }

    static boolean candidate(String name, String mime) {
        String lower = name.toLowerCase(Locale.ROOT);
        return mime.startsWith("audio/") || dsdName(name, mime)
                || lower.matches(".*\\.(wav|wave|flac|mp3|aac|m4a|ogg|opus|aiff|aif|alac|amr|wma|mka|ape|wv|tta|caf|mlp|thd)");
    }

    static boolean dsdName(String name, String mime) {
        String type = mime.toLowerCase(Locale.ROOT);
        String identifier = name.toLowerCase(Locale.ROOT);
        return type.contains("dsd") || type.contains("dsf") || type.contains("dff")
                || identifier.endsWith(".dsf") || identifier.endsWith(".dff");
    }

    private static String value(String data, String fallback) {
        return data == null || data.trim().isEmpty() ? fallback : data.trim();
    }

    private static long positiveLong(String data) {
        try {
            return Math.max(0, Long.parseLong(data));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static int ordinal(String text) {
        if (text == null) return 0;
        int separator = text.indexOf('/');
        long ordinal = positiveLong((separator >= 0 ? text.substring(0, separator) : text).trim());
        return ordinal > Integer.MAX_VALUE ? 0 : (int) ordinal;
    }
}
