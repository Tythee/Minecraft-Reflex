package io.tythee.vulkan;

//? if gte_26_2 {
import io.tythee.NativeFrameTimingReport;
import io.tythee.NativeLatencyBridge;
import io.tythee.ReflexClient;
import io.tythee.config.ModConfig;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.EXTCalibratedTimestamps;
import org.lwjgl.vulkan.KHRCalibratedTimestamps;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VKCapabilitiesDevice;
import org.lwjgl.vulkan.VkCalibratedTimestampInfoKHR;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;

import java.nio.LongBuffer;
import java.util.Locale;

/**
 * Vulkan 原生厂家抗延迟总控（单例，26.2+）。
 *
 * 职责:
 *   1) 在 VulkanDevice 创建时按设备实际启用的扩展能力选择后端（优先 NVIDIA VK_NV_low_latency2，其次 AMD VK_AMD_anti_lag）；
 *   2) 维护 Swapchain / DXGI 呈现路径状态、配置热同步（Reflex 开关、Boost、FPS 上限透传）；
 *   3) 运行期任何原厂 API 抛错或返回非预期错误时自动熔断回退到软件调度器，绝不卡死或崩端；
 *   4) 向 {@link NativeLatencyBridge} 注册钩子，使调度器与 F3 面板无需直接引用 LWJGL Vulkan 类。
 */
public final class VulkanLatencyManager implements NativeLatencyBridge.Hooks {
    public static final VulkanLatencyManager INSTANCE = new VulkanLatencyManager();

    /** Minecraft 帧率滑块 >= 260 代表无限制 (Options.UNLIMITED_FRAMERATE_CUTOFF)。 */
    private static final int MC_UNLIMITED_FPS = 260;

    private volatile VkDevice activeDevice = null;
    private volatile NativeLatencyBackend backend = null;
    private volatile boolean faulted = false;
    private volatile String faultReason = null;
    private volatile boolean dxgiSurfaceActive = false;
    private volatile boolean configDirty = true;

    private volatile long currentFrameId = 0L;
    private volatile int lastSyncedFpsLimit = 0;

    private VulkanLatencyManager() {
    }

    // ==================== 设备与呈现面生命周期（由 Vulkan Mixin 调用） ====================

    public void onDeviceCreated(VkDevice vkDevice, String deviceName) {
        if (vkDevice == null) {
            return;
        }
        onDeviceDestroyed(this.activeDevice);

        this.activeDevice = vkDevice;
        this.faulted = false;
        this.faultReason = null;
        this.dxgiSurfaceActive = false;
        this.configDirty = true;
        this.currentFrameId = 0L;
        this.lastSyncedFpsLimit = 0;

        VKCapabilitiesDevice caps = vkDevice.getCapabilities();
        NativeLatencyBackend chosen = null;

        try {
            boolean hasNv = caps.VK_NV_low_latency2
                    && caps.vkLatencySleepNV != 0L
                    && (caps.VK_KHR_present_id || caps.VK_KHR_present_id2);
            boolean hasAmd = caps.VK_AMD_anti_lag && caps.vkAntiLagUpdateAMD != 0L;

            if (hasNv) {
                boolean usePresentId2 = !caps.VK_KHR_present_id && caps.VK_KHR_present_id2;
                chosen = new NvidiaReflexBackend(vkDevice, usePresentId2);
            } else if (hasAmd) {
                chosen = new AmdAntiLagBackend(vkDevice);
            }
        } catch (Throwable t) {
            ReflexClient.LOGGER.warn("[Reflex Native] 原生低延迟后端初始化失败，已回退软件调度: {}", t.toString());
            chosen = null;
        }

        this.backend = chosen;
        if (chosen != null) {
            NativeLatencyBridge.register(this);
            ReflexClient.LOGGER.info("[Reflex Native] 已探测并挂载 {} | GPU: {}", chosen.name(), deviceName);
        } else {
            NativeLatencyBridge.unregister(this);
            ReflexClient.LOGGER.info(
                    "[Reflex Native] 当前 Vulkan 设备未暴露 VK_NV_low_latency2 / VK_AMD_anti_lag（如 Intel XeLL 暂仅支持 DX12），使用软件帧对齐调度 | GPU: {}",
                    deviceName);
        }
    }

    public void onDeviceDestroyed(VkDevice vkDevice) {
        if (vkDevice == null || (this.activeDevice != null && this.activeDevice != vkDevice)) {
            return;
        }
        NativeLatencyBackend b = this.backend;
        this.backend = null;
        this.activeDevice = null;
        this.dxgiSurfaceActive = false;
        NativeLatencyBridge.unregister(this);
        if (b != null) {
            try {
                b.close(vkDevice);
            } catch (Throwable ignored) {
            }
        }
    }

