package io.tythee.vulkan;

//? if gte_26_2 {
import io.tythee.GpuClockCalibrator;
import io.tythee.NativeFrameTimingReport;
import io.tythee.NativeLatencyBridge;
import io.tythee.PresentWaitPolicy;
import io.tythee.ReflexClient;
import io.tythee.VulkanSoftwareBridge;
import io.tythee.config.ModConfig;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.EXTCalibratedTimestamps;
import org.lwjgl.vulkan.KHRCalibratedTimestamps;
import org.lwjgl.vulkan.KHRPresentId;
import org.lwjgl.vulkan.KHRPresentWait;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VKCapabilitiesDevice;
import org.lwjgl.vulkan.VkCalibratedTimestampInfoKHR;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPresentIdKHR;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.Locale;

/**
 * Vulkan 低延迟总控（单例，26.2+）。
 *
 * 职责:
 *   1) 在 VulkanDevice 创建时按设备实际启用的扩展能力选择原生厂家后端（优先 NVIDIA VK_NV_low_latency2，其次 AMD VK_AMD_anti_lag）；
 *   2) 维护 Swapchain / DXGI 呈现路径状态、配置热同步（Reflex 开关、Boost、FPS 上限透传）；
 *   3) 为所有 Vulkan 设备（N/A/I 通用）提供软件调度增强：
 *      - {@code VK_KHR_present_wait} 固定刷新率 V-Sync 队列深度控制（带重载退让与超时熔断）；
 *      - {@code VulkanCommandEncoder#submitSemaphore}（Timeline Semaphore）硬件中断唤醒替代 1ms 轮询；
 *   4) 运行期任何原厂 API 抛错或返回非预期错误时自动熔断回退到软件调度器，绝不卡死或崩端；
 *   5) 向 {@link NativeLatencyBridge} 与 {@link VulkanSoftwareBridge} 注册钩子，使调度器与 F3 面板无需直接引用 LWJGL Vulkan 类。
 */
public final class VulkanLatencyManager implements NativeLatencyBridge.Hooks, VulkanSoftwareBridge.Hooks {
    public static final VulkanLatencyManager INSTANCE = new VulkanLatencyManager();

    /** Minecraft 帧率滑块 >= 260 代表无限制 (Options.UNLIMITED_FRAMERATE_CUTOFF)。 */
    private static final int MC_UNLIMITED_FPS = 260;

    private volatile VkDevice activeDevice = null;
    private volatile NativeLatencyBackend backend = null;
    private volatile boolean faulted = false;
    private volatile String faultReason = null;
    private volatile boolean dxgiSurfaceActive = false;
    private volatile boolean asyncWarpActive = false;
    private volatile boolean yieldedToSr = false;
    private volatile boolean configDirty = true;

    private volatile long currentFrameId = 0L;
    private volatile int lastSyncedFpsLimit = 0;

    // 跨厂商通用 Vulkan 软件增强状态 (VK_KHR_present_wait + submitSemaphore)
    private volatile long activeSwapchain = 0L;
    private volatile int activePresentMode = -1;
    private volatile boolean presentWaitSupported = false;
    private long swapchainLastPresentId = 0L;
    private long inflightPresentId = 0L;
    private long inflightSyncFrameId = 0L;
    private volatile long lastSubmittedPresentId = 0L;
    private final PresentWaitPolicy presentWaitPolicy = new PresentWaitPolicy();
    private final PresentWaitObserver presentWaitObserver = new PresentWaitObserver();
    private final Object presentIdLock = new Object();

    private volatile Object activeDeviceOwner = null;
    private volatile Object submitSemaphoreOwner = null;
    private volatile long submitSemaphore = 0L;
    private volatile boolean submitSemaphoreFaulted = false;

    private VulkanLatencyManager() {
    }

    // ==================== 设备与呈现面生命周期（由 Vulkan Mixin 调用） ====================

