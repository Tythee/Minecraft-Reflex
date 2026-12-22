import io.tythee.FrameDeadlinePolicy;
import io.tythee.GpuClockCalibrator;
import io.tythee.GpuTimeCollector;
import io.tythee.LatencyBreakdownTracker;
import io.tythee.NativeFrameTimingReport;
import io.tythee.NativeLatencyBridge;
import io.tythee.PresentWaitPolicy;
import io.tythee.ReflexMetrics;
import io.tythee.ReflexScheduler;
import io.tythee.SleepOvershootTracker;
import io.tythee.VBlankPacer;
import io.tythee.VulkanSoftwareBridge;
import io.tythee.config.ModConfig;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.ToIntFunction;

/**
 * 第 1 层无头单元测试:
 *   N1 NativeFrameTimingReport — Windows WDDM OSQueue 截取、驱动阶段合法性、帧起点回退
 *   N2 NativeLatencyBridge     — AUTO / SOFTWARE / Disabled / Faulted / DXGI 路由与回退
 *   N3 ReflexScheduler         — 非 tick 帧补齐 SIMULATION_START/END 标记、tick 帧不重复打标
 *   N4 ReflexMetrics & F3 布局 — 原厂/软件甘特图在 26.4 窄列约束下的像素宽度防遮挡与紧凑降级
 *
 * 纯无头运行（零 Vulkan/OpenGL/Minecraft 窗口依赖），供 Gradle `:26.4-fabric:nativeAndLayoutTest` 直接执行。
 */
public class NativeAndLayoutTest {
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        ModConfig savedConfig = ModConfig.INSTANCE;
        try {
            testNativeTimingReport();
            testNativeLatencyBridgeRouting();
            testSchedulerMarkerCompleteness();
            testF3LayoutWidthBounds();
            testSchedulerEstimatorsAndConfig();
            testFpsCapAndVrrPolicy();
            testPresentWaitPolicyStateMachine();
            testVulkanSemaphoreInterruptWakeup();
            testFrameWarpMathAndShaders();
        } finally {
            ModConfig.INSTANCE = savedConfig;
            NativeLatencyBridge.register(null);
            VulkanSoftwareBridge.register(null);
        }

