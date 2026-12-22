package io.tythee;

/**
 * 跨平台 CPU / GPU 时钟偏移校准工具（纯 Java 8，零 Vulkan/OpenGL 依赖，供运行期与无头单测共用）。
 *
 * <p>核心设计：</p>
 * <ul>
 *   <li><b>最小括号宽度择优（Min-RTT Bracket Sampling）</b>：连续执行 {@code K} 次（默认 4 次）
 *       {@code [tBefore, readGpuClockNs(), tAfter]} 括号采样，取 {@code tAfter - tBefore} 最窄的一次
 *       计算中点偏移 {@code (tBefore + bracket/2) - gpuNs}，将单次 OS 调度抢占引入的毫秒级误差降至微秒级；</li>
 *   <li><b>防抢占污染刷新门控</b>：周期刷新（如每 1s）若全部样本均遭遇系统抢占导致括号过宽，
 *       保留上一次紧括号缓存而不覆写；</li>
 *   <li><b>物理因果律健全性校验</b>：校验换算后的 GPU 时间戳满足
 *       {@code frameOriginNs - slack <= convertedSysNs <= nowNs + slack}，移除固定 2s 窗口，
 *       既能放行 3~10s 重度着色器编译/切屏长帧，又能瞬间拦截原版 RenderPearl 在 Windows 上返回
 *       {@code offset = -gpuNow} 或异域时钟等异常。</li>
 * </ul>
 */
public final class GpuClockCalibrator {
    /** 默认单轮最小括号连续采样次数（通常 1 次热缓存 + 3 次稳态采样，总耗时仅几十微秒）。 */
    public static final int DEFAULT_PROBE_COUNT = 4;
    /** 周期刷新间隔（1 秒），持续追踪 CPU/GPU 晶振微弱温漂。 */
    public static final long DEFAULT_REFRESH_INTERVAL_NS = 1_000_000_000L;
    /** 已有健康缓存时，周期刷新允许的基准括号宽度上限（0.5ms -> 中点误差 <= ±0.25ms）。 */
    public static final long BASE_ACCEPTABLE_BRACKET_NS = 500_000L;
    /** 物理因果校验时钟域容差（50ms，覆盖微秒级校准残差与驱动上报抖动）。 */
    public static final long CAUSALITY_SLACK_NS = 50_000_000L;
    /** 无帧起点锚点时用于拦截 0 附近假时间戳的兜底最大回溯跨度（10 秒）。 */
    public static final long FALLBACK_MAX_AGE_NS = 10_000_000_000L;

    @FunctionalInterface
    public interface ClockProbe {
        /** 零阻塞读取当前 GPU 时钟（纳秒）；不可用或读数无效时返回 {@link Long#MIN_VALUE}。 */
        long readGpuClockNs();
    }

    private GpuClockCalibrator() {
    }

    /**
     * 连续执行 {@code probeCount} 次括号采样，挑选 {@code tAfter - tBefore} 最窄的一次写入
     * {@code outOffsetAndBracket[0] = offsetNs}、{@code outOffsetAndBracket[1] = bracketNs}。
     */
    public static boolean sampleMinBracket(ClockProbe probe, int probeCount, long[] outOffsetAndBracket) {
        if (probe == null || outOffsetAndBracket == null || outOffsetAndBracket.length < 2) {
            return false;
        }
        int attempts = Math.max(1, probeCount);
        long bestBracket = Long.MAX_VALUE;
        long bestOffset = Long.MIN_VALUE;
        boolean found = false;
        for (int i = 0; i < attempts; i++) {
            long tBefore = System.nanoTime();
            long gpuNs = probe.readGpuClockNs();
            long tAfter = System.nanoTime();
            if (gpuNs == Long.MIN_VALUE || tAfter < tBefore) {
                continue;
            }
            long bracket = tAfter - tBefore;
            if (!found || bracket < bestBracket) {
                bestBracket = bracket;
                long cpuMid = tBefore + (bracket >>> 1);
                bestOffset = cpuMid - gpuNs;
                found = true;
            }
        }
        if (!found) {
            return false;
        }
        outOffsetAndBracket[0] = bestOffset;
        outOffsetAndBracket[1] = bestBracket;
        return true;
    }

