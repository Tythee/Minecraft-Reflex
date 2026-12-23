package io.tythee.vulkan;

//? if gte_26_2 {
import io.tythee.AlignmentMonitor;
import io.tythee.PresentWaitPolicy;
import io.tythee.ReflexClient;
import io.tythee.ReflexMetrics;
import io.tythee.ReflexScheduler;
import org.lwjgl.vulkan.KHRPresentWait;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;

/**
 * 跨厂商通用的 Vulkan {@code VK_KHR_present_wait} 后台上屏观测器（26.2+）。
 *
 * <p>职责：在不阻塞渲染主线程与异步重投影线程的前提下，对已挂载 {@code VkPresentIdKHR} 的呈现帧
 * 调用 {@code vkWaitForPresentKHR}，以实测每帧从 GPU 完工到首像素开始扫描输出之间的真实等待时长
 * {@code scanoutNs - gpuDoneNs}（涵盖单周期 VBlank 余量与 FIFO 交换链 1~2 帧真实队列积压），
 * 并统一写入 {@link io.tythee.LatencyBreakdownTracker}。</p>
 *
 * <p>Vulkan 主机同步安全保证：
 * 规范允许 {@code vkWaitForPresentKHR} 与渲染/Present 在不同线程并发执行，唯独严禁与
 * {@code vkDestroySwapchainKHR} 并发，且扩展未提供外部取消接口。因此单次阻塞切片按当前显示刷新率动态取
 * {@code 2 / refreshRateHz}，并在 {@link #onSwapchainDestroyed(long)} / {@link #onDeviceDestroyed(VkDevice)}
 * 中以动态排空上限等待当前在途调用返回后才放行销毁；超时失效判定采用 Swapchain 图像数鸽笼判据
 * （{@code latestSubmittedPresentId - pid >= swapchainImageCount + 2}），与帧率完全无关。</p>
 */
final class PresentWaitObserver {
    private static final int PENDING_CAP = 16;
    private static final int PAIR_CAP = 32;
    private static final int MAX_CONSECUTIVE_DROPS = 3;

    private final Object lock = new Object();

    private VkDevice activeDevice = null;
    private long activeSwapchain = 0L;
    private int activeSwapchainImageCount = PresentWaitPolicy.DEFAULT_SWAPCHAIN_IMAGE_COUNT;
    private int activeSwapchainGen = 0;
    private int activeObsGen = 0;
    private long latestSubmittedPresentId = 0L;
    private boolean waitingInVulkan = false;
    private long waitingSwapchain = 0L;
    private long waitingSliceTimeoutNs = 0L;
    private boolean circuitBroken = false;
    private int consecutiveDrops = 0;
    private volatile boolean activeSession = false;
    private Thread workerThread = null;
    private long diagLastScanoutNs = 0L;
    private long diagWindowStartNs = 0L;
    private int diagScanoutCount = 0;
    private long diagScanoutDtSumNs = 0L;
    private long diagScanoutDtMinNs = Long.MAX_VALUE;
    private long diagScanoutDtMaxNs = 0L;
    private int diagSlipCount = 0;
    private int diagDropCount = 0;
    private long diagWaitSumNs = 0L;
    private long diagWaitMaxNs = 0L;
    private int diagWaitCount = 0;
    /** 只读硬件扫描对齐探针：统一按 {@code err = scanout - targetVBlank} 记录，绝不反灌上游闭环。 */
    private final AlignmentMonitor scanoutAlignMonitor = AlignmentMonitor.deadline("scanout->vblank", 0L, false);

    // 零分配环形待观测队列
    private final long[] obsSwapchain = new long[PENDING_CAP];
    private final int[] obsGen = new int[PENDING_CAP];
    private final int[] obsSessionGen = new int[PENDING_CAP];
    private final long[] obsPresentId = new long[PENDING_CAP];
    private final long[] obsSyncFrameId = new long[PENDING_CAP];
    private final long[] obsGpuDoneNs = new long[PENDING_CAP];
    private final long[] obsTrackerEpoch = new long[PENDING_CAP];
    private final long[] obsTargetVBlankNs = new long[PENDING_CAP];
    private final long[] obsExpectedStepNs = new long[PENDING_CAP];
    private final long[] obsVBlankPeriodNs = new long[PENDING_CAP];
    private int obsHead = 0;
    private int obsCount = 0;

