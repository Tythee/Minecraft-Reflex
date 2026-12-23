package io.tythee;

/**
 * 跨平台睡眠原语过冲自适应估计器（纯 Java 8，零 OS/图形依赖，供 {@link ReflexScheduler} 与
 * {@link io.tythee.warp.FrameWarpPacing.AdaptivePacer} 统一共用）。
 *
 * <p>为什么不查询 OS 定时器分辨率 API（如 Windows {@code NtQueryTimerResolution} / Linux {@code clock_getres}）：
 * 各系统接口不统一，且理论分辨率不等于端到端真实唤醒延迟（受 Per-Process 分辨率、Timer Coalescing、
 * JVM park 开销与调度抢占共同影响）。直接闭环实测每次 {@code parkNanos} / 信号量超时等待的真实过冲
 * {@code elapsedNs - budgetNs}，既零平台差异，又能动态响应运行期电源/定时器状态变化。</p>
 *
 * <p>算法要点：</p>
 * <ul>
 *   <li><b>快升慢降非对称 EMA</b>（{@code riseAlpha=0.40, decayAlpha=0.10}）：系统抖动突增时迅速抬高自旋门槛防过冲，
 *       抖动回落后平滑收敛省电；</li>
 *   <li><b>外部提前唤醒免疫</b>：若 {@code elapsedNs < budgetNs - 50us}（如外部 {@code unpark()} 提前唤醒），
 *       不计入 OS 定时器过冲统计，避免人为拉低门槛；</li>
 *   <li><b>单次样本上限 16ms（覆盖 Windows 默认 15.6ms 粗定时器）</b>：移除原先 3ms 的人为上限以兼容粗定时器环境，
 *       同时拦截 200ms 级极端 OS 抢占毛刺把自旋门槛锁死。</li>
 * </ul>
 */
public final class SleepOvershootTracker {
    /** 末段忙等基础安全裕量（200us，覆盖循环体与 System.nanoTime() 读数开销）。 */
    public static final long DEFAULT_BASE_SAFETY_NS = 200_000L;
    /** 最小自旋门槛（250us）。 */
    public static final long DEFAULT_MIN_SPIN_THRESHOLD_NS = 250_000L;
    /** 值得发起一次 park/wait 系统调用的最小剩余睡眠预算（100us）。 */
    public static final long DEFAULT_MIN_SLEEP_BUDGET_NS = 100_000L;
    /** 外部提前唤醒过滤容差（50us）。 */
    public static final long EARLY_WAKE_TOLERANCE_NS = 50_000L;
    /** 单次过冲样本上限（16ms，完整覆盖 Windows 默认 15.6ms 定时器粒度，防止长抢占锁高门槛）。 */
    public static final long DEFAULT_MAX_OVERSHOOT_SAMPLE_NS = 16_000_000L;
    /** 冷启动初始过冲假设（900us，匹配多数现代桌面 OS 的常见 0.5~1ms 定时器粒度）。 */
    public static final double DEFAULT_INITIAL_OVERSHOOT_NS = 900_000.0;

    /** 尾部滑窗容量：覆盖约 1 秒高频节拍（120Hz 下 128 拍 ≈ 1.07s），取第 2 大值（P99.2）抗孤立毛刺同时牢牢罩住周期性 OS 过冲。 */
    public static final int TAIL_WINDOW_SIZE = 128;

    private static final double RISE_ALPHA = 0.75;
    private static final double DECAY_ALPHA = 0.15;

    private final long baseSafetyNs;
    private final long minSpinThresholdNs;
    private final long minSleepBudgetNs;
    private final long maxOvershootSampleNs;
    private final double initialOvershootNs;

    private final long[] overshootRing = new long[TAIL_WINDOW_SIZE];
    private int ringCursor = 0;
    private int ringCount = 0;

    private double overshootNs;
    private boolean measured = false;

    public SleepOvershootTracker() {
        this(DEFAULT_BASE_SAFETY_NS,
                DEFAULT_MIN_SPIN_THRESHOLD_NS,
                DEFAULT_MIN_SLEEP_BUDGET_NS,
                DEFAULT_MAX_OVERSHOOT_SAMPLE_NS,
                DEFAULT_INITIAL_OVERSHOOT_NS);
    }

