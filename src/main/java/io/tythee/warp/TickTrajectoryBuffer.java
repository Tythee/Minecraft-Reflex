package io.tythee.warp;

import io.tythee.AlignmentMonitor;

import java.util.Locale;

/**
 * 异步 6DoF 重投影专用的无死区自适应 Tick 轨迹抖动缓冲（纯 Java 8，零原生/MC 依赖，供运行期与无头单测共用）。
 *
 * <p>物理动机：同步渲染中主线程先算完 {@code tick()} 再顺序画帧，不会在 {@code tick()} 运算中途采样位置；
 * 但异步重投影线程以 120~240Hz 独立运转，随时需要在任意时刻获取连续相机坐标——包括 {@code tick()} 正在执行的那几毫秒
 * （轻载 1~3ms、CPU 抖动 10~35ms，或跌破 20 TPS 的 60~80ms）。若采用无缓冲或带 0ms 死区的原版时间轴，
 * 每次跨过 20Hz 边界进入 {@code tick()} 时旧段已顶死 {@code partial=1.0} 而新段尚未产出，必然出现“撞墙停顿 → 瞬移跳变”。</p>
 *
 * <p>核心机制：</p>
 * <ol>
 *   <li><b>无死区自适应下包络 + 尾部抖动缓冲</b>：追踪最近 32 个 Tick 相对下包络的到达抖动上尾部
 *       （瞬时抬升、缓降释放），并始终保留 {@link #BASE_SAFETY_CUSHION_NS} 基础安全垫（无死区），
 *       轻载时仅增加约 1~2ms 移动缓冲即可彻底消除每次 20Hz 边界撞墙；重载抖动时自动抬升至近期尾部覆盖抖动；</li>
 *   <li><b>跌破 20 TPS 速率自适应</b>：通过最近多拍实际到达跨度自动感知有效周期
 *       {@code effPeriodNs >= msptNs}，当单 Tick 持续超过 50ms 时自动放慢播放节拍把已算出的位移匀速铺满整段等待期，
 *       且不发生缓冲延迟无限增长；</li>
 *   <li><b>8 帧不可变轨迹快照 + 消费端平滑追赶播放头</b>：每次 Tick 落地生成只读 {@link Snapshot} 随
 *       {@link FrameMailbox.LiveCameraPose} 无锁发布；接收器线程独占的 {@link Playhead} 以受限变速
 *       （{@code 0.75x ~ 1.25x}）平滑跟踪目标位置，严格钳制在已计算完成的 {@code [minU, maxU]} 区间内，
 *       永不跨 Tick 外推、永不倒退、永不瞬移。</li>
 * </ol>
 */
public final class TickTrajectoryBuffer {
    /** 环形轨迹保留的最大已完成关键帧数（覆盖多 Tick 追赶连跑与重载抖动缓冲）。 */
    public static final int MAX_KEYFRAMES = 8;
    /** 到达抖动上尾部滑窗大小（32 帧 ≈ 1.6 秒 @ 20Hz）。 */
    public static final int JITTER_WINDOW_SIZE = 32;
    /** 无死区基础安全垫（1.0ms）：即使 CPU 极轻载也覆盖 20Hz 唤醒与微抖动，确保随时有可用插值段。 */
    public static final long BASE_SAFETY_CUSHION_NS = 1_000_000L;
    /** 缓冲延迟上限（3 个名义 Tick，防止极端卡死把缓冲锁死在秒级）。 */
    public static final double MAX_BUFFER_TICKS = 3.0;
    /** 认定实际 TPS 显著低于名义速率的门限比例（+7%，避免 20 TPS ±20ms 抖动误触发慢速模式）。 */
    private static final double SLOW_PERIOD_RATIO_THRESHOLD = 1.07;
    /** 单次异常暂停判定阈值（超过 6 个名义 Tick 或 500ms 视为暂停/断点，重锚轨迹而不计入抖动）。 */
    private static final long PAUSE_RESET_MIN_NS = 500_000_000L;
    /** 抖动缓冲释放衰减系数（每 Tick 缓降，~0.4s 半衰期）。 */
    private static final double DELAY_RELEASE_ALPHA = 0.08;
    /** 实际到达跨度滑窗大小（12 拍 = 11 段间隔，完整覆盖原版 10-tick 追赶批 + 批间渲染空档）。 */
    private static final int ARRIVAL_SPAN_WINDOW = 12;

    /** 消费端播放头最小/最大变速倍率（温和吸收缓冲伸缩，杜绝停顿或瞬移）。 */
    public static final double PLAYHEAD_MIN_RATE = 0.75;
    public static final double PLAYHEAD_MAX_RATE = 1.25;
    /** 播放头相位误差比例增益（误差 0.5 Tick 时偏速 12.5%，约 200ms 无感追平）。 */
    private static final double PLAYHEAD_SLEW_GAIN = 0.25;
    /** 超过 4 个 Tick 的极端断层直接重锚。 */
    private static final double PLAYHEAD_SNAP_THRESHOLD_TICKS = 4.0;

