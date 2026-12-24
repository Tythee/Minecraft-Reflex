package io.tythee;

import io.tythee.config.ModConfig;
import static io.tythee.ReflexClient.LOGGER;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.ToIntFunction;

public class ReflexMetrics {
    private static final ReflexMetrics INSTANCE = new ReflexMetrics();

    public static ReflexMetrics getInstance() {
        return INSTANCE;
    }

    /** 本帧实测对齐误差; Long.MIN_VALUE = 无上一帧 GPU 完成时刻可参照。 */
    private long alignErrNs = 0;

    private double smoothGameMs = 0;
    private double smoothOversleepMs = 0;
    private double smoothRenderMs = 0;
    private double smoothSleepMs = 0;
    private double smoothPcMs = 0;
    private double smoothAlignErrMs = 0;
    /** 「视角 / 移动 / 世界 / 等VSync」四个延迟量的统一归约器与唯一真相源。 */
    private final LatencyBreakdownTracker latencyBreakdown = new LatencyBreakdownTracker();

    public LatencyBreakdownTracker getLatencyBreakdown() {
        return latencyBreakdown;
    }

    // ---- 原厂驱动遥测（NVIDIA VK_NV_low_latency2 等统一时钟域报告） ----
    private static final long NATIVE_TELEMETRY_STALE_NS = 2_000_000_000L;
    private NativeFrameTimingReport lastNativeReport = null;
    private long prevNativeGpuEndNs = 0L;
    private long lastNativeReportAtNs = 0L;
    private int nativeReportCount = 0;
    private double smoothNativePcMs = 0;
    private double smoothNativeCpuMs = 0;
    private double smoothNativeDriverMs = 0;
    private double smoothNativeOsQueueMs = 0;
    private double smoothNativeGpuMs = 0;
    private double smoothNativeGpuExecMs = 0;
    private double smoothNativeGpuQueueMs = 0;
    private boolean nativeGpuSplitKnown = false;
    private double smoothNativeSleepMs = 0;
    private double smoothNativeAlignErrMs = 0;
    private boolean nativeAlignErrValid = false;
    private long lastNativeSleepNs = 0L;

    private int frameCount = 0;
    private int starveCount = 0;
    private long lastLogTimeNs = System.nanoTime();
    /** 上次检查 config 文件修改时间的时刻 (4Hz 热重载用)。 */
    private long lastCfgCheckNs = 0L;
    private int framesSinceLastLog = 0;

    private long lastSleepReturnTime = 0;
    /** INPUT_SAMPLE: 输入轮询完成时刻。 */
    private long lastInputSampleTime = 0;
    /** SIMULATION_START: Minecraft.tick() 入口时刻。 */
    private long lastSimulationStartTime = 0;
    /** SIMULATION_END: Minecraft.tick() 返回时刻。 */
    private long lastSimulationEndTime = 0;
    private long lastRenderSubmitStartTime = 0;
    private long lastRenderSubmitEndTime = 0;
    private long lastPresentStartTime = 0;
    private long lastPresentEndTime = 0;
    private long lastGpuStartTimeSystem = 0;
    private long lastGpuEndTimeSystem = 0;
    private long lastClockOffset = 0;
    private long lastOversleepNs = 0;
    /** 上一帧的 GPU 完成时刻, Last 行的单根 | 用它。 */
    private long prevGpuEndTimeSystem = 0;
    /** AlignErr 需要一个已测的上一帧 GPU 完成时刻才有效; 无效时不参与平滑。 */
    private boolean alignErrValid = false;

    // 仅用于 F3/日志的显示平滑, 不参与任何控制回路, 因此不随硬件/帧率标定
    private static final float ALPHA = 0.15f;

    /**
     * 写入一帧原厂驱动遥测报告（例如 NVIDIA vkGetLatencyTimingsNV）。
     * 全部时间戳均来自同一驱动微秒时钟域，并包含软件层无法取得的 Driver / OSQueue 阶段。
     */
    public synchronized void recordNativeTimingReport(NativeFrameTimingReport report, long sleepNs) {
        recordNativeTimingReport(report, sleepNs, 0L);
    }

    /**
     * 写入一帧原厂驱动遥测报告并附带本帧世界游戏时钟相对输入轮询的滞后量 {@code worldLagNs}
     * （用于在同一驱动时钟域内精确还原 {@code worldOriginNs = viewOriginNs - worldLagNs}）。
     */
    public synchronized void recordNativeTimingReport(NativeFrameTimingReport report, long sleepNs, long worldLagNs) {
        if (report == null || !report.hasValidGpuStage()) {
            return;
        }
        long prevGpuEnd = 0L;
        if (report.prevFrameGpuEndNs > 0L && report.gpuRenderEndNs > report.prevFrameGpuEndNs) {
            prevGpuEnd = report.prevFrameGpuEndNs;
        } else if (this.lastNativeReport != null
                && this.lastNativeReport.frameId == report.frameId - 1L
                && report.gpuRenderEndNs > this.lastNativeReport.gpuRenderEndNs) {
            prevGpuEnd = this.lastNativeReport.gpuRenderEndNs;
        }
        this.prevNativeGpuEndNs = prevGpuEnd;
        this.lastNativeReport = report;
        this.lastNativeReportAtNs = System.nanoTime();
        this.lastNativeSleepNs = Math.max(0L, sleepNs);

        double pcMs = report.pcLatencyNs() / 1_000_000.0;
        double cpuMs = report.cpuWorkDurationNs() / 1_000_000.0;
        double drvMs = report.driverDurationNs() / 1_000_000.0;
        double osqMs = report.osQueueDurationNs() / 1_000_000.0;
        double gpuMs = report.gpuDurationNs() / 1_000_000.0;
        boolean splitKnown = prevGpuEnd > 0L && prevGpuEnd < report.gpuRenderEndNs;
        double gpuExecMs = report.gpuExecDurationNs(prevGpuEnd) / 1_000_000.0;
        double gpuQueueMs = report.gpuQueueWaitNs(prevGpuEnd) / 1_000_000.0;
        double sleepMs = this.lastNativeSleepNs / 1_000_000.0;

        boolean alignOk = prevGpuEnd > 0L && report.renderSubmitEndNs > 0L && report.gpuRenderEndNs > prevGpuEnd;
        double alignErrMs = alignOk ? ((report.renderSubmitEndNs - prevGpuEnd) / 1_000_000.0) : 0.0;
        this.nativeAlignErrValid = alignOk;
        if (alignOk && NativeLatencyBridge.isNativeSchedulingActive()) {
            ReflexClient.getScheduler().getGpuQueueAlignMonitor()
                    .recordContinuous(report.renderSubmitEndNs - prevGpuEnd);
        }

        if (nativeReportCount == 0) {
            smoothNativePcMs = pcMs;
            smoothNativeCpuMs = cpuMs;
            smoothNativeDriverMs = drvMs;
            smoothNativeOsQueueMs = osqMs;
            smoothNativeGpuMs = gpuMs;
            smoothNativeGpuExecMs = gpuExecMs;
            smoothNativeGpuQueueMs = gpuQueueMs;
            smoothNativeSleepMs = sleepMs;
            if (alignOk) {
                smoothNativeAlignErrMs = alignErrMs;
            }
        } else {
            smoothNativePcMs = ALPHA * pcMs + (1 - ALPHA) * smoothNativePcMs;
            smoothNativeCpuMs = ALPHA * cpuMs + (1 - ALPHA) * smoothNativeCpuMs;
            smoothNativeDriverMs = ALPHA * drvMs + (1 - ALPHA) * smoothNativeDriverMs;
            smoothNativeOsQueueMs = ALPHA * osqMs + (1 - ALPHA) * smoothNativeOsQueueMs;
            smoothNativeGpuMs = ALPHA * gpuMs + (1 - ALPHA) * smoothNativeGpuMs;
            if (splitKnown) {
                if (!nativeGpuSplitKnown) {
                    smoothNativeGpuExecMs = gpuExecMs;
                    smoothNativeGpuQueueMs = gpuQueueMs;
                } else {
                    smoothNativeGpuExecMs = ALPHA * gpuExecMs + (1 - ALPHA) * smoothNativeGpuExecMs;
                    smoothNativeGpuQueueMs = ALPHA * gpuQueueMs + (1 - ALPHA) * smoothNativeGpuQueueMs;
                }
            }
            smoothNativeSleepMs = ALPHA * sleepMs + (1 - ALPHA) * smoothNativeSleepMs;
            if (alignOk) {
                smoothNativeAlignErrMs = ALPHA * alignErrMs + (1 - ALPHA) * smoothNativeAlignErrMs;
            }
        }
        if (splitKnown) {
            nativeGpuSplitKnown = true;
        }
        nativeReportCount++;

        // 非重投影且未强制软件模式时，原厂报告在同一驱动时钟域内给出精确 GPU 完工终点，直接汇入统一延迟归约器
        io.tythee.warp.FrameWarpState warpState = io.tythee.warp.FrameWarpState.INSTANCE;
        if (!ModConfig.INSTANCE.isSoftwareBackendForced()
                && !warpState.isAsyncReceiverActive()
                && !warpState.isActiveLastFrame()) {
            long viewOrigin = report.frameOriginNs();
            long safeWorldLag = Math.max(0L, worldLagNs);
            long worldOrigin = (viewOrigin > safeWorldLag) ? (viewOrigin - safeWorldLag) : viewOrigin;
            latencyBreakdown.recordRenderProvenance(viewOrigin, worldOrigin, worldOrigin, report.gpuRenderEndNs);
        }

        // 即使软件 GPU 查询暂未就绪/降级，原厂遥测活跃时也维持 4Hz 配置热重载与 1Hz 原厂诊断日志
        long now = System.nanoTime();
        if (now - lastCfgCheckNs >= 250_000_000L) {
            lastCfgCheckNs = now;
            ModConfig.reloadIfChanged();
        }
        if (framesSinceLastLog == 0 && now - lastLogTimeNs >= 1_000_000_000L) {
            if (ModConfig.INSTANCE.isEnableDiagnosticLogging()) {
                LOGGER.info(formatNativeTimingsLog(report, lastNativeSleepNs, prevGpuEnd));
                LOGGER.info(ReflexClient.getScheduler().getInternalsString());
            }
            ReflexClient.getScheduler().resetAlignmentDiagWindows();
            lastLogTimeNs = now;
        }
    }

