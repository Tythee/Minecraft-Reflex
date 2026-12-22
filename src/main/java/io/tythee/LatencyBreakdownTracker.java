package io.tythee;

import java.util.Locale;

/**
 * 「视角 / 移动 / 世界 / 等VSync」四个延迟量的唯一归约器与真相源（纯 Java 8，零 MC/Vulkan 依赖）。
 *
 * <p>核心架构（随帧出厂时间戳 + 终点统一归约）：
 * <ul>
 *   <li>阶段一（渲染/重投影 GPU 完工）：无论样本来自常规帧、同步帧尾重投影、原厂驱动报告还是异步重投影，
 *       上游仅在真正产出或改写对应画面成分时盖下该成分的出厂时间戳
 *       {@code (viewOriginNs, moveOriginNs, worldOriginNs)}；到达 GPU 完工终点 {@code gpuDoneNs} 时，
 *       由此处统一执行同域减法并做 EMA 平滑，彻底消除按模式猜测与 {@code move == view} 偷懒假设；</li>
 *   <li>阶段二（Swapchain 扫描等待）：与前面渲染路径完全正交。优先消费 {@code VK_KHR_present_wait}
 *       实测的真实上屏等待 {@code scanoutNs - gpuDoneNs}；在不支持该扩展的平台（OpenGL / DXGI / 旧驱动）
 *       才回退到 {@code VBlankPacer} 的目标 VBlank 相位余量；两者均不可用时返回 {@code NaN}。</li>
 * </ul>
 * </p>
 */
public final class LatencyBreakdownTracker {
    public static final double EMA_ALPHA = 0.15;
    /** 单帧渲染/等待延迟的物理健全性上限（5s），拦截异常时钟域或休眠唤醒毛刺。 */
    public static final long MAX_PLAUSIBLE_NS = 5_000_000_000L;

    public enum VsyncWaitSource {
        NONE,
        PRESENT_WAIT,
        VBLANK_PACER
    }

    private boolean hasRenderSamples = false;
    private long renderSampleCount = 0L;
    private double lastViewMs = 0.0;
    private double lastMoveMs = 0.0;
    private double lastWorldMs = 0.0;
    private double smoothViewMs = 0.0;
    private double smoothMoveMs = 0.0;
    private double smoothWorldMs = 0.0;

    private double lastHwVsyncWaitMs = Double.NaN;
    private double smoothHwVsyncWaitMs = Double.NaN;
    private long hwVsyncSampleCount = 0L;
    /** 硬件通道事件纪元：每次事件驱动清零递增，拒绝清零前已发射的在途异步回调回写旧值。 */
    private long hwVsyncEpoch = 0L;

    private double lastPacerVsyncWaitMs = Double.NaN;
    private double smoothPacerVsyncWaitMs = Double.NaN;

    /**
     * 在一帧真正准备呈现（GPU 完工）时，按随帧出厂时间戳归约前三个延迟量（须在同一单调时钟域）。
     *
     * <p>若某成分起点未提供（{@code <= 0}），按物理继承链回退：
     * {@code moveOrigin} 回退 {@code worldOrigin}，{@code viewOrigin} 与 {@code worldOrigin} 互为兜底。</p>
     *
     * @param viewOriginNs  本帧相机朝向（鼠标视角）的真实采样时刻
     * @param moveOriginNs  本帧相机位置的真实有效游戏时钟时刻（剥离显式 +1t 之前）
     * @param worldOriginNs 本帧世界物理与实体插值的冻结游戏时钟时刻（剥离显式 +1t 之前）
     * @param gpuDoneNs     本帧在 GPU 上完成并可上屏的时刻
     * @return 是否通过健全性校验并计入平滑
     */
    public synchronized boolean recordRenderProvenance(
            long viewOriginNs,
            long moveOriginNs,
            long worldOriginNs,
            long gpuDoneNs) {
        if (gpuDoneNs <= 0L) {
            return false;
        }
        long effWorld = (worldOriginNs > 0L) ? worldOriginNs : viewOriginNs;
        long effView = (viewOriginNs > 0L) ? viewOriginNs : effWorld;
        long effMove = (moveOriginNs > 0L) ? moveOriginNs : effWorld;
        if (effWorld <= 0L || effView <= 0L || effMove <= 0L) {
            return false;
        }

        long viewNs = gpuDoneNs - effView;
        long moveNs = gpuDoneNs - effMove;
        long worldNs = gpuDoneNs - effWorld;
        // 拦截明显损坏的跨时钟域样本（允许少量负向校准抖动钳制到 0，拒绝 >5s 离群值）
        if (viewNs < -50_000_000L || moveNs < -50_000_000L || worldNs < -50_000_000L
                || viewNs > MAX_PLAUSIBLE_NS || moveNs > MAX_PLAUSIBLE_NS || worldNs > MAX_PLAUSIBLE_NS) {
            return false;
        }

        double viewMs = Math.max(0.0, viewNs / 1_000_000.0);
        double moveMs = Math.max(0.0, moveNs / 1_000_000.0);
        double worldMs = Math.max(0.0, worldNs / 1_000_000.0);

        this.lastViewMs = viewMs;
        this.lastMoveMs = moveMs;
        this.lastWorldMs = worldMs;
        if (!this.hasRenderSamples) {
            this.smoothViewMs = viewMs;
            this.smoothMoveMs = moveMs;
            this.smoothWorldMs = worldMs;
            this.hasRenderSamples = true;
        } else {
            this.smoothViewMs = EMA_ALPHA * viewMs + (1.0 - EMA_ALPHA) * this.smoothViewMs;
            this.smoothMoveMs = EMA_ALPHA * moveMs + (1.0 - EMA_ALPHA) * this.smoothMoveMs;
            this.smoothWorldMs = EMA_ALPHA * worldMs + (1.0 - EMA_ALPHA) * this.smoothWorldMs;
        }
        this.renderSampleCount++;
        return true;
    }