    /**
     * 不可变轨迹快照（仅在每次 Tick 完成时创建，约 20Hz；供异步重投影线程完全无锁消费）。
     */
    public static final class Snapshot {
        public final long continuityEpoch;
        public final int count;
        private final long[] seq;
        private final double[] posX;
        private final double[] posY;
        private final double[] posZ;
        private final long[] segStartGameNs;
        private final long[] segEndGameNs;
        /** 参考墙钟时刻 {@code envelopeNs + targetDelayNs}，对应目标游标 {@code refU = maxU - 1}。 */
        public final long refWallNs;
        public final double refU;
        public final double effPeriodNs;
        public final double nominalMsptNs;
        public final long targetDelayNs;
        /** 本快照参考壁钟相对段逻辑游戏时钟起点的总缓冲延迟（{@code refWallNs - segStartGameNs}，不含原版 +1t）。 */
        public final long totalLagNs;
        public final long latestArrivalNs;

        Snapshot(
                long continuityEpoch,
                int count,
                long[] seq,
                double[] posX,
                double[] posY,
                double[] posZ,
                long[] segStartGameNs,
                long[] segEndGameNs,
                long refWallNs,
                double refU,
                double effPeriodNs,
                double nominalMsptNs,
                long targetDelayNs,
                long totalLagNs,
                long latestArrivalNs) {
            this.continuityEpoch = continuityEpoch;
            this.count = count;
            this.seq = seq;
            this.posX = posX;
            this.posY = posY;
            this.posZ = posZ;
            this.segStartGameNs = segStartGameNs;
            this.segEndGameNs = segEndGameNs;
            this.refWallNs = refWallNs;
            this.refU = refU;
            this.effPeriodNs = effPeriodNs;
            this.nominalMsptNs = nominalMsptNs;
            this.targetDelayNs = targetDelayNs;
            this.totalLagNs = Math.max(0L, totalLagNs);
            this.latestArrivalNs = latestArrivalNs;
        }

        /** 返回本快照在无新 Tick 到达时耗尽插值（触达 {@code maxU}）的精确连续壁钟时刻。 */
        public long computeExhaustWallNs() {
            if (!isUsable()) {
                return 0L;
            }
            double remTicks = Math.max(0.0, getMaxU() - refU);
            return refWallNs + Math.round(remTicks * effPeriodNs);
        }

        public double getMinU() {
            return (count > 0) ? (double) seq[0] : 0.0;
        }

        public double getMaxU() {
            return (count > 0) ? (double) seq[count - 1] : 0.0;
        }

        public boolean isUsable() {
            return count >= 2 && effPeriodNs >= 1_000_000.0 && Double.isFinite(effPeriodNs);
        }

        /** 计算在墙钟时刻 {@code evalTimeNs} 下，自适应缓冲期望播放头所处的连续 Tick 游标（未钳制）。 */
        public double computeTargetU(long evalTimeNs) {
            if (!isUsable()) {
                return getMaxU();
            }
            return refU + ((double) (evalTimeNs - refWallNs) / effPeriodNs);
        }

        /**
         * 按连续 Tick 游标 {@code u} 在已有关键帧折线上做严格零外推线性插值，
         * 返回对应的真实游戏逻辑时钟（用于精确核算 {@code moveOriginNs}）。
         */
        public long sampleAtU(double u, double offsetX, double offsetY, double offsetZ, long evalTimeNs, double[] outPos) {
            if (count <= 0) {
                outPos[0] = offsetX;
                outPos[1] = offsetY;
                outPos[2] = offsetZ;
                return evalTimeNs;
            }
            if (count == 1) {
                outPos[0] = posX[0] + offsetX;
                outPos[1] = posY[0] + offsetY;
                outPos[2] = posZ[0] + offsetZ;
                long clk = segEndGameNs[0];
                return (clk > 0L) ? Math.min(evalTimeNs, clk) : evalTimeNs;
            }
            double minU = seq[0];
            double maxU = seq[count - 1];
            double cu = Math.max(minU, Math.min(maxU, u));
            double rel = cu - minU;
            int idx = (int) Math.floor(rel);
            if (idx >= count - 1) {
                idx = count - 2;
            } else if (idx < 0) {
                idx = 0;
            }
            double alpha = Math.max(0.0, Math.min(1.0, cu - (double) seq[idx]));
            int next = idx + 1;
            outPos[0] = posX[idx] + (posX[next] - posX[idx]) * alpha + offsetX;
            outPos[1] = posY[idx] + (posY[next] - posY[idx]) * alpha + offsetY;
            outPos[2] = posZ[idx] + (posZ[next] - posZ[idx]) * alpha + offsetZ;

            long gStart = segStartGameNs[next];
            long gEnd = segEndGameNs[next];
            if (gStart > 0L && gEnd >= gStart) {
                long moveClk = gStart + Math.round((double) (gEnd - gStart) * alpha);
                return Math.min(evalTimeNs, moveClk);
            }
            return evalTimeNs;
        }
    }