    private String formatNativeTimingsLog(NativeFrameTimingReport nr, long sleepNs, long prevGpuEndNs) {
        boolean splitKnown = prevGpuEndNs > 0L && prevGpuEndNs < nr.gpuRenderEndNs;
        String gpuDetail = splitKnown
                ? String.format(Locale.ROOT, "GPU(Exec): %.2fms | GPU(Queue): %.2fms | GPU(Total): %.2fms",
                        nr.gpuExecDurationNs(prevGpuEndNs) / 1_000_000.0,
                        nr.gpuQueueWaitNs(prevGpuEndNs) / 1_000_000.0,
                        nr.gpuDurationNs() / 1_000_000.0)
                : String.format(Locale.ROOT, "GPU(Total): %.2fms", nr.gpuDurationNs() / 1_000_000.0);
        return String.format(
                Locale.ROOT,
                "[Reflex NativeTimings] Frame #%d | Backend: %s | Sleep: %.2fms | PC(Native): %.2fms | CPU: %.2fms | Driver: %.2fms | OSQueue: %.2fms | %s",
                nr.frameId,
                formatPlainStatusBadge(),
                sleepNs / 1_000_000.0,
                nr.pcLatencyNs() / 1_000_000.0,
                nr.cpuWorkDurationNs() / 1_000_000.0,
                nr.driverDurationNs() / 1_000_000.0,
                nr.osQueueDurationNs() / 1_000_000.0,
                gpuDetail);
    }

    private boolean hasFreshNativeTelemetry() {
        return lastNativeReport != null
                && !ModConfig.INSTANCE.isSoftwareBackendForced()
                && !io.tythee.compat.SuperResolutionBridge.shouldYieldLatencyPacing()
                && !io.tythee.compat.GgtuBridge.shouldYieldLatencyPacing()
                && (System.nanoTime() - lastNativeReportAtNs) <= NATIVE_TELEMETRY_STALE_NS;
    }

    private String formatSoftwareSuffix() {
        StringBuilder sb = new StringBuilder();
        double swCap = ReflexClient.getScheduler().getActiveSoftwareFpsCap();
        if (swCap > 0.0) {
            if (Math.abs(swCap - Math.rint(swCap)) < 0.05) {
                sb.append(String.format(Locale.ROOT, " @%.0f", Math.rint(swCap)));
            } else {
                sb.append(String.format(Locale.ROOT, " @%.1f", swCap));
            }
        }
        if (!io.tythee.warp.FrameWarpState.INSTANCE.isAsyncReceiverActive()) {
            if (ReflexClient.getScheduler().isVBlankPacingActive()) {
                sb.append(" VSync");
            } else {
                String pwBadge = VulkanSoftwareBridge.getPresentWaitBadgeForF3();
                if (pwBadge != null && !pwBadge.isEmpty()) {
                    sb.append(" ").append(pwBadge);
                }
            }
        }
        return sb.toString();
    }

    private String formatStatusBadge() {
        String nativeLabel = NativeLatencyBridge.getActiveBackendLabel();
        String base;
        if (!ModConfig.INSTANCE.isReflexEnabled()) {
            base = (nativeLabel != null) ? ("§cDisabled §7(" + nativeLabel + ")") : "§cDisabled";
        } else if (io.tythee.compat.SuperResolutionBridge.shouldYieldLatencyPacing()) {
            base = "§eYielded (SR)";
        } else if (io.tythee.compat.GgtuBridge.shouldYieldLatencyPacing()) {
            base = "§eYielded (GGTU)";
        } else if (nativeLabel != null) {
            base = "§b" + nativeLabel;
        } else {
            String swSuffix = formatSoftwareSuffix();
            if (NativeLatencyBridge.hasRegisteredBackend() && ModConfig.INSTANCE.isSoftwareBackendForced()) {
                base = "§aSoftware" + swSuffix;
            } else {
                base = "§aEnabled" + swSuffix;
            }
        }
        String warpBadge = io.tythee.warp.FrameWarpState.INSTANCE.getBadgeForF3();
        if (warpBadge != null && !warpBadge.isEmpty()) {
            return base + " §7+ §d" + warpBadge;
        }
        return base;
    }

    private String formatPlainStatusBadge() {
        String nativeLabel = NativeLatencyBridge.getActiveBackendLabel();
        String base;
        if (!ModConfig.INSTANCE.isReflexEnabled()) {
            base = (nativeLabel != null) ? ("Disabled / " + nativeLabel) : "Disabled";
        } else if (io.tythee.compat.SuperResolutionBridge.shouldYieldLatencyPacing()) {
            base = "Yielded (SR)";
        } else if (io.tythee.compat.GgtuBridge.shouldYieldLatencyPacing()) {
            base = "Yielded (GGTU)";
        } else if (nativeLabel != null) {
            base = nativeLabel;
        } else {
            String swSuffix = formatSoftwareSuffix();
            if (NativeLatencyBridge.hasRegisteredBackend() && ModConfig.INSTANCE.isSoftwareBackendForced()) {
                base = "Software" + swSuffix;
            } else {
                base = "Enabled" + swSuffix;
            }
        }
        String warpBadge = io.tythee.warp.FrameWarpState.INSTANCE.getBadgeForF3();
        if (warpBadge != null && !warpBadge.isEmpty()) {
            return base + " + " + warpBadge;
        }
        return base;
    }

