package org.rlplayer.android;

import android.app.Instrumentation;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

final class RemoteLyricsFollowChecks {
    private static final double SEEK_TOLERANCE = .4;

    static String run(Instrumentation test, MainActivity activity, Bundle args, String address, JSONObject access,
                      JSONObject playing, boolean capture) throws Exception {
        previewContract();
        String first = args.getString("remote_ui_lyric_first", "");
        String second = args.getString("remote_ui_lyric_next", "");
        String word = args.getString("remote_ui_lyric_word", "");
        require(!first.isEmpty() && !second.isEmpty() && !first.equals(second), "提供两句不同的真实夹具歌词");
        String id = playing.getString("id");
        JSONObject lyrics = request(address, access, "GET", "/lyrics?id=" + RemoteModeTransport.encode(id), null);
        long end = SystemClock.elapsedRealtime() + 6500;
        while (lyrics.optString("text").isEmpty() && lyrics.optBoolean("pending") && SystemClock.elapsedRealtime() < end) {
            SystemClock.sleep(200);
            lyrics = request(address, access, "GET", "/lyrics?id=" + RemoteModeTransport.encode(id), null);
        }
        require(id.equals(lyrics.optString("id", id)) && !lyrics.optString("text").isEmpty(),
                "电脑返回了已点播曲目的同名 LRC");
        LocalLyrics document = LocalLyrics.parse(lyrics.getString("text"));
        require(document.timed, "实际 LRC 含有时间标签");
        int firstIndex = index(document, first), secondIndex = index(document, second);
        require(firstIndex >= 0 && secondIndex > firstIndex, "电脑 LRC 包含两句且时间顺序正确");
        double sourceOffset = lyrics.optDouble("timeOffset", 0);
        if (!Double.isFinite(sourceOffset)) sourceOffset = 0;
        long firstMs = document.lines.get(firstIndex).timeMs + 90;
        LocalLyrics.Line secondLine = document.lines.get(secondIndex);
        long secondMs = secondLine.timeMs + 90;
        if (!word.isEmpty()) {
            LocalLyrics.Word token = secondLine.words.stream()
                    .filter(item -> word.equals(secondLine.text.substring(item.start, item.end).trim())).findFirst()
                    .orElseThrow(() -> new AssertionError("第二句缺少指定词的真实逐词标签"));
            secondMs = Math.max(secondLine.timeMs, token.timeMs) + Math.min(80, (token.endMs - token.timeMs) / 2);
        }
        double firstAt = Math.max(0, firstMs / 1000.0 - sourceOffset);
        double secondAt = secondMs / 1000.0 - sourceOffset;
        double duration = playbackDuration(address, access, id, playing.optDouble("dur", 0));
        int sliderProgress = (int) Math.ceil(1000 * secondAt / duration);
        double previewAt = sliderProgress * duration / 1000;
        require(secondAt > firstAt && secondAt < duration
                        && document.active(Math.round((firstAt + sourceOffset) * 1000)) == firstIndex,
                String.format(java.util.Locale.ROOT,
                        "两处实际 LRC 时间应位于曲目时长内 firstAt=%.3fs secondAt=%.3fs playing.dur=%.3fs current.dur=%.3fs timeOffset=%.3fs",
                        firstAt, secondAt, playing.optDouble("dur", 0), duration, sourceOffset));

        seekAndCheckPause(address, access, id, firstAt);
        SignalChainChecks.orient(test, activity, false);
        test.runOnMainSync(() -> activity.navigate(MainActivity.NOW));
        StudioListenChecks.press(test, activity, UiStrings.t("电脑歌词"));
        String firstLabel = UiStrings.f("当前歌词 · %1$s", first);
        String secondLabel = UiStrings.f("当前歌词 · %1$s", second);
        await(() -> ExperienceUiChecks.has(test, firstLabel), "打开电脑歌词时首句跟随实际暂停位置");
        RemoteLyricsView surface = lyricsSurface(activity);
        ListView list = field(RemoteLyricsView.class, "list", surface, ListView.class);
        int before = firstVisible(test, list);

        ExperienceUiChecks.selectSheetOption(test, UiStrings.t("播放"));
        JSONObject running = waitForStatus(address, access, id, false, -1);
        seek(address, access, running, id, secondAt);
        assertPlayingLyric(test, surface, document, sourceOffset, address, access, id, secondIndex, firstLabel, secondLabel);
        boolean scrolled = secondIndex > firstIndex + 8;
        if (scrolled) await(() -> firstVisible(test, list) > before, "第二句在首屏之外时歌词自动滚动到它");

        seekAndCheckPause(address, access, id, firstAt);
        await(() -> ExperienceUiChecks.has(test, firstLabel) && !ExperienceUiChecks.has(test, secondLabel),
                "电脑跳回首句后手机高亮也回到首句");
        SeekBar slider = field(RemoteLyricsView.class, "timeline", surface, SeekBar.class);
        dragTimeline(test, slider, sliderProgress);
        await(() -> ExperienceUiChecks.has(test, secondLabel) && !ExperienceUiChecks.has(test, firstLabel),
                "暂停中拖动手机进度后显示已获电脑确认的目标歌词");
        waitForStatus(address, access, id, true, -1);
        if (!word.isEmpty()) await(() -> winnerWord(test, list, second, word), "远控歌词只高亮目标时间对应的词");
        if (capture) RemoteModeUiChecks.screenshot(test, test.getTargetContext(), "lyrics-follow");
        SystemClock.sleep(2200);
        ExperienceUiChecks.selectSheetOption(test, UiStrings.t("播放"));
        waitForStatus(address, access, id, false, previewAt);
        await(() -> ExperienceUiChecks.has(test, secondLabel), "手动恢复后电脑实际到达目标，手机保持真实读头的歌词");
        return "REMOTE_LYRICS_FOLLOW_PASS actual PC playing seek, paused handset slider preview, explicit resume to the target, autoScroll="
                + scrolled + ", wordTiming=" + !word.isEmpty();
    }