    /**
     * 消费端（异步接收器线程独占）平滑连续播放头：零锁、零每帧分配。
     *
     * <p>通过受限变速（{@code 0.75x ~ 1.25x}）平滑贴近快照给出的 {@code targetU}，
     * 保证缓冲抬升或回落期间绝不倒退、绝不瞬移；若遇突发长卡顿触达 {@code maxU}，
     * 严格停在最新已计算位置（零外推）并记录一次 {@code underrun} 供诊断观测。</p>
     */
    public static final class Playhead {
        private boolean initialized = false;
        private long epoch = 0L;
        private long lastEvalNs = 0L;
        private double currentU = 0.0;
        private boolean lastWasUnderrun = false;

        public void reset() {
            initialized = false;
            epoch = 0L;
            lastEvalNs = 0L;
            currentU = 0.0;
            lastWasUnderrun = false;
        }

        public double getCurrentU() {
            return currentU;
        }

        public boolean wasLastUnderrun() {
            return lastWasUnderrun;
        }

        /**
         * 推进播放头并在 {@code snapshot} 上采样连续相机坐标（可叠加刚体归一的 {@code bobOffset}）。
         *
         * @return 精确的移动有效游戏时钟（{@code moveOriginNs}，不晚于 {@code evalTimeNs}）
         */
        public long evaluate(
                Snapshot snapshot,
                long evalTimeNs,
                double offsetX,
                double offsetY,
                double offsetZ,
                double[] outPos) {
            if (snapshot == null || !snapshot.isUsable()) {
                lastWasUnderrun = false;
                return 0L;
            }
            double minU = snapshot.getMinU();
            double maxU = snapshot.getMaxU();
            double targetU = snapshot.computeTargetU(evalTimeNs);

            if (!initialized || epoch != snapshot.continuityEpoch || evalTimeNs < lastEvalNs) {
                initialized = true;
                epoch = snapshot.continuityEpoch;
                lastEvalNs = evalTimeNs;
                currentU = Math.max(minU, Math.min(maxU, targetU));
                lastWasUnderrun = (targetU > maxU + 1e-6);
                return snapshot.sampleAtU(currentU, offsetX, offsetY, offsetZ, evalTimeNs, outPos);
            }

            long dtNs = evalTimeNs - lastEvalNs;
            double nextU = currentU;
            if (dtNs > 0L) {
                double nominalStep = (double) dtNs / snapshot.effPeriodNs;
                double predU = currentU + nominalStep;
                double errU = targetU - predU;
                if (Math.abs(errU) > PLAYHEAD_SNAP_THRESHOLD_TICKS) {
                    nextU = targetU;
                } else {
                    double rate = 1.0 + errU * PLAYHEAD_SLEW_GAIN;
                    if (rate < PLAYHEAD_MIN_RATE) {
                        rate = PLAYHEAD_MIN_RATE;
                    } else if (rate > PLAYHEAD_MAX_RATE) {
                        rate = PLAYHEAD_MAX_RATE;
                    }
                    nextU = currentU + nominalStep * rate;
                }
            }

            boolean hitWall = false;
            if (nextU > maxU) {
                nextU = maxU;
                hitWall = (dtNs > 0L && currentU >= maxU - 1e-6) || (targetU > maxU + 1e-4);
            }
            if (nextU < minU) {
                nextU = minU;
            }
            // 同纪元内严格单调不倒退（仅允许落在 [minU, maxU] 内）
            if (nextU < currentU && currentU <= maxU) {
                nextU = currentU;
            }

            currentU = nextU;
            lastEvalNs = evalTimeNs;
            lastWasUnderrun = hitWall;
            return snapshot.sampleAtU(currentU, offsetX, offsetY, offsetZ, evalTimeNs, outPos);
        }
    }

    // ==================== 生产端状态（仅 MC 主线程读写） ====================
    private long activeEpoch = 0L;
    private long nextSeq = 0L;
    private int keyCount = 0;
    private int keyHead = 0; // 最老元素在环形数组中的下标
    private final long[] ringSeq = new long[MAX_KEYFRAMES];
    private final double[] ringX = new double[MAX_KEYFRAMES];
    private final double[] ringY = new double[MAX_KEYFRAMES];
    private final double[] ringZ = new double[MAX_KEYFRAMES];
    private final long[] ringSegStartGameNs = new long[MAX_KEYFRAMES];
    private final long[] ringSegEndGameNs = new long[MAX_KEYFRAMES];

    private long lastArrivalNs = 0L;
    private long lastSegStartGameNs = 0L;
    private long lastBatchBoundaryGameNs = 0L;
    private double lastNominalMsptNs = 50_000_000.0;
    private double effPeriodNs = 50_000_000.0;
    private long envelopeNs = 0L;
    private double smoothedDelayNs = BASE_SAFETY_CUSHION_NS;

    private final long[] arrivalRing = new long[ARRIVAL_SPAN_WINDOW];
    private int arrivalRingCount = 0;
    private int arrivalRingCursor = 0;