    public synchronized void recordFrame(
            GpuTimeCollector col,
            long gameNs,
            long oversleepNs,
            long renderNs,
            long sleepNs,
            long alignErrNs,
            boolean starved) {

        long truePcNs = (col != null && col.endTimeSystem != null && col.endTimeSystem > 0 && col.sleepReturnTime > 0)
                ? Math.max(0, col.endTimeSystem - col.sleepReturnTime)
                : Math.max(0, gameNs + renderNs);

        if (col != null) {
            // 先存上一帧的 GPU 完成时刻(Last 行的 | 用), 再被本帧覆盖
            this.prevGpuEndTimeSystem = this.lastGpuEndTimeSystem;
            this.lastSleepReturnTime = col.sleepReturnTime;
            this.lastInputSampleTime = (col.inputSampleTime > 0) ? col.inputSampleTime : col.sleepReturnTime;
            // 未 tick 的帧(菜单/加载)没有模拟起点, 退回输入采样点, 让 Sim 段仍有可见长度
            this.lastSimulationStartTime = (col.simulationStartTime > 0)
                    ? col.simulationStartTime : this.lastInputSampleTime;
            // 未 tick 时退回模拟起点, 使 Simulation 段长度为 0, 整段都算到 →RenderSubmit 空档里
            this.lastSimulationEndTime = (col.simulationEndTime > 0)
                    ? col.simulationEndTime : this.lastSimulationStartTime;
            this.lastRenderSubmitStartTime = (col.renderSubmitStartTime > 0) ? col.renderSubmitStartTime : col.sleepReturnTime;
            long effPresentEnd = (col.presentEndTime > 0)
                    ? col.presentEndTime
                    : ((col.renderSubmitEndTime > 0) ? col.renderSubmitEndTime : 0L);
            this.lastRenderSubmitEndTime = (col.renderSubmitEndTime > 0) ? col.renderSubmitEndTime : effPresentEnd;
            this.lastPresentStartTime = (col.presentStartTime > 0) ? col.presentStartTime : effPresentEnd;
            this.lastPresentEndTime = effPresentEnd;
            this.lastGpuStartTimeSystem = (col.startTimeSystem != null) ? col.startTimeSystem : 0;
            this.lastGpuEndTimeSystem = (col.endTimeSystem != null) ? col.endTimeSystem : 0;
            this.lastClockOffset = col.clockOffset;
            this.lastOversleepNs = oversleepNs;
        }

        this.alignErrNs = alignErrNs;

        double gameMs = gameNs / 1_000_000.0;
        double oversleepMsVal = oversleepNs / 1_000_000.0;
        double renderMs = renderNs / 1_000_000.0;
        double sleepMsVal = sleepNs / 1_000_000.0;
        double pcMs = truePcNs / 1_000_000.0;
        // Long.MIN_VALUE 是"本帧没有可参照的上一帧 GPU 完成时刻"的哨兵, 不是测量值。
        // 直接除 1e6 会得到约 -9.2e12ms 并折进 EMA, 之后要数百帧才衰减掉, 所以显式跳过。
        boolean alignErrOk = alignErrNs != Long.MIN_VALUE;
        this.alignErrValid = alignErrOk;
        double alignErrMsVal = alignErrNs / 1_000_000.0;

        if (frameCount == 0) {
            smoothGameMs = gameMs;
            smoothOversleepMs = oversleepMsVal;
            smoothRenderMs = renderMs;
            smoothSleepMs = sleepMsVal;
            smoothPcMs = pcMs;
            if (alignErrOk) {
                smoothAlignErrMs = alignErrMsVal;
            }
        } else {
            smoothGameMs = ALPHA * gameMs + (1 - ALPHA) * smoothGameMs;
            smoothOversleepMs = ALPHA * oversleepMsVal + (1 - ALPHA) * smoothOversleepMs;
            smoothRenderMs = ALPHA * renderMs + (1 - ALPHA) * smoothRenderMs;
            smoothSleepMs = ALPHA * sleepMsVal + (1 - ALPHA) * smoothSleepMs;
            smoothPcMs = ALPHA * pcMs + (1 - ALPHA) * smoothPcMs;
            if (alignErrOk) {
                smoothAlignErrMs = ALPHA * alignErrMsVal + (1 - ALPHA) * smoothAlignErrMs;
            }
        }

        boolean asyncActive = io.tythee.warp.FrameWarpState.INSTANCE.isAsyncReceiverActive();
        if (!asyncActive) {
            boolean useSoftwareProvenance = !hasFreshNativeTelemetry()
                    || io.tythee.warp.FrameWarpState.INSTANCE.isActiveLastFrame();
            if (useSoftwareProvenance && col != null && col.endTimeSystem != null && col.endTimeSystem > 0L) {
                long fallbackOrigin = (col.inputSampleTime > 0L) ? col.inputSampleTime : col.sleepReturnTime;
                long viewOrigin = (col.viewOriginTime > 0L) ? col.viewOriginTime : fallbackOrigin;
                long worldOrigin = (col.worldOriginTime > 0L) ? col.worldOriginTime : fallbackOrigin;
                long moveOrigin = (col.moveOriginTime > 0L) ? col.moveOriginTime : worldOrigin;
                latencyBreakdown.recordRenderProvenance(viewOrigin, moveOrigin, worldOrigin, col.endTimeSystem);
            }
            boolean vrrEnabled = ModConfig.INSTANCE.isVrrAutoFpsCap();
            boolean syncVsyncOn = VulkanSoftwareBridge.isFixedVsyncActive()
                    || ReflexClient.getScheduler().isVanillaVsyncEnabled();
            if (vrrEnabled || !syncVsyncOn) {
                latencyBreakdown.resetScanoutWait();
            } else if (col != null && col.targetVBlankNs > 0L
                    && col.endTimeSystem != null && col.endTimeSystem > 0L) {
                long periodNs = col.targetVBlankPeriodNs;
                if (periodNs <= 0L) {
                    periodNs = ReflexClient.getScheduler().getLastVBlankPeriodNs();
                }
                if (periodNs <= 0L) {
                    double hz = ReflexClient.getScheduler().getLastRefreshRateHz();
                    if (hz > 0.0 && Double.isFinite(hz)) {
                        periodNs = Math.max(1L, Math.round(1_000_000_000.0 / hz));
                    }
                }
                if (periodNs > 0L || col.endTimeSystem <= col.targetVBlankNs) {
                    latencyBreakdown.recordVBlankTargetProjection(
                            col.endTimeSystem, col.targetVBlankNs, periodNs);
                } else {
                    latencyBreakdown.clearVBlankPacerWait();
                }
            } else {
                latencyBreakdown.clearVBlankPacerWait();
            }
        }

        frameCount++;
        framesSinceLastLog++;
        if (starved) {
            starveCount++;
        }

        long now = System.nanoTime();
        // 配置热重载检查: 4Hz。诊断日志是 1Hz, 但热重载单独用更高频 —— 段长很短(秒级)的
        // 自动化测试里, "标记 -> 落盘 -> 生效"的滞后会直接吃掉可观比例的采样, 所以取 250ms。
        // mtime 检查是每秒 4 次系统调用, 不在逐帧热路径的量级上。
        if (now - lastCfgCheckNs >= 250_000_000L) {
            lastCfgCheckNs = now;
            ModConfig.reloadIfChanged();
        }
        if (now - lastLogTimeNs >= 1_000_000_000L) {
            if (ModConfig.INSTANCE.isEnableDiagnosticLogging()) {
                double elapsedSec = (now - lastLogTimeNs) / 1_000_000_000.0;
                double fps = framesSinceLastLog / elapsedSec;
                String mode = (smoothRenderMs >= smoothGameMs) ? "GPU-Bound" : "CPU-Bound";
                LOGGER.info(String.format(
                        Locale.ROOT,
                        "[Reflex Summary] FPS: %.1f | PC Latency: %.2fms | CPU: %.2fms | Oversleep: %.2fms | GPU: %.2fms | Sleep: %.2fms | AlignErr: %s | Starve: %d/%d | Mode: %s",
                        fps,
                        smoothPcMs,
                        smoothGameMs,
                        smoothOversleepMs,
                        smoothRenderMs,
                        smoothSleepMs,
                        alignErrText("%+.2fms"),
                        starveCount,
                        framesSinceLastLog,
                        mode));

                if (lastSleepReturnTime > 0 && lastGpuEndTimeSystem > 0) {
                    long inputSampleRelNs = Math.max(0, lastInputSampleTime - lastSleepReturnTime);
                    long simStartRelNs = Math.max(0, lastSimulationStartTime - lastSleepReturnTime);
                    long simEndRelNs = Math.max(0, lastSimulationEndTime - lastSleepReturnTime);
                    long renderSubmitStartRelNs = Math.max(0, lastRenderSubmitStartTime - lastSleepReturnTime);
                    long renderSubmitEndRelNs = Math.max(0, lastRenderSubmitEndTime - lastSleepReturnTime);
                    long presentStartRelNs = Math.max(0, lastPresentStartTime - lastSleepReturnTime);
                    long presentEndRelNs = Math.max(0, lastPresentEndTime - lastSleepReturnTime);
                    long gpuStartRelNs = lastGpuStartTimeSystem - lastSleepReturnTime;
                    long gpuEndRelNs = lastGpuEndTimeSystem - lastSleepReturnTime;
                    long gpuWorkNs = Math.max(0, lastGpuEndTimeSystem - lastGpuStartTimeSystem);
                    long trueLogPcNs = Math.max(0, lastGpuEndTimeSystem - lastSleepReturnTime);

                    double inputSampleMsVal = inputSampleRelNs / 1_000_000.0;
                    double simStartMsVal = simStartRelNs / 1_000_000.0;
                    double simEndMsVal = simEndRelNs / 1_000_000.0;
                    double renderSubmitStartMsVal = renderSubmitStartRelNs / 1_000_000.0;
                    double renderSubmitEndMsVal = renderSubmitEndRelNs / 1_000_000.0;
                    double presentStartMsVal = presentStartRelNs / 1_000_000.0;
                    double presentEndMsVal = presentEndRelNs / 1_000_000.0;
                    double gpuStartMsVal = gpuStartRelNs / 1_000_000.0;
                    double gpuEndMsVal = gpuEndRelNs / 1_000_000.0;
                    double gpuWorkMsVal = gpuWorkNs / 1_000_000.0;
                    double logOversleepMsVal = lastOversleepNs / 1_000_000.0;
                    // 标记之间的空档。NVIDIA 只给七个标记命名, 空档不作专名, 故一律用 "A→B" 描述。
                    double gapInputSimMs = Math.max(0, simStartRelNs - inputSampleRelNs) / 1_000_000.0;
                    double gapSimSubmitMs = Math.max(0, renderSubmitStartRelNs - simEndRelNs) / 1_000_000.0;
                    double gapSubmitPresentMs = Math.max(0, presentStartRelNs - renderSubmitEndRelNs) / 1_000_000.0;
                    double logAlignErrMsVal = alignErrNs / 1_000_000.0;
                    double truePcMsVal = trueLogPcNs / 1_000_000.0;
                    String logAlignErrText = alignErrNs != Long.MIN_VALUE
                            ? String.format(Locale.ROOT, "%+.2fms", logAlignErrMsVal) : "n/a";

                    LOGGER.info(String.format(
                            Locale.ROOT,
                            "[Reflex Timestamps] Frame #%d | Sleep: %.2fms | InputSample: T+%.2fms | Simulation: T+%.2fms..T+%.2fms | RenderSubmit: T+%.2fms..T+%.2fms | Present: T+%.2fms..T+%.2fms | GPU: T+%.2fms..T+%.2fms (Work: %.2fms, Oversleep: %.2fms) | Gaps: Input→Sim %.2fms, Sim→Submit %.2fms, Submit→Present %.2fms | AlignErr: %s | True PC Latency: %.2fms | ClockOffset: %dns",
                            frameCount,
                            sleepMsVal,
                            inputSampleMsVal,
                            simStartMsVal,
                            simEndMsVal,
                            renderSubmitStartMsVal,
                            renderSubmitEndMsVal,
                            presentStartMsVal,
                            presentEndMsVal,
                            gpuStartMsVal,
                            gpuEndMsVal,
                            gpuWorkMsVal,
                            logOversleepMsVal,
                            gapInputSimMs,
                            gapSimSubmitMs,
                            gapSubmitPresentMs,
                            logAlignErrText,
                            truePcMsVal,
                            lastClockOffset));
                }
                // 诊断: 原厂驱动全链路遥测（存在时输出，包含 Driver / OSQueue 与 GPU 排队/执行拆分）
                if (hasFreshNativeTelemetry()) {
                    LOGGER.info(formatNativeTimingsLog(lastNativeReport, lastNativeSleepNs, prevNativeGpuEndNs));
                }
                // 诊断: 等待计算的内部量与全部估计量, 用于还原"本次为什么等 0ms 还是 4ms"
                LOGGER.info(ReflexClient.getScheduler().getInternalsString());
            }
            ReflexClient.getScheduler().resetAlignmentDiagWindows();
            lastLogTimeNs = now;
            framesSinceLastLog = 0;
            starveCount = 0;
        }
    }

