package io.tythee;

import java.util.Arrays;
import java.util.Locale;

/**
 * 并行 CPU/GPU VBlank 精准对齐调度器（纯 Java 8，零原生依赖，供运行期与无头单测共用）。
 *
 * <p>核心原理（替代会串行化 CPU/GPU 的深度 1 阻塞等待）:
 *   1) <b>保持 CPU/GPU 并行</b>：不等待上一帧（N-1）上屏完成再开工，而是瞄准本帧目标 VBlank 信号 {@code V_target}，
 *      推算出最晚安全唤醒点：
 *      {@code wakeTarget = (V_target - safetyMargin) - (estLead + estSubmitGap + estGpu)}。
 *      只要 {@code max(estLead, estGpu) < 0.90 * T_refresh}，即使 {@code estLead + estGpu > T_refresh}，
 *      本帧 CPU 也会自然提前在上一帧 GPU 执行期间并行开工，既满帧又不积压交换链队列。
 *   2) <b>单侧正向波动安全垫</b>：
 *      早完成无害（只多等零点几毫秒上屏），晚完成会直接错过 VBlank 掉帧。
 *      因此波动统计严格只取正向超时 {@code e+ = max(0, actualWork - expectedWork)}（早完成记 0），
 *      用 64 帧滑窗 P95 + 快升慢降包络吸收 20Hz Tick 与轻载降频抖动，同时过滤孤立毛刺。
 *   3) <b>闭环微调安全垫</b>：
 *      仅以真实的 GPU 完成相对 VBlank 误差 {@code endErr = gpuEnd - V_target} 为闭环依据：
 *      轻载下实测 {@code endErr > 0}（迟到错过上屏信号）时小步垫高 {@code adaptiveExtraNs}；
 *      连续稳定 5 秒零迟到后缓慢回探释放冗余延迟。</p>
 */
public final class VBlankPacer {
    /** 单侧正向超时滑窗容量（64 帧覆盖 240Hz 下 ~5 次 20Hz Tick，P95 恰好包住周期性抖动并踢掉孤立毛刺）。 */
    public static final int JITTER_WINDOW_SIZE = 64;
    /** P95 排序下标（64 帧第 61 小，过滤最极端的 3 帧孤立卡顿）。 */
    private static final int JITTER_P95_INDEX = 60;

    public static final long BASE_CUSHION_MIN_NS = 500_000L;   // 0.50ms
    public static final long BASE_CUSHION_MAX_NS = 1_200_000L; // 1.20ms
    public static final double BASE_CUSHION_RATIO = 0.08;
    public static final double MAX_ADAPTIVE_EXTRA_RATIO = 0.35;
    public static final double MAX_TOTAL_MARGIN_RATIO = 0.45;
    /** 并行容量判定门限：仅当 max(lead, gpu) < 0.90 * T_refresh 时才由 VBlankPacer 控节拍，避免硬件瓶颈期误降帧率。 */
    public static final double PARALLEL_CAPACITY_RATIO = 0.90;
    public static final long ADAPTIVE_BUMP_NS = 250_000L;      // 每次实测迟到垫高 0.25ms
    public static final long ADAPTIVE_DECAY_STEP_NS = 20_000L; // 稳定后每秒回探 -0.02ms
    public static final long ADAPTIVE_DECAY_WARMUP_NS = 5_000_000_000L; // 连续 5 秒零迟到才开始缓降

    private static final double JITTER_ATTACK_ALPHA = 0.50;
    private static final double JITTER_DECAY_ALPHA = 0.05;
    private static final double SUBMIT_GAP_ALPHA = 0.10;
    private static final long MAX_SUBMIT_GAP_NS = 2_000_000L;

    private final long[] posOvershootRing = new long[JITTER_WINDOW_SIZE];
    private final long[] sortScratch = new long[JITTER_WINDOW_SIZE];
    private int ringCursor = 0;
    private int ringCount = 0;

