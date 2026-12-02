package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.IBinder;
import android.os.SystemClock;
import android.widget.ImageView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

final class AutoMetadataChecks {
    static String run(Instrumentation test) throws Exception {
        Context app = test.getTargetContext();
        SharedPreferences prefs = app.getSharedPreferences("player-ui", Context.MODE_PRIVATE);
        MetadataRepository original = MetadataRepository.get(app);
        Field instance = field(MetadataRepository.class, "instance"), queue = field(PlaybackService.class, "queue");
        Field activityPreferences = field(MainActivity.class, "preferences");
        Field cover = field(PlaybackService.class, "sessionCoverUri");
        Field images = field(MainActivity.class, "artworkViews");
        Method publish = PlaybackService.class.getDeclaredMethod("publish"); publish.setAccessible(true);
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(app);
        File input = File.createTempFile("auto-metadata-", ".wav", app.getCacheDir());
        String storage = input.getName() + "-cache";
        String settings = input.getName() + "-settings";
        SharedPreferences isolated = app.getSharedPreferences(settings, Context.MODE_PRIVATE);
        CountDownLatch initialLyric = new CountDownLatch(1), updatedLyric = new CountDownLatch(1), release = new CountDownLatch(1);
        byte[] image = jpeg();
        MetadataRepository mock = new MetadataRepository(app, new MetadataProvider((url, maximum) -> {
            if (url.contains("lrclib.net/api/get")) {
                if (url.contains("Test+Album")) updatedLyric.countDown(); else initialLyric.countDown();
                if (!release.await(20, TimeUnit.SECONDS)) throw new IOException("test lyrics held");
                return null;
            }
            if (url.contains("itunes.apple.com")) return ("{\"results\":[{\"trackName\":\"Test Song\",\"artistName\":\"Test Artist\","
                    + "\"collectionName\":\"Test Album\",\"artworkUrl100\":\"https://is1-ssl.mzstatic.com/test.jpg\"}]}")
                    .getBytes(StandardCharsets.UTF_8);
            if (url.endsWith("/test.jpg")) return image;
            return null;
        }), storage);
        AtomicReference<PlaybackService> service = new AtomicReference<>();
        CountDownLatch bound = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                service.set(((PlaybackService.LocalBinder) binder).service()); bound.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { service.set(null); }
        };
        MainActivity opened = null;
        boolean boundOk = false, diagnostic = false, swapped = false;
        try {
            Files.write(input.toPath(), wave());
            boundOk = app.bindService(PlaybackService.intent(app), connection, Context.BIND_AUTO_CREATE);
            require(boundOk && bound.await(8, TimeUnit.SECONDS), "绑定真实播放服务");
            PlaybackService player = service.get();
            require(onMain(test, () -> !player.state().playing && !player.state().preparing), "播放器须先处于暂停或停止");
            isolation.begin(test, player);
            diagnostic = true;
            SharedPreferences.Editor options = isolated.edit();
            for (Map.Entry<String, ?> row : prefs.getAll().entrySet()) {
                String key = row.getKey();
                Object value = row.getValue();
                if (value instanceof String) options.putString(key, (String) value);
                else if (value instanceof Boolean) options.putBoolean(key, (Boolean) value);
                else if (value instanceof Integer) options.putInt(key, (Integer) value);
                else if (value instanceof Long) options.putLong(key, (Long) value);
                else if (value instanceof Float) options.putFloat(key, (Float) value);
            }
            require(options.putBoolean("auto_metadata", false).commit(), "旧版关闭值只写入隔离夹具");
            instance.set(null, mock); swapped = true;
            MusicLibrary.Track old = track(input, ""), revised = track(input, "Test Album");
            test.runOnMainSync(() -> {
                player.setQueue(Collections.emptyList(), 0, "", 1, new JSONObject());
                player.enqueue(old);
            });
            opened = (MainActivity) test.startActivitySync(new Intent(app, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            MainActivity screen = opened;
            test.runOnMainSync(() -> {
                try { activityPreferences.set(screen, isolated); }
                catch (IllegalAccessException error) { throw new AssertionError(error); }
                player.playQueueItem(0, "", 1, new JSONObject());
            });
            require(initialLyric.await(8, TimeUnit.SECONDS), "初始同曲缺专辑，先进入被阻塞的歌词请求");
            require(mock.cover(old) == null, "标签不足时未缓存封面");
            test.runOnMainSync(() -> {
                try { queue.set(player, Collections.singletonList(revised)); publish.invoke(player); }
                catch (ReflectiveOperationException error) { throw new AssertionError(error); }
            });
            require(updatedLyric.await(8, TimeUnit.SECONDS), "同一曲目 ID 的新标签发起两路重新匹配");
            await(() -> onMain(test, () -> {
                Uri cache = mock.cover(revised);
                try {
                    return cache != null && cache.equals(cover.get(player)) && visibleCover(images.get(screen), revised.id);
                }
                catch (IllegalAccessException error) { throw new AssertionError(error); }
            }), "歌词仍阻塞时封面已显示且写入媒体会话");
            require(release.getCount() == 1 && mock.cover(old) == null, "新封面不会写到原来的不完整身份");
            return "AUTO_METADATA_PASS legacy disabled value ignored; same track reevaluated; cover reaches media session while lyrics are blocked";
        } finally {
            try {
                if (opened != null) { MainActivity activity = opened; test.runOnMainSync(activity::finish); }
                test.waitForIdleSync();
                release.countDown();
                if (swapped) instance.set(null, original);
                if (diagnostic && service.get() != null) isolation.restoreBeforeUnbind(test, service.get());
            } finally {
                try {
                    if (boundOk) app.unbindService(connection);
                    if (diagnostic) isolation.saveAndVerify();
                } finally {
                    for (File dir : java.util.List.of(new File(app.getCacheDir(), storage),
                            new File(app.getFilesDir(), storage + "-covers"))) {
                        File[] pictures = dir.listFiles();
                        if (pictures != null) for (File picture : pictures) Files.deleteIfExists(picture.toPath());
                        Files.deleteIfExists(dir.toPath());
                    }
                    app.deleteSharedPreferences(storage);
                    app.deleteSharedPreferences(storage + "-covers");
                    app.deleteSharedPreferences(settings);
                    Files.deleteIfExists(input.toPath());
                }
            }
        }
    }

    private static boolean visibleCover(Object registered, String trackId) {
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) registered).entrySet()) {
            if (!(entry.getKey() instanceof ImageView) || !(entry.getValue() instanceof MusicLibrary.Track)) continue;
            ImageView view = (ImageView) entry.getKey();
            MusicLibrary.Track track = (MusicLibrary.Track) entry.getValue();
            if (!track.id.equals(trackId) || !view.isAttachedToWindow() || !view.isShown()
                    || !(view.getDrawable() instanceof BitmapDrawable)) continue;
            Bitmap bitmap = ((BitmapDrawable) view.getDrawable()).getBitmap();
            if (bitmap == null || bitmap.isRecycled()) continue;
            int pixel = bitmap.getPixel(bitmap.getWidth() / 2, bitmap.getHeight() / 2);
            if (Math.abs(android.graphics.Color.red(pixel) - 198) < 10
                    && Math.abs(android.graphics.Color.green(pixel) - 140) < 10
                    && Math.abs(android.graphics.Color.blue(pixel) - 79) < 10) return true;
        }
        return false;
    }

    private static MusicLibrary.Track track(File input, String album) {
        return new MusicLibrary.Track(input.getName(), Uri.fromFile(input), "Test Song", "Test Artist",
                album, 18000, 44100, 16, "audio/wav", null);
    }
    private static byte[] wave() {
        int rate = 44100, bytes = rate * 18 * 4;
        return ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157).putInt(0x20746d66).putInt(16)
                .putShort((short) 1).putShort((short) 2).putInt(rate).putInt(rate * 4).putShort((short) 4)
                .putShort((short) 16).putInt(0x61746164).putInt(bytes).array();
    }
    private static byte[] jpeg() throws IOException {
        Bitmap bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(0xffc68c4f);
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            require(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, bytes), "真实测试 JPEG");
            return bytes.toByteArray();
        } finally { bitmap.recycle(); }
    }
    private static Field field(Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name); field.setAccessible(true); return field;
    }
    private static boolean onMain(Instrumentation test, BooleanSupplier predicate) {
        AtomicReference<Boolean> result = new AtomicReference<>(false);
        test.runOnMainSync(() -> result.set(predicate.getAsBoolean()));
        return result.get();
    }
    private static void await(BooleanSupplier predicate, String problem) {
        long deadline = SystemClock.elapsedRealtime() + 7000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate.getAsBoolean()) return;
            SystemClock.sleep(60);
        }
        throw new AssertionError(problem);
    }
    private static void require(boolean check, String problem) { if (!check) throw new AssertionError(problem); }
}