    public void prepareSwapchainCreateInfo(VkSwapchainCreateInfoKHR createInfo, MemoryStack stack) {
        NativeLatencyBackend b = this.backend;
        if (b == null || faulted) {
            return;
        }
        try {
            b.prepareSwapchainCreateInfo(createInfo, stack);
        } catch (Throwable t) {
            tripFault("prepareSwapchainCreateInfo", t);
        }
    }

    public void onSwapchainCreated(VkDevice device, long swapchain) {
        NativeLatencyBackend b = this.backend;
        if (b == null || faulted || device != this.activeDevice) {
            return;
        }
        this.dxgiSurfaceActive = false;
        try {
            boolean enabled = shouldDriverPace();
            int fpsLimit = resolveNativeFpsLimit();
            this.lastSyncedFpsLimit = fpsLimit;
            b.onSwapchainCreated(swapchain, enabled, ModConfig.INSTANCE.isLowLatencyBoost(), fpsLimit);
            this.configDirty = false;
        } catch (Throwable t) {
            tripFault("onSwapchainCreated", t);
        }
    }

    public void onSwapchainDestroyed(long swapchain) {
        NativeLatencyBackend b = this.backend;
        if (b == null) {
            return;
        }
        try {
            b.onSwapchainDestroyed(swapchain);
        } catch (Throwable ignored) {
        }
    }

    /** 26.4 Windows 实验性 DXGI Present 路径激活时回调。 */
    public void onDxgiSurfaceActive() {
        this.dxgiSurfaceActive = true;
        NativeLatencyBackend b = this.backend;
        if (b != null && !faulted) {
            if (b.requiresVulkanSwapchain()) {
                ReflexClient.LOGGER.info(
                        "[Reflex Native] 检测到 26.4 实验性 DXGI Present 模式，{} 需要 Vulkan Swapchain，已自动回退软件调度（在视频设置中关闭 DXGI Present 即可启用原厂模式）",
                        b.name());
            } else {
                try {
                    int fpsLimit = resolveNativeFpsLimit();
                    this.lastSyncedFpsLimit = fpsLimit;
                    b.updateSleepMode(shouldDriverPace(), ModConfig.INSTANCE.isLowLatencyBoost(), fpsLimit);
                    this.configDirty = false;
                } catch (Throwable t) {
                    tripFault("onDxgiSurfaceActive", t);
                }
            }
        }
    }

    public long beforeQueuePresent(VkPresentInfoKHR presentInfo, MemoryStack stack) {
        long oldPNext = presentInfo.pNext();
        NativeLatencyBackend b = this.backend;
        if (b == null || faulted || !b.isReady()) {
            return oldPNext;
        }
        try {
            syncModeIfNeeded(b);
            return b.beforeQueuePresent(presentInfo, currentFrameId, stack);
        } catch (Throwable t) {
            tripFault("beforeQueuePresent", t);
            return oldPNext;
        }
    }

    public void afterQueuePresent(VkPresentInfoKHR presentInfo, long savedPNext) {
        NativeLatencyBackend b = this.backend;
        if (b == null) {
            return;
        }
        try {
            b.afterQueuePresent(presentInfo, savedPNext);
        } catch (Throwable ignored) {
        }
    }

    public void onDxgiPresentStart() {
        NativeLatencyBackend b = this.backend;
        if (b == null || faulted || !b.isReady() || b.requiresVulkanSwapchain()) {
            return;
        }
        try {
            syncModeIfNeeded(b);
            b.onDxgiPresentStart(currentFrameId);
        } catch (Throwable t) {
            tripFault("onDxgiPresentStart", t);
        }
    }

