package org.rlplayer.android;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

final class SignalChainData {
    final String banner, detail;
    final SignalChainTone statusTone;
    final Map<String, Entry> entries = new LinkedHashMap<>();

    private SignalChainData(String banner, String detail, SignalChainTone statusTone) {
        this.banner = banner; this.detail = detail; this.statusTone = statusTone;
    }

    private static String usbQueueDetail(PlaybackService.State state) {
        PlaybackService.ProcessingFacts current = state.processingFacts;
        boolean active = current != null && !current.usbStats.isEmpty();
        PlaybackService.ProcessingFacts observed = active ? current
                : !state.playing && !state.preparing && !state.buffering && !present(state.error) ? state.lastStreamFacts : null;
        String label = active ? UiStrings.t("\nUSB 发送队列空过") : UiStrings.t("\n上次 USB 发送队列空过");
        if (observed == null || observed.usbStats.isEmpty()) return UiStrings.t("\nUSB 发送队列统计待回报");
        try {
            long count = VerifiedOutputFormats.outputQueueDrains(new org.json.JSONObject(observed.usbStats));
            return count < 0 ? UiStrings.f("%1$s次数未知", label) : UiStrings.f("%1$s %2$s 次", label, count);
        } catch (org.json.JSONException malformed) { return UiStrings.t("\nUSB 发送队列统计未知"); }
    }

    static String usbPcmFormatDifference(PlaybackService.ProcessingFacts facts) {
        if (facts == null || !facts.usbExclusive || facts.usbNativeDsdActive || facts.usbCompletedFrames == 0
                || facts.requestedUsbPcmRate <= 0 || facts.requestedUsbPcmBits <= 0
                || facts.usbRate <= 0 || facts.usbBits <= 0
                || facts.requestedUsbPcmRate == facts.usbRate && facts.requestedUsbPcmBits == facts.usbBits)
            return "";
        return UiStrings.f("请求 %1$s · PCM %2$s 位，实际 %3$s · PCM %4$s 位",
                MainActivity.rate(facts.requestedUsbPcmRate), facts.requestedUsbPcmBits,
                MainActivity.rate(facts.usbRate), facts.usbBits);
    }

    static SignalChainData phoneCast(MusicLibrary.Track track, MobileRtaNet.State transfer, String format, String device) {
        String status = switch (transfer.phase) {
            case STARTING -> UiStrings.t("准备播放");
            case PAUSED -> UiStrings.t("已暂停");
            case FAILED -> UiStrings.t("本机输出需要检查");
            case FINISHED, STOPPED -> UiStrings.t("等待本机播放");
            case STREAMING, DRAINING -> UiStrings.t("投放进行中");
        };
        SignalChainTone statusTone = switch (transfer.phase) {
            case STARTING, FINISHED, STOPPED -> SignalChainTone.UNKNOWN;
            case FAILED -> SignalChainTone.NO;
            case PAUSED, STREAMING, DRAINING -> SignalChainTone.NORMAL;
        };
        SignalChainData data = new SignalChainData(status, format
                + (present(transfer.detail) ? "\n" + transfer.detail : ""), statusTone);
        SignalChainTone result = transfer.sentFrames > 0
                && ((transfer.sourceDsdRate > 0 && (transfer.wireDsdBitRate > 0 || transfer.wireRate > 0)
                && transfer.wireDsdBitRate != transfer.sourceDsdRate)
                || (transfer.sourceDsdRate == 0 && transfer.sourceRate > 0
                && (transfer.wireDsdBitRate > 0 || (transfer.wireRate > 0 && transfer.wireRate != transfer.sourceRate)
                || (transfer.wireBits > 0 && transfer.sourceBits > transfer.wireBits))))
                ? SignalChainTone.NO : SignalChainTone.UNKNOWN;
        data.result(result, result == SignalChainTone.NO ? UiStrings.t("软件转换已改变源样本。")
                : UiStrings.t("接收端逐位状态未核验。"));
        if (track != null) data.put("source", UiStrings.t("音源"), track.title + "\n" + MainActivity.format(track),
                sourceTone(track.mimeType, "", false), false);
        data.put("filter", UiStrings.t("滤波与采样率转换"), format, result == SignalChainTone.NO ? result : SignalChainTone.NORMAL, false);
        data.put("android", "RLNet", UiStrings.f("手机已发送 %1$s 帧 · 电脑已播放 %2$s 帧", transfer.sentFrames, transfer.renderedFrames), false);
        data.put("route", UiStrings.t("实际输出设备"), device, false);
        return data;
    }

    static SignalChainData upnp(MusicLibrary.Track track, String route) {
        SignalChainData data = new SignalChainData(UiStrings.t("UPnP 投放"), route, SignalChainTone.NORMAL);
        data.result(SignalChainTone.UNKNOWN, UiStrings.t("接收端逐位状态未核验。"));
        if (track != null) data.put("source", UiStrings.t("音源"), track.title + "\n" + MainActivity.format(track),
                sourceTone(track.mimeType, "", false), false);
        data.put("route", UiStrings.t("投放"), route, false);
        return data;
    }

