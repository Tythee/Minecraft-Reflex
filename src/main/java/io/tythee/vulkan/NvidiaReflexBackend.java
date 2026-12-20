package io.tythee.vulkan;

//? if gte_26_2 {
import io.tythee.NativeFrameTimingReport;
import io.tythee.ReflexClient;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRPresentId;
import org.lwjgl.vulkan.KHRPresentId2;
import org.lwjgl.vulkan.NVLowLatency2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkGetLatencyMarkerInfoNV;
import org.lwjgl.vulkan.VkLatencySleepInfoNV;
import org.lwjgl.vulkan.VkLatencySleepModeInfoNV;
import org.lwjgl.vulkan.VkLatencyTimingsFrameReportNV;
import org.lwjgl.vulkan.VkPresentId2KHR;
import org.lwjgl.vulkan.VkPresentIdKHR;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreTypeCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.lwjgl.vulkan.VkSetLatencyMarkerInfoNV;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;
import org.lwjgl.vulkan.VkSwapchainLatencyCreateInfoNV;

import java.nio.LongBuffer;

/**
 * NVIDIA Reflex Vulkan 原生实现（基于 {@code VK_NV_low_latency2}）。
 *
 * 完整支持:
 *   - Swapchain 启用低延迟模式 ({@code VkSwapchainLatencyCreateInfoNV})
 *   - 帧首驱动级休眠与等待 ({@code vkLatencySleepNV} + Timeline Semaphore)
 *   - Reflex / Reflex+Boost 及 FPS 上限透传 ({@code vkSetLatencySleepModeNV})
 *   - 7 阶段管线 Marker ({@code vkSetLatencyMarkerNV})
 *   - 呈现帧归因 ({@code VkPresentIdKHR}/{@code VkPresentId2KHR} + 隐式标记归因)
 *   - 驱动全链路微秒遥测回读 ({@code vkGetLatencyTimingsNV} -> {@link NativeFrameTimingReport})
 */
public final class NvidiaReflexBackend implements NativeLatencyBackend {
    private static final int MAX_TIMING_REPORTS = 64;
    /** 与软件调度器一致的 250ms 硬超时保护，避免极端驱动异常卡死渲染线程。 */
    private static final long SLEEP_WAIT_TIMEOUT_NS = 250_000_000L;

    private final VkDevice vkDevice;
    private final boolean usePresentId2;
    private final Object presentLock = new Object();

    private volatile long swapchain = 0L;
    private long sleepSemaphore = 0L;
    private long sleepSemaphoreValue = 0L;
    private long pendingSleepValue = 0L;
    private long pendingSleepStartNs = 0L;

    private volatile boolean appliedEnabled = false;
    private volatile boolean appliedBoost = false;
    private volatile int appliedMinIntervalUs = -1;

    private long lastPresentedId = 0L;
    private long lastReportedPresentId = 0L;

    /** 预分配的原生堆数组，避免每帧在 MemoryStack 上分配 ~8KB 缓冲。 */
    private VkLatencyTimingsFrameReportNV.Buffer reportBuffer;

    public NvidiaReflexBackend(VkDevice vkDevice, boolean usePresentId2) {
        this.vkDevice = vkDevice;
        this.usePresentId2 = usePresentId2;
        this.reportBuffer = VkLatencyTimingsFrameReportNV.calloc(MAX_TIMING_REPORTS);
        this.sleepSemaphore = createTimelineSemaphore(vkDevice);
    }

