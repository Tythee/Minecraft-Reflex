import io.tythee.GpuTimeCollector;
import io.tythee.NativeFrameTimingReport;
import io.tythee.NativeLatencyBridge;
import io.tythee.PresentWaitPolicy;
import io.tythee.ReflexMetrics;
import io.tythee.ReflexScheduler;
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

        // N5c: parkOvershootNs 单位为纳秒（1.5ms 实睡 -> +0.5ms 过冲 -> 自旋阈值 1.5ms），且极端抢占被钳制
        Method mRecordPark = ReflexScheduler.class.getDeclaredMethod("recordParkElapsedNs", long.class);
        Method mSpinThreshold = ReflexScheduler.class.getDeclaredMethod("getSpinThresholdNs");
        mRecordPark.setAccessible(true);
        mSpinThreshold.setAccessible(true);
        mRecordPark.invoke(s, 1_500_000L);
        long threshold1 = (Long) mSpinThreshold.invoke(s);
        check("N5c park 实睡 1.5ms => 自旋阈值 1.50ms (修复前误除以 1e6 退化为 1.00ms, 实得 " + (threshold1 / 1e6) + "ms)",
                threshold1 == 1_500_000L);
        for (int i = 0; i < 40; i++) {
            mRecordPark.invoke(s, 200_000_000L);
        }
        long thresholdCapped = (Long) mSpinThreshold.invoke(s);
        check("N5d 连续 200ms OS 抢占被钳制在 <= 17.0ms 以内 (实得 " + (thresholdCapped / 1e6) + "ms)",
                thresholdCapped <= 17_000_000L);

        // N5e: ModConfig 手动休眠偏置允许超出 ±5ms 范围
        ModConfig cfg = new ModConfig();
        cfg.setManualSleepOffsetMs(-12.5);
        boolean negOk = cfg.getManualSleepOffsetMs() == -12.5 && cfg.getManualSleepOffsetNs() == -12_500_000L;
        cfg.setManualSleepOffsetMs(15.0);
        boolean posOk = cfg.getManualSleepOffsetMs() == 15.0 && cfg.getManualSleepOffsetNs() == 15_000_000L;
        check("N5e ModConfig 支持超出 ±5ms 的手动休眠偏置 (-12.5ms / +15.0ms)", negOk && posOk);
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
        String notice = null;
        final List<String> events = new ArrayList<>();

        @Override public boolean isNativeReady() { return ready; }
        @Override public boolean isNativeFpsCapActive() { return nativeFpsCapActive; }
        @Override public long sleep(long frameId) { lastSleepFrameId = frameId; return 4_200_000L; }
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