    public SleepOvershootTracker(
            long baseSafetyNs,
            long minSpinThresholdNs,
            long minSleepBudgetNs,
            long maxOvershootSampleNs,
            double initialOvershootNs) {
        this.baseSafetyNs = Math.max(0L, baseSafetyNs);
        this.minSpinThresholdNs = Math.max(0L, minSpinThresholdNs);
        this.minSleepBudgetNs = Math.max(0L, minSleepBudgetNs);
        this.maxOvershootSampleNs = Math.max(0L, maxOvershootSampleNs);
        this.initialOvershootNs = Math.max(0.0, initialOvershootNs);
        this.overshootNs = this.initialOvershootNs;
    }

    public void reset() {
        java.util.Arrays.fill(this.overshootRing, 0L);
        this.ringCursor = 0;
        this.ringCount = 0;
        this.overshootNs = this.initialOvershootNs;
        this.measured = false;
    }

    /**
     * 记录一次阻塞睡眠原语（{@code LockSupport.parkNanos} 或信号量超时等待）的实测耗时与请求预算。
     * 采用 128 样本滑窗第 2 大值（P99.2，O(N) 零分配单遍扫描）：
     * 过滤孤立单次极端抢占毛刺，同时稳定覆盖 Windows 等平台上每秒 1~2 次的 2ms 级定时器唤醒尾部过冲，
     * 避免常规均值 EMA 在 0.1s 内过快回落导致反复错拍。
     */
    public void recordElapsedNs(long elapsedNs, long budgetNs) {
        if (budgetNs <= 0L || elapsedNs < 0L) {
            return;
        }
        // 外部 unpark / 提前唤醒不代表 OS 定时器过冲，直接忽略
        if (elapsedNs < budgetNs - EARLY_WAKE_TOLERANCE_NS) {
            return;
        }
        long rawOverNs = Math.max(0L, elapsedNs - budgetNs);
        long clampedNs = Math.min(rawOverNs, maxOvershootSampleNs);

        overshootRing[ringCursor] = clampedNs;
        ringCursor = (ringCursor + 1) & (TAIL_WINDOW_SIZE - 1);
        if (ringCount < TAIL_WINDOW_SIZE) {
            ringCount++;
        }

        double tailTarget = (double) computeTailOvershootNs();
        if (!measured) {
            overshootNs = tailTarget;
            measured = true;
        } else if (tailTarget > overshootNs) {
            overshootNs = overshootNs * (1.0 - RISE_ALPHA) + tailTarget * RISE_ALPHA;
        } else {
            overshootNs = overshootNs * (1.0 - DECAY_ALPHA) + tailTarget * DECAY_ALPHA;
        }
    }

    private long computeTailOvershootNs() {
        int n = ringCount;
        if (n <= 0) {
            return 0L;
        }
        long max1 = 0L;
        long max2 = 0L;
        for (int i = 0; i < n; i++) {
            long v = overshootRing[i];
            if (v >= max1) {
                max2 = max1;
                max1 = v;
            } else if (v > max2) {
                max2 = v;
            }
        }
        return (n >= 4) ? max2 : max1;
    }

    public boolean isMeasured() {
        return measured;
    }

    public long getEstimatedOvershootNs() {
        return Math.round(overshootNs);
    }

    /** 返回当前应从阻塞睡眠切换为末段自旋的剩余时间门槛（ns）。 */
    public long getSpinThresholdNs() {
        long raw = baseSafetyNs + Math.round(overshootNs);
        return Math.max(minSpinThresholdNs, raw);
    }

    /**
     * 计算本轮安全的阻塞睡眠预算：
     * 扣除自适应自旋门槛后若不足 {@code minSleepBudgetNs}，返回 {@code 0} 指示直接进入末段自旋；
     * 否则按 {@code maxChunkNs} 切块返回（{@code maxChunkNs == 0} 表示不切块；{@code maxChunkNs < 0}
     * 表示外部切片已耗尽，返回 {@code 0} 防止退化成整帧阻塞长睡）。
     */
    public long computeSleepBudgetNs(long remainNs, long maxChunkNs) {
        if (maxChunkNs < 0L) {
            return 0L;
        }
        long spinThreshold = getSpinThresholdNs();
        long budget = remainNs - spinThreshold;
        if (budget < minSleepBudgetNs) {
            return 0L;
        }
        return (maxChunkNs > 0L) ? Math.min(budget, maxChunkNs) : budget;
    }
}