    static SignalChainData from(PlaybackService.State state) {
        if (state == null || state.track == null) {
            SignalChainData waiting = new SignalChainData(UiStrings.t("等待本机播放"), UiStrings.t("开始播放后，这里会显示本次实际处理和输出。"), SignalChainTone.UNKNOWN);
            waiting.result(SignalChainTone.UNKNOWN, UiStrings.t("本次未确认是否逐位输出。"));
            return waiting;
        }
        PlaybackService.ProcessingFacts facts = state.processingFacts;
        String codec = facts != null && present(facts.sourceFormat) ? facts.sourceFormat : fileFormat(state.track);
        String decoderId = facts == null ? "" : facts.sourceDecoder;
        boolean verifiedSource = facts != null && facts.verifiedSource;
        SignalChainTone source = sourceTone(codec, decoderId, verifiedSource);
        boolean decoded = verifiedSource || present(decoderId) && (state.playing || state.paused && state.positionMs > 0);
        SignalChainTone decodedTone = decodeTone(source, decoded, verifiedSource && facts.sourceBits == 1 && facts.sourcePcmRate > 0);
        SignalChainTone result = playbackResult(state, source);
        String gpuNode = gpuNode(facts);
        if (facts != null && facts.usbNativeDsdActive && !present(state.error)) {
            String speed = nativeDsdFormat(facts.usbNativeDsdRate);
            boolean pcmInput = facts.sourceBits > 1;
            int sourceClock = facts.sourceRate > 0 ? facts.sourceRate : state.track.sourceDsdRate;
            boolean remodulated = !pcmInput && nativeDsdConversion(facts);
            String original = pcmInput ? pcmRate(sourceClock) : nativeDsdFormat(sourceClock);
            boolean sent = facts.usbCompletedFrames > 0;
            String status = state.paused ? UiStrings.t("已暂停") : state.buffering ? UiStrings.t("正在缓冲") : sent ? UiStrings.t("正在播放") : UiStrings.t("准备播放");
            SignalChainData data = new SignalChainData(UiStrings.f(facts.usbDop ? "%1$s · DoP" : "%1$s · 原生 DSD", status),
                    original + " → " + speed + " → USB DAC", sent ? SignalChainTone.NORMAL : SignalChainTone.UNKNOWN);
            data.result(result, resultDetail(result, true));
            String file = UiStrings.f("%1$s\n双声道 %2$s", state.track.title, defined(facts.sourceFormat, pcmInput ? "PCM" : "DSD"));
            if (state.track.isCueTrack()) file += "\nCUE " + state.track.trackNumber + " · " + MainActivity.cueRange(state.track);
            data.put("source", UiStrings.t("源文件"), file, source, false);
            data.put("decode", pcmInput ? UiStrings.t("解码为 PCM") : UiStrings.t("读取 DSD 位流"), original
                    + (facts.sourceBits > 0 ? UiStrings.f(" · 每声道 %1$s 位", facts.sourceBits) : "")
                    + (pcmInput && present(facts.sourceDecoder) ? "\n" + facts.sourceDecoder : "")
                    + ("decode".equals(gpuNode) ? gpuDetail(facts) : ""), decodedTone, "decode".equals(gpuNode));
            String processing = pcmInput ? UiStrings.f("PCM 调制为 1 位 DSD · %1$s", speed)
                    : remodulated ? UiStrings.f("1 位重新调制 · %1$s → %2$s", original, speed) : UiStrings.t("旁路 · 保留源文件采样率");
            if ((pcmInput || remodulated) && facts.streamingDsd) {
                processing += UiStrings.t("\n分块生成");
                if (facts.engineVerified) processing += UiStrings.f(" · 当前 %1$s", activeCompute(facts));
                if (present(facts.streamGpuFallback)) processing += "\n" + FilterFacts.gpuReason(facts.streamGpuFallback);
                if (facts.productionRealtimeX > 0) processing += String.format(Locale.ROOT,
                        UiStrings.t(" · 生成速度 %.2f×"), facts.productionRealtimeX);
                if (facts.monitorUnderruns > 0) processing += UiStrings.f("\n缓冲中断 %1$s 次", facts.monitorUnderruns);
            }
            data.put("filter", UiStrings.t("滤波与采样率转换"),
                    processing + ("filter".equals(gpuNode) ? gpuDetail(facts) : ""),
                    result == SignalChainTone.NO ? SignalChainTone.NO : result == SignalChainTone.DIRECT ? SignalChainTone.YES : SignalChainTone.NORMAL,
                    "filter".equals(gpuNode));
            data.put("android", UiStrings.t("USB 独占传输"), sent ? facts.usbDop
                    ? UiStrings.f("DoP · 已完成 %1$s 载波帧", facts.usbCompletedFrames * 2)
                    : UiStrings.f("原生 DSD · 已完成 %1$s 帧", facts.usbCompletedFrames)
                    : UiStrings.t("等待 USB 音频帧回报"), result == SignalChainTone.DIRECT ? SignalChainTone.YES : SignalChainTone.NORMAL, false);
            data.put("route", UiStrings.t("实际输出设备"), UiStrings.f("%1$s\n音量由 DAC 实体旋钮控制%2$s", defined(facts.outputDevice, "USB DAC")
                    + (sent ? UiStrings.f("\nUSB 载波时钟 %1$s", MainActivity.rate(facts.usbRate)) : ""), usbQueueDetail(state)), false);
            return data;
        }
        boolean hasError = present(state.error);
        boolean active = state.playing && !state.buffering;
        boolean prepared = state.preparing || state.buffering || state.scanning;
        boolean observed = facts != null && facts.engineVerified;
        boolean dsd = state.dsdMultiple > 0 || (facts != null && present(facts.mode) && facts.mode.toLowerCase(Locale.ROOT).contains("dsd"));
        boolean dispatched = "filter".equals(gpuNode);
        boolean sameRate = observed && !dsd && state.monitorRate > 0 && state.monitorRate == state.targetRate;
        int sourcePcm = facts != null && facts.sourcePcmRate > 0 ? facts.sourcePcmRate
                : facts != null && facts.verifiedSource && state.track.sourceDsdLevel == 0 ? facts.sourceRate : 0;
        int monitorRate = facts != null && facts.monitorRate > 0 ? facts.monitorRate : state.monitorRate;
        boolean exclusive = facts != null && facts.usbExclusive;
        String destination = exclusive ? "USB DAC" : "Android";
        boolean received = exclusive ? facts.usbCompletedFrames > 0
                : monitorRate > 0 && (state.writtenFrames > 0 || state.presentedFrames > 0);
        int engineRate = facts != null && facts.targetRate > 0 ? facts.targetRate : state.targetRate;
        String listeningPath = pcmRate(sourcePcm);
        if (facts != null && facts.verifiedSource && state.track.sourceDsdLevel > 0 && facts.sourceRate > 0)
            listeningPath = "DSD" + state.track.sourceDsdLevel + " → " + listeningPath;
        if (dsd) listeningPath += " → DSD" + (state.dsdMultiple > 0 ? state.dsdMultiple : "")
                + (engineRate > 0 ? " · " + MainActivity.dsdRate(engineRate) : "");
        else if (engineRate > 0 && engineRate != sourcePcm) listeningPath += " → " + pcmRate(engineRate);
        String banner, detail;
        SignalChainTone statusTone = SignalChainTone.UNKNOWN;
        if (hasError) {
            banner = UiStrings.t("本机输出需要检查"); detail = state.error; statusTone = SignalChainTone.NO;
            if (UsbExclusiveNotice.occupied(state.error)) detail += "\n" + UsbExclusiveNotice.guidance();
        } else if (state.scanning) {
            banner = UiStrings.t("正在准备试听保护");
            detail = UiStrings.f("目标 · %1$s\n等待送入 %2$s。%3$s", listeningPath, destination, (state.scanTotalFrames > 0 ? UiStrings.f(" 已扫描 %1$s％。", Math.min(100, 100 * state.scanFrames / state.scanTotalFrames)) : ""));
        } else if (prepared) {
            banner = dsd ? UiStrings.t("正在生成 DSD 试听信号") : UiStrings.t("正在准备 PCM 输出");
            detail = UiStrings.f("目标 · %1$s\n%2$s", listeningPath, (received ? UiStrings.f("%1$s 已接收 %2$s，等待继续输出。", destination, pcmRate(monitorRate)) : UiStrings.f("等待送入 %1$s。", destination)));
            if (state.renderedMs > 0) detail += UiStrings.f(" 已生成 %1$s 的监听 PCM。", MainActivity.time(state.renderedMs));
        } else if (active || (state.paused && observed)) {
            banner = (state.paused ? UiStrings.t("已暂停 · ") : UiStrings.t("正在播放 · ")) + (exclusive ? UiStrings.t("USB 独占") : dsd ? UiStrings.t("DSD 调制后以 PCM 监听") : sameRate ? UiStrings.t("同率 PCM 送入 Android") : UiStrings.t("Android 音频"));
            if (received) {
                if (dsd || monitorRate != (engineRate > 0 ? engineRate : sourcePcm)) listeningPath += " → " + pcmRate(monitorRate);
                detail = listeningPath + " → " + destination;
            } else detail = UiStrings.f("%1$s · 等待 %2$s 接收", listeningPath, destination);
            statusTone = SignalChainTone.NORMAL;
        } else {
            banner = UiStrings.t("等待本机播放"); detail = UiStrings.t("当前曲目已选定，准备播放后可查看实测链路。");
        }
        SignalChainData data = new SignalChainData(banner, detail, statusTone);
        data.result(result, resultDetail(result, exclusive));
        MusicLibrary.Track track = state.track;
        String fileLabel = track.title + (present(codec) ? "\n" + codec.toUpperCase(Locale.ROOT) : "");
        if (track.isCueTrack()) fileLabel += "\nCUE " + track.trackNumber + " · " + MainActivity.cueRange(track);
        data.put("source", UiStrings.t("源文件"), fileLabel, source, false);

        if (facts != null && facts.verifiedSource) {
            String decoder = defined(facts.sourceDecoder, UiStrings.t("已确认源格式"));
            int pcmRate = facts.sourcePcmRate;
            String nativeSource = rate(facts.sourceRate, track.sourceDsdLevel > 0);
            String params = nativeSource + (facts.sourceBits > 0 ? UiStrings.f(" · %1$s 位", facts.sourceBits) : "");
            if ("ieee_float32".equals(facts.inputSampleFormat) || "ieee_float64".equals(facts.inputSampleFormat))
                params += UiStrings.t("浮点 PCM");
            if (pcmRate > 0 && pcmRate != facts.sourceRate) {
                params += " → PCM " + MainActivity.rate(pcmRate);
                if (facts.sourcePcmBits > 0) params += UiStrings.f(" · %1$s 位浮点", facts.sourcePcmBits);
            }
            if ("preferred".equals(facts.decodePreference) && present(facts.platformPcmEncoding)) {
                params += UiStrings.f("\n优先浮点 · 解码实际输出 %1$s", facts.platformPcmEncoding);
            }
            data.put("decode", UiStrings.t("解码"), (present(codec) ? codec.toUpperCase(Locale.ROOT) + " · " : "")
                    + decoder + "\n" + params + ("decode".equals(gpuNode) ? gpuDetail(facts) : ""), decodedTone, "decode".equals(gpuNode));
        } else {
            int fileRate = track.sourceDsdRate > 0 ? track.sourceDsdRate : track.sampleRate;
            String file = fileRate > 0 ? rate(fileRate, track.sourceDsdRate > 0) : UiStrings.t("采样率待确认");
            if (track.bitsPerSample > 0) file += UiStrings.f(" · %1$s 位", track.bitsPerSample);
            String decode = facts != null && "preferred_system_fallback".equals(facts.decodePreference)
                    ? UiStrings.t("优先浮点未取得可用输出，已回退 Android 系统播放器。")
                    : UiStrings.t("实际解码格式待报告。");
            data.put("decode", UiStrings.t("解码"), UiStrings.f("文件标记 · %1$s\n%2$s", file, decode),
                    decodeTone(source, decoded, false), false);
        }

        if (facts != null && (observed || present(facts.appliedPreset) || !facts.stages.isEmpty())) {
            String name = defined(facts.appliedPreset, dsd ? UiStrings.t("DSD 滤波实算待报告") : UiStrings.t("采样率转换旁路或由系统处理"));
            if ("PC DSD Narrow FIR / Kaiser".equals(name)) name = "DSD Narrow FIR / Kaiser";
            if (facts.floatPlaybackSource) {
                name = UiStrings.t("保留源采样率 · 旁路滤波和均衡");
                if (facts.floatPlaybackBypass) name += "ieee_float64".equals(facts.inputSampleFormat)
                        ? UiStrings.t("\n64 位浮点在 Android 输出端转为 32 位浮点") : UiStrings.t("\n32 位浮点样本直送 Android");
                else if (facts.integerQuantizationStages == 1) name += UiStrings.t("\n共享音轨已回退到整数 PCM，在输出端量化一次");
                if (facts.floatPlaybackClampedSamples > 0) name += UiStrings.f("\n超出满幅并已限幅的样本 %1$s 个", facts.floatPlaybackClampedSamples);
                if (facts.floatPlaybackNonFiniteSamples > 0) name += UiStrings.f("\n无效浮点样本归零 %1$s 个", facts.floatPlaybackNonFiniteSamples);
            } else if (!dsd && "float64".equals(facts.dspSampleFormat)) {
                name += UiStrings.t("\n引擎以 64 位浮点处理");
                if (facts.integerQuantizationStages == 1) name += UiStrings.t("，在生成输出 PCM 时量化一次");
            }
            if (present(facts.requestedPreset) && present(facts.appliedPreset)
                    && !facts.appliedPreset.equals(facts.requestedPreset)) name += UiStrings.f("\n请求 %1$s", facts.requestedPreset);
            if (!dsd && facts.targetRate > 0) {
                name += "\n" + MainActivity.rate(facts.targetRate) + (facts.engineBits > 0 ? UiStrings.f(" · %1$s 位 PCM", facts.engineBits) : "");
                if (facts.engineValidBits > 0 && facts.engineValidBits != facts.engineBits) name += UiStrings.f(" · 有效 %1$s 位", facts.engineValidBits);
            }
            if (Double.isFinite(facts.appliedPcmGainDb) && facts.appliedPcmGainDb != 0)
                name += "\n" + UiStrings.t("音量与余量") + " · "
                        + String.format(Locale.ROOT, "%+.2f dB", facts.appliedPcmGainDb);
            int index = 0;
            for (PlaybackService.FilterStage stage : facts.stages) {
                name += UiStrings.f("\n第 %1$s 级 · %2$s → %3$s%4$s%5$s", ++index, MainActivity.rate(stage.inputRate), (dsd && stage.outputRate == engineRate ? MainActivity.dsdRate(stage.outputRate) : MainActivity.rate(stage.outputRate)), (stage.tapsPerPhase > 0 ? UiStrings.f(" · 每相 %1$s 抽头", stage.tapsPerPhase) : ""), (stage.usesFixed ? UiStrings.t(" · 定点") : UiStrings.t(" · 浮点")));
            }
            if (dispatched) name += gpuDetail(facts);
            if (facts.streamingDsd) {
                String requested = "adreno".equals(facts.requestedBackend) ? "CPU＋GPU"
                        : "auto".equals(facts.requestedBackend) ? UiStrings.t("自动") : facts.requestedBackend.toUpperCase(Locale.ROOT);
                name += UiStrings.f("\n滤波加速偏好 · %1$s", requested);
                if (facts.engineVerified) name += UiStrings.f(" · 当前 %1$s", activeCompute(facts));
                if (!facts.streamGpuFallback.isEmpty()) name += " · " + FilterFacts.gpuReason(facts.streamGpuFallback);
            }
            boolean measured = observed && state.renderedFrames > 0;
            boolean rateChanged = measured && sourcePcm > 0 && engineRate > 0 && engineRate != sourcePcm;
            boolean fewerBits = measured && !dsd && facts.engineValidBits > 0 && facts.sourceBits > facts.engineValidBits;
            SignalChainTone filter = processingTone(measured, rateChanged || fewerBits || facts.pcmEffectsChanged,
                    facts.pcmSamplesUnchanged || facts.floatPlaybackBypass && "ieee_float32".equals(facts.inputSampleFormat)
                    && facts.floatPlaybackClampedSamples == 0 && facts.floatPlaybackNonFiniteSamples == 0);
            data.put("filter", UiStrings.t("滤波与采样率转换"), name, filter, dispatched);
        } else {
            String requested = facts == null ? "" : facts.requestedPreset;
            data.put("filter", UiStrings.t("滤波与采样率转换"), present(requested) ? UiStrings.f("已选 %1$s · 等待实算", requested) : UiStrings.t("等待实际处理结果。"), false);
        }

        if (dsd) {
            int target = facts != null && facts.targetRate > 0 ? facts.targetRate : state.targetRate;
            String mode = "DSD" + (state.dsdMultiple > 0 ? state.dsdMultiple : "");
            String description = UiStrings.f("%1$s · 1 位调制", mode + (target > 0 ? " · " + MainActivity.dsdRate(target) : ""));
            if (!observed) description += UiStrings.t(" · 目标");
            if (facts != null && present(facts.appliedSdmModulator) && facts.sdmOrder > 0) {
                String family = facts.appliedSdmModulator.startsWith("ec") ? UiStrings.t("EC 误差反馈") : UiStrings.t("标准 DSD");
                description += UiStrings.f("\n%1$s · %2$s 阶", family, facts.sdmOrder);
                if (Double.isFinite(facts.sdmDitherLsb)) description += facts.sdmDitherLsb == 0
                        ? UiStrings.t(" · 抖动关闭") : String.format(Locale.ROOT, UiStrings.t(" · 抖动 %.5f LSB"), facts.sdmDitherLsb);
            }
            if (facts != null && facts.streamingDsd) {
                if ("transposed".equals(facts.streamSdmExecution)) description += UiStrings.t("\nCPU 调制 · 转置运算");
                else if ("reference".equals(facts.streamSdmExecution)) description += UiStrings.t("\nCPU 调制 · 参考运算");
                if (!facts.streamSdmExecutionFallback.isEmpty()) description += UiStrings.t(" · 当前参数采用兼容运算");
            }
            if (facts != null && Double.isFinite(facts.peakGainDb)) {
                description += String.format(Locale.ROOT, UiStrings.t("\n本次参考余量 %+.2f dB"), facts.peakGainDb);
                if ("fixed_fir_bound".equals(facts.peakPolicy) || "bounded_filter_headroom".equals(facts.peakPolicy))
                    description += UiStrings.t(" · 固定滤波安全余量");
                if ("reference_headroom_linked_lookahead".equals(facts.peakPolicy)) {
                    description += UiStrings.t("\n双声道联动短前视保护");
                    if (facts.peakProtectedBlocks > 0) description += UiStrings.f(" · 已保护 %1$s 块", facts.peakProtectedBlocks);
                    if (facts.peakTriggeredBlocks > 0) description += UiStrings.f(" · 超过参考余量 %1$s 块", facts.peakTriggeredBlocks);
                    if (Double.isFinite(facts.peakExtraAttenuationDb) && facts.peakExtraAttenuationDb != 0) {
                        description += String.format(Locale.ROOT, UiStrings.t(" · 最大额外衰减 %.2f dB"), Math.abs(facts.peakExtraAttenuationDb));
                    }
                }
            } else if (state.scanning) description += UiStrings.t("\n正在测峰，余量待确认。");
            String preparation = facts == null ? "" : facts.preparationMode;
            if ("pre_generate".equals(preparation)) description += state.renderComplete ? UiStrings.t("\n监听缓存已生成") : UiStrings.t("\n正在预生成监听缓存");
            else if ("adaptive".equals(preparation)) description += UiStrings.t("\n根据缓冲和实际生成速度开始试听");
            else if (facts != null && facts.streamingDsd) {
                description += UiStrings.f("\n分块调制并监听 PCM · %1$s", (state.renderComplete ? UiStrings.t("已完成生成") : UiStrings.t("继续生成")));
                if (facts.firstPcmBlockMs >= 0) description += UiStrings.f("\n首批 PCM %1$s ms", facts.firstPcmBlockMs);
                if (facts.firstTransportMs >= 0) description += UiStrings.f(" · 首帧输出 %1$s ms", facts.firstTransportMs);
                if (facts.monitorRate > 0) description += String.format(Locale.ROOT,
                        UiStrings.t("\n待播放 %.2f 秒 · 缓冲欠载 %d 次"),
                        (double) facts.bufferedMonitorFrames / facts.monitorRate, facts.monitorUnderruns);
                if (state.renderComplete && facts.dsdTranscodeMs > 0) description += String.format(Locale.ROOT,
                        UiStrings.t("\nDSD 转换 %.2f 秒 · 监听抽取 %.2f 秒"),
                        facts.dsdTranscodeMs / 1000, facts.dsdExtractMs / 1000);
            }
            if (facts != null) {
                switch (facts.preparationReason) {
                    case "sustained_throughput": description += UiStrings.t(" · 实测有余量"); break;
                    case "buffer_covers_remaining": description += UiStrings.t(" · 缓冲预计覆盖余下生成"); break;
                    case "insufficient_throughput": description += UiStrings.t(" · 当前生成速度不足"); break;
                    case "underrun_wait_for_completion": description += UiStrings.t(" · 欠载后等生成完成"); break;
                    case "completed_before_start": description += UiStrings.t(" · 播放前已生成完毕"); break;
                    default: break;
                }
                if (facts.conservativeRealtimeX > 0) description += String.format(Locale.ROOT,
                        UiStrings.t("\n保守生成速度 %.2f× 实时"), facts.conservativeRealtimeX);
            }
            data.put("dsd", UiStrings.t("DSD 调制与试听余量"), description,
                    observed && state.renderedFrames > 0 ? SignalChainTone.NO : SignalChainTone.NORMAL, false);
        }

        if (exclusive) {
            String transfer = received ? UiStrings.f("PCM %1$s · %2$s 位\nUSB 已完成 %3$s 帧", MainActivity.rate(facts.usbRate), facts.usbBits, facts.usbCompletedFrames)
                    : UiStrings.t("等待 DAC 完成音频传输");
            String formatDifference = usbPcmFormatDifference(facts);
            if (!formatDifference.isEmpty()) transfer += "\n" + formatDifference;
            if (dsd) transfer += UiStrings.t("\nDSD 调制后转为 PCM 监听");
            transfer += "\n" + ("hardware".equals(facts.usbVolumeMode) ? UiStrings.t("DAC 硬件音量 · 应用数字增益 0 dB")
                    : "fixed".equals(facts.usbVolumeMode) ? UiStrings.t("固定 0 dB · 由外接设备调音量")
                    : UiStrings.f("独占数字音量 %1$s", DeviceScreen.gainLabel(facts.usbGain)));
            if (facts.usbPcm16In32) transfer += UiStrings.t("\n有效 16 位 · 无损装入 32 位 USB 容器");
            if (facts.usbPcmDigitalUnity) transfer += UiStrings.t("\n按原采样率送出 · PCM 原电平");
            else if (facts.usbPcmSourceDirect) transfer += UiStrings.t("\n按原采样率送出 · 数字衰减已改变样本");
            SignalChainTone transportTone = facts.usbPcmDigitalUnity ? SignalChainTone.YES
                    : received && (dsd || facts.usbModifiedPcmFrames > 0 || facts.usbPcmSourceDirect) ? SignalChainTone.NO : SignalChainTone.NORMAL;
            data.put("android", UiStrings.t("USB 独占传输"), transfer + ("android".equals(gpuNode) ? gpuDetail(facts) : ""),
                    transportTone, "android".equals(gpuNode));
            String route = defined(facts.outputDevice, UiStrings.t("已选择的 USB DAC"));
            data.put("route", UiStrings.t("实际输出设备"), route + (received ? UiStrings.f("\nDAC 时钟 %1$s · 应用供给欠载 %2$s 次", MainActivity.rate(facts.usbRate), facts.usbUnderruns) : UiStrings.t("\n等待设备时钟回读"))
                    + usbQueueDetail(state), false);
            return data;
        }
        int monitorBits = facts == null ? 0 : facts.monitorBits;
        String monitor;
        if (monitorRate <= 0) {
            monitor = UiStrings.t("系统接收格式待确认。");
        } else {
            String delivery = received ? UiStrings.t("AudioTrack 已接收") : UiStrings.t("已探测系统接受");
            monitor = delivery + " · PCM " + MainActivity.rate(monitorRate)
                    + (facts != null && present(facts.monitorEncoding) ? " · " + facts.monitorEncoding
                            : monitorBits > 0 ? UiStrings.f(" · %1$s 位", monitorBits) : "");
            if (facts != null && facts.audioTrackRate > 0)
                monitor += UiStrings.f("\nAudioTrack 配置 %1$s", MainActivity.rate(facts.audioTrackRate));
            if (state.sharedOutputClock != null && state.sharedOutputClock.status != SharedOutputClock.Status.CHECKING) {
                monitor += "\n" + OutputSettingsSheet.status(state.sharedOutputClock);
                if (Double.isFinite(state.sharedOutputClock.speedRatio))
                    monitor += String.format(Locale.ROOT, " · %.2f×", state.sharedOutputClock.speedRatio);
            }
            if (dsd) monitor += UiStrings.t("\nDSD 调制后的 PCM 监听");
            else if (state.targetRate > 0 && monitorRate != state.targetRate) monitor += UiStrings.t("\n播放端正在转换采样率。");
            monitor += UiStrings.f("\n经 Android 共享音频路径输出。%1$s", (dsd || (sourcePcm > 0 && engineRate > 0 && sourcePcm != engineRate)
                        || (engineRate > 0 && monitorRate != engineRate) ? UiStrings.t("软件转换已改变源样本。") : UiStrings.t("硬件逐位状态未知。")));
        }
        SignalChainTone monitorTone = received && (dsd || (observed && engineRate > 0 && monitorRate > 0 && engineRate != monitorRate))
                ? SignalChainTone.NO : SignalChainTone.NORMAL;
        data.put("android", UiStrings.t("Android PCM 接收"), monitor + ("android".equals(gpuNode) ? gpuDetail(facts) : ""),
                monitorTone, "android".equals(gpuNode));

        String output = facts == null ? "" : facts.outputDevice;
        if (!present(output) && (active || (state.paused && observed))) output = state.outputDevice;
        String rates = "";
        if (facts != null && facts.routeAdvertisedRates.length > 0) {
            java.util.StringJoiner values = new java.util.StringJoiner("、");
            for (int advertised : facts.routeAdvertisedRates) values.add(MainActivity.rate(advertised));
            rates = UiStrings.f("\n设备声明采样率 %1$s", values);
        }
        data.put("route", UiStrings.t("实际输出路由"), UiStrings.f("%1$s\n硬件锁率与硬件位深未由 Android 提供。", defined(output, UiStrings.t("此曲的输出路由待 Android 报告。")) + rates), false);
        return data;
    }

