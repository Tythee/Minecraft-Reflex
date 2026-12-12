package io.tythee;

import io.tythee.config.ModConfig;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Locale;
import java.util.concurrent.locks.LockSupport;

public class ReflexScheduler {
    // ===== 估计量(新控制律仍需要): lead = sim + sub, 以及一帧投影用的 estGpu =====
    private final float alpha = 0.85f;
    private Long estimateCpuTime = null;
    private Long estimateSimTime = null;
    private Long estimateSubmissionTime = null;

    // GPU 单帧工作时长估计: 与旧 60 帧几何加权(base=1.5)稳态等价的 EWMA (alpha = 1/3, 有效记忆 ~3 帧),
    // 同时根除环形数组冷启动未按已采样本权重归一化导致的低估 Bug（首帧即可直接对齐真值）
    private static final double GPU_EWMA_ALPHA = 1.0 / 3.0;
    private static final double CPU_STAGE_EWMA_ALPHA = 0.2;
    private static final long CPU_STAGE_CLAMP_FLOOR_NS = 2_000_000L; // 2ms 钳制下限，防止 0ms 非 tick 帧锁死
    private Double estimateGpuTimeNs = null;

    // 命令缓冲采集器池 + 在途帧队列
    private final ObjectPool<GpuTimeCollector> collectorPool = new ObjectPool<>(
            GpuTimeCollector::new,
            GpuTimeCollector::reset
    );
    private final Deque<GpuTimeCollector> gpuTimeCollectorDeque = new ArrayDeque<>();
    private GpuTimeCollector currentCollector = null;
    private long currentFrameId = 0L;

    /** 按帧号缓存每帧的真实休眠耗时（供原厂异步延迟报告回填对应帧的 Sleep 时长）。 */
    private static final int SLEEP_HISTORY_MASK = 63;
    private final long[] sleepHistoryFrameIds = new long[SLEEP_HISTORY_MASK + 1];
    private final long[] sleepHistoryDurationNs = new long[SLEEP_HISTORY_MASK + 1];
    private boolean pendingNativeSleep = false;
    /** 26.2+ 标记: 已进入帧末 CommandEncoder#submit()，等待队列实际提交后立即落 RENDERSUBMIT_END（避开 awaitSubmitCompletion 阻塞）。 */
    private boolean awaitingCommandSubmit = false;

    // 上一帧(已测)的 GPU 结束时刻 —— 新控制律的对齐锚点
    private Long lastFrameGpuEndTimeSystem = null;

    private static final double FRAC_OVERSLEEP_DEADBAND = 0.02;  // Oversleep 死区 = 2% estGpu(帧间空转计数用)
    private static final long PARK_QUANTUM_NS = 1_000_000L;      // 休眠轮询粒度; 自旋阈值亦由它推导
    private static final long MAX_PARK_OVERSHOOT_NS = 16_000_000L; // 单次 park 过冲上限(覆盖 Windows 15.6ms 定时器粒度，防 OS 抢占毛刺锁高自旋阈值)

    /**
     * 单帧等待的总时长上限(硬保护)。
     *
     * 为什么必须有: sleep() 是 while(true) 循环, 每轮只 park 一个粒度, 循环退出条件完全依赖
     * calculateSleepTime() 返回 null/<=0。一旦锚点(lastFrameGpuEndTimeSystem)被算到一个过去时刻,
     * 或者 GPU 时间戳在这台机器上不可靠(核显/驱动不回时间戳、查询迟迟不就绪), 目标会持续为正,
     * 循环就永远退不出去 —— 表现为游戏彻底卡死(渲染线程被钉在 sleep 里)。
     * 1.0.4 用的是带超时的 condition.await(), 结构上不可能无限等; 1.1.x 重构成自旋+park 后丢了这个保证。
     *
     * 取 250ms 的理由: 60FPS 一帧 16.7ms、20FPS 也只有 50ms, 任何正常的单帧等待都远低于此;
     * 真到 250ms 说明估计链已经不可信, 此时【宁可不睡】也要让帧继续跑(牺牲延迟而非卡死)。
     */
    private static final long MAX_SLEEP_PER_FRAME_NS = 250_000_000L;

    /**
     * GPU 采样可接受的"完成时刻有多旧"上限。正常路径下 checkQuery 在帧末就被调用, 年龄只有几毫秒;
     * 超过 1s 说明这个查询/时钟换算已经失去意义, 宁可丢弃也不要用它锚定时序。
     */
    private static final long MAX_SAMPLE_AGE_NS = 1_000_000_000L;

    /** 被健全性过滤丢弃的 GPU 样本计数(诊断用: 非 0 说明该机器的时间戳不可信)。 */
    private long dbgRejectedSamples = 0L;

    // ---- GPU 时间戳异常的告警状态 ----
    // 策略已改为"立即暴露": 第一个异常样本就报警, 不再有"连续丢满 N 个才报"的延迟。
    // 唯一的节流是每条 WARN 每秒最多一次, 纯粹为防刷屏(高帧率下同秒内可能丢几十个样本)。
    private long samplesRejectedRun = 0L;   // 本轮连续丢弃数(恢复时清零)
    private boolean degradedWarned = false;
    private long lastDegradedWarnNs = 0L;
    private boolean cappedWarned = false;
    private long lastCappedWarnNs = 0L;
    private boolean anchorWarned = false;
    private long lastAnchorWarnNs = 0L;
    private boolean overflowWarned = false;
    private long lastOverflowWarnNs = 0L;

    // ---- F3 用的"当前是否处于异常状态"(与上面的日志冷却状态分开) ----
    // 日志有节流, 但面板要反映【此刻】的状态, 所以单独记录最近一次异常的时刻,
    // 超过 STALE 窗口视为已恢复正常, 面板不再显示。
    private static final long ABNORMAL_STALE_NS = 10_000_000_000L;   // 10 秒无新异常即视为恢复
    private long lastDegradedAtNs = 0L;    // 最近一次丢弃 GPU 样本
    private long lastCappedAtNs = 0L;      // 最近一次等待撞上限
    private long lastAnchorAtNs = 0L;      // 最近一次锚点可疑
    private long lastOverflowAtNs = 0L;    // 最近一次在途帧溢出

