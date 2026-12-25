package io.tythee.warp;

//? if gte_26_3 {
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import io.tythee.AlignmentMonitor;
import io.tythee.DeadlinePacer;
import io.tythee.DisplayConsumer;
import io.tythee.FrameDeadlinePolicy;
import io.tythee.ReflexClient;
import io.tythee.ReflexScheduler;
import io.tythee.config.ModConfig;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.NVComputeOccupancyPriority;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VKCapabilitiesDevice;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputeOccupancyPriorityParametersNV;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandBufferSubmitInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageCopy;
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

    private static final int MAX_SWAPCHAIN_IMAGES = 12;
    private static final int VK_ERROR_FULL_SCREEN_EXCLUSIVE_MODE_LOST_EXT = -1000255000;
    private static final int UBO_USED_BYTES = WarpComputeRecorder.UBO_USED_BYTES;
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
    private volatile boolean rxSemaphoresDirty = false;
    private volatile long watcherTargetSubmitIndex = 0L;
    /** F2 截图在图形队列读取 warpOutStorageImage 时设置的栅栏序号，完工前异步接收器绝不覆写 warpOut。 */
    private volatile long minSubmitIndexBeforeNextWrite = 0L;

    private volatile VulkanSwapchainAccess boundSurface = null;
    private volatile long boundSubmitSemaphore = 0L;
    private volatile double targetRefreshHz = 120.0;
    private volatile boolean onPrimaryMonitor = true;
    private volatile boolean vsyncEnabled = false;
    private volatile long publishedVBlankLeadNs =
            FrameWarpPacing.DEFAULT_RX_GPU_WORK_NS + FrameWarpPacing.AdaptivePacer.INITIAL_EXTRA_LEAD_NS + 250_000L;
    private volatile FrameDeadlinePolicy.ConsumerSignal publishedConsumerSignal = null;
    private volatile long publishedNextWarpStartNs = 0L;

    // 接收器线程独占的 Vulkan 对象（仅在 workerThread 上创建/使用，暂停或退出后销毁）
    private volatile VkDevice rxVkDevice = null;
    private long rxVma = 0L;
    private volatile VkQueue rxDedicatedQueue = null;
    private volatile boolean usingDedicatedQueue = false;
    private volatile boolean usingAsyncComputeQueue = false;
    private volatile boolean useNvComputeOccupancyPriority = false;
    private int rxQueueFamilyIndex = -1;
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
    private final Matrix4f prevNewVP = new Matrix4f();
    private final Vector3f prevDeltaPosOldMinusNew = new Vector3f();
    private final double[] liveEvalPosScratch = new double[3];
    /** 接收器线程独占的 6DoF 无死区自适应 Tick 轨迹平滑播放头（零锁、零每帧分配）。 */
    private final TickTrajectoryBuffer.Playhead tickPlayhead = new TickTrajectoryBuffer.Playhead();

    // 空洞时域淡入双槽乒乓状态（仅异步接收器线程读写，分辨率/世界/纪元切换或暂停时清零）
    private int temporalWriteSlot = 0;
    private boolean temporalHistoryValid = false;
    private boolean prevTemporalUse6DoF = false;
    private double prevTemporalCamX = 0.0;
    private double prevTemporalCamY = 0.0;
    private double prevTemporalCamZ = 0.0;
    private long prevTemporalContinuityEpoch = 0L;
    private int prevTemporalDstW = 0;
    private int prevTemporalDstH = 0;
    private long lastSeenWorldFrameSeq = 0L;
    private long lastSeenWorldFrameNs = 0L;
    private long smoothedWorldFrameIntervalNs = 0L;

    // 消费端呈现去重（直接比对上次实际呈现的帧序号与完整相机位姿）、目标帧率相位锁步与统一离散截止点节拍器
    private final FrameWarpPacing.AdaptivePacer pacer = new FrameWarpPacing.AdaptivePacer();
    /** 主线程最新视角位姿到异步重投影起跑点的对齐探针（err = warpStart - viewOrigin，>3ms 记为错过新鲜位姿窗）。 */
    private final AlignmentMonitor poseAlignMonitor = AlignmentMonitor.deadline("pose->warp", 3_000_000L, false);
    private volatile long lastPresentedFrameSeq = 0L;
    private FrameMailbox.LiveCameraPose lastPresentedPose = null;
    private long lastPresentNs = 0L;
    private double smoothedPresentIntervalNs = 0.0;
    private long nextParkNanos = IDLE_PARK_FALLBACK_NS;
    private boolean nextParkIsPacing = false;
    private long nextPhaseTargetNs = 0L;
    private long lastPhaseIntervalNs = 0L;
    private long lastSubmittedVBlankTargetNs = 0L;
    private long lastSubmittedVBlankPeriodNs = 0L;
    private boolean lastSubmittedMarkedLate = false;
    private boolean lastCycleVsyncMode = false;
    // 1 秒诊断窗口统计（仅 enableDiagnosticLogging 时输出，定位接收器各阶段耗时与长尾尖峰）
    private long diagWindowStartNs = 0L;
    private int diagCount = 0;
    private int diagIdentityCount = 0;
    private int diag6DoFCount = 0;
    private long diagWarpGpuSumNs = 0L;
    private long diagWarpGpuMaxNs = 0L;
    private long diagCopyGpuSumNs = 0L;
    private long diagCopyGpuMaxNs = 0L;
    private int diagGpuSampleCount = 0;
    private long diagFenceWaitSumNs = 0L;
    private long diagFenceWaitMaxNs = 0L;
    private long diagAcquireMaxNs = 0L;
    private long diagSubmitMaxNs = 0L;
    private long diagPresentMaxNs = 0L;
    private long diagIntervalMaxNs = 0L;
    private int diagDtOverCount = 0;
    private long diagParkOverMaxNs = 0L;
    private long diagWakeLateMaxNs = 0L;
    private int diagAnchJumpCount = 0;
    private long diagAnchJumpMaxNs = 0L;
    private long diagLastVbAnchorNs = 0L;
    private long diagLastVbPeriodNs = 0L;
    private long lastSubDoneNs = 0L;
    private final long[] vblankClockScratch = new long[2];
    private final long[] asyncPresentIdScratch = new long[1];
    private final FrameDeadlinePolicy.ConsumerSignal rxDisplaySignal = new FrameDeadlinePolicy.ConsumerSignal();
    private final FrameDeadlinePolicy.ConsumerSignal rxEffectiveDisplaySignal = new FrameDeadlinePolicy.ConsumerSignal();
    private final FrameDeadlinePolicy.DeadlinePlan rxDeadlinePlan = new FrameDeadlinePolicy.DeadlinePlan();

    private AsyncWarpReceiver() {
    }

    public void setVsyncEnabled(boolean enabled) {
        this.vsyncEnabled = enabled;
    }

    public void setMinSubmitIndexBeforeNextWrite(long submitIndex) {
        if (submitIndex > 0L) {
            long cur = this.minSubmitIndexBeforeNextWrite;
            if (submitIndex > cur) {
                this.minSubmitIndexBeforeNextWrite = submitIndex;
            }
        }
    }

    public long getPublishedVBlankLeadNs() {
        return this.publishedVBlankLeadNs;
    }

    /** 返回本接收器已发布的周期消费信号快照（尚未产拍或处于透传态时为 {@code null}）。 */
    public FrameDeadlinePolicy.ConsumerSignal getPublishedConsumerSignal() {
        return this.publishedConsumerSignal;
    }

    /**
     * 解析本接收器面向紧邻上游（世界渲染）的实时消费信号（由主线程无锁调用，零堆分配）：
     * 从 {@link DisplayConsumer} 采样显示器信号，再由 {@link FrameWarpPacing#resolveReceiverUpstreamSignal}
     * 按当前多倍补帧 / 1:1 透传模式决定吸收或透传 VRR / VBlank 信号。
     */
    public void resolveUpstreamSignal(
            long nowNs,
            boolean multiFrameAsync,
            boolean vsyncActive,
            boolean vrrEnabled,
            boolean windowIconified,
            long[] callerVBlankScratch,
            FrameDeadlinePolicy.ConsumerSignal callerDisplayScratch,
            FrameDeadlinePolicy.ConsumerSignal out) {
        DisplayConsumer.sample(
                this.targetRefreshHz,
                vsyncActive,
                vrrEnabled,
                windowIconified,
                this.onPrimaryMonitor,
                true,
                callerVBlankScratch,
                callerDisplayScratch);
        FrameWarpPacing.resolveReceiverUpstreamSignal(
                nowNs,
                multiFrameAsync,
                callerDisplayScratch,
                this.publishedConsumerSignal,
                this.publishedVBlankLeadNs,
                out);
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
        this.tickPlayhead.reset();
        this.lastPresentNs = 0L;
        this.smoothedPresentIntervalNs = 0.0;
        this.nextParkIsPacing = false;
        this.nextPhaseTargetNs = 0L;
        this.lastPhaseIntervalNs = 0L;
        this.lastSubmittedVBlankTargetNs = 0L;
        this.lastSubmittedVBlankPeriodNs = 0L;
        this.lastSubmittedMarkedLate = false;
        this.lastSubDoneNs = 0L;
        this.publishedConsumerSignal = null;
        this.publishedNextWarpStartNs = 0L;
        this.pacer.resetSession();
        this.poseAlignMonitor.resetWindow();
        this.temporalHistoryValid = false;
        this.prevTemporalUse6DoF = false;
        this.prevTemporalDstW = 0;
        this.prevTemporalDstH = 0;
        this.lastSeenWorldFrameSeq = 0L;
        this.lastSeenWorldFrameNs = 0L;
        this.smoothedWorldFrameIntervalNs = 0L;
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
        if (faulted || surface == null || submitSemaphore == 0L || surface.reflex$isOutOfDateOrSuboptimal()) {
            return;
        }
        boolean transitionedFromPaused;
        synchronized (stateLock) {
            if (surface.reflex$isOutOfDateOrSuboptimal()) {
                return;
            }
            transitionedFromPaused = !this.enabled;
            this.boundSurface = surface;
            this.boundSubmitSemaphore = submitSemaphore;
            this.swapchainNeedsReconfig = false;
            ensureThreadStartedLocked();
            this.enabled = true;
            this.pauseRequested = false;
            stateLock.notifyAll();
        }
        if (transitionedFromPaused) {
            io.tythee.vulkan.VulkanLatencyManager.INSTANCE.cancelHardwareScanoutObservationIfActive();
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
        io.tythee.vulkan.VulkanLatencyManager.INSTANCE.cancelHardwareScanoutObservation();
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
            this.rxSemaphoresDirty = false;
            this.minSubmitIndexBeforeNextWrite = 0L;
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
                if (!presented && running && !pauseRequested && !swapchainNeedsReconfig) {
                    long parkNs = nextParkNanos;
                    boolean pacingPark = nextParkIsPacing;
                    if (parkNs > 50_000L) {
                        long parkStartNs = System.nanoTime();
                        LockSupport.parkNanos(parkNs);
                        if (pacingPark && running && !pauseRequested) {
                            long parkElapsedNs = System.nanoTime() - parkStartNs;
                            pacer.recordParkElapsedNs(parkElapsedNs, parkNs);
                            if (parkElapsedNs >= parkNs - 50_000L) {
                                long overNs = Math.max(0L, parkElapsedNs - parkNs);
                                if (overNs > diagParkOverMaxNs) {
                                    diagParkOverMaxNs = overNs;
                                }
                            }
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

        ensureReceiverVulkanResources(dev, engine, surface);

        long completedSubmit = querySemaphoreCounter(dev.vkDevice(), sem);
        if (completedSubmit <= 0L) {
            return false;
        }
        long minWriteSub = this.minSubmitIndexBeforeNextWrite;
        if (minWriteSub > 0L) {
            if (completedSubmit < minWriteSub) {
                armGpuDoneWatcher(minWriteSub);
                nextParkNanos = IDLE_PARK_FALLBACK_NS;
                nextParkIsPacing = false;
                return false;
            }
            this.minSubmitIndexBeforeNextWrite = 0L;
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
            pacer.resetTarget();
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
                pacer.resetTarget();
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
        long fenceWaitNsThisCycle = Math.max(0L, fenceDoneNs - fenceStartNs);
        diagFenceWaitSumNs += fenceWaitNsThisCycle;
        if (fenceWaitNsThisCycle > diagFenceWaitMaxNs) {
            diagFenceWaitMaxNs = fenceWaitNsThisCycle;
        }
        long lastWarpGpuNs = readCompletedGpuTimestamp(dev.vkDevice());
        // 将实测 Submit -> Fence 端到端周转耗时（覆盖 WDDM 并发派发尖峰）纳入 32 帧 GPU 尾部估计
        if (fenceWaitNsThisCycle > 50_000L && lastSubDoneNs > 0L) {
            long subToFenceNs = Math.max(0L, fenceDoneNs - lastSubDoneNs);
            if (subToFenceNs > lastWarpGpuNs && subToFenceNs < 12_000_000L) {
                pacer.recordMeasuredGpuWorkNs(subToFenceNs);
            }
        }
        if (lastSubmittedVBlankTargetNs > 0L) {
            if (fenceWaitNsThisCycle > 100_000L && fenceDoneNs > lastSubmittedVBlankTargetNs) {
                long actualLateNs = fenceDoneNs - lastSubmittedVBlankTargetNs;
                long refPeriod = (lastSubmittedVBlankPeriodNs > 0L) ? lastSubmittedVBlankPeriodNs : 4_166_667L;
                if (actualLateNs < refPeriod * 4L && !lastSubmittedMarkedLate) {
                    pacer.recordFenceLateCorrection(actualLateNs, refPeriod);
                }
            }
            lastSubmittedVBlankTargetNs = 0L;
            lastSubmittedVBlankPeriodNs = 0L;
            lastSubmittedMarkedLate = false;
        }
        if (pauseRequested || !enabled) {
            return false;
        }

        // 统一三态物理消费信号策略门控（在借用信箱槽位与 acquireNextImage 之前完成，保证不提前锁槽且在临界点消费最新世界帧与位姿）：
        //   下游消费者 = DisplayConsumer（只汇报 FREE / VRR(maxRefreshHz) / FIXED_RATE 三类物理事实）；
        //   多倍异步模式下由接收器消费显示器信号并按策略层自行消化 VRR 上限；
        //   1:1 透传模式下仅在带相位 FIXED_RATE 时做 VBlank 前扭曲，VRR 与无相位 FIXED_RATE 透传给上游世界侧处理。
        long committedVBlankTargetNs = 0L;
        long committedVBlankPeriodNs = 0L;
        long committedWakeTargetNs = 0L;
        int committedVBlankStepDiv = 1;
        boolean missedVBlankBeatThisCycle = false;
        long committedPhaseIntervalNs = 0L;
        long phaseWakeNs = 0L;
        boolean vblankAlignedThisCycle = false;

        DisplayConsumer.sample(
                targetRefreshHz,
                vsyncMode,
                vrrAutoCap,
                false,
                onPrimaryMonitor,
                true,
                vblankClockScratch,
                rxDisplaySignal);

        double rxOwnCapHz = 0.0;
        if (explicitTargetFps) {
            double reqHz = Math.max(1.0, Math.min(1000.0, (double) configuredTargetFps));
            // 无相位 FIXED_RATE（副屏/Linux FIFO）且满刷目标：直连交换链硬件 FIFO 背压同步，不叠无锚软件定时器
            boolean unphasedFixed = rxDisplaySignal.isFixedRate() && !rxDisplaySignal.hasFixedPhase();
            double displayFixedHz = rxDisplaySignal.getFixedRateHz();
            boolean deferToHardwareFifo = unphasedFixed && fifoMode
                    && displayFixedHz > 1.0 && reqHz >= displayFixedHz - 0.5;
            if (!deferToHardwareFifo) {
                rxOwnCapHz = (rxDisplaySignal.isFixedRate() && displayFixedHz > 1.0)
                        ? Math.min(reqHz, displayFixedHz)
                        : reqHz;
            }
            rxEffectiveDisplaySignal.copyFrom(rxDisplaySignal);
        } else if (rxDisplaySignal.hasFixedPhase()) {
            rxEffectiveDisplaySignal.copyFrom(rxDisplaySignal);
        } else {
            // 1:1 透传且非带相位 VBlank（FREE / VRR / 无相位 FIFO）：接收器本身零等待即时重投影，限速由上游世界侧承担
            rxEffectiveDisplaySignal.setFree();
        }

        long paceNowNs = System.nanoTime();
        FrameDeadlinePolicy.resolve(
                paceNowNs,
                rxEffectiveDisplaySignal,
                rxOwnCapHz,
                true,
                false,
                FrameWarpPacing.AdaptivePacer.BASE_CPU_RECORD_NS,
                pacer.getSmoothedGpuWorkNs(),
                rxDeadlinePlan);

        if (rxDeadlinePlan.usesConsumerAlignment()) {
            long vbAnchor = rxDeadlinePlan.deadlineAnchorNs;
            long vbPeriod = rxDeadlinePlan.baseLatticePeriodNs;
            if (vbPeriod > 0L && diagLastVbAnchorNs > 0L && Math.abs(vbPeriod - diagLastVbPeriodNs) < 50_000L) {
                long snappedPrev = DeadlinePacer.snapToLattice(diagLastVbAnchorNs, vbAnchor, vbPeriod);
                long phaseShift = Math.abs(snappedPrev - diagLastVbAnchorNs);
                if (phaseShift > diagAnchJumpMaxNs) {
                    diagAnchJumpMaxNs = phaseShift;
                }
                if (phaseShift > 500_000L) {
                    diagAnchJumpCount++;
                }
            }
            diagLastVbAnchorNs = vbAnchor;
            diagLastVbPeriodNs = vbPeriod;
            int vblankStepDiv = rxDeadlinePlan.stepMultiple;
            long rxLeadNs = pacer.computeVBlankLeadNs(vbPeriod);
            this.publishedVBlankLeadNs = rxLeadNs;
            long minCommitWindowNs = pacer.computeMinCommitWindowNs(rxLeadNs);
            long targetVb = pacer.selectVBlankTarget(
                    paceNowNs, vbAnchor, vbPeriod, vblankStepDiv, rxLeadNs, minCommitWindowNs, explicitTargetFps);
            long wakeTargetNs = targetVb - rxLeadNs;
            this.publishedNextWarpStartNs = wakeTargetNs;
            long remainNs = wakeTargetNs - paceNowNs;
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
            missedVBlankBeatThisCycle = pacer.wasLastSelectionSkipped();
            committedVBlankTargetNs = targetVb;
            committedVBlankPeriodNs = vbPeriod;
            committedWakeTargetNs = wakeTargetNs;
            committedVBlankStepDiv = vblankStepDiv;
            vblankAlignedThisCycle = true;
            nextPhaseTargetNs = 0L;
            lastPhaseIntervalNs = 0L;
        } else if (rxDeadlinePlan.mode == FrameDeadlinePolicy.DeadlineMode.SELF_CAP
                && rxDeadlinePlan.capIntervalNs > 0L) {
            long intervalNs = Math.max(1_000_000L, rxDeadlinePlan.capIntervalNs);
            if (intervalNs != lastPhaseIntervalNs) {
                lastPhaseIntervalNs = intervalNs;
                nextPhaseTargetNs = 0L;
            }
            if (nextPhaseTargetNs > 0L) {
                this.publishedNextWarpStartNs = nextPhaseTargetNs;
                long remainNs = nextPhaseTargetNs - paceNowNs;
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
            pacer.resetTarget();
        } else {
            nextPhaseTargetNs = 0L;
            lastPhaseIntervalNs = 0L;
            pacer.resetTarget();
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
            if (cur == null
                    || cur.width != engine.getSrcWidth() || cur.height != engine.getSrcHeight()
                    || cur.dstWidth != engine.getDstWidth() || cur.dstHeight != engine.getDstHeight()) {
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
            long acqStartNs = System.nanoTime();
            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer pImg = stack.mallocInt(1);
                int acqRes = KHRSwapchain.vkAcquireNextImageKHR(
                        dev.vkDevice(), swapchain, ACQUIRE_TIMEOUT_NS, rxAcquireSemaphore, VK10.VK_NULL_HANDLE, pImg);
                if (acqRes == VK10.VK_TIMEOUT || acqRes == VK10.VK_NOT_READY) {
                    return false;
                }
                if (isRecoverableSwapchainError(acqRes)) {
                    surface.reflex$markOutOfDate("Failed to acquire image asynchronously (VkResult=" + acqRes + ")");
                    swapchainNeedsReconfig = true;
                    rxSemaphoresDirty = true;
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
            long acqDurNs = Math.max(0L, System.nanoTime() - acqStartNs);
            if (acqDurNs > diagAcquireMaxNs) {
                diagAcquireMaxNs = acqDurNs;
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
            double liveX = 0.0;
            double liveY = 0.0;
            double liveZ = 0.0;
            long evaluatedMoveOriginNs = 0L;
            if (poseValidForCur) {
                // 异步位置现算：优先在接收器线程通过无死区自适应 Tick 轨迹缓冲 + 平滑播放头现算连续坐标，
                // 即使主线程正忙于 tick()（含慢 Tick / 抖动）或 renderFrame()，6DoF 移动仍全程有插值且零外推
                evaluatedMoveOriginNs = livePose.evaluatePositionAt(
                        warpStartNs, useFoldedSpace, tickPlayhead, liveEvalPosScratch);
                liveX = liveEvalPosScratch[0];
                liveY = liveEvalPosScratch[1];
                liveZ = liveEvalPosScratch[2];
            }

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
                        || !mat4Close(cur.nominalVP, newVP);
                invNewVP.set(newVP).invert();
                matOk = Float.isFinite(invNewVP.m00()) && Float.isFinite(invNewVP.m33());
            } else {
                newVP.set(cur.nominalVP);
                invNewVP.set(cur.invNominalVP);
                matOk = true;
            }

            boolean isIdentity = (!matOk && cur.exactCenterCrop)
                    || (matOk && cur.exactCenterCrop
                        && !viewProjChanged
                        && FrameWarpMath.isNegligibleDelta(dYawDeg, dPitchDeg, dPosBlocks));
            if (!matOk || isIdentity) {
                newVP.set(cur.nominalVP);
                invNewVP.set(cur.invNominalVP);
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

            // 空洞时域淡入状态：仅在同分辨率、同连续性纪元且存在有效上一拍时激活，
            // 并用 worldFrameChanged 严格门控“仅在新世界帧替换旧空洞时启动线性淡入”，彻底避免同帧内回扫物体残影。
            boolean worldFrameChanged = (cur.frameSeq != lastSeenWorldFrameSeq);
            if (worldFrameChanged) {
                if (lastSeenWorldFrameNs > 0L) {
                    long worldDt = warpStartNs - lastSeenWorldFrameNs;
                    if (worldDt >= 2_000_000L && worldDt <= 250_000_000L) {
                        smoothedWorldFrameIntervalNs = (smoothedWorldFrameIntervalNs <= 0L)
                                ? worldDt
                                : Math.round(smoothedWorldFrameIntervalNs * 0.7 + worldDt * 0.3);
                    }
                }
                lastSeenWorldFrameSeq = cur.frameSeq;
                lastSeenWorldFrameNs = warpStartNs;
            }
            long curCamEpoch = (poseValidForCur && livePose != null) ? livePose.continuityEpoch : cur.continuityEpoch;
            double curCamX = poseValidForCur ? liveX : cur.camPosX;
            double curCamY = poseValidForCur ? liveY : cur.camPosY;
            double curCamZ = poseValidForCur ? liveZ : cur.camPosZ;
            long presentDtNs = (lastPresentNs > 0L) ? Math.max(0L, warpStartNs - lastPresentNs) : 0L;
            float holeFadeStep = FrameWarpPacing.computeHoleFadeStep(presentDtNs, smoothedWorldFrameIntervalNs);
            boolean temporalFadeActive = temporalHistoryValid
                    && prevTemporalDstW == cur.dstWidth
                    && prevTemporalDstH == cur.dstHeight
                    && prevTemporalContinuityEpoch == curCamEpoch
                    && holeFadeStep < 0.999f;
            boolean prevUse6DoFForFade = false;
            prevDeltaPosOldMinusNew.zero();
            if (temporalFadeActive) {
                if (cur.mode6DoF && prevTemporalUse6DoF) {
                    double dx = prevTemporalCamX - curCamX;
                    double dy = prevTemporalCamY - curCamY;
                    double dz = prevTemporalCamZ - curCamZ;
                    if (Double.isFinite(dx) && Double.isFinite(dy) && Double.isFinite(dz)) {
                        prevDeltaPosOldMinusNew.set((float) dx, (float) dy, (float) dz);
                        prevUse6DoFForFade = true;
                    }
                }
            } else {
                prevNewVP.set(newVP);
            }
            int currTempSlot = temporalWriteSlot & 1;
            int prevTempSlot = 1 - currTempSlot;

            // 独立硬件异步计算队列无 Graphics 引擎（不能调 vkCmdBlitImage）：
            // 由 Composite Compute 直接完成 Y-Flip + BGRA 通道对齐，再以零开销 vkCmdCopyImage 拷入交换链。
            boolean useComputeCopyPath = this.usingAsyncComputeQueue;
            boolean swizzleBgra = useComputeCopyPath
                    && surface.reflex$getSwapchainImageFormat() == VK10.VK_FORMAT_B8G8R8A8_UNORM;
            int flags = WarpComputeRecorder.packFlags(
                    effectiveUse6DoF,
                    cur.hasHud,
                    isIdentity,
                    cur.hasHandMask,
                    useHistory,
                    useHistory && hist != null && hist.hasHandMask,
                    useComputeCopyPath,
                    swizzleBgra,
                    temporalFadeActive,
                    prevUse6DoFForFade,
                    worldFrameChanged);

            // 写入接收器独占 UBO（与同步回退路径共用同一 std140 编码器）
            WarpComputeRecorder.writeWarpParamsUbo(
                    rxUboMappedAddr,
                    cur.dstWidth, cur.dstHeight, cur.width, cur.height, cur.marginX, cur.marginY, flags,
                    cur.invOldVP, newVP, invNewVP, cur.oldVP,
                    useHistory && hist != null ? hist.invOldVP : cur.invOldVP,
                    useHistory && hist != null ? hist.oldVP : cur.oldVP,
                    deltaPosOldMinusNew, histDeltaPosOldMinusNew,
                    temporalFadeActive ? prevNewVP : newVP,
                    prevDeltaPosOldMinusNew,
                    holeFadeStep);
            Vma.vmaFlushAllocation(rxVma, rxUboAlloc, 0L, UBO_USED_BYTES);

            int curIdx = cur.index;
            int histIdx = (useHistory && hist != null) ? hist.index : curIdx;
            long swapchainImage = surface.reflex$getSwapchainImage(imgIdx);
            long presentSem = rxPresentSemaphores[imgIdx];

            checkVk(VK10.vkResetFences(dev.vkDevice(), rxFence), "vkResetFences(rx)");
            checkVk(VK10.vkResetCommandBuffer(rxCommandBuffer, 0), "vkResetCommandBuffer(rx)");

            long submitDoneNs = 0L;
            long rxGpuWorkNs = Math.max(0L, pacer.getSmoothedGpuWorkNs());

            try (MemoryStack stack = MemoryStack.stackPush()) {
                long hudView = cur.hasHud ? engine.getSnapHudView(curIdx) : engine.getSnapColorView(curIdx);
                WarpComputeRecorder.updateWarpDescriptorSet(
                        dev.vkDevice(), stack, rxDescriptorSet, rxUboBuffer, 0L, engine,
                        curIdx, histIdx, hudView, prevTempSlot, currTempSlot);

                VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                        .sType$Default()
                        .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
                checkVk(VK10.vkBeginCommandBuffer(rxCommandBuffer, beginInfo), "vkBeginCommandBuffer(rx)");

                if (temporalFadeActive) {
                    recordComputeBarrier(
                            rxCommandBuffer, stack,
                            KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                            KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                            KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                            KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR
                                    | KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR);
                }

                boolean recordTimestamps = (rxTimestampPool != VK10.VK_NULL_HANDLE && rxTimestampPeriodNs > 0.0);
                if (recordTimestamps) {
                    VK10.vkCmdResetQueryPool(rxCommandBuffer, rxTimestampPool, 0, 3);
                    VK10.vkCmdWriteTimestamp(rxCommandBuffer, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, rxTimestampPool, 0);
                }

                if (this.useNvComputeOccupancyPriority) {
                    VkComputeOccupancyPriorityParametersNV occParams = VkComputeOccupancyPriorityParametersNV.calloc(stack)
                            .sType$Default()
                            .occupancyPriority(1.0f)
                            .occupancyThrottling(0.0f);
                    NVComputeOccupancyPriority.vkCmdSetComputeOccupancyPriorityNV(rxCommandBuffer, occParams);
                }

                WarpComputeRecorder.recordWarpComputePasses(
                        rxCommandBuffer, stack, engine, rxDescriptorSet,
                        cur.width, cur.height, cur.dstWidth, cur.dstHeight,
                        isIdentity, effectiveUse6DoF, useHistory,
                        (cb, memStack, fromTransfer, needWrite, forIndirect) -> {
                            long dstStage = KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                                    | (forIndirect ? KHRSynchronization2.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT_KHR : 0L);
                            long dstAccess = KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR
                                    | (needWrite ? KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR : 0L)
                                    | (forIndirect ? KHRSynchronization2.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT_KHR : 0L);
                            recordComputeBarrier(
                                    cb, memStack,
                                    fromTransfer
                                            ? KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR
                                            : KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                                    fromTransfer
                                            ? KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR
                                            : KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                                    dstStage,
                                    dstAccess);
                        });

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

                int blitW = Math.min(swWidth, cur.dstWidth);
                int blitH = Math.min(swHeight, cur.dstHeight);
                if (useComputeCopyPath) {
                    // 异步计算队列路径：Y-Flip 与 BGRA 通道对齐已在 Composite Compute 内完成，直接执行纯 Transfer 拷贝
                    VkImageCopy.Buffer copyRegion = VkImageCopy.calloc(1, stack);
                    copyRegion.srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                    copyRegion.srcOffset().set(0, Math.max(0, cur.dstHeight - blitH), 0);
                    copyRegion.dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                    copyRegion.dstOffset().set(0, 0, 0);
                    copyRegion.extent().set(blitW, blitH, 1);
                    VK10.vkCmdCopyImage(
                            rxCommandBuffer,
                            engine.getWarpOutStorageImage(), VK10.VK_IMAGE_LAYOUT_GENERAL,
                            swapchainImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                            copyRegion);
                } else {
                    // 图形队列路径：Y-Flip Blit（与 RenderPearl VulkanGpuSurface#blitFromTexture 严格一致）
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
                }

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
                long subStartNs = System.nanoTime();
                if (dedicated) {
                    subRes = KHRSynchronization2.vkQueueSubmit2KHR(rxDedicatedQueue, submitInfo, rxFence);
                    submitDoneNs = System.nanoTime();
                } else {
                    VkQueue gfxQueue = dev.graphicsQueue().vkQueue();
                    subRes = VulkanQueueLock.callWithQueueLock(gfxQueue,
                            () -> KHRSynchronization2.vkQueueSubmit2KHR(gfxQueue, submitInfo, rxFence));
                    submitDoneNs = System.nanoTime();
                }
                long subDurNs = Math.max(0L, submitDoneNs - subStartNs);
                if (subDurNs > diagSubmitMaxNs) {
                    diagSubmitMaxNs = subDurNs;
                }
                checkVk(subRes, "vkQueueSubmit2KHR(rx)");
                engine.markWarpOutputValid(useComputeCopyPath, swizzleBgra);
                rxTimestampPending = recordTimestamps;

                // Present：1:1 模式下按需补齐原生 Reflex / Anti-Lag 2 PRESENT 标记与 PresentID 归因
                VkPresentInfoKHR presentInfo = VkPresentInfoKHR.calloc(stack)
                        .sType$Default()
                        .pWaitSemaphores(stack.longs(presentSem))
                        .swapchainCount(1)
                        .pSwapchains(stack.longs(swapchain))
                        .pImageIndices(stack.ints(imgIdx));

                long nativeFrameId = (!explicitTargetFps) ? cur.reflexFrameId : 0L;
                // 仅在固定刷新率 FIFO 或无丢帧 MAILBOX+VBlank 下用 VK_KHR_present_wait 观测真实扫描等待；
                // IMMEDIATE（无 VSync）、VRR 或可能覆盖丢帧的自由 MAILBOX 不计入等 VSync。
                boolean observeScanoutWait = vsyncMode && !vrrAutoCap && (fifoMode || vblankAlignedThisCycle);
                long projectedGpuDoneNs = (submitDoneNs > 0L ? submitDoneNs : System.nanoTime()) + rxGpuWorkNs;
                asyncPresentIdScratch[0] = 0L;
                long savedNativePNext = (nativeFrameId > 0L || observeScanoutWait)
                        ? io.tythee.vulkan.VulkanLatencyManager.INSTANCE.beforeAsyncQueuePresent(
                                nativeFrameId, observeScanoutWait, presentInfo, stack, asyncPresentIdScratch)
                        : presentInfo.pNext();
                int presRes = VK10.VK_ERROR_UNKNOWN;
                long presStartNs = System.nanoTime();
                try {
                    if (dedicated) {
                        presRes = KHRSwapchain.vkQueuePresentKHR(rxDedicatedQueue, presentInfo);
                    } else {
                        VkQueue presQueue = surface.reflex$getPresentQueue();
                        presRes = VulkanQueueLock.callWithQueueLock(presQueue,
                                () -> KHRSwapchain.vkQueuePresentKHR(presQueue, presentInfo));
                    }
                } finally {
                    long presDurNs = Math.max(0L, System.nanoTime() - presStartNs);
                    if (presDurNs > diagPresentMaxNs) {
                        diagPresentMaxNs = presDurNs;
                    }
                    if (nativeFrameId > 0L || observeScanoutWait) {
                        long expectedStepNs = (committedVBlankPeriodNs > 0L)
                                ? (committedVBlankPeriodNs * Math.max(1, committedVBlankStepDiv))
                                : 0L;
                        io.tythee.vulkan.VulkanLatencyManager.INSTANCE.afterAsyncQueuePresent(
                                nativeFrameId, swapchain, asyncPresentIdScratch[0],
                                observeScanoutWait, projectedGpuDoneNs,
                                committedVBlankTargetNs, expectedStepNs, committedVBlankPeriodNs,
                                presRes, presentInfo, savedNativePNext);
                    }
                }
                if (isRecoverableSwapchainError(presRes)) {
                    surface.reflex$markOutOfDate("Failed to present image asynchronously (VkResult=" + presRes + ")");
                    swapchainNeedsReconfig = true;
                    rxSemaphoresDirty = true;
                    return false;
                } else if (presRes == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                    surface.reflex$markSuboptimal();
                    swapchainNeedsReconfig = true;
                } else if (presRes != VK10.VK_SUCCESS) {
                    checkVk(presRes, "vkQueuePresentKHR(rx)");
                }

                if (committedVBlankTargetNs > 0L) {
                    lastSubmittedVBlankTargetNs = committedVBlankTargetNs;
                    lastSubmittedVBlankPeriodNs = committedVBlankPeriodNs;
                    lastSubDoneNs = submitDoneNs;
                    long stepNs = committedVBlankPeriodNs * Math.max(1, committedVBlankStepDiv);
                    long lateByNs = projectedGpuDoneNs - committedVBlankTargetNs;
                    lastSubmittedMarkedLate = (lateByNs > 0L);
                    if (committedWakeTargetNs > 0L) {
                        long wakeLateNs = Math.max(0L, warpStartNs - committedWakeTargetNs);
                        if (wakeLateNs > diagWakeLateMaxNs) {
                            diagWakeLateMaxNs = wakeLateNs;
                        }
                    }
                    pacer.commitVBlankTarget(committedVBlankTargetNs, stepNs);
                    pacer.recordVBlankOutcome(missedVBlankBeatThisCycle, lateByNs, committedVBlankPeriodNs);
                    long nextLeadNs = pacer.computeVBlankLeadNs(committedVBlankPeriodNs);
                    this.publishedVBlankLeadNs = nextLeadNs;
                    long nextStartNs = committedVBlankTargetNs + stepNs - nextLeadNs;
                    this.publishedNextWarpStartNs = nextStartNs;
                    this.publishedConsumerSignal = FrameDeadlinePolicy.ConsumerSignal.fixedRate(
                            nextStartNs, stepNs, "pre-warp");
                }
            }

            long doneNs = System.nanoTime();
            if (lastPresentNs > 0L) {
                long dt = doneNs - lastPresentNs;
                if (dt > 0L && dt < 2_000_000_000L) {
                    smoothedPresentIntervalNs = (smoothedPresentIntervalNs <= 0.0)
                            ? dt : (smoothedPresentIntervalNs * 0.85 + dt * 0.15);
                    if (dt > diagIntervalMaxNs) {
                        diagIntervalMaxNs = dt;
                    }
                    if (committedVBlankPeriodNs > 0L) {
                        long stepNs = committedVBlankPeriodNs * Math.max(1, committedVBlankStepDiv);
                        if (dt > stepNs + (committedVBlankPeriodNs >>> 1)) {
                            diagDtOverCount++;
                        }
                    }
                }
            }
            lastPresentNs = doneNs;

            if (committedVBlankTargetNs > 0L) {
                // VBlank 采样信号与闭环反馈已在提交后立即更新
            } else if (committedPhaseIntervalNs > 0L) {
                long nextTarget = FrameWarpPacing.advancePhaseTarget(
                        nextPhaseTargetNs, phaseWakeNs, committedPhaseIntervalNs);
                if (doneNs > nextTarget + (committedPhaseIntervalNs >>> 1)) {
                    nextTarget = doneNs + committedPhaseIntervalNs;
                }
                nextPhaseTargetNs = nextTarget;
                this.publishedNextWarpStartNs = nextTarget;
                this.publishedConsumerSignal = FrameDeadlinePolicy.ConsumerSignal.fixedRate(
                        nextTarget, committedPhaseIntervalNs, "pre-warp");
            } else if (explicitTargetFps && fifoMode) {
                // 无 DWM VBlank 时钟的固定 FIFO 满刷场景（副屏/Linux）：按实测 FIFO 呈现周期暴露带相位固定频率信号，
                // 让上游世界渲染统一通过 ALIGN_CONSUMER 完成同频/整数分频对齐
                long fifoPeriodNs = (smoothedPresentIntervalNs >= 1_000_000.0 && smoothedPresentIntervalNs <= 50_000_000.0)
                        ? Math.round(smoothedPresentIntervalNs)
                        : Math.max(1_000_000L, Math.round(1_000_000_000.0 / effectiveOutputHz));
                long nextStartNs = warpStartNs + fifoPeriodNs;
                this.publishedNextWarpStartNs = nextStartNs;
                this.publishedConsumerSignal = FrameDeadlinePolicy.ConsumerSignal.fixedRate(
                        nextStartNs, fifoPeriodNs, "pre-warp");
            } else {
                this.publishedConsumerSignal = null;
                this.publishedNextWarpStartNs = 0L;
            }

            lastPresentedFrameSeq = cur.frameSeq;
            lastPresentedPose = poseValidForCur ? livePose : null;

            // 提交成功后推进双槽时域乒乓：记录本拍实际呈现的相机视角与位置供下一拍空洞线性淡入使用
            prevNewVP.set(newVP);
            prevTemporalCamX = curCamX;
            prevTemporalCamY = curCamY;
            prevTemporalCamZ = curCamZ;
            prevTemporalContinuityEpoch = curCamEpoch;
            prevTemporalUse6DoF = cur.mode6DoF;
            prevTemporalDstW = cur.dstWidth;
            prevTemporalDstH = cur.dstHeight;
            temporalHistoryValid = true;
            temporalWriteSlot = 1 - currTempSlot;

            double rxHz = (smoothedPresentIntervalNs > 100_000.0)
                    ? (1_000_000_000.0 / smoothedPresentIntervalNs) : 0.0;
            double recordMs = (doneNs - warpStartNs) / 1_000_000.0;
            double frameAgeMs = Math.max(0.0, (warpStartNs - cur.extractTimestampNs) / 1_000_000.0);
            long projectedGpuDoneNs = (submitDoneNs > 0L ? submitDoneNs : doneNs) + rxGpuWorkNs;

            // 随帧出厂时间戳归约（谁产出或改写画面成分，谁提供该成分的出厂时刻）：
            //   - 世界成分：始终来自世界帧 advanceGameTime 冻结游戏时钟 cur.worldOriginNs；
            //   - 视角成分：默认继承世界帧输入轮询时刻 cur.viewOriginNs，仅当消费了有效 livePose 时覆写为 livePose.viewOriginNs；
            //   - 移动成分：默认继承 cur.worldOriginNs，仅当 6DoF 生效且连续性纪元一致时覆写为 SubMsDeltaTracker 钳制后的 livePose.moveOriginNs。
            long worldOriginNs = (cur.worldOriginNs > 0L) ? cur.worldOriginNs : cur.extractTimestampNs;
            long viewOriginNs = (cur.viewOriginNs > 0L) ? cur.viewOriginNs : cur.extractTimestampNs;
            long moveOriginNs = worldOriginNs;
            if (poseValidForCur && matOk && livePose != null) {
                if (livePose.viewOriginNs > 0L) {
                    viewOriginNs = livePose.viewOriginNs;
                }
                if (cur.mode6DoF && cur.continuityEpoch == livePose.continuityEpoch) {
                    long resolvedMoveOrigin = (evaluatedMoveOriginNs > 0L) ? evaluatedMoveOriginNs : livePose.moveOriginNs;
                    if (resolvedMoveOrigin > 0L) {
                        moveOriginNs = resolvedMoveOrigin;
                    }
                }
            }
            io.tythee.LatencyBreakdownTracker tracker = io.tythee.ReflexMetrics.getInstance().getLatencyBreakdown();
            tracker.recordRenderProvenance(viewOriginNs, moveOriginNs, worldOriginNs, projectedGpuDoneNs);

            diagCount++;
            if (isIdentity) diagIdentityCount++;
            if (effectiveUse6DoF) diag6DoFCount++;
            long poseAgeNs = Math.max(0L, warpStartNs - viewOriginNs);
            poseAlignMonitor.recordDeadline(poseAgeNs);
            if (diagWindowStartNs == 0L) {
                diagWindowStartNs = doneNs;
            } else if (doneNs - diagWindowStartNs >= 1_000_000_000L) {
                if (ModConfig.INSTANCE.isEnableDiagnosticLogging() && diagCount > 0) {
                    double avgWarpMs = (diagGpuSampleCount > 0) ? (diagWarpGpuSumNs / (diagGpuSampleCount * 1e6)) : 0.0;
                    double avgCopyMs = (diagGpuSampleCount > 0) ? (diagCopyGpuSumNs / (diagGpuSampleCount * 1e6)) : 0.0;
                    double avgFenceMs = diagFenceWaitSumNs / (diagCount * 1e6);
                    String warpAlignStr = pacer.getMonitor().formatWindow();
                    String poseAlignStr = poseAlignMonitor.formatWindow();
                    String tbufStr = FrameWarpController.INSTANCE.getTickTrajectoryBuffer().consumeDiagWindow(true);
                    StringBuilder alignTail = new StringBuilder();
                    if (warpAlignStr != null) {
                        alignTail.append(" | ").append(warpAlignStr);
                    }
                    if (poseAlignStr != null) {
                        alignTail.append(" | ").append(poseAlignStr);
                    }
                    if (tbufStr != null) {
                        alignTail.append(" | ").append(tbufStr);
                    }
                    ReflexClient.LOGGER.info(String.format(java.util.Locale.ROOT,
                            "[Reflex FrameWarp] rxDiag{n:%d(id:%d,6dof:%d) warpGpu:%.2f/%.2fms copyGpu:%.2f/%.2fms smGpu:%.2fms tailGpu:%.2fms lead:%.2fms(ex:%.2f) pkOver:%.2fms wkLate:%.2fms anch:%d/%.2fms fenceW:%.2f/%.2fms acqMax:%.2fms subMax:%.2fms presMax:%.2fms dtMax:%.2fms(over:%d)}%s",
                            diagCount, diagIdentityCount, diag6DoFCount,
                            avgWarpMs, diagWarpGpuMaxNs / 1e6,
                            avgCopyMs, diagCopyGpuMaxNs / 1e6,
                            pacer.getSmoothedGpuWorkNs() / 1e6,
                            pacer.getTailGpuWorkNs() / 1e6,
                            publishedVBlankLeadNs / 1e6,
                            pacer.getExtraVBlankLeadNs() / 1e6,
                            diagParkOverMaxNs / 1e6, diagWakeLateMaxNs / 1e6,
                            diagAnchJumpCount, diagAnchJumpMaxNs / 1e6,
                            avgFenceMs, diagFenceWaitMaxNs / 1e6,
                            diagAcquireMaxNs / 1e6,
                            diagSubmitMaxNs / 1e6,
                            diagPresentMaxNs / 1e6,
                            diagIntervalMaxNs / 1e6, diagDtOverCount,
                            alignTail.toString()));
                }
                diagWindowStartNs = doneNs;
                diagCount = 0;
                diagIdentityCount = 0;
                diag6DoFCount = 0;
                diagWarpGpuSumNs = 0L;
                diagWarpGpuMaxNs = 0L;
                diagCopyGpuSumNs = 0L;
                diagCopyGpuMaxNs = 0L;
                diagGpuSampleCount = 0;
                diagFenceWaitSumNs = 0L;
                diagFenceWaitMaxNs = 0L;
                diagAcquireMaxNs = 0L;
                diagSubmitMaxNs = 0L;
                diagPresentMaxNs = 0L;
                diagIntervalMaxNs = 0L;
                diagDtOverCount = 0;
                diagParkOverMaxNs = 0L;
                diagWakeLateMaxNs = 0L;
                diagAnchJumpCount = 0;
                diagAnchJumpMaxNs = 0L;
                pacer.getMonitor().resetWindow();
                poseAlignMonitor.resetWindow();
                if (!ModConfig.INSTANCE.isEnableDiagnosticLogging() || diagCount == 0) {
                    FrameWarpController.INSTANCE.getTickTrajectoryBuffer().consumeDiagWindow(false);
                }
            }
            boolean expectScanoutWait = vsyncMode && !vrrAutoCap && (fifoMode || vblankAlignedThisCycle);
            if (!expectScanoutWait) {
                io.tythee.vulkan.VulkanLatencyManager.INSTANCE.cancelHardwareScanoutObservationIfActive();
                tracker.resetScanoutWait();
            } else if (committedVBlankTargetNs > 0L) {
                tracker.recordVBlankTargetProjection(
                        projectedGpuDoneNs, committedVBlankTargetNs, committedVBlankPeriodNs);
            } else {
                tracker.clearVBlankPacerWait();
            }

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
                    this.usingAsyncComputeQueue,
                    cur.overscanXPercent,
                    cur.overscanYPercent,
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
    private long readCompletedGpuTimestamp(VkDevice vkDev) {
        if (!rxTimestampPending || rxTimestampPool == VK10.VK_NULL_HANDLE || rxTimestampPeriodNs <= 0.0) {
            rxTimestampPending = false;
            return 0L;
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
                    diagWarpGpuSumNs += warpNs;
                    if (warpNs > diagWarpGpuMaxNs) diagWarpGpuMaxNs = warpNs;
                    diagCopyGpuSumNs += blitGapNs;
                    if (blitGapNs > diagCopyGpuMaxNs) diagCopyGpuMaxNs = blitGapNs;
                    diagGpuSampleCount++;
                    // 若 Blit 段等待超过 1.5ms，说明包含了 FIFO 交换链 rxAcquireSemaphore 等待而非真实 Blit 开销，
                    // 仅取纯 Compute Warp + 常规 Blit 估算，避免 FIFO 背压反向推高 VBlank 提前量。
                    long gpuNs = (blitGapNs > 0L && blitGapNs <= 1_500_000L)
                            ? (warpNs + blitGapNs)
                            : (warpNs + 100_000L);
                    pacer.recordMeasuredGpuWorkNs(gpuNs);
                    return warpNs + blitGapNs;
                }
            }
        } catch (Throwable ignored) {
        }
        return 0L;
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

    private static boolean isCopyCompatibleSwapchainFormat(int vkFormat) {
        return vkFormat == VK10.VK_FORMAT_R8G8B8A8_UNORM || vkFormat == VK10.VK_FORMAT_B8G8R8A8_UNORM;
    }

    private void ensureReceiverVulkanResources(
            VulkanDevice dev, VulkanFrameWarpEngine engine, VulkanSwapchainAccess surface) {
        VkDevice vkDev = dev.vkDevice();
        int gfxFamily = dev.graphicsQueue().queueFamilyIndex();
        VulkanDedicatedQueueRegistry.QueueInfo qInfo = VulkanDedicatedQueueRegistry.get(vkDev);
        boolean canUseAsyncCompute = qInfo != null
                && qInfo.isAsyncComputeFamily()
                && qInfo.graphicsFamilyIndex == gfxFamily
                && surface != null
                && surface.reflex$isAsyncComputePresentSupported()
                && isCopyCompatibleSwapchainFormat(surface.reflex$getSwapchainImageFormat());
        int desiredFamily = canUseAsyncCompute ? qInfo.warpFamilyIndex : gfxFamily;

        if (rxVkDevice == vkDev && rxCommandPool != VK10.VK_NULL_HANDLE && rxQueueFamilyIndex == desiredFamily) {
            if (rxSemaphoresDirty) {
                recreateReceiverSemaphores(vkDev);
            }
            return;
        }
        destroyReceiverVulkanResources();
        this.rxVkDevice = vkDev;
        this.rxVma = dev.vma();

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Tier 1: 独立硬件异步计算呈现队列（Compute+Transfer+Present，与 3D 图形队列硬件并行）
            // Tier 2: 同族独立高优先级队列（图形族内独立队列）
            // Tier 3: 无缝回退共享图形队列
            this.rxDedicatedQueue = null;
            this.usingDedicatedQueue = false;
            this.usingAsyncComputeQueue = false;
            VKCapabilitiesDevice devCaps = vkDev.getCapabilities();
            this.useNvComputeOccupancyPriority = devCaps != null
                    && devCaps.VK_NV_compute_occupancy_priority
                    && devCaps.vkCmdSetComputeOccupancyPriorityNV != 0L;
            int activeFamily = gfxFamily;
            long mainGfxHandle = dev.graphicsQueue().vkQueue() != null
                    ? dev.graphicsQueue().vkQueue().address() : 0L;

            if (canUseAsyncCompute) {
                PointerBuffer pQueue = stack.callocPointer(1);
                VK12.vkGetDeviceQueue(vkDev, qInfo.warpFamilyIndex, qInfo.dedicatedQueueIndex, pQueue);
                long qHandle = pQueue.get(0);
                if (qHandle != 0L && qHandle != mainGfxHandle) {
                    this.rxDedicatedQueue = new VkQueue(qHandle, vkDev);
                    this.usingDedicatedQueue = true;
                    this.usingAsyncComputeQueue = true;
                    activeFamily = qInfo.warpFamilyIndex;
                    ReflexClient.LOGGER.info(
                            "[Reflex FrameWarp] 异步接收器已绑定独立硬件异步计算队列 (asyncFamily={}, queueIdx={}, globalPrio={}, nvOccPrio={}, swapFmt={})",
                            qInfo.warpFamilyIndex, qInfo.dedicatedQueueIndex, qInfo.globalPriorityName(),
                            this.useNvComputeOccupancyPriority ? "ON(1.0)" : "OFF",
                            surface.reflex$getSwapchainImageFormat());
                }
            } else if (qInfo != null && !qInfo.isAsyncComputeFamily()
                    && qInfo.graphicsFamilyIndex == gfxFamily && qInfo.dedicatedQueueIndex > 0) {
                PointerBuffer pQueue = stack.callocPointer(1);
                VK12.vkGetDeviceQueue(vkDev, qInfo.graphicsFamilyIndex, qInfo.dedicatedQueueIndex, pQueue);
                long qHandle = pQueue.get(0);
                if (qHandle != 0L && qHandle != mainGfxHandle) {
                    this.rxDedicatedQueue = new VkQueue(qHandle, vkDev);
                    this.usingDedicatedQueue = true;
                    this.usingAsyncComputeQueue = false;
                    activeFamily = qInfo.graphicsFamilyIndex;
                    ReflexClient.LOGGER.info(
                            "[Reflex FrameWarp] 异步接收器已绑定同族独立高优先级 Vulkan 队列 (family={}, queueIdx={})",
                            qInfo.graphicsFamilyIndex, qInfo.dedicatedQueueIndex);
                }
            }
            this.rxQueueFamilyIndex = activeFamily;

            VkCommandPoolCreateInfo poolCi = VkCommandPoolCreateInfo.calloc(stack)
                    .sType$Default()
                    .flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                    .queueFamilyIndex(activeFamily);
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

            // 创建 3 槽硬件 GPU 时间戳池（按当前执行队列族查询 timestampValidBits），精确测量单帧 Warp+Copy/Blit 耗时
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
                if (qfCount > activeFamily && activeFamily >= 0) {
                    VkQueueFamilyProperties.Buffer qfProps = VkQueueFamilyProperties.calloc(qfCount, stack);
                    VK10.vkGetPhysicalDeviceQueueFamilyProperties(vkDev.getPhysicalDevice(), pQfCount, qfProps);
                    validBits = qfProps.get(activeFamily).timestampValidBits();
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
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(8);
            poolSizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(3);
            poolSizes.get(3).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(6);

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
                    .size(WarpComputeRecorder.UBO_STRIDE_BYTES)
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
        this.usingAsyncComputeQueue = false;
        this.useNvComputeOccupancyPriority = false;
        this.rxQueueFamilyIndex = -1;
        this.rxSemaphoresDirty = false;
    }

    /**
     * 当 {@code vkQueuePresentKHR} 返回 {@code VK_ERROR_OUT_OF_DATE_KHR} 等可恢复错误时，
     * 规范不保证呈递引擎已消费对应二值信号量；在下次复用前安全等待围栏并重建接收器信号量，
     * 避免二次提交到未重置信号量引发驱动验证错误或卡死。
     */
    private void recreateReceiverSemaphores(VkDevice vkDev) {
        if (vkDev == null) {
            return;
        }
        waitRxFenceQuietly();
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
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSemaphoreCreateInfo semCi = VkSemaphoreCreateInfo.calloc(stack).sType$Default();
            LongBuffer pSem = stack.mallocLong(1);
            checkVk(VK10.vkCreateSemaphore(vkDev, semCi, null, pSem), "vkCreateSemaphore(rxAcq:recreate)");
            rxAcquireSemaphore = pSem.get(0);
            for (int i = 0; i < MAX_SWAPCHAIN_IMAGES; i++) {
                checkVk(VK10.vkCreateSemaphore(vkDev, semCi, null, pSem), "vkCreateSemaphore(rxPres:recreate)");
                rxPresentSemaphores[i] = pSem.get(0);
            }
        }
        this.rxSemaphoresDirty = false;
    }

    static boolean isRecoverableSwapchainError(int vkResult) {
        return vkResult == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR
                || vkResult == KHRSurface.VK_ERROR_SURFACE_LOST_KHR
                || vkResult == VK_ERROR_FULL_SCREEN_EXCLUSIVE_MODE_LOST_EXT;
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