    static SignalChainTone sourceTone(String format, String decoder, boolean verified) {
        String codec = format.toLowerCase(Locale.ROOT).split(";", 2)[0].trim().replaceFirst("^audio/(?:x-)?", "");
        SignalChainTone identified = codecTone(codec);
        if (identified == SignalChainTone.NORMAL) {
            for (String component : decoder.toLowerCase(Locale.ROOT).split("[. _-]")) {
                identified = codecTone(component);
                if (identified != SignalChainTone.NORMAL) break;
            }
        }
        return identified == SignalChainTone.YES && !verified ? SignalChainTone.NORMAL : identified;
    }

    private static SignalChainTone codecTone(String format) {
        return switch (format) {
            case "mp3", "mpeg", "mp2", "mp4a-latm", "aac", "aac-adts", "opus", "vorbis", "ac3", "eac3", "dts", "amr", "amr-wb" -> SignalChainTone.LOSSY;
            case "wav", "wave", "pcm", "flac", "alac", "aiff", "ape", "dsd", "dsf", "dff" -> SignalChainTone.YES;
            default -> SignalChainTone.NORMAL;
        };
    }

    static SignalChainTone decodeTone(SignalChainTone source, boolean decoded, boolean changed) {
        if (!decoded) return SignalChainTone.NORMAL;
        return changed ? SignalChainTone.NO : source;
    }

