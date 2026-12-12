package io.tythee;

/**
 * 原厂低延迟驱动回传的单帧全链路时间戳报告（统一转换到纳秒，同一驱动时钟域）。
 *
 * 主要来源: Vulkan {@code VK_NV_low_latency2} 的 {@code vkGetLatencyTimingsNV}
 * ({@code VkLatencyTimingsFrameReportNV})。相比软件侧的 {@link GpuTimeCollector}，
 * 驱动报告具备两个独特优势:
 *   1) 全部 12 个时间戳处于同一微秒时钟域，无 CPU/GPU 时钟偏移换算误差；
 *   2) 额外包含软件层无法观测的 {@code Driver} 与 {@code OSQueue} 两个内核/驱动管线阶段。
 *
 * 本类刻意不使用 Java 16 record，以保证 1.7.10 ~ 1.16.5 (Java 8) 构建无条件兼容。
 */
public final class NativeFrameTimingReport {
    public final long frameId;
    public final long inputSampleNs;
    public final long simStartNs;
    public final long simEndNs;
    public final long renderSubmitStartNs;
    public final long renderSubmitEndNs;
    public final long presentStartNs;
    public final long presentEndNs;
    public final long driverStartNs;
    public final long driverEndNs;
    public final long osRenderQueueStartNs;
    public final long osRenderQueueEndNs;
    public final long gpuRenderStartNs;
    public final long gpuRenderEndNs;
    /** 紧邻上一帧（frameId - 1）的同域 GPU 完成时刻；0 表示驱动报告中未携带或未知。 */
    public final long prevFrameGpuEndNs;

    public NativeFrameTimingReport(
            long frameId,
            long inputSampleNs,
            long simStartNs,
            long simEndNs,
            long renderSubmitStartNs,
            long renderSubmitEndNs,
            long presentStartNs,
            long presentEndNs,
            long driverStartNs,
            long driverEndNs,
            long osRenderQueueStartNs,
            long osRenderQueueEndNs,
            long gpuRenderStartNs,
            long gpuRenderEndNs) {
        this(frameId, inputSampleNs, simStartNs, simEndNs,
                renderSubmitStartNs, renderSubmitEndNs, presentStartNs, presentEndNs,
                driverStartNs, driverEndNs, osRenderQueueStartNs, osRenderQueueEndNs,
                gpuRenderStartNs, gpuRenderEndNs, 0L);
    }

    public NativeFrameTimingReport(
            long frameId,
            long inputSampleNs,
            long simStartNs,
            long simEndNs,
            long renderSubmitStartNs,
            long renderSubmitEndNs,
            long presentStartNs,
            long presentEndNs,
            long driverStartNs,
            long driverEndNs,
            long osRenderQueueStartNs,
            long osRenderQueueEndNs,
            long gpuRenderStartNs,
            long gpuRenderEndNs,
            long prevFrameGpuEndNs) {
        this.frameId = frameId;
        this.inputSampleNs = inputSampleNs;
        this.simStartNs = simStartNs;
        this.simEndNs = simEndNs;
        this.renderSubmitStartNs = renderSubmitStartNs;
        this.renderSubmitEndNs = renderSubmitEndNs;
        this.presentStartNs = presentStartNs;
        this.presentEndNs = presentEndNs;
        this.driverStartNs = driverStartNs;
        this.driverEndNs = driverEndNs;
        this.osRenderQueueStartNs = osRenderQueueStartNs;
        this.osRenderQueueEndNs = osRenderQueueEndNs;
        this.gpuRenderStartNs = gpuRenderStartNs;
        this.gpuRenderEndNs = gpuRenderEndNs;
        this.prevFrameGpuEndNs = prevFrameGpuEndNs;
    }

    /** 帧起点基准: 优先用 inputSample，缺失时依次回退到 simStart / renderSubmitStart。 */
    public long frameOriginNs() {
        if (inputSampleNs > 0L) return inputSampleNs;
        if (simStartNs > 0L) return simStartNs;
        return renderSubmitStartNs;
    }

    public boolean hasValidGpuStage() {
        return gpuRenderStartNs > 0L && gpuRenderEndNs >= gpuRenderStartNs;
    }

    public boolean hasDriverStage() {
        return driverStartNs > 0L && driverEndNs >= driverStartNs;
    }