    // 双向配对环形表：兼容 GpuTimeCollector 先完工或 vkWaitForPresentKHR 先返回两种时序
    private final long[] gpuDoneFrameIds = new long[PAIR_CAP];
    private final long[] gpuDoneTimestamps = new long[PAIR_CAP];
    private int gpuDoneCursor = 0;

    private final long[] scanoutFrameIds = new long[PAIR_CAP];
    private final long[] scanoutTimestamps = new long[PAIR_CAP];
    private final long[] scanoutTrackerEpochs = new long[PAIR_CAP];
    private int scanoutCursor = 0;

    void onSwapchainCreated(VkDevice device, long swapchain, int swapchainImageCount) {
        synchronized (lock) {
            this.activeDevice = device;
            this.activeSwapchain = swapchain;
            this.activeSwapchainImageCount = (swapchainImageCount > 0)
                    ? Math.max(2, swapchainImageCount)
                    : PresentWaitPolicy.DEFAULT_SWAPCHAIN_IMAGE_COUNT;
            this.activeSwapchainGen++;
            this.activeObsGen++;
            this.latestSubmittedPresentId = 0L;
            this.consecutiveDrops = 0;
            this.activeSession = false;
            clearPendingLocked();
            clearPairingLocked();
            scanoutAlignMonitor.resetAll();
            lock.notifyAll();
        }
        ReflexMetrics.getInstance().getLatencyBreakdown().resetScanoutWait();
    }

    /**
     * 在 {@code vkDestroySwapchainKHR} 之前调用：撤销当前 swapchain 观测目标并等待在途
     * {@code vkWaitForPresentKHR} 返回，确保绝对不与销毁操作并发。
     */
    void onSwapchainDestroyed(long swapchain) {
        synchronized (lock) {
            if (swapchain == 0L || this.activeSwapchain == swapchain) {
                this.activeSwapchain = 0L;
                this.activeSwapchainImageCount = PresentWaitPolicy.DEFAULT_SWAPCHAIN_IMAGE_COUNT;
                this.activeSwapchainGen++;
                this.activeObsGen++;
                this.latestSubmittedPresentId = 0L;
                this.activeSession = false;
                clearPendingLocked();
                clearPairingLocked();
                lock.notifyAll();
            }
            drainInFlightWaitLocked(swapchain);
        }
        ReflexMetrics.getInstance().getLatencyBreakdown().resetScanoutWait();
    }

    void onDeviceDestroyed(VkDevice device) {
        synchronized (lock) {
            if (device != null && this.activeDevice != null && this.activeDevice != device) {
                return;
            }
            this.activeDevice = null;
            this.activeSwapchain = 0L;
            this.activeSwapchainImageCount = PresentWaitPolicy.DEFAULT_SWAPCHAIN_IMAGE_COUNT;
            this.activeSwapchainGen++;
            this.activeObsGen++;
            this.latestSubmittedPresentId = 0L;
            this.circuitBroken = false;
            this.consecutiveDrops = 0;
            this.activeSession = false;
            clearPendingLocked();
            clearPairingLocked();
            lock.notifyAll();
            drainInFlightWaitLocked(0L);
        }
        ReflexMetrics.getInstance().getLatencyBreakdown().resetScanoutWait();
    }

    boolean isCircuitBroken() {
        synchronized (lock) {
            return circuitBroken;
        }
    }

    /**
     * 模式切换（如启停异步重投影、切换 VRR / 非 FIFO 模式或收到 OUT_OF_DATE）时调用：
     * 清空未消费的待观测/配对表并递增归约器硬件纪元，使此前在途的旧回调在返回时自动丢弃。
     */
    void cancelPendingObservations() {
        synchronized (lock) {
            this.activeObsGen++;
            this.activeSession = false;
            clearPendingLocked();
            clearPairingLocked();
            scanoutAlignMonitor.resetAll();
        }
        ReflexMetrics.getInstance().getLatencyBreakdown().clearHardwareScanoutWait();
    }

    /** 热路径无锁快速检查：仅当本观测器曾产出/挂起硬件观测时才执行事件驱动清零。 */
    void cancelIfActive() {
        if (this.activeSession) {
            cancelPendingObservations();
        }
    }

