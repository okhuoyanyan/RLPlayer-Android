package org.rlplayer.android;

import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;

/** The shared-output controls on the Devices page. */
final class OutputSettingsSheet {
    private final MainActivity host;
    private PlayerSheet profileList, health;
    private TextView healthTitle, healthDetail, speed, queued, underruns;
    private View healthNumbers;

    OutputSettingsSheet(MainActivity host) { this.host = host; }

    String summaryLabel() {
        return FloatDecodePolicy.preferred(host)
                ? UiStrings.t("默认：优先 32 位浮点 · 仅用于系统输出有损格式")
                : UiStrings.t("默认：自动选择 · 仅用于系统输出有损格式");
    }

    void profiles() {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("有损音频解码精度"));
        profileList = sheet;
        refreshProfiles();
        sheet.onDismiss(() -> { if (profileList == sheet) profileList = null; });
        sheet.present();
    }

    void refreshProfiles() {
        PlayerSheet sheet = profileList;
        if (sheet == null) return;
        sheet.body.removeAllViews();
        host.hint(sheet.body, UiStrings.t("仅在通过 Android 系统输出播放 MP3、AAC、OGG 等有损格式时生效。FLAC、WAV、DSD 由自研引擎无损处理，USB 独占也不受此项影响。"));
        boolean preferred = FloatDecodePolicy.preferred(host);
        host.section(sheet.body, UiStrings.t("全局默认策略"), null, null);
        sheet.choice(UiStrings.t("自动选择（推荐）"), UiStrings.t("由播放路径稳妥协商输出位数，兼容性最好"), !preferred, () -> {
            if (preferred) { FloatDecodePolicy.setPreferred(host, false); refreshProfiles(); }
        });
        sheet.choice(UiStrings.t("优先 32 位浮点"), UiStrings.t("请求解码器返回浮点样本，避免高动态有损音源提前截断"), preferred, () -> {
            if (!preferred) { FloatDecodePolicy.setPreferred(host, true); refreshProfiles(); }
        });
        PlaybackService service = host.outputService();
        FloatDecodePolicy.Route route = service == null ? null : service.sharedDecodeRoute();
        boolean shared = service != null && !service.usbExclusiveRequested();
        String reported = shared && route != null && "reported".equals(route.source) && route.profile != null
                ? route.profile.id : "";
        List<FloatDecodePolicy.Profile> outputs = FloatDecodePolicy.profiles(host);
        host.section(sheet.body, UiStrings.t("按输出类型单独覆盖"), null, null);
        boolean namedHeader = false;
        for (FloatDecodePolicy.Profile p : outputs) {
            if (p.individual && !namedHeader) {
                host.section(sheet.body, UiStrings.t("已识别的具体设备"), null, null);
                namedHeader = true;
            }
            String detail = summary(p);
            if (reported.equals(p.id)) detail = UiStrings.f("当前使用 · %1$s", detail);
            else if (p.individual) detail = (p.connected ? UiStrings.t("已连接 · ") : UiStrings.t("已断开 · ")) + detail;
            String title = p.individual ? p.label : UiStrings.t(p.label);
            sheet.option(title, detail, false, () -> profile(p));
        }
    }

    private String summary(FloatDecodePolicy.Profile p) {
        FloatDecodePolicy.Mode mode = FloatDecodePolicy.mode(host, p);
        if (mode != FloatDecodePolicy.Mode.INHERIT) return label(mode);
        return (p.individual ? UiStrings.t("跟随类型") : UiStrings.t("跟随全局")) + " · " + label(FloatDecodePolicy.resolvedMode(host, p));
    }

    private static String label(FloatDecodePolicy.Mode mode) {
        return mode == FloatDecodePolicy.Mode.PREFER_FLOAT ? UiStrings.t("优先 32 位浮点") : UiStrings.t("自动选择");
    }

    void profile(FloatDecodePolicy.Profile p) {
        String title = p.individual ? p.label : UiStrings.t(p.label);
        PlayerSheet sheet = new PlayerSheet(host, title);
        FloatDecodePolicy.Mode selected = FloatDecodePolicy.mode(host, p);
        FloatDecodePolicy.Profile parent = p.individual ? FloatDecodePolicy.categoryProfile(p.category) : null;
        String inherited = label(FloatDecodePolicy.resolvedMode(host, parent));
        sheet.choice(p.individual ? UiStrings.t("跟随所属类型") : UiStrings.t("跟随全局默认"),
                parent == null ? inherited : UiStrings.t(parent.label) + " · " + inherited, selected == FloatDecodePolicy.Mode.INHERIT,
                () -> save(p, FloatDecodePolicy.Mode.INHERIT));
        sheet.choice(UiStrings.t("自动选择"), UiStrings.t("由播放路径稳妥协商输出位数"), selected == FloatDecodePolicy.Mode.AUTO,
                () -> save(p, FloatDecodePolicy.Mode.AUTO));
        sheet.choice(UiStrings.t("优先 32 位浮点"), UiStrings.t("为 MP3、AAC、OGG 等有损音源优先请求浮点 PCM"), selected == FloatDecodePolicy.Mode.PREFER_FLOAT,
                () -> save(p, FloatDecodePolicy.Mode.PREFER_FLOAT));
        host.hint(sheet.body, UiStrings.t("下次通过 Android 系统输出起播时生效；媒体音量仍由系统控制。"));
        if (VerifiedOutputFormats.individual(p)) historyRow(sheet, p);
        sheet.present();
    }

    void historyRow(PlayerSheet parent, FloatDecodePolicy.Profile profile) {
        List<VerifiedOutputFormats.Format> records = VerifiedOutputFormats.read(host, profile);
        if (!VerifiedOutputFormats.individual(profile)) {
            host.hint(parent.body, UiStrings.t("当前设备无固定硬件标识，仅显示本次输出规格。"));
            return;
        }
        host.line(parent.body, null, UiStrings.t("已验证可用的输出规格"), records.isEmpty() ? UiStrings.t("暂无完成验证的记录") : UiStrings.f("已记录 %1$s 项（无欠载播通）", records.size()),
                () -> history(profile, parent));
    }

    private void history(FloatDecodePolicy.Profile profile, PlayerSheet parent) {
        PlayerSheet saved = new PlayerSheet(host, UiStrings.t("已验证可用的输出规格"));
        host.hint(saved.body, (profile.individual ? profile.label : UiStrings.t(profile.label)) + "\n" + UiStrings.t("仅记录播放器实际无卡顿欠载完成输出的格式。"));
        List<VerifiedOutputFormats.Format> records = VerifiedOutputFormats.read(host, profile);
        if (records.isEmpty()) host.hint(saved.body, UiStrings.t("还没有完成的验证记录。"));
        for (VerifiedOutputFormats.Format record : records)
            host.line(saved.body, null, record.label(), record.evidence(), null);
        if (!records.isEmpty()) saved.option(UiStrings.t("移除此设备的规格记录"), "", false, () ->
                host.confirm(UiStrings.t("移除此设备的规格记录？"), UiStrings.t("设备解码设置和当前音量会保留。"), () -> {
                    VerifiedOutputFormats.forget(host, profile);
                    if (parent.showing()) parent.dismiss();
                    profile(profile);
                }));
        saved.present();
    }

    private void save(FloatDecodePolicy.Profile p, FloatDecodePolicy.Mode mode) {
        FloatDecodePolicy.setMode(host, p, mode);
        profiles();
    }

    void health() {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("系统播放诊断"));
        health = sheet;
        PlayerUi ui = host.ui();
        LinearLayout summary = ui.stack();
        summary.setPadding(ui.dp(14), ui.dp(13), ui.dp(14), ui.dp(13));
        summary.setBackground(ui.box(ui.tint, 12, false));
        healthTitle = ui.label("", 19, ui.ink, true);
        healthDetail = ui.label("", 13, ui.copy, false);
        summary.addView(healthTitle); ui.gap(summary, 5); summary.addView(healthDetail);
        sheet.body.addView(summary);
        LinearLayout numbers = ui.stack();
        speed = measurement(numbers, UiStrings.t("实测播放速度"));
        queued = measurement(numbers, UiStrings.t("待播放缓冲"));
        underruns = measurement(numbers, UiStrings.t("音轨欠载"));
        healthNumbers = numbers;
        sheet.body.addView(numbers);
        sheet.onDismiss(() -> { if (health == sheet) health = null; });
        updateHealth(host.playback());
        sheet.present();
    }

    private TextView measurement(LinearLayout parent, String title) {
        PlayerUi ui = host.ui();
        LinearLayout row = ui.row();
        row.setMinimumHeight(ui.dp(48));
        row.addView(ui.label(title, 14, ui.copy, false), ui.weight());
        TextView value = ui.label("", 15, ui.ink, true);
        row.addView(value); parent.addView(row); ui.rule(parent);
        return value;
    }

    void updateHealth(PlaybackService.State state) {
        if (health == null) return;
        SharedOutputClock.Snapshot clock = state == null ? null : state.sharedOutputClock;
        if (state != null && state.processingFacts.usbExclusive) clock = null;
        healthNumbers.setVisibility(clock != null ? View.VISIBLE : View.GONE);
        if (clock == null) {
            String title = UiStrings.t("等待本机播放"), detail = UiStrings.t("使用 Android 共享音轨播放时，这里会显示声音推进的速度。");
            if (state != null && state.processingFacts.usbExclusive) {
                title = UiStrings.t("已选择 USB 独占"); detail = UiStrings.t("在外接 DAC 的「传输详情」查看实际时钟和缓冲。");
            } else if (state != null && state.playing) {
                title = UiStrings.t("等待共享音轨读数"); detail = UiStrings.t("系统代播的曲目由 Android 管理，播放器只能读取自己创建的音轨。");
            } else if (host.castActive()) { title = UiStrings.t("正在投放"); detail = UiStrings.t("投放链路由网络播放器送出声音。"); }
            else if (state != null && state.paused) { title = UiStrings.t("播放已暂停"); detail = UiStrings.t("继续播放后重新测量。"); }
            if (state != null && !state.sharedClockRecovery.isEmpty()) detail = state.sharedClockRecovery;
            set(healthTitle, title); set(healthDetail, detail); return;
        }
        set(healthTitle, status(clock));
        String detail = UiStrings.f("音轨配置 %1$s", MainActivity.rate(clock.nominalRate));
        if (Double.isFinite(clock.observedRate)) detail += String.format(Locale.ROOT, UiStrings.t(" · 每秒推进 %.1f 千帧"), clock.observedRate / 1000);
        if (!state.sharedClockRecovery.isEmpty()) detail += "\n" + state.sharedClockRecovery;
        set(healthDetail, detail);
        set(speed, Double.isFinite(clock.speedRatio) ? String.format(Locale.ROOT, "%.2f×", clock.speedRatio) : UiStrings.t("测量中"));
        set(queued, clock.routeId < 0 || clock.nominalRate <= 0 ? UiStrings.t("测量中")
                : Math.round(1000.0 * clock.queuedFrames / clock.nominalRate) + " ms");
        set(underruns, clock.routeId < 0 ? UiStrings.t("测量中") : UiStrings.f("%1$s 次", clock.underruns));
    }

    static String status(SharedOutputClock.Snapshot clock) {
        switch (clock.status) {
            case NORMAL: return UiStrings.t("播放速度正常");
            case SLOW: return UiStrings.t("播放速度偏低");
            case INTERRUPTED: return UiStrings.t("播放缓冲出现中断");
            default: return UiStrings.t("正在测量播放速度");
        }
    }

    private static void set(TextView view, String text) {
        if (!text.contentEquals(view.getText())) view.setText(text);
    }
}