    public void onDeviceCreated(Object deviceOwner, VkDevice vkDevice, String deviceName) {
        if (vkDevice == null) {
            return;
        }
        onDeviceDestroyed(this.activeDeviceOwner, this.activeDevice);
        this.activeDeviceOwner = deviceOwner;

        this.activeDevice = vkDevice;
        this.faulted = false;
        this.faultReason = null;
        this.dxgiSurfaceActive = false;
        this.asyncWarpActive = false;
        this.yieldedToSr = false;
        this.configDirty = true;
        this.currentFrameId = 0L;
        this.lastSyncedFpsLimit = 0;
        this.activeSwapchain = 0L;
        this.activePresentMode = -1;
        this.swapchainLastPresentId = 0L;
        this.inflightPresentId = 0L;
        this.lastSubmittedPresentId = 0L;
        this.presentWaitPolicy.resetAll();
        this.submitSemaphoreFaulted = false;

        VKCapabilitiesDevice caps = vkDevice.getCapabilities();
        this.presentWaitSupported = caps.VK_KHR_present_id
                && caps.VK_KHR_present_wait
                && caps.vkWaitForPresentKHR != 0L;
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
        VulkanSoftwareBridge.register(this);
        if (chosen != null) {
            NativeLatencyBridge.register(this);
            ReflexClient.LOGGER.info("[Reflex Native] 已探测并挂载 {} | PresentWait: {} | GPU: {}",
                    chosen.name(), presentWaitSupported ? "ON" : "OFF", deviceName);
        } else {
            NativeLatencyBridge.unregister(this);
            ReflexClient.LOGGER.info(
                    "[Reflex Native] 当前 Vulkan 设备未暴露 VK_NV_low_latency2 / VK_AMD_anti_lag（如 Intel XeLL 暂仅支持 DX12），使用软件帧对齐调度 | PresentWait: {} | GPU: {}",
                    presentWaitSupported ? "ON" : "OFF", deviceName);
        }
    }

    public void onDeviceDestroyed(Object deviceOwner, VkDevice vkDevice) {
        if (vkDevice == null || (this.activeDevice != null && this.activeDevice != vkDevice)) {
            return;
        }
        NativeLatencyBackend b = this.backend;
        this.presentWaitObserver.onDeviceDestroyed(vkDevice);
        this.backend = null;
        this.activeDevice = null;
        this.activeDeviceOwner = null;
        this.dxgiSurfaceActive = false;
        this.asyncWarpActive = false;
        this.yieldedToSr = false;
        this.activeSwapchain = 0L;
        this.activePresentMode = -1;
        this.presentWaitSupported = false;
        this.swapchainLastPresentId = 0L;
        this.inflightPresentId = 0L;
        this.lastSubmittedPresentId = 0L;
        // 仅清理属于被销毁设备的 submitSemaphore，避免重建设备时新 VulkanCommandEncoder 先于 onDeviceCreated 注册的句柄被误清
        if (deviceOwner == null || this.submitSemaphoreOwner == deviceOwner) {
            this.submitSemaphore = 0L;
            this.submitSemaphoreOwner = null;
            this.submitSemaphoreFaulted = false;
        }
        this.presentWaitPolicy.resetAll();
        NativeLatencyBridge.unregister(this);
        VulkanSoftwareBridge.unregister(this);
        if (b != null) {
            try {
                b.close(vkDevice);
            } catch (Throwable ignored) {
            }
        }
    }

    public void registerSubmitSemaphore(Object deviceOwner, long semaphoreHandle) {
        if (semaphoreHandle != 0L) {
            this.submitSemaphoreOwner = deviceOwner;
            this.submitSemaphore = semaphoreHandle;
            this.submitSemaphoreFaulted = false;
        }
    }