    /**
     * 纯函数版最小括号选择器（供确定性单元测试与离线数据回放使用）。
     */
    public static boolean selectTightestBracket(
            long[] tBeforeNs, long[] tAfterNs, long[] gpuClockNs, int count, long[] outOffsetAndBracket) {
        if (tBeforeNs == null || tAfterNs == null || gpuClockNs == null
                || outOffsetAndBracket == null || outOffsetAndBracket.length < 2) {
            return false;
        }
        int n = Math.min(count, Math.min(tBeforeNs.length, Math.min(tAfterNs.length, gpuClockNs.length)));
        long bestBracket = Long.MAX_VALUE;
        long bestOffset = Long.MIN_VALUE;
        boolean found = false;
        for (int i = 0; i < n; i++) {
            long gpuNs = gpuClockNs[i];
            long tBefore = tBeforeNs[i];
            long tAfter = tAfterNs[i];
            if (gpuNs == Long.MIN_VALUE || tAfter < tBefore) {
                continue;
            }
            long bracket = tAfter - tBefore;
            if (!found || bracket < bestBracket) {
                bestBracket = bracket;
                long cpuMid = tBefore + (bracket >>> 1);
                bestOffset = cpuMid - gpuNs;
                found = true;
            }
        }
        if (!found) {
            return false;
        }
        outOffsetAndBracket[0] = bestOffset;
        outOffsetAndBracket[1] = bestBracket;
        return true;
    }

    /**
     * 判断本次最小括号刷新样本是否应当覆盖已有缓存：
     * <ul>
     *   <li>冷启动无缓存时无条件接纳（这是本机当前能测到的最窄括号）；</li>
     *   <li>已有缓存时，若新括号宽度超过 {@code max(0.5ms, prevBracketNs * 2)}，
     *       说明本轮全部采样均遭遇了 OS 抢占，拒绝覆盖旧缓存以防偏移跳变。</li>
     * </ul>
     */
    public static boolean shouldAcceptRefresh(boolean hasCached, long prevBracketNs, long newBracketNs) {
        if (newBracketNs < 0L) {
            return false;
        }
        if (!hasCached) {
            return true;
        }
        long adaptiveLimit = (prevBracketNs > 0L && prevBracketNs < (Long.MAX_VALUE / 2L))
                ? Math.max(BASE_ACCEPTABLE_BRACKET_NS, prevBracketNs * 2L)
                : BASE_ACCEPTABLE_BRACKET_NS;
        return newBracketNs <= adaptiveLimit;
    }

    /**
     * 物理因果律校验：已就绪 GPU 查询时间戳换算至 {@code System.nanoTime()} 域后，
     * 必须不晚于当前时刻（{@code nowNs + CAUSALITY_SLACK_NS}），且当提供帧 CPU 起点
     * {@code lowerBoundSysNs != 0} 时必须不早于该起点（{@code lowerBoundSysNs - CAUSALITY_SLACK_NS}）。
     * 全程采用有符号差值比较，兼容负值或临近回绕的 {@code System.nanoTime()}。
     */
    public static boolean isConvertedTimestampPlausible(
            long offsetNs, long sampleGpuNs, long lowerBoundSysNs, long nowNs) {
        if (sampleGpuNs == 0L) {
            return true;
        }
        long convertedSysNs = sampleGpuNs + offsetNs;
        if ((convertedSysNs - nowNs) > CAUSALITY_SLACK_NS) {
            return false;
        }
        if (lowerBoundSysNs != 0L) {
            return (lowerBoundSysNs - convertedSysNs) <= CAUSALITY_SLACK_NS;
        }
        return (nowNs - convertedSysNs) <= FALLBACK_MAX_AGE_NS;
    }
}