    static SignalChainTone processingTone(boolean measured, boolean changed, boolean bypass) {
        if (!measured) return SignalChainTone.NORMAL;
        if (changed) return SignalChainTone.NO;
        return bypass ? SignalChainTone.YES : SignalChainTone.NORMAL;
    }

    private static SignalChainTone playbackResult(PlaybackService.State state, SignalChainTone source) {
        PlaybackService.ProcessingFacts facts = state.processingFacts;
        if (facts == null || present(state.error)) return SignalChainTone.UNKNOWN;
        boolean delivered = facts.usbExclusive ? facts.usbCompletedFrames > 0 : state.writtenFrames > 0 || state.presentedFrames > 0;
        if (!delivered) return SignalChainTone.UNKNOWN;
        if (facts.usbNativeDsdActive) {
            if(facts.usbDop)return SignalChainTone.UNKNOWN;
            if (nativeDsdConversion(facts)) return SignalChainTone.NO;
            if (facts.verifiedSource && "dsd1".equals(facts.inputSampleFormat) && !facts.streamingDsd
                    && "raw-dsd".equals(facts.mode) && facts.sourceRate > 0 && facts.sourceRate == facts.usbNativeDsdRate)
                return SignalChainTone.DIRECT;
            return SignalChainTone.UNKNOWN;
        }
        if (facts.usbExclusive && facts.usbModifiedPcmFrames > 0) return SignalChainTone.NO;
        if (facts.usbExclusive && facts.usbPcmSourceDirect && !facts.usbPcmDigitalUnity) return SignalChainTone.NO;
        int outputBits = facts.usbExclusive ? facts.usbBits : facts.monitorBits;
        if (facts.engineVerified && (state.dsdMultiple > 0 || facts.sourceBits == 1 || facts.pcmEffectsChanged
                || (facts.sourcePcmRate > 0 && facts.targetRate > 0 && facts.sourcePcmRate != facts.targetRate)
                || (facts.targetRate > 0 && facts.monitorRate > 0 && facts.targetRate != facts.monitorRate)
                || (facts.verifiedSource && outputBits > 0 && facts.sourceBits > outputBits)
                || (facts.floatPlaybackSource && ("ieee_float64".equals(facts.inputSampleFormat)
                || facts.integerQuantizationStages == 1 || facts.floatPlaybackClampedSamples > 0 || facts.floatPlaybackNonFiniteSamples > 0))))
            return SignalChainTone.NO;
        if (facts.usbExclusive && facts.usbPcmDigitalUnity) return verifiedOutputTone(source);
        return SignalChainTone.UNKNOWN;
    }