    /** 读取当前硬件上屏等待通道的事件纪元，供异步观测器在提交呈现时捕获以防止旧样本回写。 */
    public synchronized long getHardwareScanoutEpoch() {
        return hwVsyncEpoch;
    }

    /**
     * 记录一次由 {@code VK_KHR_present_wait} 实测的真实上屏等待时长（{@code scanoutNs - gpuDoneNs}）。
     * 该通道优先级高于 {@link #recordVBlankPacerWaitNs}；有效性与清零完全由生命周期与模式切换事件驱动，
     * 不依赖固定时间窗口，兼容 1 FPS 极低锁帧与长着色器编译卡顿。
     */
    public synchronized boolean recordHardwareScanoutWaitNs(long waitNs) {
        return recordHardwareScanoutWaitNs(waitNs, this.hwVsyncEpoch);
    }

    /**
     * 带事件纪元校验的硬件上屏等待写入：若 {@code expectedEpoch} 已落后于当前 {@link #hwVsyncEpoch}
     * （说明在途等待期间发生了切出 VSync / 切 VRR / 切 Swapchain / 观测器熔断等事件），直接丢弃。
     */
    public synchronized boolean recordHardwareScanoutWaitNs(long waitNs, long expectedEpoch) {
        if (expectedEpoch != this.hwVsyncEpoch) {
            return false;
        }
        if (waitNs < -50_000_000L || waitNs > MAX_PLAUSIBLE_NS) {
            return false;
        }
        double waitMs = Math.max(0.0, waitNs / 1_000_000.0);
        this.lastHwVsyncWaitMs = waitMs;
        if (!Double.isFinite(this.smoothHwVsyncWaitMs)) {
            this.smoothHwVsyncWaitMs = waitMs;
        } else {
            this.smoothHwVsyncWaitMs = EMA_ALPHA * waitMs + (1.0 - EMA_ALPHA) * this.smoothHwVsyncWaitMs;
        }
        this.hwVsyncSampleCount++;
        return true;
    }

    /**
     * 记录一次由 {@code VBlankPacer}（或异步 VBlank 节拍器）按目标上屏信号推算的相位等待余量（回退通道）。
     * 当 {@code VK_KHR_present_wait} 通道有效时，展示层自动优先使用硬件实测值。
     */
    public synchronized boolean recordVBlankPacerWaitNs(long waitNs) {
        if (waitNs < 0L || waitNs > MAX_PLAUSIBLE_NS) {
            return false;
        }
        double waitMs = waitNs / 1_000_000.0;
        this.lastPacerVsyncWaitMs = waitMs;
        if (!Double.isFinite(this.smoothPacerVsyncWaitMs)) {
            this.smoothPacerVsyncWaitMs = waitMs;
        } else {
            this.smoothPacerVsyncWaitMs = EMA_ALPHA * waitMs + (1.0 - EMA_ALPHA) * this.smoothPacerVsyncWaitMs;
        }
        return true;
    }

    /**
     * 根据帧 GPU 完工时刻、目标 VBlank 时刻与显示刷新周期计算单周期相位等待并写入回退通道。
     */
    public long recordVBlankTargetProjection(long gpuDoneNs, long targetVBlankNs, long periodNs) {
        if (gpuDoneNs <= 0L || targetVBlankNs <= 0L) {
            clearVBlankPacerWait();
            return -1L;
        }
        long waitToVBlankNs = computeWaitToVBlankNs(gpuDoneNs, targetVBlankNs, periodNs);
        recordVBlankPacerWaitNs(waitToVBlankNs);
        return waitToVBlankNs;
    }

