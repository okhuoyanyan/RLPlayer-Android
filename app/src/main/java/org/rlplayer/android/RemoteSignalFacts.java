package org.rlplayer.android;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONObject;

/** Facts in Mobile v1 status. Early servers may omit either route or the whole chain. */
final class RemoteSignalFacts {
    record Line(String title, String detail, SignalChainTone tone, boolean gpu) {
        Line(String title, String detail, SignalChainTone tone) { this(title, detail, tone, false); }
        Line(String title, String detail) { this(title, detail, SignalChainTone.NORMAL, false); }
    }
    record Position(String id, String revision, double duration) {
        boolean matches(Position other) { return equals(other); }
    }

    static boolean cd(JSONObject status) {
        return status.optBoolean("cd") || cda(status.optString("sourceName")) || cda(status.optString("current"));
    }

    private static boolean cda(String name) { return name.trim().toLowerCase(Locale.ROOT).endsWith(".cda"); }

    static Position position(JSONObject status) {
        double duration = status.optDouble("dur", 0);
        String id = status.optString("id");
        Object seek = status.opt("seekWritable");
        boolean writable = seek == null ? !cd(status) : Boolean.TRUE.equals(seek);
        if (!writable || id.isEmpty() || !Double.isFinite(duration) || duration <= 0) return null;
        return new Position(id, status.optString("handoffRevision"), duration);
    }

    static boolean volumeWritable(JSONObject status) {
        if (!Boolean.TRUE.equals(status.opt("volumeWritable")) || status.optBoolean("rawVolumeLocked")) return false;
        if (!cd(status)) return true;
        Position current = position(status);
        return cdDigital(status) && current != null && !current.revision().isEmpty();
    }

    private static boolean cdDigital(JSONObject status) {
        return cdShared(status) || (cd(status) && Boolean.TRUE.equals(status.opt("cdCanSeek"))
                && ("cdda".equals(status.optString("cdTransport")) || "asio".equals(status.optString("outBackend"))));
    }

    private static boolean cdShared(JSONObject status) {
        return cd(status) && "shared-cdda".equals(status.optString("cdTransport"));
    }

    private static int outputRate(JSONObject status) {
        if (!cd(status)) return status.optInt("outRate");
        if (cdShared(status)) return status.optInt("cdSharedMixRate");
        return cdDigital(status) ? status.optInt("outRate") : 0;
    }

    private static String route(JSONObject status) {
        switch (status.optString("outBackend")) {
            case "wasapi-shared": return UiStrings.t("Windows 共享");
            case "wasapi-exclusive": return UiStrings.t("Windows 独占");
            case "asio": return "ASIO";
            case "null": return UiStrings.t("空输出");
            case "upnp": return UiStrings.t("UPnP 渲染器");
            case "mci": return "Windows MCI";
            default: break;
        }
        switch (status.optString("outAccess")) {
            case "shared": return UiStrings.t("Windows 共享");
            case "exclusive": return UiStrings.t("Windows 独占");
            default: break;
        }
        if (cdShared(status)) return UiStrings.t("Windows 共享");
        if (cdDigital(status)) return UiStrings.t("Windows 独占");
        // A historical CD server may return the previous digital route.
        if (!cd(status) && !status.has("outBackend") && !status.has("outAccess")
                && Boolean.TRUE.equals(status.opt("outShared"))) return UiStrings.t("Windows 共享");
        return "";
    }

    private static String appendRoute(String facts, String route) {
        return route.isEmpty() ? facts : facts.isEmpty() ? route : facts + " · " + route;
    }

    static String summary(JSONObject status) {
        boolean cd = cd(status);
        int out = outputRate(status);
        int source = status.optInt(cd ? "cdSourceRate" : "inRate");
        String mode = dsdOutput(status, out, false);
        String route = route(status);
        if (!cd && !mode.isEmpty()) return appendRoute(mode, route);
        if (out <= 0) return route.isEmpty() ? UiStrings.t("查看电脑报告") : route;
        String result = source > 0 && source != out ? rate(source) + " → " + rate(out) : rate(out);
        return appendRoute(result, route);
    }

    private static String dsdOutput(JSONObject status, int out, boolean includeCarrier) {
        String mode = status.optString("outMode");
        if (!"dop".equals(mode) && !"native".equals(mode)) return "";
        String label = "dop".equals(mode) ? "DoP" : "Native DSD";
        int level = status.optInt("dsd");
        int bitRate = status.optInt("dsdRate");
        if (level > 0) label += " · DSD" + level;
        if (bitRate > 0) label += " · " + rate(bitRate);
        if ("dop".equals(mode) && out > 0 && includeCarrier) label += UiStrings.f(" · 载波 %1$s", rate(out));
        return label;
    }

    private static boolean stopped(JSONObject status) {
        return Boolean.FALSE.equals(status.opt("playing")) && Boolean.FALSE.equals(status.opt("paused"));
    }

    private static boolean canReport(JSONObject status) {
        return !stopped(status) && (!cd(status) || cdDigital(status));
    }

