package io.tythee;

/**
 * 显示器消费者模块（纯 Java 8，零 Vulkan/MC 依赖，可无头单测）。
 *
 * <p>作为整条渲染管线最末端的消费者，仅负责汇报显示器客观的物理能力与同步事实
 * （不包含任何上游限速余量公式），向紧邻上游生产者输出三类纯物理
 * {@link FrameDeadlinePolicy.ConsumerSignal}：</p>
 * <ul>
 *   <li><b>{@link FrameDeadlinePolicy.ConsumerKind#VRR}</b>：可变刷新率开启，汇报原始物理最大刷新率
 *       {@code maxRefreshHz}（如 {@code 240.0}），由上游策略层自行决定防撞顶安全余量；</li>
 *   <li><b>{@link FrameDeadlinePolicy.ConsumerKind#FIXED_RATE}</b>：固定刷新率 V-Sync 开启，
 *       有硬件 VBlank 时钟时汇报 {@code (vbAnchor, vbPeriod, "vblank")}，无时钟时（如副屏/Linux FIFO）
 *       汇报无相位 {@code (0, round(1e9 / refreshRateHz), "vblank")}；</li>
 *   <li><b>{@link FrameDeadlinePolicy.ConsumerKind#FREE}</b>：关闭 V-Sync 或窗口最小化等无固定消费节拍场景。</li>
 * </ul>
 * <p>后续接入 DXGI / Vulkan / SDL 自动探测硬件 VRR 时，只需在本模块内部替换来源，上游零改动。</p>
 */
public final class DisplayConsumer {

    private DisplayConsumer() {
    }

    /**
     * 采样实时硬件显示器状态并生成面向紧邻上游生产者的纯物理 {@link FrameDeadlinePolicy.ConsumerSignal}（零堆分配）。
     */
    public static void sample(
            double refreshRateHz,
            boolean vsyncActive,
            boolean vrrEnabled,
            boolean windowIconified,
            boolean onPrimaryMonitor,
            boolean allowVBlankClock,
            long[] vblankScratch,
            FrameDeadlinePolicy.ConsumerSignal out) {
        if (out == null) {
            return;
        }
        boolean hasVBlank = false;
        long vbAnchor = 0L;
        long vbPeriod = 0L;
        if (!windowIconified && !vrrEnabled && vsyncActive && allowVBlankClock
                && vblankScratch != null && vblankScratch.length >= 2
                && DisplayVBlankClock.sample(refreshRateHz, onPrimaryMonitor, vblankScratch)) {
            hasVBlank = true;
            vbAnchor = vblankScratch[0];
            vbPeriod = vblankScratch[1];
        }
        resolveSignal(refreshRateHz, vsyncActive, vrrEnabled, windowIconified, hasVBlank, vbAnchor, vbPeriod, out);
    }

    /**
     * 纯函数版本的显示器物理消费信号解析（供运行期 {@link #sample} 与无头单元测试共用）。
     */
    public static void resolveSignal(
            double refreshRateHz,
            boolean vsyncActive,
            boolean vrrEnabled,
            boolean windowIconified,
            boolean hasVBlankClock,
            long vblankAnchorNs,
            long vblankPeriodNs,
            FrameDeadlinePolicy.ConsumerSignal out) {
        if (out == null) {
            return;
        }
        if (windowIconified) {
            out.setFree();
            return;
        }
        if (vrrEnabled) {
            out.setVrr(refreshRateHz);
            return;
        }
        if (vsyncActive) {
            if (hasVBlankClock && vblankAnchorNs > 0L && vblankPeriodNs > 0L) {
                out.setFixedRate(vblankAnchorNs, vblankPeriodNs, "vblank");
            } else {
                out.setFixedRateUnphased(refreshRateHz, "vblank");
            }
            return;
        }
        out.setFree();
    }
}