    /** 计算 GPU 完工点距离下一个 VBlank 边沿的相位等待（已越过目标拍时按刷新周期取余）。 */
    public static long computeWaitToVBlankNs(long gpuDoneNs, long targetVBlankNs, long periodNs) {
        long lateByNs = gpuDoneNs - targetVBlankNs;
        if (lateByNs <= 0L) {
            return -lateByNs;
        }
        long safePeriod = Math.max(1L, periodNs);
        return Math.max(0L, safePeriod - (lateByNs % safePeriod));
    }

    /** 仅清空硬件 present_wait 通道并递增纪元（保留 VBlankPacer 回退通道，供熔断/退出硬件观测时立即降级）。 */
    public synchronized void clearHardwareScanoutWait() {
        this.lastHwVsyncWaitMs = Double.NaN;
        this.smoothHwVsyncWaitMs = Double.NaN;
        this.hwVsyncEpoch++;
    }

    public synchronized void clearVBlankPacerWait() {
        this.lastPacerVsyncWaitMs = Double.NaN;
        this.smoothPacerVsyncWaitMs = Double.NaN;
    }

    public synchronized void resetScanoutWait() {
        clearHardwareScanoutWait();
        clearVBlankPacerWait();
    }

    public synchronized void reset() {
        this.hasRenderSamples = false;
        this.renderSampleCount = 0L;
        this.lastViewMs = 0.0;
        this.lastMoveMs = 0.0;
        this.lastWorldMs = 0.0;
        this.smoothViewMs = 0.0;
        this.smoothMoveMs = 0.0;
        this.smoothWorldMs = 0.0;
        this.hwVsyncSampleCount = 0L;
        resetScanoutWait();
    }

    public synchronized boolean hasRenderSamples() {
        return hasRenderSamples;
    }

    public synchronized long getRenderSampleCount() {
        return renderSampleCount;
    }

    public synchronized double getSmoothViewMs() {
        return smoothViewMs;
    }

    public synchronized double getSmoothMoveMs() {
        return smoothMoveMs;
    }

    public synchronized double getSmoothWorldMs() {
        return smoothWorldMs;
    }

    public synchronized double getLastViewMs() {
        return lastViewMs;
    }

    public synchronized double getLastMoveMs() {
        return lastMoveMs;
    }

    public synchronized double getLastWorldMs() {
        return lastWorldMs;
    }

    public synchronized double getEffectiveVsyncWaitMs() {
        if (isHwVsyncValidLocked()) {
            return smoothHwVsyncWaitMs;
        }
        if (isPacerVsyncValidLocked()) {
            return smoothPacerVsyncWaitMs;
        }
        return Double.NaN;
    }

    public synchronized VsyncWaitSource getEffectiveVsyncWaitSource() {
        if (isHwVsyncValidLocked()) {
            return VsyncWaitSource.PRESENT_WAIT;
        }
        if (isPacerVsyncValidLocked()) {
            return VsyncWaitSource.VBLANK_PACER;
        }
        return VsyncWaitSource.NONE;
    }

    public synchronized long getHwVsyncSampleCount() {
        return hwVsyncSampleCount;
    }

    public synchronized String formatInternals() {
        if (!hasRenderSamples) {
            return null;
        }
        VsyncWaitSource src = getEffectiveVsyncWaitSource();
        double vsMs = getEffectiveVsyncWaitMs();
        String vsTag;
        if (src == VsyncWaitSource.PRESENT_WAIT && Double.isFinite(vsMs)) {
            vsTag = String.format(Locale.ROOT, " vsW:%.2fms(pw)", vsMs);
        } else if (src == VsyncWaitSource.VBLANK_PACER && Double.isFinite(vsMs)) {
            vsTag = String.format(Locale.ROOT, " vsW:%.2fms(vb)", vsMs);
        } else {
            vsTag = "";
        }
        return String.format(Locale.ROOT,
                "lat{view:%.2fms move:%.2fms world:%.2fms%s}",
                smoothViewMs, smoothMoveMs, smoothWorldMs, vsTag);
    }

    private boolean isHwVsyncValidLocked() {
        return Double.isFinite(smoothHwVsyncWaitMs) && smoothHwVsyncWaitMs >= 0.0;
    }

    private boolean isPacerVsyncValidLocked() {
        return Double.isFinite(smoothPacerVsyncWaitMs) && smoothPacerVsyncWaitMs >= 0.0;
    }
}