    /** 最近 32 个 Tick 相对当前下包络 {@link #envelopeNs} 的相位偏移（永远保持最小值对齐 0）。 */
    private final long[] phaseRing = new long[JITTER_WINDOW_SIZE];
    private int phaseRingCount = 0;
    private int phaseRingCursor = 0;

    // 纯连续时间观测统计（与重投影/显示帧率彻底解耦）：
    //   - arrivalMonitor: err = arrivalNs - prevExhaustWallNs（<=0 兜住余度，>0 精确无插值时长）
    //   - winDryTotalNs / winDryMaxNs: 本窗口无插值总时长与单次最大断档时长
    //   - winLagSumNs / winLagMaxNs: 本窗口总缓冲延迟（refWallNs - segStartGameNs）均值与峰值
    private final Object statsLock = new Object();
    private final AlignmentMonitor arrivalMonitor = AlignmentMonitor.deadline("tick->tbuf", 0L, false);
    private long winDryTotalNs = 0L;
    private long winDryMaxNs = 0L;
    private long totalDryNs = 0L;
    private int winLagCount = 0;
    private long winLagSumNs = 0L;
    private long winLagMaxNs = 0L;

    private volatile Snapshot latestSnapshot = null;

    /** 仅清空当前轨迹关键帧与快照（传送/切实体/暂停时调用），保留已学得的抖动缓冲基线。 */
    public void invalidateTrajectory() {
        activeEpoch = 0L;
        nextSeq = 0L;
        keyCount = 0;
        keyHead = 0;
        lastArrivalNs = 0L;
        lastSegStartGameNs = 0L;
        lastBatchBoundaryGameNs = 0L;
        arrivalRingCount = 0;
        arrivalRingCursor = 0;
        phaseRingCount = 0;
        phaseRingCursor = 0;
        latestSnapshot = null;
    }

    public void reset() {
        invalidateTrajectory();
        lastNominalMsptNs = 50_000_000.0;
        effPeriodNs = 50_000_000.0;
        envelopeNs = 0L;
        smoothedDelayNs = BASE_SAFETY_CUSHION_NS;
        synchronized (statsLock) {
            arrivalMonitor.resetAll();
            winDryTotalNs = 0L;
            winDryMaxNs = 0L;
            totalDryNs = 0L;
            winLagCount = 0;
            winLagSumNs = 0L;
            winLagMaxNs = 0L;
        }
    }

    public AlignmentMonitor getArrivalMonitor() {
        return arrivalMonitor;
    }

    public long getWindowDryTotalNs() {
        synchronized (statsLock) {
            return winDryTotalNs;
        }
    }

    public long getWindowDryMaxNs() {
        synchronized (statsLock) {
            return winDryMaxNs;
        }
    }

    public long getTotalDryNs() {
        synchronized (statsLock) {
            return totalDryNs;
        }
    }

    public long getWindowMeanLagNs() {
        synchronized (statsLock) {
            return (winLagCount > 0) ? Math.round((double) winLagSumNs / (double) winLagCount) : 0L;
        }
    }

    public long getWindowMaxLagNs() {
        synchronized (statsLock) {
            return (winLagCount > 0) ? winLagMaxNs : 0L;
        }
    }

    public Snapshot getLatestSnapshot() {
        return latestSnapshot;
    }

    public long getTargetDelayNs() {
        return Math.round(smoothedDelayNs);
    }

    public double getEffectivePeriodNs() {
        return effPeriodNs;
    }