    static SignalChainTone verifiedOutputTone(SignalChainTone source) {
        return source == SignalChainTone.LOSSY ? SignalChainTone.LOSSY : SignalChainTone.YES;
    }

    private static boolean nativeDsdConversion(PlaybackService.ProcessingFacts facts) {
        return facts.sourceBits > 1 || present(facts.appliedSdmModulator)
                || (facts.sourceRate > 0 && facts.usbNativeDsdRate != facts.sourceRate);
    }

    private static String gpuNode(PlaybackService.ProcessingFacts facts) {
        if (facts == null || !facts.engineVerified || !facts.usedGpu || facts.gpuDispatchBlocks <= 0) return "";
        return switch (facts.streamGpuStage) {
            case "packed_dsd_source_cic" -> "decode";
            case "packed_dsd_monitor_cic" -> "android";
            case "dsd_interpolation_compensated_float_pair" -> "filter";
            default -> !facts.streamingDsd && facts.gpuFilterStageMask > 0 ? "filter" : "";
        };
    }

    private static String gpuDetail(PlaybackService.ProcessingFacts facts) {
        String description = UiStrings.f("\n%1$s · 实际派发 %2$s 块", defined(facts.gpuDevice, "Adreno OpenCL"), facts.gpuDispatchBlocks);
        return description + switch (facts.streamGpuStage) {
            case "dsd_interpolation_compensated_float_pair" -> UiStrings.t(" · 目标 DSD 插值");
            case "packed_dsd_source_cic" -> UiStrings.t(" · DSD 音源抽取");
            case "packed_dsd_monitor_cic" -> UiStrings.t(" · DSD 转 PCM 监听");
            default -> "";
        };
    }

