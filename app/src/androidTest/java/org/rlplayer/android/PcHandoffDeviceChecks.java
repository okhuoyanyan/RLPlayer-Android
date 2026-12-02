package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

final class PcHandoffDeviceChecks {
    private static final int RATE = 44100;
    private static final int SECONDS = 40;
    private static final String ORIGINAL = "handoff-device-440.wav";
    private static final String OTHER = "handoff-device-next.wav";
    private static final String ACTION = "接续到电脑当前曲目";

    private interface Check { boolean ready() throws Exception; }

    static String run(Instrumentation test, String base) throws Exception {
        return run(test, base, "null");
    }

    static String run(Instrumentation test, String base, String backend) throws Exception {
        require("null".equals(backend) || "wasapi-shared".equals(backend), "仅接受 null 或 WASAPI 共享");
        boolean sharedOutput = "wasapi-shared".equals(backend);
        URI address = URI.create(base);
        require("http".equals(address.getScheme()) && "127.0.0.1".equals(address.getHost())
                && address.getPort() > 0 && address.getPort() != 8899, "仅接受明确指定的隔离测试 PC 回环端口");
        PcRemote pc = new PcRemote(base);
        JSONObject originalPc = pc.handoffStatus();
        String originalQueue = pc.handoffQueue().toString();
        require(originalPc.optBoolean("paused") && originalPc.getInt("queueIndex") == 0
                && originalPc.optBoolean("outShared") == sharedOutput && originalPc.optDouble("volDb") <= -120.0
                && originalPc.getString("current").replace('\\', '/').endsWith("/" + ORIGINAL)
                && originalPc.getDouble("cueStart") == -1 && originalPc.getDouble("cueEnd") == -1
                && Math.abs(originalPc.getDouble("dur") - SECONDS) < 0.01,
                "隔离 PC 必须已载入并暂停测试 WAV");

        Context context = test.getTargetContext();
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        SharedPreferences preferences = context.getSharedPreferences("pc-remote", Context.MODE_PRIVATE);
        String savedAddress = preferences.getString("address", null);
        File folder = new File(context.getCacheDir(), "pc-handoff-" + SystemClock.elapsedRealtimeNanos());
        require(folder.mkdir(), "建立隔离缓存");
        File first = new File(folder, ORIGINAL);
        File second = new File(folder, OTHER);
        MainActivity activity = null;
        PlaybackService diagnostic = null;
        try {
            createWave(first, 100);
            createWave(second, 147);
            MusicLibrary.Track source = track(first);
            MusicLibrary.Track other = track(second);
            activity = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            final MainActivity host = activity;
            await(() -> StudioListenChecks.activityIsBound(test, host), 8000, "Activity 绑定正常播放服务");
            PlaybackService player = host.outputService();
            PlaybackService.State initial = StudioListenChecks.read(test, player);
            require(!initial.playing && !initial.preparing, "请先暂停正常会话再运行诊断");
            isolation.begin(test, player);
            diagnostic = player;
            test.runOnMainSync(() -> {
                player.setRepeat(PlaybackService.REPEAT_OFF);
                player.setShuffle(false);
                player.setQueue(Arrays.asList(source, other), 0, "", 1, new JSONObject());
                host.openRemote();
                EditText field = find(dialog(host).getWindow().getDecorView(), EditText.class, null);
                require(field != null, "真实遥控面板地址输入");
                field.setText(base);
                press(host, "连接");
            });
            await(() -> buttonEnabled(test, host, ACTION), 8000, "遥控面板成功连接隔离 PC");
            await(() -> advancing(test, player, source.id, 3500), 12000, "手机测试曲实际推进");

            test.runOnMainSync(() -> {
                press(host, ACTION);
                press(host, "取消交接");
            });
            await(() -> buttonEnabled(test, host, ACTION), 8000, "遥控面板完成取消");
            PlaybackService.State cancelled = StudioListenChecks.read(test, player);
            require(cancelled.playing && source.id.equals(cancelled.track.id), "取消后原手机曲目仍在播放");

            test.runOnMainSync(() -> {
                press(host, ACTION);
                player.next();
            });
            await(() -> buttonEnabled(test, host, ACTION), 8000, "遥控面板取消过期交接");
            await(() -> advancing(test, player, other.id, 600), 12000, "切歌后真实播放头推进，未被交接暂停");
            require(pc.handoffStatus().optBoolean("paused"), "两次中止均未使隔离 PC 续播");

            test.runOnMainSync(() -> player.playQueueItem(0, "", 1, new JSONObject()));
            // The PC 3.4.x null sink catches up against its opening wall clock after a long pause.
            // Wait for the silent test sink to reach real-time pacing before testing the real UI handoff.
            if (!sharedOutput) {
                pc.resumeForHandoff();
                await(() -> pcPacesNormally(pc), 4500, "隔离 PC 静音后端已恢复实时推进");
            }
            await(() -> advancing(test, player, source.id, 5200), 12000, "重新播放原手机测试曲");
            AtomicLong clickedAt = new AtomicLong();
            AtomicLong clickedRevision = new AtomicLong();
            test.runOnMainSync(() -> {
                clickedAt.set(player.state().positionMs);
                clickedRevision.set(player.handoffRevision());
                press(host, ACTION);
            });
            try {
                await(() -> {
                    PlaybackService.State state = StudioListenChecks.read(test, player);
                    return state.paused && !state.playing && state.track != null && source.id.equals(state.track.id);
                }, 9000, "电脑确认后自动暂停手机");
            } catch (AssertionError failure) {
                PlaybackService.State state = StudioListenChecks.read(test, player);
                throw new AssertionError(failure.getMessage() + " · notice=" + notice(test, host)
                        + " · clickedMs=" + clickedAt.get() + " clickedRevision=" + clickedRevision.get()
                        + " phoneRevision=" + player.handoffRevision() + " phonePosMs=" + state.positionMs
                        + " phonePlaying=" + state.playing + " phonePaused=" + state.paused
                        + " phoneBuffering=" + state.buffering
                        + " samePhoneTrack=" + (state.track != null && source.id.equals(state.track.id))
                        + " · " + pcDiagnostic(pc), failure);
            }
            PlaybackService.State stopped = StudioListenChecks.read(test, player);
            JSONObject confirmedPc = pc.handoffStatus();
            long pcPosition = Math.round(confirmedPc.getDouble("pos") * 1000.0);
            require(confirmedPc.optBoolean("playing") && !confirmedPc.optBoolean("paused")
                    && confirmedPc.optBoolean("outShared") == sharedOutput
                    && originalPc.getString("current").equals(confirmedPc.getString("current"))
                    && confirmedPc.getInt("queueIndex") == 0 && Math.abs(pcPosition - stopped.positionMs) <= 1600
                    && stopped.positionMs >= clickedAt.get() && stopped.positionMs - clickedAt.get() <= 1800,
                    "电脑和手机停点与点击时的进度一致");
            SystemClock.sleep(250);
            require(Math.abs(StudioListenChecks.read(test, player).positionMs - stopped.positionMs) <= 120,
                    "暂停后的手机播放位置保持稳定");
            require(originalQueue.equals(pc.handoffQueue().toString()), "隔离 PC 队列无变化");
            pc.pause(true);
            await(() -> pc.handoffStatus().optBoolean("paused"), 3000, "隔离 PC 恢复暂停");
            pc.seekForHandoff(originalPc.getDouble("pos") / originalPc.getDouble("dur"));
            return "pcHandoff=true cancelRetainsPhone=true switchUninterrupted=true clickedMs=" + clickedAt.get()
                    + " phonePausedMs=" + stopped.positionMs + " pcConfirmedMs=" + pcPosition
                    + " androidPresentedFrames=" + stopped.presentedFrames + " pcBackend=" + backend
                    + " pcOutRate=" + confirmedPc.optInt("outRate") + " pcQueueUnchanged=true";
        } finally {
            try {
                if (activity != null) {
                    MainActivity host = activity;
                    test.runOnMainSync(() -> {
                        PlayerDialog panel = dialog(host);
                        if (panel != null) panel.dismiss();
                    });
                }
                if (diagnostic != null) isolation.restoreBeforeUnbind(test, diagnostic);
            } finally {
                if (activity != null) test.runOnMainSync(activity::finish);
                test.waitForIdleSync();
                if (savedAddress == null) preferences.edit().remove("address").commit();
                else preferences.edit().putString("address", savedAddress).commit();
                first.delete();
                second.delete();
                folder.delete();
                if (diagnostic != null) isolation.saveAndVerify();
            }
        }
    }