    private static long createTimelineSemaphore(VkDevice device) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSemaphoreTypeCreateInfo typeInfo = VkSemaphoreTypeCreateInfo.calloc(stack)
                    .sType$Default()
                    .semaphoreType(VK12.VK_SEMAPHORE_TYPE_TIMELINE)
                    .initialValue(0L);
            VkSemaphoreCreateInfo createInfo = VkSemaphoreCreateInfo.calloc(stack)
                    .sType$Default()
                    .pNext(typeInfo);
            LongBuffer pSem = stack.callocLong(1);
            int res = VK10.vkCreateSemaphore(device, createInfo, null, pSem);
            if (res != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkCreateSemaphore(timeline) failed: " + res);
            }
            return pSem.get(0);
        }
    }

    @Override
    public String name() {
        return usePresentId2
                ? "NVIDIA Reflex (VK_NV_low_latency2 + present_id2)"
                : "NVIDIA Reflex (VK_NV_low_latency2 + present_id)";
    }

    @Override
    public String displayLabel(boolean boostEnabled, int syncedFpsLimit) {
        String base = boostEnabled ? "NV Reflex+Boost" : "NV Reflex";
        if (syncedFpsLimit > 0) {
            return base + " @" + syncedFpsLimit;
        }
        return base;
    }

    @Override
    public boolean requiresVulkanSwapchain() {
        return true;
    }

    @Override
    public boolean isReady() {
        return swapchain != 0L && sleepSemaphore != 0L;
    }

    @Override
    public void prepareSwapchainCreateInfo(VkSwapchainCreateInfoKHR createInfo, MemoryStack stack) {
        VkSwapchainLatencyCreateInfoNV latencyCreateInfo = VkSwapchainLatencyCreateInfoNV.calloc(stack)
                .sType$Default()
                .pNext(createInfo.pNext())
                .latencyModeEnable(true);
        createInfo.pNext(latencyCreateInfo.address());
        if (usePresentId2) {
            createInfo.flags(createInfo.flags() | KHRPresentId2.VK_SWAPCHAIN_CREATE_PRESENT_ID_2_BIT_KHR);
        }
    }

    @Override
    public void onSwapchainCreated(long swapchain, boolean enabled, boolean boost, int maxFps) {
        synchronized (presentLock) {
            this.swapchain = swapchain;
            this.lastPresentedId = 0L;
            this.lastReportedPresentId = 0L;
            this.appliedMinIntervalUs = -1;
            this.pendingSleepValue = 0L;
            this.pendingSleepStartNs = 0L;
        }
        if (swapchain != 0L) {
            updateSleepMode(enabled, boost, maxFps);
            ReflexClient.LOGGER.info("[Reflex Native] {} bound to swapchain 0x{}",
                    name(), Long.toHexString(swapchain));
        }
    }

    @Override
    public void onSwapchainDestroyed(long swapchain) {
        if (this.swapchain != 0L && (swapchain == 0L || this.swapchain == swapchain)) {
            try {
                if (appliedEnabled) {
                    applySleepMode(false, false, 0);
                }
            } catch (Throwable ignored) {
            }
            synchronized (presentLock) {
                this.swapchain = 0L;
                this.appliedEnabled = false;
                this.appliedBoost = false;
                this.appliedMinIntervalUs = -1;
                this.lastPresentedId = 0L;
                this.pendingSleepValue = 0L;
                this.pendingSleepStartNs = 0L;
            }
        }
    }

    @Override
    public void updateSleepMode(boolean enabled, boolean boost, int maxFps) {
        if (swapchain == 0L) {
            return;
        }
        int minIntervalUs = (enabled && maxFps > 0) ? Math.max(1, 1_000_000 / maxFps) : 0;
        boolean effectiveBoost = enabled && boost;
        if (appliedMinIntervalUs != -1
                && appliedEnabled == enabled
                && appliedBoost == effectiveBoost
                && appliedMinIntervalUs == minIntervalUs) {
            return;
        }
        if (!enabled) {
            this.pendingSleepValue = 0L;
            this.pendingSleepStartNs = 0L;
        }
        applySleepMode(enabled, effectiveBoost, minIntervalUs);
    }

    private void applySleepMode(boolean enabled, boolean boost, int minIntervalUs) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkLatencySleepModeInfoNV info = VkLatencySleepModeInfoNV.calloc(stack)
                    .sType$Default()
                    .lowLatencyMode(enabled)
                    .lowLatencyBoost(boost)
                    .minimumIntervalUs(minIntervalUs);
            int res = NVLowLatency2.vkSetLatencySleepModeNV(vkDevice, swapchain, info);
            if (res != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkSetLatencySleepModeNV failed: " + res);
            }
            this.appliedEnabled = enabled;
            this.appliedBoost = boost;
            this.appliedMinIntervalUs = minIntervalUs;
        }
    }

    private long computeSleepWaitTimeoutNs() {
        int minUs = this.appliedMinIntervalUs;
        return (minUs > 0)
                ? Math.max(SLEEP_WAIT_TIMEOUT_NS, Math.min(1_250_000_000L, minUs * 1_000L + 250_000_000L))
                : SLEEP_WAIT_TIMEOUT_NS;
    }

    @Override
    public long sleep(long frameId) {
        long sc = this.swapchain;
        if (sc == 0L || sleepSemaphore == 0L || !appliedEnabled) {
            return -1L;
        }
        long startNs = System.nanoTime();
        long waitValue = this.pendingSleepValue;
        long totalTimeoutNs = computeSleepWaitTimeoutNs();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (waitValue <= 0L) {
                waitValue = ++sleepSemaphoreValue;
                VkLatencySleepInfoNV sleepInfo = VkLatencySleepInfoNV.calloc(stack)
                        .sType$Default()
                        .signalSemaphore(sleepSemaphore)
                        .value(waitValue);
                int sleepRes = NVLowLatency2.vkLatencySleepNV(vkDevice, sc, sleepInfo);
                if (sleepRes != VK10.VK_SUCCESS) {
                    throw new IllegalStateException("vkLatencySleepNV failed: " + sleepRes);
                }
            } else {
                long alreadyElapsed = Math.max(0L, startNs - this.pendingSleepStartNs);
                totalTimeoutNs = Math.max(1_000_000L, totalTimeoutNs - alreadyElapsed);
            }
            this.pendingSleepValue = 0L;
            this.pendingSleepStartNs = 0L;

            VkSemaphoreWaitInfo waitInfo = VkSemaphoreWaitInfo.calloc(stack)
                    .sType$Default()
                    .flags(0)
                    .semaphoreCount(1)
                    .pSemaphores(stack.longs(sleepSemaphore))
                    .pValues(stack.longs(waitValue));
            int waitRes = VK12.vkWaitSemaphores(vkDevice, waitInfo, totalTimeoutNs);
            if (waitRes != VK10.VK_SUCCESS && waitRes != VK10.VK_TIMEOUT) {
                throw new IllegalStateException("vkWaitSemaphores(reflex) failed: " + waitRes);
            }
        }
        return Math.max(0L, System.nanoTime() - startNs);
    }

    /**
     * 切片式 NVIDIA Reflex 休眠：按 VK_NV_low_latency2 规范每帧只调用一次 {@code vkLatencySleepNV}，
     * 随后按 {@code sliceTimeoutNs} 切片等待 {@code sleepSemaphore}，超时返回 {@link #SLICE_PENDING}，
     * 使 1:1 Frame Warp 模式下主线程在原厂休眠期间仍能持续轮询鼠标与刷新实时相机位姿。
     */
    @Override
    public long pollSlicedSleep(long frameId, long sliceTimeoutNs) {
        long sc = this.swapchain;
        if (sc == 0L || sleepSemaphore == 0L || !appliedEnabled) {
            return -1L;
        }
        long nowNs = System.nanoTime();
        long waitValue = this.pendingSleepValue;
        long totalTimeoutNs = computeSleepWaitTimeoutNs();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (waitValue <= 0L) {
                waitValue = ++sleepSemaphoreValue;
                VkLatencySleepInfoNV sleepInfo = VkLatencySleepInfoNV.calloc(stack)
                        .sType$Default()
                        .signalSemaphore(sleepSemaphore)
                        .value(waitValue);
                int sleepRes = NVLowLatency2.vkLatencySleepNV(vkDevice, sc, sleepInfo);
                if (sleepRes != VK10.VK_SUCCESS) {
                    throw new IllegalStateException("vkLatencySleepNV failed: " + sleepRes);
                }
                this.pendingSleepValue = waitValue;
                this.pendingSleepStartNs = nowNs;
            }
            long elapsedSoFar = Math.max(0L, nowNs - this.pendingSleepStartNs);
            long remainingCap = Math.max(0L, totalTimeoutNs - elapsedSoFar);
            long waitBudget = Math.min(Math.max(0L, sliceTimeoutNs), remainingCap);

            VkSemaphoreWaitInfo waitInfo = VkSemaphoreWaitInfo.calloc(stack)
                    .sType$Default()
                    .flags(0)
                    .semaphoreCount(1)
                    .pSemaphores(stack.longs(sleepSemaphore))
                    .pValues(stack.longs(waitValue));
            int waitRes = VK12.vkWaitSemaphores(vkDevice, waitInfo, waitBudget);
            if (waitRes == VK10.VK_SUCCESS) {
                long totalSlept = Math.max(0L, System.nanoTime() - this.pendingSleepStartNs);
                this.pendingSleepValue = 0L;
                this.pendingSleepStartNs = 0L;
                return totalSlept;
            }
            if (waitRes == VK10.VK_TIMEOUT) {
                long totalElapsed = Math.max(0L, System.nanoTime() - this.pendingSleepStartNs);
                if (totalElapsed >= totalTimeoutNs) {
                    this.pendingSleepValue = 0L;
                    this.pendingSleepStartNs = 0L;
                    return totalElapsed;
                }
                return SLICE_PENDING;
            }
            this.pendingSleepValue = 0L;
            this.pendingSleepStartNs = 0L;
            throw new IllegalStateException("vkWaitSemaphores(reflex-slice) failed: " + waitRes);
        }
    }

    private void setMarker(long frameId, int marker) {
        long sc = this.swapchain;
        if (sc == 0L || frameId <= 0L) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSetLatencyMarkerInfoNV info = VkSetLatencyMarkerInfoNV.calloc(stack)
                    .sType$Default()
                    .presentID(frameId)
                    .marker(marker);
            NVLowLatency2.vkSetLatencyMarkerNV(vkDevice, sc, info);
        }
    }

    @Override
    public void markInputSample(long frameId) {
        setMarker(frameId, NVLowLatency2.VK_LATENCY_MARKER_INPUT_SAMPLE_NV);
    }

    @Override
    public void markSimulationStart(long frameId) {
        setMarker(frameId, NVLowLatency2.VK_LATENCY_MARKER_SIMULATION_START_NV);
    }

    @Override
    public void markSimulationEnd(long frameId) {
        setMarker(frameId, NVLowLatency2.VK_LATENCY_MARKER_SIMULATION_END_NV);
    }

    @Override
    public void markRenderSubmitStart(long frameId) {
        setMarker(frameId, NVLowLatency2.VK_LATENCY_MARKER_RENDERSUBMIT_START_NV);
    }

    @Override
    public void markRenderSubmitEnd(long frameId) {
        setMarker(frameId, NVLowLatency2.VK_LATENCY_MARKER_RENDERSUBMIT_END_NV);
    }

    @Override
    public void markPresentStart(long frameId) {
        setMarker(frameId, NVLowLatency2.VK_LATENCY_MARKER_PRESENT_START_NV);
    }

    @Override
    public void markPresentEnd(long frameId) {
        setMarker(frameId, NVLowLatency2.VK_LATENCY_MARKER_PRESENT_END_NV);
    }

    @Override
    public long beforeQueuePresent(VkPresentInfoKHR presentInfo, long currentFrameId, MemoryStack stack) {
        long oldPNext = presentInfo.pNext();
        synchronized (presentLock) {
            if (this.swapchain == 0L || currentFrameId <= 0L) {
                return oldPNext;
            }
            // VK_KHR_present_id / present_id2 要求同一 swapchain 上的非零 presentId 严格递增；
            // 若加载界面等路径在同一帧号内重复 present，则跳过附加，避免触发验证层错误。
            if (currentFrameId <= lastPresentedId) {
                return oldPNext;
            }
            lastPresentedId = currentFrameId;

            if (usePresentId2) {
                VkPresentId2KHR pid2 = VkPresentId2KHR.calloc(stack)
                        .sType$Default()
                        .pNext(oldPNext)
                        .swapchainCount(1)
                        .pPresentIds(stack.longs(currentFrameId));
                presentInfo.pNext(pid2.address());
            } else {
                VkPresentIdKHR pid = VkPresentIdKHR.calloc(stack)
                        .sType$Default()
                        .pNext(oldPNext)
                        .swapchainCount(1)
                        .pPresentIds(stack.longs(currentFrameId));
                presentInfo.pNext(pid.address());
            }
        }
        return oldPNext;
    }

    @Override
    public void afterQueuePresent(VkPresentInfoKHR presentInfo, long savedPNext) {
        if (presentInfo != null) {
            presentInfo.pNext(savedPNext);
        }
    }

    @Override
    public void onDxgiPresentStart(long currentFrameId) {
        // VK_NV_low_latency2 绑定在 VkSwapchainKHR 上，DXGI 呈现路径不使用它
    }

    @Override
    public NativeFrameTimingReport pollLatestTimingReport() {
        if (swapchain == 0L || reportBuffer == null) {
            return null;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkGetLatencyMarkerInfoNV queryCount = VkGetLatencyMarkerInfoNV.calloc(stack)
                    .sType$Default()
                    .timingCount(0)
                    .pTimings(null);
            NVLowLatency2.vkGetLatencyTimingsNV(vkDevice, swapchain, queryCount);
            int count = Math.min(queryCount.timingCount(), MAX_TIMING_REPORTS);
            if (count <= 0) {
                return null;
            }

            reportBuffer.clear();
            reportBuffer.limit(count);
            for (int i = 0; i < count; i++) {
                VkLatencyTimingsFrameReportNV r = reportBuffer.get(i);
                r.sType$Default();
                r.pNext(0L);
            }

            VkGetLatencyMarkerInfoNV fetch = VkGetLatencyMarkerInfoNV.calloc(stack)
                    .sType$Default()
                    .timingCount(count)
                    .pTimings(reportBuffer);
            NVLowLatency2.vkGetLatencyTimingsNV(vkDevice, swapchain, fetch);
            int written = Math.min(fetch.timingCount(), count);
            if (written <= 0) {
                return null;
            }

            // 按规范 pTimings 从旧到新排列，倒序取最新一帧已完整跑完 GPU 的报告
            for (int i = written - 1; i >= 0; i--) {
                VkLatencyTimingsFrameReportNV r = reportBuffer.get(i);
                long pid = r.presentID();
                if (pid <= lastReportedPresentId) {
                    continue;
                }
                long gpuStartUs = r.gpuRenderStartTimeUs();
                long gpuEndUs = r.gpuRenderEndTimeUs();
                if (gpuStartUs <= 0L || gpuEndUs < gpuStartUs) {
                    continue;
                }
                long inputUs = r.inputSampleTimeUs();
                long simStartUs = r.simStartTimeUs();
                long submitStartUs = r.renderSubmitStartTimeUs();
                if (inputUs <= 0L && simStartUs <= 0L && submitStartUs <= 0L) {
                    continue;
                }

                long prevGpuEndUs = 0L;
                if (i > 0) {
                    VkLatencyTimingsFrameReportNV prev = reportBuffer.get(i - 1);
                    if (prev.presentID() == pid - 1L && prev.gpuRenderEndTimeUs() > 0L) {
                        prevGpuEndUs = prev.gpuRenderEndTimeUs();
                    }
                }

                lastReportedPresentId = pid;
                return new NativeFrameTimingReport(
                        pid,
                        usToNs(inputUs),
                        usToNs(simStartUs),
                        usToNs(r.simEndTimeUs()),
                        usToNs(submitStartUs),
                        usToNs(r.renderSubmitEndTimeUs()),
                        usToNs(r.presentStartTimeUs()),
                        usToNs(r.presentEndTimeUs()),
                        usToNs(r.driverStartTimeUs()),
                        usToNs(r.driverEndTimeUs()),
                        usToNs(r.osRenderQueueStartTimeUs()),
                        usToNs(r.osRenderQueueEndTimeUs()),
                        usToNs(gpuStartUs),
                        usToNs(gpuEndUs),
                        usToNs(prevGpuEndUs)
                );
            }
        }
        return null;
    }

    private static long usToNs(long us) {
        return us > 0L ? us * 1_000L : 0L;
    }

    @Override
    public void close(VkDevice device) {
        this.swapchain = 0L;
        if (this.sleepSemaphore != 0L) {
            try {
                VK10.vkDestroySemaphore(device, this.sleepSemaphore, null);
            } catch (Throwable ignored) {
            }
            this.sleepSemaphore = 0L;
        }
        if (this.reportBuffer != null) {
            try {
                this.reportBuffer.free();
            } catch (Throwable ignored) {
            }
            this.reportBuffer = null;
        }
    }
}
//?}