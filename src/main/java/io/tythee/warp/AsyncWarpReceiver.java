package io.tythee.warp;

//? if gte_26_4 {
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import io.tythee.DisplayVBlankClock;
import io.tythee.ReflexClient;
import io.tythee.ReflexScheduler;
import io.tythee.VBlankPacer;
import io.tythee.config.ModConfig;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandBufferSubmitInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkOffset3D;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreSubmitInfo;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.lwjgl.vulkan.VkSubmitInfo2;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.concurrent.locks.LockSupport;

/**
 * MC 26.4 独立异步重投影接收器线程（Async Frame Warp Receiver）。
 *
 * <p>职责与架构边界：
 * <ul>
 *   <li>完全脱离 MC 游戏主线程独立运行，不触碰任何游戏实体/世界/Mod 对象；</li>
 *   <li>独占接管 {@link VulkanSwapchainAccess} 的 {@code vkAcquireNextImageKHR / vkQueuePresentKHR}
 *       循环，使用独立的 {@code VkCommandPool / VkCommandBuffer / VkFence / VkDescriptorPool / UBO}；</li>
 *   <li>每次从 {@link FrameMailbox} 取出「GPU 已完工的最新世界槽位」+ 主线程实时发布的最新真实插值相机位姿
 *       {@link FrameMailbox.LiveCameraPose}，执行纯几何 3DoF/6DoF 重投影与透明 HUD 合成后直接 Blit 上屏；</li>
 *   <li>当新世界帧完工时立刻上屏（零排队延迟）；在世界帧间隔内，仅当相机位姿相对上次上屏发生变化且达到刷新间隔时
 *       才发射中间重投影帧，静止时零无效 GPU 争用；</li>
 *   <li>当纯旋转无位移（{@code dPos < 0.0002}）时自动退化为无 Splat 的超轻量 3DoF 路径；</li>
 *   <li>窗口缩放、打开 GUI、切视角或销毁设备时，通过 {@link #pauseAndDrain()} 与主线程安全握手交还 Swapchain。</li>
 * </ul>
 * </p>
 */
public final class AsyncWarpReceiver {
    public static final AsyncWarpReceiver INSTANCE = new AsyncWarpReceiver();

    private static final int WORKGROUP_SIZE = 16;
    private static final int MAX_SWAPCHAIN_IMAGES = 12;
    private static final int UBO_USED_BYTES = 432;
    private static final long ACQUIRE_TIMEOUT_NS = 16_000_000L; // 16ms 短超时，确保 pauseAndDrain 快速响应
    private static final long FENCE_TIMEOUT_NS = 500_000_000L;
    private static final long IDLE_PARK_FALLBACK_NS = 10_000_000L; // 统一由 LockSupport.unpark 毫秒/微秒级即时唤醒，10ms 仅作兜底
    private static final long GPU_WATCHER_TIMEOUT_NS = 15_000_000L; // GPU 完工监听线程短超时，确保 pause/shutdown 快速退出
    private static final long PACE_MAX_PARK_CHUNK_NS = 4_000_000L; // 单次 park 上限，确保 pauseAndDrain 与热切配置在 4ms 内响应

    private final Object stateLock = new Object();
    private final Object watcherLock = new Object();
    private Thread workerThread = null;
    private Thread gpuWatcherThread = null;
    private volatile boolean running = false;
    private volatile boolean enabled = false;
    private volatile boolean pauseRequested = true;
    private volatile boolean inActiveCycle = false;
    private volatile boolean faulted = false;
    private volatile boolean swapchainNeedsReconfig = false;
    private volatile long watcherTargetSubmitIndex = 0L;

    private volatile VulkanSwapchainAccess boundSurface = null;
    private volatile long boundSubmitSemaphore = 0L;
    private volatile double targetRefreshHz = 120.0;
    private volatile boolean onPrimaryMonitor = true;
    private volatile boolean vsyncEnabled = false;
    private volatile long publishedVBlankLeadNs =
            FrameWarpPacing.DEFAULT_RX_GPU_WORK_NS + FrameWarpPacing.AdaptivePacer.INITIAL_EXTRA_LEAD_NS + 250_000L;
    private volatile long publishedBeatNs = 0L;
    private volatile long publishedPeriodNs = 0L;
    private volatile boolean publishedBeatIsVBlank = true;
    private volatile long publishedNextWarpStartNs = 0L;

    // 接收器线程独占的 Vulkan 对象（仅在 workerThread 上创建/使用，暂停或退出后销毁）
    private volatile VkDevice rxVkDevice = null;
    private long rxVma = 0L;
    private volatile VkQueue rxDedicatedQueue = null;
    private volatile boolean usingDedicatedQueue = false;
    private long rxCommandPool = VK10.VK_NULL_HANDLE;
    private VkCommandBuffer rxCommandBuffer = null;
    private long rxFence = VK10.VK_NULL_HANDLE;
    private long rxAcquireSemaphore = VK10.VK_NULL_HANDLE;
    private final long[] rxPresentSemaphores = new long[MAX_SWAPCHAIN_IMAGES];
    private long rxDescriptorPool = VK10.VK_NULL_HANDLE;
    private long rxDescriptorSet = VK10.VK_NULL_HANDLE;
    private long rxUboBuffer = VK10.VK_NULL_HANDLE;
    private long rxUboAlloc = 0L;
    private long rxUboMappedAddr = 0L;
    // 2 槽硬件 GPU 时间戳池：精确测量独立接收器单帧 Warp + Blit 真实 GPU 执行耗时
    private long rxTimestampPool = VK10.VK_NULL_HANDLE;
    private double rxTimestampPeriodNs = 0.0;
    private int rxTimestampValidBits = 0;
    private boolean rxTimestampPending = false;

    // 接收器线程内部复用数学缓冲（零 GC）
    private final FrameMailbox.AcquiredPair acquiredPair = new FrameMailbox.AcquiredPair();
    private final Matrix4f newVP = new Matrix4f();
    private final Matrix4f invNewVP = new Matrix4f();
    private final Vector3f deltaPosOldMinusNew = new Vector3f();
    private final Vector3f histDeltaPosOldMinusNew = new Vector3f();

    // 消费端呈现去重（直接比对上次实际呈现的帧序号与完整相机位姿）、目标帧率相位锁步与闭环自适应 VBlank 节拍状态
    private final FrameWarpPacing.AdaptivePacer pacer = new FrameWarpPacing.AdaptivePacer();
    private volatile long lastPresentedFrameSeq = 0L;
    private FrameMailbox.LiveCameraPose lastPresentedPose = null;
    private long lastPresentNs = 0L;
    private double smoothedPresentIntervalNs = 0.0;
    private long nextParkNanos = IDLE_PARK_FALLBACK_NS;
    private boolean nextParkIsPacing = false;
    private long nextPhaseTargetNs = 0L;
    private long lastPhaseIntervalNs = 0L;
    private long nextVBlankTargetNs = 0L;
    private long lastSubmittedVBlankTargetNs = 0L;
    private long lastSubmittedVBlankPeriodNs = 0L;
    private boolean lastCycleVsyncMode = false;
    private final long[] vblankClockScratch = new long[2];

    private AsyncWarpReceiver() {
    }

    public void setVsyncEnabled(boolean enabled) {
        this.vsyncEnabled = enabled;
    }

    public long getPublishedVBlankLeadNs() {
        return this.publishedVBlankLeadNs;
    }

    public long getPublishedBeatNs() {
        return this.publishedBeatNs;
    }

    public long getPublishedPeriodNs() {
        return this.publishedPeriodNs;
    }

    public boolean isPublishedBeatVBlank() {
        return this.publishedBeatIsVBlank;
    }

    /** 返回接收器下一次准备采样位姿并启动重投影的纳秒时刻（供主线程在解耦空闲期紧贴该时刻前采样本帧位姿）。 */
    public long getPublishedNextWarpStartNs() {
        return this.publishedNextWarpStartNs;
    }

    public long getLastPresentedFrameSeq() {
        return this.lastPresentedFrameSeq;
    }

    public boolean isReadyForSurface(VulkanSwapchainAccess surface) {
        return !faulted
                && surface != null
                && !surface.reflex$isOutOfDateOrSuboptimal()
                && !swapchainNeedsReconfig
                && VulkanFrameWarpEngine.INSTANCE.isReadyForAsync();
    }

    public boolean isEnabled() {
        return enabled && !pauseRequested && !faulted;
    }

    public boolean isEnabledOrInCycle() {
        return enabled || inActiveCycle;
    }

    public boolean isFaulted() {
        return faulted;
    }

    public void setTargetRefreshHz(double hz) {
        if (hz >= 30.0 && hz <= 1000.0 && Double.isFinite(hz)) {
            this.targetRefreshHz = hz;
        }
    }

    public void setOnPrimaryMonitor(boolean onPrimary) {
        this.onPrimaryMonitor = onPrimary;
    }

    private void resetPacingStateLocked() {
        this.lastPresentedFrameSeq = 0L;
        this.lastPresentedPose = null;
        this.lastPresentNs = 0L;
        this.smoothedPresentIntervalNs = 0.0;
        this.nextParkIsPacing = false;
        this.nextPhaseTargetNs = 0L;
        this.lastPhaseIntervalNs = 0L;
        this.nextVBlankTargetNs = 0L;
        this.lastSubmittedVBlankTargetNs = 0L;
        this.lastSubmittedVBlankPeriodNs = 0L;
        this.publishedBeatNs = 0L;
        this.publishedPeriodNs = 0L;
        this.publishedBeatIsVBlank = true;
        this.publishedNextWarpStartNs = 0L;
        this.pacer.resetSession();
    }