    /**
     * 记录一次已成功提交且附带 {@code VkPresentIdKHR} 的呈现，交由后台观测线程实测上屏等待。
     *
     * @param swapchain       所属 Swapchain 句柄
     * @param presentId       本次提交的严格递增 PresentID
     * @param syncFrameId     同步主线程帧号（用于与 {@link #onFrameGpuDone} 配对；异步路径传 0）
     * @param knownGpuDoneNs  已知的 GPU 完工时刻（异步路径传入 {@code submitDoneNs + rxGpuWorkNs}；同步路径传 0）
     */
    void recordPresented(long swapchain, long presentId, long syncFrameId, long knownGpuDoneNs) {
        recordPresented(swapchain, presentId, syncFrameId, knownGpuDoneNs, 0L, 0L, 0L);
    }

    void recordPresented(
            long swapchain,
            long presentId,
            long syncFrameId,
            long knownGpuDoneNs,
            long targetVBlankNs,
            long expectedStepNs,
            long vblankPeriodNs) {
        if (swapchain == 0L || presentId <= 0L) {
            return;
        }
        long trackerEpoch = ReflexMetrics.getInstance().getLatencyBreakdown().getHardwareScanoutEpoch();
        synchronized (lock) {
            if (circuitBroken || activeDevice == null || swapchain != activeSwapchain) {
                return;
            }
            if (presentId > this.latestSubmittedPresentId) {
                this.latestSubmittedPresentId = presentId;
            }
            long resolvedGpuDone = knownGpuDoneNs;
            if (resolvedGpuDone <= 0L && syncFrameId > 0L) {
                resolvedGpuDone = findAndConsumeGpuDoneLocked(syncFrameId);
            }
            if (obsCount == PENDING_CAP) {
                obsHead = (obsHead + 1) % PENDING_CAP;
                obsCount--;
            }
            int tail = (obsHead + obsCount) % PENDING_CAP;
            obsSwapchain[tail] = swapchain;
            obsGen[tail] = activeSwapchainGen;
            obsSessionGen[tail] = activeObsGen;
            obsPresentId[tail] = presentId;
            obsSyncFrameId[tail] = syncFrameId;
            obsGpuDoneNs[tail] = resolvedGpuDone;
            obsTrackerEpoch[tail] = trackerEpoch;
            obsTargetVBlankNs[tail] = targetVBlankNs;
            obsExpectedStepNs[tail] = expectedStepNs;
            obsVBlankPeriodNs[tail] = vblankPeriodNs;
            obsCount++;
            this.activeSession = true;
            ensureWorkerStartedLocked();
            lock.notifyAll();
        }
    }

    /**
     * 同步路径 GPU 时间戳查询完成回调：与对应帧的 {@code vkWaitForPresentKHR} 上屏时刻配对。
     */
    void onFrameGpuDone(long frameId, long gpuDoneSystemNs) {
        if (frameId <= 0L || gpuDoneSystemNs <= 0L) {
            return;
        }
        long pairedScanoutNs = 0L;
        long pairedEpoch = -1L;
        synchronized (lock) {
            if (activeSwapchain == 0L || circuitBroken) {
                return;
            }
            int slot = findScanoutSlotLocked(frameId);
            if (slot >= 0) {
                pairedScanoutNs = scanoutTimestamps[slot];
                pairedEpoch = scanoutTrackerEpochs[slot];
                scanoutFrameIds[slot] = 0L;
                scanoutTimestamps[slot] = 0L;
                scanoutTrackerEpochs[slot] = 0L;
            } else {
                boolean patchedPending = false;
                for (int i = 0; i < obsCount; i++) {
                    int idx = (obsHead + i) % PENDING_CAP;
                    if (obsSyncFrameId[idx] == frameId && obsGpuDoneNs[idx] <= 0L) {
                        obsGpuDoneNs[idx] = gpuDoneSystemNs;
                        patchedPending = true;
                        break;
                    }
                }
                if (!patchedPending) {
                    putGpuDoneLocked(frameId, gpuDoneSystemNs);
                }
            }
        }
        if (pairedScanoutNs > 0L) {
            ReflexMetrics.getInstance().getLatencyBreakdown()
                    .recordHardwareScanoutWaitNs(pairedScanoutNs - gpuDoneSystemNs, pairedEpoch);
        }
    }