    private static final int DEFAULT_TIMELINE_WIDTH = 56;
    private static final int MIN_TIMELINE_WIDTH = 12;
    private static final int COMPACT_SWITCH_TRACK_CELLS = 20;
    /** F3 面板默认刷新节流间隔（250ms ≈ 4Hz），避免 100Hz 逐帧重绘导致甘特条与数值频闪。 */
    private static final long DEFAULT_F3_REFRESH_INTERVAL_NS = 250_000_000L;

    private long f3RefreshIntervalNs = DEFAULT_F3_REFRESH_INTERVAL_NS;
    private List<String> cachedF3Lines = null;
    private long cachedF3AtNs = 0L;
    private int cachedF3MaxWidthPx = 0;
    private int cachedF3WidestLinePx = 0;
    private boolean cachedF3HasMeasurer = false;
    private boolean cachedF3Timeline = false;
    private boolean cachedF3Enabled = false;
    private ModConfig.LatencyBackendMode cachedF3BackendMode = null;
    private boolean cachedF3NativeFresh = false;
    private boolean cachedF3DataReady = false;
    private String cachedF3StatusKey = null;

    /** 清空 F3 渲染缓存（配置/模式突变或测试需要立即观测新帧时调用）。 */
    public synchronized void invalidateDisplayCache() {
        cachedF3Lines = null;
        cachedF3AtNs = 0L;
    }

    /** 供测试调整 F3 刷新节流周期（默认 250ms）。 */
    public synchronized void setDisplayRefreshIntervalNs(long intervalNs) {
        this.f3RefreshIntervalNs = Math.max(0L, intervalNs);
        invalidateDisplayCache();
    }

    public synchronized List<String> getMetricsLines() {
        return getMetricsLines(Integer.MAX_VALUE, null);
    }

    /**
     * 生成 F3 面板展示行，并支持按可用像素宽度自动收缩甘特轨道宽度（26.4 双列卡片防遮挡用）。
     * 内置 4Hz（250ms）渲染快照节流：常规帧刷新保持稳定可读；若配置/后端/告警状态变化、
     * 数据首次就绪或可用宽度收窄导致缓存行可能越界，则立即重算。
     *
     * @param maxWidthPx    卡片允许的最大逻辑像素宽；{@link Integer#MAX_VALUE} 表示不限宽
     * @param widthMeasurer 字体测宽函数（如 {@code font::width}）；为 null 时保持默认 56 格宽度
     */
    public synchronized List<String> getMetricsLines(int maxWidthPx, ToIntFunction<String> widthMeasurer) {
        ModConfig cfg = ModConfig.INSTANCE;
        boolean timeline = cfg.isTimelineDiagram();
        boolean enabled = cfg.isReflexEnabled();
        ModConfig.LatencyBackendMode backendMode = cfg.getLatencyBackendMode();
        boolean nativeFresh = hasFreshNativeTelemetry();
        boolean hasMeasurer = (widthMeasurer != null);
        boolean dataReady = isTimelineDataReady(nativeFresh);
        String statusKey = buildStatusKey(timeline, nativeFresh);

        long now = System.nanoTime();
        if (cachedF3Lines != null && f3RefreshIntervalNs > 0L
                && (now - cachedF3AtNs) < f3RefreshIntervalNs
                && cachedF3HasMeasurer == hasMeasurer
                && cachedF3Timeline == timeline
                && cachedF3Enabled == enabled
                && cachedF3BackendMode == backendMode
                && cachedF3NativeFresh == nativeFresh
                && cachedF3DataReady == dataReady
                && java.util.Objects.equals(cachedF3StatusKey, statusKey)) {
            boolean widthCompatible = (maxWidthPx == cachedF3MaxWidthPx)
                    || (hasMeasurer
                        && maxWidthPx >= cachedF3WidestLinePx
                        && (cachedF3MaxWidthPx == Integer.MAX_VALUE
                            ? maxWidthPx == Integer.MAX_VALUE
                            : maxWidthPx < cachedF3MaxWidthPx + 24));
            if (widthCompatible) {
                return cachedF3Lines;
            }
        }

        List<String> fresh = computeMetricsLines(maxWidthPx, widthMeasurer, timeline, nativeFresh);
        int widestPx = 0;
        if (widthMeasurer != null) {
            for (String line : fresh) {
                int w = widthMeasurer.applyAsInt(line);
                if (w > widestPx) {
                    widestPx = w;
                }
            }
        }
        cachedF3Lines = java.util.Collections.unmodifiableList(fresh);
        cachedF3AtNs = now;
        cachedF3MaxWidthPx = maxWidthPx;
        cachedF3WidestLinePx = widestPx;
        cachedF3HasMeasurer = hasMeasurer;
        cachedF3Timeline = timeline;
        cachedF3Enabled = enabled;
        cachedF3BackendMode = backendMode;
        cachedF3NativeFresh = nativeFresh;
        cachedF3DataReady = dataReady;
        cachedF3StatusKey = statusKey;
        return cachedF3Lines;
    }

    private boolean isTimelineDataReady(boolean nativeFresh) {
        if (nativeFresh) {
            NativeFrameTimingReport r = lastNativeReport;
            return r != null && r.frameOriginNs() > 0L && r.gpuRenderEndNs > r.frameOriginNs();
        }
        return lastSleepReturnTime > 0 && lastRenderSubmitStartTime > 0
                && lastGpuEndTimeSystem > 0 && lastPresentEndTime > 0;
    }

