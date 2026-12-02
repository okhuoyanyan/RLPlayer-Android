package org.rlplayer.android;

import java.util.Arrays;
import java.util.List;

final class SdmCompatibility {
    static List<String> filters(LocalAudio.PcmSource source, int multiple, int stages) {
        if (source == null || (LocalAudio.dsdExportMask(source.rate, source.channels) & StudioScreen.bitForDsd(multiple)) == 0
                || (source.bits != 16 && source.bits != 24 && source.bits != 32)) return java.util.Collections.emptyList();
        return Arrays.asList(NativeDsp.supportedSdmPresetNamesForSource(source.rate, multiple, source.channels, stages));
    }

    static String problem(LocalAudio.PcmSource source, StudioBank settings) {
        if (source == null) return UiStrings.t("无法读取此曲的 PCM 格式，请确认音源可访问。");
        if (source.channels > 2) return UiStrings.t("需要已确认的 5.1 或 7.1 声道布局才能折叠为双声道 DSD。");
        if ((LocalAudio.dsdExportMask(source.rate, source.channels) & StudioScreen.bitForDsd(settings.dsdMultiple)) == 0
                || (source.bits != 16 && source.bits != 24 && source.bits != 32))
            return UiStrings.t("DSD 需要 44.1 或 48 kHz、16/24/32 位的单声道或双声道 WAV / FLAC。");
        int stages = settings.effects.optInt("twoStage");
        String filter = StudioBank.dsdPreset(settings.effects);
        if (!filters(source, settings.dsdMultiple, stages).contains(filter))
            return UiStrings.f("%1$s 在此音源的 DSD%2$s／%3$s不可用。请在音乐台改选滤波或分级。", filter, settings.dsdMultiple, stageName(stages));
        return "";
    }

    static String stageName(int stages) {
        return stages == 0 ? UiStrings.t("自动分级") : stages == 1 ? UiStrings.t("一级") : UiStrings.t("两级");
    }
}