    private static Line conclusion(JSONObject status) {
        SignalChainTone tone = canReport(status) ? switch (status.optString("bitPerfect").toLowerCase(Locale.ROOT)) {
            case "direct" -> SignalChainTone.DIRECT;
            case "yes" -> SignalChainTone.YES;
            case "lossy" -> SignalChainTone.LOSSY;
            case "no" -> SignalChainTone.NO;
            default -> SignalChainTone.UNKNOWN;
        } : SignalChainTone.UNKNOWN;
        String label = switch (tone) {
            case DIRECT -> UiStrings.t("1-bit 逐位直通");
            case YES -> UiStrings.t("逐位直通");
            case LOSSY -> UiStrings.t("链路逐位 · 源有损");
            case NO -> UiStrings.t("否");
            default -> UiStrings.t("待核验");
        };
        String reason = canReport(status) ? status.optString("bitPerfectWhy").trim() : "";
        return new Line("Bit-perfect · " + label,
                reason.isEmpty() && tone == SignalChainTone.UNKNOWN
                        ? UiStrings.t("电脑未报告当前信号链") : reason, tone);
    }

    static List<Line> disconnected() {
        return List.of(new Line("Bit-perfect · " + UiStrings.t("待核验"), UiStrings.t("电脑未连接"), SignalChainTone.UNKNOWN));
    }

    static List<Line> lines(JSONObject status) {
        List<Line> result = new ArrayList<>();
        boolean cd = cd(status);
        boolean cdDigital = cdDigital(status);
        Line conclusion = conclusion(status);
        result.add(conclusion);
        if (stopped(status)) return result;
        Object sourceLossy = status.opt("srcLossy");
        SignalChainTone sourceTone = Boolean.TRUE.equals(sourceLossy) || conclusion.tone() == SignalChainTone.LOSSY
                ? SignalChainTone.LOSSY
                : Boolean.FALSE.equals(sourceLossy) ? SignalChainTone.YES : SignalChainTone.UNKNOWN;
        if (cd) {
            int source = status.optInt("cdSourceRate");
            result.add(new Line(UiStrings.t("实体音频 CD"), source > 0 ? UiStrings.f("光盘源 · %1$s", rate(source)) : UiStrings.t("电脑未报告光盘源规格")));
        } else {
            int source = status.optInt("inRate");
            if (source > 0) result.add(new Line(UiStrings.t("电脑音源"), rate(source), sourceTone));
        }

        // Historical CD servers may report the previous digital job's output.
        // The CD-specific shared endpoint and rate qualify its sound path.
        int output = outputRate(status);
        String raw = cd ? "" : dsdOutput(status, output, true);
        String route = route(status);
        if (!raw.isEmpty() || output > 0) {
            String label = appendRoute(raw.isEmpty() ? rate(output) : raw, route);
            if (raw.isEmpty()) {
                String format = status.optString("outFormat");
                int bits = status.optInt("outBits");
                if ("float32".equals(format)) label += UiStrings.t(" · 32 位浮点");
                else if (bits > 0) label += UiStrings.f(" · %1$s 位", bits);
                if ("pcm".equals(status.optString("outMode")) || cdDigital) label += " PCM";
            }
            SignalChainTone outputTone = conclusion.tone() == SignalChainTone.YES || conclusion.tone() == SignalChainTone.DIRECT
                    ? SignalChainTone.YES : SignalChainTone.UNKNOWN;
            result.add(new Line(UiStrings.t("电脑报告输出"), label, outputTone));
        } else if (!route.isEmpty()) {
            result.add(new Line(UiStrings.t("电脑报告输出"), route));
        }
        String outputName = cdDigital ? status.optString("cdOutputName").trim() : "";
        if (outputName.isEmpty()) outputName = status.optString("outDeviceName").trim();
        if ((!cd || cdDigital) && !outputName.isEmpty()) result.add(new Line(UiStrings.t("电脑输出设备"), outputName));

        if (!cd || cdDigital) {
            boolean resampleGpu = Boolean.TRUE.equals(status.opt("gpuResample"));
            Object convFact = status.opt("gpuConv");
            if (!(convFact instanceof Boolean)) convFact = status.opt("convGpu");
            boolean convolutionGpu = Boolean.TRUE.equals(convFact);
            if (Boolean.TRUE.equals(status.opt("resample")) || resampleGpu) {
                result.add(new Line(UiStrings.t("采样率转换"), UiStrings.t("电脑报告已转换"),
                        SignalChainTone.NO, resampleGpu));
            } else if (Boolean.FALSE.equals(status.opt("resample"))) {
                result.add(new Line(UiStrings.t("采样率转换"), UiStrings.t("电脑报告未转换"), SignalChainTone.YES));
            }
            if (Boolean.TRUE.equals(status.opt("eq")) || Boolean.TRUE.equals(status.opt("conv")) || convolutionGpu) {
                result.add(new Line(UiStrings.t("EQ / 卷积"), "", SignalChainTone.NO, convolutionGpu));
            }
            if (Boolean.TRUE.equals(status.opt("gpuUsed")) && !resampleGpu && !convolutionGpu) {
                result.add(new Line(UiStrings.t("GPU 参与播放"), UiStrings.t("电脑未报告 GPU 参与环节")));
            }
        }
        if (cd && !cdDigital && output <= 0 && route.isEmpty())
            result.add(new Line(UiStrings.t("电脑输出"), UiStrings.t("此服务器未报告可核对的 CD 输出链路")));
        return result;
    }

    private static String rate(int value) {
        int scale = value >= 1_000_000 ? 6 : 3;
        return BigDecimal.valueOf(value, scale).stripTrailingZeros().toPlainString() + (scale == 6 ? " MHz" : " kHz");
    }
}