    private String buildStatusKey(boolean timeline, boolean nativeFresh) {
        String badge = formatPlainStatusBadge();
        String notice = NativeLatencyBridge.getStatusNoticeForF3();
        String srNotice = io.tythee.compat.SuperResolutionBridge.getStatusNoticeForF3();
        String ggtuNotice = io.tythee.compat.GgtuBridge.getStatusNoticeForF3();
        String warpNotice = io.tythee.warp.FrameWarpState.INSTANCE.getStatusNoticeForF3();
        String vkSwNotice = (!timeline || !nativeFresh) ? VulkanSoftwareBridge.getStatusNoticeForF3() : null;
        String abn = (!timeline || !nativeFresh) ? ReflexClient.getScheduler().getAbnormalStatusForF3() : null;
        String fb = (!timeline || !nativeFresh) ? GpuTimeCollector.fallbackStatusForF3() : null;
        boolean syncVsync = VulkanSoftwareBridge.isFixedVsyncActive()
                || ReflexClient.getScheduler().isVanillaVsyncEnabled();
        return badge + "|" + (notice != null ? notice : "")
                + "|" + (srNotice != null ? srNotice : "")
                + "|" + (ggtuNotice != null ? ggtuNotice : "")
                + "|" + (warpNotice != null ? warpNotice : "")
                + "|" + (vkSwNotice != null ? vkSwNotice : "")
                + "|" + (abn != null ? abn : "")
                + "|" + (fb != null ? fb : "")
                + "|" + (syncVsync ? "1" : "0")
                + "|" + (ModConfig.INSTANCE.isVrrAutoFpsCap() ? "1" : "0");
    }

    private List<String> computeMetricsLines(
            int maxWidthPx, ToIntFunction<String> widthMeasurer,
            boolean timeline, boolean nativeFresh) {
        if (!timeline) {
            // 即使关闭时间轴, 异常与回退状态也必须显示 —— 它们是"出问题时才出现"的提示,
            // 不应该因为用户关了甘特图就看不到。
            List<String> single = new ArrayList<>(6);
            single.add(getMetricsString());
            appendWarpAndLatencyLines(single, maxWidthPx, widthMeasurer, nativeFresh);
            appendStatusNotices(single, true);
            return single;
        }

        if (nativeFresh) {
            return buildNativeTimelineLines(maxWidthPx, widthMeasurer);
        }

        List<String> list = new ArrayList<>(12);
        String status = formatStatusBadge();
        String pcColor = smoothPcMs < 20.0 ? "§a" : (smoothPcMs < 30.0 ? "§e" : "§c");
        // 对齐误差: |err| 越小 = Present 起始越贴近 GPU 变闲时刻; 符号有意义故不取绝对值显示
        String alignColor = !alignErrValid ? "§7"
                : (Math.abs(smoothAlignErrMs) <= 0.5 ? "§a" : (Math.abs(smoothAlignErrMs) <= 2.0 ? "§e" : "§c"));

        list.add(pickHeader(maxWidthPx, widthMeasurer,
                String.format(Locale.ROOT,
                        "§6[Reflex Pipeline] %sPC: %.1fms §7(Sleep: §e%.1fms§7 | %sAlignErr: %s§7 | %s§7)",
                        pcColor, smoothPcMs, smoothSleepMs, alignColor, alignErrText("%+.1fms"), status),
                String.format(Locale.ROOT,
                        "§6[Reflex] %sPC:%.1fms §7(Slp:§e%.1f §7%sErr:%s §7| %s§7)",
                        pcColor, smoothPcMs, smoothSleepMs, alignColor, alignErrText("%+.1f"), status),
                String.format(Locale.ROOT,
                        "§6[Reflex] %sPC:%.1fms §7(%s§7)",
                        pcColor, smoothPcMs, status)));

        appendWarpAndLatencyLines(list, maxWidthPx, widthMeasurer, false);
        appendStatusNotices(list, true);

        boolean ok = lastSleepReturnTime > 0 && lastRenderSubmitStartTime > 0
                && lastGpuEndTimeSystem > 0 && lastPresentEndTime > 0;
        if (!ok) {
            list.add("§7└─ (等待时间戳就绪)");
            return list;
        }
        double tInput = Math.max(0.0, lastInputSampleTime - lastSleepReturnTime) / 1e6;
        double tSimStart = Math.max(0.0, lastSimulationStartTime - lastSleepReturnTime) / 1e6;
        double tSimEnd = Math.max(0.0, lastSimulationEndTime - lastSleepReturnTime) / 1e6;
        double tRenderStart = Math.max(0.0, lastRenderSubmitStartTime - lastSleepReturnTime) / 1e6;
        double tRenderEnd = Math.max(0.0, lastRenderSubmitEndTime - lastSleepReturnTime) / 1e6;
        double tPresentStart = Math.max(0.0, lastPresentStartTime - lastSleepReturnTime) / 1e6;
        double tPresentEnd = Math.max(0.0, lastPresentEndTime - lastSleepReturnTime) / 1e6;
        double tGpuStart = (lastGpuStartTimeSystem - lastSleepReturnTime) / 1e6;
        double tGpuEnd = (lastGpuEndTimeSystem - lastSleepReturnTime) / 1e6;
        boolean hasPrev = prevGpuEndTimeSystem > 0 && lastGpuEndTimeSystem > prevGpuEndTimeSystem;
        double tPrevGpuEnd = hasPrev ? (prevGpuEndTimeSystem - lastSleepReturnTime) / 1e6 : Double.NaN;

        double lo = 0.0;
        double hi = Math.max(tGpuEnd, tPresentEnd);
        if (hasPrev) {
            lo = Math.min(lo, tPrevGpuEnd);
            hi = Math.max(hi, tPrevGpuEnd);
        }

        List<GanttRow> rows = new ArrayList<>(6);
        addBaseTimelineRows(rows, hasPrev, tPrevGpuEnd,
                hasPrev ? String.format(Locale.ROOT, "上帧GPU完成: T+%.2fms | AlignErr零点 %s", tPrevGpuEnd, alignErrText("%+.2fms")) : "",
                hasPrev ? String.format(Locale.ROOT, "Prev T+%.1f | Err %s", tPrevGpuEnd, alignErrText("%+.1f")) : "",
                tInput, tSimStart, tSimEnd, tRenderStart, tRenderEnd, tPresentStart, tPresentEnd);
        rows.add(GanttRow.bar("GPU     ", "§d", tGpuStart, tGpuEnd,
                String.format(Locale.ROOT, "GPU: %.2fms (纯执行) | Oversleep: %.2fms",
                        Math.max(0.0, tGpuEnd - tGpuStart), smoothOversleepMs),
                String.format(Locale.ROOT, "%.1fms | OS %.1f",
                        Math.max(0.0, tGpuEnd - tGpuStart), smoothOversleepMs)));

        renderGanttRows(list, rows, lo, hi, maxWidthPx, widthMeasurer);
        return list;
    }