    public void onSwapchainConfigured(VulkanSwapchainAccess surface) {
        if (surface == null) {
            return;
        }
        synchronized (stateLock) {
            this.boundSurface = surface;
            this.swapchainNeedsReconfig = false;
            resetPacingStateLocked();
        }
    }

    public void unbindSurface(VulkanSwapchainAccess surface) {
        pauseAndDrain();
        synchronized (stateLock) {
            if (surface == null || this.boundSurface == surface) {
                this.boundSurface = null;
            }
        }
    }

    /** 启用异步接收器（主线程调用）。 */
    public void resume(VulkanSwapchainAccess surface, long submitSemaphore) {
        if (faulted || surface == null || submitSemaphore == 0L) {
            return;
        }
        synchronized (stateLock) {
            this.boundSurface = surface;
            this.boundSubmitSemaphore = submitSemaphore;
            this.swapchainNeedsReconfig = false;
            ensureThreadStartedLocked();
            this.enabled = true;
            this.pauseRequested = false;
            stateLock.notifyAll();
        }
        Thread t = this.workerThread;
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    /** 唤醒接收器立刻检查刚提交或刚更新的位姿。 */
    public void notifyWorkAvailable() {
        Thread t = this.workerThread;
        if (t != null && enabled && !pauseRequested) {
            LockSupport.unpark(t);
        }
    }

    /**
     * 暂停接收器并等待当前正在执行的呈现周期安全退出且 GPU 完成（主线程调用）。
     * 调用方不得持有 {@link VulkanQueueLock} 或 {@link FrameMailbox} 锁。
     */
    public void pauseAndDrain() {
        Thread t;
        synchronized (stateLock) {
            this.pauseRequested = true;
            this.enabled = false;
            resetPacingStateLocked();
            stateLock.notifyAll();
            t = this.workerThread;
        }
        synchronized (watcherLock) {
            this.watcherTargetSubmitIndex = 0L;
            watcherLock.notifyAll();
        }
        if (t != null) {
            LockSupport.unpark(t);
        }
        if (t == null || Thread.currentThread() == t) {
            return;
        }
        long deadline = System.nanoTime() + 1_500_000_000L;
        synchronized (stateLock) {
            while (inActiveCycle && running && System.nanoTime() < deadline) {
                try {
                    stateLock.wait(2L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        waitRxFenceQuietly();
    }

    /** 彻底停止线程并释放所有接收器独占的 Vulkan 资源（设备销毁时由主线程调用）。 */
    public void shutdown() {
        Thread t;
        Thread wt;
        synchronized (stateLock) {
            this.pauseRequested = true;
            this.enabled = false;
            this.running = false;
            stateLock.notifyAll();
            t = this.workerThread;
            wt = this.gpuWatcherThread;
        }
        synchronized (watcherLock) {
            this.watcherTargetSubmitIndex = 0L;
            watcherLock.notifyAll();
        }
        if (t != null) {
            LockSupport.unpark(t);
            if (Thread.currentThread() != t) {
                try {
                    t.join(1500L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        if (wt != null && Thread.currentThread() != wt) {
            try {
                wt.join(500L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (stateLock) {
            this.workerThread = null;
            this.gpuWatcherThread = null;
            this.inActiveCycle = false;
            this.boundSurface = null;
            this.boundSubmitSemaphore = 0L;
            this.faulted = false;
            this.swapchainNeedsReconfig = false;
            resetPacingStateLocked();
        }
        destroyReceiverVulkanResources();
    }

    private void ensureThreadStartedLocked() {
        running = true;
        if (workerThread == null || !workerThread.isAlive()) {
            Thread t = new Thread(this::workerLoop, "Reflex-AsyncWarpReceiver");
            t.setDaemon(true);
            t.setPriority(Thread.MAX_PRIORITY);
            workerThread = t;
            t.start();
        }
        if (gpuWatcherThread == null || !gpuWatcherThread.isAlive()) {
            Thread wt = new Thread(this::gpuWatcherLoop, "Reflex-GpuDoneWatcher");
            wt.setDaemon(true);
            wt.setPriority(Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 2));
            gpuWatcherThread = wt;
            wt.start();
        }
    }

    /**
     * 独立 GPU 完工硬件中断监听线程：
     * 专门阻塞在 {@code vkWaitSemaphores} 上，GPU 一完成最早在途世界帧便立刻 {@code LockSupport.unpark(workerThread)}，
     * 使呈现主线程始终只通过 {@code LockSupport.parkNanos} 等待，彻底避免阻塞态原语吃掉鼠标/位姿唤醒。
     */
    private void gpuWatcherLoop() {
        while (running) {
            long target;
            synchronized (watcherLock) {
                while (running && (pauseRequested || !enabled || faulted || watcherTargetSubmitIndex <= 0L)) {
                    try {
                        watcherLock.wait(25L);
                    } catch (InterruptedException ignored) {
                    }
                }
                if (!running) {
                    break;
                }
                target = watcherTargetSubmitIndex;
            }
            VkDevice dev = this.rxVkDevice;
            long sem = this.boundSubmitSemaphore;
            if (dev == null || sem == 0L || target <= 0L) {
                synchronized (watcherLock) {
                    if (watcherTargetSubmitIndex == target) {
                        watcherTargetSubmitIndex = 0L;
                    }
                }
                continue;
            }
            int res = waitSemaphoreTimed(dev, sem, target, GPU_WATCHER_TIMEOUT_NS);
            if (res == VK10.VK_SUCCESS) {
                synchronized (watcherLock) {
                    if (watcherTargetSubmitIndex == target) {
                        watcherTargetSubmitIndex = 0L;
                    }
                }
                Thread w = this.workerThread;
                if (w != null) {
                    LockSupport.unpark(w);
                }
            } else if (res != VK10.VK_TIMEOUT) {
                synchronized (watcherLock) {
                    if (watcherTargetSubmitIndex == target) {
                        watcherTargetSubmitIndex = 0L;
                    }
                }
            }
        }
    }

    private void armGpuDoneWatcher(long targetSubmitIndex) {
        if (targetSubmitIndex <= 0L) {
            return;
        }
        synchronized (watcherLock) {
            if (watcherTargetSubmitIndex == 0L || targetSubmitIndex < watcherTargetSubmitIndex) {
                watcherTargetSubmitIndex = targetSubmitIndex;
                watcherLock.notifyAll();
            }
        }
    }

    private void workerLoop() {
        while (running) {
            synchronized (stateLock) {
                while (running && (pauseRequested || !enabled || faulted || swapchainNeedsReconfig)) {
                    inActiveCycle = false;
                    stateLock.notifyAll();
                    try {
                        stateLock.wait(25L);
                    } catch (InterruptedException ignored) {
                    }
                }
                if (!running) {
                    break;
                }
                inActiveCycle = true;
            }

            try {
                nextParkNanos = IDLE_PARK_FALLBACK_NS;
                nextParkIsPacing = false;
                boolean presented = runOneCycle();
                if (!presented && running && !pauseRequested) {
                    long parkNs = nextParkNanos;
                    boolean pacingPark = nextParkIsPacing;
                    if (parkNs > 50_000L) {
                        long parkStartNs = System.nanoTime();
                        LockSupport.parkNanos(parkNs);
                        if (pacingPark && running && !pauseRequested) {
                            pacer.recordParkElapsedNs(System.nanoTime() - parkStartNs, parkNs);
                        }
                    }
                }
            } catch (Throwable t) {
                tripFault("loop:" + t.getClass().getSimpleName(), t);
            } finally {
                synchronized (stateLock) {
                    inActiveCycle = false;
                    if (pauseRequested) {
                        stateLock.notifyAll();
                    }
                }
            }
        }
        destroyReceiverVulkanResources();
    }

    private boolean runOneCycle() {
        VulkanSwapchainAccess surface = this.boundSurface;
        long sem = this.boundSubmitSemaphore;
        VulkanFrameWarpEngine engine = VulkanFrameWarpEngine.INSTANCE;
        if (surface == null || sem == 0L || !engine.isReadyForAsync() || surface.reflex$isOutOfDateOrSuboptimal()) {
            return false;
        }
        VulkanDevice dev = surface.reflex$getDevice();
        if (dev == null || dev.vkDevice() == null || dev != engine.getVulkanDevice()) {
            return false;
        }

        ensureReceiverVulkanResources(dev, engine);

        long completedSubmit = querySemaphoreCounter(dev.vkDevice(), sem);
        if (completedSubmit <= 0L) {
            return false;
        }

        FrameMailbox mailbox = FrameWarpController.INSTANCE.getMailbox();
        long peekSeq = mailbox.peekLatestCompletedFrameSeq(completedSubmit);
        if (peekSeq <= 0L) {
            long nextInFlight = mailbox.getEarliestInFlightSubmitIndex(completedSubmit);
            if (nextInFlight > 0L) {
                armGpuDoneWatcher(nextInFlight);
            }
            return false;
        }

        int configuredTargetFps = ModConfig.INSTANCE.getFrameWarpTargetFps();
        boolean explicitTargetFps = configuredTargetFps > 0;
        boolean vrrAutoCap = ModConfig.INSTANCE.isVrrAutoFpsCap();
        int presentMode = surface.reflex$getPresentMode();
        boolean fifoMode = surface.reflex$isFifoPresentMode();
        // 垂直同步统一由 Minecraft 原版开关驱动；开 V-Sync 时底层无论 MAILBOX 还是 FIFO 均按零撕裂刷新率受限与 VBlank 前扭曲运行
        boolean vsyncMode = this.vsyncEnabled || fifoMode;
        if (vsyncMode != lastCycleVsyncMode) {
            lastCycleVsyncMode = vsyncMode;
            nextVBlankTargetNs = 0L;
            nextPhaseTargetNs = 0L;
            lastPhaseIntervalNs = 0L;
        }
        double effectiveOutputHz = FrameWarpPacing.resolveEffectiveOutputHz(
                configuredTargetFps, targetRefreshHz, vsyncMode, vrrAutoCap);

        boolean hasNewGameFrame = (peekSeq != lastPresentedFrameSeq);

        if (!hasNewGameFrame) {
            long nextInFlight = mailbox.getEarliestInFlightSubmitIndex(completedSubmit);
            if (nextInFlight > 0L) {
                armGpuDoneWatcher(nextInFlight);
            }
            // 1:1 仅降延迟模式（targetFps == 0）：严格 1 世界帧对应 1 次重投影上屏，绝不重复消费旧帧；
            // 指定目标帧数模式（targetFps > 0）：持续按目标帧率异步重投影并消费最新亚毫秒位姿。
            if (!explicitTargetFps) {
                nextPhaseTargetNs = 0L;
                nextVBlankTargetNs = 0L;
                nextParkNanos = IDLE_PARK_FALLBACK_NS;
                nextParkIsPacing = false;
                return false;
            }
        }

        // 先等待接收器上一帧 GPU Warp 完成并回读真实硬件 GPU 时间戳，再进入 VBlank/相位节拍休眠：
        //   1) 此时尚未借用信箱槽位，等待与睡眠期间完全不阻塞主线程写入新世界帧；
        //   2) 读取 VkQueryPool 硬件时间戳获得真实 Warp+Blit GPU 耗时，驱动闭环 VBlank 提前量；
        //   3) 确保唤醒于 VBlank 临界点时 rxFence 早已就绪，零意外围栏阻塞吞噬扫描前窗口。
        long fenceStartNs = System.nanoTime();
        int fenceRes = VK10.vkWaitForFences(dev.vkDevice(), rxFence, true, ACQUIRE_TIMEOUT_NS);
        if (fenceRes == VK10.VK_TIMEOUT) {
            return false;
        }
        checkVk(fenceRes, "vkWaitForFences(rx)");
        long fenceDoneNs = System.nanoTime();
        readCompletedGpuTimestamp(dev.vkDevice());
        if (lastSubmittedVBlankTargetNs > 0L) {
            long fenceWaitNs = fenceDoneNs - fenceStartNs;
            if (fenceWaitNs > 100_000L && fenceDoneNs > lastSubmittedVBlankTargetNs) {
                long actualLateNs = fenceDoneNs - lastSubmittedVBlankTargetNs;
                long refPeriod = (lastSubmittedVBlankPeriodNs > 0L) ? lastSubmittedVBlankPeriodNs : 4_166_667L;
                if (actualLateNs < refPeriod * 4L) {
                    pacer.recordVBlankOutcome(false, actualLateNs, refPeriod);
                }
            }
            lastSubmittedVBlankTargetNs = 0L;
            lastSubmittedVBlankPeriodNs = 0L;
        }
        if (pauseRequested || !enabled) {
            return false;
        }

        // 输出节拍门控（在借用信箱槽位与 acquireNextImage 之前完成，保证不提前锁槽且在临界点消费最新世界帧与位姿）：
        //   1) 原版垂直同步开启（非 VRR）且硬件 VBlank 时钟可用且目标为刷新率整数分频 -> 闭环 Just-in-Time VBlank 前一刻扭曲（兼容 MAILBOX/FIFO）；
        //   2) 指定输出帧数（任意非整数分频或关闭 V-Sync）或 VRR 自动防撞顶模式 -> 零累积漂移相位锁步定时器；
        //   3) 自动关闭 V-Sync 仅降延迟 -> 新世界帧零等待立刻上屏，中间重投影帧按刷新率上限节流；
        //   4) 无硬件 VBlank 时钟的自动 FIFO -> 交给交换链硬件背压自然同步。
        long committedVBlankTargetNs = 0L;
        long committedVBlankPeriodNs = 0L;
        boolean missedVBlankBeatThisCycle = false;
        long committedPhaseIntervalNs = 0L;
        long phaseWakeNs = 0L;
        boolean vblankAlignedThisCycle = false;

        boolean tryVBlankLattice = vsyncMode && !vrrAutoCap
                && DisplayVBlankClock.sample(targetRefreshHz, onPrimaryMonitor, vblankClockScratch);
        int vblankStepDiv = 0;
        if (tryVBlankLattice) {
            vblankStepDiv = explicitTargetFps
                    ? FrameWarpPacing.computeVBlankStepDivisor(effectiveOutputHz, vblankClockScratch[1])
                    : 1;
        }

        if (tryVBlankLattice && vblankStepDiv >= 1) {
            long nowNs = System.nanoTime();
            long vbAnchor = vblankClockScratch[0];
            long vbPeriod = vblankClockScratch[1];
            long rxLeadNs = pacer.computeVBlankLeadNs(vbPeriod);
            this.publishedVBlankLeadNs = rxLeadNs;
            long minCommitWindowNs = pacer.computeMinCommitWindowNs(rxLeadNs);
            long targetVb = FrameWarpPacing.selectNextVBlankTarget(
                    nowNs, nextVBlankTargetNs, vbAnchor, vbPeriod, rxLeadNs, minCommitWindowNs, vblankStepDiv);
            long wakeTargetNs = targetVb - rxLeadNs;
            this.publishedNextWarpStartNs = wakeTargetNs;
            long remainNs = wakeTargetNs - nowNs;
            long parkBudgetNs = pacer.computeParkBudgetNs(remainNs, PACE_MAX_PARK_CHUNK_NS);
            if (parkBudgetNs > 0L) {
                nextParkNanos = parkBudgetNs;
                nextParkIsPacing = true;
                return false;
            }
            if (remainNs > 50_000L) {
                spinUntil(wakeTargetNs);
            }
            if (pauseRequested || !enabled) {
                return false;
            }
            if (explicitTargetFps && nextVBlankTargetNs > 0L) {
                long expectedNext = VBlankPacer.snapToLattice(
                        nextVBlankTargetNs + vbPeriod * vblankStepDiv, vbAnchor, vbPeriod);
                if (targetVb > expectedNext + (vbPeriod >>> 1) && (nowNs - expectedNext) < vbPeriod * 4L) {
                    missedVBlankBeatThisCycle = true;
                }
            }
            committedVBlankTargetNs = targetVb;
            committedVBlankPeriodNs = vbPeriod;
            vblankAlignedThisCycle = true;
            nextPhaseTargetNs = 0L;
            lastPhaseIntervalNs = 0L;
        } else {
            // 若硬件 VBlank 时钟不可用且处于 FIFO 满刷目标（>= 物理刷新率），交由硬件 FIFO 背压自然同步，避免无锚软件定时器与硬件刷新率相位打架
            boolean deferToHardwareFifo = fifoMode && !vrrAutoCap
                    && targetRefreshHz > 1.0 && effectiveOutputHz >= targetRefreshHz - 0.5;
            double phasePaceHz = explicitTargetFps
                    ? (deferToHardwareFifo ? 0.0 : effectiveOutputHz)
                    : 0.0;
            if (phasePaceHz > 1.0) {
                long intervalNs = Math.max(1_000_000L, Math.round(1_000_000_000.0 / phasePaceHz));
                if (intervalNs != lastPhaseIntervalNs) {
                    lastPhaseIntervalNs = intervalNs;
                    nextPhaseTargetNs = 0L;
                }
                long nowNs = System.nanoTime();
                if (nextPhaseTargetNs > 0L) {
                    this.publishedNextWarpStartNs = nextPhaseTargetNs;
                    long remainNs = nextPhaseTargetNs - nowNs;
                    long parkBudgetNs = pacer.computeParkBudgetNs(remainNs, PACE_MAX_PARK_CHUNK_NS);
                    if (parkBudgetNs > 0L) {
                        nextParkNanos = parkBudgetNs;
                        nextParkIsPacing = true;
                        return false;
                    }
                    if (remainNs > 50_000L) {
                        spinUntil(nextPhaseTargetNs);
                    }
                    if (pauseRequested || !enabled) {
                        return false;
                    }
                }
                phaseWakeNs = System.nanoTime();
                committedPhaseIntervalNs = intervalNs;
                nextVBlankTargetNs = 0L;
            } else {
                nextPhaseTargetNs = 0L;
                lastPhaseIntervalNs = 0L;
                nextVBlankTargetNs = 0L;
                if (!hasNewGameFrame && !fifoMode) {
                    // 等待 rxFence 期间可能有新世界帧完工，先复查一次避免白白节流
                    long refreshedSubmit = querySemaphoreCounter(dev.vkDevice(), sem);
                    if (refreshedSubmit > completedSubmit) {
                        completedSubmit = refreshedSubmit;
                        long refreshedSeq = mailbox.peekLatestCompletedFrameSeq(completedSubmit);
                        if (refreshedSeq > 0L && refreshedSeq != lastPresentedFrameSeq) {
                            hasNewGameFrame = true;
                        }
                    }
                    if (!hasNewGameFrame) {
                        long minIntervalNs = Math.round(1_000_000_000.0 / effectiveOutputHz);
                        long nowNs = System.nanoTime();
                        if (lastPresentNs > 0L && (nowNs - lastPresentNs) < minIntervalNs) {
                            nextParkNanos = Math.min(minIntervalNs - (nowNs - lastPresentNs), PACE_MAX_PARK_CHUNK_NS);
                            nextParkIsPacing = false;
                            return false;
                        }
                    }
                }
            }
        }

        if (pauseRequested || !enabled) {
            return false;
        }

        // 节拍唤醒后再实时查询 submitSemaphore 并借用信箱最新已完工槽位，确保睡眠期间刚完工的新世界帧立刻生效
        long latestCompletedSubmit = querySemaphoreCounter(dev.vkDevice(), sem);
        if (latestCompletedSubmit > completedSubmit) {
            completedSubmit = latestCompletedSubmit;
        }
        if (!mailbox.acquireLatestCompletedPair(completedSubmit, acquiredPair)) {
            long nextInFlight = mailbox.getEarliestInFlightSubmitIndex(completedSubmit);
            if (nextInFlight > 0L) {
                armGpuDoneWatcher(nextInFlight);
            }
            return false;
        }

        try {
            FrameMailbox.FrameSlot cur = acquiredPair.current;
            FrameMailbox.FrameSlot hist = acquiredPair.history;
            if (cur == null || cur.width != engine.getResWidth() || cur.height != engine.getResHeight()) {
                return false;
            }

            long swapchain = surface.reflex$getSwapchain();
            int swWidth = surface.reflex$getSwapchainWidth();
            int swHeight = surface.reflex$getSwapchainHeight();
            int swCount = surface.reflex$getSwapchainImageCount();
            if (swapchain == 0L || swWidth <= 0 || swHeight <= 0 || swCount <= 0 || swCount > MAX_SWAPCHAIN_IMAGES) {
                return false;
            }

            int imgIdx;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer pImg = stack.mallocInt(1);
                int acqRes = KHRSwapchain.vkAcquireNextImageKHR(
                        dev.vkDevice(), swapchain, ACQUIRE_TIMEOUT_NS, rxAcquireSemaphore, VK10.VK_NULL_HANDLE, pImg);
                if (acqRes == VK10.VK_TIMEOUT || acqRes == VK10.VK_NOT_READY) {
                    return false;
                }
                if (acqRes == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
                    surface.reflex$markOutOfDate();
                    swapchainNeedsReconfig = true;
                    return false;
                }
                if (acqRes == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                    surface.reflex$markSuboptimal();
                    swapchainNeedsReconfig = true;
                } else if (acqRes != VK10.VK_SUCCESS) {
                    checkVk(acqRes, "vkAcquireNextImageKHR(rx)");
                }
                imgIdx = pImg.get(0);
            }

            if (imgIdx < 0 || imgIdx >= swCount) {
                return false;
            }

            // 在 acquire 返回后直接消费上游主线程已完成刚体归一的标准相机参数 (camPos, viewRot, proj)
            long warpStartNs = System.nanoTime();
            FrameMailbox.LiveCameraPose livePose = mailbox.getLivePose();

            Object curLvl = cur.levelRef != null ? cur.levelRef.get() : null;
            Object poseLvl = (livePose != null && livePose.levelRef != null) ? livePose.levelRef.get() : null;
            boolean poseValidForCur = (livePose != null && livePose.valid && curLvl != null && curLvl == poseLvl);

            float dYawDeg = 0.0f;
            float dPitchDeg = 0.0f;
            float dPosBlocks = 0.0f;
            boolean viewProjChanged = false;
            deltaPosOldMinusNew.zero();

            boolean useFoldedSpace = cur.canUseLiveProj && livePose != null && livePose.hasProjMatrix;
            double liveX = poseValidForCur ? (useFoldedSpace ? livePose.camPosX : livePose.rawCamPosX) : 0.0;
            double liveY = poseValidForCur ? (useFoldedSpace ? livePose.camPosY : livePose.rawCamPosY) : 0.0;
            double liveZ = poseValidForCur ? (useFoldedSpace ? livePose.camPosZ : livePose.rawCamPosZ) : 0.0;

            boolean matOk;
            if (poseValidForCur) {
                dYawDeg = wrapAngleDeltaDeg(livePose.yRot - cur.oldYRot);
                dPitchDeg = livePose.xRot - cur.oldXRot;
                if (cur.mode6DoF) {
                    dPosBlocks = FrameWarpMath.computeContinuousCameraDeltaOldMinusNew(
                            cur.camPosX, cur.camPosY, cur.camPosZ,
                            liveX, liveY, liveZ,
                            cur.continuityEpoch, livePose.continuityEpoch,
                            deltaPosOldMinusNew);
                }
                Matrix4f activeProj = useFoldedSpace ? livePose.projMatrix : cur.projMatrix;
                Matrix4f activeViewRot = useFoldedSpace ? livePose.viewRot : livePose.rawViewRot;
                newVP.set(activeProj).mul(activeViewRot);
                viewProjChanged = !FrameMailbox.LiveCameraPose.matricesClose(cur.oldViewRot, activeViewRot)
                        || !mat4Close(cur.oldVP, newVP);
                invNewVP.set(newVP).invert();
                matOk = Float.isFinite(invNewVP.m00()) && Float.isFinite(invNewVP.m33());
            } else {
                newVP.set(cur.oldVP);
                invNewVP.set(cur.invOldVP);
                matOk = true;
            }

            boolean isIdentity = !matOk
                    || (!viewProjChanged && FrameWarpMath.isNegligibleDelta(dYawDeg, dPitchDeg, dPosBlocks));
            if (isIdentity) {
                newVP.set(cur.oldVP);
                invNewVP.set(cur.invOldVP);
                deltaPosOldMinusNew.zero();
                dYawDeg = 0.0f;
                dPitchDeg = 0.0f;
                dPosBlocks = 0.0f;
            }

            // 所有相机空间平移（含 bobView 平移）均已由上游刚体归一进 camPos，仅当有效平移为 0 时才走纯方向 3DoF 路径
            boolean effectiveUse6DoF = cur.mode6DoF && !isIdentity && (dPosBlocks >= FrameWarpMath.IDENTITY_POS_EPS_BLOCKS);

            boolean useHistory = false;
            histDeltaPosOldMinusNew.zero();
            if (!isIdentity && hist != null && poseValidForCur && hist.canUseLiveProj == cur.canUseLiveProj) {
                useHistory = FrameWarpMath.computeContinuousHistoryDeltaOldMinusNew(
                        hist.camPosX, hist.camPosY, hist.camPosZ,
                        liveX, liveY, liveZ,
                        hist.continuityEpoch, livePose.continuityEpoch,
                        histDeltaPosOldMinusNew);
            }

            int flags = 0;
            if (effectiveUse6DoF) flags |= 1;
            if (cur.hasHud) flags |= 2;
            if (isIdentity) flags |= 4;
            if (cur.hasHandMask) flags |= 8;
            if (useHistory) flags |= 16;
            if (useHistory && hist != null && hist.hasHandMask) flags |= 32;

            // 写入接收器独占 UBO
            ByteBuffer uboBuf = MemoryUtil.memByteBuffer(rxUboMappedAddr, UBO_USED_BYTES);
            cur.invOldVP.get(0, uboBuf);
            newVP.get(64, uboBuf);
            invNewVP.get(128, uboBuf);
            cur.oldVP.get(192, uboBuf);
            (useHistory && hist != null ? hist.invOldVP : cur.invOldVP).get(256, uboBuf);
            (useHistory && hist != null ? hist.oldVP : cur.oldVP).get(320, uboBuf);
            uboBuf.putFloat(384, deltaPosOldMinusNew.x);
            uboBuf.putFloat(388, deltaPosOldMinusNew.y);
            uboBuf.putFloat(392, deltaPosOldMinusNew.z);
            uboBuf.putFloat(396, 0.0f);
            uboBuf.putFloat(400, histDeltaPosOldMinusNew.x);
            uboBuf.putFloat(404, histDeltaPosOldMinusNew.y);
            uboBuf.putFloat(408, histDeltaPosOldMinusNew.z);
            uboBuf.putFloat(412, 0.0f);
            uboBuf.putInt(416, cur.width);
            uboBuf.putInt(420, cur.height);
            uboBuf.putInt(424, flags);
            uboBuf.putInt(428, 0);
            Vma.vmaFlushAllocation(rxVma, rxUboAlloc, 0L, UBO_USED_BYTES);

            int curIdx = cur.index;
            int histIdx = (useHistory && hist != null) ? hist.index : curIdx;
            long swapchainImage = surface.reflex$getSwapchainImage(imgIdx);
            long presentSem = rxPresentSemaphores[imgIdx];

            checkVk(VK10.vkResetFences(dev.vkDevice(), rxFence), "vkResetFences(rx)");
            checkVk(VK10.vkResetCommandBuffer(rxCommandBuffer, 0), "vkResetCommandBuffer(rx)");

            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkDescriptorBufferInfo.Buffer uboInfo = VkDescriptorBufferInfo.calloc(1, stack);
                uboInfo.buffer(rxUboBuffer).offset(0L).range(UBO_USED_BYTES);

                VkDescriptorBufferInfo.Buffer ssboInfo = VkDescriptorBufferInfo.calloc(1, stack);
                ssboInfo.buffer(engine.getDepthAtomicBuffer()).offset(0L).range(engine.getDepthAtomicBytes());

                VkDescriptorBufferInfo.Buffer histSsboInfo = VkDescriptorBufferInfo.calloc(1, stack);
                histSsboInfo.buffer(engine.getHistDepthAtomicBuffer()).offset(0L).range(engine.getDepthAtomicBytes());

                long hudView = cur.hasHud ? engine.getSnapHudView(curIdx) : engine.getSnapColorView(curIdx);
                int pyrLevels = engine.getPyrLevels();
                int l1 = (pyrLevels >= 2) ? 1 : 0;
                VkDescriptorImageInfo.Buffer imgInfos = VkDescriptorImageInfo.calloc(12, stack);
                imgInfos.get(0).sampler(engine.getLinearSampler()).imageView(engine.getSnapColorView(curIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(1).sampler(engine.getNearestSampler()).imageView(engine.getSnapDepthView(curIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(2).sampler(engine.getNearestSampler()).imageView(engine.getSnapHandMaskView(curIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(3).sampler(engine.getNearestSampler()).imageView(hudView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(4).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getWarpOutStorageView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(5).sampler(engine.getLinearSampler()).imageView(engine.getSnapColorView(histIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(6).sampler(engine.getNearestSampler()).imageView(engine.getSnapDepthView(histIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(7).sampler(engine.getNearestSampler()).imageView(engine.getSnapHandMaskView(histIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(8).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getPyrColorView(0)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(9).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getPyrDepthView(0)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(10).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getPyrColorView(l1)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(11).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getPyrDepthView(l1)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

                VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(15, stack);
                writes.get(0).sType$Default().dstSet(rxDescriptorSet).dstBinding(0).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(uboInfo);
                for (int i = 0; i < 4; i++) {
                    writes.get(1 + i).sType$Default().dstSet(rxDescriptorSet).dstBinding(1 + i).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(i), 1));
                }
                writes.get(5).sType$Default().dstSet(rxDescriptorSet).dstBinding(5).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(ssboInfo);
                writes.get(6).sType$Default().dstSet(rxDescriptorSet).dstBinding(6).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(4), 1));
                for (int i = 0; i < 3; i++) {
                    writes.get(7 + i).sType$Default().dstSet(rxDescriptorSet).dstBinding(7 + i).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(5 + i), 1));
                }
                writes.get(10).sType$Default().dstSet(rxDescriptorSet).dstBinding(10).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(histSsboInfo);
                for (int i = 0; i < 4; i++) {
                    writes.get(11 + i).sType$Default().dstSet(rxDescriptorSet).dstBinding(11 + i).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                            .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(8 + i), 1));
                }
                VK10.vkUpdateDescriptorSets(dev.vkDevice(), writes, null);

                VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                        .sType$Default()
                        .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
                checkVk(VK10.vkBeginCommandBuffer(rxCommandBuffer, beginInfo), "vkBeginCommandBuffer(rx)");

                boolean recordTimestamps = (rxTimestampPool != VK10.VK_NULL_HANDLE && rxTimestampPeriodNs > 0.0);
                if (recordTimestamps) {
                    VK10.vkCmdResetQueryPool(rxCommandBuffer, rxTimestampPool, 0, 3);
                    VK10.vkCmdWriteTimestamp(rxCommandBuffer, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, rxTimestampPool, 0);
                }

                int gx = (cur.width + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE;
                int gy = (cur.height + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE;
                LongBuffer setBuf = stack.longs(rxDescriptorSet);
                long pipeLayout = engine.getWarpPipelineLayout();

                if (!isIdentity) {
                    if (effectiveUse6DoF) {
                        VK10.vkCmdFillBuffer(rxCommandBuffer, engine.getDepthAtomicBuffer(), 0L, engine.getDepthAtomicBytes(), 0);
                        if (useHistory) {
                            VK10.vkCmdFillBuffer(rxCommandBuffer, engine.getHistDepthAtomicBuffer(), 0L, engine.getDepthAtomicBytes(), 0);
                        }
                        recordComputeBarrier(rxCommandBuffer, stack,
                                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                                KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                                KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR | KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR);

                        VK10.vkCmdBindPipeline(rxCommandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getSplatPipeline());
                        VK10.vkCmdBindDescriptorSets(rxCommandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayout, 0, setBuf, null);
                        VK10.vkCmdDispatch(rxCommandBuffer, gx, gy, 1);

                        recordComputeBarrier(rxCommandBuffer, stack,
                                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                                KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                                KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR);
                    }

                    // Pass 1: 重投影与历史帧回退写入金字塔 L0
                    VK10.vkCmdBindPipeline(rxCommandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getWarpInitPipeline());
                    VK10.vkCmdBindDescriptorSets(rxCommandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayout, 0, setBuf, null);
                    VK10.vkCmdDispatch(rxCommandBuffer, gx, gy, 1);

                    recordComputeBarrier(rxCommandBuffer, stack,
                            KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                            KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                            KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                            KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR);

                    // Pass 2 & 3: 深度感知 Push-Pull 金字塔补洞（单像素 O(1) 常量开销，零射线步进条纹）
                    if (pyrLevels >= 2) {
                        long pyrLayout = engine.getPyrPipelineLayout();
                        IntBuffer pc = stack.mallocInt(4);
                        LongBuffer pyrSetBuf = stack.mallocLong(1);

                        VK10.vkCmdBindPipeline(rxCommandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getPyrPullPipeline());
                        for (int lvl = 0; lvl < pyrLevels - 1; lvl++) {
                            int sw = engine.getPyrWidth(lvl);
                            int sh = engine.getPyrHeight(lvl);
                            int dw = engine.getPyrWidth(lvl + 1);
                            int dh = engine.getPyrHeight(lvl + 1);
                            pyrSetBuf.put(0, engine.getPyrPullSet(lvl));
                            VK10.vkCmdBindDescriptorSets(rxCommandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pyrLayout, 0, pyrSetBuf, null);
                            pc.put(0, sw).put(1, sh).put(2, dw).put(3, dh);
                            VK10.vkCmdPushConstants(rxCommandBuffer, pyrLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
                            VK10.vkCmdDispatch(rxCommandBuffer,
                                    (dw + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE,
                                    (dh + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE, 1);
                            recordComputeBarrier(rxCommandBuffer, stack,
                                    KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                                    KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                                    KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                                    KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR | KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR);
                        }

                        if (pyrLevels >= 3) {
                            VK10.vkCmdBindPipeline(rxCommandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getPyrPushPipeline());
                            for (int fine = pyrLevels - 2; fine >= 1; fine--) {
                                int cw = engine.getPyrWidth(fine + 1);
                                int ch = engine.getPyrHeight(fine + 1);
                                int fw = engine.getPyrWidth(fine);
                                int fh = engine.getPyrHeight(fine);
                                pyrSetBuf.put(0, engine.getPyrPushSet(fine - 1));
                                VK10.vkCmdBindDescriptorSets(rxCommandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pyrLayout, 0, pyrSetBuf, null);
                                pc.put(0, cw).put(1, ch).put(2, fw).put(3, fh);
                                VK10.vkCmdPushConstants(rxCommandBuffer, pyrLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
                                VK10.vkCmdDispatch(rxCommandBuffer,
                                        (fw + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE,
                                        (fh + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE, 1);
                                recordComputeBarrier(rxCommandBuffer, stack,
                                        KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                                        KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                                        KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                                        KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR | KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR);
                            }
                        }
                    }
                }

                VK10.vkCmdBindPipeline(rxCommandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getCompositePipeline());
                VK10.vkCmdBindDescriptorSets(rxCommandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayout, 0, setBuf, null);
                VK10.vkCmdDispatch(rxCommandBuffer, gx, gy, 1);

                if (recordTimestamps) {
                    // 槽 1 落点在 Compute 阶段结束且位于 TRANSFER_BIT 等待 rxAcquireSemaphore 之前，
                    // 确保即便发生 FIFO 交换链等待，仍可精确测出纯 Warp Compute 耗时而不被扫描背压污染。
                    VK10.vkCmdWriteTimestamp(rxCommandBuffer, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, rxTimestampPool, 1);
                }

                // Blit 前屏障：确保 warpOutStorage Compute 写完，并将 swapchainImage 过渡到 TRANSFER_DST_OPTIMAL
                VkMemoryBarrier2.Buffer preMem = VkMemoryBarrier2.calloc(1, stack);
                preMem.sType$Default()
                        .srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR)
                        .srcAccessMask(KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR)
                        .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
                        .dstAccessMask(KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR);

                VkImageMemoryBarrier2.Buffer preImg = VkImageMemoryBarrier2.calloc(1, stack);
                preImg.sType$Default()
                        .srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
                        .srcAccessMask(0L)
                        .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
                        .dstAccessMask(KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
                        .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                        .newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                        .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .image(swapchainImage);
                preImg.subresourceRange()
                        .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(0).levelCount(1)
                        .baseArrayLayer(0).layerCount(1);

                VkDependencyInfo preDep = VkDependencyInfo.calloc(stack)
                        .sType$Default()
                        .pMemoryBarriers(preMem)
                        .pImageMemoryBarriers(preImg);
                KHRSynchronization2.vkCmdPipelineBarrier2KHR(rxCommandBuffer, preDep);

                // Y-Flip Blit（与 RenderPearl VulkanGpuSurface#blitFromTexture 严格一致）
                int blitW = Math.min(swWidth, cur.width);
                int blitH = Math.min(swHeight, cur.height);
                VkOffset3D.Buffer srcOffsets = VkOffset3D.calloc(2, stack);
                srcOffsets.get(0).set(0, 0, 0);
                srcOffsets.get(1).set(blitW, blitH, 1);

                VkOffset3D.Buffer dstOffsets = VkOffset3D.calloc(2, stack);
                dstOffsets.get(0).set(0, blitH, 0);
                dstOffsets.get(1).set(blitW, 0, 1);

                VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
                blit.srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                blit.srcOffsets(srcOffsets);
                blit.dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                blit.dstOffsets(dstOffsets);

                VK10.vkCmdBlitImage(
                        rxCommandBuffer,
                        engine.getWarpOutStorageImage(), VK10.VK_IMAGE_LAYOUT_GENERAL,
                        swapchainImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        blit,
                        VK10.VK_FILTER_NEAREST);

                // Blit 后屏障：swapchainImage 过渡到 PRESENT_SRC_KHR
                VkImageMemoryBarrier2.Buffer postImg = VkImageMemoryBarrier2.calloc(1, stack);
                postImg.sType$Default()
                        .srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
                        .srcAccessMask(KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
                        .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR)
                        .dstAccessMask(0L)
                        .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                        .newLayout(KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR)
                        .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .image(swapchainImage);
                postImg.subresourceRange()
                        .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(0).levelCount(1)
                        .baseArrayLayer(0).layerCount(1);

                VkDependencyInfo postDep = VkDependencyInfo.calloc(stack)
                        .sType$Default()
                        .pImageMemoryBarriers(postImg);
                KHRSynchronization2.vkCmdPipelineBarrier2KHR(rxCommandBuffer, postDep);

                if (recordTimestamps) {
                    VK10.vkCmdWriteTimestamp(rxCommandBuffer, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, rxTimestampPool, 2);
                }

                checkVk(VK10.vkEndCommandBuffer(rxCommandBuffer), "vkEndCommandBuffer(rx)");

                // 提交重投影 + Blit：
                //   - 若已启用独立高优先级队列（rxDedicatedQueue），附加已就绪的 boundSubmitSemaphore(cur.submitIndex)
                //     建立跨队列内存可见性（零等待开销），且无需与主线程争用 VulkanQueueLock；
                //   - 仅 Transfer 阶段等待 rxAcquireSemaphore，Compute 立即开工。
                boolean dedicated = this.usingDedicatedQueue && this.rxDedicatedQueue != null;
                VkSemaphoreSubmitInfo.Buffer waitSemInfo;
                if (dedicated && sem != 0L && cur.submitIndex > 0L) {
                    waitSemInfo = VkSemaphoreSubmitInfo.calloc(2, stack);
                    waitSemInfo.get(0).sType$Default()
                            .semaphore(rxAcquireSemaphore)
                            .value(0L)
                            .stageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR);
                    waitSemInfo.get(1).sType$Default()
                            .semaphore(sem)
                            .value(cur.submitIndex)
                            .stageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR);
                } else {
                    waitSemInfo = VkSemaphoreSubmitInfo.calloc(1, stack);
                    waitSemInfo.sType$Default()
                            .semaphore(rxAcquireSemaphore)
                            .value(0L)
                            .stageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR);
                }

                VkCommandBufferSubmitInfo.Buffer cmdInfo = VkCommandBufferSubmitInfo.calloc(1, stack);
                cmdInfo.sType$Default().commandBuffer(rxCommandBuffer);

                VkSemaphoreSubmitInfo.Buffer sigSemInfo = VkSemaphoreSubmitInfo.calloc(1, stack);
                sigSemInfo.sType$Default()
                        .semaphore(presentSem)
                        .value(0L)
                        .stageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);

                VkSubmitInfo2.Buffer submitInfo = VkSubmitInfo2.calloc(1, stack);
                submitInfo.sType$Default()
                        .pWaitSemaphoreInfos(waitSemInfo)
                        .pCommandBufferInfos(cmdInfo)
                        .pSignalSemaphoreInfos(sigSemInfo);

                int subRes;
                long submitDoneNs;
                if (dedicated) {
                    subRes = KHRSynchronization2.vkQueueSubmit2KHR(rxDedicatedQueue, submitInfo, rxFence);
                    submitDoneNs = System.nanoTime();
                } else {
                    VkQueue gfxQueue = dev.graphicsQueue().vkQueue();
                    VulkanQueueLock.lock();
                    try {
                        subRes = KHRSynchronization2.vkQueueSubmit2KHR(gfxQueue, submitInfo, rxFence);
                        submitDoneNs = System.nanoTime();
                    } finally {
                        VulkanQueueLock.unlock();
                    }
                }
                checkVk(subRes, "vkQueueSubmit2KHR(rx)");
                rxTimestampPending = recordTimestamps;

                // Present：1:1 模式下按需补齐原生 Reflex / Anti-Lag 2 PRESENT 标记与 PresentID 归因
                VkPresentInfoKHR presentInfo = VkPresentInfoKHR.calloc(stack)
                        .sType$Default()
                        .pWaitSemaphores(stack.longs(presentSem))
                        .swapchainCount(1)
                        .pSwapchains(stack.longs(swapchain))
                        .pImageIndices(stack.ints(imgIdx));

                long nativeFrameId = (!explicitTargetFps) ? cur.reflexFrameId : 0L;
                long savedNativePNext = (nativeFrameId > 0L)
                        ? io.tythee.vulkan.VulkanLatencyManager.INSTANCE.beforeAsyncQueuePresent(nativeFrameId, presentInfo, stack)
                        : presentInfo.pNext();
                int presRes;
                try {
                    if (dedicated) {
                        presRes = KHRSwapchain.vkQueuePresentKHR(rxDedicatedQueue, presentInfo);
                    } else {
                        VkQueue presQueue = surface.reflex$getPresentQueue();
                        VulkanQueueLock.lock();
                        try {
                            presRes = KHRSwapchain.vkQueuePresentKHR(presQueue, presentInfo);
                        } finally {
                            VulkanQueueLock.unlock();
                        }
                    }
                } finally {
                    if (nativeFrameId > 0L) {
                        io.tythee.vulkan.VulkanLatencyManager.INSTANCE.afterAsyncQueuePresent(
                                nativeFrameId, presentInfo, savedNativePNext);
                    }
                }
                if (presRes == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
                    surface.reflex$markOutOfDate();
                    swapchainNeedsReconfig = true;
                } else if (presRes == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                    surface.reflex$markSuboptimal();
                    swapchainNeedsReconfig = true;
                } else if (presRes != VK10.VK_SUCCESS) {
                    checkVk(presRes, "vkQueuePresentKHR(rx)");
                }

                if (committedVBlankTargetNs > 0L) {
                    nextVBlankTargetNs = committedVBlankTargetNs;
                    lastSubmittedVBlankTargetNs = committedVBlankTargetNs;
                    lastSubmittedVBlankPeriodNs = committedVBlankPeriodNs;
                    long stepNs = committedVBlankPeriodNs * Math.max(1, vblankStepDiv);
                    this.publishedBeatNs = committedVBlankTargetNs;
                    this.publishedPeriodNs = stepNs;
                    this.publishedBeatIsVBlank = true;
                    long projectedGpuDoneNs = submitDoneNs + pacer.getSmoothedGpuWorkNs();
                    long lateByNs = projectedGpuDoneNs - committedVBlankTargetNs;
                    pacer.recordVBlankOutcome(missedVBlankBeatThisCycle, lateByNs, committedVBlankPeriodNs);
                    long nextLeadNs = pacer.computeVBlankLeadNs(committedVBlankPeriodNs);
                    this.publishedVBlankLeadNs = nextLeadNs;
                    this.publishedNextWarpStartNs = committedVBlankTargetNs + stepNs - nextLeadNs;
                } else if (committedPhaseIntervalNs <= 0L) {
                    this.publishedBeatNs = 0L;
                    this.publishedPeriodNs = 0L;
                    this.publishedNextWarpStartNs = 0L;
                }
            }

            long doneNs = System.nanoTime();
            if (committedVBlankTargetNs > 0L) {
                // VBlank 状态与闭环反馈已在提交后立即更新
            } else if (committedPhaseIntervalNs > 0L) {
                long nextTarget = FrameWarpPacing.advancePhaseTarget(
                        nextPhaseTargetNs, phaseWakeNs, committedPhaseIntervalNs);
                if (doneNs > nextTarget + (committedPhaseIntervalNs >>> 1)) {
                    nextTarget = doneNs + committedPhaseIntervalNs;
                }
                nextPhaseTargetNs = nextTarget;
                this.publishedBeatNs = nextTarget;
                this.publishedPeriodNs = committedPhaseIntervalNs;
                this.publishedBeatIsVBlank = false;
                this.publishedNextWarpStartNs = nextTarget;
            }

            if (lastPresentNs > 0L) {
                long dt = doneNs - lastPresentNs;
                if (dt > 0L && dt < 2_000_000_000L) {
                    smoothedPresentIntervalNs = (smoothedPresentIntervalNs <= 0.0)
                            ? dt : (smoothedPresentIntervalNs * 0.85 + dt * 0.15);
                }
            }
            lastPresentNs = doneNs;
            lastPresentedFrameSeq = cur.frameSeq;
            lastPresentedPose = poseValidForCur ? livePose : null;

            double rxHz = (smoothedPresentIntervalNs > 100_000.0)
                    ? (1_000_000_000.0 / smoothedPresentIntervalNs) : 0.0;
            double recordMs = (doneNs - warpStartNs) / 1_000_000.0;
            double frameAgeMs = Math.max(0.0, (warpStartNs - cur.extractTimestampNs) / 1_000_000.0);

            FrameWarpState.INSTANCE.recordAsyncPresent(
                    cur.mode6DoF,
                    cur.irisActive,
                    cur.hasHud,
                    useHistory,
                    cur.handLayered,
                    configuredTargetFps,
                    presentMode,
                    vsyncMode,
                    vblankAlignedThisCycle,
                    this.usingDedicatedQueue,
                    dYawDeg,
                    dPitchDeg,
                    dPosBlocks,
                    recordMs,
                    frameAgeMs,
                    rxHz);
            return true;
        } finally {
            mailbox.releaseReadPair();
        }
    }

    /**
     * 在 {@code rxFence} 就绪后无阻塞回读上一帧 Warp+Blit 的硬件 GPU 时间戳，
     * 换算为精确纳秒耗时并馈入 {@link FrameWarpPacing.AdaptivePacer}。
     */
    private void readCompletedGpuTimestamp(VkDevice vkDev) {
        if (!rxTimestampPending || rxTimestampPool == VK10.VK_NULL_HANDLE || rxTimestampPeriodNs <= 0.0) {
            rxTimestampPending = false;
            return;
        }
        rxTimestampPending = false;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer ts = stack.mallocLong(3);
            int res = VK10.vkGetQueryPoolResults(
                    vkDev, rxTimestampPool, 0, 3, ts, 8L, VK10.VK_QUERY_RESULT_64_BIT);
            if (res == VK10.VK_SUCCESS) {
                long t0 = ts.get(0);
                long t1 = ts.get(1);
                long t2 = ts.get(2);
                long warpTicks;
                long blitGapTicks;
                if (rxTimestampValidBits > 0 && rxTimestampValidBits < 64) {
                    long mask = (1L << rxTimestampValidBits) - 1L;
                    warpTicks = (t1 - t0) & mask;
                    blitGapTicks = (t2 - t1) & mask;
                } else {
                    warpTicks = t1 - t0;
                    blitGapTicks = t2 - t1;
                }
                if (warpTicks > 0L) {
                    long warpNs = Math.round((double) warpTicks * rxTimestampPeriodNs);
                    long blitGapNs = (blitGapTicks > 0L)
                            ? Math.round((double) blitGapTicks * rxTimestampPeriodNs)
                            : 0L;
                    // 若 Blit 段等待超过 1.5ms，说明包含了 FIFO 交换链 rxAcquireSemaphore 等待而非真实 Blit 开销，
                    // 仅取纯 Compute Warp + 常规 Blit 估算，避免 FIFO 背压反向推高 VBlank 提前量。
                    long gpuNs = (blitGapNs > 0L && blitGapNs <= 1_500_000L)
                            ? (warpNs + blitGapNs)
                            : (warpNs + 100_000L);
                    pacer.recordMeasuredGpuWorkNs(gpuNs);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void spinUntil(long targetTimeNs) {
        while (System.nanoTime() < targetTimeNs) {
            Thread.onSpinWait();
        }
    }

    private static float wrapAngleDeltaDeg(float diff) {
        float d = diff % 360.0f;
        if (d > 180.0f) d -= 360.0f;
        if (d < -180.0f) d += 360.0f;
        return d;
    }

    private static void recordComputeBarrier(
            VkCommandBuffer cb, MemoryStack stack, long srcStage, long srcAccess, long dstStage, long dstAccess) {
        VkMemoryBarrier2.Buffer mb = VkMemoryBarrier2.calloc(1, stack);
        mb.sType$Default()
                .srcStageMask(srcStage)
                .srcAccessMask(srcAccess)
                .dstStageMask(dstStage)
                .dstAccessMask(dstAccess);
        VkDependencyInfo dep = VkDependencyInfo.calloc(stack)
                .sType$Default()
                .pMemoryBarriers(mb);
        KHRSynchronization2.vkCmdPipelineBarrier2KHR(cb, dep);
    }

    private static long querySemaphoreCounter(VkDevice vkDevice, long semaphore) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer pVal = stack.mallocLong(1);
            int res = VK12.vkGetSemaphoreCounterValue(vkDevice, semaphore, pVal);
            return (res == VK10.VK_SUCCESS) ? pVal.get(0) : 0L;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static int waitSemaphoreTimed(VkDevice vkDevice, long semaphore, long targetValue, long timeoutNs) {
        if (vkDevice == null || semaphore == 0L || targetValue <= 0L || timeoutNs <= 0L) {
            return VK10.VK_ERROR_UNKNOWN;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSemaphoreWaitInfo waitInfo = VkSemaphoreWaitInfo.calloc(stack)
                    .sType$Default()
                    .flags(0)
                    .semaphoreCount(1)
                    .pSemaphores(stack.longs(semaphore))
                    .pValues(stack.longs(targetValue));
            return VK12.vkWaitSemaphores(vkDevice, waitInfo, timeoutNs);
        } catch (Throwable ignored) {
            return VK10.VK_ERROR_UNKNOWN;
        }
    }

    private void ensureReceiverVulkanResources(VulkanDevice dev, VulkanFrameWarpEngine engine) {
        VkDevice vkDev = dev.vkDevice();
        if (rxVkDevice == vkDev && rxCommandPool != VK10.VK_NULL_HANDLE) {
            return;
        }
        destroyReceiverVulkanResources();
        this.rxVkDevice = vkDev;
        this.rxVma = dev.vma();

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // 优先绑定 VulkanBackendQueueMixin 预留的同族高优先级独立队列；不可用时无缝回退共享图形队列
            this.rxDedicatedQueue = null;
            this.usingDedicatedQueue = false;
            int gfxFamily = dev.graphicsQueue().queueFamilyIndex();
            VulkanDedicatedQueueRegistry.QueueInfo qInfo = VulkanDedicatedQueueRegistry.get(vkDev);
            if (qInfo != null && qInfo.graphicsFamilyIndex == gfxFamily && qInfo.dedicatedQueueIndex > 0) {
                PointerBuffer pQueue = stack.callocPointer(1);
                VK12.vkGetDeviceQueue(vkDev, qInfo.graphicsFamilyIndex, qInfo.dedicatedQueueIndex, pQueue);
                long qHandle = pQueue.get(0);
                long mainGfxHandle = dev.graphicsQueue().vkQueue() != null
                        ? dev.graphicsQueue().vkQueue().address() : 0L;
                if (qHandle != 0L && qHandle != mainGfxHandle) {
                    this.rxDedicatedQueue = new VkQueue(qHandle, vkDev);
                    this.usingDedicatedQueue = true;
                    ReflexClient.LOGGER.info(
                            "[Reflex FrameWarp] 异步接收器已绑定独立高优先级 Vulkan 队列 (family={}, queueIdx={})",
                            qInfo.graphicsFamilyIndex, qInfo.dedicatedQueueIndex);
                }
            }

            VkCommandPoolCreateInfo poolCi = VkCommandPoolCreateInfo.calloc(stack)
                    .sType$Default()
                    .flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                    .queueFamilyIndex(gfxFamily);
            LongBuffer pPool = stack.mallocLong(1);
            checkVk(VK10.vkCreateCommandPool(vkDev, poolCi, null, pPool), "vkCreateCommandPool(rx)");
            rxCommandPool = pPool.get(0);

            VkCommandBufferAllocateInfo cbAi = VkCommandBufferAllocateInfo.calloc(stack)
                    .sType$Default()
                    .commandPool(rxCommandPool)
                    .level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                    .commandBufferCount(1);
            PointerBuffer pCb = stack.mallocPointer(1);
            checkVk(VK10.vkAllocateCommandBuffers(vkDev, cbAi, pCb), "vkAllocateCommandBuffers(rx)");
            rxCommandBuffer = new VkCommandBuffer(pCb.get(0), vkDev);

            VkFenceCreateInfo fenceCi = VkFenceCreateInfo.calloc(stack)
                    .sType$Default()
                    .flags(VK10.VK_FENCE_CREATE_SIGNALED_BIT);
            LongBuffer pFence = stack.mallocLong(1);
            checkVk(VK10.vkCreateFence(vkDev, fenceCi, null, pFence), "vkCreateFence(rx)");
            rxFence = pFence.get(0);

            // 创建 2 槽硬件 GPU 时间戳池（若设备队列族支持时间戳），精确测量单帧 Warp+Blit 耗时
            this.rxTimestampPool = VK10.VK_NULL_HANDLE;
            this.rxTimestampPeriodNs = 0.0;
            this.rxTimestampValidBits = 0;
            this.rxTimestampPending = false;
            try {
                VkPhysicalDeviceProperties physProps = VkPhysicalDeviceProperties.calloc(stack);
                VK10.vkGetPhysicalDeviceProperties(vkDev.getPhysicalDevice(), physProps);
                float tsPeriod = physProps.limits().timestampPeriod();
                IntBuffer pQfCount = stack.mallocInt(1);
                VK10.vkGetPhysicalDeviceQueueFamilyProperties(vkDev.getPhysicalDevice(), pQfCount, null);
                int qfCount = pQfCount.get(0);
                int validBits = 0;
                if (qfCount > gfxFamily && gfxFamily >= 0) {
                    VkQueueFamilyProperties.Buffer qfProps = VkQueueFamilyProperties.calloc(qfCount, stack);
                    VK10.vkGetPhysicalDeviceQueueFamilyProperties(vkDev.getPhysicalDevice(), pQfCount, qfProps);
                    validBits = qfProps.get(gfxFamily).timestampValidBits();
                }
                if (tsPeriod > 0.0f && Float.isFinite(tsPeriod) && validBits > 0) {
                    VkQueryPoolCreateInfo qpCi = VkQueryPoolCreateInfo.calloc(stack)
                            .sType$Default()
                            .queryType(VK10.VK_QUERY_TYPE_TIMESTAMP)
                            .queryCount(3);
                    LongBuffer pQp = stack.mallocLong(1);
                    if (VK10.vkCreateQueryPool(vkDev, qpCi, null, pQp) == VK10.VK_SUCCESS) {
                        this.rxTimestampPool = pQp.get(0);
                        this.rxTimestampPeriodNs = tsPeriod;
                        this.rxTimestampValidBits = validBits;
                    }
                }
            } catch (Throwable ignored) {
                this.rxTimestampPool = VK10.VK_NULL_HANDLE;
                this.rxTimestampPeriodNs = 0.0;
                this.rxTimestampValidBits = 0;
            }

            VkSemaphoreCreateInfo semCi = VkSemaphoreCreateInfo.calloc(stack).sType$Default();
            LongBuffer pSem = stack.mallocLong(1);
            checkVk(VK10.vkCreateSemaphore(vkDev, semCi, null, pSem), "vkCreateSemaphore(rxAcq)");
            rxAcquireSemaphore = pSem.get(0);
            for (int i = 0; i < MAX_SWAPCHAIN_IMAGES; i++) {
                checkVk(VK10.vkCreateSemaphore(vkDev, semCi, null, pSem), "vkCreateSemaphore(rxPres)");
                rxPresentSemaphores[i] = pSem.get(0);
            }

            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(4, stack);
            poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1);
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(7);
            poolSizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(2);
            poolSizes.get(3).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(5);

            VkDescriptorPoolCreateInfo dpCi = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType$Default()
                    .maxSets(1)
                    .pPoolSizes(poolSizes);
            LongBuffer pDp = stack.mallocLong(1);
            checkVk(VK10.vkCreateDescriptorPool(vkDev, dpCi, null, pDp), "vkCreateDescriptorPool(rx)");
            rxDescriptorPool = pDp.get(0);

            VkDescriptorSetAllocateInfo dsAi = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType$Default()
                    .descriptorPool(rxDescriptorPool)
                    .pSetLayouts(stack.longs(engine.getWarpSetLayout()));
            LongBuffer pDs = stack.mallocLong(1);
            checkVk(VK10.vkAllocateDescriptorSets(vkDev, dsAi, pDs), "vkAllocateDescriptorSets(rx)");
            rxDescriptorSet = pDs.get(0);

            VkBufferCreateInfo uboCi = VkBufferCreateInfo.calloc(stack)
                    .sType$Default()
                    .size(512L)
                    .usage(VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo uboAllocCi = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_AUTO)
                    .flags(Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT
                            | Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
            VmaAllocationInfo outInfo = VmaAllocationInfo.calloc(stack);
            LongBuffer pBuf = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            checkVk(Vma.vmaCreateBuffer(rxVma, uboCi, uboAllocCi, pBuf, pAlloc, outInfo), "vmaCreateBuffer(rxUbo)");
            rxUboBuffer = pBuf.get(0);
            rxUboAlloc = pAlloc.get(0);
            rxUboMappedAddr = outInfo.pMappedData();
        }
    }

    private void waitRxFenceQuietly() {
        VkDevice vkDev = this.rxVkDevice;
        long fence = this.rxFence;
        if (vkDev != null && fence != VK10.VK_NULL_HANDLE) {
            try {
                VK10.vkWaitForFences(vkDev, fence, true, FENCE_TIMEOUT_NS);
            } catch (Throwable ignored) {
            }
        }
        VkQueue dedQ = this.rxDedicatedQueue;
        if (dedQ != null) {
            try {
                VK10.vkQueueWaitIdle(dedQ);
            } catch (Throwable ignored) {
            }
        }
    }

    private synchronized void destroyReceiverVulkanResources() {
        VkDevice vkDev = this.rxVkDevice;
        long vma = this.rxVma;
        if (vkDev != null) {
            waitRxFenceQuietly();
            if (vma != 0L && rxUboBuffer != VK10.VK_NULL_HANDLE && rxUboAlloc != 0L) {
                try { Vma.vmaDestroyBuffer(vma, rxUboBuffer, rxUboAlloc); } catch (Throwable ignored) {}
            }
            rxUboBuffer = VK10.VK_NULL_HANDLE;
            rxUboAlloc = 0L;
            rxUboMappedAddr = 0L;

            if (rxDescriptorPool != VK10.VK_NULL_HANDLE) {
                try { VK10.vkDestroyDescriptorPool(vkDev, rxDescriptorPool, null); } catch (Throwable ignored) {}
                rxDescriptorPool = VK10.VK_NULL_HANDLE;
                rxDescriptorSet = VK10.VK_NULL_HANDLE;
            }
            if (rxAcquireSemaphore != VK10.VK_NULL_HANDLE) {
                try { VK10.vkDestroySemaphore(vkDev, rxAcquireSemaphore, null); } catch (Throwable ignored) {}
                rxAcquireSemaphore = VK10.VK_NULL_HANDLE;
            }
            for (int i = 0; i < MAX_SWAPCHAIN_IMAGES; i++) {
                if (rxPresentSemaphores[i] != VK10.VK_NULL_HANDLE) {
                    try { VK10.vkDestroySemaphore(vkDev, rxPresentSemaphores[i], null); } catch (Throwable ignored) {}
                    rxPresentSemaphores[i] = VK10.VK_NULL_HANDLE;
                }
            }
            if (rxTimestampPool != VK10.VK_NULL_HANDLE) {
                try { VK10.vkDestroyQueryPool(vkDev, rxTimestampPool, null); } catch (Throwable ignored) {}
                rxTimestampPool = VK10.VK_NULL_HANDLE;
            }
            rxTimestampPeriodNs = 0.0;
            rxTimestampValidBits = 0;
            rxTimestampPending = false;
            if (rxFence != VK10.VK_NULL_HANDLE) {
                try { VK10.vkDestroyFence(vkDev, rxFence, null); } catch (Throwable ignored) {}
                rxFence = VK10.VK_NULL_HANDLE;
            }
            if (rxCommandPool != VK10.VK_NULL_HANDLE) {
                try { VK10.vkDestroyCommandPool(vkDev, rxCommandPool, null); } catch (Throwable ignored) {}
                rxCommandPool = VK10.VK_NULL_HANDLE;
                rxCommandBuffer = null;
            }
        }
        this.rxVkDevice = null;
        this.rxVma = 0L;
        this.rxDedicatedQueue = null;
        this.usingDedicatedQueue = false;
    }

    private void tripFault(String reason, Throwable t) {
        this.faulted = true;
        this.enabled = false;
        this.pauseRequested = true;
        FrameWarpState.INSTANCE.setFault("async:" + reason);
        ReflexClient.LOGGER.error("[Reflex FrameWarp] 独立异步接收器异常，已自动熔断回退 ({}): {}", reason, t.toString(), t);
    }

    private static boolean mat4Close(Matrix4f a, Matrix4f b) {
        return Math.abs(a.m00() - b.m00()) < 1e-5f
                && Math.abs(a.m01() - b.m01()) < 1e-5f
                && Math.abs(a.m02() - b.m02()) < 1e-5f
                && Math.abs(a.m03() - b.m03()) < 1e-5f
                && Math.abs(a.m10() - b.m10()) < 1e-5f
                && Math.abs(a.m11() - b.m11()) < 1e-5f
                && Math.abs(a.m12() - b.m12()) < 1e-5f
                && Math.abs(a.m13() - b.m13()) < 1e-5f
                && Math.abs(a.m20() - b.m20()) < 1e-5f
                && Math.abs(a.m21() - b.m21()) < 1e-5f
                && Math.abs(a.m22() - b.m22()) < 1e-5f
                && Math.abs(a.m23() - b.m23()) < 1e-5f
                && Math.abs(a.m30() - b.m30()) < 1e-5f
                && Math.abs(a.m31() - b.m31()) < 1e-5f
                && Math.abs(a.m32() - b.m32()) < 1e-5f
                && Math.abs(a.m33() - b.m33()) < 1e-5f;
    }

    private static void checkVk(int res, String op) {
        if (res != VK10.VK_SUCCESS) {
            throw new IllegalStateException(op + " failed with VkResult=" + res);
        }
    }
}
//?}