package io.tythee;

import java.util.Locale;

/**
 * 统一对齐观测探针（纯 Java 8，零原生依赖、零每帧堆分配，供运行期与无头单测共用）。
 *
 * <p>将系统内所有对齐链统一归入同一套带符号误差坐标系 {@code err = actual - target}（负=早到，正=迟到/滞后），
 * 并按物理本质区分为两类，不强行给无悬崖的连续对齐捏造“错拍”计数：</p>
 * <ul>
 *   <li>{@link Kind#CONTINUOUS}：连续跟踪对齐（如 GPU 队列对齐 {@code renderSubmitEnd - prevGpuEnd}），
 *       双边连续代价、无跨拍悬崖，仅统计带符号误差分布与平滑值，不产生 {@code skip/late} 错拍计数；</li>
 *   <li>{@link Kind#DEADLINE}：离散截止点对齐（如 {@code world->vblank}、{@code world->pre-warp}、
 *       {@code warp->vblank}、{@code pose->warp}、只读 {@code scanout->vblank}），存在单边越界悬崖，
 *       统一记录：
 *       <ul>
 *         <li>{@code skip}（可选）：开工前目标拍已被错过而向前跳拍（如 {@code trackSkips=true} 的节拍对齐器）；</li>
 *         <li>{@code late}：实际落点越过截止点容限（{@code err > lateThresholdNs}，默认 {@code 0}）。</li>
 *       </ul>
 *   </li>
 * </ul>
 */
public final class AlignmentMonitor {
    public enum Kind {
        /** 连续双边跟踪对齐：无错拍概念（仅汇报带符号误差）。 */
        CONTINUOUS,
        /** 离散单边截止点对齐：具备越界错拍（late）与可选跳拍（skip）语义。 */
        DEADLINE
    }

    private static final double EMA_ALPHA = 0.20;

    private final Kind kind;
    private final boolean trackSkips;
    private final long defaultLateThresholdNs;
    private String label;

    // 当前观测窗口统计（由调用方按固定周期如 1s 轮转清零）
    private int winCount = 0;
    private long winSumErrNs = 0L;
    private long winMinErrNs = Long.MAX_VALUE;
    private long winMaxErrNs = Long.MIN_VALUE;
    private int winSkipCount = 0;
    private int winLateCount = 0;

    // 跨窗口最新态与累计计数
    private boolean hasSample = false;
    private long lastErrNs = Long.MIN_VALUE;
    private double smoothedErrNs = 0.0;
    private long totalSamples = 0L;
    private long totalSkipCount = 0L;
    private long totalLateCount = 0L;

    private AlignmentMonitor(String label, Kind kind, long defaultLateThresholdNs, boolean trackSkips) {
        this.label = (label != null && !label.isEmpty()) ? label : "align";
        this.kind = (kind != null) ? kind : Kind.CONTINUOUS;
        this.defaultLateThresholdNs = Math.max(0L, defaultLateThresholdNs);
        this.trackSkips = (this.kind == Kind.DEADLINE) && trackSkips;
    }

    /** 创建连续跟踪对齐探针（无 skip/late 错拍概念）。 */
    public static AlignmentMonitor continuous(String label) {
        return new AlignmentMonitor(label, Kind.CONTINUOUS, 0L, false);
    }

    /** 创建离散截止点对齐探针（支持 skip 跳拍与 late 越界计数，默认阈值为 {@code err > 0}）。 */
    public static AlignmentMonitor deadline(String label) {
        return new AlignmentMonitor(label, Kind.DEADLINE, 0L, true);
    }

    /** 创建离散截止点对齐探针，允许指定自定义越界阈值与是否具备跳拍语义。 */
    public static AlignmentMonitor deadline(String label, long defaultLateThresholdNs, boolean trackSkips) {
        return new AlignmentMonitor(label, Kind.DEADLINE, defaultLateThresholdNs, trackSkips);
    }

    public Kind getKind() {
        return kind;
    }

    public boolean tracksSkips() {
        return trackSkips;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        if (label != null && !label.isEmpty()) {
            this.label = label;
        }
    }

    /** 记录一次连续对齐误差样本 {@code errNs = actual - target}（绝不递增 skip/late）。 */
    public void recordContinuous(long errNs) {
        if (errNs == Long.MIN_VALUE) {
            return;
        }
        recordErrorInternal(errNs);
    }

    /** 使用默认越界阈值记录一次离散截止点误差样本 {@code errNs = actual - target}，返回本次是否越界迟到。 */
    public boolean recordDeadline(long errNs) {
        return recordDeadline(errNs, defaultLateThresholdNs);
    }

    /** 使用指定越界阈值记录一次离散截止点误差样本 {@code errNs = actual - target}，返回本次是否越界迟到。 */
    public boolean recordDeadline(long errNs, long lateThresholdNs) {
        if (errNs == Long.MIN_VALUE) {
            return false;
        }
        recordErrorInternal(errNs);
        if (kind == Kind.DEADLINE && errNs > Math.max(0L, lateThresholdNs)) {
            winLateCount++;
            totalLateCount++;
            return true;
        }
        return false;
    }

    /** 记录一次开工前目标拍已被错过的跳拍事件（仅 {@code DEADLINE && trackSkips} 有效）。 */
    public void recordSkip() {
        if (trackSkips) {
            winSkipCount++;
            totalSkipCount++;
        }
    }