    /**
     * 零阻塞跨平台 Vulkan GPU->系统时钟偏移校准（26.2+ 全部 Vulkan 设备通用，不依赖原厂抗延迟扩展）。
     *
     * <p>为什么不直接依赖 MC 26.3/26.4 RenderPearl 的 {@code VulkanDevice#getTimestampCalibrationOffset()}:
     * 原版实现在启用 {@code VK_EXT_calibrated_timestamps} 时硬编码请求了 POSIX 专属的
     * {@code VK_TIME_DOMAIN_CLOCK_MONOTONIC_EXT (1)} 且丢弃了 {@code VkResult} 返回码，
     * 在 Windows 上该调用失败导致 CPU 侧读数为 0、返回偏移退化为 {@code -gpuNow}，
     * 使换算出的 GPU 完成时刻落到 0 附近并触发样本 100% 丢弃。</p>
     *
     * <p>此处仅请求单域 {@code VK_TIME_DOMAIN_DEVICE_EXT (0)} 立即读取当前 GPU 时钟，
     * 校验 {@code VK_SUCCESS} 与非零读数后，与调用前后 {@code System.nanoTime()} 中点做差，
     * Windows / Linux / macOS 统一生效且无管线停顿。</p>
     *
     * @param timestampPeriod {@code DeviceInfo.timestampPeriod()}（ns/tick）
     * @return {@code System.nanoTime() - gpuNowNs}；扩展不可用或调用失败返回 {@link Long#MIN_VALUE}
     */
    public long calibrateGpuToSystemOffset(float timestampPeriod) {
        VkDevice dev = this.activeDevice;
        if (dev == null) {
            return Long.MIN_VALUE;
        }
        try {
            VKCapabilitiesDevice caps = dev.getCapabilities();
            boolean useKhr = caps.vkGetCalibratedTimestampsKHR != 0L;
            boolean useExt = !useKhr && caps.vkGetCalibratedTimestampsEXT != 0L;
            if (!useKhr && !useExt) {
                return Long.MIN_VALUE;
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkCalibratedTimestampInfoKHR.Buffer infos = VkCalibratedTimestampInfoKHR.calloc(1, stack);
                infos.get(0)
                        .sType$Default()
                        .timeDomain(EXTCalibratedTimestamps.VK_TIME_DOMAIN_DEVICE_EXT);
                LongBuffer pTimestamps = stack.callocLong(1);
                LongBuffer pMaxDeviation = stack.callocLong(1);

                long tBefore = System.nanoTime();
                int res = useKhr
                        ? KHRCalibratedTimestamps.vkGetCalibratedTimestampsKHR(dev, infos, pTimestamps, pMaxDeviation)
                        : EXTCalibratedTimestamps.vkGetCalibratedTimestampsEXT(dev, infos, pTimestamps, pMaxDeviation);
                long tAfter = System.nanoTime();

                if (res != VK10.VK_SUCCESS) {
                    return Long.MIN_VALUE;
                }
                long rawGpu = pTimestamps.get(0);
                if (rawGpu == 0L) {
                    return Long.MIN_VALUE;
                }
                long gpuNs = (timestampPeriod == 1.0f)
                        ? rawGpu
                        : Math.round(rawGpu * (double) timestampPeriod);
                long cpuMid = tBefore + ((tAfter - tBefore) >>> 1);
                return cpuMid - gpuNs;
            }
        } catch (Throwable ignored) {
            return Long.MIN_VALUE;
        }
    }

    // ==================== NativeLatencyBridge.Hooks 实现 ====================

    private boolean shouldDriverPace() {
        return ModConfig.INSTANCE.isReflexEnabled() && !ModConfig.INSTANCE.isSoftwareBackendForced();
    }

