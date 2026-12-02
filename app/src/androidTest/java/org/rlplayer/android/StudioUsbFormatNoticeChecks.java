package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.widget.TextView;
import org.json.JSONObject;
import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicReference;

final class StudioUsbFormatNoticeChecks {
    private static final String TAG = "studio-usb-format-notice";
    private final Instrumentation test;
    private final MainActivity activity;
    private final File proof;

    StudioUsbFormatNoticeChecks(Instrumentation test, MainActivity activity, Context target) throws Exception {
        this.test = test;
        this.activity = activity;
        proof = Files.createTempDirectory(target.getCacheDir().toPath(),"studio-usb-format-").toFile();
    }

    static String structure(Instrumentation test, Context target) throws Exception {
        MainActivity activity = (MainActivity)test.startActivitySync(
                new Intent(target,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            StudioUsbFormatNoticeChecks checks = new StudioUsbFormatNoticeChecks(test,activity,target);
            checks.screen();
            checks.capture("initial-hidden.png");
            return "STUDIO_USB_FORMAT_NOTICE_INITIAL_NODE_ATTACHED_AND_GONE";
        } finally {
            test.runOnMainSync(activity::finish);
        }
    }

    void screen() throws Exception {
        test.runOnMainSync(() -> activity.navigate(MainActivity.STUDIO));
        assertState(null);
    }

    void checkVisible(String expected) throws Exception {
        JSONObject observed = assertState(expected);
        capture("first-usb-format-visible.png");
        emit("LIVE",observed);
    }

    void checkStopped() throws Exception {
        JSONObject observed = assertState(null);
        capture("after-playback-notice-gone.png");
        emit("STOPPED",observed);
    }

    private JSONObject assertState(String expected) throws Exception {
        long until = SystemClock.elapsedRealtime()+2800;
        AtomicReference<TextView> field = new AtomicReference<>();
        AtomicReference<String> label = new AtomicReference<>("");
        Rect bounds = new Rect();
        final boolean[] valid = {false};
        do {
            test.runOnMainSync(() -> {
                View tree=activity.getWindow().getDecorView();
                View found=tree.findViewWithTag(TAG);
                field.set(found instanceof TextView ? (TextView)found : null);
                TextView notice=field.get();
                if (notice == null || !notice.isAttachedToWindow()) return;
                label.set(notice.getText().toString());
                if (expected == null) {
                    valid[0]=notice.getVisibility()==View.GONE && label.get().isEmpty() && !notice.isShown();
                } else if (label.get().equals(expected) && notice.isShown()
                        && notice.getImportantForAccessibility()==View.IMPORTANT_FOR_ACCESSIBILITY_YES) {
                    // In regular portrait/landscape, the top output card is visible.
                    valid[0]=notice.getGlobalVisibleRect(bounds) && !bounds.isEmpty();
                }
            });
            if (valid[0])
                return new JSONObject().put("nodeAttached",true).put("visible",expected!=null)
                        .put("actualText",label.get()).put("bounds",bounds.flattenToString());
            SystemClock.sleep(70);
        } while (SystemClock.elapsedRealtime()<until);
        if (field.get()==null)
            throw new AssertionError("Music Studio’s normal rendered layout did not attach the USB format notice");
        throw new AssertionError("Music Studio USB format notice had an unexpected visibility or text: " + label.get());
    }

    private void capture(String name) throws Exception {
        Bitmap screenshot = test.getUiAutomation().takeScreenshot();
        if (screenshot == null) {
            AtomicReference<Bitmap> copy = new AtomicReference<>();
            test.runOnMainSync(() -> {
                View view=activity.getWindow().getDecorView();
                if (view.getWidth()==0 || view.getHeight()==0) return;
                Bitmap bitmap=Bitmap.createBitmap(view.getWidth(),view.getHeight(),Bitmap.Config.ARGB_8888);
                view.draw(new Canvas(bitmap));
                copy.set(bitmap);
            });
            screenshot=copy.get();
        }
        if (screenshot == null) throw new AssertionError("Music Studio did not produce a screenshot or rendered view");
        try (var stream=Files.newOutputStream(new File(proof,name).toPath())) {
            if (!screenshot.compress(Bitmap.CompressFormat.PNG,100,stream))
                throw new AssertionError("could not save Studio format view");
        } finally { screenshot.recycle(); }
        emit("SCREENSHOT",new JSONObject().put("file","cache/"+proof.getName()+"/"+name));
    }

    private void emit(String stage, JSONObject result) {
        Bundle status=new Bundle();
        status.putString("stream","\nZISAN_PCM_STUDIO_NOTICE_"+stage+" "+result+"\n");
        test.sendStatus(0,status);
    }
}