    /**
     * 在主线程刚完成一次 {@code Minecraft#tick()} 时记录本次离散步进 {@code p0 -> p1} 并发布新的不可变轨迹快照。
     *
     * @param p0X                 本次 Tick 起点相机 X（{@code xo}）
     * @param p0Y                 本次 Tick 起点相机 Y（{@code yo + eyeOld}）
     * @param p0Z                 本次 Tick 起点相机 Z（{@code zo}）
     * @param p1X                 本次 Tick 终点相机 X（{@code x}）
     * @param p1Y                 本次 Tick 终点相机 Y（{@code y + eyeCur}）
     * @param p1Z                 本次 Tick 终点相机 Z（{@code z}）
     * @param tickStartNs         本次 {@code tick()} 实际开始的墙钟时刻（{@code System.nanoTime()}，可为 {@code <= 0}）
     * @param arrivalNs           本次 {@code tick()} 实际完工的墙钟时刻（{@code System.nanoTime()}）
     * @param batchBoundaryGameNs 当前 {@code DeltaTracker.Timer} 对应的整 Tick 逻辑边界时刻（可为 {@code <= 0}，自动回退）
     * @param msptNs              当前名义单 Tick 周期（纳秒，标准 20Hz 为 50ms）
     * @param continuityEpoch     当前相机连续性纪元（传送/切世界/切附身实体时递增）
     */
    public Snapshot recordCompletedTick(
            double p0X, double p0Y, double p0Z,
            double p1X, double p1Y, double p1Z,
            long tickStartNs,
            long arrivalNs,
            long batchBoundaryGameNs,
            double msptNs,
            long continuityEpoch) {
        if (!Double.isFinite(p0X) || !Double.isFinite(p0Y) || !Double.isFinite(p0Z)
                || !Double.isFinite(p1X) || !Double.isFinite(p1Y) || !Double.isFinite(p1Z)
                || !Double.isFinite(msptNs) || msptNs < 1_000_000.0 || arrivalNs <= 0L) {
            return latestSnapshot;
        }

        long nominalPeriodLong = Math.max(1_000_000L, Math.round(msptNs));
        long pauseResetThresh = Math.max(PAUSE_RESET_MIN_NS, nominalPeriodLong * 6L);
        boolean rateChanged = (keyCount > 0 && Math.abs(msptNs - lastNominalMsptNs) > lastNominalMsptNs * 0.15);
        boolean pausedGap = (lastArrivalNs > 0L && (arrivalNs - lastArrivalNs > pauseResetThresh || arrivalNs < lastArrivalNs));
        boolean epochChanged = (keyCount == 0 || continuityEpoch != activeEpoch);

        if (epochChanged || rateChanged || pausedGap) {
            resetForNewEpoch(continuityEpoch, msptNs, tickStartNs, arrivalNs, batchBoundaryGameNs,
                    p0X, p0Y, p0Z, p1X, p1Y, p1Z);
            return latestSnapshot;
        }

        // 0) 纯连续时间结算：对比本次 Tick 实际到达时刻与上一快照耗尽插值的精确壁钟时刻，
        //    err <= 0 代表在播干前稳稳兜住（余度 |err|），err > 0 代表本段新增的真实无插值断档时长
        //    （若上一快照到达时已处于滞后区，dry 起点取 max(prevExhaustNs, prevArrival)，避免跨追赶拍重复累加）
        Snapshot prevSnap = this.latestSnapshot;
        if (prevSnap != null && prevSnap.isUsable()) {
            long prevExhaustNs = prevSnap.computeExhaustWallNs();
            if (prevExhaustNs > 0L) {
                long arrivalErrNs = arrivalNs - prevExhaustNs;
                long dryNs = (arrivalErrNs > 0L)
                        ? Math.max(0L, arrivalNs - Math.max(prevExhaustNs, prevSnap.latestArrivalNs))
                        : 0L;
                long reportedErrNs = (arrivalErrNs > 0L) ? dryNs : arrivalErrNs;
                synchronized (statsLock) {
                    arrivalMonitor.recordDeadline(reportedErrNs);
                    if (dryNs > 0L) {
                        winDryTotalNs += dryNs;
                        totalDryNs += dryNs;
                        if (dryNs > winDryMaxNs) {
                            winDryMaxNs = dryNs;
                        }
                    }
                }
            }
        }

        // 1) 更新到达跨度滑窗：
        //    - 用剔除单次最大间隔后的均值判定 slowMode（防止单次 GC/截屏顿卡误判为跌破 20 TPS）；
        //    - 一旦确认进入 slowMode，effPeriodNs 采用未剔除的真实平均周期（完整涵盖批间 renderFrame 空档，
        //      避免低估周期导致下包络持续阶梯漂移）。
        long prevArrivalNs = lastArrivalNs;
        boolean sameBatchBoundary = isSameBatchBoundary(batchBoundaryGameNs, lastBatchBoundaryGameNs, nominalPeriodLong);
        boolean isRapidCatchUp = (sameBatchBoundary
                && prevArrivalNs > 0L
                && (arrivalNs - prevArrivalNs) < (nominalPeriodLong / 2L));
        lastArrivalNs = arrivalNs;
        recordArrivalTimestamp(arrivalNs);
        double trimmedIntervalNs = computeAverageArrivalIntervalNs(msptNs, true);
        boolean slowMode = (trimmedIntervalNs > msptNs * SLOW_PERIOD_RATIO_THRESHOLD);
        effPeriodNs = slowMode ? computeAverageArrivalIntervalNs(msptNs, false) : msptNs;

        // 2) 滑窗相位下包络更新 + 抗单次孤立毛刺：
        //    - 同帧快速追赶批（如刚进世界或单次顿卡后的集中补拍，batchBoundary 不变且间隔 < 0.5t）
        //      直接令下包络跟进至 arrivalNs，避免被误计成 +50/+100/+150ms 假抖动；
        //    - 正常节拍用近 32 拍最小值实时归一化下包络，并用次大值（top2）剔除单次孤立毛刺（截屏/偶发 GC），
        //      同时持续性或周期性抖动（32 拍内出现 >= 2 次）立即锁死全振幅，确保 0 断档。
        long periodStepNs = Math.max(1_000_000L, Math.round(effPeriodNs));
        long maxBufferNs = Math.max(BASE_SAFETY_CUSHION_NS, Math.round(msptNs * MAX_BUFFER_TICKS));
        if (isRapidCatchUp) {
            // 同帧快速追赶拍：按名义步长推进下包络（不超过 arrivalNs），不污染 32 拍相位滑窗；
            // 若尚在冷启动首拍阶段，清空单点占位，让追赶结束后的首个常规拍直接建立干净零点。
            long steppedEnvelopeNs = envelopeNs + periodStepNs;
            envelopeNs = Math.min(arrivalNs, steppedEnvelopeNs);
            if (phaseRingCount <= 1) {
                phaseRingCount = 0;
                phaseRingCursor = 0;
            }
        } else {
            long predEnvelopeNs = envelopeNs + periodStepNs;
            long curPhaseNs = arrivalNs - predEnvelopeNs;
            recordPhaseSample(curPhaseNs);

            long minPhaseNs = Long.MAX_VALUE;
            for (int i = 0; i < phaseRingCount; i++) {
                if (phaseRing[i] < minPhaseNs) {
                    minPhaseNs = phaseRing[i];
                }
            }
            long newEnvelopeNs = predEnvelopeNs + minPhaseNs;
            long minAllowedEnvelopeNs = arrivalNs - maxBufferNs;
            if (newEnvelopeNs < minAllowedEnvelopeNs) {
                newEnvelopeNs = minAllowedEnvelopeNs;
            }
            long shiftNs = newEnvelopeNs - predEnvelopeNs;
            long maxJitterNs = 0L;
            long secondMaxJitterNs = 0L;
            for (int i = 0; i < phaseRingCount; i++) {
                long shifted = phaseRing[i] - shiftNs;
                if (shifted < 0L) {
                    shifted = 0L;
                } else if (shifted > maxBufferNs) {
                    shifted = maxBufferNs;
                }
                phaseRing[i] = shifted;
                if (shifted >= maxJitterNs) {
                    secondMaxJitterNs = maxJitterNs;
                    maxJitterNs = shifted;
                } else if (shifted > secondMaxJitterNs) {
                    secondMaxJitterNs = shifted;
                }
            }
            envelopeNs = newEnvelopeNs;
            if (shiftNs > 0L) {
                // 下包络自然吸收了永久相位后移：等量扣减缓冲延迟，保持总播放基准 refWallNs 丝滑连续
                smoothedDelayNs = Math.max((double) BASE_SAFETY_CUSHION_NS, smoothedDelayNs - (double) shiftNs);
            }

            // 3) 无死区自适应缓冲延迟：32 拍次大值（过滤单次孤立毛刺）+ 1.0ms 基础安全垫（快升缓降）
            long confirmedJitterNs = (phaseRingCount >= 2) ? secondMaxJitterNs : maxJitterNs;
            long desiredDelayNs = Math.min(maxBufferNs, confirmedJitterNs + BASE_SAFETY_CUSHION_NS);
            if ((double) desiredDelayNs >= smoothedDelayNs) {
                smoothedDelayNs = (double) desiredDelayNs;
            } else {
                smoothedDelayNs = smoothedDelayNs * (1.0 - DELAY_RELEASE_ALPHA) + (double) desiredDelayNs * DELAY_RELEASE_ALPHA;
                if (smoothedDelayNs < (double) BASE_SAFETY_CUSHION_NS) {
                    smoothedDelayNs = (double) BASE_SAFETY_CUSHION_NS;
                }
            }
        }

        // 4) 推导本 Tick 对应的逻辑游戏时钟起点（兼容单 Tick、追赶多 Tick 与跌破 20 TPS 慢速模式）
        long segStartGameNs = resolveSegmentStartGameNs(
                tickStartNs, arrivalNs, batchBoundaryGameNs, nominalPeriodLong, slowMode);
        long segSpanNs = Math.max(nominalPeriodLong, periodStepNs);
        long segEndGameNs = segStartGameNs + segSpanNs;
        lastSegStartGameNs = segStartGameNs;
        lastNominalMsptNs = msptNs;

        appendKeyframe(nextSeq++, p1X, p1Y, p1Z, segStartGameNs, segEndGameNs);
        publishSnapshot(arrivalNs, msptNs);
        return latestSnapshot;
    }