    private long estSubmitGapNs = 0L;
    private boolean hasSubmitGap = false;
    private long smoothedPosJitterNs = 0L;
    private long adaptiveExtraNs = 0L;
    private long lastLateAtNs = 0L;
    private long lastDecayAtNs = 0L;
    private int lateCount = 0;

    private long prevTargetVBlankNs = 0L;
    private long lastPeriodNs = 0L;
    private long lastBaseCushionNs = 0L;
    private long lastSafetyMarginNs = 0L;
    private long lastEndErrorNs = Long.MIN_VALUE;
    private boolean activeLastFrame = false;

    public void resetTarget() {
        this.prevTargetVBlankNs = 0L;
        this.activeLastFrame = false;
    }

    public void resetAll() {
        Arrays.fill(posOvershootRing, 0L);
        ringCursor = 0;
        ringCount = 0;
        estSubmitGapNs = 0L;
        hasSubmitGap = false;
        smoothedPosJitterNs = 0L;
        adaptiveExtraNs = 0L;
        lastLateAtNs = 0L;
        lastDecayAtNs = 0L;
        lateCount = 0;
        prevTargetVBlankNs = 0L;
        lastPeriodNs = 0L;
        lastBaseCushionNs = 0L;
        lastSafetyMarginNs = 0L;
        lastEndErrorNs = Long.MIN_VALUE;
        activeLastFrame = false;
    }

    public boolean isActiveLastFrame() {
        return activeLastFrame;
    }

    public long getLastPeriodNs() {
        return lastPeriodNs;
    }

    public long getEstSubmitGapNs() {
        return estSubmitGapNs;
    }

    public long getSmoothedPosJitterNs() {
        return smoothedPosJitterNs;
    }

    public long getAdaptiveExtraNs() {
        return adaptiveExtraNs;
    }

    public long getLastSafetyMarginNs() {
        return lastSafetyMarginNs;
    }

    public long getLastEndErrorNs() {
        return lastEndErrorNs;
    }

    public int getLateCount() {
        return lateCount;
    }

    /** 当前 CPU/GPU 并行吞吐是否足以跑满显示器刷新率（若已瓶颈，应交还普通 GPU 对齐以免把 180FPS 硬压到 120FPS）。 */
    public static boolean canSustainRefreshRate(long estLeadNs, long estGpuNs, long periodNs) {
        if (periodNs <= 0L) {
            return false;
        }
        long bottleneckNs = Math.max(Math.max(0L, estLeadNs), Math.max(0L, estGpuNs));
        return bottleneckNs < Math.round(periodNs * PARALLEL_CAPACITY_RATIO);
    }

    /** 计算基础安全垫：覆盖 OS 唤醒微抖动与合成器锁存边沿，按刷新周期钳制在 [0.50ms, 1.20ms]。 */
    public static long computeBaseCushionNs(long periodNs) {
        if (periodNs <= 0L) {
            return BASE_CUSHION_MIN_NS;
        }
        long scaled = Math.round(periodNs * BASE_CUSHION_RATIO);
        return Math.max(BASE_CUSHION_MIN_NS, Math.min(BASE_CUSHION_MAX_NS, scaled));
    }

    /** 当前总安全垫 = clamp(base + 单侧正向波动 P95 + 闭环自校准余量, <= 0.45 * T_refresh)。 */
    public long computeSafetyMarginNs(long periodNs) {
        long base = computeBaseCushionNs(periodNs);
        this.lastBaseCushionNs = base;
        long raw = base + smoothedPosJitterNs + adaptiveExtraNs;
        long cap = (periodNs > 0L) ? Math.round(periodNs * MAX_TOTAL_MARGIN_RATIO) : BASE_CUSHION_MAX_NS;
        long margin = Math.min(Math.max(base, cap), raw);
        this.lastSafetyMarginNs = margin;
        return margin;
    }