    private int resolveNativeFpsLimit() {
        if (!ModConfig.INSTANCE.isSyncNativeFpsLimit()) {
            return 0;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getFramerateLimitTracker() == null) {
                return 0;
            }
            int limit = mc.getFramerateLimitTracker().getFramerateLimit();
            if (limit > 0 && limit < MC_UNLIMITED_FPS) {
                return limit;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private void syncModeIfNeeded(NativeLatencyBackend b) {
        boolean enabled = shouldDriverPace();
        int fpsLimit = resolveNativeFpsLimit();
        if (configDirty || fpsLimit != lastSyncedFpsLimit) {
            this.lastSyncedFpsLimit = fpsLimit;
            this.configDirty = false;
            b.updateSleepMode(enabled, ModConfig.INSTANCE.isLowLatencyBoost(), fpsLimit);
        }
    }

    private void tripFault(String stage, Throwable t) {
        if (!this.faulted) {
            this.faulted = true;
            this.faultReason = stage + ": " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
            ReflexClient.LOGGER.warn(
                    "[Reflex Native] 原厂抗延迟调用异常（{}），已自动熔断并回退到软件调度器: {}",
                    stage, t.toString());
        }
    }

    @Override
    public boolean isNativeReady() {
        NativeLatencyBackend b = this.backend;
        if (b == null || faulted) {
            return false;
        }
        if (dxgiSurfaceActive && b.requiresVulkanSwapchain()) {
            return false;
        }
        return b.isReady();
    }

    @Override
    public long sleep(long frameId) {
        NativeLatencyBackend b = this.backend;
        if (b == null || faulted || !isNativeReady()) {
            return -1L;
        }
        this.currentFrameId = frameId;
        try {
            syncModeIfNeeded(b);
            if (!shouldDriverPace()) {
                return -1L;
            }
            return b.sleep(frameId);
        } catch (Throwable t) {
            tripFault("sleep", t);
            return -1L;
        }
    }

    @Override
    public void markInputSample(long frameId) {
        NativeLatencyBackend b = this.backend;
        if (b == null || faulted || !isNativeReady()) {
            return;
        }
        this.currentFrameId = frameId;
        try {
            syncModeIfNeeded(b);
            b.markInputSample(frameId);
        } catch (Throwable t) {
            tripFault("markInputSample", t);
        }
    }

    @Override
    public void markSimulationStart(long frameId) {
        NativeLatencyBackend b = this.backend;
        if (b == null || faulted || !isNativeReady()) {
            return;
        }
        try {
            b.markSimulationStart(frameId);
        } catch (Throwable t) {
            tripFault("markSimulationStart", t);
        }
    }

    @Override
    public void markSimulationEnd(long frameId) {
        NativeLatencyBackend b = this.backend;
        if (b == null || faulted || !isNativeReady()) {
            return;
        }
        try {
            b.markSimulationEnd(frameId);
        } catch (Throwable t) {
            tripFault("markSimulationEnd", t);
        }
    }

    @Override
    public void markRenderSubmitStart(long frameId) {
        NativeLatencyBackend b = this.backend;
        if (b == null || faulted || !isNativeReady()) {
            return;
        }
        try {
            b.markRenderSubmitStart(frameId);
        } catch (Throwable t) {
            tripFault("markRenderSubmitStart", t);
        }
    }

    @Override
    public void markRenderSubmitEnd(long frameId) {
        NativeLatencyBackend b = this.backend;
        if (b == null || faulted || !isNativeReady()) {
            return;
        }
        try {
            b.markRenderSubmitEnd(frameId);
        } catch (Throwable t) {
            tripFault("markRenderSubmitEnd", t);
        }
    }

    @Override
    public void markPresentStart(long frameId) {
        NativeLatencyBackend b = this.backend;
        if (b == null || faulted || !isNativeReady()) {
            return;
        }
        try {
            b.markPresentStart(frameId);
        } catch (Throwable t) {
            tripFault("markPresentStart", t);
        }
    }

    @Override
    public void markPresentEnd(long frameId) {
        NativeLatencyBackend b = this.backend;
        if (b == null || faulted || !isNativeReady()) {
            return;
        }
        try {
            b.markPresentEnd(frameId);
        } catch (Throwable t) {
            tripFault("markPresentEnd", t);
        }
    }

    @Override
    public NativeFrameTimingReport pollLatestTimingReport() {
        NativeLatencyBackend b = this.backend;
        if (b == null || faulted || !isNativeReady()) {
            return null;
        }
        try {
            return b.pollLatestTimingReport();
        } catch (Throwable t) {
            tripFault("pollLatestTimingReport", t);
            return null;
        }
    }

    @Override
    public void onConfigChanged() {
        this.configDirty = true;
    }

    @Override
    public String getActiveBackendLabel() {
        NativeLatencyBackend b = this.backend;
        if (b == null || !isNativeReady()) {
            return null;
        }
        return b.displayLabel(ModConfig.INSTANCE.isLowLatencyBoost(), lastSyncedFpsLimit);
    }

    @Override
    public String getStatusNoticeForF3() {
        NativeLatencyBackend b = this.backend;
        if (b == null) {
            return null;
        }
        if (faulted) {
            return "§6[Reflex Native] §c原厂模式已熔断回退软件 §7(" + faultReason + ")";
        }
        if (dxgiSurfaceActive && b.requiresVulkanSwapchain() && !ModConfig.INSTANCE.isSoftwareBackendForced()) {
            return "§6[Reflex Native] §eDXGI Present 已开启，原厂 Reflex 已回退软件 §7(关闭 DXGI Present 即可启用)";
        }
        return null;
    }

    @Override
    public String getInternalsTag() {
        NativeLatencyBackend b = this.backend;
        if (b == null) {
            return "backend:software";
        }
        if (faulted) {
            return "backend:software(native-fault:" + faultReason + ")";
        }
        if (ModConfig.INSTANCE.isSoftwareBackendForced()) {
            return "backend:software(forced)";
        }
        if (dxgiSurfaceActive && b.requiresVulkanSwapchain()) {
            return "backend:software(dxgi-present)";
        }
        if (!b.isReady()) {
            return "backend:software(native-not-ready)";
        }
        return String.format(Locale.ROOT, "backend:native[%s]",
                b.displayLabel(ModConfig.INSTANCE.isLowLatencyBoost(), lastSyncedFpsLimit));
    }
}
//?}