    private void resetForNewEpoch(
            long continuityEpoch,
            double msptNs,
            long tickStartNs,
            long arrivalNs,
            long batchBoundaryGameNs,
            double p0X, double p0Y, double p0Z,
            double p1X, double p1Y, double p1Z) {
        activeEpoch = continuityEpoch;
        nextSeq = 0L;
        keyCount = 0;
        keyHead = 0;
        lastArrivalNs = arrivalNs;
        lastNominalMsptNs = msptNs;
        effPeriodNs = msptNs;
        envelopeNs = arrivalNs;
        // 切纪元/重锚时保留已测得的主机抖动缓冲下限，避免传送瞬间丢失重载保护
        if (smoothedDelayNs < (double) BASE_SAFETY_CUSHION_NS) {
            smoothedDelayNs = (double) BASE_SAFETY_CUSHION_NS;
        }
        arrivalRingCount = 0;
        arrivalRingCursor = 0;
        recordArrivalTimestamp(arrivalNs);
        phaseRingCount = 0;
        phaseRingCursor = 0;
        recordPhaseSample(0L);

        long nominalPeriodLong = Math.max(1_000_000L, Math.round(msptNs));
        long safeTickStart = (tickStartNs > 0L && tickStartNs <= arrivalNs) ? tickStartNs : arrivalNs;
        long segStartGameNs = (batchBoundaryGameNs > 0L && batchBoundaryGameNs <= safeTickStart
                && safeTickStart - batchBoundaryGameNs <= nominalPeriodLong * 3L)
                ? batchBoundaryGameNs
                : safeTickStart;
        long segEndGameNs = segStartGameNs + nominalPeriodLong;
        lastSegStartGameNs = segStartGameNs;
        lastBatchBoundaryGameNs = batchBoundaryGameNs;

        // 首 Tick 同时压入起点 p0 与终点 p1，立即可用 [0, 1] 插值段
        appendKeyframe(nextSeq++, p0X, p0Y, p0Z, segStartGameNs - nominalPeriodLong, segStartGameNs);
        appendKeyframe(nextSeq++, p1X, p1Y, p1Z, segStartGameNs, segEndGameNs);
        publishSnapshot(arrivalNs, msptNs);
    }

