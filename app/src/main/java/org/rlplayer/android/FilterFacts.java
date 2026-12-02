package org.rlplayer.android;

import org.json.JSONArray;
import org.json.JSONObject;

final class FilterFacts {
    private FilterFacts() {}

    static String describe(JSONObject facts) {
        JSONArray stages = facts.optJSONArray("stages");
        if (stages == null || stages.length() == 0) return "";
        long total = facts.optLong("coefficientCount", 0);
        int request = facts.optInt("requestedTaps", 0);
        StringBuilder text = new StringBuilder();
        if (request > 0) {
            text.append(UiStrings.t("原型抽头预算 ")).append(request);
            if (facts.has("tapsChangedPlan")) text.append(facts.optBoolean("tapsChangedPlan") ? UiStrings.t(" · 已改变设计") : UiStrings.t(" · 实际设计与自动相同"));
            text.append(" · ");
        }
        else text.append(UiStrings.t("自动抽头 · "));
        text.append(stages.length()).append(UiStrings.t(" 级滤波"));
        if (total > 0) text.append(UiStrings.t(" · 共 ")).append(total).append(UiStrings.t(" 个系数"));
        String phase = facts.optString("filterPhase");
        if (phase.equals("lp")) text.append(UiStrings.t(" · 线性相位"));
        else if (phase.equals("mp")) text.append(UiStrings.t(" · 最小相位"));
        else if (phase.equals("mix")) text.append(UiStrings.t(" · 混合相位"));
        if (facts.optBoolean("filterApodizing")) text.append(UiStrings.t(" · 切趾"));
        for (int index = 0; index < stages.length(); index++) {
            JSONObject stage = stages.optJSONObject(index);
            if (stage == null) continue;
            text.append(UiStrings.t("\n第 ")).append(index + 1).append(UiStrings.t(" 级 · ")).append(MainActivity.rate(stage.optInt("inputRate")))
                    .append(" → ").append(MainActivity.rate(stage.optInt("outputRate")));
            if (stage.optInt("upFactor") > 0) text.append(" · ").append(stage.optInt("upFactor")).append(':').append(stage.optInt("downFactor"));
            if (stage.optLong("tapsPerPhase") > 0) text.append(UiStrings.t("\n  每相 ")).append(stage.optLong("tapsPerPhase")).append(UiStrings.t(" 抽头"));
            if (stage.optLong("coefficientCount") > 0) text.append(" · ").append(stage.optLong("coefficientCount")).append(UiStrings.t(" 个系数"));
            if (stage.has("usesFixed")) text.append(stage.optBoolean("usesFixed") ? UiStrings.t(" · 定点") : UiStrings.t(" · 浮点"));
        }
        if (facts.has("tailFrames")) text.append(UiStrings.t("\n输出尾帧 ")).append(facts.optLong("tailFrames"));
        return text.toString();
    }

    static String backend(JSONObject facts) {
        if (!facts.has("usedGpu")) return "";
        long failures = Math.max(0L, facts.optLong("gpuAttemptedBlocks") - facts.optLong("gpuDispatchBlocks"));
        String reason = gpuReason(facts.optString("gpuFallbackReason"));
        if (facts.optBoolean("usedGpu")) {
            int mask = facts.optInt("gpuStageMask", 0);
            String result = UiStrings.f("GPU 实际运行 · %1$s · %2$s 块 · %3$s 个样本", facts.optString("gpuDevice", "Adreno OpenCL"), facts.optLong("gpuDispatchBlocks"), facts.optLong("gpuComputedSamples"));
            if (mask != 0) {
                StringBuilder stages = new StringBuilder();
                for (int i = 0; i < 16; i++) if ((mask & (1 << i)) != 0) {
                    if (stages.length() != 0) stages.append('、');
                    stages.append(i + 1);
                }
                result += UiStrings.f(" · 第 %1$s 级", stages);
            }
            int levels = facts.optInt("resamplerStages", 0);
            if (levels > Integer.bitCount(mask)) result += UiStrings.t(" · 其余滤波级由 CPU 执行");
            if (failures > 0) result += UiStrings.f("\n%1$s 个已尝试的块回到 CPU%2$s", failures, (reason.isEmpty() ? "" : " · " + reason));
            else if (!reason.isEmpty()) result += "\n" + reason;
            return result;
        }
        String result = failures > 0 ? UiStrings.f("CPU 执行 · %1$s 个已尝试的 GPU 块回到 CPU", failures) : UiStrings.t("CPU 执行");
        return reason.isEmpty() ? result : result + " · " + reason;
    }

    static String gpuReason(String code) {
        if (code == null || code.isEmpty()) return "";
        String meaning;
        switch (code) {
            case "auto_no_verified_dsd_speedup":
                return UiStrings.t("当前设备或 DSD 输出规格采用 CPU");
            case "raw_dsd_gpu_sustained_throughput":
                return UiStrings.t("GPU 预热后的持续速度不足，本曲由 CPU 处理");
            case "raw_dsd_live_cpu_interpolation":
                return UiStrings.t("缓冲持续下降，后续滤波已切换到 CPU");
            case "no_resampling": meaning = UiStrings.t("此次处理没有升频滤波"); break;
            case "first_stage_not_fixed": meaning = UiStrings.t("这一级滤波使用双精度浮点"); break;
            case "below_auto_threshold":
                meaning = UiStrings.t("预计 GPU 启动和传输成本较高，自动策略采用 CPU"); break;
            case "auto_track_too_short":
                meaning = UiStrings.t("曲目未达到已验证的时长门槛，自动策略采用 CPU"); break;
            case "auto_policy_unverified": case "auto_no_verified_speedup":
                meaning = UiStrings.t("当前滤波和音频配置尚未验证提速，自动策略采用 CPU"); break;
            case "auto_device_not_verified":
                meaning = UiStrings.t("当前 Adreno 型号或驱动版本尚未验证，自动策略采用 CPU"); break;
            case "opencl_unavailable": meaning = UiStrings.t("应用无法初始化 Adreno OpenCL 或驱动自检未通过"); break;
            case "no_eligible_fixed_block": meaning = UiStrings.t("本次输入没有符合条件的定点滤波块"); break;
            case "opencl_coefficient_shape": meaning = UiStrings.t("滤波系数布局不适用于此 GPU 路径"); break;
            case "opencl_coefficient_upload": meaning = UiStrings.t("GPU 滤波系数上传失败"); break;
            case "opencl_block_shape": case "opencl_block_range": case "opencl_history_shape": case "opencl_mapping_range":
                meaning = UiStrings.t("此滤波块的布局或索引超出 GPU 路径范围"); break;
            case "opencl_input_outside_int32": meaning = UiStrings.t("输入样本超出 GPU 核心支持的 32 位整数范围"); break;
            case "opencl_block_buffer": case "opencl_host_allocation": meaning = UiStrings.t("GPU 处理中间缓冲区分配失败"); break;
            case "opencl_kernel_args": meaning = UiStrings.t("驱动无法配置本次滤波核心"); break;
            case "opencl_execution_failed": case "opencl_dispatch_fallback":
                meaning = UiStrings.t("OpenCL 驱动执行或读取结果失败"); break;
            default: meaning = UiStrings.t("GPU 本次未能处理该滤波配置"); break;
        }
        return meaning + "（" + code + "）";
    }
}
