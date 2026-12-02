package org.rlplayer.android.cast;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.rlplayer.android.PhysicalRemote;
import org.rlplayer.android.PlayerUi;
import org.rlplayer.android.PlayerDialog;
import org.rlplayer.android.ScreenDirection;
import org.rlplayer.android.UiStrings;

import java.util.ArrayList;
import java.util.List;

public final class CastActivity extends Activity {
    private static final int PICK_MEDIA = 106;
    public static final String MEDIA_URI = "org.rlplayer.android.cast.MEDIA_URI";
    public static final String CUE_TRACK_ID = "org.rlplayer.android.cast.CUE_TRACK_ID";
    private CastSession session;
    private PlayerUi ui;
    private LinearLayout page, deviceList;
    private TextView trackName, trackFormat, transport, status, receiverFormat, emptyDevices;
    private View back, search, manual, trackCard;
    private boolean foreground, pendingInitialScan, displayedBusy;
    private List<UpnpRenderer> displayed = new ArrayList<>();
    private UpnpRenderer displayedSelection;
    private final Runnable listener = this::update;

    @Override protected void attachBaseContext(Context base) { super.attachBaseContext(UiStrings.wrap(base)); }

    @Override protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        ScreenDirection.apply(this);
        session = CastSession.get(this);
        pendingInitialScan = savedState == null && !session.active() && session.devices().isEmpty();
        if (savedState == null && !session.active()) {
            String cue = getIntent().getStringExtra(CUE_TRACK_ID);
            String source = getIntent().getStringExtra(MEDIA_URI);
            if (cue != null) session.loadCueId(cue);
            else if (source != null && !source.isEmpty()) session.load(Uri.parse(source));
        }
        build();
    }

    @Override protected void onStart() {
        super.onStart();
        foreground = true;
        session.addListener(listener);
        update();
    }
    @Override protected void onStop() {
        foreground = false;
        session.removeListener(listener);
        super.onStop();
    }
    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        build();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        View focus = getCurrentFocus();
        return PhysicalRemote.closeKeyboard(event, focus) || super.dispatchKeyEvent(PhysicalRemote.map(event, focus));
    }

    @Override public void onBackPressed() {
        finish();
    }

    private void build() {
        PhysicalRemote.Anchor previous = PhysicalRemote.remember(page, getCurrentFocus());
        boolean light = getSharedPreferences("player-ui", MODE_PRIVATE).getBoolean("light", false);
        ui = new PlayerUi(this, false, light);
        getWindow().setStatusBarColor(ui.bg);
        getWindow().setNavigationBarColor(ui.bg);
        getWindow().getDecorView().setSystemUiVisibility(light ?
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
        page = ui.stack();
        page.setBackgroundColor(ui.bg);
        if (Build.VERSION.SDK_INT >= 35) page.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets areas = insets.getInsets(android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.displayCutout());
            view.setPadding(areas.left, areas.top, areas.right, areas.bottom);
            return insets;
        });
        LinearLayout top = ui.row();
        back = ui.iconButton("back", UiStrings.t("返回，保留投放"), this::finish);
        back.setTag("cast-back");
        back.setFocusedByDefault(true);
        top.addView(back, ui.size(52, 52));
        top.addView(ui.label(UiStrings.t("UPnP 投放"), 22, ui.ink, true), ui.weight());
        page.addView(top, ui.size(-1, 54));
        ui.rule(page);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = ui.stack();
        content.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(22));
        LinearLayout devices = ui.stack(), playback = ui.stack();
        boolean wide = getResources().getConfiguration().screenWidthDp >= 640;
        LinearLayout blocks = wide ? ui.row() : ui.stack();
        blocks.setGravity(Gravity.TOP);
        blocks.addView(devices, wide ? ui.weight() : ui.size(-1, -2));
        ui.gap(blocks, wide ? 24 : 18);
        blocks.addView(playback, wide ? ui.weight() : ui.size(-1, -2));
        content.addView(blocks, ui.size(-1, -2));

        LinearLayout head = ui.row();
        head.addView(ui.label(UiStrings.t("播放设备"), 17, ui.ink, true), ui.weight());
        search = ui.iconButton("search", UiStrings.t("重新扫描"), session::discover);
        search.setTag("cast-search");
        head.addView(search, ui.size(48, 48));
        manual = ui.iconButton("plus", UiStrings.t("手动添加设备"), this::manualAddress);
        manual.setTag("cast-manual");
        head.addView(manual, ui.size(48, 48));
        devices.addView(head);
        deviceList = ui.stack();
        deviceList.setBackground(ui.box(ui.panel, 14, true));
        deviceList.setClipToOutline(true);
        devices.addView(deviceList, ui.size(-1, -2));
        receiverFormat = ui.label("", 12, ui.muted, false);
        receiverFormat.setPadding(ui.dp(6), ui.dp(8), ui.dp(6), 0);
        devices.addView(receiverFormat);

        TextView sourceTitle = ui.label(UiStrings.t("手机音源"), 17, ui.ink, true);
        sourceTitle.setGravity(Gravity.CENTER_VERTICAL);
        playback.addView(sourceTitle, ui.size(-1, 44));
        LinearLayout card = ui.row();
        card.setMinimumHeight(ui.dp(74));
        card.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        card.setBackground(ui.box(ui.panel, 14, true));
        View note = ui.symbol("music", ui.accent);
        note.setBackground(ui.box(ui.tint, 9, false));
        card.addView(note, ui.size(40, 40));
        ui.gap(card, 12);
        LinearLayout meta = ui.stack();
        trackName = ui.label("", 16, ui.ink, true);
        trackName.setMaxLines(2);
        trackName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        meta.addView(trackName);
        trackFormat = ui.label("", 12, ui.muted, false);
        meta.addView(trackFormat);
        card.addView(meta, ui.weight());
        card.addView(ui.symbol("forward", ui.muted), ui.size(22, 22));
        ui.click(card, UiStrings.t("选择投放音源"), this::pick);
        trackCard = card;
        trackCard.setTag("cast-source");
        playback.addView(card, ui.size(-1, -2));
        ui.gap(playback, 12);
        transport = ui.chip("", true, () -> { if (session.active()) session.stop(); else session.start(); });
        transport.setTag("cast-transport");
        playback.addView(transport, ui.size(-1, 48));
        status = ui.label("", 13, ui.muted, false);
        status.setPadding(ui.dp(4), ui.dp(10), ui.dp(4), 0);
        playback.addView(status);
        scroll.addView(content);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(page);
        displayed = null;
        update();
        if (!page.isInTouchMode() && (previous == null || !previous.restore(page))) page.restoreDefaultFocus();
    }

    private void update() {
        if (transport == null) return;
        boolean active = session.active(), busy = session.busy();
        List<UpnpRenderer> found = session.devices();
        UpnpRenderer selected = session.selection();
        if (displayed == null || !displayed.equals(found) || selected != displayedSelection || displayedBusy != (busy || active)) {
            displayed = new ArrayList<>(found);
            displayedSelection = selected;
            displayedBusy = busy || active;
            drawDevices(found, selected, displayedBusy);
        }
        String media = session.mediaName();
        trackName.setText(media.isEmpty() ? UiStrings.t("选择音频文件") : media);
        trackFormat.setText(session.mediaFormat());
        trackFormat.setVisibility(trackFormat.length() == 0 ? View.GONE : View.VISIBLE);
        receiverFormat.setText(session.receiverFormats());
        receiverFormat.setVisibility(receiverFormat.length() == 0 ? View.GONE : View.VISIBLE);
        transport.setText(active ? UiStrings.t("停止投放") : UiStrings.t("开始投放"));
        enable(transport, active || (!busy && selected != null && !media.isEmpty()));
        enable(search, !busy && !active);
        enable(manual, !busy && !active);
        trackCard.setEnabled(!busy && !active);
        String message = session.status();
        boolean scanning = message.equals(UiStrings.t("正在搜索局域网接收端…"));
        if (emptyDevices != null) emptyDevices.setText(scanning ? message : UiStrings.t("尚未找到接收端"));
        status.setText(message);
        status.setVisibility(message.isEmpty() || (scanning && emptyDevices != null)
                || message.equals(UiStrings.t("选择手机音频与同一局域网的接收端。")) ?
                View.GONE : View.VISIBLE);
        if (pendingInitialScan && foreground && !busy && !active) {
            pendingInitialScan = false;
            session.discover();
        }
    }

    private void drawDevices(List<UpnpRenderer> devices, UpnpRenderer selected, boolean locked) {
        View focused = deviceList.findFocus();
        Object receiverKey = deviceList.isInTouchMode() || focused == null ? null : focused.getTag();
        deviceList.removeAllViews();
        emptyDevices = null;
        if (devices.isEmpty()) {
            emptyDevices = ui.label("", 14, ui.muted, false);
            emptyDevices.setGravity(Gravity.CENTER);
            deviceList.addView(emptyDevices, ui.size(-1, 72));
        }
        for (UpnpRenderer device : devices) {
            if (deviceList.getChildCount() > 0) ui.rule(deviceList);
            String identity = device.controlUrl.toExternalForm();
            boolean chosen = selected != null && identity.equals(selected.controlUrl.toExternalForm());
            LinearLayout row = ui.row();
            row.setTag("cast-device:" + identity);
            row.setPadding(ui.dp(13), ui.dp(8), ui.dp(13), ui.dp(8));
            row.setMinimumHeight(ui.dp(58));
            row.addView(ui.symbol(device.desktopReceiver ? "pc" : "speaker", chosen ? ui.accent : ui.copy), ui.size(30, 30));
            ui.gap(row, 11);
            LinearLayout labels = ui.stack();
            TextView name = ui.label(device.name, 15, ui.ink, chosen);
            name.setMaxLines(2);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            labels.addView(name);
            labels.addView(ui.label(device.controlUrl.getAuthority(), 12, ui.muted, false));
            row.addView(labels, ui.weight());
            if (chosen) row.addView(ui.symbol("check", ui.accent), ui.size(24, 24));
            ui.click(row, device.toString(), () -> session.select(device));
            row.setSelected(chosen);
            row.setEnabled(!locked);
            deviceList.addView(row, ui.size(-1, -2));
        }
        if (receiverKey != null) {
            View same = deviceList.findViewWithTag(receiverKey);
            if (same == null || !same.isEnabled() || !same.requestFocus()) back.requestFocus();
        }
    }

    private void manualAddress() {
        EditText address = ui.input(UiStrings.t("设备描述地址（可选）"));
        address.setSingleLine(true);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        new PlayerDialog.Builder(this, ui).setTitle(UiStrings.t("手动添加设备")).setView(address)
                .setNegativeButton(UiStrings.t("取消"), null)
                .setPositiveButton(UiStrings.t("读取接收端描述"), (d, w) -> session.add(address.getText().toString())).show();
    }

    private static void enable(View view, boolean enabled) {
        view.setEnabled(enabled);
        view.setAlpha(enabled ? 1f : .45f);
    }

    private void pick() {
        org.rlplayer.android.AudioFilePicker.chooseLibrary(this, ui, UiStrings.t("选择投放音源"), track -> {
            String name = track.sourceName == null ? "" : track.sourceName.toLowerCase(java.util.Locale.ROOT);
            return name.endsWith(".wav") || name.endsWith(".wave") || name.endsWith(".flac") || name.endsWith(".dsf")
                    || name.endsWith(".mp3") || name.endsWith(".aac") || name.endsWith(".m4a")
                    || "audio/wav".equals(track.mimeType) || "audio/x-wav".equals(track.mimeType)
                    || "audio/flac".equals(track.mimeType) || "audio/x-flac".equals(track.mimeType)
                    || "audio/dsf".equals(track.mimeType) || "audio/x-dsf".equals(track.mimeType)
                    || "audio/mpeg".equals(track.mimeType) || "audio/mp3".equals(track.mimeType)
                    || "audio/aac".equals(track.mimeType) || "audio/aac-adts".equals(track.mimeType)
                    || "audio/mp4".equals(track.mimeType) || "audio/x-m4a".equals(track.mimeType);
        }, session::loadTrack, this::pickOther);
    }

    private void pickOther() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "application/octet-stream"})
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(picker, PICK_MEDIA);
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_MEDIA || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if ((data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) {
            try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
            catch (SecurityException ignored) {}
        }
        session.load(uri);
    }
}