    /**
     * 在 F3 卡片中追加异步重投影实时帧率行（仅异步激活时）与统一的「视角 / 移动 / 世界 / 等VSync」延迟拆解行
     * （异步重投影、同步帧尾重投影与纯 Reflex / 关闭重投影均展示，便于直观对照）。
     */
    private void appendWarpAndLatencyLines(
            List<String> list, int maxWidthPx, ToIntFunction<String> widthMeasurer, boolean nativeFresh) {
        io.tythee.warp.FrameWarpState warp = io.tythee.warp.FrameWarpState.INSTANCE;
        boolean asyncActive = warp.isAsyncReceiverActive();

        if (asyncActive) {
            double hz = warp.getAsyncPresentHz();
            String fpsText = (hz >= 0.5) ? String.format(Locale.ROOT, "%.1f", hz) : "--";
            int targetFps = warp.getTargetOutputFps();
            String targetFull = (targetFps > 0) ? ("目标: " + targetFps) : "1:1 仅降延迟";
            String targetCompact = (targetFps > 0) ? ("@" + targetFps) : "1:1";
            String vsBadge = io.tythee.warp.FrameWarpPacing.presentModeBadge(
                    warp.getPresentModeCode(), warp.isVsyncActive());
            String vsText = (vsBadge != null) ? vsBadge : "NoVSync";
            if (warp.isVblankAligned() && vsBadge != null) {
                vsText = vsText + "+VBlank";
            }
            String vsShort = (vsBadge != null) ? vsBadge : "Off";
            String queueText = warp.isAsyncComputeQueueActive()
                    ? "异步计算队列"
                    : (warp.isDedicatedQueueActive() ? "独立队列" : "共享队列");

            list.add(pickHeader(maxWidthPx, widthMeasurer,
                    String.format(Locale.ROOT,
                            "§d[Async Warp] §b%s FPS §7(%s | %s | %s)",
                            fpsText, targetFull, vsText, queueText),
                    String.format(Locale.ROOT,
                            "§d[Warp] §b%s FPS §7(%s | %s | %s)",
                            fpsText, targetCompact, vsText, queueText),
                    String.format(Locale.ROOT,
                            "§d[Warp] §b%s FPS §7(%s | %s)",
                            fpsText, targetCompact, vsShort),
                    String.format(Locale.ROOT,
                            "§d[Warp] §b%s FPS",
                            fpsText)));
        }

        if (!latencyBreakdown.hasRenderSamples()) {
            return;
        }
        double viewMs = latencyBreakdown.getSmoothViewMs();
        double moveMs = latencyBreakdown.getSmoothMoveMs();
        double worldMs = latencyBreakdown.getSmoothWorldMs();
        boolean vrrEnabled = ModConfig.INSTANCE.isVrrAutoFpsCap();
        boolean vsyncExpected;
        if (asyncActive) {
            vsyncExpected = warp.isVsyncActive()
                    && !vrrEnabled
                    && (warp.isVblankAligned()
                        || warp.getPresentModeCode() == io.tythee.warp.FrameWarpPacing.MODE_FIFO);
        } else {
            boolean syncVsyncOn = VulkanSoftwareBridge.isFixedVsyncActive()
                    || ReflexClient.getScheduler().isVanillaVsyncEnabled();
            vsyncExpected = syncVsyncOn && !vrrEnabled;
        }
        double vsWaitMs = vsyncExpected ? latencyBreakdown.getEffectiveVsyncWaitMs() : Double.NaN;
        boolean hasVsWait = Double.isFinite(vsWaitMs) && vsWaitMs >= 0.0;
        boolean showFifoWait = !hasVsWait && vsyncExpected;
        String viewColor = warpLatencyColor(viewMs);
        String moveColor = warpLatencyColor(moveMs);
        String worldColor = warpLatencyColor(worldMs);

        String vsFullSuffix = hasVsWait
                ? String.format(Locale.ROOT, " §7| 等VSync: §b+%.1fms", vsWaitMs)
                : (showFifoWait ? " §7| 等VSync: §7FIFO" : "");
        String vsMedSuffix = hasVsWait
                ? String.format(Locale.ROOT, " §b+VS%.1fms", vsWaitMs)
                : (showFifoWait ? " §7+FIFO" : "");
        String vsCompactSuffix = hasVsWait
                ? String.format(Locale.ROOT, " §b+VS%.1f", vsWaitMs)
                : (showFifoWait ? " §7+FIFO" : "");

        list.add(pickHeader(maxWidthPx, widthMeasurer,
                String.format(Locale.ROOT,
                        "§7└ 延迟  视角: %s%.1fms§7 | 移动: %s%.1fms§7+1t | 世界: %s%.1fms§7+1t%s",
                        viewColor, viewMs, moveColor, moveMs, worldColor, worldMs, vsFullSuffix),
                String.format(Locale.ROOT,
                        "§7└ 视角:%s%.1fms §7移:%s%.1f§7+1t 世:%s%.1f§7+1t%s",
                        viewColor, viewMs, moveColor, moveMs, worldColor, worldMs, vsMedSuffix),
                String.format(Locale.ROOT,
                        "§7└ 视%s%.1f §7移%s%.1f§7+1t 世%s%.1f§7+1t%s",
                        viewColor, viewMs, moveColor, moveMs, worldColor, worldMs, vsCompactSuffix),
                String.format(Locale.ROOT,
                        "§7└ 视%s%.1f §7移%s%.1f §7世%s%.1f",
                        viewColor, viewMs, moveColor, moveMs, worldColor, worldMs)));
    }

    private static String warpLatencyColor(double ms) {
        if (ms < 10.0) {
            return "§a";
        }
        return (ms <= 35.0) ? "§e" : "§c";
    }

    /** 追加 F3 顶部状态提示行（原厂回退/兼容让位说明；软件路径额外展示异常告警与时钟回退提示）。 */
    private static void appendStatusNotices(List<String> list, boolean includeSoftwareDiagnostics) {
        String srNotice = io.tythee.compat.SuperResolutionBridge.getStatusNoticeForF3();
        if (srNotice != null) {
            list.add(srNotice);
        }
        String ggtuNotice = io.tythee.compat.GgtuBridge.getStatusNoticeForF3();
        if (ggtuNotice != null) {
            list.add(ggtuNotice);
        }
        String nativeNotice = NativeLatencyBridge.getStatusNoticeForF3();
        if (nativeNotice != null) {
            list.add(nativeNotice);
        }
        String warpNotice = io.tythee.warp.FrameWarpState.INSTANCE.getStatusNoticeForF3();
        if (warpNotice != null) {
            String prefix = (io.tythee.warp.FrameWarpState.INSTANCE.getFaultReason() != null)
                    ? "§c[Reflex] " : "§e[Reflex] ";
            list.add(prefix + warpNotice);
        }
        if (includeSoftwareDiagnostics) {
            String vkSwNotice = VulkanSoftwareBridge.getStatusNoticeForF3();
            if (vkSwNotice != null) {
                list.add(vkSwNotice);
            }
            // 异常状态行: 有任何 WARN 级别的异常时立刻展示在 F3 面板，便于截图定位。
            String abnormalLine = ReflexClient.getScheduler().getAbnormalStatusForF3();
            if (abnormalLine != null) {
                list.add(abnormalLine);
            }
            // 回退状态行: 仅当 GPU 时钟走 glFinish 回退标定时显示，快路径不显示以保持面板干净。
            String fbLine = GpuTimeCollector.fallbackStatusForF3();
            if (fbLine != null) {
                list.add(fbLine);
            }
        }
    }

    /** 统一甘特行模型：支持单点标记行（Last）、单段条与双段条（如 Sim→Sub 空档、GPU 排队+执行）。 */
    private static final class GanttRow {
        final String label;
        final String c1;
        final char ch1;
        final String c2;
        final char ch2;
        final double a;
        final double b;
        final double c;
        final boolean markOnly;
        final String fullExtra;
        final String compactExtra;

        private GanttRow(String label, String c1, char ch1, String c2, char ch2,
                         double a, double b, double c,
                         boolean markOnly,
                         String fullExtra, String compactExtra) {
            this.label = label;
            this.c1 = c1;
            this.ch1 = ch1;
            this.c2 = c2;
            this.ch2 = ch2;
            this.a = a;
            this.b = b;
            this.c = c;
            this.markOnly = markOnly;
            this.fullExtra = fullExtra;
            this.compactExtra = compactExtra;
        }

        static GanttRow mark(String label, double t, String fullExtra, String compactExtra) {
            return new GanttRow(label, null, ' ', null, ' ', t, t, t, true, fullExtra, compactExtra);
        }

        static GanttRow bar(String label, String color, double start, double end,
                            String fullExtra, String compactExtra) {
            return new GanttRow(label, color, '█', color, '█', start, end, end, false, fullExtra, compactExtra);
        }

        /** 先实心 [a,b]、后半块 [b,c]（用于 Sim 执行 + 到 Submit 空档）。 */
        static GanttRow bar2(String label, String c1, String c2, double a, double b, double c,
                             String fullExtra, String compactExtra) {
            return new GanttRow(label, c1, '█', c2, '▒', a, b, c, false, fullExtra, compactExtra);
        }

        /** 先半块 [a,b]、后实心 [b,c]（用于原厂 GPU 硬件队列等待 + 实际执行）。 */
        static GanttRow bar2LeadShade(String label, String waitColor, String execColor,
                                      double waitStart, double execStart, double execEnd,
                                      String fullExtra, String compactExtra) {
            return new GanttRow(label, waitColor, '▒', execColor, '█',
                    waitStart, execStart, execEnd, false, fullExtra, compactExtra);
        }
    }

    /**
     * 拼装软件/原厂共用的基础 5 行甘特（Last / Input / Sim / Submit / Present）。
     * 行标签补白按 MC 默认字体实测 advance 精确对齐到 38px（Present=40px 残差 +2px）。
     */
    private static void addBaseTimelineRows(
            List<GanttRow> rows,
            boolean hasPrev, double tPrevGpuEnd, String prevFull, String prevCompact,
            double tInput, double tSimStart, double tSimEnd,
            double tSubStart, double tSubEnd, double tPresStart, double tPresEnd) {
        if (hasPrev) {
            rows.add(GanttRow.mark("Last    ", tPrevGpuEnd, prevFull, prevCompact));
        }
        double gapInputToSim = Math.max(0.0, tSimStart - tInput);
        double simDur = Math.max(0.0, tSimEnd - tSimStart);
        double gapSimToSub = Math.max(0.0, tSubStart - tSimEnd);
        double subDur = Math.max(0.0, tSubEnd - tSubStart);
        double gapSubToPres = Math.max(0.0, tPresStart - tSubEnd);
        double presDur = Math.max(0.0, tPresEnd - tPresStart);

        rows.add(GanttRow.bar("Input   ", "§a", 0.0, tInput,
                String.format(Locale.ROOT, "Input: T+%.2fms | →Sim: %.2fms", tInput, gapInputToSim),
                String.format(Locale.ROOT, "T+%.1f →Sim %.1f", tInput, gapInputToSim)));
        rows.add(GanttRow.bar2("Sim      ", "§b", "§e", tSimStart, tSimEnd, tSubStart,
                String.format(Locale.ROOT, "Simulation: %.2fms | →RenderSubmit: %.2fms", simDur, gapSimToSub),
                String.format(Locale.ROOT, "%.1fms →Sub %.1f", simDur, gapSimToSub)));
        rows.add(GanttRow.bar("Submit  ", "§3", tSubStart, tSubEnd,
                String.format(Locale.ROOT, "RenderSubmit: %.2fms | →Present: %.2fms", subDur, gapSubToPres),
                String.format(Locale.ROOT, "%.1fms →Pres %.1f", subDur, gapSubToPres)));
        rows.add(GanttRow.bar("Present", "§6", tPresStart, tPresEnd,
                String.format(Locale.ROOT, "Present: %.2fms", presDur),
                String.format(Locale.ROOT, "%.2fms", presDur)));
    }