    /** 把任意时刻 {@code t} 吸附到最近的硬件 VBlank 网格点 {@code anchor + k * period}。 */
    public static long snapToLattice(long t, long anchor, long period) {
        long diff = t - anchor;
        long k = Math.round((double) diff / (double) period);
        return anchor + k * period;
    }

    /** 选取不早于 {@code minTime} 的最早硬件 VBlank 网格点 {@code anchor + k * period >= minTime}。 */
    public static long ceilToLattice(long minTime, long anchor, long period) {
        long diff = minTime - anchor;
        long k = (long) Math.ceil((double) diff / (double) period);
        long v = anchor + k * period;
        while (v < minTime) {
            v += period;
        }
        return v;
    }

    private long totalWorkPredictionNs(long estLeadNs, long estGpuNs) {
        return Math.max(0L, estLeadNs) + Math.max(0L, estGpuNs) + estSubmitGapNs;
    }

    public long selectTargetVBlank(
            long nowNs,
            long estLeadNs,
            long estGpuNs,
            long vblankAnchorNs,
            long periodNs) {
        return selectTargetVBlank(nowNs, estLeadNs, estGpuNs, vblankAnchorNs, periodNs, 1);
    }

    /**
     * 在帧首为本帧选择目标 VBlank（或重投影前完工截止点）时刻 {@code V_target}，
     * 严格锁定在硬件 {@code baseLatticePeriodNs} 网格上并按 {@code stepMultiple} 拍步进。
     *
     * <p>若上一帧目标 {@code prevTargetVBlankNs} 有效，正常递增 {@code stepMultiple} 个硬件刷新周期并吸附回实时硬件网格
     * （消除晶振漂移，且在 {@code stepMultiple >= 2} 时不会因 DWM 锚点奇偶交替而跳相）；
     * 仅在冷启动或大卡顿导致目标落后超过整整 1 个步进周期时，才重新向前对齐到最早可达网格点。</p>
     */
    public long selectTargetVBlank(
            long nowNs,
            long estLeadNs,
            long estGpuNs,
            long vblankAnchorNs,
            long baseLatticePeriodNs,
            int stepMultiple) {
        if (baseLatticePeriodNs <= 0L) {
            return 0L;
        }
        int step = Math.max(1, stepMultiple);
        long stepPeriodNs = baseLatticePeriodNs * step;
        this.lastPeriodNs = stepPeriodNs;
        long margin = computeSafetyMarginNs(stepPeriodNs);
        long totalLeadNs = totalWorkPredictionNs(estLeadNs, estGpuNs) + margin;

        long target;
        if (prevTargetVBlankNs > 0L) {
            target = snapToLattice(prevTargetVBlankNs + stepPeriodNs, vblankAnchorNs, baseLatticePeriodNs);
            // 保护: 吸附后必须严格晚于上一帧目标（至少半个硬件周期），防止微抖动导致两帧挤进同一个网格点
            if (target <= prevTargetVBlankNs + (baseLatticePeriodNs >>> 1)) {
                target += baseLatticePeriodNs;
            }
            // 若目标唤醒点落后当前时刻已超过一整步（例如加载卡顿），向前重新锁定
            if (target - totalLeadNs < nowNs - stepPeriodNs) {
                target = ceilToLattice(nowNs + totalLeadNs, vblankAnchorNs, baseLatticePeriodNs);
            }
        } else {
            target = ceilToLattice(nowNs + totalLeadNs, vblankAnchorNs, baseLatticePeriodNs);
        }
        return target;
    }

    /**
     * 在 {@code sleep()} 等待循环中动态计算距离目标 VBlank 安全唤醒点的剩余等待时长。
     * 随着 GPU 时间戳在睡梦中回报更新 {@code estLeadNs / estGpuNs}，可即时重算。
     */
    public long computeRemainingWaitNs(
            long nowNs,
            long targetVBlankNs,
            long estLeadNs,
            long estGpuNs,
            long periodNs) {
        if (targetVBlankNs <= 0L || periodNs <= 0L) {
            return 0L;
        }
        long margin = computeSafetyMarginNs(periodNs);
        long wakeTargetNs = targetVBlankNs - totalWorkPredictionNs(estLeadNs, estGpuNs) - margin;
        return Math.max(0L, wakeTargetNs - nowNs);
    }