    private static void assertPlayingLyric(Instrumentation test, RemoteLyricsView surface, LocalLyrics document,
                                           double offset, String address, JSONObject access, String id,
                                           int expected, String previous, String expectedLabel) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 8500;
        boolean pcReached = false;
        String first = "", target = "", last = "";
        do {
            JSONObject pc = status(address, access);
            double pcPosition = pc.optDouble("pos", -1);
            int expectedAtPc = pcPosition < 0 ? -1 : document.active(Math.round((pcPosition + offset) * 1000));
            pcReached |= id.equals(pc.optString("id")) && pc.optBoolean("playing") && !pc.optBoolean("paused")
                    && expectedAtPc == expected;
            PhoneLyric phone = phoneLyric(test, surface);
            if (pcReached && phone.marked() == expected && phone.descriptions().contains(expectedLabel)
                    && !phone.descriptions().contains(previous)) return;
            last = String.format(java.util.Locale.ROOT,
                    "pc=%.3f/%s/%s active=%d phone=%s/%.3f/%s/%s active=%d mark=%d:%s rows=%s labels=%s",
                    pcPosition, pc.optBoolean("paused"), pc.optBoolean("playing"), expectedAtPc,
                    phone.clock(), phone.sampledPosition(), phone.paused(), phone.playing(), phone.active(),
                    phone.marked(), shortText(phone.markedText(), 18), shortText(phone.range(), 70),
                    shortText(phone.descriptions().toString(), 65));
            if (first.isEmpty()) first = last;
            if (pcReached && expectedAtPc == expected && target.isEmpty()) target = last;
            SystemClock.sleep(120);
        } while (SystemClock.elapsedRealtime() < deadline);
        String screenshot;
        try { screenshot = failureScreenshot(test); }
        catch (Exception unavailable) { screenshot = "截图不可读"; }
        throw new AssertionError("播放中电脑实际定位后手机未显示第二句或未清除上一行"
                + " · PC到达目标行=" + pcReached + " · expected=" + expected + " · cache=" + screenshot + "\n"
                + "first " + first + "\ntarget " + target + "\nlast " + last);
    }

    private static String shortText(String value, int limit) {
        return value.length() <= limit ? value : value.substring(0, limit) + "…";
    }

    private record PhoneLyric(String clock, double sampledPosition, boolean paused, boolean playing, int active,
                              int marked, String markedText, String range, List<String> descriptions) { }

    private static PhoneLyric phoneLyric(Instrumentation test, RemoteLyricsView surface) throws Exception {
        Field documentField = readable("document"), latestField = readable("latest"), clockField = readable("playbackClock");
        Field seenField = readable("seenAt"), offsetField = readable("sourceOffsetMs"), markedField = readable("highlighted");
        Field listField = readable("list");
        AtomicReference<PhoneLyric> sample = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try {
                LocalLyrics document = (LocalLyrics) documentField.get(surface);
                JSONObject latest = (JSONObject) latestField.get(surface);
                TextView clock = (TextView) clockField.get(surface);
                ListView list = (ListView) listField.get(surface);
                long offset = offsetField.getLong(surface);
                int marked = markedField.getInt(surface);
                long position = latest == null ? -1 : RemoteLyricsView.positionMs(latest, SystemClock.elapsedRealtime() - seenField.getLong(surface));
                int active = position < 0 || document == null ? -1 : document.active(position + offset);
                String markedText = document != null && marked >= 0 && marked < document.lines.size()
                        ? document.lines.get(marked).text : "";
                List<String> descriptions = new ArrayList<>();
                List<String> visibleText = new ArrayList<>();
                for (int i = 0; i < list.getChildCount(); i++) {
                    if (!(list.getChildAt(i) instanceof TextView row) || !row.isShown()) continue;
                    if (row.getContentDescription() != null) descriptions.add(row.getContentDescription().toString());
                    visibleText.add(row.getText().toString());
                }
                String range = list.getFirstVisiblePosition() + "–" + list.getLastVisiblePosition() + " " + visibleText;
                sample.set(new PhoneLyric(clock.getText().toString(), latest == null ? -1 : latest.optDouble("pos", -1),
                        latest != null && latest.optBoolean("paused"), latest != null && latest.optBoolean("playing"),
                        active, marked, markedText, range, descriptions));
            } catch (IllegalAccessException inaccessible) { throw new AssertionError(inaccessible); }
        });
        return sample.get();
    }

    private static Field readable(String name) throws NoSuchFieldException {
        Field field = RemoteLyricsView.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static String failureScreenshot(Instrumentation test) throws Exception {
        android.graphics.Bitmap frame = test.getUiAutomation().takeScreenshot();
        if (frame == null) return "截图不可读";
        try {
            File file = File.createTempFile("remote-ui-lyrics-follow-failed-", ".png", test.getTargetContext().getCacheDir());
            try (FileOutputStream output = new FileOutputStream(file)) {
                require(frame.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output), "写入远控歌词失败截图");
            }
            return file.getAbsolutePath();
        } finally { frame.recycle(); }
    }

    private static void previewContract() throws Exception {
        RemoteSeekPreview preview = new RemoteSeekPreview();
        JSONObject base = new JSONObject().put("id", "a").put("dur", 100).put("pos", 5).put("paused", true).put("handoffRevision", "10");
        JSONObject confirmed = new JSONObject(base.toString()).put("handoffRevision", "11");
        RemoteSignalFacts.Position track = RemoteSignalFacts.position(base);
        preview.accepted(track, 1, base, confirmed, base, 30);
        require(preview.pendingPosition(base, 1) == 30 && preview.pendingPosition(confirmed, 1) == 30,
                "同曲暂停定位的自身版本更新仍能预览");
        require(Double.isNaN(preview.pendingPosition(new JSONObject(confirmed.toString()).put("pos", 14), 1)), "外部实际定位清除预览");
        preview.accepted(track, 1, base, confirmed, base, 30);
        require(Double.isNaN(preview.pendingPosition(new JSONObject(confirmed.toString()).put("paused", false), 1)), "恢复后清除预览");
        preview.accepted(track, 1, base, confirmed, base, 30);
        require(Double.isNaN(preview.pendingPosition(new JSONObject(confirmed.toString()).put("handoffRevision", "12"), 1)), "外部位置版本改变清除预览");
        preview.accepted(track, 1, base, confirmed, base, 30);
        require(Double.isNaN(preview.pendingPosition(base, 2)), "换连接清除预览");
    }

    private static JSONObject waitForStatus(String address, JSONObject access, String id, boolean paused, double position)
            throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 8000;
        JSONObject state;
        do {
            state = status(address, access);
            double reported = state.optDouble("pos", -1);
            if (id.equals(state.optString("id")) && state.optBoolean("paused") == paused
                    && (paused || state.optBoolean("playing"))
                    && (position < 0 || reported >= position - .6 && reported <= position + .9)) return state;
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(String.format(java.util.Locale.ROOT,
                "电脑真实状态未达到目标 paused=%s pos=%.3fs expected=%.3fs", state.optBoolean("paused"), state.optDouble("pos"), position));
    }

    private static void seekAndCheckPause(String address, JSONObject access, String id, double at) throws Exception {
        JSONObject state = status(address, access);
        if (state.optBoolean("paused")) {
            // PC accepts seek while paused but applies it only once decoding resumes.
            command(address, access, new JSONObject().put("action", "resume"));
            long resumeDeadline = SystemClock.elapsedRealtime() + 5000;
            do {
                state = status(address, access);
                require(id.equals(state.optString("id")), "电脑恢复解码时曲目改变");
                if (state.optBoolean("playing") && !state.optBoolean("paused")) break;
                SystemClock.sleep(75);
            } while (SystemClock.elapsedRealtime() < resumeDeadline);
            require(state.optBoolean("playing") && !state.optBoolean("paused"), "电脑没有恢复实际解码");
        }
        seek(address, access, state, id, at);
        long deadline = SystemClock.elapsedRealtime() + 8000;
        boolean requestedPause = false;
        do {
            state = status(address, access);
            require(id.equals(state.optString("id")), "电脑跳转过程中曲目改变");
            if (Math.abs(state.optDouble("pos") - at) <= SEEK_TOLERANCE) {
                if (state.optBoolean("paused")) return;
                if (state.optBoolean("playing") && !requestedPause) {
                    command(address, access, new JSONObject().put("action", "pause"));
                    requestedPause = true;
                }
            }
            SystemClock.sleep(75);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(String.format(java.util.Locale.ROOT,
                "未达到电脑真实暂停和目标时间 target=%.3fs pos=%.3fs paused=%s playing=%s tolerance=%.3fs",
                at, state.optDouble("pos"), state.optBoolean("paused"), state.optBoolean("playing"), SEEK_TOLERANCE));
    }

    private static double playbackDuration(String address, JSONObject access, String id, double original) throws Exception {
        if (Double.isFinite(original) && original > 0) return original;
        long deadline = SystemClock.elapsedRealtime() + 10000;
        do {
            JSONObject current = status(address, access);
            double duration = current.optDouble("dur", 0);
            if (id.equals(current.optString("id")) && Double.isFinite(duration) && duration > 0) return duration;
            SystemClock.sleep(120);
        } while (SystemClock.elapsedRealtime() < deadline);
        return 0;
    }

    static void restore(String address, JSONObject access, JSONObject previous) throws Exception {
        String id = previous.optString("id");
        boolean paused = previous.optBoolean("paused");
        if (id.isEmpty() || (!paused && !previous.optBoolean("playing"))) {
            command(address, access, new JSONObject().put("action", "stop"));
            return;
        }
        command(address, access, new JSONObject().put("action", "play").put("id", id));
        JSONObject ready;
        long deadline = SystemClock.elapsedRealtime() + 8000;
        do {
            ready = status(address, access);
            if (ready.optBoolean("playing") && id.equals(ready.optString("id"))) break;
            SystemClock.sleep(120);
        } while (SystemClock.elapsedRealtime() < deadline);
        require(id.equals(ready.optString("id")), "恢复测试前的电脑曲目");
        double position = previous.optDouble("pos", -1);
        if (Double.isFinite(position) && position >= 0 && RemoteSignalFacts.position(ready) != null) {
            if (paused) {
                seekAndCheckPause(address, access, id, position);
                return;
            }
            seek(address, access, ready, id, position);
        }
        if (paused) command(address, access, new JSONObject().put("action", "pause"));
    }

    private static void seek(String address, JSONObject access, JSONObject state, String id, double at) throws Exception {
        RemoteSignalFacts.Position current = RemoteSignalFacts.position(state);
        require(current != null && id.equals(current.id()), "电脑曲目支持真实定位");
        JSONObject form = new JSONObject().put("action", "seek").put("id", id).put("seconds", Double.toString(at));
        if (!current.revision().isEmpty()) form.put("ifRevision", current.revision());
        command(address, access, form);
    }

    static JSONObject status(String address, JSONObject access) throws Exception {
        JSONObject response = request(address, access, "GET", "/status", null);
        JSONObject nested = response.optJSONObject("status");
        return nested == null ? response : nested;
    }

    private static JSONObject request(String address, JSONObject access, String method, String path, JSONObject form)
            throws Exception {
        return RemoteModeUiChecks.request(address, access, method, path, form);
    }

    private static void command(String address, JSONObject access, JSONObject form) throws Exception {
        request(address, access, "POST", "/command", form);
    }

    private static int index(LocalLyrics document, String text) {
        for (int i = 0; i < document.lines.size(); i++) if (document.lines.get(i).text.equals(text)) return i;
        return -1;
    }

    private static RemoteLyricsView lyricsSurface(MainActivity host) throws Exception {
        RemotePlaybackViews views = field(MainActivity.class, "remoteViews", host, RemotePlaybackViews.class);
        return field(RemotePlaybackViews.class, "remoteLyrics", views, RemoteLyricsView.class);
    }

    private static <T> T field(Class<?> owner, String name, Object instance, Class<T> type) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(instance));
    }

    private static void dragTimeline(Instrumentation test, SeekBar slider, int target) {
        float[] points = new float[3];
        test.runOnMainSync(() -> {
            int[] location = new int[2];
            slider.getLocationOnScreen(location);
            boolean rtl = slider.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            int width = slider.getWidth() - slider.getPaddingLeft() - slider.getPaddingRight();
            require(slider.isEnabled() && width > 0, "真实远控歌词进度条可拖动");
            float left = location[0] + slider.getPaddingLeft();
            float from = slider.getProgress() / 1000f, to = target / 1000f;
            points[0] = left + (rtl ? 1 - from : from) * width;
            points[1] = left + (rtl ? 1 - to : to) * width;
            points[2] = location[1] + slider.getHeight() / 2f;
        });
        long start = SystemClock.uptimeMillis();
        for (int step = 0; step <= 8; step++) {
            int action = step == 0 ? MotionEvent.ACTION_DOWN : step == 8 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            MotionEvent touch = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                    points[0] + (points[1] - points[0]) * step / 8, points[2], 0);
            touch.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            try { test.sendPointerSync(touch); }
            finally { touch.recycle(); }
            SystemClock.sleep(28);
        }
    }

    private static int firstVisible(Instrumentation test, ListView list) {
        int[] result = new int[1];
        test.runOnMainSync(() -> result[0] = list.getFirstVisiblePosition());
        return result[0];
    }

    private static boolean winnerWord(Instrumentation test, ListView list, String line, String wanted) {
        AtomicReference<Boolean> match = new AtomicReference<>(false);
        test.runOnMainSync(() -> {
            for (int i = 0; i < list.getChildCount(); i++) {
                View item = list.getChildAt(i);
                if (!(item instanceof TextView label) || !(label.getText() instanceof Spanned text)
                        || !line.contentEquals(text)) continue;
                for (ForegroundColorSpan span : text.getSpans(0, text.length(), ForegroundColorSpan.class)) {
                    if (wanted.equals(text.subSequence(text.getSpanStart(span), text.getSpanEnd(span)).toString().trim()))
                        match.set(true);
                }
            }
        });
        return match.get();
    }

    private static void await(BooleanSupplier condition, String detail) {
        long deadline = SystemClock.elapsedRealtime() + 9000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(100);
        }
        throw new AssertionError(detail);
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