    private static String resultDetail(SignalChainTone tone, boolean exclusive) {
        return switch (tone) {
            case DIRECT -> UiStrings.t("原生 DSD · USB 独占传输");
            case YES -> UiStrings.t("按原采样率送出 · PCM 原电平");
            case LOSSY -> UiStrings.t("按原采样率送出 · PCM 原电平");
            case NO -> UiStrings.t("软件转换已改变源样本。");
            default -> exclusive ? UiStrings.t("本次未确认是否逐位输出。") : UiStrings.t("硬件逐位状态未知。");
        };
    }

    private void result(SignalChainTone tone, String detail) {
        String label = switch (tone) {
            case DIRECT -> UiStrings.t("1-bit 逐位直通");
            case YES -> UiStrings.t("逐位输出已验证");
            case LOSSY -> UiStrings.t("链路逐位，音源有损");
            case NO -> UiStrings.t("非逐位输出");
            default -> UiStrings.t("逐位状态待核验");
        };
        put("result", label, detail, tone, false);
    }

    private void put(String id, String label, String value, boolean gpu) {
        put(id, label, value, SignalChainTone.NORMAL, gpu);
    }

    private void put(String id, String label, String value, SignalChainTone tone, boolean gpu) {
        entries.put(id, new Entry(label, value, tone, gpu));
    }
    private static String activeCompute(PlaybackService.ProcessingFacts facts) {
        if ("raw_dsd_live_cpu_interpolation".equals(facts.streamGpuFallback)) return "CPU";
        return facts.usedGpu && facts.gpuDispatchBlocks > 0 ? "CPU＋GPU" : "CPU";
    }