    /**
     * 供 F3 面板调用: 返回当前异常状态的一行描述; 一切正常时返回 null。
     *
     * 为什么要显示: 这些异常会写 WARN 到日志, 但玩家在游戏里看不到日志。
     * 面板上直接显示, 用户截图反馈时就能带上关键信息, 不必再去翻文件。
     */
    public String getAbnormalStatusForF3() {
        long now = System.nanoTime();
        StringBuilder sb = new StringBuilder();
        if (now - lastAnchorAtNs <= ABNORMAL_STALE_NS) {
            appendStatus(sb, "§c锚点可疑");
        }
        if (now - lastCappedAtNs <= ABNORMAL_STALE_NS) {
            appendStatus(sb, "§c等待被截断");
        }
        if (now - lastDegradedAtNs <= ABNORMAL_STALE_NS) {
            appendStatus(sb, String.format(Locale.ROOT, "§cGPU样本丢弃(%d)", dbgRejectedSamples));
        }
        if (now - lastOverflowAtNs <= ABNORMAL_STALE_NS) {
            appendStatus(sb, "§c查询滞留");
        }
        if (sb.length() == 0) {
            return null;
        }
        return "§6[Reflex Status] " + sb + " §7| 详见日志中的 [Reflex] WARN 行";
    }

    private static void appendStatus(StringBuilder sb, String text) {
        if (sb.length() > 0) {
            sb.append(" §7| ");
        }
        sb.append(text);
    }

    /** 全部状态清零(供切换配置或复位时使用; 目前仅在诊断场景需要)。 */
    public void clearAbnormalStatus() {
        lastDegradedAtNs = 0L;
        lastCappedAtNs = 0L;
        lastAnchorAtNs = 0L;
        lastOverflowAtNs = 0L;
    }

    /** 在途帧(已提交请求、结果未回)的队列上限。超过即丢最旧的, 防止驱动卡住查询时无限堆积。 */
    private static final int MAX_IN_FLIGHT_FRAMES = 10;
    // 停车过冲的运行时自适应: parkNanos 的实际时长取决于 OS 定时器分辨率
    // (Windows 默认 15.6ms, 若 JVM 未提升分辨率, "睡 1ms"可能实睡 15ms, Oversleep 直接爆炸)。
    // 用【实测过冲】自旋阈值自适应: 过冲大就多自旋, 精度不依赖系统配置。无拍脑盐藏数。
    private double parkOvershootNs = 0.0;
    private boolean parkSeen = false;

    // ---- 诊断用: 最近一次"等待计算"的内部量, 用于日志还原"为什么本次等 0 还是 4ms" ----
    private long dbgLeadTimeNs = 0L;
    private long dbgEstFinishRelNs = 0L;
    private long dbgSleepTimeNs = 0L;
    private long dbgDequeSize = 0L;
    private long dbgGpuEndAgeNs = -1L;
    private long dbgOversleepDeadbandNs = 0L;
    private long dbgAlignErrNs = Long.MIN_VALUE;   // 对齐误差 = renderSubmitEnd − 上一帧 gpuRenderEnd
    private long dbgGpuFreeNs = Long.MIN_VALUE;    // GPU 变闲时刻(投影)的绝对时间戳
    private boolean dbgRecordedThisFrame = false;
    private boolean dbgProjErrValid = false;
    private long dbgProjErrNs = 0L;
    private final Stat projErrStat = new Stat();
    private Long pendingProjectionNs = null;
    /** sleep() 算出的暂存标志: 本次等待是否真的拿到过正目标, 由下一帧 startFrame 取走。 */
    private boolean pendingAligned = false;
    private String dbgSleepReason = "n/a";

    /** 实测量统计(EWMA 均值 + 平均绝对偏差): 投影误差观测用。 */
    private static final class Stat {
        private static final double ALPHA = 0.02;
        private double mean = 0;
        private double mad = 0;
        private boolean init = false;

        void update(double x) {
            if (!init) {
                mean = x;
                mad = 0;
                init = true;
                return;
            }
            double d = x - mean;
            mean += ALPHA * d;
            mad = (1 - ALPHA) * (mad + ALPHA * Math.abs(d));
        }

        double mean() {
            return mean;
        }

        /** 平均绝对偏差, 作为离散度尺度使用。 */
        double sigma() {
            return mad;
        }

        boolean isInit() {
            return init;
        }
    }

    public ReflexScheduler() {
    }

    public void updateCpuTime(long cpuTimeNs) {
        long clamped = Math.max(0L, cpuTimeNs);
        if (estimateCpuTime == null) {
            estimateCpuTime = clamped;
        } else {
            estimateCpuTime = (long) (alpha * clamped + (1 - alpha) * estimateCpuTime);
        }
    }

    private static long clampCpuStageOutlier(long sampleNs, long prevEstimateNs) {
        long safe = Math.max(0L, sampleNs);
        long lo = prevEstimateNs / 2L;
        long hi = Math.max(prevEstimateNs * 2L, CPU_STAGE_CLAMP_FLOOR_NS);
        return Math.max(lo, Math.min(hi, safe));
    }

    public void updateSimTime(long simNs) {
        long safe = Math.max(0L, simNs);
        if (estimateSimTime == null) {
            estimateSimTime = safe;
        } else {
            long bounded = clampCpuStageOutlier(safe, estimateSimTime);
            estimateSimTime = (long) (CPU_STAGE_EWMA_ALPHA * bounded + (1.0 - CPU_STAGE_EWMA_ALPHA) * estimateSimTime);
        }
    }

    public void updateSubmissionTime(long subNs) {
        long safe = Math.max(0L, subNs);
        if (estimateSubmissionTime == null) {
            estimateSubmissionTime = safe;
        } else {
            long bounded = clampCpuStageOutlier(safe, estimateSubmissionTime);
            estimateSubmissionTime = (long) (CPU_STAGE_EWMA_ALPHA * bounded + (1.0 - CPU_STAGE_EWMA_ALPHA) * estimateSubmissionTime);
        }
    }

    public void updateGpuTime(long gpuTimeNs) {
        long safe = Math.max(0L, gpuTimeNs);
        if (estimateGpuTimeNs == null) {
            estimateGpuTimeNs = (double) safe;
        } else {
            estimateGpuTimeNs = GPU_EWMA_ALPHA * safe + (1.0 - GPU_EWMA_ALPHA) * estimateGpuTimeNs;
        }
    }

    public Long getEstimateGpuTime() {
        return estimateGpuTimeNs == null ? null : Math.round(estimateGpuTimeNs);
    }

    /** 记录一次 {@code LockSupport.parkNanos(PARK_QUANTUM_NS)} 的实测耗时，更新纳秒级过冲 EMA。 */
    void recordParkElapsedNs(long elapsedNs) {
        long rawOverNs = Math.max(0L, elapsedNs - PARK_QUANTUM_NS);
        double overNs = Math.min(rawOverNs, MAX_PARK_OVERSHOOT_NS);
        parkOvershootNs = parkSeen ? (parkOvershootNs * 0.75 + overNs * 0.25) : overNs;
        parkSeen = true;
    }