    private static boolean isSameBatchBoundary(long curBoundaryNs, long prevBoundaryNs, long nominalPeriodLong) {
        if (curBoundaryNs <= 0L || prevBoundaryNs <= 0L) {
            return false;
        }
        long tolNs = Math.min(2_000_000L, Math.max(250_000L, nominalPeriodLong / 4L));
        return Math.abs(curBoundaryNs - prevBoundaryNs) <= tolNs;
    }

    private long resolveSegmentStartGameNs(
            long tickStartNs,
            long arrivalNs,
            long batchBoundaryGameNs,
            long nominalPeriodLong,
            boolean slowMode) {
        long safeTickStart = (tickStartNs > 0L && tickStartNs <= arrivalNs) ? tickStartNs : arrivalNs;
        if (slowMode || batchBoundaryGameNs <= 0L) {
            lastBatchBoundaryGameNs = batchBoundaryGameNs;
            return safeTickStart;
        }
        if (isSameBatchBoundary(batchBoundaryGameNs, lastBatchBoundaryGameNs, nominalPeriodLong)
                && lastSegStartGameNs > 0L) {
            // 同帧多 Tick 追赶批：沿上一 Tick 按名义步长递增，不超过本 Tick 实际起点
            return Math.min(safeTickStart, lastSegStartGameNs + nominalPeriodLong);
        }
        lastBatchBoundaryGameNs = batchBoundaryGameNs;
        if (arrivalNs - batchBoundaryGameNs > nominalPeriodLong * 3L) {
            return safeTickStart;
        }
        if (lastSegStartGameNs > 0L) {
            long deltaFromPrev = batchBoundaryGameNs - lastSegStartGameNs;
            if (deltaFromPrev > (nominalPeriodLong * 3L) / 2L && deltaFromPrev <= nominalPeriodLong * 10L) {
                return Math.min(safeTickStart, lastSegStartGameNs + nominalPeriodLong);
            }
            if (deltaFromPrev < 0L) {
                return Math.min(safeTickStart, lastSegStartGameNs + nominalPeriodLong);
            }
        }
        return Math.min(safeTickStart, batchBoundaryGameNs);
    }

    private void recordArrivalTimestamp(long arrivalNs) {
        arrivalRing[arrivalRingCursor] = arrivalNs;
        arrivalRingCursor = (arrivalRingCursor + 1) % ARRIVAL_SPAN_WINDOW;
        if (arrivalRingCount < ARRIVAL_SPAN_WINDOW) {
            arrivalRingCount++;
        }
    }

    private double computeAverageArrivalIntervalNs(double fallbackMsptNs, boolean trimSingleMax) {
        int minSamples = trimSingleMax ? 4 : 3;
        if (arrivalRingCount < minSamples) {
            return fallbackMsptNs;
        }
        int intervals = arrivalRingCount - 1;
        int oldestIdx = (arrivalRingCount < ARRIVAL_SPAN_WINDOW) ? 0 : arrivalRingCursor;
        long totalSpanNs = 0L;
        long maxIntervalNs = 0L;
        for (int i = 0; i < intervals; i++) {
            int curIdx = (oldestIdx + i) % ARRIVAL_SPAN_WINDOW;
            int nextIdx = (oldestIdx + i + 1) % ARRIVAL_SPAN_WINDOW;
            long dt = arrivalRing[nextIdx] - arrivalRing[curIdx];
            if (dt < 0L) {
                return fallbackMsptNs;
            }
            totalSpanNs += dt;
            if (dt > maxIntervalNs) {
                maxIntervalNs = dt;
            }
        }
        if (trimSingleMax) {
            long trimmedSpanNs = totalSpanNs - maxIntervalNs;
            if (trimmedSpanNs <= 0L) {
                return fallbackMsptNs;
            }
            return (double) trimmedSpanNs / (double) (intervals - 1);
        }
        if (totalSpanNs <= 0L) {
            return fallbackMsptNs;
        }
        return (double) totalSpanNs / (double) intervals;
    }