    public boolean hasOsQueueStage() {
        return osRenderQueueStartNs > 0L && osRenderQueueEndNs >= osRenderQueueStartNs;
    }

    /** 驱动同口径 PC 延迟: 从帧输入采样(或模拟起点)到 GPU 渲染完成。 */
    public long pcLatencyNs() {
        long origin = frameOriginNs();
        if (origin <= 0L || gpuRenderEndNs <= origin) {
            return 0L;
        }
        return gpuRenderEndNs - origin;
    }

    /** 驱动原始 GPU 跨度（gpuRenderEnd - gpuRenderStart）：在 Windows WDDM 下包含本帧在 GPU 硬件队列等上一帧的时间。 */
    public long gpuDurationNs() {
        return hasValidGpuStage() ? (gpuRenderEndNs - gpuRenderStartNs) : 0L;
    }

    /**
     * 基于紧邻上一帧同域 GPU 完成时刻拆出的“实际开始执行”边界:
     * 若本帧 {@code gpuRenderStartNs < prevGpuEndNs < gpuRenderEndNs}，说明命令进入 GPU 队列时上一帧仍在渲染，
     * {@code [gpuRenderStartNs, prevGpuEndNs]} 为 GPU 硬件队列等待，{@code [prevGpuEndNs, gpuRenderEndNs]} 为实际执行。
     */
    public long gpuExecStartNs(long effectivePrevGpuEndNs) {
        if (!hasValidGpuStage()) {
            return 0L;
        }
        long prevEnd = (effectivePrevGpuEndNs > 0L) ? effectivePrevGpuEndNs : this.prevFrameGpuEndNs;
        if (prevEnd > gpuRenderStartNs && prevEnd < gpuRenderEndNs) {
            return prevEnd;
        }
        return gpuRenderStartNs;
    }

    /** 本帧在 GPU 硬件队列中等待上一帧完成的排队时长（无重叠或未知上一帧时为 0）。 */
    public long gpuQueueWaitNs(long effectivePrevGpuEndNs) {
        if (!hasValidGpuStage()) {
            return 0L;
        }
        return Math.max(0L, gpuExecStartNs(effectivePrevGpuEndNs) - gpuRenderStartNs);
    }

    /** 扣除与上一帧重叠排队后的纯 GPU 执行时长（口径与 Vulkan Timestamp Query 一致）。 */
    public long gpuExecDurationNs(long effectivePrevGpuEndNs) {
        if (!hasValidGpuStage()) {
            return 0L;
        }
        return Math.max(0L, gpuRenderEndNs - gpuExecStartNs(effectivePrevGpuEndNs));
    }

    public long driverDurationNs() {
        return hasDriverStage() ? (driverEndNs - driverStartNs) : 0L;
    }

    /**
     * OS 渲染队列等待段终点:
     * Windows WDDM 下 NVIDIA 驱动将 {@code osRenderQueueEndTimeUs} 置为命令包退出系统调度器的时刻
     * （与 {@code gpuRenderEndTimeUs} 重合，覆盖整段 GPU 执行）；此时真正反映“入队等待”的区间为
     * {@code [osRenderQueueStartNs, gpuRenderStartNs]}。若首批次已在 GPU 开跑（{@code gpuRenderStartNs < osRenderQueueStartNs}），
     * 说明不存在入队等待（返回 {@code osRenderQueueStartNs}，时长为 0）；若驱动返回早于 GPU 开工的独立终点则保留原值。
     */
    public long osQueueWaitEndNs() {
        if (!hasOsQueueStage()) {
            return 0L;
        }
        if (gpuRenderStartNs > 0L) {
            long clamped = Math.min(osRenderQueueEndNs, gpuRenderStartNs);
            return Math.max(osRenderQueueStartNs, clamped);
        }
        return osRenderQueueEndNs;
    }

    public long osQueueDurationNs() {
        if (!hasOsQueueStage()) {
            return 0L;
        }
        return Math.max(0L, osQueueWaitEndNs() - osRenderQueueStartNs);
    }

    public long cpuWorkDurationNs() {
        long origin = frameOriginNs();
        long end = renderSubmitEndNs > 0L ? renderSubmitEndNs : presentEndNs;
        if (origin <= 0L || end <= origin) {
            return 0L;
        }
        return end - origin;
    }
}