    long getSpinThresholdNs() {
        return PARK_QUANTUM_NS + (long) parkOvershootNs;
    }

    /** 手动微调(可选): 用户在配置里给的固定等待偏置, 默认 0。正=提交更晚, 负=更早。 */
    public long getManualOffsetNs() {
        return ModConfig.INSTANCE.getManualSleepOffsetNs();
    }

    private static String ms(long ns) {
        return String.format(Locale.ROOT, "%.2f", ns / 1_000_000.0);
    }

    private static String msSigned(long ns) {
        if (ns == Long.MIN_VALUE) return "n/a";
        return String.format(Locale.ROOT, "%+.2f", ns / 1_000_000.0);
    }

    /**
     * 诊断用: 当前实际渲染分辨率 (帧缓冲像素尺寸)。
     * 窗口大小直接决定 GPU 负载, 是判读 est.gpu 是否合理的前提, 因此打进诊断行。
     */
    private static String frameBufferSize() {
        //? if !gte_1_15 {
        /*// 1.14.x 的 Minecraft 只有私有的 window 字段, 没有 getWindow(); 这只是诊断行, 直接标 n/a。
        return "n/a";
        *///?} else {
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc == null) return "n/a";
            com.mojang.blaze3d.platform.Window w = mc.getWindow();
            if (w == null) return "n/a";
            return w.getWidth() + "x" + w.getHeight();
        } catch (Throwable t) {
            return "n/a";
        }
        //?}
    }

    /**
     * 诊断信息: 把估计量、对齐状态与最近一次等待计算的全部中间量打成一行,
     * 便于还原"本次为什么等 0ms 还是 4ms"以及当前对齐质量。
     */
    public String getInternalsString() {
        Long estGpu = getEstimateGpuTime();
        return String.format(Locale.ROOT,
                "[Reflex Internals] %s | cfg{%s} | res:%s | est={gpu:%s cpu:%s sim:%s sub:%s}ms | deque:%d gpuEndAge:%sms"
                        + " | align{err:%s lead:%s gpuFree:%s}"
                        + " | sleep{estFinishNow:%s -> sleep:%s [%s]}"
                        + " | deadband{os:%s}ms | gpuSample{dropped:%d tickScale:%s} | projErr{%s mean:%s+/-%sms}",
                NativeLatencyBridge.getInternalsTag(),
                ModConfig.INSTANCE.toShortLogString(),
                frameBufferSize(),
                estGpu != null ? ms(estGpu) : "n/a",
                estimateCpuTime != null ? ms(estimateCpuTime) : "n/a",
                estimateSimTime != null ? ms(estimateSimTime) : "n/a",
                estimateSubmissionTime != null ? ms(estimateSubmissionTime) : "n/a",
                dbgDequeSize,
                dbgGpuEndAgeNs < 0 ? "n/a" : ms(dbgGpuEndAgeNs),
                msSigned(dbgAlignErrNs),
                ms(dbgLeadTimeNs),
                msSigned(dbgGpuFreeNs),
                msSigned(dbgEstFinishRelNs),
                msSigned(dbgSleepTimeNs),
                dbgSleepReason,
                ms(dbgOversleepDeadbandNs),
                dbgRejectedSamples,
                GpuTimeCollector.tickScaleDebug(),
                dbgProjErrValid ? msSigned(dbgProjErrNs) : "n/a",
                projErrStat.isInit() ? msSigned((long) projErrStat.mean()) : "n/a",
                projErrStat.isInit() ? ms((long) projErrStat.sigma()) : "n/a");
    }

    /**
     * GPU 采样持续不可信时打一条 WARN。
     *
     * 为什么是 WARN 而不是 ERROR: 走到这里说明护栏已经生效——样本被丢弃、锚点不被污染、
     * 帧照常渲染, 只是调度退化为纯 CPU 侧推理(延迟优化打折)。这不是故障, 是降级,
     * 用 ERROR 会让用户以为 mod 坏了。但也不能静默: 用户只会觉得"还是有点卡"而无从反馈。
     *
     * 策略(按用户要求改为"立即暴露"): 不再等连续丢满阈值、不再有 30s 冷却 ——
     * 第一个异常样本就立刻打 WARN, 让问题第一时间出现在日志里, 而不是被藏起来。
     * 唯一的节流是"同一条 WARN 每秒最多一条", 防止高帧率下刷屏把日志淹掉
     * (那会反而更难排查), 但绝不减少"是否报警"的判定。
     * 恢复可用时由调用方补一条 INFO, 让日志能自证故障区间。
     */
    private void maybeWarnGpuSampling(GpuTimeCollector col, long age, long gpuSpan) {
        long now = System.nanoTime();
        // 面板状态必须先记 —— 即使下面的日志被节流跳过, F3 也要能反映"此刻异常"
        lastDegradedAtNs = now;
        // 只做 1 秒节流(防刷屏), 不做"丢满 N 个才报"的延迟暴露
        if (degradedWarned && (now - lastDegradedWarnNs) < 1_000_000_000L) {
            return;
        }
        degradedWarned = true;
        lastDegradedWarnNs = now;
        // 文案刻意不归因到"核显": Intel UHD 实测时间戳完全正常, 把锅甩给核显会误导排查方向。
        // 只陈述观测到的事实(哪个判据不成立), 让日志自己能定位, 不做硬件猜测。
        ReflexClient.LOGGER.warn(
                "[Reflex] GPU 时间戳样本被判为不可信, 已忽略(游戏不受影响, 仅延迟对齐降级)"
                        + " | 连续丢弃 {} 个, 累计 {}"
                        + " | 本样本: age={}ms(允许 -250~1000) span={}ms(要求 >0 且 <=250)"
                        + " | 判据不满足项会随本行一并列出, 便于反馈时定位",
                samplesRejectedRun, dbgRejectedSamples,
                String.format(Locale.ROOT, "%.2f", age / 1_000_000.0),
                String.format(Locale.ROOT, "%.2f", gpuSpan / 1_000_000.0));
        // 补充一条 INFO 打全上下文: 单靠 WARN 里的两个数不足以判断是"时钟换算错"还是"查询滞留"
        ReflexClient.LOGGER.info(
                "[Reflex] 采样诊断 | deque={} | estGpu={}ms | lastGpuEndAge={}ms"
                        + " | offsetSource={} clockOffset={}ms"
                        + " | 若本机时间戳可用则 dropped 应保持为 0",
                gpuTimeCollectorDeque.size(),
                getEstimateGpuTime() == null ? "n/a"
                        : String.format(Locale.ROOT, "%.2f", getEstimateGpuTime() / 1_000_000.0),
                lastFrameGpuEndTimeSystem == null ? "n/a"
                        : String.format(Locale.ROOT, "%.2f",
                                (System.nanoTime() - lastFrameGpuEndTimeSystem) / 1_000_000.0),
                GpuTimeCollector.offsetSourceDebug(),
                String.format(Locale.ROOT, "%.3f", GpuTimeCollector.offsetValueNs() / 1_000_000.0));
    }

    /**
     * 帧内等待撞到硬上限时打一条 WARN, 同样带冷却。
     *
     * 这是比"样本被丢弃"更值得注意的信号: 它说明投影出的 GPU 空闲时刻落在未来很远,
     * 而样本本身可能是干净的。实测(Intel UHD / RTX 4080)两者的时间戳都正常,
     * 所以这条更可能是【投影逻辑自己算歪】而不是硬件问题 —— 因此文案里把投影的输入全打出来,
     * 让排查者能直接看出是哪一项把 gpuFree 推远了。
     */
    private void warnAnchorSuspect(long gpuFreeAheadNs, long leadNs) {
        long now = System.nanoTime();
        lastAnchorAtNs = now;   // 面板状态优先于日志节流
        if (anchorWarned && (now - lastAnchorWarnNs) < 1_000_000_000L) {
            return;
        }
        anchorWarned = true;
        lastAnchorWarnNs = now;
        ReflexClient.LOGGER.warn(
                "[Reflex] 锚点可疑: 投影的 GPU 空闲时刻在未来 {}ms(上限 {}ms), 本帧放弃对齐"
                        + " | lead={}ms offsetSource={} clockOffset={}ms deque={} gpuEndAge={}ms"
                        + " | 说明 GPU 时刻→系统时刻的换算已失真, 请把本行反馈给作者",
                String.format(Locale.ROOT, "%.1f", gpuFreeAheadNs / 1_000_000.0),
                String.format(Locale.ROOT, "%.0f", MAX_SLEEP_PER_FRAME_NS / 1_000_000.0),
                String.format(Locale.ROOT, "%.2f", leadNs / 1_000_000.0),
                GpuTimeCollector.offsetSourceDebug(),
                String.format(Locale.ROOT, "%.3f", GpuTimeCollector.offsetValueNs() / 1_000_000.0),
                gpuTimeCollectorDeque.size(),
                lastFrameGpuEndTimeSystem == null ? "n/a"
                        : String.format(Locale.ROOT, "%.2f",
                                (System.nanoTime() - lastFrameGpuEndTimeSystem) / 1_000_000.0));
    }

    private void warnSleepCapped(long sleepTimeNs) {
        long now = System.nanoTime();
        lastCappedAtNs = now;   // 面板状态优先于日志节流
        // 同样只做 1 秒节流(防刷屏), 不在"是否报警"上做任何延迟或抑制
        if (cappedWarned && (now - lastCappedWarnNs) < 1_000_000_000L) {
            return;
        }
        cappedWarned = true;
        lastCappedWarnNs = now;
        ReflexClient.LOGGER.warn(
                "[Reflex] 单帧等待触顶被截断: 需要等 {}ms, 超过 {}ms 上限, 本帧放弃继续等待"
                        + " | 已丢弃样本数={} (=0 说明样本本身干净, 问题在投影)"
                        + " | 投影输入: estGpu={}ms lead={}ms deque={} gpuEndAge={}ms",
                String.format(Locale.ROOT, "%.2f", sleepTimeNs / 1_000_000.0),
                String.format(Locale.ROOT, "%.0f", MAX_SLEEP_PER_FRAME_NS / 1_000_000.0),
                dbgRejectedSamples,
                getEstimateGpuTime() == null ? "n/a"
                        : String.format(Locale.ROOT, "%.2f", getEstimateGpuTime() / 1_000_000.0),
                String.format(Locale.ROOT, "%.2f", dbgLeadTimeNs / 1_000_000.0),
                gpuTimeCollectorDeque.size(),
                lastFrameGpuEndTimeSystem == null ? "n/a"
                        : String.format(Locale.ROOT, "%.2f",
                                (now - lastFrameGpuEndTimeSystem) / 1_000_000.0));
    }

    public void checkCompletedQueries() {
        Iterator<GpuTimeCollector> iterator = gpuTimeCollectorDeque.iterator();
        long nowForSanity = System.nanoTime();
        while (iterator.hasNext()) {
            GpuTimeCollector col = iterator.next();
            if (col.startQueryInserted) {
                col.checkQuery();
                // 当 end 取到就判定该帧在 GPU 上彻底完成，处理并踢出队列
                if (col.endTimeSystem != null) {
                    // 采样健全性: 时间戳"就绪"不等于"可信"。核显 / 共享内存架构下,
                    // 驱动可能回一个换算后远离当前时刻的值(时钟域不同或偏移失真), 此时该帧样本
                    // 会把 lastFrameGpuEndTimeSystem 锚到错误位置, 进而让后续每帧都算出巨大等待。
                    // 只接受"完成时刻落在最近一小段时间内"的样本, 其余丢弃(不更新锚点、不进估计)。
                    long age = nowForSanity - col.endTimeSystem;
                    long gpuSpan = col.startTimeSystem != null
                            ? (col.endTimeSystem - col.startTimeSystem) : 0L;
                    boolean plausible = age >= -MAX_SLEEP_PER_FRAME_NS
                            && age <= MAX_SAMPLE_AGE_NS
                            && gpuSpan > 0L
                            && gpuSpan <= MAX_SLEEP_PER_FRAME_NS;
                    if (plausible) {
                        processCompletedFrame(col);
                        // 从"丢样本"恢复到正常: 补一条 INFO, 让日志能自证故障已结束
                        if (samplesRejectedRun > 0 && degradedWarned) {
                            degradedWarned = false;
                            ReflexClient.LOGGER.info(
                                    "[Reflex] GPU 时间戳恢复正常: 累计丢弃 {} 个样本后重新可用, 调度恢复对齐",
                                    samplesRejectedRun);
                            samplesRejectedRun = 0L;
                        }
                    } else {
                        dbgRejectedSamples++;
                        samplesRejectedRun++;
                        maybeWarnGpuSampling(col, age, gpuSpan);
                    }
                    iterator.remove();
                    collectorPool.returnObject(col);
                }
            } else {
                iterator.remove();
                collectorPool.returnObject(col);
            }
        }

        // Defensive cleanup: 查询迟迟不就绪时丢弃最旧的在途帧, 防队列无限增长。
        // 这条路径原来是完全静默的 —— 但它恰恰是"驱动不回查询结果"的唯一证据, 必须留痕,
        // 否则用户反馈"卡顿"时我们会误以为时间戳完全正常。
        int droppedInFlight = 0;
        while (gpuTimeCollectorDeque.size() > MAX_IN_FLIGHT_FRAMES) {
            GpuTimeCollector old = gpuTimeCollectorDeque.pollFirst();
            if (old != null) {
                collectorPool.returnObject(old);
                droppedInFlight++;
            }
        }
        if (droppedInFlight > 0) {
            samplesRejectedRun += droppedInFlight;
            dbgRejectedSamples += droppedInFlight;
            maybeWarnInFlightOverflow(droppedInFlight);
        }
    }

    /**
     * 在途帧超过上限被强删时的告警(带冷却)。
     * 与采样告警区分: 采样告警是"结果回来了但不可信", 这里是"结果压根没回来",
     * 后者更像驱动/查询池问题(例如查询槽位被复用覆盖)。
     */
    private void maybeWarnInFlightOverflow(int dropped) {
        long now = System.nanoTime();
        lastOverflowAtNs = now;   // 面板状态优先于日志节流
        if (overflowWarned && (now - lastOverflowWarnNs) < 1_000_000_000L) {
            return;
        }
        overflowWarned = true;
        lastOverflowWarnNs = now;
        ReflexClient.LOGGER.warn(
                "[Reflex] GPU 查询结果迟迟未返回, 已丢弃 {} 个在途帧(队列上限 {}), 累计丢弃 {} 个"
                        + " | 说明 GL_QUERY_RESULT 长时间不就绪, 大概率是驱动/查询池问题而非时间戳数值问题"
                        + " | 游戏不受影响, 但这些帧不参与 GPU 耗时估计",
                dropped, MAX_IN_FLIGHT_FRAMES, dbgRejectedSamples);
    }

    // ===== 帧钩子(mixin 调用面) =====
    // 26+   : sleep() → startFrame → afterInputPoll → beforeSimulation → afterSimulation → beforeRenderSubmit → afterRenderSubmit → beforePresent → endFrame
    // pre-26: sleep() → startFrame(自身即 INPUT_SAMPLE) → beforeSimulation → afterSimulation → beforeRenderSubmit → ... → endFrame

    private void rememberSleepForFrame(long frameId, long sleepNs) {
        int idx = (int) (frameId & SLEEP_HISTORY_MASK);
        sleepHistoryFrameIds[idx] = frameId;
        sleepHistoryDurationNs[idx] = sleepNs;
    }

    private long lookupSleepForFrame(long frameId) {
        int idx = (int) (frameId & SLEEP_HISTORY_MASK);
        return (sleepHistoryFrameIds[idx] == frameId) ? sleepHistoryDurationNs[idx] : 0L;
    }

    private void pollNativeTelemetry() {
        NativeFrameTimingReport report = NativeLatencyBridge.pollLatestTimingReport();
        if (report != null) {
            long frameSleepNs = lookupSleepForFrame(report.frameId);
            ReflexMetrics.getInstance().recordNativeTimingReport(report, frameSleepNs);
        }
    }

    public void startFrame(long sleepReturnTime, long sleepNs) {
        currentFrameId++;
        rememberSleepForFrame(currentFrameId, sleepNs);
        dbgRecordedThisFrame = false; // 每帧允许记录一次"首次等待决策"
        GpuTimeCollector collector = collectorPool.borrow();
        collector.frameId = currentFrameId;
        collector.sleepReturnTime = sleepReturnTime;
        // pre-26 的 mixin 在记录 sleepReturnTime 之前已自行 glfwPollEvents(), 故此刻即输入采样点;
        // 26+ 的 pollEvents 在此之后才执行, 由 afterInputPoll() 覆盖成真实值。
        collector.inputSampleTime = sleepReturnTime;
        collector.sleepDurationNs = sleepNs;
        collector.projectedGpuFinishNs = pendingProjectionNs;
        pendingProjectionNs = null;
        collector.alignmentPerformed = pendingAligned || pendingNativeSleep;
        pendingAligned = false;
        pendingNativeSleep = false;
        awaitingCommandSubmit = false;
        gpuTimeCollectorDeque.addLast(collector);
        currentCollector = collector;

        // 按 VK_NV_low_latency2 规范: INPUT_SAMPLE 标记应在采集输入前(即 pollEvents 前)打下
        NativeLatencyBridge.markInputSample(currentFrameId);
    }

    /** INPUT_SAMPLE: 输入事件轮询完成。仅 26+ 有独立注入点。 */
    public void afterInputPoll(long inputSampleTime) {
        if (currentCollector != null) {
            currentCollector.inputSampleTime = inputSampleTime;
        }
    }

    /** SIMULATION_START: 游戏逻辑(tick)开始。该帧不 tick 时不会被调用, 下游按 0 兜底。 */
    public void beforeSimulation() {
        if (currentCollector != null) {
            boolean firstTickThisFrame = (currentCollector.simulationStartTime == 0L);
            if (firstTickThisFrame) {
                currentCollector.simulationStartTime = System.nanoTime();
                NativeLatencyBridge.markSimulationStart(currentCollector.frameId);
            }
        }
    }

    /**
     * SIMULATION_END: 游戏逻辑(tick)返回。
     * tick() 之后到 GameRenderer.render 之前还有纹理/音效/网络/输入累计等收尾,
     * 那段既不算模拟也不算提交, 所以必须单独打点才与 NVIDIA 的标记集对齐。
     */
    public void afterSimulation() {
        if (currentCollector != null) {
            currentCollector.simulationEndTime = System.nanoTime();
            NativeLatencyBridge.markSimulationEnd(currentCollector.frameId);
        }
    }

    public void beforeRenderSubmit() {
        if (currentCollector != null) {
            // 非 tick 帧（高帧率下每 20Hz 才 tick 一次）不会触发 Minecraft#tick()；
            // 为保证原厂 VK_NV_low_latency2 每帧均收到完整的 7 阶段标记序列，此处补齐零长度的
            // SIMULATION_START/END 标记（不修改软件侧 simulationStartTime，避免失真软件时间轴）。
            if (currentCollector.simulationStartTime == 0L) {
                NativeLatencyBridge.markSimulationStart(currentCollector.frameId);
                NativeLatencyBridge.markSimulationEnd(currentCollector.frameId);
            }
            currentCollector.renderSubmitStartTime = System.nanoTime();
            NativeLatencyBridge.markRenderSubmitStart(currentCollector.frameId);
            if (!currentCollector.startQueryInserted) {
                currentCollector.startQueryInsert();
            }
        }
    }

    /**
     * 26.2+ 专用: 在 {@code CommandEncoder#submit()} 之前落入 GPU 结束时间戳，
     * 确保该时间戳随本帧命令缓冲一起通过 {@code vkQueueSubmit2KHR} 提交，而不落到下一帧。
     */
    public void beforeCommandSubmit() {
        if (currentCollector != null) {
            if (!currentCollector.endQueryInserted) {
                currentCollector.endQueryInsert();
            }
            awaitingCommandSubmit = true;
        }
    }

    /**
     * 26.2+ 专用: 在 {@code VulkanCommandEncoder#submit()} 调完 {@code Submission#close()}
     * （或 {@code GlCommandEncoder#submit()} 调完 {@code glFenceSync}）之后、进入 {@code awaitSubmitCompletion}
     * 阻塞等待之前立刻回调，把真实的命令提交完成点落到 {@code RENDERSUBMIT_END}，防止背压阻塞污染 {@code estSub}。
     */
    public void onCommandSubmitted() {
        if (awaitingCommandSubmit) {
            awaitingCommandSubmit = false;
            afterRenderSubmit();
        }
    }

    /** 26.2+ 兜底: 若运行在非 Vulkan/GL 后端导致 {@link #onCommandSubmitted()} 未触发，在 submit 返回处补齐。 */
    public void afterCommandSubmitFallback() {
        if (awaitingCommandSubmit) {
            awaitingCommandSubmit = false;
            afterRenderSubmit();
        }
    }

    public void afterRenderSubmit() {
        if (currentCollector != null && currentCollector.renderSubmitEndTime == 0L) {
            currentCollector.renderSubmitEndTime = System.nanoTime();
            NativeLatencyBridge.markRenderSubmitEnd(currentCollector.frameId);
            if (!currentCollector.endQueryInserted) {
                currentCollector.endQueryInsert();
            }
        }
    }

    public void beforePresent() {
        if (currentCollector != null) {
            currentCollector.presentStartTime = System.nanoTime();
            NativeLatencyBridge.markPresentStart(currentCollector.frameId);
            if (!currentCollector.endQueryInserted) {
                currentCollector.endQueryInsert();
            }
        }
    }

    public void endFrame(long presentEndTime) {
        if (currentCollector != null) {
            currentCollector.presentEndTime = presentEndTime;
            NativeLatencyBridge.markPresentEnd(currentCollector.frameId);
            long pureCpuTime = (currentCollector.renderSubmitEndTime > 0)
                    ? Math.max(0, currentCollector.renderSubmitEndTime - currentCollector.sleepReturnTime)
                    : Math.max(0, presentEndTime - currentCollector.sleepReturnTime);
            updateCpuTime(pureCpuTime);
            currentCollector = null;
        }
        checkCompletedQueries();
        pollNativeTelemetry();
    }

    private void processCompletedFrame(GpuTimeCollector col) {
        long pureCpuDuration = (col.renderSubmitEndTime > 0)
                ? Math.max(0, col.renderSubmitEndTime - col.sleepReturnTime)
                : Math.max(0, col.presentEndTime - col.sleepReturnTime);
        long gpuDuration = Math.max(0, col.endTimeSystem - col.startTimeSystem);

        // 抗离群钳制: 单帧毛刺(着色器编译/驱动卡顿/其他进程抢占)不应把 estGpu 抬走。
        // 数值依据: weightBase=1.5 使最新帧权重高达 0.333, 一个 146ms 毛刺帧曾把 estGpu
        // 从 17.2ms 抬到 60.1ms(+250%)。参照值取【更新前】的估计值, 钳制比例 2x:
        // 真实负载 2 倍跳变一步到位, 更大的跳变 2 帧内跟上; 单帧离群最多带偏 +33%。
        Long gpuRefBefore = getEstimateGpuTime();
        long boundedGpu = gpuDuration;
        if (gpuRefBefore != null && gpuRefBefore > 0L) {
            boundedGpu = Math.max(gpuRefBefore / 2, Math.min(gpuRefBefore * 2, gpuDuration));
        }
        updateGpuTime(boundedGpu);

        // 投影误差观测: 本帧等待时曾预测过"GPU 何时空闲", 现在已有本帧 GPU 实测完成时刻, 直接比对。
        // 新控制律下该投影就是 gpuFree 的锚, 所以这个偏差直接反映"提交结束会落在 GPU 变闲时刻的哪一侧"。
        if (col.projectedGpuFinishNs != null && col.endTimeSystem != null) {
            long projErr = col.endTimeSystem - col.projectedGpuFinishNs;
            projErrStat.update(projErr);
            dbgProjErrNs = projErr;
            dbgProjErrValid = true;
        } else {
            dbgProjErrValid = false;
        }

        // Simulation duration (from pollEvents to start of GameRenderer.render)
        long simDuration = (col.renderSubmitStartTime > 0 && col.renderSubmitStartTime > col.sleepReturnTime)
                ? (col.renderSubmitStartTime - col.sleepReturnTime)
                : 0L;
        updateSimTime(simDuration);

        // Submission duration (GameRenderer.render draw call recording)
        long subDuration = (col.renderSubmitEndTime > 0 && col.renderSubmitStartTime > 0 && col.renderSubmitEndTime > col.renderSubmitStartTime)
                ? (col.renderSubmitEndTime - col.renderSubmitStartTime)
                : Math.max(0, pureCpuDuration - simDuration);
        updateSubmissionTime(subDuration);

        // 对齐误差 = renderSubmitEnd − 上一帧 gpuRenderEnd, 符号原样保留。
        //   = 0 完美对齐; >0 提交晚了(GPU 在等指令); <0 提交早了(指令先入队, 有积压)
        // 用 renderSubmitEnd 是因为控制律控的就是它: wake = gpuFree − lead, 而 lead = estSim + estSub
        // 恰好量到 renderSubmitEnd 为止, 故 renderSubmitEnd = gpuFree + offset。
        // 本帧没做过对齐就不报数: 调度器没参与摆放这一帧, 差值只是游戏自然节拍的结果。
        long alignErrNs = Long.MIN_VALUE;
        if (col.alignmentPerformed && lastFrameGpuEndTimeSystem != null) {
            alignErrNs = col.renderSubmitEndTime - lastFrameGpuEndTimeSystem;
        }
        dbgAlignErrNs = alignErrNs;

        // 帧间空转(Oversleep)观测: GPU 上一帧结束 → 本帧开工 之间白等了多久。
        // 只统计确实因 Reflex 等待引起的部分(min(sleep, idle)), 避免把 CPU 逻辑负载等非休眠原因算进来。
        long gpuIdleGap = (lastFrameGpuEndTimeSystem != null && col.startTimeSystem != null)
                ? Math.max(0L, col.startTimeSystem - lastFrameGpuEndTimeSystem)
                : 0L;
        long oversleepNs = Math.min(col.sleepDurationNs, gpuIdleGap);

        Long estGpu = getEstimateGpuTime();
        long oversleepDeadbandNs = (estGpu != null) ? (long) (FRAC_OVERSLEEP_DEADBAND * estGpu) : 0L;
        dbgOversleepDeadbandNs = oversleepDeadbandNs;

        boolean didSleep = col.sleepDurationNs > 0L;
        boolean isStarved = didSleep && (oversleepNs > oversleepDeadbandNs);

        lastFrameGpuEndTimeSystem = col.endTimeSystem;

        ReflexMetrics.getInstance().recordFrame(
                col,
                pureCpuDuration,
                oversleepNs,
                boundedGpu,
                col.sleepDurationNs,
                alignErrNs,
                isStarved);
    }

    /** 关闭状态下把等待诊断量显式清空, 避免 Internals 显示冻结的旧值(且 reason 仍是 sleep)。 */
    private void markSleepDebugDisabled() {
        dbgRecordedThisFrame = true;
        pendingProjectionNs = null;
        // 早退路径不经过 sleep() 末尾的赋值, 必须在这里显式清零, 否则本帧会继承上一帧的 true
        pendingAligned = false;
        dbgLeadTimeNs = 0L;
        dbgEstFinishRelNs = Long.MIN_VALUE;
        dbgSleepTimeNs = 0L;
        dbgDequeSize = gpuTimeCollectorDeque.size();
        dbgSleepReason = "disabled";
    }

    /**
     * 记录本帧"首次"等待计算的中间量(仅诊断用)。
     * 只记首帧: sleep() 每 1ms 会重算一次, 若不拦, 记到的是循环末尾的剩余量(通常 <1ms),
     * 会让人误以为调度器只等了这么点, 掩盖真正的首次对齐决策。
     *
     * @param now 决策时刻本身, 必须与 estFinishRel 用的是同一次 nanoTime。
     *            早先这里自己再读一次 nanoTime, 于是 dbgGpuFreeNs = now₂ + (gpuFree − now₁)
     *            = gpuFree + (now₂ − now₁), 凭空多出几微秒的假偏移。
     */
    private void recordSleepDebug(long now, long lead, long estFinishRel, long sleepTime, String reason) {
        if (dbgRecordedThisFrame) {
            return;
        }
        dbgRecordedThisFrame = true;
        // 暂存本次投影, 供帧末与 GPU 实测完成时刻比对(投影误差观测, 不参与控制)
        pendingProjectionNs = (estFinishRel == Long.MIN_VALUE) ? null : (now + estFinishRel);
        dbgLeadTimeNs = lead;
        dbgEstFinishRelNs = estFinishRel;
        dbgGpuFreeNs = (estFinishRel == Long.MIN_VALUE) ? Long.MIN_VALUE : (now + estFinishRel);
        dbgSleepTimeNs = sleepTime;
        dbgDequeSize = gpuTimeCollectorDeque.size();
        dbgGpuEndAgeNs = (lastFrameGpuEndTimeSystem != null) ? (now - lastFrameGpuEndTimeSystem) : -1L;
        dbgSleepReason = reason;
    }

    /**
     * 唯一的控制律: renderSubmitEnd 对齐上一帧 gpuRenderEnd。
     *
     * CPU 从醒来到提交结束需要 lead = sim + sub(均为实测 EWMA), 所以
     *   醒来时刻 = GPU 变闲时刻 − lead
     * "GPU 变闲时刻" = 最后一帧的【预期完成时刻】, 记作 gpuFree。锚点是已测的上一帧
     * gpuRenderEnd, 再按 deque 里每个在途帧各加一帧 estGpu 投影出来:
     *   gpuFree = 上一帧已测 GPU 结束 (+ 每个在途帧一个 estGpu)
     * 已开工的在途帧改用它【实测】的开工时刻 + estGpu(事实值优于估计链)。
     * 队列为空时 gpuFree 就等于上一帧的实测完成时刻, 不凭空多算一帧 —— 否则调度器会对着
     * 一台已经空闲的显卡继续等(锁帧场景下 Sleep ≈ Oversleep 即源于此)。
     * 目标每帧用新的实测重新锚定, 相位不累积。
     *
     * 这个对齐在结构上消除了帧内饥饿: 提交结束时整条指令流已就绪,
     * GPU 变闲的瞬间即可拿到完整帧, "追到提交前沿"不可能发生。
     */
    private Long calculateSleepTime() {
        if (!ModConfig.INSTANCE.isReflexEnabled()) {
            dbgSleepReason = "disabled";
            return null;
        }
        Long estGpu = getEstimateGpuTime();
        if (estGpu == null || estimateSimTime == null || estimateSubmissionTime == null) {
            dbgSleepReason = "no-estimate";
            return null;
        }

        long now = System.nanoTime();
        long lead = estimateSimTime + estimateSubmissionTime;
        if (lead >= estGpu) {
            // CPU 自身工作量(sim+sub)已不小于 GPU 单帧工作量: 对齐不可能, 全速运行
            recordSleepDebug(now, lead, Long.MIN_VALUE, 0L, "CPU-bound");
            return null;
        }

        // gpuFree = 最后一帧的【预期 GPU 完成时刻】。起点就是已测的上一帧完成时刻, 不预先加一帧
        // 工作量: 队列为空时上一帧画完显卡就真的闲了, 多加一个 estGpu 会让调度器对着一台已经空闲
        // 的显卡继续等 —— 锁帧场景下 Sleep ≈ Oversleep 就是这么来的。
        Long gpuFree = lastFrameGpuEndTimeSystem;

        // deque 精化: 已开工帧用【实测】开工时刻 + estGpu(事实值优于估计链);
        // 待开工帧(已提交未开工)排在队尾，且物理上不可能早于其 CPU 提交时刻在 GPU 上开工:
        //   earliestStart = max(gpuFree, submitTime)
        // 若不取 max，在正向手动偏置或偶发 GPU 饿死帧之后，该帧的 GPU 空等空档会被漏算，
        // 导致下一帧提早对齐、产生 D / 0 / D / 0 隔帧震荡（AlignErr 均值被折半）。
        for (GpuTimeCollector c : gpuTimeCollectorDeque) {
            if (c.startTimeSystem != null && c.startTimeSystem > 0) {
                gpuFree = c.startTimeSystem + estGpu;
            } else if (gpuFree != null) {
                long earliestStart = gpuFree;
                long submitTime = (c.renderSubmitEndTime > 0L) ? c.renderSubmitEndTime : c.renderSubmitStartTime;
                if (submitTime > earliestStart) {
                    earliestStart = submitTime;
                }
                gpuFree = earliestStart + estGpu;
            }
        }

        if (gpuFree == null) {
            // 一次 GPU 完成时刻都还没测到, 没有锚点。不猜, 本帧不做对齐。
            recordSleepDebug(now, lead, Long.MIN_VALUE, 0L, "no-anchor");
            return null;
        }

        // 锚点健全性: GPU 时间戳经由 clockOffset 换算到系统时钟, 一旦偏移估计失真,
        // gpuFree 可能落在【未来很远】或【过去】。过去由下面的 sleepTime<=0 自然处理;
        // 未来很远则会每帧都算出一个巨大的等待值 —— 这正是核显(改由 CPU 共享/驱动不回时间戳)
        // 上出现整局卡死的成因。超过一个帧量级的投影一律视为不可信, 本帧不对齐。
        long gpuFreeAhead = gpuFree - now;
        if (gpuFreeAhead > MAX_SLEEP_PER_FRAME_NS) {
            recordSleepDebug(now, lead, Long.MIN_VALUE, 0L, "anchor-suspect");
            // 按用户要求: 这种情况必须立刻暴露, 不能只写进 Internals 静默跳过
            warnAnchorSuspect(gpuFreeAhead, lead);
            return null;
        }

        long sleepTime = gpuFree - lead + getManualOffsetNs() - now;

        recordSleepDebug(now, lead, gpuFree - now, sleepTime,
                sleepTime > 50_000L ? "sleep" : "too-short");

        if (sleepTime > 50_000L) { // Only sleep if > 0.05ms
            return sleepTime;
        }
        return null;
    }

    public long sleep() {
        if (!ModConfig.INSTANCE.isReflexEnabled()) {
            checkCompletedQueries();
            // 注意: 此处提前 return, 不会走到 calculateSleepTime, 因此必须在这里把诊断量
            // 显式标成 disabled —— 否则 Internals 会一直显示上一帧的冻结值(且 reason 仍是 sleep),
            // 让人误以为关闭后仍有等待决策。
            markSleepDebugDisabled();
            pendingNativeSleep = false;
            return 0L;
        }

        // 原生厂家抗延迟优先（仅 26.2+ Vulkan 后端且未强制软件模式时生效）:
        // 由驱动执行精确帧首休眠，跳过软件侧 park/自旋对齐循环，避免双重休眠。
        if (NativeLatencyBridge.isNativeSchedulingActive()) {
            checkCompletedQueries();
            long nextFrameId = currentFrameId + 1L;
            long nativeSleepNs = NativeLatencyBridge.sleep(nextFrameId);
            if (nativeSleepNs >= 0L) {
                dbgRecordedThisFrame = true;
                pendingProjectionNs = null;
                pendingAligned = false;
                pendingNativeSleep = true;
                dbgLeadTimeNs = (estimateSimTime != null && estimateSubmissionTime != null)
                        ? (estimateSimTime + estimateSubmissionTime) : 0L;
                dbgEstFinishRelNs = Long.MIN_VALUE;
                dbgGpuFreeNs = Long.MIN_VALUE;
                dbgSleepTimeNs = nativeSleepNs;
                dbgDequeSize = gpuTimeCollectorDeque.size();
                dbgGpuEndAgeNs = (lastFrameGpuEndTimeSystem != null)
                        ? (System.nanoTime() - lastFrameGpuEndTimeSystem) : -1L;
                dbgSleepReason = "native";
                return nativeSleepNs;
            }
        }
        pendingNativeSleep = false;

        long startSleep = System.nanoTime();
        // 硬截止时刻: 无论目标算成多大, 本帧最多等这么久(见 MAX_SLEEP_PER_FRAME_NS 的说明)。
        final long sleepDeadline = startSleep + MAX_SLEEP_PER_FRAME_NS;
        boolean aligned = false;

        // 采用轮询方式，每次睡1ms，因为gpuTimeCollectorDeque随时可能更新
        while (true) {
            // 计算 sleep 前，先更新一遍gpuTimeCollectorDeque
            checkCompletedQueries();

            // 超时保护: 估计链不可信时(核显/时间戳异常)宁可不再睡, 也不能把渲染线程钉死在这里。
            if (System.nanoTime() >= sleepDeadline) {
                dbgSleepReason = "capped";
                warnSleepCapped(MAX_SLEEP_PER_FRAME_NS);
                break;
            }

            Long sleepTime = calculateSleepTime();
            if (sleepTime == null || sleepTime <= 0) {
                break;
            }
            // 目标再大也不越过本帧截止时刻
            long remainingNs = sleepDeadline - System.nanoTime();
            if (sleepTime > remainingNs) {
                // 投影出的等待远超一帧量级: 打一条带冷却的 WARN, 然后本帧到此为止
                warnSleepCapped(sleepTime);
                sleepTime = remainingNs;
            }
            if (sleepTime <= 0) {
                dbgSleepReason = "capped";
                break;
            }
            // 拿到过正目标 = 本帧的提交结束时刻确实是被调度器摆出来的。
            // 之后走自旋还是停车不影响这个判定, 两者都在逼近同一目标。
            aligned = true;

            // 剩余等待时间不大于一个休眠粒度时, 停车必定过冲, 改为精确自旋到目标点
            // (自旋阈值 = 休眠粒度 + 实测停车过冲: 过冲大就多自旋, 保证末段精度)
            long spinThresholdNs = getSpinThresholdNs();
            if (sleepTime <= spinThresholdNs) {
                long targetTime = System.nanoTime() + sleepTime;
                while (System.nanoTime() < targetTime) {
                    //? if gte_1_17 {
                    Thread.onSpinWait();
                    //?} else {
                    /*// Java 8(1.16.5 及更早)没有 onSpinWait: 退化为纯自旋。
                    // 本循环只覆盖最后几百微秒, 不引入额外调度开销反而更准。
                    *///?}
                }
                break;
            }

            // 采用轮询方式，每次睡一个粒度，随后重新 checkCompletedQueries() 并计算
            long parkStart = System.nanoTime();
            LockSupport.parkNanos(PARK_QUANTUM_NS);
            // 实测本次停车过冲(纳秒 EMA), 供上面的自旋阈值自适应
            recordParkElapsedNs(System.nanoTime() - parkStart);
        }

        pendingAligned = aligned;
        return System.nanoTime() - startSleep;
    }
}