    /** 统一根据可用像素宽决定轨道格数与紧凑文案，并将 GanttRow 列表渲染到 F3 行中。 */
    private static void renderGanttRows(
            List<String> out, List<GanttRow> rows,
            double lo, double hi,
            int maxWidthPx, ToIntFunction<String> widthMeasurer) {
        if (hi - lo < 1.0) {
            hi = lo + 1.0;
        }
        String[] fullExtras = new String[rows.size()];
        String[] compactExtras = new String[rows.size()];
        for (int i = 0; i < rows.size(); i++) {
            fullExtras[i] = rows.get(i).fullExtra;
            compactExtras[i] = rows.get(i).compactExtra;
        }
        int[] layout = resolveTimelineLayout(maxWidthPx, widthMeasurer, fullExtras, compactExtras);
        int w = layout[0];
        boolean compact = layout[1] != 0;

        for (GanttRow row : rows) {
            String extra = compact ? row.compactExtra : row.fullExtra;
            if (row.markOnly) {
                out.add(String.format(Locale.ROOT, "§7├─ %s│ %s §7%s",
                        row.label, markedTrack(w, pos(row.a, lo, hi, w)), extra));
            } else {
                String colored = timelineBar2(lo, hi, w, row.a, row.b, row.c, row.c1, row.ch1, row.c2, row.ch2);
                out.add(String.format(Locale.ROOT, "§7├─ %s│ %s §7%s", row.label, colored, extra));
            }
        }
    }

    private static String pickHeader(int maxWidthPx, ToIntFunction<String> widthMeasurer, String... candidates) {
        if (candidates == null || candidates.length == 0) {
            return "";
        }
        if (widthMeasurer == null || maxWidthPx <= 0 || maxWidthPx == Integer.MAX_VALUE) {
            return candidates[0];
        }
        for (String c : candidates) {
            if (widthMeasurer.applyAsInt(c) <= maxWidthPx) {
                return c;
            }
        }
        return candidates[candidates.length - 1];
    }

    /**
     * 根据可用像素宽度计算甘特轨道格数与是否切紧凑后缀。
     * 返回 {@code int[]{trackCells, compactFlag (0/1)}}。
     */
    private static int[] resolveTimelineLayout(
            int maxWidthPx,
            ToIntFunction<String> widthMeasurer,
            String[] fullExtras,
            String[] compactExtras) {
        if (widthMeasurer == null || maxWidthPx <= 0 || maxWidthPx == Integer.MAX_VALUE) {
            return new int[]{DEFAULT_TIMELINE_WIDTH, 0};
        }
        int prefixPx = widthMeasurer.applyAsInt("§7├─ Present│  ");
        int cellPx = Math.max(1, Math.max(widthMeasurer.applyAsInt("░"), widthMeasurer.applyAsInt("█")));

        int maxFullExtra = 0;
        for (String s : fullExtras) {
            if (s != null && !s.isEmpty()) {
                maxFullExtra = Math.max(maxFullExtra, widthMeasurer.applyAsInt(s));
            }
        }
        int fullCells = (maxWidthPx - prefixPx - maxFullExtra) / cellPx;
        if (fullCells >= COMPACT_SWITCH_TRACK_CELLS) {
            return new int[]{Math.min(DEFAULT_TIMELINE_WIDTH, fullCells), 0};
        }

        int maxCompactExtra = 0;
        for (String s : compactExtras) {
            if (s != null && !s.isEmpty()) {
                maxCompactExtra = Math.max(maxCompactExtra, widthMeasurer.applyAsInt(s));
            }
        }
        int compactCells = (maxWidthPx - prefixPx - maxCompactExtra) / cellPx;
        int clamped = Math.max(MIN_TIMELINE_WIDTH, Math.min(DEFAULT_TIMELINE_WIDTH, compactCells));
        return new int[]{clamped, 1};
    }

    /** 时间 → 字符列(按窗口 [lo,hi] 线性映射到 [0,W])。 */
    private static int pos(double t, double lo, double hi, int w) {
        if (hi <= lo) return 0;
        int p = (int) Math.round((t - lo) / (hi - lo) * w);
        return Math.max(0, Math.min(w, p));
    }

    /** AlignErr: 做过对齐就带符号显示, 没做过就 n/a。 */
    private String alignErrText(String fmt) {
        return alignErrValid ? String.format(Locale.ROOT, fmt, smoothAlignErrMs) : "n/a";
    }

    /** 暗轨 + 亮白 | 标记(独立上色, 保证在深色背景上可见)。 */
    private static String markedTrack(int w, int... marks) {
        StringBuilder sb = new StringBuilder();
        int prev = 0;
        for (int m : marks) {
            m = Math.max(0, Math.min(w - 1, m));
            if (m < prev) continue;
            sb.append("§8").append(repeatChar('░', m - prev));
            sb.append("§f|");
            prev = m + 1;
        }
        sb.append("§8").append(repeatChar('░', w - prev));
        return sb.toString();
    }

    /**
     * 长度为 w 的甘特轨道：前段 [a,b] 用 c1+ch1，后段 [b,c] 用 c2+ch2，两侧暗轨留空。
     * 单段条只需传入 b==c。
     */
    private static String timelineBar2(double lo, double hi, int w,
                                       double a, double b, double c,
                                       String c1, char ch1, String c2, char ch2) {
        int pa = pos(a, lo, hi, w);
        int pb = Math.max(pa, pos(b, lo, hi, w));
        int pc = Math.max(pb, pos(c, lo, hi, w));
        StringBuilder colored = new StringBuilder(w + 16);
        colored.append("§8").append(repeatChar('░', pa));
        if (pb > pa) {
            colored.append(c1).append(repeatChar(ch1, pb - pa));
        }
        if (pc > pb) {
            colored.append(c2).append(repeatChar(ch2, pc - pb));
        }
        colored.append("§8").append(repeatChar('░', Math.max(0, w - pc)));
        return colored.toString();
    }

    private static String repeatChar(char ch, int count) {
        if (count <= 0) return "";
        char[] arr = new char[count];
        java.util.Arrays.fill(arr, ch);
        return new String(arr);
    }