    public void unregisterSubmitSemaphore(Object deviceOwner, long semaphoreHandle) {
        if (this.submitSemaphore == semaphoreHandle
                && (deviceOwner == null || this.submitSemaphoreOwner == deviceOwner)) {
            this.submitSemaphore = 0L;
            this.submitSemaphoreOwner = null;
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

    public void onSwapchainCreated(VkDevice device, long swapchain, int presentMode) {
        if (device != this.activeDevice) {
            return;
        }
        this.dxgiSurfaceActive = false;
        this.activeSwapchain = swapchain;
        this.activePresentMode = presentMode;
        synchronized (presentIdLock) {
            this.swapchainLastPresentId = 0L;
            this.inflightPresentId = 0L;
            this.inflightSyncFrameId = 0L;
        }
        this.lastSubmittedPresentId = 0L;
        this.presentWaitPolicy.resetForSwapchainChange();
        if (this.presentWaitSupported && swapchain != 0L) {
            int imageCount = querySwapchainImageCount(device, swapchain);
            this.presentWaitObserver.onSwapchainCreated(device, swapchain, imageCount);
        } else {
            this.presentWaitObserver.onSwapchainDestroyed(0L);
        }

        NativeLatencyBackend b = this.backend;
        if (b == null || faulted) {
            return;
        }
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
        this.presentWaitObserver.onSwapchainDestroyed(swapchain);
        if (this.activeSwapchain != 0L && (swapchain == 0L || this.activeSwapchain == swapchain)) {
            this.activeSwapchain = 0L;
            this.activePresentMode = -1;
            synchronized (presentIdLock) {
                this.swapchainLastPresentId = 0L;
                this.inflightPresentId = 0L;
                this.inflightSyncFrameId = 0L;
            }
            this.lastSubmittedPresentId = 0L;
            this.presentWaitPolicy.resetForSwapchainChange();
        }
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
        this.presentWaitObserver.onSwapchainDestroyed(0L);
        this.dxgiSurfaceActive = true;
        this.activeSwapchain = 0L;
        this.activePresentMode = -1;
        this.lastSubmittedPresentId = 0L;
        this.presentWaitPolicy.resetForSwapchainChange();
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

    private static int querySwapchainImageCount(VkDevice device, long swapchain) {
        if (device == null || swapchain == 0L) {
            return 0;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer pCount = stack.mallocInt(1);
            int res = KHRSwapchain.vkGetSwapchainImagesKHR(device, swapchain, pCount, null);
            if (res == VK10.VK_SUCCESS) {
                int count = pCount.get(0);
                if (count > 0) {
                    return count;
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private boolean isFifoPresentMode() {
        return activePresentMode == KHRSurface.VK_PRESENT_MODE_FIFO_KHR
                || activePresentMode == KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR;
    }

    public long beforeQueuePresent(VkPresentInfoKHR presentInfo, MemoryStack stack) {
        long oldPNext = presentInfo.pNext();
        long frameIdSnap = this.currentFrameId;
        this.inflightPresentId = 0L;
        this.inflightSyncFrameId = 0L;
        boolean presentIdAttachedByBackend = false;

        NativeLatencyBackend b = this.backend;
        boolean srYield = checkAndTrackSrLatencyYield();
        if (b != null && !faulted && !srYield && b.isReady()) {
            try {
                syncModeIfNeeded(b);
                b.beforeQueuePresent(presentInfo, frameIdSnap, stack);
                presentIdAttachedByBackend = (presentInfo.pNext() != oldPNext);
                if (presentIdAttachedByBackend && frameIdSnap > 0L) {
                    synchronized (presentIdLock) {
                        if (frameIdSnap > swapchainLastPresentId) {
                            swapchainLastPresentId = frameIdSnap;
                            inflightPresentId = frameIdSnap;
                            inflightSyncFrameId = frameIdSnap;
                        }
                    }
                }
            } catch (Throwable t) {
                tripFault("beforeQueuePresent", t);
                presentInfo.pNext(oldPNext);
                presentIdAttachedByBackend = false;
                inflightPresentId = 0L;
                inflightSyncFrameId = 0L;
            }
        }

        // 若未由原生后端挂载 VkPresentIdKHR（例如 Intel / AMD / 原厂未就绪或熔断），且设备支持 present_wait，
        // 为 FIFO Swapchain 挂载严格递增的 VkPresentIdKHR，供队列深度控制与 PresentWaitObserver 实测上屏等待。
        if (!presentIdAttachedByBackend
                && presentWaitSupported
                && activeSwapchain != 0L
                && isFifoPresentMode()) {
            long pidVal;
            synchronized (presentIdLock) {
                pidVal = Math.max(frameIdSnap, swapchainLastPresentId + 1L);
                swapchainLastPresentId = pidVal;
                inflightPresentId = pidVal;
                inflightSyncFrameId = frameIdSnap;
            }
            VkPresentIdKHR pid = VkPresentIdKHR.calloc(stack)
                    .sType$Default()
                    .pNext(presentInfo.pNext())
                    .swapchainCount(1)
                    .pPresentIds(stack.longs(pidVal));
            presentInfo.pNext(pid.address());
        }
        return oldPNext;
    }

    public void afterQueuePresent(VkPresentInfoKHR presentInfo, long savedPNext, int presentResult) {
        NativeLatencyBackend b = this.backend;
        if (b != null) {
            try {
                b.afterQueuePresent(presentInfo, savedPNext);
            } catch (Throwable ignored) {
            }
        }
        if (presentInfo != null) {
            presentInfo.pNext(savedPNext);
        }
        long submitted = this.inflightPresentId;
        long syncFid = this.inflightSyncFrameId;
        this.inflightPresentId = 0L;
        this.inflightSyncFrameId = 0L;
        if (presentResult == VK10.VK_SUCCESS || presentResult == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
            if (submitted > 0L) {
                this.lastSubmittedPresentId = submitted;
            }
            boolean observeSyncHw = submitted > 0L
                    && presentWaitSupported
                    && activeSwapchain != 0L
                    && isFifoPresentMode()
                    && !dxgiSurfaceActive
                    && !ModConfig.INSTANCE.isVrrAutoFpsCap();
            if (observeSyncHw) {
                this.presentWaitObserver.recordPresented(
                        activeSwapchain, submitted, syncFid, 0L);
            } else {
                this.presentWaitObserver.cancelIfActive();
            }
        } else if (presentResult == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR
                || presentResult == KHRSurface.VK_ERROR_SURFACE_LOST_KHR) {
            this.lastSubmittedPresentId = 0L;
            this.presentWaitPolicy.recordWaitResult(PresentWaitPolicy.WaitOutcome.OUT_OF_DATE, null);
            this.presentWaitObserver.cancelPendingObservations();
        }
    }

    public void onDxgiPresentStart() {
        if (checkAndTrackSrLatencyYield()) {
            return;
        }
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
     * <p>此处仅请求单域 {@code VK_TIME_DOMAIN_DEVICE_EXT (0)}，通过 {@link GpuClockCalibrator#sampleMinBracket}
     * 连续采样 {@value GpuClockCalibrator#DEFAULT_PROBE_COUNT} 次并择取 {@code tAfter - tBefore} 最窄的一次
     * 计算中点偏移，Windows / Linux / macOS 统一生效，无管线停顿且天然过滤单次 OS 调度抢占噪声。</p>
     *
     * @param timestampPeriod     {@code DeviceInfo.timestampPeriod()}（ns/tick）
     * @param outOffsetAndBracket 可选长度 >= 2 输出数组：{@code [0]=offsetNs, [1]=bracketNs}
     * @return {@code System.nanoTime() - gpuNowNs}；扩展不可用或调用失败返回 {@link Long#MIN_VALUE}
     */
    public long calibrateGpuToSystemOffset(float timestampPeriod, long[] outOffsetAndBracket) {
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
                long[] resBuf = (outOffsetAndBracket != null && outOffsetAndBracket.length >= 2)
                        ? outOffsetAndBracket
                        : new long[2];
                boolean ok = GpuClockCalibrator.sampleMinBracket(() -> {
                    int res = useKhr
                            ? KHRCalibratedTimestamps.vkGetCalibratedTimestampsKHR(dev, infos, pTimestamps, pMaxDeviation)
                            : EXTCalibratedTimestamps.vkGetCalibratedTimestampsEXT(dev, infos, pTimestamps, pMaxDeviation);
                    if (res != VK10.VK_SUCCESS) {
                        return Long.MIN_VALUE;
                    }
                    long rawGpu = pTimestamps.get(0);
                    if (rawGpu == 0L) {
                        return Long.MIN_VALUE;
                    }
                    return (timestampPeriod == 1.0f)
                            ? rawGpu
                            : Math.round(rawGpu * (double) timestampPeriod);
                }, GpuClockCalibrator.DEFAULT_PROBE_COUNT, resBuf);
                return ok ? resBuf[0] : Long.MIN_VALUE;
            }
        } catch (Throwable ignored) {
            return Long.MIN_VALUE;
        }
    }

    /** 兼容旧单参数签名。 */
    public long calibrateGpuToSystemOffset(float timestampPeriod) {
        return calibrateGpuToSystemOffset(timestampPeriod, null);
    }

    /**
     * 26.4 解耦异步 Frame Warp 启停通知：
     * <ul>
     *   <li>开启时：显式通知原生驱动关闭低延迟休眠态（NVIDIA {@code lowLatencyMode=false} / AMD {@code MODE_OFF}），
     *       避免 Swapchain 由独立接收器线程呈现时驱动侧残留未配对的 {@code vkLatencySleepNV} / Anti-Lag 状态机；</li>
     *   <li>关闭时：标记配置脏位，回到常规渲染路径后自动无缝恢复原厂 Reflex / Anti-Lag 2 调度。</li>
     * </ul>
     */
    public void setAsyncWarpActive(boolean active) {
        if (this.asyncWarpActive == active) {
            return;
        }
        this.asyncWarpActive = active;
        this.configDirty = true;
        if (checkAndTrackSrLatencyYield()) {
            return;
        }
        NativeLatencyBackend b = this.backend;
        if (b != null && !faulted && b.isReady()) {
            try {
                syncModeIfNeeded(b);
            } catch (Throwable t) {
                tripFault("setAsyncWarpActive", t);
            }
        }
    }

    public boolean isAsyncWarpActive() {
        return this.asyncWarpActive;
    }

    // ==================== NativeLatencyBridge.Hooks 实现 ====================

    private boolean checkAndTrackSrLatencyYield() {
        boolean yield = io.tythee.compat.SuperResolutionBridge.shouldYieldLatencyPacing()
                || io.tythee.compat.GgtuBridge.shouldYieldLatencyPacing();
        if (this.yieldedToSr != yield) {
            this.yieldedToSr = yield;
            if (!yield) {
                // SuperResolution / GGTU 退出低延迟或帧生成接管后，标记配置脏位以便下一帧自动恢复原厂状态机
                this.configDirty = true;
            }
        }
        return yield;
    }

    private boolean shouldDriverPace() {
        return ModConfig.INSTANCE.isReflexEnabled()
                && !ModConfig.INSTANCE.isSoftwareBackendForced()
                && !this.asyncWarpActive
                && !checkAndTrackSrLatencyYield();
    }

    private int resolveNativeFpsLimit() {
        if (!ModConfig.INSTANCE.isSyncNativeFpsLimit()) {
            return 0;
        }
        try {
            int resolved = ReflexClient.getScheduler().getResolvedNativeFpsLimit();
            if (resolved >= 0) {
                return resolved;
            }
        } catch (Throwable ignored) {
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
        if (this.asyncWarpActive || checkAndTrackSrLatencyYield()) {
            return false;
        }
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
    public long pollSlicedSleep(long frameId, long sliceTimeoutNs) {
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
            long res = b.pollSlicedSleep(frameId, sliceTimeoutNs);
            return (res == NativeLatencyBackend.SLICE_PENDING) ? NativeLatencyBridge.SLICE_PENDING : res;
        } catch (Throwable t) {
            tripFault("pollSlicedSleep", t);
            return -1L;
        }
    }

    /**
     * 供 26.4 异步重投影接收器线程在 {@code vkQueuePresentKHR} 前：
     * 1) 1:1 原厂模式下补齐 {@code PRESENT_START} 与原生 {@code VkPresentIdKHR}；
     * 2) 当需要实测真实上屏等待（FIFO 或无丢帧 MAILBOX+VBlank）且设备支持 {@code VK_KHR_present_wait} 时，
     *    若原生后端未挂载则分配严格递增的 {@code VkPresentIdKHR} 并写入 {@code outPresentId[0]}。
     */
    public long beforeAsyncQueuePresent(
            long frameId,
            boolean observeScanoutWait,
            VkPresentInfoKHR presentInfo,
            MemoryStack stack,
            long[] outPresentId) {
        long oldPNext = presentInfo.pNext();
        if (outPresentId != null && outPresentId.length > 0) {
            outPresentId[0] = 0L;
        }
        boolean attachedByBackend = false;
        if (frameId > 0L && !this.asyncWarpActive) {
            NativeLatencyBackend b = this.backend;
            if (b != null && !faulted && isNativeReady()) {
                try {
                    b.markPresentStart(frameId);
                    b.beforeQueuePresent(presentInfo, frameId, stack);
                    attachedByBackend = (presentInfo.pNext() != oldPNext);
                    if (attachedByBackend) {
                        synchronized (presentIdLock) {
                            if (frameId > swapchainLastPresentId) {
                                swapchainLastPresentId = frameId;
                            }
                        }
                        if (outPresentId != null && outPresentId.length > 0) {
                            outPresentId[0] = frameId;
                        }
                    }
                } catch (Throwable t) {
                    tripFault("beforeAsyncQueuePresent", t);
                    presentInfo.pNext(oldPNext);
                    attachedByBackend = false;
                }
            }
        }
        if (!attachedByBackend && observeScanoutWait && presentWaitSupported && activeSwapchain != 0L) {
            long pidVal;
            synchronized (presentIdLock) {
                pidVal = Math.max(frameId, swapchainLastPresentId + 1L);
                swapchainLastPresentId = pidVal;
            }
            VkPresentIdKHR pid = VkPresentIdKHR.calloc(stack)
                    .sType$Default()
                    .pNext(presentInfo.pNext())
                    .swapchainCount(1)
                    .pPresentIds(stack.longs(pidVal));
            presentInfo.pNext(pid.address());
            if (outPresentId != null && outPresentId.length > 0) {
                outPresentId[0] = pidVal;
            }
        }
        return oldPNext;
    }

    /** 兼容旧签名。 */
    public long beforeAsyncQueuePresent(long frameId, VkPresentInfoKHR presentInfo, MemoryStack stack) {
        return beforeAsyncQueuePresent(frameId, false, presentInfo, stack, null);
    }

    /**
     * 供 26.4 异步重投影接收器线程在 {@code vkQueuePresentKHR} 返回后恢复 {@code pNext}、
     * 补齐原厂 {@code PRESENT_END} 标记，并将成功呈现的 {@code presentId} 交由 {@link PresentWaitObserver} 实测上屏等待。
     */
    public void afterAsyncQueuePresent(
            long frameId,
            long swapchain,
            long presentId,
            boolean observeScanoutWait,
            long knownGpuDoneNs,
            int presentResult,
            VkPresentInfoKHR presentInfo,
            long savedPNext) {
        afterAsyncQueuePresent(
                frameId, swapchain, presentId, observeScanoutWait, knownGpuDoneNs,
                0L, 0L, 0L, presentResult, presentInfo, savedPNext);
    }

    public void afterAsyncQueuePresent(
            long frameId,
            long swapchain,
            long presentId,
            boolean observeScanoutWait,
            long knownGpuDoneNs,
            long targetVBlankNs,
            long expectedStepNs,
            long vblankPeriodNs,
            int presentResult,
            VkPresentInfoKHR presentInfo,
            long savedPNext) {
        NativeLatencyBackend b = this.backend;
        if (presentInfo != null) {
            presentInfo.pNext(savedPNext);
        }
        if (frameId > 0L && !this.asyncWarpActive && b != null && !faulted && isNativeReady()) {
            try {
                b.afterQueuePresent(presentInfo, savedPNext);
                b.markPresentEnd(frameId);
            } catch (Throwable t) {
                tripFault("afterAsyncQueuePresent", t);
            }
        }
        if (observeScanoutWait
                && presentWaitSupported
                && presentId > 0L
                && swapchain != 0L
                && (presentResult == VK10.VK_SUCCESS || presentResult == KHRSwapchain.VK_SUBOPTIMAL_KHR)) {
            this.lastSubmittedPresentId = Math.max(this.lastSubmittedPresentId, presentId);
            this.presentWaitObserver.recordPresented(
                    swapchain, presentId, 0L, knownGpuDoneNs,
                    targetVBlankNs, expectedStepNs, vblankPeriodNs);
        } else if (!observeScanoutWait
                || presentResult == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR
                || presentResult == KHRSurface.VK_ERROR_SURFACE_LOST_KHR) {
            this.presentWaitObserver.cancelIfActive();
        }
    }

    /** 兼容旧签名。 */
    public void afterAsyncQueuePresent(long frameId, VkPresentInfoKHR presentInfo, long savedPNext) {
        afterAsyncQueuePresent(frameId, 0L, 0L, false, 0L, VK10.VK_SUCCESS, presentInfo, savedPNext);
    }

    /** 显式撤销在途硬件上屏等待观测并递增归约器硬件纪元（用于异步/同步交接、退出固定 VSync 等事件）。 */
    public void cancelHardwareScanoutObservation() {
        this.presentWaitObserver.cancelPendingObservations();
    }

    /** 无锁快速检查版本：仅当硬件观测器处于活跃态时才撤销并清零硬件通道。 */
    public void cancelHardwareScanoutObservationIfActive() {
        this.presentWaitObserver.cancelIfActive();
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
        if (ModConfig.INSTANCE.isVrrAutoFpsCap()) {
            this.presentWaitObserver.cancelPendingObservations();
        }
    }

    @Override
    public boolean isNativeFpsCapActive() {
        return isNativeReady()
                && ModConfig.INSTANCE.isSyncNativeFpsLimit()
                && lastSyncedFpsLimit > 0;
    }

    @Override
    public String getActiveBackendLabel() {
        NativeLatencyBackend b = this.backend;
        if (b == null || !isNativeReady()) {
            return null;
        }
        return b.displayLabel(ModConfig.INSTANCE.isLowLatencyBoost(), lastSyncedFpsLimit);
    }

    // ==================== VulkanSoftwareBridge.Hooks 实现 ====================

    @Override
    public void onSoftwareFrameStart(long frameId) {
        this.currentFrameId = frameId;
        // 即使处于软件模式，如果原生后端仍附着在 Swapchain 上，也及时同步禁用状态避免驱动侧残留休眠模式；
        // 但若已让位给 SuperResolution 低延迟/帧生成，则不向驱动下发 updateSleepMode 以免覆盖 SR 的状态机。
        if (checkAndTrackSrLatencyYield()) {
            return;
        }
        NativeLatencyBackend b = this.backend;
        if (b != null && !faulted && b.isReady() && configDirty) {
            try {
                syncModeIfNeeded(b);
            } catch (Throwable t) {
                tripFault("onSoftwareFrameStart", t);
            }
        }
    }

    @Override
    public boolean isFixedVsyncActive() {
        return activeDevice != null && activeSwapchain != 0L && isFifoPresentMode() && !dxgiSurfaceActive;
    }

    @Override
    public long waitForPresentIfNeeded(
            long nextFrameId,
            double refreshRateHz,
            boolean windowIconified,
            int depthCeiling) {
        VkDevice dev = this.activeDevice;
        long sc = this.activeSwapchain;
        if (dev == null || sc == 0L || !presentWaitSupported || !isFifoPresentMode() || dxgiSurfaceActive) {
            return -1L;
        }
        if (presentWaitPolicy.isCircuitBroken()) {
            return -1L;
        }
        if (windowIconified) {
            presentWaitPolicy.resetForSwapchainChange();
            return -1L;
        }
        long targetPresentId = presentWaitPolicy.selectTargetPresentId(lastSubmittedPresentId, depthCeiling);
        if (targetPresentId <= 0L) {
            return -1L;
        }

        long timeoutNs = PresentWaitPolicy.computeTimeoutNs(refreshRateHz);
        long startNs = System.nanoTime();
        int res;
        try {
            res = KHRPresentWait.vkWaitForPresentKHR(dev, sc, targetPresentId, timeoutNs);
        } catch (Throwable t) {
            presentWaitPolicy.recordWaitResult(PresentWaitPolicy.WaitOutcome.ERROR, t.toString());
            ReflexClient.LOGGER.warn("[Reflex Vulkan] vkWaitForPresentKHR 异常，已会话级熔断回退纯软件对齐: {}", t.toString());
            return -1L;
        }
        long endNs = System.nanoTime();
        long elapsedNs = Math.max(0L, endNs - startNs);

        if (res == VK10.VK_SUCCESS) {
            presentWaitPolicy.recordWaitResult(PresentWaitPolicy.WaitOutcome.SUCCESS, null);
            return elapsedNs;
        }
        if (res == VK10.VK_TIMEOUT) {
            boolean wasBroken = presentWaitPolicy.isCircuitBroken();
            presentWaitPolicy.recordWaitResult(PresentWaitPolicy.WaitOutcome.TIMEOUT, null);
            if (!wasBroken && presentWaitPolicy.isCircuitBroken()) {
                ReflexClient.LOGGER.warn(
                        "[Reflex Vulkan] vkWaitForPresentKHR 连续超时（{}），已会话级熔断回退纯软件对齐",
                        presentWaitPolicy.getCircuitBreakReason());
            }
            return elapsedNs;
        }
        if (res == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR
                || res == KHRSwapchain.VK_SUBOPTIMAL_KHR
                || res == KHRSurface.VK_ERROR_SURFACE_LOST_KHR) {
            this.lastSubmittedPresentId = 0L;
            presentWaitPolicy.recordWaitResult(PresentWaitPolicy.WaitOutcome.OUT_OF_DATE, null);
            return elapsedNs;
        }
        presentWaitPolicy.recordWaitResult(PresentWaitPolicy.WaitOutcome.ERROR, "VkResult=" + res);
        ReflexClient.LOGGER.warn("[Reflex Vulkan] vkWaitForPresentKHR 返回错误码 {}，已会话级熔断回退纯软件对齐", res);
        return -1L;
    }

    @Override
    public boolean isSubmitSemaphoreWaitAvailable() {
        VkDevice dev = this.activeDevice;
        return dev != null
                && this.submitSemaphore != 0L
                && !this.submitSemaphoreFaulted
                && dev.getCapabilities().vkWaitSemaphores != 0L;
    }

    @Override
    public int waitForSubmitCompletion(long targetSubmitIndex, long timeoutNs) {
        VkDevice dev = this.activeDevice;
        long sem = this.submitSemaphore;
        if (dev == null || sem == 0L || this.submitSemaphoreFaulted || targetSubmitIndex <= 0L || timeoutNs <= 0L) {
            return VulkanSoftwareBridge.SEM_WAIT_UNAVAILABLE;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSemaphoreWaitInfo waitInfo = VkSemaphoreWaitInfo.calloc(stack)
                    .sType$Default()
                    .flags(0)
                    .semaphoreCount(1)
                    .pSemaphores(stack.longs(sem))
                    .pValues(stack.longs(targetSubmitIndex));
            int res = VK12.vkWaitSemaphores(dev, waitInfo, timeoutNs);
            if (res == VK10.VK_SUCCESS) {
                return VulkanSoftwareBridge.SEM_WAIT_SIGNALED;
            }
            if (res == VK10.VK_TIMEOUT) {
                return VulkanSoftwareBridge.SEM_WAIT_TIMEOUT;
            }
            this.submitSemaphoreFaulted = true;
            ReflexClient.LOGGER.warn("[Reflex Vulkan] vkWaitSemaphores(submitSemaphore) 返回错误码 {}，已回退至轮询等待", res);
            return VulkanSoftwareBridge.SEM_WAIT_UNAVAILABLE;
        } catch (Throwable t) {
            this.submitSemaphoreFaulted = true;
            ReflexClient.LOGGER.warn("[Reflex Vulkan] vkWaitSemaphores(submitSemaphore) 异常，已回退至轮询等待: {}", t.toString());
            return VulkanSoftwareBridge.SEM_WAIT_UNAVAILABLE;
        }
    }

    @Override
    public String getPresentWaitBadgeForF3() {
        if (!presentWaitSupported || activeSwapchain == 0L || !isFifoPresentMode() || dxgiSurfaceActive) {
            return null;
        }
        if (presentWaitPolicy.isCircuitBroken() || !presentWaitPolicy.isActiveThisSession()) {
            return null;
        }
        return "VSync-2";
    }

    @Override
    public String getSoftwareStatusNoticeForF3() {
        if (presentWaitPolicy.isCircuitBroken()) {
            return "§6[Reflex Vulkan] §ePresentWait 已熔断回退纯软件对齐 §7(" + presentWaitPolicy.getCircuitBreakReason() + ")";
        }
        return null;
    }

    @Override
    public void onFrameGpuDone(long frameId, long gpuDoneSystemNs) {
        if (presentWaitSupported && activeSwapchain != 0L && !dxgiSurfaceActive) {
            this.presentWaitObserver.onFrameGpuDone(frameId, gpuDoneSystemNs);
        }
    }

    @Override
    public long getLastSwapchainPresentId() {
        synchronized (presentIdLock) {
            return Math.max(this.swapchainLastPresentId, this.lastSubmittedPresentId);
        }
    }

    @Override
    public String getInternalsSuffix() {
        if (!presentWaitSupported && submitSemaphore == 0L) {
            return null;
        }
        String modeName;
        if (activePresentMode == KHRSurface.VK_PRESENT_MODE_FIFO_KHR) {
            modeName = "FIFO";
        } else if (activePresentMode == KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR) {
            modeName = "FIFO_REL";
        } else if (activePresentMode == KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR) {
            modeName = "MAILBOX";
        } else if (activePresentMode == KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR) {
            modeName = "IMM";
        } else {
            modeName = "n/a";
        }
        return String.format(Locale.ROOT, "vkSw{mode:%s pwSup:%s %s sem:%s}",
                modeName,
                presentWaitSupported ? "y" : "n",
                presentWaitPolicy.formatInternals(),
                isSubmitSemaphoreWaitAvailable() ? "ready" : (submitSemaphoreFaulted ? "fault" : "off"));
    }

    @Override
    public String getStatusNoticeForF3() {
        if (io.tythee.compat.SuperResolutionBridge.shouldYieldLatencyPacing()
                || io.tythee.compat.GgtuBridge.shouldYieldLatencyPacing()) {
            return null;
        }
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
        String extYield = io.tythee.compat.SuperResolutionBridge.getLatencyYieldReason();
        if (extYield == null) {
            extYield = io.tythee.compat.GgtuBridge.getLatencyYieldReason();
        }
        if (extYield != null) {
            return "backend:yielded(" + extYield + ")";
        }
        if (this.asyncWarpActive) {
            return "backend:async-warp";
        }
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