    static String nativeDsdFormat(int frequency) {
        for (int level = 64; level <= 1024; level *= 2) {
            if (frequency == 44100 * level || frequency == 48000 * level)
                return "DSD" + level + " · " + MainActivity.dsdRate(frequency);
        }
        return MainActivity.dsdRate(frequency);
    }
    private static String rate(int value, boolean dsd) { return dsd ? MainActivity.dsdRate(value) : MainActivity.rate(value); }
    private static String pcmRate(int value) { return value > 0 ? MainActivity.rate(value) + " PCM" : UiStrings.t("源 PCM 采样率待确认"); }
    private static boolean present(String value) { return value != null && !value.trim().isEmpty(); }
    private static String defined(String value, String fallback) { return present(value) ? value : fallback; }

    private static String fileFormat(MusicLibrary.Track track) {
        if (!present(track.mimeType)) return "";
        String kind = track.mimeType.replace("audio/", "").replaceFirst("^x-", "");
        if (kind.equalsIgnoreCase("mpeg")) return "MP3";
        return kind;
    }

    static final class Entry {
        final String label, value;
        final SignalChainTone tone;
        final boolean gpu;
        Entry(String label, String value, SignalChainTone tone, boolean gpu) {
            this.label = label; this.value = value; this.tone = tone; this.gpu = gpu;
        }
    }
}