    /**
     * 原厂遥测甘特图（NVIDIA VK_NV_low_latency2 等统一时钟域报告）:
     * 复用基础 5 行甘特布局，在 Present 与 GPU 之间展开软件层拿不到的 Driver 与 OSQueue 两行。
     * 行标签像素宽度同样精确对齐到 38px:
     *   Drv(18px) + 5空格(20px) = 38px；OSQ(18px) + 5空格(20px) = 38px。
     */
    private List<String> buildNativeTimelineLines(int maxWidthPx, ToIntFunction<String> widthMeasurer) {
        List<String> list = new ArrayList<>(12);
        String status = formatStatusBadge();
        String pcColor = smoothNativePcMs < 20.0 ? "§a" : (smoothNativePcMs < 30.0 ? "§e" : "§c");
        String osqColor = smoothNativeOsQueueMs <= 0.5 ? "§a" : (smoothNativeOsQueueMs <= 2.0 ? "§e" : "§c");

        list.add(pickHeader(maxWidthPx, widthMeasurer,
                String.format(Locale.ROOT,
                        "§6[Reflex Pipeline] %sPC: %.1fms §7(Sleep: §e%.1fms§7 | Drv: §9%.2fms§7 | OSQ: %s%.2fms§7 | %s§7)",
                        pcColor, smoothNativePcMs, smoothNativeSleepMs, smoothNativeDriverMs, osqColor, smoothNativeOsQueueMs, status),
                String.format(Locale.ROOT,
                        "§6[Reflex] %sPC:%.1fms §7(Slp:§e%.1f §7Drv:§9%.2f §7OSQ:%s%.2f §7| %s§7)",
                        pcColor, smoothNativePcMs, smoothNativeSleepMs, smoothNativeDriverMs, osqColor, smoothNativeOsQueueMs, status),
                String.format(Locale.ROOT,
                        "§6[Reflex] %sPC:%.1fms §7(Slp:§e%.1f §7| %s§7)",
                        pcColor, smoothNativePcMs, smoothNativeSleepMs, status),
                String.format(Locale.ROOT,
                        "§6[Reflex] %sPC:%.1fms §7(%s§7)",
                        pcColor, smoothNativePcMs, status)));

        appendWarpAndLatencyLines(list, maxWidthPx, widthMeasurer, true);
        appendStatusNotices(list, false);

        NativeFrameTimingReport r = lastNativeReport;
        long origin = r.frameOriginNs();
        if (origin <= 0L || r.gpuRenderEndNs <= origin) {
            list.add("§7└─ (等待原厂遥测就绪)");
            return list;
        }

        double tInput = (r.inputSampleNs > 0L) ? Math.max(0.0, (r.inputSampleNs - origin) / 1e6) : 0.0;
        double tSimStart = (r.simStartNs > 0L) ? Math.max(0.0, (r.simStartNs - origin) / 1e6) : tInput;
        double tSimEnd = (r.simEndNs > 0L) ? Math.max(tSimStart, (r.simEndNs - origin) / 1e6) : tSimStart;
        double tSubmitStart = (r.renderSubmitStartNs > 0L) ? Math.max(0.0, (r.renderSubmitStartNs - origin) / 1e6) : tSimEnd;
        double tSubmitEnd = (r.renderSubmitEndNs > 0L) ? Math.max(tSubmitStart, (r.renderSubmitEndNs - origin) / 1e6) : tSubmitStart;
        double tPresentStart = (r.presentStartNs > 0L) ? Math.max(0.0, (r.presentStartNs - origin) / 1e6) : tSubmitEnd;
        double tPresentEnd = (r.presentEndNs > 0L) ? Math.max(tPresentStart, (r.presentEndNs - origin) / 1e6) : tPresentStart;
        double tDriverStart = r.hasDriverStage() ? (r.driverStartNs - origin) / 1e6 : Double.NaN;
        double tDriverEnd = r.hasDriverStage() ? (r.driverEndNs - origin) / 1e6 : Double.NaN;
        double tOsqStart = r.hasOsQueueStage() ? (r.osRenderQueueStartNs - origin) / 1e6 : Double.NaN;
        // Windows WDDM 下驱动将 osRenderQueueEnd 置为 GPU 结束时刻；用 osQueueWaitEndNs 截取真正的入队等待段
        double tOsqEnd = r.hasOsQueueStage() ? (r.osQueueWaitEndNs() - origin) / 1e6 : Double.NaN;
        double tGpuStart = (r.gpuRenderStartNs - origin) / 1e6;
        double tGpuEnd = (r.gpuRenderEndNs - origin) / 1e6;

        boolean hasPrev = prevNativeGpuEndNs > 0L && r.gpuRenderEndNs > prevNativeGpuEndNs;
        double tPrevGpuEnd = hasPrev ? (prevNativeGpuEndNs - origin) / 1e6 : Double.NaN;

        double lo = 0.0;
        double hi = Math.max(tGpuEnd, tPresentEnd);
        if (r.hasDriverStage()) {
            lo = Math.min(lo, tDriverStart);
            hi = Math.max(hi, tDriverEnd);
        }
        if (r.hasOsQueueStage()) {
            lo = Math.min(lo, tOsqStart);
            hi = Math.max(hi, tOsqEnd);
        }
        if (hasPrev) {
            lo = Math.min(lo, tPrevGpuEnd);
            hi = Math.max(hi, tPrevGpuEnd);
        }

        String nativeAlignText = nativeAlignErrValid
                ? String.format(Locale.ROOT, "%+.2fms", smoothNativeAlignErrMs) : "n/a";
        String nativeAlignShort = nativeAlignErrValid
                ? String.format(Locale.ROOT, "%+.1f", smoothNativeAlignErrMs) : "n/a";

        List<GanttRow> rows = new ArrayList<>(8);
        addBaseTimelineRows(rows, hasPrev, tPrevGpuEnd,
                hasPrev ? String.format(Locale.ROOT, "上帧GPU完成: T+%.2fms | AlignErr: %s", tPrevGpuEnd, nativeAlignText) : "",
                hasPrev ? String.format(Locale.ROOT, "Prev T+%.1f | Err %s", tPrevGpuEnd, nativeAlignShort) : "",
                tInput, tSimStart, tSimEnd, tSubmitStart, tSubmitEnd, tPresentStart, tPresentEnd);
        if (r.hasDriverStage()) {
            double drvDur = Math.max(0.0, tDriverEnd - tDriverStart);
            rows.add(GanttRow.bar("Drv     ", "§9", tDriverStart, tDriverEnd,
                    String.format(Locale.ROOT, "Driver: %.2fms (驱动派发)", drvDur),
                    String.format(Locale.ROOT, "%.2fms (Drv)", drvDur)));
        }
        if (r.hasOsQueueStage()) {
            double osqDur = Math.max(0.0, tOsqEnd - tOsqStart);
            rows.add(GanttRow.bar("OSQ     ", "§c", tOsqStart, tOsqEnd,
                    String.format(Locale.ROOT, "OSQueue: %.2fms (系统排队)", osqDur),
                    String.format(Locale.ROOT, "%.2fms (OSQ)", osqDur)));
        }
        double gpuDur = Math.max(0.0, tGpuEnd - tGpuStart);
        double pcNativeMs = r.pcLatencyNs() / 1e6;
        if (hasPrev) {
            // Windows WDDM 下 NVIDIA 的 gpuRenderStart 落在命令入硬件队列时刻，可能早于上一帧 gpuRenderEnd：
            // 用紧邻上一帧的同域结束时刻把 [tGpuStart, tGpuEnd] 拆成“GPU 硬件队列等待(▒)”+“实际执行(█)”，
            // 让原厂与软件模式下的纯 GPU 执行耗时口径完全对齐。
            double tGpuExecStart = (r.gpuExecStartNs(prevNativeGpuEndNs) - origin) / 1e6;
            double gpuQueueMs = r.gpuQueueWaitNs(prevNativeGpuEndNs) / 1e6;
            double gpuExecMs = r.gpuExecDurationNs(prevNativeGpuEndNs) / 1e6;
            String gpuFull = (gpuQueueMs >= 0.05)
                    ? String.format(Locale.ROOT, "GPU: %.2fms (执行) + %.2fms (排队) | PC: %.2fms",
                            gpuExecMs, gpuQueueMs, pcNativeMs)
                    : String.format(Locale.ROOT, "GPU: %.2fms (纯执行) | PC: %.2fms",
                            gpuExecMs, pcNativeMs);
            String gpuCompact = (gpuQueueMs >= 0.05)
                    ? String.format(Locale.ROOT, "%.1f+Q%.1f | PC %.1f", gpuExecMs, gpuQueueMs, pcNativeMs)
                    : String.format(Locale.ROOT, "%.1fms | PC %.1f", gpuExecMs, pcNativeMs);
            rows.add(GanttRow.bar2LeadShade("GPU     ", "§5", "§d",
                    tGpuStart, tGpuExecStart, tGpuEnd, gpuFull, gpuCompact));
        } else {
            rows.add(GanttRow.bar("GPU     ", "§d", tGpuStart, tGpuEnd,
                    String.format(Locale.ROOT, "GPU: %.2fms (含队列) | PC: %.2fms", gpuDur, pcNativeMs),
                    String.format(Locale.ROOT, "%.1f(含队) | PC %.1f", gpuDur, pcNativeMs)));
        }

        renderGanttRows(list, rows, lo, hi, maxWidthPx, widthMeasurer);
        return list;
    }

    public synchronized String getMetricsString() {
        if (hasFreshNativeTelemetry()) {
            String gpuField = nativeGpuSplitKnown
                    ? String.format(Locale.ROOT, "GPU: %.1fms(Q:%.1fms)", smoothNativeGpuExecMs, smoothNativeGpuQueueMs)
                    : String.format(Locale.ROOT, "GPU(Q+E): %.1fms", smoothNativeGpuMs);
            return String.format(
                    Locale.ROOT,
                    "[Reflex] PC: %.1fms | CPU: %.1fms | Drv: %.2fms | OSQ: %.2fms | %s | Sleep: %.1fms (%s)",
                    smoothNativePcMs,
                    smoothNativeCpuMs,
                    smoothNativeDriverMs,
                    smoothNativeOsQueueMs,
                    gpuField,
                    smoothNativeSleepMs,
                    formatPlainStatusBadge());
        }
        return String.format(
                Locale.ROOT,
                "[Reflex] PC: %.1fms | CPU: %.1fms | Oversleep: %.1fms | GPU: %.1fms | Sleep: %.1fms | AlignErr: %s (%s)",
                smoothPcMs,
                smoothGameMs,
                smoothOversleepMs,
                smoothRenderMs,
                smoothSleepMs,
                alignErrText("%+.2fms"),
                formatPlainStatusBadge());
    }
}