    /** 本帧结束休眠准备开工时提交目标 VBlank。 */
    public void commitFrameWake(long targetVBlankNs, long periodNs) {
        if (targetVBlankNs <= 0L || periodNs <= 0L) {
            this.activeLastFrame = false;
            return;
        }
        this.prevTargetVBlankNs = targetVBlankNs;
        this.lastPeriodNs = periodNs;
        this.activeLastFrame = true;
    }

    /**
     * 在已完成帧回读 GPU 时间戳时更新【提交到 GPU 开工间隙】、【单侧正向波动】与【VBlank 落地误差闭环】。
     *
     * @param pureCpuNs       本帧实测 CPU 工作时长（sleepReturn -> renderSubmitEnd）
     * @param gpuDurationNs   本帧实测 GPU 执行时长（gpuStart -> gpuEnd）
     * @param submitGapNs     本帧未被上一帧 GPU 阻塞的纯提交到 GPU 开工间隙（<0 表示本帧受前帧排队影响，不更新间隙均值）
     * @param targetVBlankNs  本帧启动时瞄准的 VBlank 时刻（0 表示该帧未启用 VBlank 对齐）
     * @param gpuEndNs        本帧实测 GPU 完成时刻（System.nanoTime 域）
     * @param estLeadBeforeNs 本帧前预测 CPU 提前量
     * @param estGpuBeforeNs  本帧前预测 GPU 工作量
     */
    public void recordCompletedFrame(
            long pureCpuNs,
            long gpuDurationNs,
            long submitGapNs,
            long targetVBlankNs,
            long gpuEndNs,
            long estLeadBeforeNs,
            long estGpuBeforeNs) {
        long periodNs = this.lastPeriodNs;
        long gapBefore = this.estSubmitGapNs;

        // 0) 维护无排队场景下的提交->GPU开工间隙估计（消除期望值系统性低估导致的假正波动）
        long effectiveGapNs = gapBefore;
        if (submitGapNs >= 0L) {
            long clampedGap = Math.min(MAX_SUBMIT_GAP_NS, submitGapNs);
            effectiveGapNs = clampedGap;
            if (!hasSubmitGap) {
                estSubmitGapNs = clampedGap;
                hasSubmitGap = true;
            } else {
                estSubmitGapNs += Math.round((clampedGap - estSubmitGapNs) * SUBMIT_GAP_ALPHA);
            }
        }

        // 1) 单侧正向波动: 早完成 (actual <= expected) 严格记 0，只把晚完成的单侧正偏差送入 P95 滑窗
        long actualWorkNs = Math.max(0L, pureCpuNs) + Math.max(0L, gpuDurationNs) + Math.max(0L, effectiveGapNs);
        long expectedWorkNs = Math.max(0L, estLeadBeforeNs) + Math.max(0L, estGpuBeforeNs) + gapBefore;
        if (actualWorkNs > 0L && expectedWorkNs > 0L) {
            long posOvershoot = Math.max(0L, actualWorkNs - expectedWorkNs);
            long outlierCap = (periodNs > 0L)
                    ? Math.max(5_000_000L, periodNs >>> 1)
                    : 8_000_000L;
            long clampedPos = Math.min(posOvershoot, outlierCap);

            posOvershootRing[ringCursor] = clampedPos;
            ringCursor = (ringCursor + 1) & (JITTER_WINDOW_SIZE - 1);
            if (ringCount < JITTER_WINDOW_SIZE) {
                ringCount++;
            }

            long p95 = computeWindowP95();
            if (p95 >= smoothedPosJitterNs) {
                smoothedPosJitterNs += Math.round((p95 - smoothedPosJitterNs) * JITTER_ATTACK_ALPHA);
            } else {
                smoothedPosJitterNs += Math.round((p95 - smoothedPosJitterNs) * JITTER_DECAY_ALPHA);
            }
        }

        // 2) VBlank 落地误差闭环观测: endErr = gpuEnd - targetVBlank（负=提前安全完成，正=迟到错过 VBlank）
        if (targetVBlankNs > 0L && gpuEndNs > 0L && periodNs > 0L) {
            long endErr = gpuEndNs - targetVBlankNs;
            this.lastEndErrorNs = endErr;
            boolean notLoadBound = canSustainRefreshRate(estLeadBeforeNs, estGpuBeforeNs, periodNs);
            if (endErr > 0L && notLoadBound) {
                bumpAdaptiveExtra(gpuEndNs, periodNs);
            } else if (endErr <= 0L && adaptiveExtraNs > 0L) {
                // 连续稳定 5 秒零迟到后，每秒缓慢回探 -0.02ms，避免一次性毛刺留下永久冗余延迟
                if (lastLateAtNs == 0L || (gpuEndNs - lastLateAtNs) >= ADAPTIVE_DECAY_WARMUP_NS) {
                    if (lastDecayAtNs == 0L || (gpuEndNs - lastDecayAtNs) >= 1_000_000_000L) {
                        lastDecayAtNs = gpuEndNs;
                        adaptiveExtraNs = Math.max(0L, adaptiveExtraNs - ADAPTIVE_DECAY_STEP_NS);
                    }
                }
            }
        }
    }

