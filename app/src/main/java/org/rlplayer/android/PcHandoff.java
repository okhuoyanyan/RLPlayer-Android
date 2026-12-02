package org.rlplayer.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.text.Normalizer;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class PcHandoff {
    private static final double CUE_TOLERANCE_SECONDS = 0.006;
    private static final double DURATION_TOLERANCE_SECONDS = 0.60;
    private static final double POSITION_TOLERANCE_SECONDS = 1.2;

    static final class Source {
        final String name;
        final double duration;
        final long cueStart75, cueEnd75;

        Source(String name, long durationMs, long cueStart75, long cueEnd75) {
            this.name = name;
            this.duration = durationMs / 1000.0;
            this.cueStart75 = cueStart75;
            this.cueEnd75 = cueEnd75;
        }
    }

    private static final class Match {
        final String path;
        final int index;

        Match(String path, int index) {
            this.path = path;
            this.index = index;
        }
    }

    static JSONObject transfer(PcRemote remote, Source source, long positionMs,
                               BooleanSupplier active) throws Exception {
        checkActive(active);
        Match match = find(remote.handoffQueue(), source);
        checkActive(active);
        JSONObject state = remote.handoffStatus();
        checkCurrent(state, match, source);
        double duration = state.getDouble("dur");
        double before = state.optDouble("pos", Double.NaN);
        final double target = positionMs / 1000.0;
        if (target < 0 || target >= duration - 2.0) {
            throw new IOException(UiStrings.t("手机当前曲目已接近结尾，请在下一首再交接"));
        }
        if (!state.optBoolean("paused")
                && !(state.optDouble("pos", Double.NaN) < duration - 2.0)) {
            throw new IOException(UiStrings.t("电脑可能即将切曲，请先暂停对应曲目"));
        }

        checkActive(active);
        double fraction = target / duration;
        remote.seekForHandoff(fraction);
        double pausedAfterSeek = Double.NaN;
        if (state.optBoolean("paused")) {
            checkActive(active);
            JSONObject seekPending = remote.handoffStatus();
            checkCurrent(seekPending, match, source);
            pausedAfterSeek = seekPending.optDouble("pos", Double.NaN);
            checkActive(active);
            remote.resumeForHandoff();
        }

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        long pollingStarted = System.nanoTime();
        StringBuilder earlyProgress = new StringBuilder();
        int samples = 0;
        double firstConfirmed = Double.NaN;
        while (System.nanoTime() < deadline) {
            checkActive(active);
            state = remote.handoffStatus();
            checkCurrent(state, match, source);
            double position = state.optDouble("pos", Double.NaN);
            if (samples++ < 6) {
                if (earlyProgress.length() > 0) earlyProgress.append(',');
                earlyProgress.append(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pollingStarted))
                        .append("ms=").append(position).append(state.optBoolean("paused") ? 'P' : 'R');
            }
            if (state.optBoolean("playing") && !state.optBoolean("paused")
                    && Math.abs(position - target) <= POSITION_TOLERANCE_SECONDS) {
                if (!Double.isFinite(firstConfirmed)) firstConfirmed = position;
                else if (position - firstConfirmed >= 0.08) {
                    checkActive(active);
                    Match latest = find(remote.handoffQueue(), source);
                    if (latest.index != match.index || !latest.path.equals(match.path)) {
                        throw new IOException(UiStrings.t("交接期间电脑队列发生变化"));
                    }
                    checkActive(active);
                    state = remote.handoffStatus();
                    checkCurrent(state, match, source);
                    if (!state.optBoolean("playing") || state.optBoolean("paused")
                            || !(Math.abs(state.optDouble("pos", Double.NaN) - target) <= POSITION_TOLERANCE_SECONDS)) {
                        throw new IOException(UiStrings.t("电脑播放进度已变化"));
                    }
                    checkActive(active);
                    return state;
                }
            } else {
                firstConfirmed = Double.NaN;
            }
            Thread.sleep(100);
        }
        throw new IOException(UiStrings.f("电脑没有确认从交接位置继续播放（目标 %1$s 秒，电脑最后进度 %2$s 秒）", target, state.optDouble("pos", Double.NaN)),
                new IOException("seekFraction=" + fraction + " before=" + before + " beforeResume="
                        + pausedAfterSeek + " polls=" + earlyProgress));
    }

    private static Match find(JSONObject queue, Source source) throws Exception {
        String name = filename(source.name);
        if (name.isEmpty() || !Double.isFinite(source.duration) || source.duration <= 0) {
            throw new IOException(UiStrings.t("手机缺少原文件名或时长，无法核对同一首曲目"));
        }
        JSONArray items = queue.getJSONArray("items");
        JSONArray cues = queue.getJSONArray("cues");
        if (cues.length() != items.length()) throw new IOException(UiStrings.t("电脑队列缺少分轨范围"));
        Match result = null;
        for (int index = 0; index < items.length(); index++) {
            String path = items.getString(index);
            if (!filename(path).equals(name)) continue;
            JSONArray cue = cues.getJSONArray(index);
            if (!sameCue(source, cue.getDouble(0), cue.getDouble(1))) continue;
            if (result != null) throw new IOException(UiStrings.t("电脑队列中有多个同名且分轨范围相同的候选"));
            result = new Match(path, index);
        }
        if (result == null) throw new IOException(UiStrings.t("电脑队列没有文件名和分轨范围一致的曲目"));
        return result;
    }

    private static void checkCurrent(JSONObject state, Match match, Source source) throws IOException {
        if (!state.optBoolean("playing") && !state.optBoolean("paused")
                || state.optBoolean("cd") || !state.optString("error").isEmpty()
                || match.index != state.optInt("queueIndex", -1)
                || !match.path.equals(state.optString("current"))
                || !sameCue(source, state.optDouble("cueStart", Double.NaN),
                        state.optDouble("cueEnd", Double.NaN))) {
            throw new IOException(UiStrings.t("请先在电脑载入队列中对应的同一首曲目"));
        }
        if (!(Math.abs(state.optDouble("dur", Double.NaN) - source.duration) <= DURATION_TOLERANCE_SECONDS)) {
            throw new IOException(UiStrings.t("电脑当前曲目的实际时长与手机不一致"));
        }
    }

    private static boolean sameCue(Source source, double start, double end) {
        return samePoint(source.cueStart75, start) && samePoint(source.cueEnd75, end);
    }

    private static boolean samePoint(long frame75, double seconds) {
        return frame75 < 0 ? seconds == -1
                : Math.abs(seconds - frame75 / 75.0) <= CUE_TOLERANCE_SECONDS;
    }

    private static String filename(String path) {
        String portable = path.replace('\\', '/');
        String tail = portable.substring(portable.lastIndexOf('/') + 1);
        return Normalizer.normalize(tail, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    private static void checkActive(BooleanSupplier active) throws IOException {
        if (Thread.currentThread().isInterrupted() || !active.getAsBoolean()) {
            throw new IOException(UiStrings.t("手机播放已改变或交接已取消"));
        }
    }
}
