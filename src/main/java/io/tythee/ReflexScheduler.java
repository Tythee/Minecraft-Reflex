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

    /** 按帧号缓存每帧的真实休眠耗时与世界时钟滞后（供原厂异步延迟报告回填对应帧的 Sleep 与 worldOrigin）。 */
    private static final int SLEEP_HISTORY_MASK = 63;
    private final long[] sleepHistoryFrameIds = new long[SLEEP_HISTORY_MASK + 1];
    private final long[] sleepHistoryDurationNs = new long[SLEEP_HISTORY_MASK + 1];
    private final long[] worldLagHistoryFrameIds = new long[SLEEP_HISTORY_MASK + 1];
    private final long[] worldLagHistoryNs = new long[SLEEP_HISTORY_MASK + 1];
    /** 最近一次主线程 pollEvents() 完成的时刻（System.nanoTime 域），供异步位姿采样锚定视角出厂时刻。 */
    private volatile long lastInputPollNs = 0L;
    private boolean pendingNativeSleep = false;
    /** 26.2+ 标记: 已进入帧末 CommandEncoder#submit()，等待队列实际提交后立即落 RENDERSUBMIT_END（避开 awaitSubmitCompletion 阻塞）。 */
    private boolean awaitingCommandSubmit = false;

    // 上一帧(已测)的 GPU 结束时刻 —— 新控制律的对齐锚点
    private Long lastFrameGpuEndTimeSystem = null;

    /** Minecraft 视频设置中帧率滑块 >= 260 代表无限制 (Options.UNLIMITED_FRAMERATE_CUTOFF)。 */
    public static final int MC_UNLIMITED_FPS = 260;

    private static final double FRAC_OVERSLEEP_DEADBAND = 0.02;  // Oversleep 死区 = 2% estGpu(帧间空转计数用)
    private static final long PARK_QUANTUM_NS = 1_000_000L;      // 无硬件中断唤醒时的最大分片轮询粒度 (1ms)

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

    /** GPU 耗时与系统时钟换算的容差余量（50ms），覆盖 CPU/GPU 校准时钟域的微小抖动。 */
    private static final long GPU_TIMESTAMP_CALIB_SLACK_NS = 50_000_000L;

    /** 物理壁钟保护下的单帧 GPU 耗时硬上限（5s，远超 Windows TDR 与重度着色器编译单帧耗时，拦截损坏时钟域）。 */
    private static final long MAX_PLAUSIBLE_GPU_SPAN_NS = 5_000_000_000L;

    /** 锚点向未来投影的硬上限（2s），拦截失真时钟偏移导致整局卡死，同时放行合法的 300~500ms 重度光影帧。 */
    private static final long MAX_PLAUSIBLE_ANCHOR_AHEAD_NS = 2_000_000_000L;

    /**
     * 基于物理壁钟推导单帧 GPU 耗时的最大可信上限：
     * 一帧从提交起点 {@code submitOriginNs} 到此刻 {@code nowNs} 经过的真实壁钟时长，就是它在 GPU 上可能消耗的物理上界
     * （叠加少量时钟校准容差 {@link #GPU_TIMESTAMP_CALIB_SLACK_NS}，并以 {@link #MAX_PLAUSIBLE_GPU_SPAN_NS} 封顶）。
     * 既放行合法的 300~500ms 重度光影/着色器编译帧，又在高速帧下对伪造大跨度时间戳比固定 250ms 更严格。
     */
    static long computeMaxPlausibleGpuSpanNs(long submitOriginNs, long nowNs) {
        if (submitOriginNs == 0L) {
            return MAX_PLAUSIBLE_GPU_SPAN_NS;
        }
        long wallElapsedNs = nowNs - submitOriginNs;
        if (wallElapsedNs < -GPU_TIMESTAMP_CALIB_SLACK_NS) {
            return 0L;
        }
        long bounded = Math.max(0L, wallElapsedNs) + GPU_TIMESTAMP_CALIB_SLACK_NS;
        return Math.min(MAX_PLAUSIBLE_GPU_SPAN_NS, bounded);
    }

    /**
     * 基于当前估计 GPU 单帧耗时与在途帧深度推导 {@code gpuFree - now} 的可信上界：
     * 常规帧保底 {@link #MAX_SLEEP_PER_FRAME_NS} (250ms)，重度光影帧（如 400ms/帧）随 {@code estGpu * inFlight}
     * 自适应放宽至最高 {@link #MAX_PLAUSIBLE_ANCHOR_AHEAD_NS} (2s)，避免误报 {@code anchor-suspect}。
     */
    static long computeMaxPlausibleAnchorAheadNs(long estGpuNs, int inFlightCount) {
        long safeEstGpu = Math.max(0L, estGpuNs);
        int depth = Math.max(1, inFlightCount);
        long dynamicNs = safeEstGpu * (long) depth + Math.max(GPU_TIMESTAMP_CALIB_SLACK_NS, safeEstGpu >>> 1);
        long floored = Math.max(MAX_SLEEP_PER_FRAME_NS, dynamicNs);
        return Math.min(MAX_PLAUSIBLE_ANCHOR_AHEAD_NS, floored);
    }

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
    // 统一闭环睡眠过冲估计器：快升慢降非对称 EMA 追踪当前 OS 定时器与信号量超时的真实唤醒过冲，
    // 按实测过冲自动收敛末段自旋门槛，取代固定 1ms 基础自旋与写死上限。
    private final SleepOvershootTracker parkOvershootTracker = new SleepOvershootTracker();
    private final SleepOvershootTracker semOvershootTracker = new SleepOvershootTracker(
            SleepOvershootTracker.DEFAULT_BASE_SAFETY_NS,
            SleepOvershootTracker.DEFAULT_MIN_SPIN_THRESHOLD_NS,
            SleepOvershootTracker.DEFAULT_MIN_SLEEP_BUDGET_NS,
            SleepOvershootTracker.DEFAULT_MAX_OVERSHOOT_SAMPLE_NS,
            300_000.0);

    // 帧首锁帧与显示环境状态（由帧起点 Mixin 每帧同步）
    private int lastVanillaFpsLimit = 0;
    private volatile double lastRefreshRateHz = 0.0;
    private boolean lastWindowIconified = false;
    private boolean lastWindowOnPrimaryMonitor = true;
    private boolean lastVanillaVsync = false;
    private boolean hasFrameEnvironment = false;
    private boolean frameFpsCapHandledAtStart = false;
    private long nextFrameCapTargetNs = 0L;
    private long lastFrameCapIntervalNs = 0L;
    private double lastEffectiveFpsCap = 0.0;
    private long lastPresentWaitNs = 0L;
    private boolean dbgUsedSemWait = false;
    private static final long TICK_LATE_THRESHOLD_MIN_NS = 1_000_000L;   // 1.0ms
    private static final long TICK_LATE_THRESHOLD_MAX_NS = 5_000_000L;   // 5.0ms (标准 20Hz 的 10%)
    private static final long TICK_ERR_SANITY_MAX_NS = 10_000_000_000L;  // 10s（排除暂停/断点毛刺）

    private final DeadlinePacer deadlinePacer = DeadlinePacer.forWorldFrame();
    private final AlignmentMonitor gpuQueueAlignMonitor = AlignmentMonitor.continuous("gpu-queue");
    private final AlignmentMonitor tickAlignMonitor = AlignmentMonitor.deadline("tick->20hz", TICK_LATE_THRESHOLD_MAX_NS, false);
    private long pendingTickDueNs = 0L;
    private long pendingTickPeriodNs = 0L;
    private final long[] vblankClockScratch = new long[2];
    private final FrameDeadlinePolicy.ConsumerSignal syncConsumerSignal = new FrameDeadlinePolicy.ConsumerSignal();
    private final FrameDeadlinePolicy.ConsumerSignal nativeDisplaySignal = new FrameDeadlinePolicy.ConsumerSignal();
    private final FrameDeadlinePolicy.ConsumerSignal decoupledDisplayScratch = new FrameDeadlinePolicy.ConsumerSignal();
    private final FrameDeadlinePolicy.ConsumerSignal decoupledConsumerSignal = new FrameDeadlinePolicy.ConsumerSignal();
    private final FrameDeadlinePolicy.DeadlinePlan syncDeadlinePlan = new FrameDeadlinePolicy.DeadlinePlan();
    private final FrameDeadlinePolicy.DeadlinePlan decoupledDeadlinePlan = new FrameDeadlinePolicy.DeadlinePlan();
    private final WaitContext syncWaitCtx = new WaitContext();
    private final WaitContext decoupledWaitCtx = new WaitContext();
    private long pendingTargetVBlankNs = 0L;
    private long pendingTargetVBlankPeriodNs = 0L;

    // 解耦模式下因 tick() 后欠一拍鼠标而短暂让位给下一轮 pollEvents() 的待恢复世界帧状态
    private boolean deferredDecoupledFramePending = false;
    private long deferredDecoupledSleepNs = 0L;
    private long deferredDecoupledTargetVBlankNs = 0L;
    private long deferredDecoupledTargetVBlankPeriodNs = 0L;
    private boolean deferredDecoupledAligned = false;

    private static final int WAIT_READY = 0;
    private static final int WAIT_SLICE_YIELD = 1;
    private static final int WAIT_CAPPED = 2;

    /**
     * 统一等待执行器上下文（同步阻塞与解耦切片复用，零每帧堆分配）。
     */
    private static final class WaitContext {
        long waitAccumNs = 0L;
        long waitOriginNs = 0L;
        long targetPeriodicNs = 0L;
        long periodicPeriodNs = 0L;
        String periodicReason = "vblank";
        boolean pendingAligned = false;
        boolean usedSemWait = false;
        boolean recordedPaceDebug = false;
        long lastSignaledSubmitIndex = 0L;

        void reset() {
            waitAccumNs = 0L;
            waitOriginNs = 0L;
            targetPeriodicNs = 0L;
            periodicPeriodNs = 0L;
            periodicReason = "vblank";
            pendingAligned = false;
            usedSemWait = false;
            recordedPaceDebug = false;
            lastSignaledSubmitIndex = 0L;
        }
    }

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

    /** 返回当前估计的 CPU 录制前置耗时（sim + sub，纳秒）；无估计时返回 null。 */
    public Long getEstimateLeadTimeNs() {
        if (estimateSimTime == null || estimateSubmissionTime == null) {
            return null;
        }
        return Math.max(0L, estimateSimTime + estimateSubmissionTime);
    }

    /** 返回当前估计的模拟阶段（Tick）耗时（纳秒）；无估计时返回 null。 */
    public Long getEstimateSimTimeNs() {
        return estimateSimTime;
    }

    /** 返回当前估计的渲染提交阶段（renderFrame CPU 录制）耗时（纳秒）；无估计时返回 null。 */
    public Long getEstimateSubmissionTimeNs() {
        return estimateSubmissionTime;
    }

    /** 返回最近同步的显示器刷新率（Hz）。 */
    public double getLastRefreshRateHz() {
        return lastRefreshRateHz;
    }

    /** 返回当前游戏窗口是否位于系统主显示器（由 SDL3/GLFW 显式判定；用于安全门控 DWM 主屏 VBlank 时钟）。 */
    public boolean isWindowOnPrimaryMonitor() {
        return lastWindowOnPrimaryMonitor;
    }

    /** 返回当前生效的目标锁帧上限（FPS，0 表示不限帧），供解耦主循环控制世界渲染节拍。 */
    public double getResolvedEffectiveFpsLimit() {
        if (!hasFrameEnvironment) {
            return 0.0;
        }
        return resolveEffectiveFpsLimit(
                lastVanillaFpsLimit,
                lastRefreshRateHz,
                lastWindowIconified,
                ModConfig.INSTANCE.getCustomFpsLimit(),
                ModConfig.INSTANCE.isVrrAutoFpsCap());
    }

    /** 记录一次 {@code LockSupport.parkNanos(PARK_QUANTUM_NS)} 的实测耗时，更新纳秒级过冲 EMA。 */
    void recordParkElapsedNs(long elapsedNs) {
        recordParkOvershootNs(elapsedNs, PARK_QUANTUM_NS);
    }

    /** 记录一次任意预算 {@code LockSupport.parkNanos(budgetNs)} 的实测过冲，供自旋阈值自适应。 */
    void recordParkOvershootNs(long elapsedNs, long budgetNs) {
        parkOvershootTracker.recordElapsedNs(elapsedNs, budgetNs);
    }

    long getSpinThresholdNs() {
        return parkOvershootTracker.getSpinThresholdNs();
    }

    /** 记录一次 Vulkan Timeline Semaphore 超时等待的过冲，用于自适应末段自旋余量。 */
    void recordSemWaitOvershootNs(long elapsedNs, long budgetNs) {
        semOvershootTracker.recordElapsedNs(elapsedNs, budgetNs);
    }

    long getSemSpinThresholdNs() {
        return semOvershootTracker.getSpinThresholdNs();
    }

    /**
     * 返回主线程当前阻塞睡眠原语（Vulkan 信号量等待 / {@code parkNanos}）的自适应实测过冲估计（ns），
     * 供解耦主循环在消费者重投影起跑前自动预留防过冲提前量，取代写死的切片上下限。
     */
    public long getEstimatedSliceOvershootNs() {
        boolean semReady = VulkanSoftwareBridge.isSubmitSemaphoreWaitAvailable() && semOvershootTracker.isMeasured();
        boolean parkReady = parkOvershootTracker.isMeasured();
        if (semReady && parkReady) {
            return Math.max(semOvershootTracker.getEstimatedOvershootNs(), parkOvershootTracker.getEstimatedOvershootNs());
        }
        if (semReady) {
            return semOvershootTracker.getEstimatedOvershootNs();
        }
        return parkOvershootTracker.getEstimatedOvershootNs();
    }

    /**
     * NVIDIA Reflex 实测经验 VRR 低延迟上限公式（统一收口至 {@link FrameDeadlinePolicy#computeVrrSafeFps(double)}）。
     */
    public static double computeVrrSafeFps(double refreshRateHz) {
        return FrameDeadlinePolicy.computeVrrSafeFps(refreshRateHz);
    }

    /**
     * 综合原版帧率上限、1 FPS 步进自定义上限与 VRR 自动安全上限，计算当前帧目标上限（0 表示不限帧）。
     * 窗口最小化时始终尊重原版节能限帧（无原版上限时回退 10 FPS）。
     */
    public static double resolveEffectiveFpsLimit(
            int vanillaFpsLimit,
            double refreshRateHz,
            boolean windowIconified,
            int customFpsLimit,
            boolean vrrAutoFpsCap) {
        int vanillaCap = (vanillaFpsLimit > 0 && vanillaFpsLimit < MC_UNLIMITED_FPS) ? vanillaFpsLimit : 0;
        if (windowIconified) {
            double base = vanillaCap > 0 ? (double) vanillaCap : 10.0;
            return (customFpsLimit > 0) ? Math.min(base, (double) customFpsLimit) : base;
        }
        double cap = (customFpsLimit > 0) ? (double) customFpsLimit : (double) vanillaCap;
        if (vrrAutoFpsCap) {
            double vrrCap = FrameDeadlinePolicy.computeVrrSafeFps(refreshRateHz);
            if (vrrCap > 0.0) {
                cap = (cap > 0.0) ? Math.min(cap, vrrCap) : vrrCap;
            }
        }
        return cap;
    }

    /**
     * 推进下一帧锁帧相位目标：正常命中时从原目标步进保持零累积漂移；
     * 若本帧因 GPU 瓶颈或卡顿明显落后（> 1/4 帧），从实际唤醒时刻重锚，避免负载回落后连续追帧爆发。
     */
    static long advanceFrameCapTarget(long prevTargetNs, long wakeTimeNs, long intervalNs) {
        if (intervalNs <= 0L) {
            return 0L;
        }
        if (prevTargetNs <= 0L) {
            return wakeTimeNs + intervalNs;
        }
        long lagNs = wakeTimeNs - prevTargetNs;
        if (lagNs > (intervalNs >>> 2) || lagNs < -(intervalNs >>> 1)) {
            return wakeTimeNs + intervalNs;
        }
        return prevTargetNs + intervalNs;
    }

    /** 在帧首 sleep() 之前同步本帧原版限帧、显示器刷新率与窗口最小化状态（默认位于主显示器、非 V-Sync）。 */
    public void updateFrameEnvironment(int vanillaFpsLimit, double refreshRateHz, boolean windowIconified) {
        updateFrameEnvironment(vanillaFpsLimit, refreshRateHz, windowIconified, true, false);
    }

    /** 在帧首 sleep() 之前同步本帧原版限帧、显示器刷新率、窗口最小化与是否位于主显示器状态。 */
    public void updateFrameEnvironment(
            int vanillaFpsLimit, double refreshRateHz, boolean windowIconified, boolean windowOnPrimaryMonitor) {
        updateFrameEnvironment(vanillaFpsLimit, refreshRateHz, windowIconified, windowOnPrimaryMonitor, false);
    }

    /** 在帧首 sleep() 之前同步本帧原版限帧、显示器刷新率、窗口最小化、主显示器与原版垂直同步开关状态。 */
    public void updateFrameEnvironment(
            int vanillaFpsLimit,
            double refreshRateHz,
            boolean windowIconified,
            boolean windowOnPrimaryMonitor,
            boolean vanillaVsync) {
        this.lastVanillaFpsLimit = Math.max(0, vanillaFpsLimit);
        this.lastRefreshRateHz = (refreshRateHz > 0.0 && Double.isFinite(refreshRateHz))
                ? refreshRateHz : 0.0;
        this.lastWindowIconified = windowIconified;
        this.lastWindowOnPrimaryMonitor = windowOnPrimaryMonitor;
        this.lastVanillaVsync = vanillaVsync;
        this.hasFrameEnvironment = true;
    }

    /** 返回最近同步的原版垂直同步开关状态（跨 OpenGL / Vulkan / 全版本通用）。 */
    public boolean isVanillaVsyncEnabled() {
        return lastVanillaVsync;
    }

    /** 返回最近一次并行 VBlank 对齐使用的周期（纳秒；未启用时为 0）。 */
    public long getLastVBlankPeriodNs() {
        return deadlinePacer.getLastPeriodNs();
    }

    /** 供原生后端同步驱动侧 FPS 上限时读取已解析的整数上限；环境尚未初始化时返回 -1 由调用方兜底。 */
    public int getResolvedNativeFpsLimit() {
        if (!hasFrameEnvironment) {
            return -1;
        }
        double ownCap = resolveEffectiveFpsLimit(
                lastVanillaFpsLimit,
                lastRefreshRateHz,
                lastWindowIconified,
                ModConfig.INSTANCE.getCustomFpsLimit(),
                false);
        DisplayConsumer.resolveSignal(
                lastRefreshRateHz,
                false,
                ModConfig.INSTANCE.isVrrAutoFpsCap(),
                lastWindowIconified,
                false,
                0L,
                0L,
                nativeDisplaySignal);
        double cap = FrameDeadlinePolicy.combineCapHz(ownCap, nativeDisplaySignal, false);
        if (cap <= 0.0) {
            return 0;
        }
        return Math.max(1, (int) Math.floor(cap + 1e-6));
    }

    private static String getExternalLatencyYieldReason() {
        String srYield = io.tythee.compat.SuperResolutionBridge.getLatencyYieldReason();
        if (srYield != null) {
            return srYield;
        }
        return io.tythee.compat.GgtuBridge.getLatencyYieldReason();
    }

    /** 当前帧是否已由原厂驱动或本调度器在帧首接管锁帧（为 true 时跳过原版帧尾 limitDisplayFPS / Display.sync）。 */
    public boolean shouldSkipVanillaFpsLimiter() {
        return frameFpsCapHandledAtStart && getExternalLatencyYieldReason() == null;
    }

    /** 供 F3 面板展示当前软件帧首锁帧目标（未生效或处于原厂模式时返回 0）。 */
    public double getActiveSoftwareFpsCap() {
        return (frameFpsCapHandledAtStart && !NativeLatencyBridge.isNativeSchedulingActive())
                ? lastEffectiveFpsCap : 0.0;
    }

    /** 当前是否正由并行 VBlank 精准对齐调度器控制固定 V-Sync 帧步调。 */
    public boolean isVBlankPacingActive() {
        return !NativeLatencyBridge.isNativeSchedulingActive() && deadlinePacer.isActiveLastFrame();
    }

    /** 返回连续 GPU 队列对齐探针（只读观测，无错拍语义）。 */
    public AlignmentMonitor getGpuQueueAlignMonitor() {
        return gpuQueueAlignMonitor;
    }

    /** 返回解耦模式下 20Hz Tick 唤醒边界对齐探针（只读观测，记录实际 tick 起点相对理论到点的延迟）。 */
    public AlignmentMonitor getTickAlignMonitor() {
        return tickAlignMonitor;
    }

    /** 记录本轮解耦切片推导出的下一次游戏 Tick 理论触发截止点（纳秒，System.nanoTime 域）与 Tick 周期。 */
    public void armPendingTickDeadline(long tickDueNs, long tickPeriodNs) {
        if (tickDueNs > 0L && tickPeriodNs > 0L) {
            this.pendingTickDueNs = tickDueNs;
            this.pendingTickPeriodNs = tickPeriodNs;
        } else {
            clearPendingTickDeadline();
        }
    }

    /** 清除待观测的解耦 Tick 截止点（同步模式、暂停/冻结或退出解耦时调用）。 */
    public void clearPendingTickDeadline() {
        this.pendingTickDueNs = 0L;
        this.pendingTickPeriodNs = 0L;
    }

    private void recordPendingTickWake(long tickStartNs) {
        long dueNs = this.pendingTickDueNs;
        long periodNs = this.pendingTickPeriodNs;
        if (dueNs <= 0L || periodNs <= 0L) {
            return;
        }
        long errNs = tickStartNs - dueNs;
        if (errNs < -periodNs || errNs > TICK_ERR_SANITY_MAX_NS) {
            clearPendingTickDeadline();
            return;
        }
        long lateThreshNs = Math.min(TICK_LATE_THRESHOLD_MAX_NS, Math.max(TICK_LATE_THRESHOLD_MIN_NS, periodNs / 10L));
        tickAlignMonitor.recordDeadline(errNs, lateThreshNs);
        // 若单轮主循环因阻塞连跑多个追赶 Tick，按 periodNs 递增以准确度量后续追赶 Tick 的延迟
        this.pendingTickDueNs = dueNs + periodNs;
    }

    /** 返回世界侧离散截止点节拍内核。 */
    public DeadlinePacer getDeadlinePacer() {
        return deadlinePacer;
    }

    /** 由 1Hz 诊断日志轮转调用：清空本窗口内的对齐观测统计，保留平滑值与累计错拍计数。 */
    public void resetAlignmentDiagWindows() {
        gpuQueueAlignMonitor.resetWindow();
        deadlinePacer.getMonitor().resetWindow();
        tickAlignMonitor.resetWindow();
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
        String vkSuffix = VulkanSoftwareBridge.getInternalsSuffix();
        String vbSuffix = deadlinePacer.formatInternals();
        String gpuAlignSuffix = gpuQueueAlignMonitor.formatWindow();
        String tickAlignSuffix = tickAlignMonitor.formatWindow();
        String warpSuffix = io.tythee.warp.FrameWarpState.INSTANCE.getInternalsSuffix();
        String srSuffix = io.tythee.compat.SuperResolutionBridge.getInternalsSuffix();
        String ggtuSuffix = io.tythee.compat.GgtuBridge.getInternalsSuffix();
        String latSuffix = ReflexMetrics.getInstance().getLatencyBreakdown().formatInternals();
        StringBuilder extSuffix = new StringBuilder();
        if (vkSuffix != null && !vkSuffix.isEmpty()) {
            extSuffix.append(" | ").append(vkSuffix);
        }
        if (vbSuffix != null && !vbSuffix.isEmpty()) {
            extSuffix.append(" | ").append(vbSuffix);
        }
        if (gpuAlignSuffix != null && !gpuAlignSuffix.isEmpty()) {
            extSuffix.append(" | ").append(gpuAlignSuffix);
        }
        if (tickAlignSuffix != null && !tickAlignSuffix.isEmpty()) {
            extSuffix.append(" | ").append(tickAlignSuffix);
        }
        if (warpSuffix != null && !warpSuffix.isEmpty()) {
            extSuffix.append(" | ").append(warpSuffix);
        }
        if (srSuffix != null && !srSuffix.isEmpty()) {
            extSuffix.append(" | ").append(srSuffix);
        }
        if (ggtuSuffix != null && !ggtuSuffix.isEmpty()) {
            extSuffix.append(" | ").append(ggtuSuffix);
        }
        if (latSuffix != null && !latSuffix.isEmpty()) {
            extSuffix.append(" | ").append(latSuffix);
        }
        String pacingTag = String.format(Locale.ROOT, "pace{cap:%s skipVanilla:%s pw:%sms sem:%s hz:%.1f}",
                lastEffectiveFpsCap > 0.0 ? String.format(Locale.ROOT, "%.1f", lastEffectiveFpsCap) : "off",
                frameFpsCapHandledAtStart ? "y" : "n",
                ms(lastPresentWaitNs),
                dbgUsedSemWait ? "irq" : "poll",
                lastRefreshRateHz);
        return String.format(Locale.ROOT,
                "[Reflex Internals] %s | cfg{%s} | %s%s | res:%s | est={gpu:%s cpu:%s sim:%s sub:%s}ms | deque:%d gpuEndAge:%sms"
                        + " | align{err:%s lead:%s gpuFree:%s}"
                        + " | sleep{estFinishNow:%s -> sleep:%s [%s]}"
                        + " | deadband{os:%s}ms | gpuSample{dropped:%d tickScale:%s} | projErr{%s mean:%s+/-%sms}",
                NativeLatencyBridge.getInternalsTag(),
                ModConfig.INSTANCE.toShortLogString(),
                pacingTag,
                extSuffix.toString(),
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
    private void maybeWarnGpuSampling(
            GpuTimeCollector col, long age, long gpuSpan, long maxAgeNs, long maxSpanNs) {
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
                        + " | 本样本: age={}ms(允许 -250~{}) span={}ms(要求 >0 且 <={} 物理壁钟上限)"
                        + " | 判据不满足项会随本行一并列出, 便于反馈时定位",
                samplesRejectedRun, dbgRejectedSamples,
                String.format(Locale.ROOT, "%.2f", age / 1_000_000.0),
                String.format(Locale.ROOT, "%.0f", maxAgeNs / 1_000_000.0),
                String.format(Locale.ROOT, "%.2f", gpuSpan / 1_000_000.0),
                String.format(Locale.ROOT, "%.1f", maxSpanNs / 1_000_000.0));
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
    private void warnAnchorSuspect(long gpuFreeAheadNs, long maxAheadNs, long leadNs) {
        long now = System.nanoTime();
        lastAnchorAtNs = now;   // 面板状态优先于日志节流
        if (anchorWarned && (now - lastAnchorWarnNs) < 1_000_000_000L) {
            return;
        }
        anchorWarned = true;
        lastAnchorWarnNs = now;
        ReflexClient.LOGGER.warn(
                "[Reflex] 锚点可疑: 投影的 GPU 空闲时刻在未来 {}ms(动态上限 {}ms), 本帧放弃对齐"
                        + " | lead={}ms offsetSource={} clockOffset={}ms deque={} gpuEndAge={}ms"
                        + " | 说明 GPU 时刻→系统时刻的换算已失真, 请把本行反馈给作者",
                String.format(Locale.ROOT, "%.1f", gpuFreeAheadNs / 1_000_000.0),
                String.format(Locale.ROOT, "%.0f", maxAheadNs / 1_000_000.0),
                String.format(Locale.ROOT, "%.2f", leadNs / 1_000_000.0),
                GpuTimeCollector.offsetSourceDebug(),
                String.format(Locale.ROOT, "%.3f", GpuTimeCollector.offsetValueNs() / 1_000_000.0),
                gpuTimeCollectorDeque.size(),
                lastFrameGpuEndTimeSystem == null ? "n/a"
                        : String.format(Locale.ROOT, "%.2f",
                                (System.nanoTime() - lastFrameGpuEndTimeSystem) / 1_000_000.0));
    }

    private void warnSleepCapped(long sleepTimeNs, long maxSleepBudgetNs) {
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
                String.format(Locale.ROOT, "%.0f", maxSleepBudgetNs / 1_000_000.0),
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
        Long estGpuForAge = getEstimateGpuTime();
        long periodicStepNs = deadlinePacer.isActiveLastFrame() ? deadlinePacer.getLastPeriodNs() : 0L;
        long framePeriodRefNs = Math.max(
                Math.max(lastFrameCapIntervalNs, periodicStepNs),
                estGpuForAge != null ? estGpuForAge : 0L);
        long effectiveMaxAgeNs = Math.max(MAX_SAMPLE_AGE_NS, framePeriodRefNs + 500_000_000L);
        while (iterator.hasNext()) {
            GpuTimeCollector col = iterator.next();
            if (col.startQueryInserted) {
                col.checkQuery();
                // 当 end 取到就判定该帧在 GPU 上彻底完成，处理并踢出队列
                if (col.endTimeSystem != null) {
                    // 采样健全性: 时间戳"就绪"不等于"可信"。核显 / 共享内存架构下,
                    // 驱动可能回一个换算后远离当前时刻的值(时钟域不同或偏移失真), 此时该帧样本
                    // 会把 lastFrameGpuEndTimeSystem 锚到错误位置, 进而让后续每帧都算出巨大等待。
                    // GPU 执行跨度上限由真实物理壁钟（now - renderSubmitStartTime + 校准容差）给出，
                    // 既不误杀 300~500ms 的重度光影/着色器编译帧，又能更精准地拦截高速帧上的异常时间戳。
                    long age = nowForSanity - col.endTimeSystem;
                    long gpuSpan = col.startTimeSystem != null
                            ? (col.endTimeSystem - col.startTimeSystem) : 0L;
                    long submitOriginNs = (col.renderSubmitStartTime != 0L)
                            ? col.renderSubmitStartTime
                            : col.sleepReturnTime;
                    long maxPlausibleSpanNs = computeMaxPlausibleGpuSpanNs(submitOriginNs, nowForSanity);
                    boolean plausible = age >= -MAX_SLEEP_PER_FRAME_NS
                            && age <= effectiveMaxAgeNs
                            && gpuSpan > 0L
                            && gpuSpan <= maxPlausibleSpanNs;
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
                        maybeWarnGpuSampling(col, age, gpuSpan, effectiveMaxAgeNs, maxPlausibleSpanNs);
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

    private void rememberWorldLagForFrame(long frameId, long worldLagNs) {
        int idx = (int) (frameId & SLEEP_HISTORY_MASK);
        worldLagHistoryFrameIds[idx] = frameId;
        worldLagHistoryNs[idx] = Math.max(0L, worldLagNs);
    }

    private long lookupWorldLagForFrame(long frameId) {
        int idx = (int) (frameId & SLEEP_HISTORY_MASK);
        return (worldLagHistoryFrameIds[idx] == frameId) ? worldLagHistoryNs[idx] : 0L;
    }

    private void pollNativeTelemetry() {
        NativeFrameTimingReport report = NativeLatencyBridge.pollLatestTimingReport();
        if (report != null) {
            long frameSleepNs = lookupSleepForFrame(report.frameId);
            long worldLagNs = lookupWorldLagForFrame(report.frameId);
            ReflexMetrics.getInstance().recordNativeTimingReport(report, frameSleepNs, worldLagNs);
        }
    }

    public long getLastInputPollNs() {
        return lastInputPollNs;
    }

    public long getCurrentFrameInputSampleTime() {
        GpuTimeCollector col = currentCollector;
        if (col != null && col.inputSampleTime > 0L) {
            return col.inputSampleTime;
        }
        return lastInputPollNs;
    }

    public long getCurrentFrameWorldOriginTime() {
        GpuTimeCollector col = currentCollector;
        if (col != null) {
            if (col.worldOriginTime > 0L) {
                return col.worldOriginTime;
            }
            if (col.inputSampleTime > 0L) {
                return col.inputSampleTime;
            }
            if (col.sleepReturnTime > 0L) {
                return col.sleepReturnTime;
            }
        }
        return lastInputPollNs;
    }

    /** 记录本帧世界物理与实体插值的冻结游戏时钟时刻（DeltaTracker.Timer#lastMs 换算至 System.nanoTime 域）。 */
    public void recordWorldOriginTime(long worldOriginNs) {
        if (currentCollector != null && worldOriginNs > 0L) {
            currentCollector.worldOriginTime = worldOriginNs;
            long inp = (currentCollector.inputSampleTime > 0L)
                    ? currentCollector.inputSampleTime
                    : currentCollector.sleepReturnTime;
            if (inp > 0L) {
                rememberWorldLagForFrame(currentCollector.frameId, Math.max(0L, inp - worldOriginNs));
            }
        }
    }

    /**
     * 同步帧尾重投影（如 DXGI 回退）覆写本帧实际消费的视角与移动成分出厂时刻：
     * <ul>
     *   <li>{@code viewOriginNs}：在 {@code onBeforeBlitToSurface} 现读 SDL 鼠标事件的时刻；</li>
     *   <li>{@code moveAdvanceNs}：6DoF 下严格按 {@code [partialTickAtExtract, 1.0]} 钳制后实际推进的纳秒数
     *       （仅 {@code moveAdvanced == true} 时覆写 {@code moveOriginTime}，3DoF/断连续性/冻结时原样继承 {@code worldOriginTime}）。</li>
     * </ul>
     */
    public void recordSyncWarpProvenance(long viewOriginNs, long moveAdvanceNs, boolean moveAdvanced) {
        if (currentCollector == null) {
            return;
        }
        if (viewOriginNs > 0L) {
            currentCollector.viewOriginTime = viewOriginNs;
        }
        if (moveAdvanced) {
            long baseWorld = (currentCollector.worldOriginTime > 0L)
                    ? currentCollector.worldOriginTime
                    : ((currentCollector.inputSampleTime > 0L)
                            ? currentCollector.inputSampleTime
                            : currentCollector.sleepReturnTime);
            if (baseWorld > 0L) {
                long advanced = baseWorld + Math.max(0L, moveAdvanceNs);
                currentCollector.moveOriginTime = (viewOriginNs > 0L) ? Math.min(viewOriginNs, advanced) : advanced;
            }
        }
    }

    public void startFrame(long sleepReturnTime, long sleepNs) {
        // 若上一帧因外部插帧 Mod（如 GGTU）接管并跳过原版 present() 而未触发 endFrame()，
        // 在开启新帧前用已记录的提交终点补齐其 presentEndTime，避免 F3 时间轴卡在「等待时间戳就绪」。
        if (currentCollector != null) {
            if (currentCollector.presentEndTime == 0L && currentCollector.renderSubmitEndTime > 0L) {
                currentCollector.presentEndTime = currentCollector.renderSubmitEndTime;
                if (currentCollector.presentStartTime == 0L) {
                    currentCollector.presentStartTime = currentCollector.renderSubmitEndTime;
                }
            }
            currentCollector = null;
        }
        long minPrevId = Math.max(currentFrameId, VulkanSoftwareBridge.getLastSwapchainPresentId());
        currentFrameId = minPrevId + 1L;
        VulkanSoftwareBridge.onSoftwareFrameStart(currentFrameId);
        rememberSleepForFrame(currentFrameId, sleepNs);
        rememberWorldLagForFrame(currentFrameId, 0L);
        dbgRecordedThisFrame = false; // 每帧允许记录一次"首次等待决策"
        GpuTimeCollector collector = collectorPool.borrow();
        collector.frameId = currentFrameId;
        collector.sleepReturnTime = sleepReturnTime;
        // pre-26 的 mixin 在记录 sleepReturnTime 之前已自行 glfwPollEvents(), 故此刻即输入采样点;
        // 26+ 的 pollEvents 在此之后才执行, 由 afterInputPoll() 覆盖成真实值。
        collector.inputSampleTime = sleepReturnTime;
        collector.viewOriginTime = sleepReturnTime;
        collector.worldOriginTime = sleepReturnTime;
        // moveOriginTime 默认留 0，表示未独立改写位置成分，归约时自动继承 worldOriginTime；
        // 仅当同步 6DoF 真正推进相机位置时由 recordSyncWarpProvenance 覆写。
        collector.moveOriginTime = 0L;
        if (this.lastInputPollNs <= 0L) {
            this.lastInputPollNs = sleepReturnTime;
        }
        collector.sleepDurationNs = sleepNs;
        collector.projectedGpuFinishNs = pendingProjectionNs;
        pendingProjectionNs = null;
        collector.alignmentPerformed = pendingAligned || pendingNativeSleep;
        pendingAligned = false;
        pendingNativeSleep = false;
        collector.targetVBlankNs = pendingTargetVBlankNs;
        collector.targetVBlankPeriodNs = pendingTargetVBlankPeriodNs;
        pendingTargetVBlankNs = 0L;
        pendingTargetVBlankPeriodNs = 0L;
        awaitingCommandSubmit = false;
        gpuTimeCollectorDeque.addLast(collector);
        currentCollector = collector;

        // 按 VK_NV_low_latency2 规范: INPUT_SAMPLE 标记应在采集输入前(即 pollEvents 前)打下
        NativeLatencyBridge.markInputSample(currentFrameId);
    }

    /** INPUT_SAMPLE: 输入事件轮询完成。仅 26+ 有独立注入点（解耦 tick-only 迭代也会更新 lastInputPollNs）。 */
    public void afterInputPoll(long inputSampleTime) {
        if (inputSampleTime > 0L) {
            this.lastInputPollNs = inputSampleTime;
        }
        if (currentCollector != null) {
            currentCollector.inputSampleTime = inputSampleTime;
            currentCollector.viewOriginTime = inputSampleTime;
            if (currentCollector.worldOriginTime == currentCollector.sleepReturnTime) {
                currentCollector.worldOriginTime = inputSampleTime;
            }
        }
    }

    /** SIMULATION_START: 游戏逻辑(tick)开始。该帧不 tick 时不会被调用, 下游按 0 兜底。 */
    public void beforeSimulation() {
        long nowNs = System.nanoTime();
        recordPendingTickWake(nowNs);
        if (currentCollector != null) {
            boolean firstTickThisFrame = (currentCollector.simulationStartTime == 0L);
            if (firstTickThisFrame) {
                currentCollector.simulationStartTime = nowNs;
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
    /**
     * 26.2+ Vulkan 专用: 在 {@code VulkanCommandEncoder#submit()} 完成 {@code Submission#close()} 后，
     * 记录本帧对应提交的 Timeline Semaphore 目标值（兼容单帧多批提交，始终保留最后一批），并触发 {@link #onCommandSubmitted()}。
     */
    public void onVulkanCommandSubmitted(long submitIndex) {
        if (currentCollector != null && submitIndex > 0L) {
            currentCollector.vulkanSubmitIndex = submitIndex;
        }
        onCommandSubmitted();
    }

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

    /**
     * 26.4 两阶段 Late Warp 在提交世界批（Batch 1）后等待 GPU 完成的阻塞时长。
     * 从本帧 CPU / 提交耗时估计中扣除，防止 GPU 渲染时长污染 {@code estSub} 导致软件调度器误判 CPU-bound。
     */
    public void recordWarpGpuWait(long waitNs) {
        if (currentCollector != null && waitNs > 0L) {
            currentCollector.warpGpuWaitNs += waitNs;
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
            long rawCpuTime = (currentCollector.renderSubmitEndTime > 0)
                    ? Math.max(0, currentCollector.renderSubmitEndTime - currentCollector.sleepReturnTime)
                    : Math.max(0, presentEndTime - currentCollector.sleepReturnTime);
            long pureCpuTime = Math.max(0L, rawCpuTime - currentCollector.warpGpuWaitNs);
            updateCpuTime(pureCpuTime);
            currentCollector = null;
        }
        checkCompletedQueries();
        pollNativeTelemetry();
    }

    private void processCompletedFrame(GpuTimeCollector col) {
        long rawCpuDuration = (col.renderSubmitEndTime > 0)
                ? Math.max(0, col.renderSubmitEndTime - col.sleepReturnTime)
                : Math.max(0, col.presentEndTime - col.sleepReturnTime);
        long pureCpuDuration = Math.max(0L, rawCpuDuration - col.warpGpuWaitNs);
        long gpuDuration = Math.max(0, col.endTimeSystem - col.startTimeSystem);

        // 抗离群钳制: 单帧毛刺(着色器编译/驱动卡顿/其他进程抢占)不应把 estGpu 抬走。
        // 数值依据: weightBase=1.5 使最新帧权重高达 0.333, 一个 146ms 毛刺帧曾把 estGpu
        // 从 17.2ms 抬到 60.1ms(+250%)。参照值取【更新前】的估计值, 钳制比例 2x:
        // 真实负载 2 倍跳变一步到位, 更大的跳变 2 帧内跟上; 单帧离群最多带偏 +33%。
        Long gpuRefBefore = getEstimateGpuTime();
        Long leadRefBefore = (estimateSimTime != null && estimateSubmissionTime != null)
                ? (estimateSimTime + estimateSubmissionTime) : null;
        if (gpuRefBefore != null && leadRefBefore != null) {
            // 仅在上一帧 GPU 早已空闲（无硬件排队）时采集纯提交到 GPU 开工间隙，避免把前帧排队混进本帧间隙均值
            long measuredSubmitGap = -1L;
            if (col.startTimeSystem != null && col.renderSubmitEndTime > 0L
                    && col.startTimeSystem >= col.renderSubmitEndTime
                    && (lastFrameGpuEndTimeSystem == null || col.renderSubmitEndTime >= lastFrameGpuEndTimeSystem)) {
                measuredSubmitGap = col.startTimeSystem - col.renderSubmitEndTime;
            }
            deadlinePacer.recordCompletedFrame(
                    pureCpuDuration,
                    gpuDuration,
                    measuredSubmitGap,
                    col.targetVBlankNs,
                    col.endTimeSystem != null ? col.endTimeSystem : 0L,
                    leadRefBefore,
                    gpuRefBefore);
        }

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

        // Submission duration (GameRenderer.render draw call recording, excluding split-submit Warp GPU wait)
        long subDuration = (col.renderSubmitEndTime > 0 && col.renderSubmitStartTime > 0 && col.renderSubmitEndTime > col.renderSubmitStartTime)
                ? Math.max(0L, (col.renderSubmitEndTime - col.renderSubmitStartTime) - col.warpGpuWaitNs)
                : Math.max(0L, pureCpuDuration - simDuration);
        updateSubmissionTime(subDuration);

        // 对齐误差 = renderSubmitEnd − 上一帧 gpuRenderEnd, 符号原样保留。
        //   = 0 完美对齐; >0 提交晚了(GPU 在等指令); <0 提交早了(指令先入队, 有积压)
        // 用 renderSubmitEnd 是因为控制律控的就是它: wake = gpuFree − lead, 而 lead = estSim + estSub
        // 恰好量到 renderSubmitEnd 为止, 故 renderSubmitEnd = gpuFree + offset。
        // 本帧没做过对齐就不报数: 调度器没参与摆放这一帧, 差值只是游戏自然节拍的结果。
        long alignErrNs = Long.MIN_VALUE;
        if (col.alignmentPerformed && lastFrameGpuEndTimeSystem != null) {
            long effectiveSubmitEnd = (col.warpGpuWaitNs > 0L && col.renderSubmitStartTime > 0L)
                    ? Math.max(col.renderSubmitStartTime, col.renderSubmitEndTime - col.warpGpuWaitNs)
                    : col.renderSubmitEndTime;
            alignErrNs = effectiveSubmitEnd - lastFrameGpuEndTimeSystem;
            // 原厂调度激活时，gpu-queue 对齐样本由 ReflexMetrics.recordNativeTimingReport 从同域驱动时间戳写入，避免双重计数与时钟域混用
            if (!NativeLatencyBridge.isNativeSchedulingActive()) {
                gpuQueueAlignMonitor.recordContinuous(alignErrNs);
            }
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
        if (col.frameId > 0L && col.endTimeSystem != null && col.endTimeSystem > 0L) {
            VulkanSoftwareBridge.onFrameGpuDone(col.frameId, col.endTimeSystem);
        }

        ReflexMetrics.getInstance().recordFrame(
                col,
                pureCpuDuration,
                oversleepNs,
                boundedGpu,
                col.sleepDurationNs,
                alignErrNs,
                isStarved);
    }

    /** 关闭或外部让位状态下把等待诊断量显式清空, 避免 Internals 显示冻结的旧值(且 reason 仍是 sleep)。 */
    private void markSleepDebugInactive(String reason) {
        dbgRecordedThisFrame = true;
        pendingProjectionNs = null;
        // 早退路径不经过 sleep() 末尾的赋值, 必须在这里显式清零, 否则本帧会继承上一帧的 true
        pendingAligned = false;
        dbgLeadTimeNs = 0L;
        dbgEstFinishRelNs = Long.MIN_VALUE;
        dbgSleepTimeNs = 0L;
        dbgDequeSize = gpuTimeCollectorDeque.size();
        dbgSleepReason = reason;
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
            if (!dbgRecordedThisFrame) {
                dbgSleepReason = "no-estimate";
            }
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
                long submitTime;
                if (c.renderSubmitEndTime > 0L) {
                    submitTime = (c.warpGpuWaitNs > 0L && c.renderSubmitStartTime > 0L)
                            ? Math.max(c.renderSubmitStartTime, c.renderSubmitEndTime - c.warpGpuWaitNs)
                            : c.renderSubmitEndTime;
                } else {
                    submitTime = c.renderSubmitStartTime;
                }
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
        // 未来上限随 estGpu 与在途帧深度动态推导（保底 250ms、封顶 2s），既放行 300~500ms 重度光影帧,
        // 又继续拦截损坏时钟偏移导致的整局卡死。
        long gpuFreeAhead = gpuFree - now;
        long maxAnchorAheadNs = computeMaxPlausibleAnchorAheadNs(estGpu, gpuTimeCollectorDeque.size());
        if (gpuFreeAhead > maxAnchorAheadNs) {
            recordSleepDebug(now, lead, Long.MIN_VALUE, 0L, "anchor-suspect");
            // 按用户要求: 这种情况必须立刻暴露, 不能只写进 Internals 静默跳过
            warnAnchorSuspect(gpuFreeAhead, maxAnchorAheadNs, lead);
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

    /** 查找在途队列中最早一个已提交 Vulkan 命令缓冲且尚未在本轮唤醒过的 submitIndex（0 表示无）。 */
    long findEarliestPendingSubmitIndex(long alreadySignaledIndex) {
        for (GpuTimeCollector c : gpuTimeCollectorDeque) {
            if (c.vulkanSubmitIndex > alreadySignaledIndex) {
                return c.vulkanSubmitIndex;
            }
        }
        return 0L;
    }

    private static void spinUntil(long targetTimeNs) {
        while (System.nanoTime() < targetTimeNs) {
            //? if gte_1_17 {
            Thread.onSpinWait();
            //?} else {
            /*// Java 8(1.16.5 及更早)没有 onSpinWait: 退化为纯自旋。
            // 本循环只覆盖最后几百微秒, 不引入额外调度开销反而更准。
            *///?}
        }
    }

    public long sleep() {
        clearPendingTickDeadline();
        deferredDecoupledFramePending = false;
        String extYieldReason = getExternalLatencyYieldReason();
        if (!ModConfig.INSTANCE.isReflexEnabled() || extYieldReason != null) {
            checkCompletedQueries();
            // 注意: 此处提前 return, 不会走到 calculateSleepTime, 因此必须在这里把诊断量
            // 显式标成 disabled / 外部让位原因 —— 否则 Internals 会一直显示上一帧的冻结值(且 reason 仍是 sleep),
            // 让人误以为关闭或让位后仍有等待决策。
            markSleepDebugInactive(ModConfig.INSTANCE.isReflexEnabled() ? extYieldReason : "disabled");
            pendingNativeSleep = false;
            frameFpsCapHandledAtStart = false;
            nextFrameCapTargetNs = 0L;
            lastFrameCapIntervalNs = 0L;
            lastEffectiveFpsCap = 0.0;
            lastPresentWaitNs = 0L;
            dbgUsedSemWait = false;
            pendingTargetVBlankNs = 0L;
            pendingTargetVBlankPeriodNs = 0L;
            deadlinePacer.resetTarget();
            return 0L;
        }

        long nextFrameId = peekNextFrameId();

        // 原生厂家抗延迟优先（仅 26.2+ Vulkan 后端且未强制软件模式时生效）:
        // 由驱动执行精确帧首休眠，跳过软件侧 park/自旋对齐循环，避免双重休眠。
        if (NativeLatencyBridge.isNativeSchedulingActive()) {
            checkCompletedQueries();
            long nativeSleepNs = NativeLatencyBridge.sleep(nextFrameId);
            if (nativeSleepNs >= 0L) {
                dbgRecordedThisFrame = true;
                pendingProjectionNs = null;
                pendingAligned = false;
                pendingNativeSleep = true;
                pendingTargetVBlankNs = 0L;
                pendingTargetVBlankPeriodNs = 0L;
                deadlinePacer.resetTarget();
                frameFpsCapHandledAtStart = NativeLatencyBridge.isNativeFpsCapActive();
                nextFrameCapTargetNs = 0L;
                lastFrameCapIntervalNs = 0L;
                lastEffectiveFpsCap = 0.0;
                lastPresentWaitNs = 0L;
                dbgUsedSemWait = false;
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
        VulkanSoftwareBridge.onSoftwareFrameStart(nextFrameId);

        long startSleep = System.nanoTime();

        // 1) 从显示器消费者模块获取下游物理消费信号（FREE / VRR / FIXED_RATE），
        //    由 FrameDeadlinePolicy 与世界侧自身锁帧上限统一解析（ALIGN_CONSUMER / SELF_CAP / GPU_ONLY）
        double ownCapHz = ModConfig.INSTANCE.isFrameStartFpsCap()
                ? resolveEffectiveFpsLimit(
                        lastVanillaFpsLimit,
                        lastRefreshRateHz,
                        lastWindowIconified,
                        ModConfig.INSTANCE.getCustomFpsLimit(),
                        false)
                : 0.0;

        checkCompletedQueries();

        boolean fixedVsync = VulkanSoftwareBridge.isFixedVsyncActive();
        DisplayConsumer.sample(
                lastRefreshRateHz,
                fixedVsync,
                ModConfig.INSTANCE.isVrrAutoFpsCap(),
                lastWindowIconified,
                lastWindowOnPrimaryMonitor,
                ModConfig.INSTANCE.isVulkanPresentWait(),
                vblankClockScratch,
                syncConsumerSignal);
        Long estGpuInit = getEstimateGpuTime();
        Long estLeadInit = (estimateSimTime != null && estimateSubmissionTime != null)
                ? (estimateSimTime + estimateSubmissionTime) : null;
        // 同步路径直连交换链硬件 FIFO，无相位 FIXED_RATE 交给硬件背压（capUnphasedFixedRate=false）
        FrameDeadlinePolicy.resolve(
                startSleep,
                syncConsumerSignal,
                ownCapHz,
                ModConfig.INSTANCE.isVulkanPresentWait() && !lastWindowIconified,
                false,
                estLeadInit,
                estGpuInit,
                syncDeadlinePlan);

        boolean useConsumerAlign = syncDeadlinePlan.usesConsumerAlignment();

        // 2) Vulkan 固定刷新率 V-Sync 并行队列深度上限 (VK_KHR_present_wait):
        //    绝不串行等待 N-1；消费者对齐接管时用深度 3 兜底（正常 0ms 零阻塞），否则用深度 2 控队列。
        long pwNs = VulkanSoftwareBridge.waitForPresentIfNeeded(
                nextFrameId,
                lastRefreshRateHz,
                lastWindowIconified,
                useConsumerAlign ? 3 : 2);
        long pwEndNs = System.nanoTime();
        lastPresentWaitNs = Math.max(0L, pwNs);

        syncWaitCtx.reset();
        syncWaitCtx.waitOriginNs = startSleep;
        if (useConsumerAlign) {
            checkCompletedQueries();
            Long estGpuAfterPw = getEstimateGpuTime();
            Long estLeadAfterPw = (estimateSimTime != null && estimateSubmissionTime != null)
                    ? (estimateSimTime + estimateSubmissionTime) : null;
            if (estGpuAfterPw != null && estLeadAfterPw != null) {
                long targetVBlankNs = deadlinePacer.selectTarget(
                        pwEndNs, estLeadAfterPw, estGpuAfterPw,
                        syncDeadlinePlan.deadlineAnchorNs,
                        syncDeadlinePlan.baseLatticePeriodNs,
                        syncDeadlinePlan.stepMultiple);
                if (targetVBlankNs > 0L) {
                    syncWaitCtx.targetPeriodicNs = targetVBlankNs;
                    syncWaitCtx.periodicPeriodNs = syncDeadlinePlan.stepPeriodNs;
                    syncWaitCtx.periodicReason = syncDeadlinePlan.debugReason;
                } else {
                    deadlinePacer.resetTarget();
                }
            } else {
                deadlinePacer.resetTarget();
            }
        } else {
            deadlinePacer.resetTarget();
        }

        boolean usingConsumerAlign = (syncWaitCtx.targetPeriodicNs > 0L && syncWaitCtx.periodicPeriodNs > 0L);
        long capIntervalNs = syncDeadlinePlan.capIntervalNs;
        long capTargetNs = configureFrameStartCap(capIntervalNs, syncDeadlinePlan.effectiveFpsCap, usingConsumerAlign);

        long effectiveStepCapNs = usingConsumerAlign ? syncWaitCtx.periodicPeriodNs : capIntervalNs;
        long maxSleepThisFrameNs = computeMaxSleepThisFrameNs(effectiveStepCapNs, getEstimateGpuTime());
        runUnifiedWaitLoop(
                syncWaitCtx,
                startSleep,
                startSleep + maxSleepThisFrameNs,
                Long.MAX_VALUE,
                false,
                capTargetNs,
                0,
                0L);

        long wakeTime = System.nanoTime();
        if (!usingConsumerAlign && capIntervalNs > 0L) {
            nextFrameCapTargetNs = advanceFrameCapTarget(nextFrameCapTargetNs, wakeTime, capIntervalNs);
        }
        if (usingConsumerAlign) {
            deadlinePacer.commitTarget(
                    syncWaitCtx.targetPeriodicNs,
                    syncWaitCtx.periodicPeriodNs,
                    formatWorldAlignLabel(syncWaitCtx.periodicReason));
            pendingTargetVBlankNs = syncWaitCtx.targetPeriodicNs;
            pendingTargetVBlankPeriodNs = syncWaitCtx.periodicPeriodNs;
        } else {
            pendingTargetVBlankNs = 0L;
            pendingTargetVBlankPeriodNs = 0L;
        }
        dbgUsedSemWait = syncWaitCtx.usedSemWait;
        pendingAligned = syncWaitCtx.pendingAligned;
        return wakeTime - startSleep;
    }

    /** 返回当前最新帧 ID（供解耦 1:1 模式向异步接收器透传原生 Reflex/Anti-Lag PresentID）。 */
    public long getCurrentFrameId() {
        return currentFrameId;
    }

    /** 预告下一帧将分配的严格单调帧 ID（与 Swapchain 已提交最大 PresentID 对齐，保证跨模式切换不倒退）。 */
    public long peekNextFrameId() {
        return Math.max(currentFrameId, VulkanSoftwareBridge.getLastSwapchainPresentId()) + 1L;
    }

    /**
     * 解耦 1:1 模式下由原生厂家抗延迟（NV Reflex / AMD Anti-Lag 2）完成帧首休眠后的帧启动提交：
     * 同步诊断状态与原厂限帧标记，并开启本帧采集器与 {@code INPUT_SAMPLE}。
     */
    public void startFrameForNativeDecoupled(long wakeTimeNs, long nativeSleepNs) {
        dbgRecordedThisFrame = true;
        pendingProjectionNs = null;
        pendingAligned = false;
        pendingNativeSleep = true;
        pendingTargetVBlankNs = 0L;
        pendingTargetVBlankPeriodNs = 0L;
        deadlinePacer.resetTarget();
        frameFpsCapHandledAtStart = NativeLatencyBridge.isNativeFpsCapActive();
        nextFrameCapTargetNs = 0L;
        lastFrameCapIntervalNs = 0L;
        lastEffectiveFpsCap = 0.0;
        lastPresentWaitNs = 0L;
        dbgUsedSemWait = false;
        dbgLeadTimeNs = (estimateSimTime != null && estimateSubmissionTime != null)
                ? (estimateSimTime + estimateSubmissionTime) : 0L;
        dbgEstFinishRelNs = Long.MIN_VALUE;
        dbgGpuFreeNs = Long.MIN_VALUE;
        dbgSleepTimeNs = Math.max(0L, nativeSleepNs);
        dbgDequeSize = gpuTimeCollectorDeque.size();
        dbgGpuEndAgeNs = (lastFrameGpuEndTimeSystem != null)
                ? (wakeTimeNs - lastFrameGpuEndTimeSystem) : -1L;
        dbgSleepReason = "native";
        resetDecoupledWaitState();
        startFrame(wakeTimeNs, Math.max(0L, nativeSleepNs));
    }

    /**
     * 解耦异步模式（不经主线程 {@code windowSurface.present()}）结束主线程帧统计：
     * 仅更新 CPU 耗时与轮询已完成查询/遥测；若当前由原生 Reflex/Anti-Lag 驱动（1:1 模式），
     * {@code PRESENT_START / PRESENT_END} 标记改由异步接收器线程在真实 {@code vkQueuePresentKHR} 前后补齐。
     */
    public void endFrameForAsyncWarp(long submitDoneTimeNs, boolean deferNativePresentMarkers) {
        if (currentCollector != null) {
            currentCollector.presentEndTime = submitDoneTimeNs;
            if (!deferNativePresentMarkers) {
                NativeLatencyBridge.markPresentEnd(currentCollector.frameId);
            }
            long rawCpuTime = (currentCollector.renderSubmitEndTime > 0)
                    ? Math.max(0, currentCollector.renderSubmitEndTime - currentCollector.sleepReturnTime)
                    : Math.max(0, submitDoneTimeNs - currentCollector.sleepReturnTime);
            long pureCpuTime = Math.max(0L, rawCpuTime - currentCollector.warpGpuWaitNs);
            updateCpuTime(pureCpuTime);
            currentCollector = null;
        }
        checkCompletedQueries();
        pollNativeTelemetry();
    }

    /** 重置解耦模式跨迭代帧首等待累计态（退出解耦模式、切菜单或重建交换链时调用）。 */
    public void resetDecoupledWaitState() {
        decoupledWaitCtx.reset();
        clearPendingTickDeadline();
        deferredDecoupledFramePending = false;
        deferredDecoupledSleepNs = 0L;
        deferredDecoupledTargetVBlankNs = 0L;
        deferredDecoupledTargetVBlankPeriodNs = 0L;
        deferredDecoupledAligned = false;
    }

    /**
     * 当本轮解耦迭代在 {@code tick()} 结束后、进入 {@code renderFrame()} 前因欠异步重投影一拍鼠标而让位时调用：
     * 安全撤回尚未开始渲染提交的 {@code currentCollector}，保留本帧已算好的目标拍点与休眠统计，
     * 供紧接着下一轮主循环（跑完一次 {@code pollEvents()} 后）通过 {@link #resumeDeferredDecoupledFrame} 零等待恢复。
     */
    public boolean deferCurrentDecoupledFrame() {
        GpuTimeCollector col = currentCollector;
        if (col == null || col.startQueryInserted || col.renderSubmitStartTime > 0L) {
            return false;
        }
        deferredDecoupledFramePending = true;
        deferredDecoupledSleepNs = col.sleepDurationNs;
        deferredDecoupledTargetVBlankNs = col.targetVBlankNs;
        deferredDecoupledTargetVBlankPeriodNs = col.targetVBlankPeriodNs;
        deferredDecoupledAligned = col.alignmentPerformed;
        if (gpuTimeCollectorDeque.peekLast() == col) {
            gpuTimeCollectorDeque.pollLast();
        } else {
            gpuTimeCollectorDeque.remove(col);
        }
        collectorPool.returnObject(col);
        currentCollector = null;
        return true;
    }

    /** 当前是否存在因让位给鼠标轮询而被顺延到本轮立即渲染的解耦世界帧。 */
    public boolean hasDeferredDecoupledFrame() {
        return deferredDecoupledFramePending;
    }

    /** 紧接着让位轮次之后零等待恢复被顺延的解耦世界帧。 */
    public boolean resumeDeferredDecoupledFrame(long wakeTimeNs) {
        if (!deferredDecoupledFramePending) {
            return false;
        }
        long sleepNs = deferredDecoupledSleepNs;
        pendingTargetVBlankNs = deferredDecoupledTargetVBlankNs;
        pendingTargetVBlankPeriodNs = deferredDecoupledTargetVBlankPeriodNs;
        pendingAligned = deferredDecoupledAligned;
        pendingNativeSleep = false;
        deferredDecoupledFramePending = false;
        deferredDecoupledSleepNs = 0L;
        deferredDecoupledTargetVBlankNs = 0L;
        deferredDecoupledTargetVBlankPeriodNs = 0L;
        deferredDecoupledAligned = false;
        startFrame(wakeTimeNs, sleepNs);
        return true;
    }

    public boolean pollDecoupledFrameWake(
            long maxWaitSliceNs,
            int inFlightWorldFrames,
            long earliestInFlightSubmitIdx,
            boolean vsyncActive) {
        return pollDecoupledFrameWake(
                maxWaitSliceNs, inFlightWorldFrames, earliestInFlightSubmitIdx,
                vsyncActive, 0L);
    }

    /**
     * 兼容冷启动/测试便捷入口：基于显示器模块与接收器透传规则生成默认上游消费信号后转入统一解耦入口。
     */
    public boolean pollDecoupledFrameWake(
            long maxWaitSliceNs,
            int inFlightWorldFrames,
            long earliestInFlightSubmitIdx,
            boolean vsyncActive,
            long coldStartPreWarpLeadNs) {
        DisplayConsumer.sample(
                lastRefreshRateHz,
                vsyncActive,
                ModConfig.INSTANCE.isVrrAutoFpsCap(),
                lastWindowIconified,
                lastWindowOnPrimaryMonitor,
                true,
                vblankClockScratch,
                decoupledDisplayScratch);
        io.tythee.warp.FrameWarpPacing.resolveReceiverUpstreamSignal(
                System.nanoTime(),
                ModConfig.INSTANCE.getFrameWarpTargetFps() > 0,
                decoupledDisplayScratch,
                null,
                coldStartPreWarpLeadNs,
                decoupledConsumerSignal);
        return pollDecoupledFrameWake(
                maxWaitSliceNs, inFlightWorldFrames, earliestInFlightSubmitIdx, decoupledConsumerSignal);
    }

    /**
     * 解耦模式（26.3+ Async Frame Warp）的切片式帧首调度入口：
     * 世界渲染完全不知道下游是否开启 VRR、V-Sync 或多倍异步，只接收紧邻下游消费者暴露的三态物理
     * {@link FrameDeadlinePolicy.ConsumerSignal}，复用与同步路径完全一致的
     * {@link FrameDeadlinePolicy#resolve} 与 {@link #runUnifiedWaitLoop}。
     *
     * @param maxWaitSliceNs            本轮允许等待的最大切片
     * @param inFlightWorldFrames       帧信箱中尚未在 GPU 完工的真实世界帧数（>= 2 时硬拦截防 submit 阻塞）
     * @param earliestInFlightSubmitIdx 最早未完工世界帧的 Timeline Semaphore 序号（0 表示无）
     * @param consumerSignal            紧邻下游消费者暴露的物理消费信号（FREE / VRR / FIXED_RATE）
     * @return {@code true} 表示已命中对齐点并调用 {@link #startFrame(long, long)}；{@code false} 表示本轮仅跑输入/Tick
     */
    public boolean pollDecoupledFrameWake(
            long maxWaitSliceNs,
            int inFlightWorldFrames,
            long earliestInFlightSubmitIdx,
            FrameDeadlinePolicy.ConsumerSignal consumerSignal) {
        checkCompletedQueries();

        // 世界侧只保留自身显式锁帧上限；下游若为 VRR 或无相位 FIXED_RATE，由策略层按物理信号自行限速
        double ownCapHz = ModConfig.INSTANCE.isFrameStartFpsCap()
                ? resolveEffectiveFpsLimit(
                        lastVanillaFpsLimit,
                        lastRefreshRateHz,
                        lastWindowIconified,
                        ModConfig.INSTANCE.getCustomFpsLimit(),
                        false)
                : 0.0;

        long sliceStartNs = System.nanoTime();
        boolean hasFreshPhase = !lastWindowIconified
                && consumerSignal != null
                && consumerSignal.isFixedPhaseFreshAt(sliceStartNs);
        if (!hasFreshPhase && decoupledWaitCtx.targetPeriodicNs > 0L) {
            decoupledWaitCtx.targetPeriodicNs = 0L;
            decoupledWaitCtx.periodicPeriodNs = 0L;
            deadlinePacer.resetTarget();
        }

        boolean firstSliceOfFrame = (decoupledWaitCtx.waitOriginNs == 0L);
        if (firstSliceOfFrame) {
            decoupledWaitCtx.waitOriginNs = sliceStartNs;
            decoupledWaitCtx.targetPeriodicNs = 0L;
            decoupledWaitCtx.periodicPeriodNs = 0L;
            Long estGpuInit = getEstimateGpuTime();
            Long estLeadInit = (estimateSimTime != null && estimateSubmissionTime != null)
                    ? (estimateSimTime + estimateSubmissionTime) : null;
            // 解耦世界侧不直连交换链硬件 FIFO，收到无相位 FIXED_RATE 时自行按消费者频率限速防写爆信箱
            FrameDeadlinePolicy.resolve(
                    sliceStartNs,
                    consumerSignal,
                    ownCapHz,
                    !lastWindowIconified,
                    true,
                    estLeadInit,
                    estGpuInit,
                    decoupledDeadlinePlan);
            if (decoupledDeadlinePlan.usesConsumerAlignment() && estGpuInit != null && estLeadInit != null) {
                long deadlineTarget = deadlinePacer.selectTarget(
                        sliceStartNs,
                        estLeadInit,
                        estGpuInit,
                        decoupledDeadlinePlan.deadlineAnchorNs,
                        decoupledDeadlinePlan.baseLatticePeriodNs,
                        decoupledDeadlinePlan.stepMultiple);
                if (deadlineTarget > 0L) {
                    decoupledWaitCtx.targetPeriodicNs = deadlineTarget;
                    decoupledWaitCtx.periodicPeriodNs = decoupledDeadlinePlan.stepPeriodNs;
                    decoupledWaitCtx.periodicReason = decoupledDeadlinePlan.debugReason;
                } else {
                    deadlinePacer.resetTarget();
                }
            } else {
                deadlinePacer.resetTarget();
            }
        }

        boolean usingConsumerAlign = (decoupledWaitCtx.targetPeriodicNs > 0L && decoupledWaitCtx.periodicPeriodNs > 0L);
        double effectiveFps = FrameDeadlinePolicy.combineCapHz(ownCapHz, consumerSignal, true);
        long capIntervalNs = (effectiveFps > 0.0) ? Math.round(1_000_000_000.0 / effectiveFps) : 0L;
        long capTargetNs = configureFrameStartCap(capIntervalNs, effectiveFps, usingConsumerAlign);

        long effectiveStepCapNs = usingConsumerAlign ? decoupledWaitCtx.periodicPeriodNs : capIntervalNs;
        long maxSleepThisFrameNs = computeMaxSleepThisFrameNs(effectiveStepCapNs, getEstimateGpuTime());
        long sliceDeadlineNs = sliceStartNs + Math.max(0L, maxWaitSliceNs);
        long frameDeadlineNs = decoupledWaitCtx.waitOriginNs + maxSleepThisFrameNs;

        int outcome = runUnifiedWaitLoop(
                decoupledWaitCtx,
                sliceStartNs,
                frameDeadlineNs,
                sliceDeadlineNs,
                true,
                capTargetNs,
                inFlightWorldFrames,
                earliestInFlightSubmitIdx);
        if (outcome == WAIT_SLICE_YIELD) {
            return false;
        }
        return commitDecoupledFrameWake(System.nanoTime(), usingConsumerAlign ? 0L : capIntervalNs);
    }

    private long configureFrameStartCap(long capIntervalNs, double effectiveFps, boolean suppressSoftwarePhaseCap) {
        if (suppressSoftwarePhaseCap) {
            lastFrameCapIntervalNs = 0L;
            nextFrameCapTargetNs = 0L;
            boolean hadExplicitCap = capIntervalNs > 0L && effectiveFps > 0.0;
            frameFpsCapHandledAtStart = hadExplicitCap;
            lastEffectiveFpsCap = hadExplicitCap ? effectiveFps : 0.0;
            return 0L;
        }
        if (capIntervalNs > 0L) {
            long capTargetNs;
            if (capIntervalNs != lastFrameCapIntervalNs || nextFrameCapTargetNs == 0L) {
                lastFrameCapIntervalNs = capIntervalNs;
                nextFrameCapTargetNs = 0L;
                capTargetNs = 0L;
            } else {
                capTargetNs = nextFrameCapTargetNs;
            }
            frameFpsCapHandledAtStart = true;
            lastEffectiveFpsCap = effectiveFps;
            return capTargetNs;
        }
        lastFrameCapIntervalNs = 0L;
        nextFrameCapTargetNs = 0L;
        frameFpsCapHandledAtStart = false;
        lastEffectiveFpsCap = 0.0;
        return 0L;
    }

    private static long computeMaxSleepThisFrameNs(long stepIntervalNs, Long estGpuNs) {
        long refNs = Math.max(0L, stepIntervalNs);
        if (estGpuNs != null && estGpuNs > refNs) {
            refNs = estGpuNs;
        }
        return (refNs > 0L)
                ? Math.max(MAX_SLEEP_PER_FRAME_NS, Math.min(1_500_000_000L, refNs + 50_000_000L))
                : MAX_SLEEP_PER_FRAME_NS;
    }

    private long computePeriodicDeadlineWaitNs(long nowNs, long targetDeadlineNs, long periodNs) {
        if (targetDeadlineNs <= 0L || periodNs <= 0L) {
            return 0L;
        }
        Long curGpu = getEstimateGpuTime();
        Long curLead = (estimateSimTime != null && estimateSubmissionTime != null)
                ? (estimateSimTime + estimateSubmissionTime) : null;
        if (curGpu == null || curLead == null) {
            return 0L;
        }
        return deadlinePacer.computeRemainingWaitNs(nowNs, targetDeadlineNs, curLead, curGpu, periodNs);
    }

    private boolean isWakeReadyNow(WaitContext ctx, long capTargetNs) {
        checkCompletedQueries();
        long now = System.nanoTime();
        Long gpuAlign = calculateSleepTime();
        long gpuWait = (gpuAlign != null && gpuAlign > 0L) ? gpuAlign : 0L;
        long fpsWait = (capTargetNs > 0L) ? Math.max(0L, capTargetNs - now) : 0L;
        long periodicWait = computePeriodicDeadlineWaitNs(now, ctx.targetPeriodicNs, ctx.periodicPeriodNs);
        return Math.max(Math.max(gpuWait, fpsWait), periodicWait) <= 50_000L;
    }

    /**
     * 统一等待执行器：供传统同步 {@link #sleep()}（{@code sliced=false}）与解耦 {@link #pollDecoupledFrameWake}
     * （{@code sliced=true}）共用同一套「队列硬门禁 -> GPU/FPS/周期截止点取最大 -> Timeline Semaphore 中断唤醒
     * -> 自适应 park -> 末段精准自旋」状态机，消除双份重复等待逻辑。
     */
    private int runUnifiedWaitLoop(
            WaitContext ctx,
            long sliceStartNs,
            long frameDeadlineNs,
            long sliceDeadlineNs,
            boolean sliced,
            long capTargetNs,
            int inFlightWorldFrames,
            long earliestInFlightSubmitIdx) {
        long maxSleepBudgetNs = Math.max(1L, frameDeadlineNs - ctx.waitOriginNs);

        while (true) {
            checkCompletedQueries();
            long now = System.nanoTime();

            // 解耦队列深度硬门禁：RenderPearl commandPools 深度为 2，绝不在 >=2 帧未完工时进入 renderFrame()
            if (sliced && inFlightWorldFrames >= 2) {
                long remainSlice = sliceDeadlineNs - now;
                if (remainSlice <= 0L) {
                    return WAIT_SLICE_YIELD;
                }
                long sliceSpinCap = io.tythee.warp.FrameWarpPacing.MAX_SLICE_SPIN_NS;
                if (earliestInFlightSubmitIdx > 0L && VulkanSoftwareBridge.isSubmitSemaphoreWaitAvailable()) {
                    long sliceSemSpin = Math.min(getSemSpinThresholdNs(), sliceSpinCap);
                    if (remainSlice <= sliceSemSpin) {
                        long spStart = System.nanoTime();
                        spinUntil(sliceDeadlineNs);
                        ctx.waitAccumNs += Math.max(0L, System.nanoTime() - spStart);
                        return WAIT_SLICE_YIELD;
                    }
                    long waitBudget = remainSlice - sliceSemSpin;
                    if (waitBudget >= SleepOvershootTracker.DEFAULT_MIN_SLEEP_BUDGET_NS) {
                        long wStart = System.nanoTime();
                        int semRes = VulkanSoftwareBridge.waitForSubmitCompletion(earliestInFlightSubmitIdx, waitBudget);
                        long wElapsed = Math.max(0L, System.nanoTime() - wStart);
                        ctx.waitAccumNs += wElapsed;
                        if (semRes == VulkanSoftwareBridge.SEM_WAIT_SIGNALED) {
                            ctx.usedSemWait = true;
                            ctx.lastSignaledSubmitIndex = Math.max(ctx.lastSignaledSubmitIndex, earliestInFlightSubmitIdx);
                            inFlightWorldFrames = Math.max(0, inFlightWorldFrames - 1);
                            continue;
                        } else if (semRes == VulkanSoftwareBridge.SEM_WAIT_TIMEOUT) {
                            ctx.usedSemWait = true;
                            recordSemWaitOvershootNs(wElapsed, waitBudget);
                            continue;
                        }
                    }
                }
                long sliceParkSpin = Math.min(getSpinThresholdNs(), sliceSpinCap);
                if (remainSlice <= sliceParkSpin) {
                    long spStart = System.nanoTime();
                    spinUntil(sliceDeadlineNs);
                    ctx.waitAccumNs += Math.max(0L, System.nanoTime() - spStart);
                    return WAIT_SLICE_YIELD;
                }
                long pBudget = Math.min(remainSlice - sliceParkSpin, PARK_QUANTUM_NS);
                if (pBudget < SleepOvershootTracker.DEFAULT_MIN_SLEEP_BUDGET_NS) {
                    long spStart = System.nanoTime();
                    spinUntil(sliceDeadlineNs);
                    ctx.waitAccumNs += Math.max(0L, System.nanoTime() - spStart);
                    return WAIT_SLICE_YIELD;
                }
                long pStart = System.nanoTime();
                LockSupport.parkNanos(pBudget);
                long pElapsed = Math.max(0L, System.nanoTime() - pStart);
                ctx.waitAccumNs += pElapsed;
                recordParkOvershootNs(pElapsed, pBudget);
                continue;
            }

            Long gpuAlignSleep = calculateSleepTime();
            long gpuWaitNs = (gpuAlignSleep != null && gpuAlignSleep > 0L) ? gpuAlignSleep : 0L;
            long fpsWaitNs = (capTargetNs > 0L) ? Math.max(0L, capTargetNs - now) : 0L;
            long periodicWaitNs = computePeriodicDeadlineWaitNs(now, ctx.targetPeriodicNs, ctx.periodicPeriodNs);
            long sleepTime = Math.max(Math.max(gpuWaitNs, fpsWaitNs), periodicWaitNs);

            if (!ctx.recordedPaceDebug) {
                if (fpsWaitNs > gpuWaitNs && fpsWaitNs >= periodicWaitNs && fpsWaitNs > 50_000L) {
                    ctx.recordedPaceDebug = true;
                    dbgRecordedThisFrame = true;
                    dbgSleepTimeNs = fpsWaitNs;
                    dbgSleepReason = "fps-cap";
                } else if (periodicWaitNs > gpuWaitNs && periodicWaitNs > fpsWaitNs && periodicWaitNs > 50_000L) {
                    ctx.recordedPaceDebug = true;
                    dbgRecordedThisFrame = true;
                    dbgSleepTimeNs = periodicWaitNs;
                    dbgSleepReason = ctx.periodicReason;
                }
            }

            if (sleepTime <= 50_000L) {
                return WAIT_READY;
            }

            // 解耦切片模式下，切片间隙主线程在执行 tick()/pollEvents()，不可用挂钟 (now - waitOriginNs)
            // 把慢 Tick 耗时误算成调度器等待超时，必须按本帧真实累计等待时间 ctx.waitAccumNs 结算预算。
            long elapsedWaitNs = sliced ? ctx.waitAccumNs : Math.max(0L, now - ctx.waitOriginNs);
            long remainingFrameNs = maxSleepBudgetNs - elapsedWaitNs;
            if (remainingFrameNs <= 0L) {
                dbgSleepReason = "capped";
                warnSleepCapped(elapsedWaitNs + sleepTime, maxSleepBudgetNs);
                return WAIT_CAPPED;
            }
            if (sleepTime > remainingFrameNs) {
                warnSleepCapped(elapsedWaitNs + sleepTime, maxSleepBudgetNs);
                sleepTime = remainingFrameNs;
            }

            // 仅当 GPU 对齐本身主导本帧节拍时才标记为“执行过对齐”（避免空闲锁帧/周期截止点空档污染 AlignErr）
            if (gpuWaitNs > 50_000L && gpuWaitNs >= fpsWaitNs && gpuWaitNs >= periodicWaitNs) {
                ctx.pendingAligned = true;
            }

            long remainSlice = sliced ? (sliceDeadlineNs - now) : Long.MAX_VALUE;
            if (sliced && remainSlice <= 0L) {
                return WAIT_SLICE_YIELD;
            }
            long sliceSpinCap = io.tythee.warp.FrameWarpPacing.MAX_SLICE_SPIN_NS;
            long semTarget = (earliestInFlightSubmitIdx > ctx.lastSignaledSubmitIndex)
                    ? earliestInFlightSubmitIdx
                    : findEarliestPendingSubmitIndex(ctx.lastSignaledSubmitIndex);
            boolean canSemWait = semTarget > 0L && VulkanSoftwareBridge.isSubmitSemaphoreWaitAvailable();

            if (canSemWait) {
                long semSpinMarginNs = getSemSpinThresholdNs();
                long sliceSemSpinNs = Math.min(semSpinMarginNs, sliceSpinCap);
                if (sleepTime <= semSpinMarginNs + (sliced ? 100_000L : 0L)) {
                    if (!sliced || sleepTime <= remainSlice) {
                        long spStart = System.nanoTime();
                        spinUntil(now + sleepTime);
                        ctx.waitAccumNs += Math.max(0L, System.nanoTime() - spStart);
                        return WAIT_READY;
                    }
                    if (remainSlice <= sliceSpinCap) {
                        long spStart = System.nanoTime();
                        spinUntil(sliceDeadlineNs);
                        ctx.waitAccumNs += Math.max(0L, System.nanoTime() - spStart);
                        return WAIT_SLICE_YIELD;
                    }
                    if (now - sliceStartNs > 100_000L) {
                        return WAIT_SLICE_YIELD;
                    }
                } else if (sliced && remainSlice <= sliceSemSpinNs) {
                    long spStart = System.nanoTime();
                    spinUntil(sliceDeadlineNs);
                    ctx.waitAccumNs += Math.max(0L, System.nanoTime() - spStart);
                    if (isWakeReadyNow(ctx, capTargetNs)) {
                        return WAIT_READY;
                    }
                    return WAIT_SLICE_YIELD;
                } else {
                    long maxSafeWait = sleepTime - semSpinMarginNs;
                    long maxSafeSliceWait = sliced ? (remainSlice - sliceSemSpinNs) : Long.MAX_VALUE;
                    long waitBudgetNs = sliced ? Math.min(maxSafeSliceWait, maxSafeWait) : maxSafeWait;
                    if (sliced && waitBudgetNs < SleepOvershootTracker.DEFAULT_MIN_SLEEP_BUDGET_NS) {
                        if (remainSlice <= sliceSpinCap) {
                            long spStart = System.nanoTime();
                            spinUntil(sliceDeadlineNs);
                            ctx.waitAccumNs += Math.max(0L, System.nanoTime() - spStart);
                        }
                        if (isWakeReadyNow(ctx, capTargetNs)) {
                            return WAIT_READY;
                        }
                        return WAIT_SLICE_YIELD;
                    }
                    long wStart = System.nanoTime();
                    int semRes = VulkanSoftwareBridge.waitForSubmitCompletion(semTarget, waitBudgetNs);
                    long wElapsed = Math.max(0L, System.nanoTime() - wStart);
                    ctx.waitAccumNs += wElapsed;
                    if (semRes == VulkanSoftwareBridge.SEM_WAIT_SIGNALED) {
                        ctx.usedSemWait = true;
                        ctx.lastSignaledSubmitIndex = Math.max(ctx.lastSignaledSubmitIndex, semTarget);
                        continue;
                    } else if (semRes == VulkanSoftwareBridge.SEM_WAIT_TIMEOUT) {
                        ctx.usedSemWait = true;
                        recordSemWaitOvershootNs(wElapsed, waitBudgetNs);
                        continue;
                    }
                }
            }

            long spinThresholdNs = getSpinThresholdNs();
            long sliceParkSpinNs = Math.min(spinThresholdNs, sliceSpinCap);
            long maxSafePark = sleepTime - spinThresholdNs;
            if (maxSafePark < SleepOvershootTracker.DEFAULT_MIN_SLEEP_BUDGET_NS) {
                if (!sliced || sleepTime <= remainSlice) {
                    long spStart = System.nanoTime();
                    spinUntil(now + sleepTime);
                    ctx.waitAccumNs += Math.max(0L, System.nanoTime() - spStart);
                    return WAIT_READY;
                }
                if (remainSlice <= sliceSpinCap) {
                    long spStart = System.nanoTime();
                    spinUntil(sliceDeadlineNs);
                    ctx.waitAccumNs += Math.max(0L, System.nanoTime() - spStart);
                }
                return WAIT_SLICE_YIELD;
            }
            if (sliced && remainSlice <= sliceParkSpinNs) {
                long spStart = System.nanoTime();
                spinUntil(sliceDeadlineNs);
                ctx.waitAccumNs += Math.max(0L, System.nanoTime() - spStart);
                if (isWakeReadyNow(ctx, capTargetNs)) {
                    return WAIT_READY;
                }
                return WAIT_SLICE_YIELD;
            }

            long sliceParkChunk = sliced ? Math.min(remainSlice - sliceParkSpinNs, PARK_QUANTUM_NS) : PARK_QUANTUM_NS;
            long parkBudget = parkOvershootTracker.computeSleepBudgetNs(sleepTime, sliceParkChunk);
            if (parkBudget <= 0L || (sliced && parkBudget < SleepOvershootTracker.DEFAULT_MIN_SLEEP_BUDGET_NS)) {
                if (sliced && remainSlice <= sliceSpinCap) {
                    long spStart = System.nanoTime();
                    spinUntil(sliceDeadlineNs);
                    ctx.waitAccumNs += Math.max(0L, System.nanoTime() - spStart);
                    if (isWakeReadyNow(ctx, capTargetNs)) {
                        return WAIT_READY;
                    }
                }
                return WAIT_SLICE_YIELD;
            }
            long pStart = System.nanoTime();
            LockSupport.parkNanos(parkBudget);
            long pElapsed = Math.max(0L, System.nanoTime() - pStart);
            ctx.waitAccumNs += pElapsed;
            recordParkOvershootNs(pElapsed, parkBudget);
            continue;
        }
    }

    private boolean commitDecoupledFrameWake(long wakeTime, long capIntervalNs) {
        if (capIntervalNs > 0L) {
            nextFrameCapTargetNs = advanceFrameCapTarget(nextFrameCapTargetNs, wakeTime, capIntervalNs);
        }
        if (decoupledWaitCtx.targetPeriodicNs > 0L && decoupledWaitCtx.periodicPeriodNs > 0L) {
            deadlinePacer.commitTarget(
                    decoupledWaitCtx.targetPeriodicNs,
                    decoupledWaitCtx.periodicPeriodNs,
                    formatWorldAlignLabel(decoupledWaitCtx.periodicReason));
            pendingTargetVBlankNs = decoupledWaitCtx.targetPeriodicNs;
            pendingTargetVBlankPeriodNs = decoupledWaitCtx.periodicPeriodNs;
        } else {
            deadlinePacer.resetTarget();
            pendingTargetVBlankNs = 0L;
            pendingTargetVBlankPeriodNs = 0L;
        }
        lastPresentWaitNs = 0L;
        pendingNativeSleep = false;
        dbgUsedSemWait = decoupledWaitCtx.usedSemWait;
        pendingAligned = decoupledWaitCtx.pendingAligned;
        long totalWaitNs = decoupledWaitCtx.waitAccumNs;
        resetDecoupledWaitState();
        startFrame(wakeTime, totalWaitNs);
        return true;
    }

    private static String formatWorldAlignLabel(String reason) {
        if (reason == null || reason.isEmpty()) {
            return "world->vblank";
        }
        return "world->" + reason;
    }
}