    private static MusicLibrary.Track track(File file) {
        return new MusicLibrary.Track("pc-handoff:" + file.getName(), Uri.fromFile(file), file.getName(),
                "", "", SECONDS * 1000L, RATE, 16, "audio/wav", null);
    }

    private static void createWave(File file, int period) throws Exception {
        int bytes = RATE * SECONDS * 4;
        ByteBuffer head = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        head.putInt(0x46464952).putInt(bytes + 36).putInt(0x45564157).putInt(0x20746d66)
                .putInt(16).putShort((short) 1).putShort((short) 2).putInt(RATE)
                .putInt(RATE * 4).putShort((short) 4).putShort((short) 16)
                .putInt(0x61746164).putInt(bytes);
        ByteBuffer block = ByteBuffer.allocate(RATE * 4).order(ByteOrder.LITTLE_ENDIAN);
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(head.array());
            for (int second = 0; second < SECONDS; second++) {
                block.clear();
                for (int i = 0; i < RATE; i++) {
                    int p = (second * RATE + i) % period * 100 / period;
                    short left = (short) (p < 50 ? p * 2 - 50 : 150 - p * 2);
                    block.putShort(left).putShort((short) -left);
                }
                output.write(block.array());
            }
        }
    }

    private static boolean advancing(Instrumentation test, PlaybackService player, String id, long position) {
        PlaybackService.State state = StudioListenChecks.read(test, player);
        require(state.error.isEmpty(), state.error);
        return state.playing && state.track != null && id.equals(state.track.id)
                && state.presentedFrames > 0 && state.positionMs >= position;
    }

    private static void press(MainActivity activity, String label) {
        View button = find(dialog(activity).getWindow().getDecorView(), TextView.class, label);
        require(button != null && button.isEnabled() && button.performClick(), "点击遥控面板 " + label);
    }

    private static boolean buttonEnabled(Instrumentation test, MainActivity activity, String label) {
        boolean[] enabled = {false};
        test.runOnMainSync(() -> {
            PlayerDialog sheet = dialog(activity);
            View button = sheet == null ? null : find(sheet.getWindow().getDecorView(), TextView.class, label);
            enabled[0] = button != null && button.isEnabled();
        });
        return enabled[0];
    }

    private static PlayerDialog dialog(MainActivity activity) {
        try {
            Field remote = MainActivity.class.getDeclaredField("remote");
            remote.setAccessible(true);
            Field panel = RemotePanel.class.getDeclaredField("panel");
            panel.setAccessible(true);
            return (PlayerDialog) panel.get(remote.get(activity));
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static String notice(Instrumentation test, MainActivity activity) {
        String[] result = {""};
        test.runOnMainSync(() -> {
            try {
                Field remote = MainActivity.class.getDeclaredField("remote");
                remote.setAccessible(true);
                Field notice = RemotePanel.class.getDeclaredField("notice");
                notice.setAccessible(true);
                Field diagnostic = RemotePanel.class.getDeclaredField("handoffDiagnostic");
                diagnostic.setAccessible(true);
                Object panel = remote.get(activity);
                result[0] = notice.get(panel) + " · " + diagnostic.get(panel);
            } catch (ReflectiveOperationException failure) {
                result[0] = failure.getClass().getSimpleName();
            }
        });
        return result[0];
    }

    private static String pcDiagnostic(PcRemote pc) {
        try {
            JSONObject state = pc.handoffStatus();
            return "pcPos=" + state.optDouble("pos") + " pcPaused=" + state.optBoolean("paused")
                    + " pcPlaying=" + state.optBoolean("playing") + " pcIndex=" + state.optInt("queueIndex", -1)
                    + " pcDuration=" + state.optDouble("dur");
        } catch (Exception failure) {
            return "pcStatus=" + failure.getClass().getSimpleName();
        }
    }

    private static boolean pcPacesNormally(PcRemote pc) throws Exception {
        JSONObject first = pc.handoffStatus();
        if (!first.optBoolean("playing") || first.optBoolean("paused")) return false;
        long sampleAt = SystemClock.elapsedRealtime();
        SystemClock.sleep(400);
        JSONObject second = pc.handoffStatus();
        double elapsed = (SystemClock.elapsedRealtime() - sampleAt) / 1000.0;
        double advance = second.getDouble("pos") - first.getDouble("pos");
        return second.optBoolean("playing") && !second.optBoolean("paused")
                && second.getInt("queueIndex") == 0 && advance >= elapsed - 0.2 && advance <= elapsed + 0.2
                && second.getDouble("pos") < SECONDS - 5;
    }

    private static <T extends View> T find(View view, Class<T> type, String label) {
        if (type.isInstance(view) && (label == null
                || label.contentEquals(((TextView) view).getText()))) return type.cast(view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int index = 0; index < group.getChildCount(); index++) {
                T found = find(group.getChildAt(index), type, label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void await(Check check, long timeout, String detail) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + timeout;
        do {
            if (check.ready()) return;
            SystemClock.sleep(40);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(detail);
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