        System.out.println();
        System.out.println(failures == 0
                ? "== 第 1 层单测全部通过 =="
                : ("== 第 1 层单测失败: " + failures + " 项 =="));
        if (failures != 0) {
            System.exit(1);
        }
    }

    // ==================== N1: NativeFrameTimingReport ====================
    private static void testNativeTimingReport() {
        System.out.println("== N1: NativeFrameTimingReport 阶段计算与 WDDM OSQueue 截取 ==");
        long base = 1_000_000_000_000L; // 1000s in ns

        // Windows WDDM NVIDIA 实测特征: osRenderQueueEndNs == gpuRenderEndNs
        NativeFrameTimingReport wddm = new NativeFrameTimingReport(
                42L,
                base,                       // inputSample: T+0.00ms
                base + 100_000L,            // simStart:    T+0.10ms
                base + 1_100_000L,          // simEnd:      T+1.10ms
                base + 1_200_000L,          // subStart:    T+1.20ms
                base + 2_700_000L,          // subEnd:      T+2.70ms
                base + 2_710_000L,          // presStart:   T+2.71ms
                base + 2_850_000L,          // presEnd:     T+2.85ms
                base + 2_650_000L,          // drvStart:    T+2.65ms
                base + 2_830_000L,          // drvEnd:      T+2.83ms (0.18ms)
                base + 2_660_000L,          // osqStart:    T+2.66ms
                base + 15_260_000L,         // osqEnd:      T+15.26ms (WDDM 与 gpuEnd 重合)
                base + 4_060_000L,          // gpuStart:    T+4.06ms (真正排队 1.40ms)
                base + 15_260_000L          // gpuEnd:      T+15.26ms (GPU 11.20ms, PC 15.26ms)
        );
        check("N1a WDDM PC(Native) = 15.26ms", wddm.pcLatencyNs() == 15_260_000L);
        check("N1b WDDM Driver = 0.18ms", wddm.hasDriverStage() && wddm.driverDurationNs() == 180_000L);
        check("N1c WDDM OSQueue 截取至 gpuStart (1.40ms 而非 12.60ms)",
                wddm.osQueueWaitEndNs() == base + 4_060_000L && wddm.osQueueDurationNs() == 1_400_000L);
        check("N1d WDDM GPU = 11.20ms", wddm.gpuDurationNs() == 11_200_000L);

        // 独立 OSQueue 终点（早于 gpuStart）时保留原值
        NativeFrameTimingReport discrete = new NativeFrameTimingReport(
                43L, base, base, base + 500_000L, base + 500_000L, base + 2_000_000L,
                base + 2_000_000L, base + 2_100_000L,
                base + 2_000_000L, base + 2_200_000L,
                base + 2_200_000L, base + 2_900_000L,
                base + 3_500_000L, base + 12_500_000L
        );
        check("N1e 独立 osqEnd < gpuStart 时保留 osqEnd (0.70ms)",
                discrete.osQueueWaitEndNs() == base + 2_900_000L && discrete.osQueueDurationNs() == 700_000L);

        // 倒置的 driverStart > driverEnd 判为无效阶段，不得产生负值
        NativeFrameTimingReport invertedDrv = new NativeFrameTimingReport(
                44L, 0L, base + 200_000L, base + 400_000L, base + 500_000L, base + 1_000_000L,
                base + 1_000_000L, base + 1_100_000L,
                base + 10_000_000L, base + 5_000_000L,
                base + 5_000_000L, base + 6_000_000L,
                base + 6_000_000L, base + 10_000_000L
        );
        check("N1f 倒置 Driver 阶段判为无效 (hasDriverStage=false, dur=0)",
                !invertedDrv.hasDriverStage() && invertedDrv.driverDurationNs() == 0L);
        check("N1g inputSample=0 时帧起点回退到 simStart",
                invertedDrv.frameOriginNs() == base + 200_000L);

        // GPU 首批在 osqStart 之前就已开工时 (gpuStart < osqStart, WDDM osqEnd == gpuEnd)，排队等待应为 0ms
        NativeFrameTimingReport overlapped = new NativeFrameTimingReport(
                45L, base, base, base + 500_000L, base + 500_000L, base + 4_800_000L,
                base + 4_800_000L, base + 5_000_000L,
                base + 2_600_000L, base + 4_800_000L,
                base + 4_800_000L, base + 13_600_000L,
                base + 4_000_000L, base + 13_600_000L
        );
        check("N1h gpuStart < osqStart 时 OSQueue 排队为 0ms（不被 WDDM osqEnd 污染）",
                overlapped.osQueueWaitEndNs() == base + 4_800_000L && overlapped.osQueueDurationNs() == 0L);

        // Windows WDDM GPU 硬件队列等待与纯执行拆分：
        // 上一帧在 base + 5_800_000L 完成，本帧在 base + 4_060_000L 入硬件队列，在 base + 15_260_000L 完成
        // => 硬件队列等待 1.74ms，纯执行 9.46ms，总跨度 11.20ms
        long prevEndOverlap = base + 5_800_000L;
        check("N1i GPU 硬件队列重叠拆分: Exec=9.46ms, Queue=1.74ms (Total=11.20ms)",
                wddm.gpuExecStartNs(prevEndOverlap) == prevEndOverlap
                        && wddm.gpuQueueWaitNs(prevEndOverlap) == 1_740_000L
                        && wddm.gpuExecDurationNs(prevEndOverlap) == 9_460_000L);
        // 上一帧早于本帧 gpuStart 完成时，无硬件队列等待
        long prevEndIdle = base + 3_500_000L;
        check("N1j 上一帧早于 gpuStart 完成时 Queue=0ms 且 Exec=Total=11.20ms",
                wddm.gpuExecStartNs(prevEndIdle) == base + 4_060_000L
                        && wddm.gpuQueueWaitNs(prevEndIdle) == 0L
                        && wddm.gpuExecDurationNs(prevEndIdle) == 11_200_000L);
    }

    // ==================== N2: NativeLatencyBridge 路由 ====================
    private static void testNativeLatencyBridgeRouting() {
        System.out.println("\n== N2: NativeLatencyBridge 模式切换与熔断回退 ==");
        ModConfig cfg = new ModConfig();
        ModConfig.INSTANCE = cfg;

        MockNativeHooks hooks = new MockNativeHooks();
        NativeLatencyBridge.register(hooks);

        // AUTO + Enabled + Ready
        cfg.setReflexEnabled(true);
        cfg.setLatencyBackendMode(ModConfig.LatencyBackendMode.AUTO);
        hooks.ready = true;
        check("N2a AUTO+Enabled+Ready => 原厂调度激活", NativeLatencyBridge.isNativeSchedulingActive());
        check("N2b sleep() 委派至原厂并返回实际休眠时长", NativeLatencyBridge.sleep(10L) == 4_200_000L && hooks.lastSleepFrameId == 10L);
        check("N2c 标题标签透传 NV Reflex", "NV Reflex".equals(NativeLatencyBridge.getActiveBackendLabel()));

        // SOFTWARE 强制回退
        cfg.setLatencyBackendMode(ModConfig.LatencyBackendMode.SOFTWARE);
        check("N2d SOFTWARE 模式 => 原厂调度关闭且 sleep 返回 -1",
                !NativeLatencyBridge.isNativeSchedulingActive()
                        && NativeLatencyBridge.sleep(11L) == -1L
                        && NativeLatencyBridge.getActiveBackendLabel() == null);

        // 切回 AUTO 但 Reflex 总开关关闭
        cfg.setLatencyBackendMode(ModConfig.LatencyBackendMode.AUTO);
        cfg.setReflexEnabled(false);
        check("N2e Reflex 关闭 => 原厂调度关闭且 sleep 返回 -1",
                !NativeLatencyBridge.isNativeSchedulingActive() && NativeLatencyBridge.sleep(12L) == -1L);

        // 开启 Reflex 但原生后端不可用（熔断或 DXGI Present）
        cfg.setReflexEnabled(true);
        hooks.ready = false;
        hooks.notice = "§6[Reflex Native] §eDXGI Present 已开启，原厂 Reflex 已回退软件";
        hooks.events.clear();
        NativeLatencyBridge.markInputSample(13L);
        check("N2f 后端未就绪时自动回退软件、不发 marker 且保留 F3 提示",
                !NativeLatencyBridge.isNativeSchedulingActive()
                        && NativeLatencyBridge.sleep(13L) == -1L
                        && hooks.events.isEmpty()
                        && hooks.notice.equals(NativeLatencyBridge.getStatusNoticeForF3()));

        // 注销恢复纯软件态
        NativeLatencyBridge.unregister(hooks);
        check("N2g unregister 后恢复纯软件态",
                !NativeLatencyBridge.hasRegisteredBackend()
                        && "backend:software".equals(NativeLatencyBridge.getInternalsTag()));
    }

    // ==================== N3: ReflexScheduler 标记序列完整性 ====================
    private static void testSchedulerMarkerCompleteness() throws Exception {
        System.out.println("\n== N3: ReflexScheduler 7 阶段标记完整性（含非 tick 帧补齐） ==");
        ModConfig cfg = new ModConfig();
        cfg.setReflexEnabled(true);
        cfg.setLatencyBackendMode(ModConfig.LatencyBackendMode.AUTO);
        ModConfig.INSTANCE = cfg;

        MockNativeHooks hooks = new MockNativeHooks();
        hooks.ready = true;
        NativeLatencyBridge.register(hooks);

        ReflexScheduler scheduler = new ReflexScheduler();
        Field fCurrentCollector = ReflexScheduler.class.getDeclaredField("currentCollector");
        fCurrentCollector.setAccessible(true);

        // 用例 A: 非 tick 帧（高帧率下不触发 Minecraft#tick），beforeRenderSubmit 必须自动补齐 SIM_START/END
        hooks.events.clear();
        long t0 = System.nanoTime();
        scheduler.startFrame(t0, 0L);
        GpuTimeCollector colA = (GpuTimeCollector) fCurrentCollector.get(scheduler);
        // 避免无头环境触碰 RenderSystem.tryGetDevice()
        colA.startQueryInserted = true;
        colA.endQueryInserted = true;
        scheduler.afterInputPoll(t0 + 50_000L);
        scheduler.beforeRenderSubmit();
        scheduler.beforeCommandSubmit();
        scheduler.onCommandSubmitted();
        scheduler.afterCommandSubmitFallback();
        scheduler.beforePresent();
        scheduler.endFrame(t0 + 2_000_000L);

        List<String> expectedNonTick = Arrays.asList(
                "INPUT:1", "SIM_START:1", "SIM_END:1", "SUB_START:1", "SUB_END:1", "PRES_START:1", "PRES_END:1");
        check("N3a 非 tick 帧自动补齐完整 7 阶段标记: " + hooks.events,
                expectedNonTick.equals(hooks.events));
        check("N3b 非 tick 帧软件侧 simulationStartTime 仍为 0（不扭曲软件时间轴）",
                colA.simulationStartTime == 0L);

        // 用例 B: 正常 tick 帧（调用了 beforeSimulation/afterSimulation），不得重复打 SIM 标记
        hooks.events.clear();
        scheduler.startFrame(t0 + 10_000_000L, 0L);
        GpuTimeCollector colB = (GpuTimeCollector) fCurrentCollector.get(scheduler);
        colB.startQueryInserted = true;
        colB.endQueryInserted = true;
        scheduler.afterInputPoll(t0 + 10_050_000L);
        scheduler.beforeSimulation();
        scheduler.afterSimulation();
        scheduler.beforeRenderSubmit();
        scheduler.beforeCommandSubmit();
        scheduler.onCommandSubmitted();
        scheduler.afterCommandSubmitFallback();
        scheduler.beforePresent();
        scheduler.endFrame(t0 + 12_000_000L);

        List<String> expectedTick = Arrays.asList(
                "INPUT:2", "SIM_START:2", "SIM_END:2", "SUB_START:2", "SUB_END:2", "PRES_START:2", "PRES_END:2");
        check("N3c tick 帧严格按序发 7 阶段标记且无重复: " + hooks.events,
                expectedTick.equals(hooks.events));

        NativeLatencyBridge.unregister(hooks);
    }

    // ==================== N4: ReflexMetrics F3 宽度自适应防遮挡 ====================
    private static void testF3LayoutWidthBounds() {
        System.out.println("\n== N4: ReflexMetrics F3 26.4 窄列像素宽度自适应防遮挡 ==");
        ModConfig cfg = new ModConfig();
        cfg.setReflexEnabled(true);
        cfg.setTimelineDiagram(true);
        cfg.setEnableDiagnosticLogging(false);
        cfg.setLatencyBackendMode(ModConfig.LatencyBackendMode.AUTO);
        ModConfig.INSTANCE = cfg;

        MockNativeHooks hooks = new MockNativeHooks();
        hooks.ready = true;
        NativeLatencyBridge.register(hooks);

        ReflexMetrics metrics = ReflexMetrics.getInstance();
        long base = 2_000_000_000_000L;
        NativeFrameTimingReport r1 = new NativeFrameTimingReport(
                100L, base, base + 100_000L, base + 1_100_000L,
                base + 1_200_000L, base + 2_600_000L,
                base + 2_610_000L, base + 2_760_000L,
                base + 2_550_000L, base + 2_750_000L,
                base + 2_560_000L, base + 15_560_000L,
                base + 3_960_000L, base + 15_560_000L
        );
        NativeFrameTimingReport r2 = new NativeFrameTimingReport(
                101L, base + 12_000_000L, base + 12_100_000L, base + 13_100_000L,
                base + 13_200_000L, base + 14_600_000L,
                base + 14_610_000L, base + 14_760_000L,
                base + 14_550_000L, base + 14_750_000L,
                base + 14_560_000L, base + 27_560_000L,
                base + 15_960_000L, base + 27_560_000L
        );
        metrics.recordNativeTimingReport(r1, 8_100_000L);
        metrics.recordNativeTimingReport(r2, 8_200_000L);

        ToIntFunction<String> mcFont = NativeAndLayoutTest::approxMcFontWidth;

        // 1) 不限宽默认 56 格模式应包含 Drv / OSQ 且 OSQ 为真实排队 1.40ms，且无硬件排队时 GPU 标明纯执行
        List<String> fullLines = metrics.getMetricsLines();
        boolean hasDrv = false, hasOsqCorrect = false, hasGpuPure = false;
        for (String line : fullLines) {
            if (line.contains("Drv") && line.contains("0.20ms")) hasDrv = true;
            if (line.contains("OSQ") && line.contains("1.40ms")) hasOsqCorrect = true;
            if (line.contains("GPU     ") && line.contains("11.60ms (纯执行)")) hasGpuPure = true;
        }
        check("N4a 原厂 F3 甘特图包含 Drv(0.20ms)、截取后 OSQ(1.40ms) 与 GPU 纯执行口径",
                hasDrv && hasOsqCorrect && hasGpuPure);

        // 1b) 模拟 WDDM 硬件队列排队：r3 的 gpuStart 比 r2 的 gpuEnd 早 1.80ms
        // r2.gpuRenderEndNs = base + 27_560_000L
        // r3.origin = base + 22_000_000L, gpuStart = base + 25_760_000L, gpuEnd = base + 40_560_000L
        // => GPU 排队 1.80ms + 纯执行 13.00ms = 14.80ms
        NativeFrameTimingReport r3 = new NativeFrameTimingReport(
                102L, base + 22_000_000L, base + 22_100_000L, base + 23_100_000L,
                base + 23_200_000L, base + 25_600_000L,
                base + 25_610_000L, base + 25_750_000L,
                base + 25_550_000L, base + 25_750_000L,
                base + 25_560_000L, base + 40_560_000L,
                base + 25_760_000L, base + 40_560_000L,
                base + 27_560_000L
        );
        metrics.recordNativeTimingReport(r3, 8_100_000L);
        // N4d1: 250ms 节流窗口内，同宽重复请求应复用上一快照，避免百赫兹频闪
        List<String> throttledLines = metrics.getMetricsLines();
        check("N4d1 F3 250ms 节流窗口内复用快照（防百赫兹闪烁）", throttledLines == fullLines);

        // 显式清空缓存后立即反映 r3 的硬件队列拆分
        metrics.invalidateDisplayCache();
        List<String> overlapLines = metrics.getMetricsLines();
        boolean hasGpuSplit = false, hasShade = false;
        for (String line : overlapLines) {
            if (line.contains("GPU     ")) {
                if (line.contains("13.00ms (执行) + 1.80ms (排队)")) hasGpuSplit = true;
                if (line.contains("▒") && line.contains("█")) hasShade = true;
            }
        }
        String singleSummary = metrics.getMetricsString();
        check("N4a2 原厂 GPU 行在存在硬件队列排队时明确拆分执行(13.00ms)+排队(1.80ms)并用半块区分",
                hasGpuSplit && hasShade && singleSummary.contains("(Q:"));

        // 2) 26.4 常见窄左栏像素约束 (2560x1440 GUI Scale 4 逻辑宽 640 -> 左栏可用 ~342px; 极端窄窗 260px)
        // 宽度收窄超出缓存行宽时即使在 250ms 窗口内也必须立刻重算防遮挡
        int[] budgets = {360, 320, 280, 260};
        for (int budget : budgets) {
            List<String> lines = metrics.getMetricsLines(budget, mcFont);
            int maxPx = 0;
            String widest = "";
            for (String l : lines) {
                int w = mcFont.applyAsInt(l);
                if (w > maxPx) {
                    maxPx = w;
                    widest = l;
                }
            }
            System.out.printf(Locale.ROOT, "  [Native budget=%dpx] maxPx=%dpx lines=%d widest=\"%s\"%n",
                    budget, maxPx, lines.size(), stripColor(widest));
            check(String.format(Locale.ROOT, "N4b 原厂模式预算 %dpx 内零越界 (实测 %dpx)", budget, maxPx),
                    maxPx <= budget);
        }

        // 3) 切回 SOFTWARE 模式，验证软件甘特图同样严格遵守像素宽度预算
        cfg.setLatencyBackendMode(ModConfig.LatencyBackendMode.SOFTWARE);
        GpuTimeCollector col = new GpuTimeCollector();
        col.sleepReturnTime = base;
        col.inputSampleTime = base + 50_000L;
        col.simulationStartTime = base + 100_000L;
        col.simulationEndTime = base + 1_100_000L;
        col.renderSubmitStartTime = base + 1_200_000L;
        col.renderSubmitEndTime = base + 3_000_000L;
        col.presentStartTime = base + 3_050_000L;
        col.presentEndTime = base + 3_200_000L;
        col.startTimeSystem = base + 3_100_000L;
        col.endTimeSystem = base + 17_000_000L;
        metrics.recordFrame(col, 3_000_000L, 100_000L, 13_900_000L, 10_000_000L, -200_000L, false);

        for (int budget : budgets) {
            List<String> lines = metrics.getMetricsLines(budget, mcFont);
            int maxPx = 0;
            for (String l : lines) {
                maxPx = Math.max(maxPx, mcFont.applyAsInt(l));
            }
            boolean noDriverRow = true;
            for (String l : lines) {
                if (l.contains("Drv     ")) noDriverRow = false;
            }
            System.out.printf(Locale.ROOT, "  [Software budget=%dpx] maxPx=%dpx lines=%d%n", budget, maxPx, lines.size());
            check(String.format(Locale.ROOT, "N4c 软件模式预算 %dpx 内零越界且不误显原厂 Drv 行 (实测 %dpx)", budget, maxPx),
                    maxPx <= budget && noDriverRow);
        }

        NativeLatencyBridge.unregister(hooks);
    }

    // ==================== N5: 软件调度器冷启动/离群/过冲单位与无上限偏置 ====================
    private static void testSchedulerEstimatorsAndConfig() throws Exception {
        System.out.println("\n== N5: ReflexScheduler 冷启动 / CPU 抗毛刺 / park 过冲单位 / 无范围限制偏置 ==");
        ReflexScheduler s = new ReflexScheduler();

        // N5a: 首帧冷启动不得出现 0.333x 低估
        s.updateGpuTime(12_000_000L);
        Long firstGpu = s.getEstimateGpuTime();
        check("N5a estGpu 首帧冷启动精确命中真值 12.00ms (实得 " + (firstGpu != null ? firstGpu / 1e6 : -1) + "ms)",
                firstGpu != null && firstGpu == 12_000_000L);

        // N5b: estSim / estSub 单帧 50ms GC 毛刺抗离群
        Field fSim = ReflexScheduler.class.getDeclaredField("estimateSimTime");
        Field fSub = ReflexScheduler.class.getDeclaredField("estimateSubmissionTime");
        fSim.setAccessible(true);
        fSub.setAccessible(true);
        for (int i = 0; i < 10; i++) {
            s.updateSimTime(1_000_000L);
            s.updateSubmissionTime(3_000_000L);
        }
        s.updateSimTime(50_000_000L);
        s.updateSubmissionTime(60_000_000L);
        long simAfterSpike = (Long) fSim.get(s);
        long subAfterSpike = (Long) fSub.get(s);
        check(String.format(Locale.ROOT, "N5b 单帧 50-60ms 毛刺后 estSim(%.2fms)/estSub(%.2fms) 偏离 <= 25%%",
                simAfterSpike / 1e6, subAfterSpike / 1e6),
                simAfterSpike <= 1_250_000L && subAfterSpike <= 3_750_000L);

        // N5c: 统一 SleepOvershootTracker（1.5ms 实睡 @ 1ms 预算 -> +0.5ms 过冲 + 0.2ms 基础裕量 = 0.70ms，
        //      不再硬绑 1ms 固定底噪；高精度定时器可收敛至 0.30ms，粗 15.6ms Windows 定时器可自然抬升，极端抢占钳制 <= 16.2ms）
        Method mRecordPark = ReflexScheduler.class.getDeclaredMethod("recordParkElapsedNs", long.class);
        Method mSpinThreshold = ReflexScheduler.class.getDeclaredMethod("getSpinThresholdNs");
        mRecordPark.setAccessible(true);
        mSpinThreshold.setAccessible(true);
        mRecordPark.invoke(s, 1_500_000L);
        long threshold1 = (Long) mSpinThreshold.invoke(s);
        check("N5c park 实睡 1.5ms (+0.5ms 过冲) => 自旋阈值 0.70ms (实得 " + (threshold1 / 1e6) + "ms)",
                threshold1 == SleepOvershootTracker.DEFAULT_BASE_SAFETY_NS + 500_000L);
        for (int i = 0; i < 40; i++) {
            mRecordPark.invoke(s, 200_000_000L);
        }
        long thresholdCapped = (Long) mSpinThreshold.invoke(s);
        check("N5d 连续 200ms OS 抢占被钳制在 [15.8ms, 16.2ms] 以内 (实得 " + (thresholdCapped / 1e6) + "ms)",
                thresholdCapped >= 15_800_000L
                        && thresholdCapped <= SleepOvershootTracker.DEFAULT_BASE_SAFETY_NS
                        + SleepOvershootTracker.DEFAULT_MAX_OVERSHOOT_SAMPLE_NS);

        // N5g: SleepOvershootTracker 跨环境验证（高精度 Linux/Win 0.1ms 过冲 vs 粗粒度 15.6ms Windows 定时器 + 提前唤醒免疫）
        SleepOvershootTracker trk = new SleepOvershootTracker();
        for (int i = 0; i < 30; i++) {
            trk.recordElapsedNs(1_100_000L, 1_000_000L); // 100us 过冲
        }
        long fineThreshold = trk.getSpinThresholdNs();
        trk.recordElapsedNs(200_000L, 1_000_000L); // 提前 unpark，应忽略
        boolean earlyIgnored = (trk.getSpinThresholdNs() == fineThreshold);
        for (int i = 0; i < 20; i++) {
            trk.recordElapsedNs(16_600_000L, 1_000_000L); // 15.6ms 粗定时器过冲
        }
        long coarseThreshold = trk.getSpinThresholdNs();
        check(String.format(Locale.ROOT,
                        "N5g 统一 SleepOvershootTracker: 高精度=%.2fms 提前唤醒免疫=%s 15.6ms粗定时器=%.2fms",
                        fineThreshold / 1e6, earlyIgnored, coarseThreshold / 1e6),
                fineThreshold == 300_000L && earlyIgnored
                        && coarseThreshold >= 15_600_000L && coarseThreshold <= 16_200_000L);

        // N5h: GpuClockCalibrator 最小括号宽度择优 + 抢占污染门控 + 物理因果律（放行 4s 长帧、拦截 -gpuNow 原版 Bug）
        long[] tBef = {1_000_000_000L, 1_005_000_000L, 1_006_000_000L, 1_007_000_000L};
        long[] tAft = {1_002_500_000L, 1_005_012_000L, 1_006_006_000L, 1_007_020_000L}; // idx=2 最窄 6us
        long[] gClk = {  500_000_000L,   505_006_000L,   506_003_000L,   507_010_000L};
        long[] outCal = new long[2];
        boolean selOk = GpuClockCalibrator.selectTightestBracket(tBef, tAft, gClk, 4, outCal)
                && outCal[1] == 6_000L
                && outCal[0] == 500_000_000L;
        boolean gateOk = GpuClockCalibrator.shouldAcceptRefresh(false, 0L, 5_000_000L) // 冷启动接受
                && GpuClockCalibrator.shouldAcceptRefresh(true, 10_000L, 400_000L)     // <= 0.5ms 接受
                && !GpuClockCalibrator.shouldAcceptRefresh(true, 10_000L, 2_000_000L)  // 被抢占 2ms 拒绝
                && GpuClockCalibrator.shouldAcceptRefresh(true, 600_000L, 1_000_000L); // <= 2*prev 接受
        long nowC = 200_000_000_000L;
        long trueOff = 150_000_000_000L;
        long gpu4sAgo = (nowC - 4_000_000_000L) - trueOff;
        boolean causalOk = GpuClockCalibrator.isConvertedTimestampPlausible(trueOff, gpu4sAgo, nowC - 4_200_000_000L, nowC)
                && !GpuClockCalibrator.isConvertedTimestampPlausible(-gpu4sAgo, gpu4sAgo, nowC - 20_000_000L, nowC) // 拦截 offset=-gpuNow
                && !GpuClockCalibrator.isConvertedTimestampPlausible(trueOff + 500_000_000L, nowC - trueOff, nowC - 20_000_000L, nowC); // 拦截未来
        check(String.format(Locale.ROOT,
                        "N5h GpuClockCalibrator(最小括号=%s 抢占门控=%s 因果校验=%s)",
                        selOk, gateOk, causalOk),
                selOk && gateOk && causalOk);

        // N5e: ModConfig 手动休眠偏置允许超出 ±5ms 范围
        ModConfig cfg = new ModConfig();
        cfg.setManualSleepOffsetMs(-12.5);
        boolean negOk = cfg.getManualSleepOffsetMs() == -12.5 && cfg.getManualSleepOffsetNs() == -12_500_000L;
        cfg.setManualSleepOffsetMs(15.0);
        boolean posOk = cfg.getManualSleepOffsetMs() == 15.0 && cfg.getManualSleepOffsetNs() == 15_000_000L;
        check("N5e ModConfig 支持超出 ±5ms 的手动休眠偏置 (-12.5ms / +15.0ms)", negOk && posOk);

        // N5f: GPU 时间戳健全性采用物理壁钟上限与动态锚点上限 —— 放行合法 400ms 重度光影帧，拒绝违背壁钟的伪造大跨度与损坏偏移
        Method mMaxSpan = ReflexScheduler.class.getDeclaredMethod("computeMaxPlausibleGpuSpanNs", long.class, long.class);
        Method mMaxAhead = ReflexScheduler.class.getDeclaredMethod("computeMaxPlausibleAnchorAheadNs", long.class, int.class);
        mMaxSpan.setAccessible(true);
        mMaxAhead.setAccessible(true);
        long tWallBase = 50_000_000_000L;
        long spanLimitSlow = (Long) mMaxSpan.invoke(null, tWallBase, tWallBase + 420_000_000L);
        long spanLimitFast = (Long) mMaxSpan.invoke(null, tWallBase, tWallBase + 20_000_000L);
        long aheadLimitSlow = (Long) mMaxAhead.invoke(null, 400_000_000L, 1);
        long aheadLimitFast = (Long) mMaxAhead.invoke(null, 10_000_000L, 1);
        boolean slowSpanAccepted = 400_000_000L <= spanLimitSlow;
        boolean corruptSpanRejected = 150_000_000L > spanLimitFast;
        boolean slowAheadAccepted = 420_000_000L <= aheadLimitSlow;
        boolean corruptAheadRejected = 3_000_000_000L > aheadLimitSlow && 300_000_000L > aheadLimitFast;
        check(String.format(Locale.ROOT,
                        "N5f GPU 时间戳物理壁钟健全性 (420ms壁钟上限=%.0fms, 20ms壁钟上限=%.0fms, 400ms帧锚点上限=%.0fms)",
                        spanLimitSlow / 1e6, spanLimitFast / 1e6, aheadLimitSlow / 1e6),
                slowSpanAccepted && corruptSpanRejected && slowAheadAccepted && corruptAheadRejected);
    }

    // ==================== N6: 帧首精准锁帧 / VRR 安全上限 / 去重原版锁帧 ====================
    private static void testFpsCapAndVrrPolicy() throws Exception {
        System.out.println("\n== N6: 帧首精准锁帧 / VRR 安全上限 / 双重锁帧去重 ==");

        // N6a: VRR 经验公式 1 / (1/R + 1/3600)
        double vrr60 = ReflexScheduler.computeVrrSafeFps(60.0);
        double vrr144 = ReflexScheduler.computeVrrSafeFps(144.0);
        double vrr240 = ReflexScheduler.computeVrrSafeFps(240.0);
        double vrr360 = ReflexScheduler.computeVrrSafeFps(360.0);
        check(String.format(Locale.ROOT, "N6a VRR 公式精度: 60->%.2f 144->%.2f 240->%.2f 360->%.2f",
                        vrr60, vrr144, vrr240, vrr360),
                Math.abs(vrr60 - 59.016) < 0.05
                        && Math.abs(vrr144 - 138.462) < 0.05
                        && Math.abs(vrr240 - 225.0) < 0.05
                        && Math.abs(vrr360 - 327.273) < 0.05);

        // N6b: 优先级组合（自定义 1 FPS 上限 / 原版上限 / VRR 自动上限 / 窗口最小化）
        double c1 = ReflexScheduler.resolveEffectiveFpsLimit(260, 144.0, false, 0, true);
        double c2 = ReflexScheduler.resolveEffectiveFpsLimit(120, 144.0, false, 0, true);
        double c3 = ReflexScheduler.resolveEffectiveFpsLimit(260, 144.0, false, 138, false);
        double c4 = ReflexScheduler.resolveEffectiveFpsLimit(10, 144.0, true, 138, true);
        double c5 = ReflexScheduler.resolveEffectiveFpsLimit(260, 144.0, false, 0, false);
        check("N6b 上限解析优先级: VRR=138.46, min(120,VRR)=120, custom=138, iconified=10, unlimited=0",
                Math.abs(c1 - vrr144) < 0.01
                        && Math.abs(c2 - 120.0) < 0.01
                        && Math.abs(c3 - 138.0) < 0.01
                        && Math.abs(c4 - 10.0) < 0.01
                        && c5 == 0.0);

        // N6c: 原厂驱动已接管 FPS 上限时，shouldSkipVanillaFpsLimiter=true（消除双重锁帧）
        ModConfig cfg = new ModConfig();
        cfg.setReflexEnabled(true);
        cfg.setLatencyBackendMode(ModConfig.LatencyBackendMode.AUTO);
        cfg.setSyncNativeFpsLimit(true);
        ModConfig.INSTANCE = cfg;

        MockNativeHooks nativeHooks = new MockNativeHooks();
        nativeHooks.nativeFpsCapActive = true;
        NativeLatencyBridge.register(nativeHooks);

        ReflexScheduler s = new ReflexScheduler();
        s.updateFrameEnvironment(120, 144.0, false);
        s.sleep();
        check("N6c 原厂驱动接管限帧时跳过原版帧尾 limitDisplayFPS",
                s.shouldSkipVanillaFpsLimiter() && s.getActiveSoftwareFpsCap() == 0.0);

        nativeHooks.nativeFpsCapActive = false;
        s.sleep();
        check("N6d 原厂未接管限帧（无上限或关闭同步）时不跳过原版 limitDisplayFPS",
                !s.shouldSkipVanillaFpsLimiter());

        // N6e: 软件模式帧首精准锁帧激活时跳过原版帧尾限帧，且关闭开关时交还原版
        cfg.setLatencyBackendMode(ModConfig.LatencyBackendMode.SOFTWARE);
        cfg.setFrameStartFpsCap(true);
        cfg.setCustomFpsLimit(138);
        s.updateFrameEnvironment(260, 144.0, false);
        s.sleep();
        check("N6e 软件模式启用自定义 138 FPS 锁帧时跳过原版并暴露 @138 标签",
                s.shouldSkipVanillaFpsLimiter() && Math.abs(s.getActiveSoftwareFpsCap() - 138.0) < 0.01);

        cfg.setFrameStartFpsCap(false);
        s.sleep();
        check("N6f 关闭软件帧首锁帧后恢复原版帧尾 limitDisplayFPS",
                !s.shouldSkipVanillaFpsLimiter() && s.getActiveSoftwareFpsCap() == 0.0);

        // N6g: 精确帧率上限允许 1~9 FPS，最小化时不抬高自定义极低上限，且 1~3 FPS 睡眠预算不被 250ms 截断
        cfg.setCustomFpsLimit(1);
        int low1 = cfg.getCustomFpsLimit();
        cfg.setCustomFpsLimit(5);
        int low5 = cfg.getCustomFpsLimit();
        cfg.setCustomFpsLimit(9);
        int low9 = cfg.getCustomFpsLimit();
        cfg.setCustomFpsLimit(-3);
        int neg0 = cfg.getCustomFpsLimit();
        double iconLow = ReflexScheduler.resolveEffectiveFpsLimit(10, 144.0, true, 3, false);
        check("N6g ModConfig 精确上限支持 1~9 FPS 且最小化不抬高自定义极低上限",
                low1 == 1 && low5 == 5 && low9 == 9 && neg0 == 0 && Math.abs(iconLow - 3.0) < 0.01);

        cfg.setFrameStartFpsCap(true);
        cfg.setCustomFpsLimit(3); // 333.3ms 周期 (> 250ms MAX_SLEEP_PER_FRAME_NS)
        ReflexScheduler sLow = new ReflexScheduler();
        sLow.updateFrameEnvironment(260, 144.0, false);
        sLow.sleep(); // 初始化 lastFrameCapIntervalNs
        Field fNextTarget = ReflexScheduler.class.getDeclaredField("nextFrameCapTargetNs");
        Field fDbgReason = ReflexScheduler.class.getDeclaredField("dbgSleepReason");
        fNextTarget.setAccessible(true);
        fDbgReason.setAccessible(true);
        fNextTarget.setLong(sLow, System.nanoTime() + 280_000_000L);
        long t0 = System.nanoTime();
        sLow.sleep();
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        String lowReason = (String) fDbgReason.get(sLow);
        check(String.format(Locale.ROOT, "N6h 3 FPS 自定义锁帧等待 280ms 不被 250ms 上限误截断 (实睡=%dms reason=%s)",
                        elapsedMs, lowReason),
                elapsedMs >= 270L && "fps-cap".equals(lowReason));

        NativeLatencyBridge.unregister(nativeHooks);
    }

    // ==================== N7: PresentWaitPolicy 并行深度 2 保护 & VBlankPacer 单侧正向波动对齐 ====================
    private static void testPresentWaitPolicyStateMachine() {
        System.out.println("\n== N7: PresentWaitPolicy 并行深度 2 保护 / VBlankPacer 单侧正向波动安全垫 ==");
        PresentWaitPolicy p = new PresentWaitPolicy();

        // N7a: 超时保护范围钳制 [50ms, 150ms]
        check("N7a 超时上限钳制: 240Hz->50ms, 60Hz->50ms, 30Hz->66.7ms, 10Hz->150ms, 未知->100ms",
                PresentWaitPolicy.computeTimeoutNs(240.0) == 50_000_000L
                        && PresentWaitPolicy.computeTimeoutNs(60.0) == 50_000_000L
                        && Math.abs(PresentWaitPolicy.computeTimeoutNs(30.0) - 66_666_666L) <= 2L
                        && PresentWaitPolicy.computeTimeoutNs(10.0) == 150_000_000L
                        && PresentWaitPolicy.computeTimeoutNs(0.0) == 100_000_000L);

        // N7b: 并行深度上限（绝不串行等 N-1；ceil2 等 N-2，ceil3 等 N-3）
        check("N7b 并行队列上限: ceil2(pid=10)->9, ceil3(pid=10)->8, pid不足返回0",
                p.selectTargetPresentId(1L, 2) == 0L
                        && p.selectTargetPresentId(10L, 2) == 9L
                        && p.selectTargetPresentId(2L, 3) == 0L
                        && p.selectTargetPresentId(10L, 3) == 8L);

        // N7c: OUT_OF_DATE 不触发熔断；连续 4 次 TIMEOUT 触发会话级熔断且返回 0 放弃等待
        p.recordWaitResult(PresentWaitPolicy.WaitOutcome.TIMEOUT, null);
        p.recordWaitResult(PresentWaitPolicy.WaitOutcome.OUT_OF_DATE, null);
        boolean okAfterOod = !p.isCircuitBroken();
        for (int i = 0; i < PresentWaitPolicy.MAX_CONSECUTIVE_TIMEOUTS; i++) {
            p.recordWaitResult(PresentWaitPolicy.WaitOutcome.TIMEOUT, null);
        }
        long targetAfterBreak = p.selectTargetPresentId(200L);
        check("N7c OUT_OF_DATE 不误熔断，连续 4 次 TIMEOUT 触发会话级熔断并返回 0",
                okAfterOod && p.isCircuitBroken() && targetAfterBreak == 0L);

        // N7d: VBlankPacer 单侧正向波动 —— 稳定提交间隙不产生假波动，早完成严格记 0，晚完成正向波动推高安全垫，且 P95 过滤孤立大毛刺
        VBlankPacer vb = new VBlankPacer();
        long period240 = 4_166_667L;
        long anchor = 10_000_000_000L;
        vb.selectTargetVBlank(anchor, 1_000_000L, 1_000_000L, anchor, period240);
        // 先喂稳定提交间隙 0.30ms 且全部早完成（pureCpu=0.6ms + gpu=0.6ms < 2.0ms）：正向波动必须严格为 0
        for (int i = 0; i < 30; i++) {
            vb.recordCompletedFrame(600_000L, 600_000L, 300_000L, 0L, 0L, 1_000_000L, 1_000_000L);
        }
        boolean earlyZero = (vb.getSmoothedPosJitterNs() == 0L && vb.getEstSubmitGapNs() == 300_000L);

        // 注入 2 帧孤立 5ms 毛刺（64 帧滑窗内占比 < 5%），P95 应直接过滤，不得把安全垫拉爆
        for (int i = 0; i < 34; i++) {
            vb.recordCompletedFrame(1_000_000L, 1_000_000L, 300_000L, 0L, 0L, 1_000_000L, 1_000_000L);
        }
        vb.recordCompletedFrame(6_000_000L, 1_000_000L, 300_000L, 0L, 0L, 1_000_000L, 1_000_000L);
        vb.recordCompletedFrame(6_000_000L, 1_000_000L, 300_000L, 0L, 0L, 1_000_000L, 1_000_000L);
        boolean spikeFiltered = (vb.getSmoothedPosJitterNs() == 0L);

        // 注入持续 20Hz Tick 风格正向波动（每 12 帧有 1 帧 CPU +0.60ms -> 64 帧中约 5 帧 > P95 下标 60）
        for (int i = 0; i < 64; i++) {
            long cpu = (i % 12 == 0) ? 1_600_000L : 800_000L;
            vb.recordCompletedFrame(cpu, 1_000_000L, 300_000L, 0L, 0L, 1_000_000L, 1_000_000L);
        }
        long posJitter = vb.getSmoothedPosJitterNs();
        check(String.format(Locale.ROOT,
                        "N7d 单侧正向波动: 间隙收敛+早完成=0(%s), 孤立毛刺过滤(%s), 周期性+0.60ms正向抖动抬升安全垫(%.2fms)",
                        earlyZero, spikeFiltered, posJitter / 1e6),
                earlyZero && spikeFiltered && posJitter >= 400_000L && posJitter <= 650_000L);

        // N7e: 并行 CPU/GPU 调度验证 —— 即使 estLead(2.5ms) + estGpu(2.5ms) = 5.0ms > T_240(4.17ms)，
        // 只要 max(lead, gpu) < 0.90*T，仍判定可跑满刷新率并逐帧锁住 VBlank 网格步进 +1*T
        VBlankPacer vbPar = new VBlankPacer();
        boolean canParallel = VBlankPacer.canSustainRefreshRate(2_500_000L, 2_500_000L, period240);
        boolean gpuBoundRejected = !VBlankPacer.canSustainRefreshRate(1_000_000L, 5_000_000L, period240);
        long t0 = anchor + 100_000L;
        long v1 = vbPar.selectTargetVBlank(t0, 2_500_000L, 2_500_000L, anchor, period240);
        vbPar.commitFrameWake(v1, period240);
        long v2 = vbPar.selectTargetVBlank(t0 + period240, 2_500_000L, 2_500_000L, anchor, period240);
        long wait2 = vbPar.computeRemainingWaitNs(t0 + period240, v2, 2_500_000L, 2_500_000L, period240);
        check(String.format(Locale.ROOT,
                        "N7e 并行 VBlank 网格步进: parallelOk=%s gpuBoundReject=%s v2-v1=%.2fms wait=%.2fms",
                        canParallel, gpuBoundRejected, (v2 - v1) / 1e6, wait2 / 1e6),
                canParallel && gpuBoundRejected && Math.abs((v2 - v1) - period240) <= 2L && wait2 >= 0L && wait2 < period240);

        // N7f: 轻载下实测 gpuEnd > targetVBlank（迟到错过上屏）自动垫高安全垫；连续 5 秒零迟到后缓慢回探
        VBlankPacer vbLoop = new VBlankPacer();
        long vt = anchor + period240 * 2L;
        vbLoop.selectTargetVBlank(anchor, 600_000L, 800_000L, anchor, period240);
        long marginBefore = vbLoop.computeSafetyMarginNs(period240);
        // 模拟 1 帧轻载迟到 (+0.30ms 晚于 VBlank)
        vbLoop.recordCompletedFrame(600_000L, 800_000L, 0L, vt, vt + 300_000L, 600_000L, 800_000L);
        long extraAfterLate = vbLoop.getAdaptiveExtraNs();
        long marginAfterLate = vbLoop.computeSafetyMarginNs(period240);
        // 模拟 6 秒后连续安全早完成，触发缓降
        long tLater = vt + 6_500_000_000L;
        vbLoop.recordCompletedFrame(600_000L, 800_000L, 0L, tLater, tLater - 600_000L, 600_000L, 800_000L);
        long extraAfterDecay = vbLoop.getAdaptiveExtraNs();
        check(String.format(Locale.ROOT,
                        "N7f VBlank 迟到闭环自校准: 迟到垫高 %.2fms->%.2fms (+%.2fms), 稳定>5s缓降->%.2fms",
                        marginBefore / 1e6, marginAfterLate / 1e6, extraAfterLate / 1e6, extraAfterDecay / 1e6),
                extraAfterLate == VBlankPacer.ADAPTIVE_BUMP_NS
                        && marginAfterLate > marginBefore
                        && extraAfterDecay < extraAfterLate);

        // N7g: 后台 PresentWaitObserver 动态切片（2/refreshHz，无 [8,25]ms 与 10~1000Hz 人为钳制）、动态排空上限、Swapchain 鸽笼判据
        boolean sliceOk = Math.abs(PresentWaitPolicy.computeObserverSliceTimeoutNs(240.0) - 8_333_333L) <= 1L
                && Math.abs(PresentWaitPolicy.computeObserverSliceTimeoutNs(60.0) - 33_333_333L) <= 1L
                && Math.abs(PresentWaitPolicy.computeObserverSliceTimeoutNs(30.0) - 66_666_667L) <= 1L
                && Math.abs(PresentWaitPolicy.computeObserverSliceTimeoutNs(24.0) - 83_333_333L) <= 1L
                && PresentWaitPolicy.computeObserverSliceTimeoutNs(5.0) == 400_000_000L
                && PresentWaitPolicy.computeObserverSliceTimeoutNs(2000.0) == 1_000_000L
                && PresentWaitPolicy.computeObserverSliceTimeoutNs(1e12) == 1L
                && PresentWaitPolicy.computeObserverSliceTimeoutNs(0.0) == PresentWaitPolicy.DEFAULT_OBSERVER_SLICE_TIMEOUT_NS
                && PresentWaitPolicy.computeObserverSliceTimeoutNs(-60.0) == PresentWaitPolicy.DEFAULT_OBSERVER_SLICE_TIMEOUT_NS
                && PresentWaitPolicy.computeObserverSliceTimeoutNs(Double.NaN) == PresentWaitPolicy.DEFAULT_OBSERVER_SLICE_TIMEOUT_NS
                && PresentWaitPolicy.computeObserverSliceTimeoutNs(Double.POSITIVE_INFINITY) == PresentWaitPolicy.DEFAULT_OBSERVER_SLICE_TIMEOUT_NS
                && PresentWaitPolicy.computeObserverSliceTimeoutNs(Double.NEGATIVE_INFINITY) == PresentWaitPolicy.DEFAULT_OBSERVER_SLICE_TIMEOUT_NS;
        boolean drainOk = PresentWaitPolicy.computeObserverDrainLimitMs(8_333_333L) == 109L
                && PresentWaitPolicy.computeObserverDrainLimitMs(66_666_667L) == 167L
                && PresentWaitPolicy.computeObserverDrainLimitMs(400_000_000L) == 500L
                && PresentWaitPolicy.computeObserverDrainLimitMs(0L) == 134L;
        boolean pigeonholeOk = !PresentWaitPolicy.shouldDropStaleObservation(10L, 10L, 3)
                && !PresentWaitPolicy.shouldDropStaleObservation(10L, 14L, 3)
                && PresentWaitPolicy.shouldDropStaleObservation(10L, 15L, 3)
                && !PresentWaitPolicy.shouldDropStaleObservation(10L, 13L, 2)
                && PresentWaitPolicy.shouldDropStaleObservation(10L, 14L, 2)
                && !PresentWaitPolicy.shouldDropStaleObservation(10L, 15L, 4)
                && PresentWaitPolicy.shouldDropStaleObservation(10L, 16L, 4)
                && !PresentWaitPolicy.shouldDropStaleObservation(10L, 14L, 0)
                && PresentWaitPolicy.shouldDropStaleObservation(10L, 15L, 0);
        check(String.format(Locale.ROOT,
                        "N7g PresentWaitObserver 策略(2/Hz无钳制=%s 动态排空=%s 鸽笼深度=%s)",
                        sliceOk, drainOk, pigeonholeOk),
                sliceOk && drainOk && pigeonholeOk);
    }

    // ==================== N8: Vulkan Timeline Semaphore 中断唤醒替代 1ms 轮询 ====================
    private static void testVulkanSemaphoreInterruptWakeup() throws Exception {
        System.out.println("\n== N8: Vulkan Timeline Semaphore 硬件中断唤醒路径 ==");
        ModConfig cfg = new ModConfig();
        cfg.setReflexEnabled(true);
        cfg.setLatencyBackendMode(ModConfig.LatencyBackendMode.SOFTWARE);
        cfg.setFrameStartFpsCap(false);
        cfg.setVulkanPresentWait(false);
        cfg.setVulkanSemaphoreWait(true);
        ModConfig.INSTANCE = cfg;

        ReflexScheduler s = new ReflexScheduler();
        Field fSim = ReflexScheduler.class.getDeclaredField("estimateSimTime");
        Field fSub = ReflexScheduler.class.getDeclaredField("estimateSubmissionTime");
        Field fGpuEnd = ReflexScheduler.class.getDeclaredField("lastFrameGpuEndTimeSystem");
        Field fDeque = ReflexScheduler.class.getDeclaredField("gpuTimeCollectorDeque");
        fSim.setAccessible(true);
        fSub.setAccessible(true);
        fGpuEnd.setAccessible(true);
        fDeque.setAccessible(true);

        long now = System.nanoTime();
        s.updateGpuTime(12_000_000L);
        fSim.set(s, 1_000_000L);
        fSub.set(s, 2_000_000L);
        fGpuEnd.set(s, now);

        // 放入一个已提交未完成的在途帧，绑定 vulkanSubmitIndex = 77L（总投影 gpuFree = now + 12ms，lead = 3ms => sleep ≈ 9ms）
        GpuTimeCollector inFlight = new GpuTimeCollector();
        inFlight.frameId = 1L;
        inFlight.startQueryInserted = true;
        inFlight.renderSubmitStartTime = now - 2_000_000L;
        inFlight.renderSubmitEndTime = now;
        inFlight.vulkanSubmitIndex = 77L;
        @SuppressWarnings("unchecked")
        java.util.Deque<GpuTimeCollector> deque = (java.util.Deque<GpuTimeCollector>) fDeque.get(s);
        deque.addLast(inFlight);

        // 模拟 GPU 在中断唤醒瞬间完成该帧（移除队列并把 lastFrameGpuEnd 推进到当前时刻），
        // 验证 sleep() 调用了 waitForSubmitCompletion(77, budget) 且立刻醒来退出（耗时远小于 9ms 原定目标）
        final long[] observedTarget = {0L};
        final long[] observedBudget = {0L};
        final int[] waitCalls = {0};
        VulkanSoftwareBridge.Hooks swHooks = new VulkanSoftwareBridge.Hooks() {
            @Override public void onSoftwareFrameStart(long frameId) {}
            @Override public long waitForPresentIfNeeded(long nextFrameId, double refreshRateHz,
                                                         boolean windowIconified, int depthCeiling) { return -1L; }
            @Override public boolean isFixedVsyncActive() { return false; }
            @Override public boolean isSubmitSemaphoreWaitAvailable() { return true; }
            @Override public int waitForSubmitCompletion(long targetSubmitIndex, long timeoutNs) {
                waitCalls[0]++;
                observedTarget[0] = targetSubmitIndex;
                observedBudget[0] = timeoutNs;
                // 模拟 GPU 提前完成：该帧离开队列，锚点落地为当前时刻 => 重算后 sleepTime <= 0 立即开工
                deque.clear();
                try {
                    fGpuEnd.set(s, System.nanoTime());
                } catch (IllegalAccessException ignored) {
                }
                return VulkanSoftwareBridge.SEM_WAIT_SIGNALED;
            }
            @Override public String getPresentWaitBadgeForF3() { return null; }
            @Override public String getSoftwareStatusNoticeForF3() { return null; }
            @Override public String getInternalsSuffix() { return null; }
        };

        VulkanSoftwareBridge.register(swHooks);
        try {
            long sleptNs = s.sleep();
            check(String.format(Locale.ROOT,
                            "N8a sleep() 通过 submitSemaphore(77) 等待并即时中断唤醒重算 (calls=%d budget=%.2fms slept=%.2fms)",
                            waitCalls[0], observedBudget[0] / 1e6, sleptNs / 1e6),
                    waitCalls[0] == 1
                            && observedTarget[0] == 77L
                            && observedBudget[0] > 4_000_000L
                            && sleptNs < 4_000_000L);
            check("N8b Internals 诊断行记录 sem:irq",
                    s.getInternalsString().contains("sem:irq"));

            // N8c: 验证一帧多批提交时 onVulkanCommandSubmitted 始终保留最后一批的 submitIndex
            s.startFrame(System.nanoTime(), 0L);
            s.beforeRenderSubmit();
            s.onVulkanCommandSubmitted(101L);
            s.onVulkanCommandSubmitted(102L);
            s.onVulkanCommandSubmitted(103L);
            Method mEarliest = ReflexScheduler.class.getDeclaredMethod("findEarliestPendingSubmitIndex", long.class);
            mEarliest.setAccessible(true);
            long earliestIdx = (Long) mEarliest.invoke(s, 0L);
            check("N8c 单帧多批提交 (101->102->103) 绑定末批 submitIndex=103 (实得 " + earliestIdx + ")",
                    earliestIdx == 103L);
        } finally {
            VulkanSoftwareBridge.unregister(swHooks);
        }
    }

    // ==================== N9: 软件 Frame Warp 6DoF 数学与 Shaderc SPIR-V 编译验证 ====================
    private static void testFrameWarpMathAndShaders() throws Exception {
        System.out.println("\n== N9: Frame Warp 6DoF 数学与 Vulkan Compute Shader 编译验证 ==");
        Class<?> mathCls;
        Class<?> shaderCls;
        try {
            mathCls = Class.forName("io.tythee.warp.FrameWarpMath");
            shaderCls = Class.forName("io.tythee.warp.FrameWarpShaders");
            // 仅在 26.4+ 存在静态方法，旧版本通过 Stonecutter 注释为空壳
            mathCls.getMethod("clampPitch", float.class);
        } catch (Throwable notOn26_4) {
            System.out.println("   [SKIP] N9 仅在 MC 26.4+ Vulkan 目标上执行");
            return;
        }

        // N9a: 鼠标灵敏度换算公式对齐 MC MouseHandler#turnPlayer + Entity#turn
        Method mAngle = mathCls.getMethod("computeAngleDeltaDeg", double.class, double.class, boolean.class, boolean.class);
        float degNormal = (Float) mAngle.invoke(null, 10.0, 0.5, false, false);
        float degScope = (Float) mAngle.invoke(null, 10.0, 0.5, true, false);
        float degInvert = (Float) mAngle.invoke(null, 10.0, 0.5, false, true);
        double f = 0.5 * 0.6000000238418579d + 0.20000000298023224d;
        float expectedNormal = (float) (10.0 * (f * f * f * 8.0) * 0.15);
        check(String.format(Locale.ROOT, "N9a 鼠标视角增量换算准确 (normal=%.5f scope=%.5f invert=%.5f)",
                        degNormal, degScope, degInvert),
                Math.abs(degNormal - expectedNormal) < 1e-5f
                        && Math.abs(degScope - expectedNormal / 8.0f) < 1e-5f
                        && Math.abs(degInvert + expectedNormal) < 1e-5f);

        // N9b: 同步 DXGI 回退零外推精确插值 —— 严格钳制在 [0, 1] partialTick 内、跨纪元传送归零、同纪元高速移动无武断硬钳制
        Class<?> vec3fCls = Class.forName("org.joml.Vector3f");
        Object deltaVec = vec3fCls.getConstructor().newInstance();
        Method mDelta = mathCls.getMethod("computeInterpolatedCameraDeltaOldMinusNew",
                double.class, double.class, double.class,
                double.class, double.class, double.class,
                float.class, float.class, float.class,
                double.class, float.class, long.class, long.class, vec3fCls);
        Method mVecX = vec3fCls.getMethod("x");

        // 匀速 X=+0.5 blocks/tick，extract 在 partialTick=0.2，过去 10ms (0.2 tick) => posOld-posNew = -0.1
        float lenInterp = (Float) mDelta.invoke(null,
                0.0, 64.0, 0.0, 0.5, 64.0, 0.0,
                1.62f, 1.62f, 0.2f, 10.0, 50.0f, 7L, 7L, deltaVec);
        float dxInterp = (Float) mVecX.invoke(deltaVec);
        // 到达 tick 边界 (partialTick=0.9 过去 25ms=0.5tick)：零外推严格止于 1.0 (0.1 tick => -0.05)
        float lenNoExtrap = (Float) mDelta.invoke(null,
                0.0, 64.0, 0.0, 0.5, 64.0, 0.0,
                1.62f, 1.62f, 0.9f, 25.0, 50.0f, 7L, 7L, deltaVec);
        // 显式传送事件递增 continuityEpoch (7 -> 8) => 必须归零
        float lenTeleport = (Float) mDelta.invoke(null,
                0.0, 64.0, 0.0, 5.0, 64.0, 0.0,
                1.62f, 1.62f, 0.2f, 10.0, 50.0f, 7L, 8L, deltaVec);
        // 同纪元高速飞行 Mod (6.0 blocks/tick, 25ms=0.5tick => 3.0 blocks)：不再被旧 2.5 阈值或 0.45 硬钳制误杀
        float lenFastFlight = (Float) mDelta.invoke(null,
                0.0, 64.0, 0.0, 6.0, 64.0, 0.0,
                1.62f, 1.62f, 0.2f, 25.0, 50.0f, 7L, 7L, deltaVec);
        check(String.format(Locale.ROOT,
                        "N9b 6DoF 零外推插值与纪元连续性 (interp=%.3f/%.3f noExtrap=%.3f tpEpoch=%.3f fastFlight=%.3f)",
                        dxInterp, lenInterp, lenNoExtrap, lenTeleport, lenFastFlight),
                Math.abs(dxInterp + 0.1f) < 1e-4f
                        && Math.abs(lenInterp - 0.1f) < 1e-4f
                        && Math.abs(lenNoExtrap - 0.05f) < 1e-4f
                        && lenTeleport == 0.0f
                        && Math.abs(lenFastFlight - 3.0f) < 1e-4f);

        // N9c: 6DoF 矩阵正反投影闭环验证 (Reversed-Z [0,1] + 旋转 + 平移往返误差 < 1e-4)
        Class<?> mat4fCls = Class.forName("org.joml.Matrix4f");
        Class<?> mat4fcCls = Class.forName("org.joml.Matrix4fc");
        Class<?> vec4fCls = Class.forName("org.joml.Vector4f");
        Object proj = mat4fCls.getConstructor().newInstance();
        mat4fCls.getMethod("setPerspective", float.class, float.class, float.class, float.class, boolean.class)
                .invoke(proj, (float) Math.toRadians(70.0), 16.0f / 9.0f, 1000.0f, 0.05f, true);
        Method mBuildRot = mathCls.getMethod("buildViewRotationMatrix", float.class, float.class, mat4fCls);
        Object oldRot = mBuildRot.invoke(null, 15.0f, -5.0f, mat4fCls.getConstructor().newInstance());
        Object newRot = mBuildRot.invoke(null, 21.5f, -2.0f, mat4fCls.getConstructor().newInstance());
        Object oldVP = mat4fCls.getConstructor().newInstance();
        Object invOldVP = mat4fCls.getConstructor().newInstance();
        Object newVP = mat4fCls.getConstructor().newInstance();
        Object invNewVP = mat4fCls.getConstructor().newInstance();
        Method mComputeMats = mathCls.getMethod("computeWarpMatrices",
                mat4fcCls, mat4fcCls, mat4fcCls, mat4fCls, mat4fCls, mat4fCls, mat4fCls);
        boolean matsOk = (Boolean) mComputeMats.invoke(null, proj, oldRot, newRot, oldVP, invOldVP, newVP, invNewVP);

        // 在旧相机前方构造世界点 -> 投到旧屏幕 -> 经 Pass1 投到新屏幕(含平移) -> 经 Pass2 反投回旧屏幕
        Method mTransform = mat4fCls.getMethod("transform", vec4fCls);
        Method v4x = vec4fCls.getMethod("x");
        Method v4y = vec4fCls.getMethod("y");
        Method v4z = vec4fCls.getMethod("z");
        Method v4w = vec4fCls.getMethod("w");
        Object worldOld = vec4fCls.getConstructor(float.class, float.class, float.class, float.class)
                .newInstance(0.2f, -0.15f, 0.05f, 1.0f);
        mTransform.invoke(invOldVP, worldOld);
        float wx = (Float) v4x.invoke(worldOld) / (Float) v4w.invoke(worldOld);
        float wy = (Float) v4y.invoke(worldOld) / (Float) v4w.invoke(worldOld);
        float wz = (Float) v4z.invoke(worldOld) / (Float) v4w.invoke(worldOld);
        // 平移 deltaPos = (0.12, -0.04, 0.08)
        Object clipNew = vec4fCls.getConstructor(float.class, float.class, float.class, float.class)
                .newInstance(wx + 0.12f, wy - 0.04f, wz + 0.08f, 1.0f);
        mTransform.invoke(newVP, clipNew);
        float nx = (Float) v4x.invoke(clipNew) / (Float) v4w.invoke(clipNew);
        float ny = (Float) v4y.invoke(clipNew) / (Float) v4w.invoke(clipNew);
        float nz = (Float) v4z.invoke(clipNew) / (Float) v4w.invoke(clipNew);
        // Pass 2 反投影回旧屏幕
        Object worldNew = vec4fCls.getConstructor(float.class, float.class, float.class, float.class)
                .newInstance(nx, ny, nz, 1.0f);
        mTransform.invoke(invNewVP, worldNew);
        float rwx = (Float) v4x.invoke(worldNew) / (Float) v4w.invoke(worldNew) - 0.12f;
        float rwy = (Float) v4y.invoke(worldNew) / (Float) v4w.invoke(worldNew) + 0.04f;
        float rwz = (Float) v4z.invoke(worldNew) / (Float) v4w.invoke(worldNew) - 0.08f;
        Object backOld = vec4fCls.getConstructor(float.class, float.class, float.class, float.class)
                .newInstance(rwx, rwy, rwz, 1.0f);
        mTransform.invoke(oldVP, backOld);
        float bx = (Float) v4x.invoke(backOld) / (Float) v4w.invoke(backOld);
        float by = (Float) v4y.invoke(backOld) / (Float) v4w.invoke(backOld);
        float roundTripErr = Math.max(Math.abs(bx - 0.2f), Math.abs(by + 0.15f));
        check(String.format(Locale.ROOT, "N9c 6DoF Reversed-Z 正反重投影闭环误差=%.6f (<1e-4)", roundTripErr),
                matsOk && nz > 0.0f && nz < 1.0f && roundTripErr < 1e-4f);

        // N9d: Shaderc 编译全部 6 个 Vulkan Compute Shader 并校验 SPIR-V 魔数 (0x07230203)
        Method mCompile = shaderCls.getMethod("compileComputeToSpirv", String.class, String.class);
        String[] names = {
                "CAPTURE_MASK_GLSL",
                "WARP_SPLAT_DEPTH_GLSL",
                "WARP_INIT_GLSL",
                "WARP_PYRAMID_PULL_GLSL",
                "WARP_PYRAMID_PUSH_GLSL",
                "WARP_COMPOSITE_GLSL"
        };
        Class<?> memUtilCls = Class.forName("org.lwjgl.system.MemoryUtil");
        Method mFree = memUtilCls.getMethod("memFree", java.nio.Buffer.class);
        boolean allSpirvOk = true;
        int totalSpirvBytes = 0;
        for (String fieldName : names) {
            String src = (String) shaderCls.getField(fieldName).get(null);
            java.nio.ByteBuffer spv = (java.nio.ByteBuffer) mCompile.invoke(null, fieldName + ".comp", src);
            try {
                int len = spv.remaining();
                totalSpirvBytes += len;
                spv.order(java.nio.ByteOrder.LITTLE_ENDIAN);
                int magic = spv.getInt(0);
                if (len <= 20 || (len % 4) != 0 || magic != 0x07230203) {
                    allSpirvOk = false;
                }
            } finally {
                mFree.invoke(null, spv);
            }
        }
        check("N9d LWJGL Shaderc 编译 6 个 Vulkan Compute Shader (含深度感知 Push-Pull 金字塔) 为合法 SPIR-V (总计 " + totalSpirvBytes + " bytes)",
                allSpirvOk && totalSpirvBytes > 2000);

        // N9e: FrameWarpState 诊断输出与 F3 徽章格式（含两阶段 GPU 等待时长、历史帧缓存与手部分层标记）
        io.tythee.warp.FrameWarpState st = io.tythee.warp.FrameWarpState.INSTANCE;
        st.clearFault();
        st.recordWarpedFrame(true, true, true, true, false, 1.25f, -0.50f, 0.042f, 16.25, 0.12, 19.65);
        String badge = st.getBadgeForF3();
        String suffix = st.getInternalsSuffix();
        st.recordWarpedFrame(true, false, true, true, true, 0.50f, 0.0f, 0.01f, 0.0, 0.10, 4.0);
        String vanillaLayerSuffix = st.getInternalsSuffix();
        st.recordBypass("off");
        check("N9e FrameWarpState F3 徽章与 Internals 诊断格式 (" + badge + " | " + suffix + ")",
                "Warp 6DoF+Iris".equals(badge)
                        && suffix != null
                        && suffix.contains("warp{6DoF iris:on hud:split hist:on hand:iris-mask")
                        && suffix.contains("wait:16.25ms")
                        && suffix.contains("save:19.65ms")
                        && vanillaLayerSuffix != null
                        && vanillaLayerSuffix.contains("warp{6DoF iris:off hud:split hist:on hand:layer")
                        && st.getInternalsSuffix() == null);

        // N9g: 历史帧重投影缓存双精度坐标差分与显式纪元隔离（远离原点百万格仍保持亚毫米精度，同纪元大位移放行、跨纪元严格拒绝）
        Class<?> vec3fcCls = Class.forName("org.joml.Vector3fc");
        Method mHistDelta = mathCls.getMethod("computeContinuousHistoryDeltaOldMinusNew",
                double.class, double.class, double.class,
                double.class, double.class, double.class,
                vec3fcCls, long.class, long.class, vec3fCls);
        Object curDelta = vec3fCls.getConstructor(float.class, float.class, float.class).newInstance(-0.10f, 0.0f, 0.05f);
        Object histOut = vec3fCls.getConstructor().newInstance();
        boolean histOk = (Boolean) mHistDelta.invoke(null,
                1_000_000.0, 64.0, -500_000.0,
                1_000_000.25, 64.0, -499_999.9,
                curDelta, 3L, 3L, histOut);
        float hdx = (Float) vec3fCls.getMethod("x").invoke(histOut);
        float hdz = (Float) vec3fCls.getMethod("z").invoke(histOut);
        // 同纪元 10 格高速飞行应放行（不再被旧 3.0 格阈值误杀）
        boolean histFastSameEpoch = (Boolean) mHistDelta.invoke(null,
                1_000_000.0, 64.0, -500_000.0,
                1_000_010.0, 64.0, -500_000.0,
                curDelta, 3L, 3L, histOut);
        // 跨纪元（传送/切维）即便距离很近也必须严格拒绝
        boolean histEpochReject = !(Boolean) mHistDelta.invoke(null,
                1_000_000.0, 64.0, -500_000.0,
                1_000_000.1, 64.0, -500_000.0,
                curDelta, 3L, 4L, histOut);
        check(String.format(Locale.ROOT,
                        "N9g 历史帧缓存百万格双精度差分与纪元隔离 (ok=%s dx=%.3f dz=%.3f fastOk=%s epochReject=%s)",
                        histOk, hdx, hdz, histFastSameEpoch, histEpochReject),
                histOk && Math.abs(hdx + 0.35f) < 1e-4f
                        && Math.abs(hdz + 0.05f) < 1e-4f
                        && histFastSameEpoch
                        && histEpochReject);

        // N9f: 两阶段 Late Warp 的 GPU 等待时长 (warpGpuWaitNs) 必须从 estCpu / estSub 中扣除，不污染软件调度器
        ReflexScheduler sched = new ReflexScheduler();
        Field fCur = ReflexScheduler.class.getDeclaredField("currentCollector");
        fCur.setAccessible(true);
        Field fDeque = ReflexScheduler.class.getDeclaredField("gpuTimeCollectorDeque");
        fDeque.setAccessible(true);
        Method mProcess = ReflexScheduler.class.getDeclaredMethod("processCompletedFrame", GpuTimeCollector.class);
        mProcess.setAccessible(true);
        Field fEstCpu = ReflexScheduler.class.getDeclaredField("estimateCpuTime");
        fEstCpu.setAccessible(true);
        Field fEstSub = ReflexScheduler.class.getDeclaredField("estimateSubmissionTime");
        fEstSub.setAccessible(true);

        long tBase = System.nanoTime();
        sched.startFrame(tBase, 0L);
        GpuTimeCollector col = (GpuTimeCollector) fCur.get(sched);
        col.renderSubmitStartTime = tBase + 2_000_000L;   // sim = 2ms
        // 录制世界批 3ms + 等待 GPU 16ms + 录制 Warp 0.5ms => renderSubmitEnd = tBase + 21.5ms
        sched.recordWarpGpuWait(16_000_000L);
        col.renderSubmitEndTime = tBase + 21_500_000L;
        col.presentStartTime = tBase + 21_600_000L;
        col.presentEndTime = tBase + 21_700_000L;
        col.startTimeSystem = tBase + 5_100_000L;
        col.endTimeSystem = tBase + 21_600_000L;
        ((java.util.Deque<?>) fDeque.get(sched)).clear();
        sched.endFrame(col.presentEndTime);
        mProcess.invoke(sched, col);
        Long estCpu = (Long) fEstCpu.get(sched);
        Long estSub = (Long) fEstSub.get(sched);
        check(String.format(Locale.ROOT,
                        "N9f 两阶段 GPU 等待扣除后 estCpu=%.2fms(≈5.5) estSub=%.2fms(≈3.5) 不被 16ms GPU 渲染虚抬",
                        estCpu != null ? estCpu / 1e6 : -1.0,
                        estSub != null ? estSub / 1e6 : -1.0),
                estCpu != null && Math.abs(estCpu - 5_500_000L) < 200_000L
                        && estSub != null && Math.abs(estSub - 3_500_000L) < 200_000L);

        // N9h: 解耦式 4 槽 FrameMailbox 并发隔离 + 真实插值相机位移差分 + Async FrameWarpState 格式
        Class<?> mailboxCls = Class.forName("io.tythee.warp.FrameMailbox");
        Class<?> pairCls = Class.forName("io.tythee.warp.FrameMailbox$AcquiredPair");
        Class<?> slotCls = Class.forName("io.tythee.warp.FrameMailbox$FrameSlot");
        Class<?> poseCls = Class.forName("io.tythee.warp.FrameMailbox$LiveCameraPose");
        Object mb = mailboxCls.getConstructor().newInstance();
        Object pair = pairCls.getConstructor().newInstance();
        Object identMat = mat4fCls.getConstructor().newInstance();
        Object worldToken = new Object();

        Method mAcqWrite = mailboxCls.getMethod("acquireWriteSlot", long.class);
        Method mCommitWrite = mailboxCls.getMethod("commitWriteSlot",
                long.class, long.class, int.class, int.class,
                boolean.class, boolean.class, boolean.class, boolean.class,
                double.class, double.class, double.class, float.class, float.class,
                mat4fcCls, mat4fcCls, mat4fcCls, mat4fcCls, Object.class);
        Method mAcqPair = mailboxCls.getMethod("acquireLatestCompletedPair", long.class, pairCls);
        Method mRelPair = mailboxCls.getMethod("releaseReadPair");
        Method mPubPose = mailboxCls.getMethod("publishLivePose",
                double.class, double.class, double.class, float.class, float.class, mat4fcCls, Object.class);
        Method mGetPose = mailboxCls.getMethod("getLivePose");

        long ts0 = System.nanoTime();
        int w0 = (Integer) mAcqWrite.invoke(mb, 0L);
        mCommitWrite.invoke(mb, 10L, ts0, 2560, 1440, true, true, true, true,
                100.0, 64.0, 200.0, 10.0f, 0.0f, identMat, identMat, identMat, identMat, worldToken);
        // GPU 尚未完成 submitIndex=10 时，接收器不得消费
        boolean earlyPair = (Boolean) mAcqPair.invoke(mb, 9L, pair);

        // GPU 完成 submitIndex=10 后提交第二帧 submitIndex=11
        int w1 = (Integer) mAcqWrite.invoke(mb, 10L);
        mCommitWrite.invoke(mb, 11L, ts0 + 16_000_000L, 2560, 1440, true, true, true, true,
                100.2, 64.0, 200.0, 12.0f, 0.0f, identMat, identMat, identMat, identMat, worldToken);
        // GPU 完成 submitIndex=11 后接收器同时借用 cur(w1) + hist(w0)
        boolean pairOk = (Boolean) mAcqPair.invoke(mb, 11L, pair);
        Object curSlot = pairCls.getField("current").get(pair);
        Object histSlot = pairCls.getField("history").get(pair);
        int curIdx = curSlot != null ? slotCls.getField("index").getInt(curSlot) : -1;
        int histIdx = histSlot != null ? slotCls.getField("index").getInt(histSlot) : -1;
        // 在接收器持锁读取 (curIdx, histIdx) 期间，主线程写第 3 帧必须拿到互不冲突的新槽位
        int w2 = (Integer) mAcqWrite.invoke(mb, 11L);
        mCommitWrite.invoke(mb, 12L, ts0 + 32_000_000L, 2560, 1440, true, true, true, true,
                100.4, 64.0, 200.0, 14.0f, 0.0f, identMat, identMat, identMat, identMat, worldToken);
        // 第 3 帧仍在 GPU 渲染中（completed=11），第 4 帧也必须拿到独立第 4 槽（互不覆盖 cur/hist/in-flight）
        int w3 = (Integer) mAcqWrite.invoke(mb, 11L);
        mRelPair.invoke(mb);

        Object pose1 = mPubPose.invoke(mb, 1_000_000.35, 64.0, -500_000.10, 15.0f, -2.0f, identMat, worldToken);
        // 生产端无条件发布，消费端通过 isEquivalentTo 完整比对坐标与 3x3 视图矩阵（含 roll 滚转）
        Object pose2 = mPubPose.invoke(mb, 1_000_000.35, 64.0, -500_000.10, 15.0f, -2.0f, identMat, worldToken);
        Object rollMat = mat4fCls.getConstructor().newInstance();
        mat4fCls.getMethod("rotationZ", float.class).invoke(rollMat, 0.05f);
        Object poseRoll = mPubPose.invoke(mb, 1_000_000.35, 64.0, -500_000.10, 15.0f, -2.0f, rollMat, worldToken);
        Method mPoseEq = poseCls.getMethod("isEquivalentTo", poseCls);
        boolean samePoseEq = (Boolean) mPoseEq.invoke(pose2, pose1);
        boolean rollPoseEq = (Boolean) mPoseEq.invoke(poseRoll, pose1);
        Object livePoseObj = mGetPose.invoke(mb);
        long poseSeq = livePoseObj != null ? poseCls.getField("sequence").getLong(livePoseObj) : 0L;

        // 统计信箱在途槽位数（而非拿 submitIndex 直接相减）：即使跳号 11->25 也只算 1 个在途世界帧
        Method mCountInFlight = mailboxCls.getMethod("countInFlightSlots", long.class);
        Method mEarliestInFlight = mailboxCls.getMethod("getEarliestInFlightSubmitIndex", long.class);
        mCommitWrite.invoke(mb, 25L, ts0 + 48_000_000L, 2560, 1440, true, true, true, true,
                100.6, 64.0, 200.0, 16.0f, 0.0f, identMat, identMat, identMat, identMat, worldToken);
        int inFlightAt11 = (Integer) mCountInFlight.invoke(mb, 11L); // slot w2(12) + slot w3(25) = 2
        int inFlightAt12 = (Integer) mCountInFlight.invoke(mb, 12L); // slot w3(25) = 1 (不因 25-12=13 误判)
        long earliestAt12 = (Long) mEarliestInFlight.invoke(mb, 12L);

        Method mRealContDelta = mathCls.getMethod("computeContinuousCameraDeltaOldMinusNew",
                double.class, double.class, double.class,
                double.class, double.class, double.class,
                long.class, long.class, vec3fCls);
        Method mRealContHist = mathCls.getMethod("computeContinuousHistoryDeltaOldMinusNew",
                double.class, double.class, double.class,
                double.class, double.class, double.class,
                long.class, long.class, vec3fCls);
        Object realOut = vec3fCls.getConstructor().newInstance();
        float realDist = (Float) mRealContDelta.invoke(null,
                1_000_000.00, 64.0, -500_000.00,
                1_000_000.35, 64.0, -500_000.10, 5L, 5L, realOut);
        float rdx = (Float) vec3fCls.getMethod("x").invoke(realOut);
        float rdz = (Float) vec3fCls.getMethod("z").invoke(realOut);
        float tpDist = (Float) mRealContDelta.invoke(null,
                1_000_000.00, 64.0, -500_000.00,
                1_000_005.00, 64.0, -500_000.00, 5L, 6L, realOut);
        boolean realHistOk = (Boolean) mRealContHist.invoke(null,
                1_000_000.00, 64.0, -500_000.00,
                1_000_000.50, 64.0, -500_000.00, 5L, 5L, realOut);
        boolean realHistTp = (Boolean) mRealContHist.invoke(null,
                1_000_000.00, 64.0, -500_000.00,
                1_000_008.00, 64.0, -500_000.00, 5L, 6L, realOut);

        st.clearFault();
        st.recordDecoupledTickOnly();
        st.recordAsyncPresent(true, true, true, true, false, 0.85f, -0.25f, 0.120f, 0.14, 15.20, 143.8);
        String asyncBadge = st.getBadgeForF3();
        String asyncSuffix = st.getInternalsSuffix();
        st.recordAsyncPresent(true, false, true, true, true, 0.45f, -0.10f, 0.060f, 0.10, 4.20, 239.5);
        String asyncVanillaSuffix = st.getInternalsSuffix();
        st.recordBypass("off");

        boolean slotsIsolated = !earlyPair && pairOk
                && curIdx == w1 && histIdx == w0
                && w0 != w1 && w2 >= 0 && w2 != curIdx && w2 != histIdx
                && w3 >= 0 && w3 != curIdx && w3 != histIdx && w3 != w2
                && inFlightAt11 == 2 && inFlightAt12 == 1 && earliestAt12 == 25L;
        boolean realMathOk = poseSeq == 3L && samePoseEq && !rollPoseEq
                && Math.abs(rdx + 0.35f) < 1e-4f
                && Math.abs(rdz - 0.10f) < 1e-4f
                && realDist > 0.36f && realDist < 0.37f
                && tpDist == 0.0f
                && realHistOk && !realHistTp;
        boolean asyncStateOk = "Warp 6DoF+Iris 1:1".equals(asyncBadge)
                && asyncSuffix != null
                && asyncSuffix.contains("warp{async 6DoF iris:on hud:split hist:on hand:iris-mask")
                && asyncSuffix.contains("tgt:1:1")
                && asyncSuffix.contains("rx:143.8Hz")
                && asyncSuffix.contains("tk:")
                && asyncVanillaSuffix != null
                && asyncVanillaSuffix.contains("warp{async 6DoF iris:off hud:split hist:on hand:layer");
        check(String.format(Locale.ROOT,
                        "N9h 解耦 4 槽信箱隔离(inFlight=%d/%d) + 消费端完整矩阵去重(same=%s roll=%s) + Async 状态(%s)",
                        inFlightAt11, inFlightAt12, samePoseEq, !rollPoseEq, asyncBadge),
                slotsIsolated && realMathOk && asyncStateOk);

        // N9i: 解耦调度收口回 ReflexScheduler#pollDecoupledFrameWake（实测锚点切片等待 + FIFO 刷新率上限对齐 + 诊断恢复）
        ModConfig cfgDec = new ModConfig();
        cfgDec.setReflexEnabled(true);
        cfgDec.setLatencyBackendMode(ModConfig.LatencyBackendMode.SOFTWARE);
        cfgDec.setFrameStartFpsCap(true);
        cfgDec.setVrrAutoFpsCap(false);
        cfgDec.setCustomFpsLimit(0);
        cfgDec.setVulkanSemaphoreWait(false);
        ModConfig.INSTANCE = cfgDec;

        ReflexScheduler decSched = new ReflexScheduler();
        decSched.updateFrameEnvironment(260, 120.0, false);
        Field fSimDec = ReflexScheduler.class.getDeclaredField("estimateSimTime");
        Field fSubDec = ReflexScheduler.class.getDeclaredField("estimateSubmissionTime");
        Field fGpuEndDec = ReflexScheduler.class.getDeclaredField("lastFrameGpuEndTimeSystem");
        fSimDec.setAccessible(true);
        fSubDec.setAccessible(true);
        fGpuEndDec.setAccessible(true);

        // 显式注入无相位 120Hz FIFO 消费信号，避免无头单测依赖宿主机主屏刷新率与冷启动 dwmapi.dll 加载耗时；
        // 设 estGpu=64ms / lead=4ms (需等 60ms)，确保即使 Windows 处于默认 15.6ms 定时器粒度也不会单次 park 过冲导致误就绪。
        FrameDeadlinePolicy.ConsumerSignal unphasedFifo120 =
                FrameDeadlinePolicy.ConsumerSignal.fixedRateUnphased(120.0, "vblank");
        decSched.updateGpuTime(64_000_000L);
        fSimDec.set(decSched, 1_000_000L);
        fSubDec.set(decSched, 3_000_000L);

        long nowDec = System.nanoTime();
        fGpuEndDec.set(decSched, nowDec);
        GpuTimeCollector inFlightDec = new GpuTimeCollector();
        inFlightDec.frameId = 1L;
        inFlightDec.startQueryInserted = true;
        inFlightDec.renderSubmitStartTime = nowDec - 2_000_000L;
        inFlightDec.renderSubmitEndTime = nowDec;
        @SuppressWarnings("unchecked")
        java.util.Deque<GpuTimeCollector> decDeque = (java.util.Deque<GpuTimeCollector>) fDeque.get(decSched);
        decDeque.addLast(inFlightDec);

        // 1) gpuFree = now + 64ms, lead = 4ms => 需要等 60ms >> 1.2ms 切片：必须返回 false（跳过 renderFrame）且刷新 sleep 诊断
        boolean wakeEarly = decSched.pollDecoupledFrameWake(1_200_000L, 1, 0L, unphasedFifo120);
        String internalsMid = decSched.getInternalsString();
        // 2) GPU 完成（移除在途并把锚点推至当前），下一次 poll 立即返回 true 且记录 FIFO 120Hz 世界帧率上限
        decDeque.clear();
        fGpuEndDec.set(decSched, System.nanoTime());
        boolean wakeReady = decSched.pollDecoupledFrameWake(1_200_000L, 0, 0L, unphasedFifo120);
        String internalsReady = decSched.getInternalsString();
        // 3) 队列深度 >= 2 时硬门禁必须拦截
        boolean wakeBlocked2 = decSched.pollDecoupledFrameWake(500_000L, 2, 0L, unphasedFifo120);

        check(String.format(Locale.ROOT,
                        "N9i 解耦调度收口 ReflexScheduler (sliceSkip=%s wakeReady=%s hardCap2=%s fifoCap120=%s)",
                        !wakeEarly, wakeReady, !wakeBlocked2, internalsReady.contains("cap:120.0")),
                !wakeEarly && wakeReady && !wakeBlocked2
                        && internalsMid.contains("[sleep]")
                        && internalsReady.contains("cap:120.0"));

        // N9j: Frame Warp 指定目标输出帧率 + 统一原版垂直同步底层优选 + VBlank 整数分频/扭曲前对齐 + 诊断徽章与世界帧率上限联动
        cfgDec.setFrameWarpTargetFps(-10);
        int clampedZero = cfgDec.getFrameWarpTargetFps();
        cfgDec.setFrameWarpTargetFps(1500);
        int clampedMax = cfgDec.getFrameWarpTargetFps();
        cfgDec.setFrameWarpTargetFps(90);
        int validTarget = cfgDec.getFrameWarpTargetFps();
        String shortLog = cfgDec.toShortLogString();

        // 1) 有效输出频率解析（非 V-Sync 按指定值，V-Sync 受显示器刷新率封顶，0 自动跟随刷新率）
        double effImm240 = io.tythee.warp.FrameWarpPacing.resolveEffectiveOutputHz(240, 144.0, false);
        double effFifo240 = io.tythee.warp.FrameWarpPacing.resolveEffectiveOutputHz(240, 144.0, true);
        double effFifo72 = io.tythee.warp.FrameWarpPacing.resolveEffectiveOutputHz(72, 144.0, true);
        double effAuto = io.tythee.warp.FrameWarpPacing.resolveEffectiveOutputHz(0, 165.0, false);

        // 2) VBlank 整数分频与 Just-in-Time 目标网格步进（240Hz 下 240->1, 120->2, 80->3, 100->0 非整分频）
        long period240 = Math.round(1_000_000_000.0 / 240.0);
        int div240 = io.tythee.warp.FrameWarpPacing.computeVBlankStepDivisor(240.0, period240);
        int div120 = io.tythee.warp.FrameWarpPacing.computeVBlankStepDivisor(120.0, period240);
        int div80 = io.tythee.warp.FrameWarpPacing.computeVBlankStepDivisor(80.0, period240);
        int div100 = io.tythee.warp.FrameWarpPacing.computeVBlankStepDivisor(100.0, period240);

        long leadNs = io.tythee.warp.FrameWarpPacing.computeRxVBlankLeadNs(600_000L, period240);
        long anchor0 = 10_000_000_000L;
        long vb1 = io.tythee.warp.FrameWarpPacing.selectNextVBlankTarget(
                anchor0 + 500_000L, 0L, anchor0, period240, leadNs, 2);
        long vb2 = io.tythee.warp.FrameWarpPacing.selectNextVBlankTarget(
                vb1 - leadNs + 200_000L, vb1, anchor0, period240, leadNs, 2);
        // 模拟 parkNanos 过冲 wakeTarget(vb2 - leadNs) 300us 但仍距 vb2 足够提交：不得跳丢 vb2
        long vb2Overshoot = io.tythee.warp.FrameWarpPacing.selectNextVBlankTarget(
                vb2 - leadNs + 300_000L, vb1, anchor0, period240, leadNs, 2);
        long vbDelta = vb2 - vb1;

        // 2b) 世界帧扭曲前完工截止点网格：VBlankPacer 按 stepMultiple=2 步进并严格对齐到 (vbAnchor - preWarpLead)
        VBlankPacer preWarpPacer = new VBlankPacer();
        long preWarpLead = 900_000L;
        long deadlineAnchor = anchor0 - preWarpLead;
        long wTarget1 = preWarpPacer.selectTargetVBlank(
                anchor0 + 200_000L, 1_000_000L, 2_000_000L, deadlineAnchor, period240, 2);
        preWarpPacer.commitFrameWake(wTarget1, period240 * 2L);
        long wTarget2 = preWarpPacer.selectTargetVBlank(
                wTarget1 - 2_500_000L, 1_000_000L, 2_000_000L, deadlineAnchor, period240, 2);
        boolean preWarpAlignedOk = (wTarget1 > 0L)
                && Math.floorMod(wTarget1 - deadlineAnchor, period240) == 0L
                && Math.abs((wTarget2 - wTarget1) - period240 * 2L) <= 2L;

        // 3) 相位锁步推进：正常步进零漂移，落后超半帧自动重锚
        long interval120 = Math.round(1_000_000_000.0 / 120.0);
        long phNormal = io.tythee.warp.FrameWarpPacing.advancePhaseTarget(1_000_000_000L, 1_000_100_000L, interval120);
        long phReanchor = io.tythee.warp.FrameWarpPacing.advancePhaseTarget(1_000_000_000L, 1_006_000_000L, interval120);

        // 4) 统一原版垂直同步的底层 PresentMode 解析矩阵：
        //    Warp 关 -> 原版行为；Warp 开 + 原版 V-Sync 关 -> IMMEDIATE；
        //    Warp 开 + 原版 V-Sync 开 -> 固定刷+有 VBlank 时钟优先 MAILBOX，VRR/无时钟/无 MAILBOX 回退 FIFO
        int pmWarpOffVsOff = io.tythee.warp.FrameWarpPacing.selectPresentModeCode(
                ModConfig.FrameWarpMode.OFF, false, false, true, true, true, true, true);
        int pmWarpOffVsOn = io.tythee.warp.FrameWarpPacing.selectPresentModeCode(
                ModConfig.FrameWarpMode.OFF, true, false, true, true, true, true, true);
        int pmWarpOnVsOff = io.tythee.warp.FrameWarpPacing.selectPresentModeCode(
                ModConfig.FrameWarpMode.LATE_6DOF, false, false, true, true, true, true, true);
        int pmWarpOnVsOnMbx = io.tythee.warp.FrameWarpPacing.selectPresentModeCode(
                ModConfig.FrameWarpMode.LATE_6DOF, true, false, true, true, true, true, true);
        int pmWarpOnVsOnNoMbx = io.tythee.warp.FrameWarpPacing.selectPresentModeCode(
                ModConfig.FrameWarpMode.LATE_6DOF, true, false, true, true, false, true, true);
        int pmWarpOnVsOnVrr = io.tythee.warp.FrameWarpPacing.selectPresentModeCode(
                ModConfig.FrameWarpMode.LATE_6DOF, true, true, true, true, true, true, true);
        int pmWarpOnVsOnNoClk = io.tythee.warp.FrameWarpPacing.selectPresentModeCode(
                ModConfig.FrameWarpMode.LATE_6DOF, true, false, false, true, true, true, true);

        // 5) FrameWarpState 徽章与 Internals 诊断（统一显示 VSync，底层 mbx+vb / fifo+vb 在 Internals 区分）+ 独立队列注册表往返
        Class<?> dedRegCls = Class.forName("io.tythee.warp.VulkanDedicatedQueueRegistry");
        dedRegCls.getMethod("register", long.class, int.class, int.class, int.class).invoke(null, 0x1234L, 0, 1, 16);
        Object qInfoObj = dedRegCls.getMethod("getByHandle", long.class).invoke(null, 0x1234L);
        boolean dedRegOk = qInfoObj != null
                && qInfoObj.getClass().getField("graphicsFamilyIndex").getInt(qInfoObj) == 0
                && qInfoObj.getClass().getField("dedicatedQueueIndex").getInt(qInfoObj) == 1
                && qInfoObj.getClass().getField("maxFamilyQueueCount").getInt(qInfoObj) == 16;
        dedRegCls.getMethod("unregisterByHandle", long.class).invoke(null, 0x1234L);
        dedRegOk = dedRegOk && dedRegCls.getMethod("getByHandle", long.class).invoke(null, 0x1234L) == null;

        st.clearFault();
        st.recordAsyncPresent(true, true, true, true, false,
                120, io.tythee.warp.FrameWarpPacing.MODE_MAILBOX, true, true, true,
                0.5f, 0.0f, 0.02f, 0.12, 10.0, 120.0);
        String pacedBadge = st.getBadgeForF3();
        String pacedSuffix = st.getInternalsSuffix();
        st.recordAsyncPresent(true, false, true, true, true,
                0, io.tythee.warp.FrameWarpPacing.MODE_IMMEDIATE, false, false, false,
                0.5f, 0.0f, 0.02f, 0.10, 4.0, 240.0);
        String immBadge = st.getBadgeForF3();
        String immSuffix = st.getInternalsSuffix();
        st.recordBypass("off");

        // 6) 解耦多倍异步模式下：不再由世界侧冗余叠加 <= warpTargetFps 或 VRR 软件锁帧，而是由接收器拍点直接通过 PRE_WARP 对齐完成锁帧
        ReflexScheduler decSched90 = new ReflexScheduler();
        decSched90.updateFrameEnvironment(260, 240.0, false);
        long now90 = System.nanoTime();
        long period90 = Math.round(1_000_000_000.0 / 90.0);
        fGpuEndDec.set(decSched90, now90 - 5_000_000L);
        decSched90.updateGpuTime(2_000_000L);
        fSimDec.set(decSched90, 500_000L);
        fSubDec.set(decSched90, 1_000_000L);
        // 非 V-Sync 下接收器暴露 90Hz 固定拍点信号 -> 世界侧直接进入 ALIGN_CONSUMER（跳过独立软件锁帧定时器，不走 cap）；
        // 使用 100us 切片避免 Windows 默认 15.6ms 定时器粒度下 parkNanos 越过 ~6.7ms 的 90Hz 目标窗
        FrameDeadlinePolicy.ConsumerSignal rxSig90 =
                FrameDeadlinePolicy.ConsumerSignal.fixedRate(now90 + period90, period90, "pre-warp");
        boolean wake90 = decSched90.pollDecoupledFrameWake(100_000L, 0, 0L, rxSig90);
        String internalsPreWarp90 = decSched90.getInternalsString();
        cfgDec.setFrameWarpTargetFps(0);

        boolean n9jOk = clampedZero == 0 && clampedMax == 1000 && validTarget == 90
                && shortLog.contains("fps:90")
                && Math.abs(effImm240 - 240.0) < 1e-6
                && Math.abs(effFifo240 - 144.0) < 1e-6
                && Math.abs(effFifo72 - 72.0) < 1e-6
                && Math.abs(effAuto - 165.0) < 1e-6
                && div240 == 1 && div120 == 2 && div80 == 3 && div100 == 0
                && leadNs >= 900_000L && leadNs <= Math.round(period240 * 0.70)
                && Math.abs(vbDelta - period240 * 2L) <= 2L
                && vb2Overshoot == vb2
                && preWarpAlignedOk
                && phNormal == 1_000_000_000L + interval120
                && phReanchor == 1_006_000_000L + interval120
                && pmWarpOffVsOff == io.tythee.warp.FrameWarpPacing.MODE_IMMEDIATE
                && pmWarpOffVsOn == io.tythee.warp.FrameWarpPacing.MODE_FIFO
                && pmWarpOnVsOff == io.tythee.warp.FrameWarpPacing.MODE_IMMEDIATE
                && pmWarpOnVsOnMbx == io.tythee.warp.FrameWarpPacing.MODE_MAILBOX
                && pmWarpOnVsOnNoMbx == io.tythee.warp.FrameWarpPacing.MODE_FIFO
                && pmWarpOnVsOnVrr == io.tythee.warp.FrameWarpPacing.MODE_FIFO
                && pmWarpOnVsOnNoClk == io.tythee.warp.FrameWarpPacing.MODE_FIFO
                && dedRegOk
                && "Async Warp 6DoF+Iris @120 VSync".equals(pacedBadge)
                && pacedSuffix != null && pacedSuffix.contains("q:ded tgt:120 vs:mbx+vb")
                && "Warp 6DoF 1:1".equals(immBadge)
                && immSuffix != null && immSuffix.contains("q:shr tgt:1:1 vs:imm")
                && !wake90
                && internalsPreWarp90.contains("[pre-warp]")
                && internalsPreWarp90.contains("cap:off");
        check(String.format(Locale.ROOT,
                        "N9j Frame Warp 统一原版VSync/非VSync扭曲前对齐(eff=%.0f/%.0f div=%d/%d/%d/%d preWarp=%s badge=%s nonVsyncPreWarp=%s)",
                        effImm240, effFifo240, div240, div120, div80, div100, preWarpAlignedOk, pacedBadge,
                        !wake90 && internalsPreWarp90.contains("[pre-warp]") && internalsPreWarp90.contains("cap:off")),
                n9jOk);

        // N9k: 6 处根治验证 —— 自适应 park 过冲自旋门槛 + 闭环 VBlank 提前量 + DWM 全屏锚点续推 + 配置严格热重载 + 信箱无锁探测
        io.tythee.warp.FrameWarpPacing.AdaptivePacer pacer = new io.tythee.warp.FrameWarpPacing.AdaptivePacer();
        pacer.resetAll();
        // 1) 自适应 park 过冲：外部提前 unpark 不污染，高过冲快升，低过冲慢降
        for (int i = 0; i < 6; i++) {
            pacer.recordParkElapsedNs(1_800_000L, 1_000_000L); // 800us overshoot
        }
        long spinHigh = pacer.getSpinThresholdNs();
        pacer.recordParkElapsedNs(200_000L, 1_000_000L); // 外部提前 unpark，应忽略
        long spinAfterUnpark = pacer.getSpinThresholdNs();
        for (int i = 0; i < 40; i++) {
            pacer.recordParkElapsedNs(1_100_000L, 1_000_000L); // 100us overshoot (高精度定时器)
        }
        long spinLow = pacer.getSpinThresholdNs();
        long parkBudgetTooShort = pacer.computeParkBudgetNs(spinLow + 50_000L, 4_000_000L);
        long parkBudgetLong = pacer.computeParkBudgetNs(spinLow + 1_500_000L, 4_000_000L);

        // 2) 闭环 VBlank 提前量：真实 GPU 耗时 + 迟交/跳拍单边抬升 + 持续准点缓慢回调
        pacer.recordMeasuredGpuWorkNs(250_000L);
        long leadBase = pacer.computeVBlankLeadNs(period240);
        long extraBefore = pacer.getExtraVBlankLeadNs();
        pacer.recordVBlankOutcome(true, 400_000L, period240);
        long extraAfterMiss = pacer.getExtraVBlankLeadNs();
        long leadAfterMiss = pacer.computeVBlankLeadNs(period240);
        for (int i = 0; i < 120; i++) {
            pacer.recordVBlankOutcome(false, -300_000L, period240);
        }
        long extraAfterDecay = pacer.getExtraVBlankLeadNs();
        long minCommit = pacer.computeMinCommitWindowNs(leadBase);

        // 3) DisplayVBlankClock.AnchorCache：DirectFlip 暂停更新 DWM qpcVBlank 5 秒仍无缝模周期续推，同频副屏与异频副屏均严格拒绝
        io.tythee.DisplayVBlankClock.AnchorCache vbCache = new io.tythee.DisplayVBlankClock.AnchorCache();
        long[] vbOut = new long[2];
        long tStart = 100_000_000_000L;
        boolean freshOk = vbCache.resolve(tStart, tStart - 500_000L, period240, 240.0, true, vbOut);
        long anchorInitial = vbOut[0];
        // 5 秒后 DWM 仍停在旧 qpcVBlank（严重超过 500ms），必须沿用缓存模周期续推而非返回 false
        long tLater = tStart + 5_000_000_000L;
        boolean extrapOk = vbCache.resolve(tLater, tStart - 500_000L, period240, 240.0, true, vbOut);
        long anchorExtrap = vbOut[0];
        long phaseErr = Math.abs(Math.floorMod(anchorExtrap - anchorInitial, period240));
        boolean anchorInWindow = anchorExtrap <= tLater && anchorExtrap > tLater - period240;
        // 同频 240Hz 副屏（onPrimaryMonitor=false）：即便刷新率完全相同，也必须拒绝主屏 DWM 相位并清空缓存
        boolean sameHzSecondaryRejected = !vbCache.resolve(tLater + period240, tLater + period240 - 500_000L, period240, 240.0, false, vbOut);
        boolean clearedOnSecondary = !vbCache.hasAnchor();
        // 回到主屏重建缓存后再验证异频拒绝
        boolean reseededPrimaryOk = vbCache.resolve(tLater + period240 * 2L, tLater + period240 * 2L - 500_000L, period240, 240.0, true, vbOut);
        boolean mismatchRejected = !vbCache.resolve(tLater + period240 * 3L, tStart - 500_000L, period240, 60.0, true, vbOut);
        boolean clearedOnMismatch = !vbCache.hasAnchor();
        // 刷新率切换（60Hz 周期，主屏）后重建锚点
        long period60 = Math.round(1_000_000_000.0 / 60.0);
        boolean switched60Ok = vbCache.resolve(tLater + period60, tLater + period60 - 1_000_000L, period60, 60.0, true, vbOut);

        // 4) ModConfig.parseJsonStrict：空文件/半截 JSON/非法文本严格返回 null，完整 JSON 正常解析
        boolean emptyNull = ModConfig.parseJsonStrict("") == null;
        boolean truncNull = ModConfig.parseJsonStrict("{\"frameWarpMode\": \"LATE_6D") == null;
        boolean corruptNull = ModConfig.parseJsonStrict("{not-json}") == null;
        // 兼容旧版配置残留的废弃键（frameWarpVsyncMode）：应静默忽略并正常解析其余有效项
        ModConfig validParsed = ModConfig.parseJsonStrict(
                "{\"frameWarpMode\":\"LATE_6DOF\",\"frameWarpTargetFps\":144,\"frameWarpVsyncMode\":\"ON\"}");
        boolean validParseOk = validParsed != null
                && validParsed.getFrameWarpMode() == ModConfig.FrameWarpMode.LATE_6DOF
                && validParsed.getFrameWarpTargetFps() == 144;

        // 5) FrameMailbox.peekLatestCompletedFrameSeq：无锁探测不占槽位，主线程可继续写槽
        Method mPeekSeq = mailboxCls.getMethod("peekLatestCompletedFrameSeq", long.class);
        Object mbPeek = mailboxCls.getConstructor().newInstance();
        int pw0 = (Integer) mAcqWrite.invoke(mbPeek, 0L);
        mCommitWrite.invoke(mbPeek, 50L, ts0, 2560, 1440, true, true, true, true,
                0.0, 64.0, 0.0, 0.0f, 0.0f, identMat, identMat, identMat, identMat, worldToken);
        long seqBeforeGpu = (Long) mPeekSeq.invoke(mbPeek, 49L);
        long seqAfterGpu = (Long) mPeekSeq.invoke(mbPeek, 50L);
        // 仅 peek 未 acquire：主线程立刻可拿到其他空槽继续写第 2 帧，不因提前借槽受阻
        int pw1 = (Integer) mAcqWrite.invoke(mbPeek, 50L);
        mCommitWrite.invoke(mbPeek, 51L, ts0 + 10_000_000L, 2560, 1440, true, true, true, true,
                0.1, 64.0, 0.0, 1.0f, 0.0f, identMat, identMat, identMat, identMat, worldToken);
        long seqAfterSecond = (Long) mPeekSeq.invoke(mbPeek, 51L);

        boolean n9kOk = spinHigh >= 900_000L
                && spinAfterUnpark == spinHigh
                && spinLow < spinHigh - 400_000L
                && parkBudgetTooShort == 0L
                && parkBudgetLong == 1_500_000L
                && extraAfterMiss > extraBefore
                && leadAfterMiss > leadBase
                && extraAfterDecay < extraAfterMiss
                && minCommit >= 180_000L && minCommit <= leadBase
                && freshOk && extrapOk && anchorInWindow && phaseErr == 0L
                && sameHzSecondaryRejected && clearedOnSecondary && reseededPrimaryOk
                && mismatchRejected && clearedOnMismatch && switched60Ok && vbCache.hasAnchor()
                && emptyNull && truncNull && corruptNull && validParseOk
                && pw0 >= 0 && pw1 >= 0 && pw1 != pw0
                && seqBeforeGpu == 0L && seqAfterGpu == 1L && seqAfterSecond == 2L;
        check(String.format(Locale.ROOT,
                        "N9k 根治套件(spin=%.2f->%.2fms lead=%.2f->%.2fms vbExtrap=%s cfgStrict=%s peek=%d/%d/%d)",
                        spinHigh / 1e6, spinLow / 1e6, leadBase / 1e6, leadAfterMiss / 1e6,
                        extrapOk && anchorInWindow, emptyNull && truncNull && corruptNull && validParseOk,
                        seqBeforeGpu, seqAfterGpu, seqAfterSecond),
                n9kOk);

        // N9l: 随帧出厂时间戳 + LatencyBreakdownTracker 统一归约 + present_wait 实测优先级 + F3 异步/非异步延迟行
        ReflexMetrics warpMetrics = ReflexMetrics.getInstance();
        LatencyBreakdownTracker latTracker = warpMetrics.getLatencyBreakdown();
        ToIntFunction<String> mcFont = NativeAndLayoutTest::approxMcFontWidth;
        boolean prevVrrCap = ModConfig.INSTANCE.isVrrAutoFpsCap();
        ModConfig.INSTANCE.setVrrAutoFpsCap(false);
        st.clearFault();
        st.onAsyncReceiverPaused();
        latTracker.reset();

        // 1) 异步 6DoF 独立双时间戳：视角来自 pollEvents (1.2ms前)，移动被 SubMsDeltaTracker 钳制在 tick 边界 (5.4ms前)，世界 94.3ms前，VBlank余量 1.8ms
        long asyncGpuDoneNs = System.nanoTime();
        latTracker.recordRenderProvenance(
                asyncGpuDoneNs - 1_200_000L,
                asyncGpuDoneNs - 5_400_000L,
                asyncGpuDoneNs - 94_300_000L,
                asyncGpuDoneNs);
        latTracker.recordVBlankTargetProjection(asyncGpuDoneNs, asyncGpuDoneNs + 1_800_000L, 8_333_333L);
        st.recordAsyncPresent(true, true, true, true, false,
                120, io.tythee.warp.FrameWarpPacing.MODE_MAILBOX, true, true, true, 30,
                0.2f, -0.1f, 0.01f, 0.35, 92.8, 120.4);
        warpMetrics.invalidateDisplayCache();
        List<String> warpFull = warpMetrics.getMetricsLines();
        boolean hasWarpFullLine = false;
        boolean hasBreakdown6DoF = false;
        for (String l : warpFull) {
            if (l.contains("Async Warp") && l.contains("120.4 FPS") && l.contains("VSync+VBlank")
                    && l.contains("独立队列") && !l.contains("帧龄")) {
                hasWarpFullLine = true;
            }
            if (l.contains("└ 延迟") && l.contains("视角: §a1.2ms")
                    && l.contains("移动: §a5.4ms§7+1t") && l.contains("世界: §c94.3ms§7+1t")
                    && l.contains("等VSync: §b+1.8ms")) {
                hasBreakdown6DoF = true;
            }
        }
        String internalsWithLat = latTracker.formatInternals();
        boolean internalsLatOk = internalsWithLat != null
                && internalsWithLat.contains("view:1.20ms")
                && internalsWithLat.contains("move:5.40ms")
                && internalsWithLat.contains("world:94.30ms")
                && internalsWithLat.contains("vsW:1.80ms(vb)");

        // 2) 3DoF 模式下 moveOrigin 直接继承 worldOrigin (94.3ms)，且关闭 VSync 时省略等VSync 尾项
        latTracker.reset();
        latTracker.recordRenderProvenance(
                asyncGpuDoneNs - 1_200_000L,
                asyncGpuDoneNs - 94_300_000L,
                asyncGpuDoneNs - 94_300_000L,
                asyncGpuDoneNs);
        st.recordAsyncPresent(false, true, true, true, false,
                120, io.tythee.warp.FrameWarpPacing.MODE_IMMEDIATE, false, false, true, 0,
                0.2f, -0.1f, 0.0f, 0.35, 92.8, 120.4);
        warpMetrics.invalidateDisplayCache();
        List<String> warp3DoFNoVs = warpMetrics.getMetricsLines();
        boolean hasBreakdown3DoF = false;
        for (String l : warp3DoFNoVs) {
            if (l.contains("└ 延迟") && l.contains("视角: §a1.2ms")
                    && l.contains("移动: §c94.3ms§7+1t") && l.contains("世界: §c94.3ms§7+1t")
                    && !l.contains("等VSync")) {
                hasBreakdown3DoF = true;
            }
        }

        // 3) 无 present_wait 且无 VBlank 时钟的普通 FIFO VSync -> 等VSync: FIFO；接入 present_wait 实测后覆盖为真实排队延迟 (14.2ms)
        st.onAsyncReceiverPaused();
        latTracker.reset();
        latTracker.recordRenderProvenance(
                asyncGpuDoneNs - 1_200_000L,
                asyncGpuDoneNs - 1_200_000L,
                asyncGpuDoneNs - 94_300_000L,
                asyncGpuDoneNs);
        st.recordAsyncPresent(true, true, true, true, false,
                120, io.tythee.warp.FrameWarpPacing.MODE_FIFO, true, false, true, 30,
                0.2f, -0.1f, 0.01f, 0.35, 92.8, 120.4);
        warpMetrics.invalidateDisplayCache();
        boolean hasFifoWaitTag = false;
        for (String l : warpMetrics.getMetricsLines()) {
            if (l.contains("└ 延迟") && l.contains("等VSync: §7FIFO")) {
                hasFifoWaitTag = true;
            }
        }
        // 写入 VBlank 回退 (1.8ms) 与硬件 present_wait 实测 (14.2ms)：硬件实测必须优先；
        // 且事件驱动清零硬件通道后必须立即退回 VBlank 回退通道，同时拒绝清零前旧纪元的在途回写
        long pwNow = System.nanoTime();
        long hwEpoch0 = latTracker.getHardwareScanoutEpoch();
        latTracker.recordVBlankTargetProjection(pwNow, pwNow + 1_800_000L, 8_333_333L);
        latTracker.recordHardwareScanoutWaitNs(14_200_000L, hwEpoch0);
        warpMetrics.invalidateDisplayCache();
        boolean pwPriorityOk = latTracker.getEffectiveVsyncWaitSource()
                == LatencyBreakdownTracker.VsyncWaitSource.PRESENT_WAIT;
        for (String l : warpMetrics.getMetricsLines()) {
            if (l.contains("└ 延迟") && !l.contains("等VSync: §b+14.2ms")) {
                pwPriorityOk = false;
            }
        }
        // 事件驱动硬件清零（模拟熔断/切出硬件观测）：立刻降级到 VBlank 回退 (1.8ms)，且旧纪元 hwEpoch0 写入被拒
        latTracker.clearHardwareScanoutWait();
        boolean staleEpochRejected = !latTracker.recordHardwareScanoutWaitNs(99_000_000L, hwEpoch0)
                && latTracker.getEffectiveVsyncWaitSource() == LatencyBreakdownTracker.VsyncWaitSource.VBLANK_PACER
                && Math.abs(latTracker.getEffectiveVsyncWaitMs() - 1.8) < 1e-6;
        // 新纪元写入恢复硬件通道优先
        long hwEpoch1 = latTracker.getHardwareScanoutEpoch();
        boolean newEpochAccepted = hwEpoch1 > hwEpoch0
                && latTracker.recordHardwareScanoutWaitNs(14_200_000L, hwEpoch1)
                && latTracker.getEffectiveVsyncWaitSource() == LatencyBreakdownTracker.VsyncWaitSource.PRESENT_WAIT
                && Math.abs(latTracker.getEffectiveVsyncWaitMs() - 14.2) < 1e-6;
        pwPriorityOk = pwPriorityOk && staleEpochRejected && newEpochAccepted;

        // 4) 窄列 260~360px 像素宽度预算 + 关闭时间轴单行模式
        boolean narrowBudgetsOk = true;
        int[] warpBudgets = {360, 320, 280, 260};
        for (int b : warpBudgets) {
            warpMetrics.invalidateDisplayCache();
            List<String> lines = warpMetrics.getMetricsLines(b, mcFont);
            boolean foundFps = false;
            boolean foundLat = false;
            for (String l : lines) {
                if (l.contains("120.4 FPS")) {
                    foundFps = true;
                    if (mcFont.applyAsInt(l) > b) {
                        narrowBudgetsOk = false;
                    }
                }
                if (l.contains("└ ")) {
                    foundLat = true;
                    if (mcFont.applyAsInt(l) > b) {
                        narrowBudgetsOk = false;
                    }
                }
            }
            if (!foundFps || !foundLat) {
                narrowBudgetsOk = false;
            }
        }
        boolean prevTimeline = ModConfig.INSTANCE.isTimelineDiagram();
        ModConfig.INSTANCE.setTimelineDiagram(false);
        warpMetrics.invalidateDisplayCache();
        boolean sFps = false;
        boolean sLat = false;
        for (String l : warpMetrics.getMetricsLines()) {
            if (l.contains("120.4 FPS")) sFps = true;
            if (l.contains("└ 延迟")) sLat = true;
        }
        boolean singleModeHasBoth = sFps && sLat;
        ModConfig.INSTANCE.setTimelineDiagram(prevTimeline);

        // 5) 非异步无重投影：严格区分 sleepReturn (PC=25.0ms)、inputSample (视角=24.0ms) 与 worldOrigin (移动/世界=24.6ms，含0.6ms整毫秒截断)
        st.onAsyncReceiverPaused();
        st.recordBypass("off");
        latTracker.reset();
        boolean prevForceSw = ModConfig.INSTANCE.isSoftwareBackendForced();
        ModConfig.INSTANCE.setLatencyBackendMode(ModConfig.LatencyBackendMode.SOFTWARE);
        ReflexScheduler globalSched = io.tythee.ReflexClient.getScheduler();
        globalSched.updateFrameEnvironment(0, 120.0, false, true, false);
        long nonAsyncBase = System.nanoTime();
        GpuTimeCollector nonAsyncCol = new GpuTimeCollector();
        nonAsyncCol.sleepReturnTime = nonAsyncBase;
        nonAsyncCol.inputSampleTime = nonAsyncBase + 1_000_000L;      // T+1.0ms -> 视角 24.0ms (≠ PC 25.0ms)
        nonAsyncCol.viewOriginTime = nonAsyncCol.inputSampleTime;
        nonAsyncCol.worldOriginTime = nonAsyncBase + 400_000L;        // 整毫秒截断早 0.6ms -> 世界/移动 24.6ms
        nonAsyncCol.moveOriginTime = nonAsyncCol.worldOriginTime;
        nonAsyncCol.simulationStartTime = nonAsyncBase + 1_100_000L;
        nonAsyncCol.simulationEndTime = nonAsyncBase + 2_100_000L;
        nonAsyncCol.renderSubmitStartTime = nonAsyncBase + 2_200_000L;
        nonAsyncCol.renderSubmitEndTime = nonAsyncBase + 3_000_000L;
        nonAsyncCol.presentStartTime = nonAsyncBase + 3_050_000L;
        nonAsyncCol.presentEndTime = nonAsyncBase + 3_200_000L;
        nonAsyncCol.startTimeSystem = nonAsyncBase + 3_100_000L;
        nonAsyncCol.endTimeSystem = nonAsyncBase + 25_000_000L;
        nonAsyncCol.targetVBlankNs = 0L;
        warpMetrics.recordFrame(nonAsyncCol, 3_000_000L, 0L, 21_900_000L, 0L, Long.MIN_VALUE, false);
        warpMetrics.invalidateDisplayCache();
        List<String> afterPause = warpMetrics.getMetricsLines();
        boolean asyncHeaderHidden = !st.isAsyncReceiverActive();
        boolean nonAsyncOffOk = false;
        for (String l : afterPause) {
            if (l.contains("Async Warp") || l.contains("[Warp]")) {
                asyncHeaderHidden = false;
            }
            if (l.contains("└ 延迟") && l.contains("视角: §e24.0ms")
                    && l.contains("移动: §e24.6ms§7+1t") && l.contains("世界: §e24.6ms§7+1t")
                    && !l.contains("等VSync")) {
                nonAsyncOffOk = true;
            }
        }
        // 非异步开启 VSync+VBlank 对齐（targetVBlank 比 gpuEnd 晚 2.5ms）-> 展示 等VSync: +2.5ms
        globalSched.updateFrameEnvironment(0, 120.0, false, true, true);
        nonAsyncCol.targetVBlankNs = nonAsyncCol.endTimeSystem + 2_500_000L;
        warpMetrics.recordFrame(nonAsyncCol, 3_000_000L, 0L, 21_900_000L, 0L, Long.MIN_VALUE, false);
        warpMetrics.invalidateDisplayCache();
        boolean nonAsyncVbOk = false;
        for (String l : warpMetrics.getMetricsLines()) {
            if (l.contains("└ 延迟") && l.contains("等VSync: §b+2.5ms")) {
                nonAsyncVbOk = true;
            }
        }
        // 非异步普通 FIFO VSync（无 targetVBlank 且无 present_wait）-> 等VSync: FIFO；开 VRR 自动隐藏
        nonAsyncCol.targetVBlankNs = 0L;
        warpMetrics.recordFrame(nonAsyncCol, 3_000_000L, 0L, 21_900_000L, 0L, Long.MIN_VALUE, false);
        warpMetrics.invalidateDisplayCache();
        boolean nonAsyncFifoOk = false;
        for (String l : warpMetrics.getMetricsLines()) {
            if (l.contains("└ 延迟") && l.contains("等VSync: §7FIFO")) {
                nonAsyncFifoOk = true;
            }
        }
        ModConfig.INSTANCE.setVrrAutoFpsCap(true);
        warpMetrics.invalidateDisplayCache();
        boolean nonAsyncVrrHidesVs = false;
        for (String l : warpMetrics.getMetricsLines()) {
            if (l.contains("└ 延迟") && !l.contains("等VSync")) {
                nonAsyncVrrHidesVs = true;
            }
        }
        ModConfig.INSTANCE.setVrrAutoFpsCap(false);

        // 6) 同步帧尾 6DoF 触顶钳制数学验证：partial=0.7, mspt=50ms, elapsed=35ms -> 移动最多推进 15ms (≠ 视角 35ms)
        long clampedMoveAdvNs = io.tythee.warp.FrameWarpMath.computeEffectiveMoveAdvanceNs(0.7f, 35.0, 50.0f);
        long unclampedMoveAdvNs = io.tythee.warp.FrameWarpMath.computeEffectiveMoveAdvanceNs(0.2f, 20.0, 50.0f);
        long posTimerClk = io.tythee.warp.FrameWarpMath.resolveTimerClockNs(10_500_650_000L, 10_500L);
        long negTimerClk = io.tythee.warp.FrameWarpMath.resolveTimerClockNs(-10_500_350_000L, -10_500L);
        boolean mathOriginOk = Math.abs(clampedMoveAdvNs - 15_000_000L) <= 1_000L
                && Math.abs(unclampedMoveAdvNs - 20_000_000L) <= 1_000L
                && posTimerClk == 10_500_000_000L
                && negTimerClk == -10_501_000_000L;

        // 同步帧尾 6DoF 走真实随帧出厂时间戳：world=40.0ms, 视角在 gpuEnd-2.0ms 现读 SDL (2.0ms), 移动被钳制只推进 15.0ms (25.0ms)
        latTracker.reset();
        st.recordWarpedFrame(true, false, true, false, false, 0,
                0.2f, 0.0f, 0.01f, 35.0, 0.5, 35.0);
        GpuTimeCollector syncWarpCol = new GpuTimeCollector();
        syncWarpCol.sleepReturnTime = nonAsyncBase;
        syncWarpCol.inputSampleTime = nonAsyncBase;
        syncWarpCol.worldOriginTime = nonAsyncBase;
        syncWarpCol.viewOriginTime = nonAsyncBase + 38_000_000L; // SDL 现读点距完工 2.0ms
        syncWarpCol.moveOriginTime = syncWarpCol.worldOriginTime + clampedMoveAdvNs; // 仅推进 15.0ms -> 距完工 25.0ms
        syncWarpCol.renderSubmitStartTime = nonAsyncBase + 1_000_000L;
        syncWarpCol.renderSubmitEndTime = nonAsyncBase + 38_500_000L;
        syncWarpCol.presentEndTime = nonAsyncBase + 39_000_000L;
        syncWarpCol.startTimeSystem = nonAsyncBase + 2_000_000L;
        syncWarpCol.endTimeSystem = nonAsyncBase + 40_000_000L;
        warpMetrics.recordFrame(syncWarpCol, 3_500_000L, 0L, 38_000_000L, 0L, Long.MIN_VALUE, false);
        warpMetrics.invalidateDisplayCache();
        boolean syncWarp6DoFOk = false;
        for (String l : warpMetrics.getMetricsLines()) {
            if (l.contains("└ 延迟") && l.contains("视角: §a2.0ms")
                    && l.contains("移动: §e25.0ms§7+1t") && l.contains("世界: §c40.0ms§7+1t")) {
                syncWarp6DoFOk = true;
            }
        }

        // 6b) ReflexScheduler 真实出厂链验证：startFrame -> afterInputPoll -> recordWorldOriginTime
        //     确认 moveOriginTime 不再被 startFrame/afterInputPoll 提前写死，常规帧移动严格继承 worldOriginTime，
        //     且仅当同步 6DoF (moveAdvanced=true) 时独立覆写；同时验证 30Hz targetVBlankPeriodNs 跨拍精确取余（不回退 60Hz）
        ReflexScheduler chainSched = new ReflexScheduler();
        Field curColField = ReflexScheduler.class.getDeclaredField("currentCollector");
        curColField.setAccessible(true);
        long chainT0 = 80_000_000_000L;
        chainSched.startFrame(chainT0, 0L);
        chainSched.afterInputPoll(chainT0 + 1_000_000L);
        chainSched.recordWorldOriginTime(chainT0 + 400_000L);
        GpuTimeCollector chainCol = (GpuTimeCollector) curColField.get(chainSched);
        boolean chainPreMoveZero = (chainCol != null
                && chainCol.moveOriginTime == 0L
                && chainCol.viewOriginTime == chainT0 + 1_000_000L
                && chainCol.worldOriginTime == chainT0 + 400_000L);
        chainCol.renderSubmitStartTime = chainT0 + 2_000_000L;
        chainCol.renderSubmitEndTime = chainT0 + 3_000_000L;
        chainCol.presentStartTime = chainT0 + 3_050_000L;
        chainCol.presentEndTime = chainT0 + 3_200_000L;
        chainCol.startTimeSystem = chainT0 + 3_100_000L;
        chainCol.endTimeSystem = chainT0 + 25_000_000L;
        // 30Hz (33.333ms) 周期下错过 targetVBlankNs 3.333ms -> 距下一拍严格为 30.0ms（若误用 60Hz 兜底则会算成 13.3ms）
        chainCol.targetVBlankNs = chainCol.endTimeSystem - 3_333_333L;
        chainCol.targetVBlankPeriodNs = 33_333_333L;
        latTracker.reset();
        globalSched.updateFrameEnvironment(0, 0.0, false, true, true);
        warpMetrics.recordFrame(chainCol, 3_000_000L, 0L, 21_900_000L, 0L, Long.MIN_VALUE, false);
        boolean chainReduceOk = chainPreMoveZero
                && Math.abs(latTracker.getSmoothViewMs() - 24.0) < 1e-6
                && Math.abs(latTracker.getSmoothMoveMs() - 24.6) < 1e-6
                && Math.abs(latTracker.getSmoothWorldMs() - 24.6) < 1e-6
                && Math.abs(latTracker.getEffectiveVsyncWaitMs() - 30.0) < 1e-3;
        // 同步 3DoF (moveAdvanced=false) 仅更新 viewOriginTime，不污染 moveOriginTime；6DoF (moveAdvanced=true) 才推进 moveOriginTime
        chainSched.recordSyncWarpProvenance(chainT0 + 23_000_000L, 10_000_000L, false);
        boolean chain3DoFStillInherits = (chainCol.moveOriginTime == 0L
                && chainCol.viewOriginTime == chainT0 + 23_000_000L);
        chainSched.recordSyncWarpProvenance(chainT0 + 23_000_000L, 10_000_000L, true);
        boolean chain6DoFAdvances = (chainCol.moveOriginTime == chainT0 + 10_400_000L);
        boolean chainProvenanceOk = chainReduceOk && chain3DoFStillInherits && chain6DoFAdvances;

        // 7) 原厂报告同域 worldLagNs 换算验证（含 >50ms 真实重卡顿不再被 50ms 截断：视角 18.0ms + worldLag 80.0ms -> 移动/世界 98.0ms）
        st.recordBypass("off");
        latTracker.reset();
        ModConfig.INSTANCE.setLatencyBackendMode(ModConfig.LatencyBackendMode.AUTO);
        NativeFrameTimingReport natRpt = new NativeFrameTimingReport(
                500L, 1_000_000_000L, 1_001_000_000L, 1_002_000_000L,
                1_003_000_000L, 1_005_000_000L, 1_005_500_000L, 1_006_000_000L,
                1_005_200_000L, 1_006_500_000L, 1_006_500_000L, 1_007_000_000L,
                1_007_000_000L, 1_018_000_000L, 0L);
        warpMetrics.recordNativeTimingReport(natRpt, 0L, 800_000L);
        boolean nativeLagSmallOk = Math.abs(latTracker.getSmoothViewMs() - 18.0) < 1e-6
                && Math.abs(latTracker.getSmoothMoveMs() - 18.8) < 1e-6
                && Math.abs(latTracker.getSmoothWorldMs() - 18.8) < 1e-6;
        latTracker.reset();
        warpMetrics.recordNativeTimingReport(natRpt, 0L, 80_000_000L);
        boolean nativeLagLargeOk = Math.abs(latTracker.getSmoothViewMs() - 18.0) < 1e-6
                && Math.abs(latTracker.getSmoothMoveMs() - 98.0) < 1e-6
                && Math.abs(latTracker.getSmoothWorldMs() - 98.0) < 1e-6;
        boolean nativeLagOk = nativeLagSmallOk && nativeLagLargeOk && chainProvenanceOk;

        // 8) 非异步窄列 260~360px 同样不得越界
        boolean nonAsyncNarrowOk = true;
        for (int b : warpBudgets) {
            warpMetrics.invalidateDisplayCache();
            List<String> lines = warpMetrics.getMetricsLines(b, mcFont);
            boolean foundLat = false;
            for (String l : lines) {
                if (l.contains("└ ")) {
                    foundLat = true;
                    if (mcFont.applyAsInt(l) > b) {
                        nonAsyncNarrowOk = false;
                    }
                }
            }
            if (!foundLat) {
                nonAsyncNarrowOk = false;
            }
        }
        globalSched.updateFrameEnvironment(0, 120.0, false, true, false);
        ModConfig.INSTANCE.setVrrAutoFpsCap(prevVrrCap);
        ModConfig.INSTANCE.setLatencyBackendMode(prevForceSw
                ? ModConfig.LatencyBackendMode.SOFTWARE : ModConfig.LatencyBackendMode.AUTO);
        st.recordBypass("off");
        check(String.format(Locale.ROOT,
                        "N9l 统一出厂时间戳与延迟拆解(hdr=%s 6dof=%s 3dof=%s fifo=%s pwPrio=%s log=%s narrow=%s single=%s nonAsync=%s/%s/%s/%s math=%s syncWarp=%s natLag=%s naNarrow=%s)",
                        hasWarpFullLine, hasBreakdown6DoF, hasBreakdown3DoF, hasFifoWaitTag, pwPriorityOk,
                        internalsLatOk, narrowBudgetsOk, singleModeHasBoth,
                        asyncHeaderHidden && nonAsyncOffOk, nonAsyncVbOk, nonAsyncFifoOk, nonAsyncVrrHidesVs,
                        mathOriginOk, syncWarp6DoFOk, nativeLagOk, nonAsyncNarrowOk),
                hasWarpFullLine && hasBreakdown6DoF && hasBreakdown3DoF && hasFifoWaitTag && pwPriorityOk
                        && internalsLatOk && narrowBudgetsOk && singleModeHasBoth
                        && asyncHeaderHidden && nonAsyncOffOk && nonAsyncVbOk && nonAsyncFifoOk
                        && nonAsyncVrrHidesVs && mathOriginOk && syncWarp6DoFOk && nativeLagOk && nonAsyncNarrowOk);

        // N9m: 完整方案重构验证 —— DisplayConsumer 三态纯物理信号（FREE / VRR / FIXED_RATE）+ 消费信号链 + VRR/1:1 PresentMode + bobView 解耦 + 高速飞行连续位移 + 原生切片睡眠
        FrameDeadlinePolicy.DeadlinePlan dPlan = new FrameDeadlinePolicy.DeadlinePlan();
        long rxBeatNow = anchor0 + 1_000_000L;
        FrameDeadlinePolicy.ConsumerSignal dispFixed240 = new FrameDeadlinePolicy.ConsumerSignal();
        io.tythee.DisplayConsumer.resolveSignal(240.0, true, false, false, true, anchor0, period240, dispFixed240);
        FrameDeadlinePolicy.ConsumerSignal dispUnphased120 = new FrameDeadlinePolicy.ConsumerSignal();
        io.tythee.DisplayConsumer.resolveSignal(120.0, true, false, false, false, 0L, 0L, dispUnphased120);
        FrameDeadlinePolicy.ConsumerSignal dispVrr240 = new FrameDeadlinePolicy.ConsumerSignal();
        io.tythee.DisplayConsumer.resolveSignal(240.0, true, true, false, true, anchor0, period240, dispVrr240);
        FrameDeadlinePolicy.ConsumerSignal dispOff = new FrameDeadlinePolicy.ConsumerSignal();
        io.tythee.DisplayConsumer.resolveSignal(240.0, false, false, false, true, anchor0, period240, dispOff);

        // 1) DisplayConsumer 纯物理信号输出 + 纯 Reflex 1（下游消费者 = DisplayConsumer）：
        //    - 固定刷 V-Sync + 时钟 -> FIXED_RATE(anchor>0, "vblank")；1x 与整数分频 120 FPS (2x) 均进 ALIGN_CONSUMER
        //    - 固定刷 V-Sync 无时钟 -> FIXED_RATE(anchor=0, 120Hz)；直连交换链(capUnphased=false)走硬件 FIFO (GPU_ONLY)，
        //      不直连交换链(capUnphased=true)按 120Hz 自限速 (SELF_CAP)
        //    - 重负载 GPU -> GPU_ONLY
        //    - VRR 显示器 -> VRR(raw 240.0Hz，不夹带余量公式)；上游 FrameDeadlinePolicy 自行算出 225.0Hz 走 SELF_CAP
        FrameDeadlinePolicy.resolve(rxBeatNow, dispFixed240, 0.0, true, false, 600_000L, 1_500_000L, dPlan);
        boolean syncVblankOk = dispFixed240.hasFixedPhase()
                && dispUnphased120.isFixedRate() && !dispUnphased120.hasFixedPhase()
                && Math.abs(dispUnphased120.getFixedRateHz() - 120.0) < 0.05
                && dispOff.isFree()
                && dPlan.mode == FrameDeadlinePolicy.DeadlineMode.ALIGN_CONSUMER
                && dPlan.usesConsumerAlignment()
                && dPlan.stepMultiple == 1
                && "vblank".equals(dPlan.debugReason);
        FrameDeadlinePolicy.resolve(rxBeatNow, dispFixed240, 120.0, true, false, 600_000L, 1_500_000L, dPlan);
        syncVblankOk = syncVblankOk
                && dPlan.mode == FrameDeadlinePolicy.DeadlineMode.ALIGN_CONSUMER
                && dPlan.stepMultiple == 2
                && dPlan.stepPeriodNs == period240 * 2L
                && "vblank".equals(dPlan.debugReason);
        FrameDeadlinePolicy.resolve(rxBeatNow, dispUnphased120, 0.0, true, false, 600_000L, 1_500_000L, dPlan);
        syncVblankOk = syncVblankOk && dPlan.mode == FrameDeadlinePolicy.DeadlineMode.GPU_ONLY;
        FrameDeadlinePolicy.resolve(rxBeatNow, dispUnphased120, 0.0, true, true, 600_000L, 1_500_000L, dPlan);
        syncVblankOk = syncVblankOk
                && dPlan.mode == FrameDeadlinePolicy.DeadlineMode.SELF_CAP
                && Math.abs(dPlan.effectiveFpsCap - 120.0) < 0.05;
        FrameDeadlinePolicy.resolve(rxBeatNow, dispFixed240, 0.0, true, false, 1_000_000L, 15_000_000L, dPlan);
        boolean syncHeavyFallbackOk = dPlan.mode == FrameDeadlinePolicy.DeadlineMode.GPU_ONLY
                && !dPlan.usesConsumerAlignment();
        FrameDeadlinePolicy.resolve(rxBeatNow, dispVrr240, 0.0, true, false, 600_000L, 1_500_000L, dPlan);
        boolean syncVrrCapOk = dispVrr240.isVrr()
                && Math.abs(dispVrr240.maxRefreshHz - 240.0) < 1e-6
                && dPlan.mode == FrameDeadlinePolicy.DeadlineMode.SELF_CAP
                && Math.abs(dPlan.effectiveFpsCap - 225.0) < 0.05
                && "fps-cap".equals(dPlan.debugReason);

        // 2) 两级串联物理消费信号链（DisplayConsumer -> AsyncWarpReceiver -> 世界渲染）：
        //    - 接收器在 240Hz VBlank 下锁 120 FPS -> 自身进入 ALIGN_CONSUMER(2x)，向上游暴露 120Hz pre-warp 信号
        FrameDeadlinePolicy.resolve(rxBeatNow, dispFixed240, 120.0, true, false, 250_000L, 500_000L, dPlan);
        long rxNextStart120 = (rxBeatNow + period240 * 2L) - 800_000L;
        FrameDeadlinePolicy.ConsumerSignal rxSig120 =
                FrameDeadlinePolicy.ConsumerSignal.fixedRate(rxNextStart120, dPlan.stepPeriodNs, "pre-warp");
        boolean rxStageDiv2Ok = dPlan.mode == FrameDeadlinePolicy.DeadlineMode.ALIGN_CONSUMER
                && dPlan.stepMultiple == 2
                && dPlan.stepPeriodNs == period240 * 2L;
        //    - 上游世界渲染只认接收器的 120Hz 信号：锁 10 FPS -> 整分频 12x 进 ALIGN_CONSUMER("pre-warp")
        FrameDeadlinePolicy.resolve(rxBeatNow, rxSig120, 10.0, true, true, 1_000_000L, 2_000_000L, dPlan);
        boolean decPreWarp10Ok = rxStageDiv2Ok
                && dPlan.mode == FrameDeadlinePolicy.DeadlineMode.ALIGN_CONSUMER
                && dPlan.stepMultiple == 12
                && dPlan.deadlineAnchorNs == rxNextStart120
                && "pre-warp".equals(dPlan.debugReason);
        //    - 多倍异步 + VRR：接收器自行消化 DisplayConsumer 的 VRR(240Hz)，在出口跑 SELF_CAP@225Hz
        //      并向上游暴露带相位 FIXED_RATE(225Hz, "pre-warp")；冷启动未产拍时暴露 FREE（不把 VRR 泄漏给世界侧）；
        //      而 1:1 透传 + VRR 时，接收器把原始 VRR(240Hz) 原样透传给世界侧，由世界侧策略自行算 225Hz
        FrameDeadlinePolicy.resolve(rxBeatNow, dispVrr240, 240.0, true, false, 250_000L, 500_000L, dPlan);
        long vrrPeriod225 = dPlan.capIntervalNs;
        boolean rxAbsorbsVrrOk = dPlan.mode == FrameDeadlinePolicy.DeadlineMode.SELF_CAP
                && Math.abs(dPlan.effectiveFpsCap - 225.0) < 0.05;
        FrameDeadlinePolicy.ConsumerSignal rxPubVrr225 =
                FrameDeadlinePolicy.ConsumerSignal.fixedRate(rxBeatNow + vrrPeriod225, vrrPeriod225, "pre-warp");
        FrameDeadlinePolicy.ConsumerSignal upMultiVrr = new FrameDeadlinePolicy.ConsumerSignal();
        io.tythee.warp.FrameWarpPacing.resolveReceiverUpstreamSignal(
                rxBeatNow, true, dispVrr240, rxPubVrr225, 800_000L, upMultiVrr);
        FrameDeadlinePolicy.ConsumerSignal upMultiVrrCold = new FrameDeadlinePolicy.ConsumerSignal();
        io.tythee.warp.FrameWarpPacing.resolveReceiverUpstreamSignal(
                rxBeatNow, true, dispVrr240, null, 800_000L, upMultiVrrCold);
        FrameDeadlinePolicy.ConsumerSignal upOneToOneVrr = new FrameDeadlinePolicy.ConsumerSignal();
        io.tythee.warp.FrameWarpPacing.resolveReceiverUpstreamSignal(
                rxBeatNow, false, dispVrr240, null, 800_000L, upOneToOneVrr);
        FrameDeadlinePolicy.ConsumerSignal upOneToOneUnphased = new FrameDeadlinePolicy.ConsumerSignal();
        io.tythee.warp.FrameWarpPacing.resolveReceiverUpstreamSignal(
                rxBeatNow, false, dispUnphased120, null, 800_000L, upOneToOneUnphased);
        FrameDeadlinePolicy.resolve(rxBeatNow, upMultiVrr, 0.0, true, true, 600_000L, 1_200_000L, dPlan);
        boolean decVrrPreWarpOk = rxAbsorbsVrrOk
                && upMultiVrr.hasFixedPhase()
                && upMultiVrrCold.isFree()
                && upOneToOneVrr.isVrr()
                && Math.abs(upOneToOneVrr.maxRefreshHz - 240.0) < 1e-6
                && upOneToOneUnphased.isFixedRate() && !upOneToOneUnphased.hasFixedPhase()
                && dPlan.mode == FrameDeadlinePolicy.DeadlineMode.ALIGN_CONSUMER
                && dPlan.stepMultiple == 1
                && dPlan.deadlineAnchorNs == rxBeatNow + vrrPeriod225;
        FrameDeadlinePolicy.resolve(rxBeatNow, upOneToOneVrr, 0.0, true, true, 600_000L, 1_200_000L, dPlan);
        decVrrPreWarpOk = decVrrPreWarpOk
                && dPlan.mode == FrameDeadlinePolicy.DeadlineMode.SELF_CAP
                && Math.abs(dPlan.effectiveFpsCap - 225.0) < 0.05;
        //    - 接收器在非 V-Sync 下 SELF_CAP@240Hz 并暴露 240Hz 信号 -> 世界锁 60 FPS 命中 4x ALIGN_CONSUMER
        FrameDeadlinePolicy.ConsumerSignal rxSig240 =
                FrameDeadlinePolicy.ConsumerSignal.fixedRate(rxBeatNow + period240, period240, "pre-warp");
        FrameDeadlinePolicy.resolve(rxBeatNow, rxSig240, 60.0, true, true, 1_000_000L, 2_000_000L, dPlan);
        boolean decNonVsyncPreWarpOk = dPlan.mode == FrameDeadlinePolicy.DeadlineMode.ALIGN_CONSUMER
                && dPlan.stepMultiple == 4
                && dPlan.deadlineAnchorNs == rxBeatNow + period240;
        //    - 非整数分频（100 FPS on 240Hz 消费信号）-> 尊重用户显式锁帧，退回 SELF_CAP
        FrameDeadlinePolicy.resolve(rxBeatNow, rxSig240, 100.0, true, true, 1_000_000L, 2_000_000L, dPlan);
        boolean decNonDivFpsCapOk = dPlan.mode == FrameDeadlinePolicy.DeadlineMode.SELF_CAP
                && "fps-cap".equals(dPlan.debugReason);
        //    - 重光影超 0.90T 且用户未设世界上限 -> 退让回纯 GPU_ONLY（绝不切进无锚软件 SELF_CAP）
        FrameDeadlinePolicy.resolve(rxBeatNow, rxSig240, 0.0, true, true, 2_000_000L, 15_000_000L, dPlan);
        boolean decHeavyFallbackOk = dPlan.mode == FrameDeadlinePolicy.DeadlineMode.GPU_ONLY;
        //    - 同步路径（纯 Reflex 1）对齐激活时，configureFrameStartCap 关闭独立软件锁帧定时器但保留跳过原版限帧标记
        ReflexScheduler syncDivSched = new ReflexScheduler();
        Method mCfgCap = ReflexScheduler.class.getDeclaredMethod(
                "configureFrameStartCap", long.class, double.class, boolean.class);
        mCfgCap.setAccessible(true);
        long suppressedCapTarget = (Long) mCfgCap.invoke(syncDivSched, Math.round(1e9 / 120.0), 120.0, true);
        boolean syncSuppressCapOk = suppressedCapTarget == 0L
                && syncDivSched.shouldSkipVanillaFpsLimiter()
                && Math.abs(syncDivSched.getActiveSoftwareFpsCap() - 120.0) < 0.01;
        long suppressedUncapped = (Long) mCfgCap.invoke(syncDivSched, 0L, 0.0, true);
        syncSuppressCapOk = syncSuppressCapOk
                && suppressedUncapped == 0L
                && !syncDivSched.shouldSkipVanillaFpsLimiter()
                && syncDivSched.getActiveSoftwareFpsCap() == 0.0;
        syncVblankOk = syncVblankOk && syncSuppressCapOk;

        // 3) VRR 安全上限（接收器侧无论开/关 V-Sync 均生效）、1:1 vs 多倍异步 PresentMode 区分、10 FPS on 240Hz 分频=24
        double effVrr240 = io.tythee.warp.FrameWarpPacing.resolveEffectiveOutputHz(240, 240.0, true, true);
        double effVrrImm240 = io.tythee.warp.FrameWarpPacing.resolveEffectiveOutputHz(240, 240.0, false, true);
        int div10On240 = io.tythee.warp.FrameWarpPacing.computeVBlankStepDivisor(10.0, period240);
        int pmOneToOneVsOn = io.tythee.warp.FrameWarpPacing.selectPresentModeCode(
                ModConfig.FrameWarpMode.LATE_6DOF, false, true, false, true, true, true, true, true);
        int pmMultiAsyncVsOn = io.tythee.warp.FrameWarpPacing.selectPresentModeCode(
                ModConfig.FrameWarpMode.LATE_6DOF, true, true, false, true, true, true, true, true);
        boolean pacingVrrAnd1to1Ok = Math.abs(effVrr240 - ReflexScheduler.computeVrrSafeFps(240.0)) < 1e-6
                && Math.abs(effVrrImm240 - ReflexScheduler.computeVrrSafeFps(240.0)) < 1e-6
                && effVrr240 < 230.0
                && div10On240 == 24
                && pmOneToOneVsOn == io.tythee.warp.FrameWarpPacing.MODE_FIFO
                && pmMultiAsyncVsOn == io.tythee.warp.FrameWarpPacing.MODE_MAILBOX;

        // 4) 刚体变换代数归一 + 组合 VP 核对（原版与 Iris MixinModelViewBobbing 统一通过）+ 天空无穷远零平移视差 + 显式纪元断连 + 无状态亚毫秒余数
        Class<?> vec2fCls = Class.forName("org.joml.Vector2f");
        Method mFoldPose = mathCls.getMethod("foldLocalViewPose",
                double.class, double.class, double.class,
                mat4fcCls, mat4fcCls, double[].class, mat4fCls);
        Method mReprojDir = mathCls.getMethod("reprojectDirectionUv",
                float.class, float.class, mat4fcCls, mat4fcCls, vec2fCls);
        Method mMatchCombinedVp = mathCls.getMethod("matchesExpectedCombinedVP",
                mat4fcCls, mat4fcCls, mat4fcCls, mat4fCls, float.class);
        Method mSubMsRem = mathCls.getMethod("computeSubMsRemainderNs", long.class, long.class, long.class);
        Method mContDelta = mathCls.getMethod("computeContinuousCameraDeltaOldMinusNew",
                double.class, double.class, double.class,
                double.class, double.class, double.class,
                long.class, long.class, vec3fCls);

        // 4a) 刚体归一代数恒等：baseProj * localPose * viewRot * (X - P_cam) == baseProj * effViewRot * (X - effCamPos)
        Object baseProj = mat4fCls.getConstructor().newInstance();
        mat4fCls.getMethod("setPerspective", float.class, float.class, float.class, float.class, boolean.class)
                .invoke(baseProj, (float) Math.toRadians(70.0), 16.0f / 9.0f, 512.0f, 0.05f, true);
        Object viewRot = mat4fCls.getConstructor().newInstance();
        mathCls.getMethod("buildViewRotationMatrix", float.class, float.class, mat4fCls)
                .invoke(null, 37.5f, -12.0f, viewRot);
        Object localPose = mat4fCls.getConstructor().newInstance();
        mat4fCls.getMethod("translate", float.class, float.class, float.class).invoke(localPose, 0.05f, -0.09f, 0.0f);
        mat4fCls.getMethod("rotateZ", float.class).invoke(localPose, (float) Math.toRadians(2.4f));
        mat4fCls.getMethod("rotateX", float.class).invoke(localPose, (float) Math.toRadians(3.8f));

        double[] effPos = new double[3];
        Object effRot = mat4fCls.getConstructor().newInstance();
        boolean foldedOk = (Boolean) mFoldPose.invoke(null, 120.5, 64.2, -33.7, viewRot, localPose, effPos, effRot);
        // 用任意世界点 X = (128.0, 68.5, -21.0) 验证齐次投影结果严格一致
        Object mDirect = mat4fCls.getConstructor(mat4fcCls).newInstance(baseProj);
        mat4fCls.getMethod("mul", mat4fcCls).invoke(mDirect, localPose);
        mat4fCls.getMethod("mul", mat4fcCls).invoke(mDirect, viewRot);
        Object mFolded = mat4fCls.getConstructor(mat4fcCls).newInstance(baseProj);
        mat4fCls.getMethod("mul", mat4fcCls).invoke(mFolded, effRot);

        Object cDirect = vec4fCls.getConstructor(float.class, float.class, float.class, float.class)
                .newInstance((float) (128.0 - 120.5), (float) (68.5 - 64.2), (float) (-21.0 - (-33.7)), 1.0f);
        vec4fCls.getMethod("mul", mat4fcCls).invoke(cDirect, mDirect);
        Object cFolded = vec4fCls.getConstructor(float.class, float.class, float.class, float.class)
                .newInstance((float) (128.0 - effPos[0]), (float) (68.5 - effPos[1]), (float) (-21.0 - effPos[2]), 1.0f);
        vec4fCls.getMethod("mul", mat4fcCls).invoke(cFolded, mFolded);
        float cdx = vec4fCls.getField("x").getFloat(cDirect) / vec4fCls.getField("w").getFloat(cDirect);
        float cdy = vec4fCls.getField("y").getFloat(cDirect) / vec4fCls.getField("w").getFloat(cDirect);
        float cfx = vec4fCls.getField("x").getFloat(cFolded) / vec4fCls.getField("w").getFloat(cFolded);
        float cfy = vec4fCls.getField("y").getFloat(cFolded) / vec4fCls.getField("w").getFloat(cFolded);
        boolean foldAlgebraOk = foldedOk && Math.abs(cdx - cfx) < 1e-4f && Math.abs(cdy - cfy) < 1e-4f;

        // 4b) 天空无穷远零平移视差不变量：即使旧/新矩阵内含剧烈平移（0.15 格），纯方向重投影 UV 误差仍为 0（修复前 z=0.5 会炸飞半屏）
        Object poseTransOnly = mat4fCls.getConstructor().newInstance();
        mat4fCls.getMethod("translate", float.class, float.class, float.class).invoke(poseTransOnly, 0.08f, -0.15f, 0.0f);
        Object skyOldVP = mat4fCls.getConstructor(mat4fcCls).newInstance(baseProj);
        mat4fCls.getMethod("mul", mat4fcCls).invoke(skyOldVP, viewRot);
        Object skyNewVP = mat4fCls.getConstructor(mat4fcCls).newInstance(baseProj);
        mat4fCls.getMethod("mul", mat4fcCls).invoke(skyNewVP, poseTransOnly);
        mat4fCls.getMethod("mul", mat4fcCls).invoke(skyNewVP, viewRot);
        Object skyInvNewVP = mat4fCls.getConstructor(mat4fcCls).newInstance(skyNewVP);
        mat4fCls.getMethod("invert").invoke(skyInvNewVP);
        Object skyUvOut = vec2fCls.getConstructor().newInstance();
        boolean skyOk = (Boolean) mReprojDir.invoke(null, 0.50f, 0.25f, skyInvNewVP, skyOldVP, skyUvOut);
        float skyUx = vec2fCls.getField("x").getFloat(skyUvOut);
        float skyUy = vec2fCls.getField("y").getFloat(skyUvOut);
        boolean skyZeroParallaxOk = skyOk && Math.abs(skyUx - 0.50f) < 1e-4f && Math.abs(skyUy - 0.25f) < 1e-4f;

        // 4c) 组合 VP 核对：原版 (P_base*M_bob, R_view) 与 Iris MixinModelViewBobbing (P_base, M_bob*R_view) 均匹配，非仿射扭曲拒绝
        Object vanillaFinalProj = mat4fCls.getConstructor(mat4fcCls).newInstance(baseProj);
        mat4fCls.getMethod("mul", mat4fcCls).invoke(vanillaFinalProj, localPose);
        Object irisActualView = mat4fCls.getConstructor(mat4fcCls).newInstance(localPose);
        mat4fCls.getMethod("mul", mat4fcCls).invoke(irisActualView, viewRot);
        Object distortedProj = mat4fCls.getConstructor(mat4fcCls).newInstance(vanillaFinalProj);
        mat4fCls.getMethod("scale", float.class, float.class, float.class).invoke(distortedProj, 1.15f, 1.0f, 1.0f);
        Object vpScratch = mat4fCls.getConstructor().newInstance();
        boolean vpVanillaOk = (Boolean) mMatchCombinedVp.invoke(null, mDirect, vanillaFinalProj, viewRot, vpScratch, 1e-4f);
        boolean vpIrisBobOk = (Boolean) mMatchCombinedVp.invoke(null, mDirect, baseProj, irisActualView, vpScratch, 1e-4f);
        boolean vpDistortReject = !(Boolean) mMatchCombinedVp.invoke(null, mDirect, distortedProj, viewRot, vpScratch, 1e-4f);
        boolean combinedVpOk = vpVanillaOk && vpIrisBobOk && vpDistortReject;

        // 同纪元下任意高速移动/折返全部放行（无黑盒速度阈值），仅显式纪元变更（传送/切维度）阻断
        Object contOut = vec3fCls.getConstructor().newInstance();
        float contDistFastMove = (Float) mContDelta.invoke(null,
                100.0, 64.0, 0.0, 125.5, 64.0, 0.0, 7L, 7L, contOut);
        float contDistEpochMismatch = (Float) mContDelta.invoke(null,
                100.0, 64.0, 0.0, 103.5, 64.0, 0.0, 7L, 8L, contOut);
        boolean continuousDeltaOk = Math.abs(contDistFastMove - 25.5f) < 1e-4f && contDistEpochMismatch == 0.0f;

        // 4d) 无状态亚毫秒余数严格单调且绝不越界外推（彻底消灭停步回弹）
        long remPos = (Long) mSubMsRem.invoke(null, 1_000_420_000L, 1000L, 50_000_000L);
        long remNeg = (Long) mSubMsRem.invoke(null, -1_400_000L, -1L, 50_000_000L);
        long remClamped = (Long) mSubMsRem.invoke(null, 1_080_000_000L, 1000L, 50_000_000L);
        boolean subMsEvalOk = remPos == 420_000L && remNeg == 600_000L && remClamped == 50_000_000L;
        boolean bobInvertibleOk = foldAlgebraOk && skyZeroParallaxOk;

        // 5) 原生切片睡眠与 1:1 异步延迟 PRESENT 标记（NativeLatencyBridge.pollSlicedSleep + startFrameForNativeDecoupled）
        MockNativeHooks slicedHooks = new MockNativeHooks();
        slicedHooks.pendingSlicesRemaining = 1;
        NativeLatencyBridge.register(slicedHooks);
        ModConfig cfgNative = new ModConfig();
        cfgNative.setReflexEnabled(true);
        cfgNative.setLatencyBackendMode(ModConfig.LatencyBackendMode.AUTO);
        ModConfig.INSTANCE = cfgNative;
        ReflexScheduler nativeDecSched = new ReflexScheduler();
        long fidSlice = nativeDecSched.getCurrentFrameId() + 1L;
        long sliceRes1 = NativeLatencyBridge.pollSlicedSleep(fidSlice, 2_000_000L);
        long sliceRes2 = NativeLatencyBridge.pollSlicedSleep(fidSlice, 2_000_000L);
        nativeDecSched.startFrameForNativeDecoupled(System.nanoTime(), sliceRes2);
        long activeFid = nativeDecSched.getCurrentFrameId();
        nativeDecSched.beforeRenderSubmit();
        nativeDecSched.afterRenderSubmit();
        nativeDecSched.endFrameForAsyncWarp(System.nanoTime(), true);
        boolean slicedNativeOk = sliceRes1 == NativeLatencyBridge.SLICE_PENDING
                && sliceRes2 == 3_100_000L
                && activeFid == fidSlice
                && slicedHooks.events.contains("INPUT:" + fidSlice)
                && slicedHooks.events.contains("SUB_END:" + fidSlice)
                && !slicedHooks.events.contains("PRES_END:" + fidSlice);
        NativeLatencyBridge.register(null);
        ModConfig.INSTANCE = cfgDec;

        boolean n9mOk = syncVblankOk && syncHeavyFallbackOk && syncVrrCapOk
                && decPreWarp10Ok && decVrrPreWarpOk && decNonVsyncPreWarpOk && decNonDivFpsCapOk && decHeavyFallbackOk
                && pacingVrrAnd1to1Ok
                && bobInvertibleOk && combinedVpOk && continuousDeltaOk && subMsEvalOk
                && slicedNativeOk;
        check(String.format(Locale.ROOT,
                        "N9m 完整重构套件(policy=%s/%s vrr+1:1=%s fold+sky+vp+epoch+subMs=%s nativeSlice=%s)",
                        syncVblankOk && syncHeavyFallbackOk && syncVrrCapOk,
                        decPreWarp10Ok && decVrrPreWarpOk && decNonVsyncPreWarpOk && decNonDivFpsCapOk && decHeavyFallbackOk,
                        pacingVrrAnd1to1Ok,
                        bobInvertibleOk && combinedVpOk && continuousDeltaOk && subMsEvalOk,
                        slicedNativeOk),
                n9mOk);

        // N9n: 超视场渲染（Overscan）全链路单测 —— 整数边距布局/纹理上限钳制 + 像素保真 FOV/投影还原 + 8°甩镜零离屏 + 信箱/诊断/配置
        Method mOsLayout = mathCls.getMethod("computeOverscanLayout",
                int.class, int.class, int.class, int.class, int[].class);
        Method mOsFov = mathCls.getMethod("computeOverscanFovDeg", float.class, int.class, int.class);
        Method mOsExact = mathCls.getMethod("isOverscanFovExact", float.class, int.class, int.class);
        Method mOsUnscale = mathCls.getMethod("unscaleOverscanProjection",
                mat4fcCls, float.class, float.class, mat4fCls);

        int[] layOff = new int[4];
        mOsLayout.invoke(null, 2560, 1440, 0, 16384, layOff);
        int[] lay20 = new int[4];
        mOsLayout.invoke(null, 2560, 1440, 20, 16384, lay20);
        int[] layClamp = new int[4];
        mOsLayout.invoke(null, 2560, 1440, 40, 3000, layClamp);
        int[] layAtLimit = new int[4];
        mOsLayout.invoke(null, 2560, 1440, 20, 2560, layAtLimit);
        boolean osLayoutOk = layOff[0] == 2560 && layOff[1] == 1440 && layOff[2] == 0 && layOff[3] == 0
                && lay20[0] == 3072 && lay20[1] == 1728 && lay20[2] == 256 && lay20[3] == 144
                && lay20[0] == 2560 + 2 * lay20[2] && lay20[1] == 1440 + 2 * lay20[3]
                && layClamp[0] <= 3000 && layClamp[1] <= 3000 && layClamp[2] > 0 && layClamp[3] > 0
                && layClamp[0] == 2560 + 2 * layClamp[2] && layClamp[1] == 1440 + 2 * layClamp[3]
                && layAtLimit[0] == 2560 && layAtLimit[1] == 1440 && layAtLimit[2] == 0 && layAtLimit[3] == 0;

        float fov70Os = (Float) mOsFov.invoke(null, 70.0f, 1440, 1728);
        boolean fov70Exact = (Boolean) mOsExact.invoke(null, 70.0f, 1440, 1728);
        double expectedTan = Math.tan(Math.toRadians(35.0)) * (1728.0 / 1440.0);
        double actualTan = Math.tan(Math.toRadians(fov70Os * 0.5));
        float fov168Os = (Float) mOsFov.invoke(null, 168.0f, 1440, 2016);
        boolean fov168Exact = (Boolean) mOsExact.invoke(null, 168.0f, 1440, 2016);
        boolean osFovOk = Math.abs(actualTan - expectedTan) < 1e-4
                && fov70Exact
                && Math.abs(fov168Os - 170.0f) < 1e-4f
                && !fov168Exact;

        // 投影矩阵精确还原 + 静止帧中心裁切映射到整数像素边距 + 8° 甩镜左边缘仍留在超视场画幅内（零离屏）
        Object pNom = mat4fCls.getConstructor().newInstance();
        mat4fCls.getMethod("setPerspective", float.class, float.class, float.class, float.class, boolean.class)
                .invoke(pNom, (float) Math.toRadians(70.0), 2560.0f / 1440.0f, 512.0f, 0.05f, true);
        Object pOs = mat4fCls.getConstructor().newInstance();
        mat4fCls.getMethod("setPerspective", float.class, float.class, float.class, float.class, boolean.class)
                .invoke(pOs, (float) Math.toRadians(fov70Os), 3072.0f / 1728.0f, 512.0f, 0.05f, true);
        Object pRestored = mat4fCls.getConstructor().newInstance();
        mOsUnscale.invoke(null, pOs, 3072.0f / 2560.0f, 1728.0f / 1440.0f, pRestored);
        boolean osUnscaleOk = (Boolean) mMatchCombinedVp.invoke(null, pNom, pRestored, identMat, vpScratch, 1e-4f);

        // 70° 16:9 水平半视场 51.22°，+20% 超视场扩至 56.20°（单侧余量 ~4.98°）：
        // 验证同一 4° 左转：无超视场时左边缘离屏 (u < 0)，开启 +20% 超视场时完整落在外圈边距内 (0 < u < marginU)
        Object osView0 = mat4fCls.getConstructor().newInstance();
        mathCls.getMethod("buildViewRotationMatrix", float.class, float.class, mat4fCls).invoke(null, 0.0f, 0.0f, osView0);
        Object osViewTurn4 = mat4fCls.getConstructor().newInstance();
        mathCls.getMethod("buildViewRotationMatrix", float.class, float.class, mat4fCls).invoke(null, -4.0f, 0.0f, osViewTurn4);

        Object osOldVP = mat4fCls.getConstructor(mat4fcCls).newInstance(pOs);
        mat4fCls.getMethod("mul", mat4fcCls).invoke(osOldVP, osView0);
        Object osNomVP = mat4fCls.getConstructor(mat4fcCls).newInstance(pNom);
        mat4fCls.getMethod("mul", mat4fcCls).invoke(osNomVP, osView0);
        Object osInvNomVP = mat4fCls.getConstructor(mat4fcCls).newInstance(osNomVP);
        mat4fCls.getMethod("invert").invoke(osInvNomVP);
        Object osTurnVP = mat4fCls.getConstructor(mat4fcCls).newInstance(pNom);
        mat4fCls.getMethod("mul", mat4fcCls).invoke(osTurnVP, osViewTurn4);
        Object osInvTurnVP = mat4fCls.getConstructor(mat4fcCls).newInstance(osTurnVP);
        mat4fCls.getMethod("invert").invoke(osInvTurnVP);

        Object uvTL = vec2fCls.getConstructor().newInstance();
        Object uvBR = vec2fCls.getConstructor().newInstance();
        Object uvEdgeNoOs = vec2fCls.getConstructor().newInstance();
        Object uvEdgeTurn = vec2fCls.getConstructor().newInstance();
        boolean tlOk = (Boolean) mReprojDir.invoke(null, 0.0f, 0.0f, osInvNomVP, osOldVP, uvTL);
        boolean brOk = (Boolean) mReprojDir.invoke(null, 1.0f, 1.0f, osInvNomVP, osOldVP, uvBR);
        boolean noOsTurnOk = (Boolean) mReprojDir.invoke(null, 0.0f, 0.5f, osInvTurnVP, osNomVP, uvEdgeNoOs);
        boolean turnOk = (Boolean) mReprojDir.invoke(null, 0.0f, 0.5f, osInvTurnVP, osOldVP, uvEdgeTurn);
        float expMarginU = 256.0f / 3072.0f;
        float expMarginV = 144.0f / 1728.0f;
        float noOsEdgeU = vec2fCls.getField("x").getFloat(uvEdgeNoOs);
        float turnEdgeU = vec2fCls.getField("x").getFloat(uvEdgeTurn);
        boolean osGeomOk = tlOk && brOk && !noOsTurnOk && turnOk
                && Math.abs(vec2fCls.getField("x").getFloat(uvTL) - expMarginU) < 1e-4f
                && Math.abs(vec2fCls.getField("y").getFloat(uvTL) - expMarginV) < 1e-4f
                && Math.abs(vec2fCls.getField("x").getFloat(uvBR) - (1.0f - expMarginU)) < 1e-4f
                && Math.abs(vec2fCls.getField("y").getFloat(uvBR) - (1.0f - expMarginV)) < 1e-4f
                && noOsEdgeU < 0.0f
                && turnEdgeU > 0.0f && turnEdgeU < expMarginU;

        // FrameMailbox 超视场槽位元数据往返 + FrameWarpState 徽章/Internals + ModConfig 钳制/严格解析
        Method mCommitFull = mailboxCls.getMethod("commitWriteSlot",
                long.class, long.class, long.class, long.class,
                int.class, int.class, int.class, int.class, int.class, int.class, int.class, boolean.class,
                boolean.class, boolean.class, boolean.class, boolean.class, boolean.class, boolean.class,
                double.class, double.class, double.class, float.class, float.class,
                mat4fcCls, mat4fcCls, mat4fcCls, mat4fcCls, mat4fcCls, mat4fcCls, Object.class);
        Object mbOs = mailboxCls.getConstructor().newInstance();
        int osW0 = (Integer) mAcqWrite.invoke(mbOs, 0L);
        mCommitFull.invoke(mbOs,
                1L, 100L, ts0, 3L,
                3072, 1728, 2560, 1440, 256, 144, 20, true,
                true, true, false, true, false, true,
                0.0, 64.0, 0.0, 0.0f, 0.0f,
                pNom, osView0, osOldVP, osInvNomVP, osNomVP, osInvNomVP, worldToken);
        Object osPair = pairCls.getConstructor().newInstance();
        boolean osPairOk = (Boolean) mAcqPair.invoke(mbOs, 100L, osPair);
        Object osSlot = pairCls.getField("current").get(osPair);
        boolean osMailboxOk = osW0 >= 0 && osPairOk && osSlot != null
                && osSlot.getClass().getField("width").getInt(osSlot) == 3072
                && osSlot.getClass().getField("height").getInt(osSlot) == 1728
                && osSlot.getClass().getField("dstWidth").getInt(osSlot) == 2560
                && osSlot.getClass().getField("dstHeight").getInt(osSlot) == 1440
                && osSlot.getClass().getField("marginX").getInt(osSlot) == 256
                && osSlot.getClass().getField("marginY").getInt(osSlot) == 144
                && osSlot.getClass().getField("overscanPercent").getInt(osSlot) == 20
                && osSlot.getClass().getField("exactCenterCrop").getBoolean(osSlot);
        mRelPair.invoke(mbOs);

        st.clearFault();
        st.recordAsyncPresent(true, true, true, true, false,
                120, io.tythee.warp.FrameWarpPacing.MODE_MAILBOX, true, true, true, 20,
                0.5f, 0.0f, 0.02f, 0.12, 10.0, 120.0);
        String osBadge = st.getBadgeForF3();
        String osSuffix = st.getInternalsSuffix();
        st.recordBypass("off");

        ModConfig cfgOs = new ModConfig();
        cfgOs.setFrameWarpOverscanPercent(-5);
        int osClampLow = cfgOs.getFrameWarpOverscanPercent();
        cfgOs.setFrameWarpOverscanPercent(99);
        int osClampHigh = cfgOs.getFrameWarpOverscanPercent();
        ModConfig parsedOs = ModConfig.parseJsonStrict("{\"frameWarpOverscanPercent\":15}");
        boolean osConfigAndStateOk = osClampLow == 0 && osClampHigh == 40
                && parsedOs != null && parsedOs.getFrameWarpOverscanPercent() == 15
                && parsedOs.toLogString().contains("frameWarpOverscan=15%")
                && parsedOs.toShortLogString().contains("os:15%")
                && "Async Warp 6DoF+Iris+OS20% @120 VSync".equals(osBadge)
                && osSuffix != null && osSuffix.contains("os:20%");

        check(String.format(Locale.ROOT,
                        "N9n 超视场渲染(layout=%dx%d+%d/%d fov=%.1f° unscale=%s turnEdgeU=%.3f mb=%s badge=%s)",
                        lay20[0], lay20[1], lay20[2], lay20[3], fov70Os, osUnscaleOk, turnEdgeU, osMailboxOk, osBadge),
                osLayoutOk && osFovOk && osUnscaleOk && osGeomOk && osMailboxOk && osConfigAndStateOk);

        // N9o: 模块化重构验证 —— WarpComputeRecorder std140 UBO 448B 精确偏移编码 + 标志位打包 + OverscanManager 帧尾清理隔离
        Class<?> recCls = Class.forName("io.tythee.warp.WarpComputeRecorder");
        Method mPackFlags = recCls.getDeclaredMethod("packFlags",
                boolean.class, boolean.class, boolean.class, boolean.class, boolean.class, boolean.class);
        mPackFlags.setAccessible(true);
        int flagsAll = (Integer) mPackFlags.invoke(null, true, true, false, true, true, true);
        int flagsNoHistMask = (Integer) mPackFlags.invoke(null, false, true, true, false, false, true);

        Method mUboAlloc = memUtilCls.getMethod("nmemAlloc", long.class);
        Method mUboFree = memUtilCls.getMethod("nmemFree", long.class);
        Method mUboBuf = memUtilCls.getMethod("memByteBuffer", long.class, int.class);
        Method mWriteUbo = recCls.getDeclaredMethod("writeWarpParamsUbo",
                long.class,
                int.class, int.class, int.class, int.class, int.class, int.class, int.class,
                mat4fcCls, mat4fcCls, mat4fcCls, mat4fcCls, mat4fcCls, mat4fcCls,
                Class.forName("org.joml.Vector3fc"), Class.forName("org.joml.Vector3fc"));
        mWriteUbo.setAccessible(true);

        long uboAddr = (Long) mUboAlloc.invoke(null, 512L);
        boolean uboLayoutOk = false;
        try {
            Object dPos = vec3fCls.getConstructor(float.class, float.class, float.class).newInstance(1.25f, -0.5f, 2.75f);
            Object hPos = vec3fCls.getConstructor(float.class, float.class, float.class).newInstance(-0.25f, 0.75f, -1.5f);
            mWriteUbo.invoke(null, uboAddr,
                    2560, 1440, 3072, 1728, 256, 144, flagsAll,
                    osInvNomVP, osNomVP, osInvTurnVP, osOldVP, osInvNomVP, osOldVP, dPos, hPos);
            java.nio.ByteBuffer bb = (java.nio.ByteBuffer) mUboBuf.invoke(null, uboAddr, 448);
            uboLayoutOk = Math.abs(bb.getFloat(384) - 1.25f) < 1e-6f
                    && Math.abs(bb.getFloat(388) + 0.5f) < 1e-6f
                    && Math.abs(bb.getFloat(392) - 2.75f) < 1e-6f
                    && Math.abs(bb.getFloat(400) + 0.25f) < 1e-6f
                    && Math.abs(bb.getFloat(404) - 0.75f) < 1e-6f
                    && Math.abs(bb.getFloat(408) + 1.5f) < 1e-6f
                    && bb.getInt(416) == 2560
                    && bb.getInt(420) == 1440
                    && bb.getInt(424) == flagsAll
                    && bb.getInt(428) == 0
                    && bb.getInt(432) == 3072
                    && bb.getInt(436) == 1728
                    && bb.getInt(440) == 256
                    && bb.getInt(444) == 144;
        } finally {
            mUboFree.invoke(null, uboAddr);
        }

        // OverscanManager 帧尾 clear() 后状态归零，避免残留到非 Warp 帧
        Class<?> osMgrCls = Class.forName("io.tythee.warp.OverscanManager");
        java.lang.reflect.Constructor<?> osMgrCtor = osMgrCls.getDeclaredConstructor();
        osMgrCtor.setAccessible(true);
        Object osMgr = osMgrCtor.newInstance();
        Field fPlanned = osMgrCls.getDeclaredField("plannedThisFrame");
        Field fDispW = osMgrCls.getDeclaredField("displayW");
        Field fWorldW = osMgrCls.getDeclaredField("worldW");
        fPlanned.setAccessible(true);
        fDispW.setAccessible(true);
        fWorldW.setAccessible(true);
        fPlanned.setBoolean(osMgr, true);
        fDispW.setInt(osMgr, 2560);
        fWorldW.setInt(osMgr, 3072);
        Method mDesiredW = osMgrCls.getDeclaredMethod("getDesiredMainTargetWidth", boolean.class, int.class);
        mDesiredW.setAccessible(true);
        int wEligible = (Integer) mDesiredW.invoke(osMgr, true, 2560);
        int wNotEligible = (Integer) mDesiredW.invoke(osMgr, false, 2560);
        Method mOsClear = osMgrCls.getDeclaredMethod("clear");
        mOsClear.setAccessible(true);
        mOsClear.invoke(osMgr);
        int wAfterClear = (Integer) mDesiredW.invoke(osMgr, true, 2560);
        boolean osMgrOk = wEligible == 3072 && wNotEligible == 2560 && wAfterClear == 2560;

        check(String.format(Locale.ROOT,
                        "N9o 共享录制器 UBO(448B=%s flags=%d/%d) + OverscanManager 清理隔离(%d->%d/%d)",
                        uboLayoutOk, flagsAll, flagsNoHistMask, wEligible, wNotEligible, wAfterClear),
                uboLayoutOk && flagsAll == (1 | 2 | 8 | 16 | 32) && flagsNoHistMask == (2 | 4) && osMgrOk);

        // N9p: 超视场贴近 maxTextureSize 上限时的横纵等比保护 + FrameWarpState OOM 自动降级 F3/Internals 反馈
        int[] limitLayout = new int[4];
        mOsLayout.invoke(null, 7680, 2160, 20, 8192, limitLayout);
        double limScaleX = (double) limitLayout[0] / 7680.0;
        double limScaleY = (double) limitLayout[1] / 2160.0;
        double limEdgeErrPx = Math.abs(limitLayout[0] - 7680.0 * limScaleY) / (2.0 * Math.max(1.0, limScaleY));
        boolean limitUniformOk = limitLayout[0] <= 8192 && limitLayout[1] <= 8192
                && limitLayout[2] > 0 && limitLayout[3] > 0
                && Math.abs(limScaleX - limScaleY) < 0.002
                && limEdgeErrPx < 0.55;

        st.clearFault();
        st.setOverscanOomDegraded(3584, 2016);
        st.recordAsyncPresent(true, true, true, false, false,
                240, 1, true, true, true, 0,
                0.0f, 0.0f, 0.0f, 0.12, 12.0, 240.0);
        String oomNotice = st.getStatusNoticeForF3();
        String oomInternals = st.getInternalsSuffix();
        st.clearOverscanOomDegraded();
        String clearedNotice = st.getStatusNoticeForF3();
        String clearedInternals = st.getInternalsSuffix();
        boolean oomStateOk = oomNotice != null && oomNotice.contains("3584x2016")
                && oomInternals != null && oomInternals.contains("os:oom-off")
                && clearedNotice == null
                && clearedInternals != null && !clearedInternals.contains("os:oom-off");

        check(String.format(Locale.ROOT,
                        "N9p 超视场上限等比保护(%dx%d edgeErr=%.2fpx) + OOM降级F3反馈(ok=%s)",
                        limitLayout[0], limitLayout[1], limEdgeErrPx, oomStateOk),
                limitUniformOk && oomStateOk);
    }

    /** 近似 MC 默认字体宽度（忽略 § 颜色码，ASCII=6px，空格=4px，窄符号=2px，方块=6px，中文=9px）。 */
    private static int approxMcFontWidth(String s) {
        if (s == null) return 0;
        int w = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '§' && i + 1 < s.length()) {
                i++;
                continue;
            }
            if (c == ' ') w += 4;
            else if (c == '.' || c == ':' || c == '|' || c == 'i' || c == 'l' || c == '!') w += 2;
            else if (c == '│' || c == '├' || c == '└' || c == '─') w += 6;
            else if (c == '░' || c == '█' || c == '▒') w += 6;
            else if (c < 128) w += 6;
            else w += 9;
        }
        return w;
    }

    private static String stripColor(String s) {
        return s == null ? "" : s.replaceAll("§.", "");
    }

    private static void check(String what, boolean ok) {
        System.out.println("   [" + (ok ? "PASS" : "FAIL") + "] " + what);
        if (!ok) {
            failures++;
        }
    }

    private static final class MockNativeHooks implements NativeLatencyBridge.Hooks {
        boolean ready = true;
        boolean nativeFpsCapActive = false;
        long lastSleepFrameId = -1L;
        int pendingSlicesRemaining = 0;
        String notice = null;
        final List<String> events = new ArrayList<>();

        @Override public boolean isNativeReady() { return ready; }
        @Override public boolean isNativeFpsCapActive() { return nativeFpsCapActive; }
        @Override public long sleep(long frameId) { lastSleepFrameId = frameId; return 4_200_000L; }
        @Override public long pollSlicedSleep(long frameId, long sliceTimeoutNs) {
            lastSleepFrameId = frameId;
            if (pendingSlicesRemaining > 0) {
                pendingSlicesRemaining--;
                return NativeLatencyBridge.SLICE_PENDING;
            }
            return 3_100_000L;
        }
        @Override public void markInputSample(long frameId) { events.add("INPUT:" + frameId); }
        @Override public void markSimulationStart(long frameId) { events.add("SIM_START:" + frameId); }
        @Override public void markSimulationEnd(long frameId) { events.add("SIM_END:" + frameId); }
        @Override public void markRenderSubmitStart(long frameId) { events.add("SUB_START:" + frameId); }
        @Override public void markRenderSubmitEnd(long frameId) { events.add("SUB_END:" + frameId); }
        @Override public void markPresentStart(long frameId) { events.add("PRES_START:" + frameId); }
        @Override public void markPresentEnd(long frameId) { events.add("PRES_END:" + frameId); }
        @Override public NativeFrameTimingReport pollLatestTimingReport() { return null; }
        @Override public void onConfigChanged() {}
        @Override public String getActiveBackendLabel() { return "NV Reflex"; }
        @Override public String getStatusNoticeForF3() { return notice; }
        @Override public String getInternalsTag() { return "backend:native[NV Reflex]"; }
    }
}