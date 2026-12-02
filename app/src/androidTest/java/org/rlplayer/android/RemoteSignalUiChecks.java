package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import java.util.concurrent.FutureTask;

final class RemoteSignalUiChecks {
    static String run(Instrumentation test, Bundle args) throws Exception {
        Context context = test.getTargetContext();
        boolean screenshots = "1".equals(args.getString("remote_signal_screenshots"));
        FutureTask<Void> work = new FutureTask<>(() -> {
            for (boolean light : new boolean[]{false, true}) exercise(context, light, screenshots);
            return null;
        });
        test.runOnMainSync(work);
        work.get();
        return "REMOTE_SIGNAL_UI_PASS light and dark; 5 conclusions; per-stage GPU badge; aggregate GPU only; idle, offline, and live replacement";
    }

    private static void exercise(Context context, boolean light, boolean screenshots) throws Exception {
        PlayerUi ui = new PlayerUi(context, false, light);
        LinearLayout body = ui.stack();
        body.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
        body.setBackgroundColor(ui.panel);
        String[] states = {"direct", "yes", "lossy", "no", "unknown"};
        SignalChainTone[] tones = {SignalChainTone.DIRECT, SignalChainTone.YES,
                SignalChainTone.LOSSY, SignalChainTone.NO, SignalChainTone.UNKNOWN};
        for (int index = 0; index < states.length; index++) {
            String state = states[index];
            JSONObject snapshot = status(state).put("bitPerfectWhy", "PC reason: " + state);
            List<RemoteSignalFacts.Line> expected = RemoteSignalFacts.lines(snapshot);
            RemoteSignalChainCard.render(body, ui, expected);
            require(expected.get(0).tone() == tones[index], "explicit state maps the first row: " + state);
            LinearLayout first = (LinearLayout) body.getChildAt(0);
            checkMarker(first, tones[index], light);
            LinearLayout words = (LinearLayout) first.getChildAt(2);
            require(((TextView) words.getChildAt(0)).getCurrentTextColor() == tones[index].textColor(light)
                            && ((TextView) words.getChildAt(1)).getText().toString().equals("PC reason: " + state),
                    "first row retains the current reason and readable text");
            require(index == 0 || !hasText(body, "PC reason: " + states[index - 1]), "no previous track reason survives repaint");
            if (screenshots) capture(context, body, ui, state, light);
        }

        JSONObject source = status("yes");
        RemoteSignalChainCard.render(body, ui, RemoteSignalFacts.lines(source));
        checkMarker(row(body, UiStrings.t("电脑音源")), SignalChainTone.UNKNOWN, light);
        RemoteSignalChainCard.render(body, ui, RemoteSignalFacts.lines(source.put("srcLossy", false)));
        checkMarker(row(body, UiStrings.t("电脑音源")), SignalChainTone.YES, light);
        RemoteSignalChainCard.render(body, ui, RemoteSignalFacts.lines(source.put("srcLossy", true)));
        checkMarker(row(body, UiStrings.t("电脑音源")), SignalChainTone.LOSSY, light);

        JSONObject explicit = status("no").put("resample", true).put("gpuUsed", true).put("gpuResample", true)
                .put("gpuConv", false).put("conv", true).put("irGpu", true);
        List<RemoteSignalFacts.Line> rows = RemoteSignalFacts.lines(explicit);
        RemoteSignalChainCard.render(body, ui, rows);
        LinearLayout converter = row(body, UiStrings.t("采样率转换"));
        LinearLayout convolution = row(body, UiStrings.t("EQ / 卷积"));
        checkMarker(converter, SignalChainTone.NO, light);
        checkMarker(convolution, SignalChainTone.NO, light);
        require(hasText(converter, "GPU") && !hasText(convolution, "GPU"), "one real GPU stage and CPU convolution keep red markers");
        if (screenshots) capture(context, body, ui, "gpu-resample", light);

        JSONObject aggregate = status("no").put("resample", true).put("gpuUsed", true).put("gpu", true).put("irGpu", true);
        RemoteSignalChainCard.render(body, ui, RemoteSignalFacts.lines(aggregate));
        require(hasText(body, UiStrings.t("电脑未报告 GPU 参与环节")) && !hasText(body, "GPU"),
                "paired 3.6.9 aggregate GPU fact never highlights a specific operation");

        JSONObject conv = status("no").put("convGpu", true).put("resample", true).put("gpuResample", false);
        RemoteSignalChainCard.render(body, ui, RemoteSignalFacts.lines(conv));
        require(!hasText(row(body, UiStrings.t("采样率转换")), "GPU")
                        && hasText(row(body, UiStrings.t("EQ / 卷积")), "GPU"),
                "explicit convolution fact independently colors its badge");

        JSONObject stale = explicit.put("playing", false).put("paused", false).put("bitPerfectWhy", "old track");
        RemoteSignalChainCard.render(body, ui, RemoteSignalFacts.lines(stale));
        checkMarker((LinearLayout) body.getChildAt(0), SignalChainTone.UNKNOWN, light);
        require(!hasText(body, "old track") && !hasText(body, "GPU"), "stopped cannot reuse results from prior media");
        RemoteSignalChainCard.render(body, ui, RemoteSignalFacts.disconnected());
        require(hasText(body, UiStrings.t("电脑未连接")), "offline state receives its own unknown result");
    }

    private static JSONObject status(String state) throws Exception {
        return new JSONObject().put("id", "qa-" + state).put("playing", true).put("paused", false)
                .put("inRate", 44100).put("outRate", 44100).put("outBits", 16)
                .put("outBackend", "wasapi-exclusive").put("bitPerfect", state);
    }

    private static LinearLayout row(LinearLayout body, String title) {
        for (int index = 0; index < body.getChildCount(); index++) {
            View candidate = body.getChildAt(index);
            if (candidate instanceof LinearLayout layout && hasText(layout, title)) return layout;
        }
        throw new AssertionError("missing chain stage " + title);
    }

    private static void checkMarker(LinearLayout row, SignalChainTone tone, boolean light) {
        GradientDrawable marker = (GradientDrawable) row.getChildAt(0).getBackground();
        require(marker.getColor().getDefaultColor() == tone.color(light), "rendered chain marker: " + tone);
    }

    private static boolean hasText(View view, String wanted) {
        if (view instanceof TextView text && wanted.contentEquals(text.getText())) return true;
        if (view instanceof LinearLayout children) {
            for (int i = 0; i < children.getChildCount(); i++) if (hasText(children.getChildAt(i), wanted)) return true;
        }
        return false;
    }

    private static void capture(Context context, LinearLayout body, PlayerUi ui, String state, boolean light) throws Exception {
        int width = ui.dp(380);
        body.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int height = body.getMeasuredHeight();
        body.layout(0, 0, width, height);
        Bitmap frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        File file = new File(context.getCacheDir(), "remote-chain-" + (light ? "light-" : "dark-") + state + ".png");
        try (FileOutputStream output = new FileOutputStream(file)) {
            body.draw(new Canvas(frame));
            require(frame.compress(Bitmap.CompressFormat.PNG, 100, output), "saved screenshot " + file.getName());
        } finally { frame.recycle(); }
    }

    private static void require(boolean passed, String message) {
        if (!passed) throw new AssertionError(message);
    }
}