    /**
     * 事后晚到修正：当某拍在提交预测阶段记为按时、但硬件围栏回读证实实际越过截止点时，
     * 更新本窗口最坏误差并补记一次 {@code late}，避免重复计入样本总数 {@code n}。
     */
    public void recordLateCorrection(long actualLateErrNs) {
        if (kind != Kind.DEADLINE || actualLateErrNs <= 0L) {
            return;
        }
        winLateCount++;
        totalLateCount++;
        if (actualLateErrNs > winMaxErrNs) {
            winMaxErrNs = actualLateErrNs;
        }
        lastErrNs = actualLateErrNs;
        if (!hasSample) {
            smoothedErrNs = actualLateErrNs;
            hasSample = true;
        } else {
            smoothedErrNs = smoothedErrNs * (1.0 - EMA_ALPHA) + actualLateErrNs * EMA_ALPHA;
        }
    }

    private void recordErrorInternal(long errNs) {
        winCount++;
        winSumErrNs += errNs;
        if (errNs < winMinErrNs) {
            winMinErrNs = errNs;
        }
        if (errNs > winMaxErrNs) {
            winMaxErrNs = errNs;
        }
        lastErrNs = errNs;
        if (!hasSample) {
            smoothedErrNs = errNs;
            hasSample = true;
        } else {
            smoothedErrNs = smoothedErrNs * (1.0 - EMA_ALPHA) + errNs * EMA_ALPHA;
        }
        totalSamples++;
    }

    /** 仅清零当前观测窗口统计，保留最新态、平滑误差与累计计数（供 1Hz 诊断日志轮转）。 */
    public void resetWindow() {
        winCount = 0;
        winSumErrNs = 0L;
        winMinErrNs = Long.MAX_VALUE;
        winMaxErrNs = Long.MIN_VALUE;
        winSkipCount = 0;
        winLateCount = 0;
    }

    /** 彻底清空窗口与累计状态（会话重启或测试复位时调用）。 */
    public void resetAll() {
        resetWindow();
        hasSample = false;
        lastErrNs = Long.MIN_VALUE;
        smoothedErrNs = 0.0;
        totalSamples = 0L;
        totalSkipCount = 0L;
        totalLateCount = 0L;
    }

    public int getWindowSampleCount() {
        return winCount;
    }

    public long getWindowMeanErrNs() {
        return (winCount > 0) ? Math.round((double) winSumErrNs / (double) winCount) : Long.MIN_VALUE;
    }

    public long getWindowMinErrNs() {
        return (winCount > 0) ? winMinErrNs : Long.MIN_VALUE;
    }

    public long getWindowMaxErrNs() {
        return (winCount > 0) ? winMaxErrNs : Long.MIN_VALUE;
    }

    public int getWindowSkipCount() {
        return winSkipCount;
    }

    public int getWindowLateCount() {
        return winLateCount;
    }

    public boolean hasSample() {
        return hasSample;
    }

    public long getLastErrNs() {
        return lastErrNs;
    }

    public long getSmoothedErrNs() {
        return hasSample ? Math.round(smoothedErrNs) : Long.MIN_VALUE;
    }

    public long getTotalSamples() {
        return totalSamples;
    }

    public long getTotalSkipCount() {
        return totalSkipCount;
    }

    public long getTotalLateCount() {
        return totalLateCount;
    }

    /**
     * 格式化当前观测窗口的统一诊断片段（只读无副作用）：
     * <ul>
     *   <li>{@code CONTINUOUS}：{@code align[gpu-queue]{n:55 err:-0.12[-0.85..+0.92]ms}}</li>
     *   <li>{@code DEADLINE(trackSkips=true)}：{@code align[warp->vblank]{n:120 err:-1.42[-2.10..-0.15]ms skip:0 late:0}}</li>
     *   <li>{@code DEADLINE(trackSkips=false)}：{@code align[pose->warp]{n:120 err:+0.74[+0.52..+4.48]ms late:1}}</li>
     * </ul>
     * 若当前窗口无样本且无跳拍，返回 {@code null}。
     */
    public String formatWindow() {
        return formatWindow(false, null);
    }

    /**
     * 格式化当前观测窗口（可选附带累计错拍数与扩展字段，供 {@link DeadlinePacer#formatInternals()} 复用）。
     */
    public String formatWindow(boolean includeTotals, String extraFields) {
        boolean hasExtra = (extraFields != null && !extraFields.isEmpty());
        if (winCount == 0 && winSkipCount == 0 && winLateCount == 0 && !hasExtra) {
            return null;
        }
        StringBuilder sb = new StringBuilder(96);
        sb.append("align[").append(label).append("]{");
        if (winCount > 0) {
            sb.append("n:").append(winCount);
            sb.append(String.format(Locale.ROOT, " err:%+.2f[%+.2f..%+.2f]ms",
                    winSumErrNs / (winCount * 1e6),
                    winMinErrNs / 1e6,
                    winMaxErrNs / 1e6));
        } else if (hasSample) {
            sb.append(String.format(Locale.ROOT, "err:%+.2fms", lastErrNs / 1e6));
        } else {
            sb.append("err:n/a");
        }
        if (kind == Kind.DEADLINE) {
            if (trackSkips) {
                sb.append(" skip:").append(winSkipCount);
                if (includeTotals && totalSkipCount > winSkipCount) {
                    sb.append("(tot:").append(totalSkipCount).append(')');
                }
            }
            sb.append(" late:").append(winLateCount);
            if (includeTotals && totalLateCount > winLateCount) {
                sb.append("(tot:").append(totalLateCount).append(')');
            }
        }
        if (hasExtra) {
            sb.append(' ').append(extraFields);
        }
        sb.append('}');
        return sb.toString();
    }
}