    private void ensureWorkerStartedLocked() {
        if (workerThread != null && workerThread.isAlive()) {
            return;
        }
        Thread t = new Thread(this::runLoop, "Reflex-PresentWait-Observer");
        t.setDaemon(true);
        t.setPriority(Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 2));
        workerThread = t;
        t.start();
    }

    private void runLoop() {
        while (true) {
            VkDevice dev;
            long sc;
            int gen;
            int obsSessGen;
            long pid;
            long syncFid;
            long trackerEpoch;
            long targetVbNs;
            long expectedStepNs;
            long vbPeriodNs;
            long sliceTimeoutNs;
            synchronized (lock) {
                while (obsCount == 0 || activeDevice == null || activeSwapchain == 0L || circuitBroken) {
                    try {
                        lock.wait();
                    } catch (InterruptedException ignored) {
                    }
                }
                int idx = obsHead;
                sc = obsSwapchain[idx];
                gen = obsGen[idx];
                obsSessGen = obsSessionGen[idx];
                pid = obsPresentId[idx];
                syncFid = obsSyncFrameId[idx];
                trackerEpoch = obsTrackerEpoch[idx];
                targetVbNs = obsTargetVBlankNs[idx];
                expectedStepNs = obsExpectedStepNs[idx];
                vbPeriodNs = obsVBlankPeriodNs[idx];
                if (sc != activeSwapchain || gen != activeSwapchainGen || obsSessGen != activeObsGen) {
                    popHeadLocked();
                    continue;
                }
                ReflexScheduler sched = ReflexClient.getScheduler();
                double refreshHz = (sched != null) ? sched.getLastRefreshRateHz() : 0.0;
                sliceTimeoutNs = PresentWaitPolicy.computeObserverSliceTimeoutNs(refreshHz);
                dev = activeDevice;
                waitingInVulkan = true;
                waitingSwapchain = sc;
                waitingSliceTimeoutNs = sliceTimeoutNs;
            }

            int res;
            long retNs;
            try {
                res = KHRPresentWait.vkWaitForPresentKHR(dev, sc, pid, sliceTimeoutNs);
                retNs = System.nanoTime();
            } catch (Throwable t) {
                retNs = System.nanoTime();
                res = VK10.VK_ERROR_UNKNOWN;
                ReflexClient.LOGGER.warn("[Reflex Vulkan] PresentWaitObserver 异常，已停用硬件上屏等待观测: {}", t.toString());
            }

            long emitWaitNs = Long.MIN_VALUE;
            boolean clearHwChannel = false;
            boolean trippedStaleCircuit = false;
            long staleLatestPid = 0L;
            int staleImageCount = 0;
            synchronized (lock) {
                waitingInVulkan = false;
                waitingSwapchain = 0L;
                waitingSliceTimeoutNs = 0L;
                lock.notifyAll();

                boolean headStillSame = obsCount > 0
                        && obsGen[obsHead] == gen
                        && obsSessionGen[obsHead] == obsSessGen
                        && obsPresentId[obsHead] == pid;
                if (res == VK10.VK_SUCCESS) {
                    consecutiveDrops = 0;
                    long gpuDone = headStillSame ? obsGpuDoneNs[obsHead] : 0L;
                    if (headStillSame) {
                        popHeadLocked();
                    }
                    if (gpuDone <= 0L && syncFid > 0L) {
                        gpuDone = findAndConsumeGpuDoneLocked(syncFid);
                    }
                    if (gpuDone > 0L) {
                        emitWaitNs = retNs - gpuDone;
                    } else if (headStillSame && syncFid > 0L && gen == activeSwapchainGen && obsSessGen == activeObsGen) {
                        putScanoutLocked(syncFid, retNs, trackerEpoch);
                    }
                } else if (res == VK10.VK_TIMEOUT) {
                    if (gen != activeSwapchainGen || sc != activeSwapchain || obsSessGen != activeObsGen) {
                        if (headStillSame) {
                            popHeadLocked();
                        }
                    } else if (PresentWaitPolicy.shouldDropStaleObservation(
                            pid, latestSubmittedPresentId, activeSwapchainImageCount)) {
                        if (headStillSame) {
                            popHeadLocked();
                        }
                        consecutiveDrops++;
                        if (consecutiveDrops >= MAX_CONSECUTIVE_DROPS) {
                            circuitBroken = true;
                            activeSession = false;
                            clearPendingLocked();
                            clearPairingLocked();
                            clearHwChannel = true;
                            trippedStaleCircuit = true;
                            staleLatestPid = latestSubmittedPresentId;
                            staleImageCount = activeSwapchainImageCount;
                        }
                    }
                } else if (res == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR
                        || res == KHRSurface.VK_ERROR_SURFACE_LOST_KHR) {
                    dropGenerationLocked(gen);
                    activeSession = false;
                    clearPairingLocked();
                    clearHwChannel = true;
                } else if (res == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                    dropGenerationLocked(gen);
                } else {
                    circuitBroken = true;
                    activeSession = false;
                    clearPendingLocked();
                    clearPairingLocked();
                    clearHwChannel = true;
                }
            }

            if (trippedStaleCircuit) {
                ReflexClient.LOGGER.warn(
                        "[Reflex Vulkan] PresentWaitObserver 连续 {} 次超过交换链深度（pid={}, latestPid={}, images={}），已停用硬件上屏等待观测并回退 VBlank 预测",
                        MAX_CONSECUTIVE_DROPS, pid, staleLatestPid, staleImageCount);
            }
            if (clearHwChannel) {
                ReflexMetrics.getInstance().getLatencyBreakdown().clearHardwareScanoutWait();
            } else if (emitWaitNs != Long.MIN_VALUE) {
                ReflexMetrics.getInstance().getLatencyBreakdown()
                        .recordHardwareScanoutWaitNs(emitWaitNs, trackerEpoch);
            }
            if (res == VK10.VK_SUCCESS && io.tythee.config.ModConfig.INSTANCE.isEnableDiagnosticLogging()) {
                if (diagLastScanoutNs > 0L) {
                    long sdt = retNs - diagLastScanoutNs;
                    if (sdt > 0L && sdt < 500_000_000L) {
                        diagScanoutDtSumNs += sdt;
                        if (sdt < diagScanoutDtMinNs) diagScanoutDtMinNs = sdt;
                        if (sdt > diagScanoutDtMaxNs) diagScanoutDtMaxNs = sdt;
                        diagScanoutCount++;
                        if (expectedStepNs > 0L) {
                            long slipThresh = expectedStepNs + (vbPeriodNs > 0L ? (vbPeriodNs >>> 1) : (expectedStepNs >>> 2));
                            long dropThresh = expectedStepNs + (expectedStepNs >>> 1);
                            if (sdt > dropThresh) {
                                diagDropCount++;
                            } else if (sdt > slipThresh) {
                                diagSlipCount++;
                            }
                        }
                    }
                }
                diagLastScanoutNs = retNs;
                if (targetVbNs > 0L) {
                    long scanErr = retNs - targetVbNs;
                    if (scanErr > -50_000_000L && scanErr < 200_000_000L) {
                        long lateThreshNs = (vbPeriodNs > 0L) ? ((vbPeriodNs * 3L) / 4L) : 0L;
                        scanoutAlignMonitor.recordDeadline(scanErr, lateThreshNs);
                    }
                }
                if (emitWaitNs != Long.MIN_VALUE && emitWaitNs >= 0L && emitWaitNs < 500_000_000L) {
                    diagWaitSumNs += emitWaitNs;
                    if (emitWaitNs > diagWaitMaxNs) diagWaitMaxNs = emitWaitNs;
                    diagWaitCount++;
                }
                if (diagWindowStartNs == 0L) {
                    diagWindowStartNs = retNs;
                } else if (retNs - diagWindowStartNs >= 1_000_000_000L) {
                    if (diagScanoutCount > 0) {
                        String alignPart = scanoutAlignMonitor.formatWindow();
                        String errPart = (alignPart != null) ? (" " + alignPart) : "";
                        ReflexClient.LOGGER.info(String.format(java.util.Locale.ROOT,
                                "[Reflex Vulkan] pwDiag{n:%d scanDt:%.2f[%.2f..%.2f]ms(slip:%d,drop:%d) vsW:%.2f/%.2fms%s}",
                                diagScanoutCount,
                                diagScanoutDtSumNs / (diagScanoutCount * 1e6),
                                (diagScanoutDtMinNs < Long.MAX_VALUE ? diagScanoutDtMinNs : 0L) / 1e6,
                                diagScanoutDtMaxNs / 1e6,
                                diagSlipCount,
                                diagDropCount,
                                diagWaitCount > 0 ? (diagWaitSumNs / (diagWaitCount * 1e6)) : 0.0,
                                diagWaitMaxNs / 1e6,
                                errPart));
                    }
                    diagWindowStartNs = retNs;
                    diagScanoutCount = 0;
                    diagScanoutDtSumNs = 0L;
                    diagScanoutDtMinNs = Long.MAX_VALUE;
                    diagScanoutDtMaxNs = 0L;
                    diagSlipCount = 0;
                    diagDropCount = 0;
                    diagWaitSumNs = 0L;
                    diagWaitMaxNs = 0L;
                    diagWaitCount = 0;
                    scanoutAlignMonitor.resetWindow();
                }
            }
        }
    }

    private void drainInFlightWaitLocked(long swapchain) {
        if (!waitingInVulkan || (swapchain != 0L && waitingSwapchain != swapchain)) {
            return;
        }
        long drainLimitMs = PresentWaitPolicy.computeObserverDrainLimitMs(waitingSliceTimeoutNs);
        long startNs = System.nanoTime();
        long drainLimitNs = (drainLimitMs >= (Long.MAX_VALUE / 1_000_000L))
                ? Long.MAX_VALUE
                : (drainLimitMs * 1_000_000L);
        while (waitingInVulkan && (swapchain == 0L || waitingSwapchain == swapchain)) {
            long elapsedNs = System.nanoTime() - startNs;
            if (elapsedNs >= drainLimitNs) {
                break;
            }
            long remMs = Math.max(1L, (drainLimitNs - elapsedNs + 999_999L) / 1_000_000L);
            try {
                lock.wait(remMs);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (waitingInVulkan && (swapchain == 0L || waitingSwapchain == swapchain)) {
            this.circuitBroken = true;
            this.activeSession = false;
            clearPendingLocked();
            clearPairingLocked();
            ReflexClient.LOGGER.warn(
                    "[Reflex Vulkan] PresentWaitObserver 销毁排空超时（limit={}ms, slice={}ns），已熔断硬件上屏等待观测",
                    drainLimitMs, waitingSliceTimeoutNs);
        }
    }

    private void popHeadLocked() {
        if (obsCount > 0) {
            obsHead = (obsHead + 1) % PENDING_CAP;
            obsCount--;
        }
    }

    private void dropGenerationLocked(int gen) {
        while (obsCount > 0 && obsGen[obsHead] == gen) {
            popHeadLocked();
        }
    }

    private void clearPendingLocked() {
        obsHead = 0;
        obsCount = 0;
    }

    private void clearPairingLocked() {
        for (int i = 0; i < PAIR_CAP; i++) {
            gpuDoneFrameIds[i] = 0L;
            gpuDoneTimestamps[i] = 0L;
            scanoutFrameIds[i] = 0L;
            scanoutTimestamps[i] = 0L;
            scanoutTrackerEpochs[i] = 0L;
        }
        gpuDoneCursor = 0;
        scanoutCursor = 0;
    }

    private void putGpuDoneLocked(long frameId, long gpuDoneNs) {
        gpuDoneFrameIds[gpuDoneCursor] = frameId;
        gpuDoneTimestamps[gpuDoneCursor] = gpuDoneNs;
        gpuDoneCursor = (gpuDoneCursor + 1) % PAIR_CAP;
    }

    private long findAndConsumeGpuDoneLocked(long frameId) {
        for (int i = 0; i < PAIR_CAP; i++) {
            if (gpuDoneFrameIds[i] == frameId) {
                long ts = gpuDoneTimestamps[i];
                gpuDoneFrameIds[i] = 0L;
                gpuDoneTimestamps[i] = 0L;
                return ts;
            }
        }
        return 0L;
    }

    private void putScanoutLocked(long frameId, long scanoutNs, long trackerEpoch) {
        scanoutFrameIds[scanoutCursor] = frameId;
        scanoutTimestamps[scanoutCursor] = scanoutNs;
        scanoutTrackerEpochs[scanoutCursor] = trackerEpoch;
        scanoutCursor = (scanoutCursor + 1) % PAIR_CAP;
    }

    private int findScanoutSlotLocked(long frameId) {
        for (int i = 0; i < PAIR_CAP; i++) {
            if (scanoutFrameIds[i] == frameId) {
                return i;
            }
        }
        return -1;
    }
}
//?}