    private void bumpAdaptiveExtra(long nowNs, long periodNs) {
        lateCount++;
        lastLateAtNs = nowNs;
        lastDecayAtNs = nowNs;
        // 抗积分饱和（anti-windup）：当单侧正向波动 p 本身已把总安全垫顶到上限（例如加载卡顿期）时，
        // 不让 adaptiveExtraNs 在上限之上空转累积，防止恢复稳态后残留几十秒冗余安全垫。
        long base = computeBaseCushionNs(periodNs);
        long maxMargin = Math.max(base, Math.round(periodNs * MAX_TOTAL_MARGIN_RATIO));
        long maxExtra = Math.min(
                Math.round(periodNs * MAX_ADAPTIVE_EXTRA_RATIO),
                Math.max(0L, maxMargin - base - smoothedPosJitterNs));
        adaptiveExtraNs = Math.min(maxExtra, adaptiveExtraNs + ADAPTIVE_BUMP_NS);
    }

    private long computeWindowP95() {
        int n = ringCount;
        if (n <= 0) {
            return 0L;
        }
        System.arraycopy(posOvershootRing, 0, sortScratch, 0, n);
        Arrays.sort(sortScratch, 0, n);
        int idx = (n == JITTER_WINDOW_SIZE)
                ? JITTER_P95_INDEX
                : Math.min(n - 1, (int) Math.floor((n - 1) * 0.95));
        return sortScratch[idx];
    }

    public String formatInternals() {
        if (!activeLastFrame) {
            return null;
        }
        String errStr = (lastEndErrorNs == Long.MIN_VALUE)
                ? "n/a"
                : String.format(Locale.ROOT, "%+.2fms", lastEndErrorNs / 1_000_000.0);
        return String.format(Locale.ROOT,
                "vblank{margin:%.2fms(b:%.2f+p:%.2f+e:%.2f) gap:%.2fms endErr:%s late:%d}",
                lastSafetyMarginNs / 1_000_000.0,
                lastBaseCushionNs / 1_000_000.0,
                smoothedPosJitterNs / 1_000_000.0,
                adaptiveExtraNs / 1_000_000.0,
                estSubmitGapNs / 1_000_000.0,
                errStr,
                lateCount);
    }
}