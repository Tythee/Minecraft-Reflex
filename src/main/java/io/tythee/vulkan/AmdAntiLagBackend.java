package io.tythee.vulkan;

//? if gte_26_2 {
import io.tythee.NativeFrameTimingReport;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.AMDAntiLag;
import org.lwjgl.vulkan.VkAntiLagDataAMD;
import org.lwjgl.vulkan.VkAntiLagPresentationInfoAMD;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;

/**
 * AMD Anti-Lag 2 Vulkan 原生实现（基于 {@code VK_AMD_anti_lag}）。
 *
 * 规范要点:
 *   - 仅依赖 {@code VkDevice}（不绑定 {@code VkSwapchainKHR}），因此即使 26.4 在 Windows 上开启 DXGI Present 也能照常工作。
 *   - 在帧首输入采集前以 {@code VK_ANTI_LAG_STAGE_INPUT_AMD} 调用 {@code vkAntiLagUpdateAMD}，驱动内部执行精确帧步调阻塞；
 *   - 在 {@code vkQueuePresentKHR} 前以相同 {@code frameIndex} 和 {@code VK_ANTI_LAG_STAGE_PRESENT_AMD} 再次调用。
 *   - 扩展规范不提供延迟时间戳回读接口，F3 指标与时间轴继续由 Vulkan Timestamp Query 驱动。
 */
public final class AmdAntiLagBackend implements NativeLatencyBackend {
    private final VkDevice vkDevice;
    private final Object presentLock = new Object();

    private volatile boolean enabled = false;
    private volatile int maxFps = 0;
    private volatile long lastInputFrameIndex = 0L;
    private long lastPresentedFrameIndex = 0L;

    public AmdAntiLagBackend(VkDevice vkDevice) {
        this.vkDevice = vkDevice;
    }

    @Override
    public String name() {
        return "AMD Anti-Lag 2 (VK_AMD_anti_lag)";
    }

    @Override
    public String displayLabel(boolean boostEnabled, int syncedFpsLimit) {
        if (syncedFpsLimit > 0) {
            return "AMD Anti-Lag 2 @" + syncedFpsLimit;
        }
        return "AMD Anti-Lag 2";
    }

    @Override
    public boolean requiresVulkanSwapchain() {
        return false;
    }

    @Override
    public boolean isReady() {
        return vkDevice != null;
    }

    @Override
    public void prepareSwapchainCreateInfo(VkSwapchainCreateInfoKHR createInfo, MemoryStack stack) {
        // VK_AMD_anti_lag 不需要修改 SwapchainCreateInfo
    }

    @Override
    public void onSwapchainCreated(long swapchain, boolean enabled, boolean boost, int maxFps) {
        updateSleepMode(enabled, boost, maxFps);
    }

    @Override
    public void onSwapchainDestroyed(long swapchain) {
        // 无需随 swapchain 清理
    }

    @Override
    public void updateSleepMode(boolean enabled, boolean boost, int maxFps) {
        int clampedFps = (enabled && maxFps > 0) ? maxFps : 0;
        boolean wasEnabled = this.enabled;
        this.enabled = enabled;
        this.maxFps = clampedFps;

        // 从开启切到关闭时显式发一次 MODE_OFF，让驱动立刻停止帧步调控制
        if (wasEnabled && !enabled) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkAntiLagDataAMD data = VkAntiLagDataAMD.calloc(stack)
                        .sType$Default()
                        .mode(AMDAntiLag.VK_ANTI_LAG_MODE_OFF_AMD)
                        .maxFPS(0)
                        .pPresentationInfo(null);
                AMDAntiLag.vkAntiLagUpdateAMD(vkDevice, data);
            }
        }
    }

    @Override
    public long sleep(long frameId) {
        if (!enabled || frameId <= 0L) {
            return -1L;
        }
        long startNs = System.nanoTime();
        lastInputFrameIndex = frameId;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAntiLagPresentationInfoAMD pres = VkAntiLagPresentationInfoAMD.calloc(stack)
                    .sType$Default()
                    .stage(AMDAntiLag.VK_ANTI_LAG_STAGE_INPUT_AMD)
                    .frameIndex(frameId);
            VkAntiLagDataAMD data = VkAntiLagDataAMD.calloc(stack)
                    .sType$Default()
                    .mode(AMDAntiLag.VK_ANTI_LAG_MODE_ON_AMD)
                    .maxFPS(maxFps)
                    .pPresentationInfo(pres);
            AMDAntiLag.vkAntiLagUpdateAMD(vkDevice, data);
        }
        return Math.max(0L, System.nanoTime() - startNs);
    }

    private void notifyPresentStage(long currentFrameId) {
        if (!enabled) {
            return;
        }
        long frameIdx;
        synchronized (presentLock) {
            // 优先使用显式传入的帧号（兼容 1:1 异步重投影线程呈现上一帧时主线程已递增 lastInputFrameIndex）
            frameIdx = (currentFrameId > 0L) ? currentFrameId : lastInputFrameIndex;
            if (frameIdx <= 0L || frameIdx <= lastPresentedFrameIndex) {
                return;
            }
            lastPresentedFrameIndex = frameIdx;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAntiLagPresentationInfoAMD pres = VkAntiLagPresentationInfoAMD.calloc(stack)
                    .sType$Default()
                    .stage(AMDAntiLag.VK_ANTI_LAG_STAGE_PRESENT_AMD)
                    .frameIndex(frameIdx);
            VkAntiLagDataAMD data = VkAntiLagDataAMD.calloc(stack)
                    .sType$Default()
                    .mode(AMDAntiLag.VK_ANTI_LAG_MODE_ON_AMD)
                    .maxFPS(maxFps)
                    .pPresentationInfo(pres);
            AMDAntiLag.vkAntiLagUpdateAMD(vkDevice, data);
        }
    }

    @Override
    public void markInputSample(long frameId) {
    }

    @Override
    public void markSimulationStart(long frameId) {
    }

    @Override
    public void markSimulationEnd(long frameId) {
    }

    @Override
    public void markRenderSubmitStart(long frameId) {
    }

    @Override
    public void markRenderSubmitEnd(long frameId) {
    }

    @Override
    public void markPresentStart(long frameId) {
    }

    @Override
    public void markPresentEnd(long frameId) {
    }

    @Override
    public long beforeQueuePresent(VkPresentInfoKHR presentInfo, long currentFrameId, MemoryStack stack) {
        notifyPresentStage(currentFrameId);
        return presentInfo.pNext();
    }

    @Override
    public void afterQueuePresent(VkPresentInfoKHR presentInfo, long savedPNext) {
    }

    @Override
    public void onDxgiPresentStart(long currentFrameId) {
        notifyPresentStage(currentFrameId);
    }

    @Override
    public NativeFrameTimingReport pollLatestTimingReport() {
        return null;
    }

    @Override
    public void close(VkDevice device) {
        if (enabled) {
            try {
                updateSleepMode(false, false, 0);
            } catch (Throwable ignored) {
            }
        }
    }
}
//?}