    private void recordPhaseSample(long phaseNs) {
        phaseRing[phaseRingCursor] = phaseNs;
        phaseRingCursor = (phaseRingCursor + 1) % JITTER_WINDOW_SIZE;
        if (phaseRingCount < JITTER_WINDOW_SIZE) {
            phaseRingCount++;
        }
    }

    private void appendKeyframe(long seq, double x, double y, double z, long segStartGameNs, long segEndGameNs) {
        int writeIdx;
        if (keyCount < MAX_KEYFRAMES) {
            writeIdx = (keyHead + keyCount) % MAX_KEYFRAMES;
            keyCount++;
        } else {
            writeIdx = keyHead;
            keyHead = (keyHead + 1) % MAX_KEYFRAMES;
        }
        ringSeq[writeIdx] = seq;
        ringX[writeIdx] = x;
        ringY[writeIdx] = y;
        ringZ[writeIdx] = z;
        ringSegStartGameNs[writeIdx] = segStartGameNs;
        ringSegEndGameNs[writeIdx] = segEndGameNs;
    }

    private void publishSnapshot(long arrivalNs, double msptNs) {
        int n = keyCount;
        long[] sSeq = new long[n];
        double[] sX = new double[n];
        double[] sY = new double[n];
        double[] sZ = new double[n];
        long[] sStart = new long[n];
        long[] sEnd = new long[n];
        for (int i = 0; i < n; i++) {
            int idx = (keyHead + i) % MAX_KEYFRAMES;
            sSeq[i] = ringSeq[idx];
            sX[i] = ringX[idx];
            sY[i] = ringY[idx];
            sZ[i] = ringZ[idx];
            sStart[i] = ringSegStartGameNs[idx];
            sEnd[i] = ringSegEndGameNs[idx];
        }
        long targetDelay = Math.max(BASE_SAFETY_CUSHION_NS, Math.round(smoothedDelayNs));
        long refWall = envelopeNs + targetDelay;
        double refU = (n >= 2) ? (double) sSeq[n - 2] : (double) sSeq[n - 1];
        long latestSegStartGameNs = sStart[n - 1];
        long totalLagNs = (latestSegStartGameNs > 0L && refWall > latestSegStartGameNs)
                ? (refWall - latestSegStartGameNs)
                : targetDelay;
        synchronized (statsLock) {
            winLagCount++;
            winLagSumNs += totalLagNs;
            if (totalLagNs > winLagMaxNs) {
                winLagMaxNs = totalLagNs;
            }
        }
        this.latestSnapshot = new Snapshot(
                activeEpoch,
                n,
                sSeq, sX, sY, sZ,
                sStart, sEnd,
                refWall,
                refU,
                effPeriodNs,
                msptNs,
                targetDelay,
                totalLagNs,
                arrivalNs);
    }

    /** 格式化当前 1 秒窗口的纯连续时间轨迹缓冲诊断（只读无副作用）。 */
    public String formatDiagWindow() {
        synchronized (statsLock) {
            return formatDiagWindowLocked();
        }
    }

    /** 清零当前 1 秒窗口统计，保留跨窗口累计状态与最新平滑值。 */
    public void resetDiagWindow() {
        synchronized (statsLock) {
            resetDiagWindowLocked();
        }
    }

    /** 供 1Hz 诊断日志原子读取并轮转清空当前窗口（线程安全，供异步接收器线程调用）。 */
    public String consumeDiagWindow(boolean format) {
        synchronized (statsLock) {
            String out = format ? formatDiagWindowLocked() : null;
            resetDiagWindowLocked();
            return out;
        }
    }

    private String formatDiagWindowLocked() {
        Snapshot snap = this.latestSnapshot;
        if ((snap == null || !snap.isUsable()) && arrivalMonitor.getWindowSampleCount() == 0) {
            return null;
        }
        double meanLagMs = (winLagCount > 0)
                ? (winLagSumNs / (winLagCount * 1e6))
                : ((snap != null) ? (snap.totalLagNs / 1e6) : 0.0);
        double maxLagMs = (winLagCount > 0)
                ? (winLagMaxNs / 1e6)
                : meanLagMs;
        double cushionMs = (snap != null) ? (snap.targetDelayNs / 1e6) : (smoothedDelayNs / 1e6);
        double periodMs = (snap != null) ? (snap.effPeriodNs / 1e6) : (effPeriodNs / 1e6);
        String dryStr = (winDryTotalNs > 0L)
                ? String.format(Locale.ROOT, "dry:%.2fms(max:%.2f)", winDryTotalNs / 1e6, winDryMaxNs / 1e6)
                : "dry:0.00ms";
        String extra = String.format(Locale.ROOT,
                "%s lag:%.2f/%.2fms d:%.2fms p:%.1fms",
                dryStr, meanLagMs, maxLagMs, cushionMs, periodMs);
        return arrivalMonitor.formatWindow(false, extra);
    }

    private void resetDiagWindowLocked() {
        arrivalMonitor.resetWindow();
        winDryTotalNs = 0L;
        winDryMaxNs = 0L;
        winLagCount = 0;
        winLagSumNs = 0L;
        winLagMaxNs = 0L;
    }
}