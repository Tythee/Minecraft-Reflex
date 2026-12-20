package io.tythee;

//? if gte_1_13 {
import org.lwjgl.system.APIUtil;
import org.lwjgl.system.JNI;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.SharedLibrary;
//?}

/**
 * 零阻塞显示器 VBlank 硬件时钟源。
 *
 * <p>在 Windows 10/11 上通过 LWJGL 3 轻量调用 {@code dwmapi.dll!DwmGetCompositionTimingInfo}
 * 与 {@code kernel32.dll!QueryPerformanceCounter}，以亚微秒开销（实测 < 1 us/次，零堆分配）获取：
 *   1) 与 {@link System#nanoTime()} 同一单调时钟域（QPC）的精确 VBlank 相位锚点；
 *   2) 真实硬件刷新周期（例如 240.0096Hz / 59.94Hz，无整数截断漂移）。</p>
 *
 * <p>跨平台与多屏兜底：
 *   - 非 Windows 平台（Linux / macOS）或旧版 LWJGL 2 环境自动静默不可用，由上层优雅回退；
 *   - DWM {@code DwmGetCompositionTimingInfo(NULL, ...)} 仅汇报系统主显示器的 VBlank 相位与刷新周期，
 *     必须结合窗口系统（SDL3 / GLFW）提供的「窗口是否位于主显示器」显式门禁，
 *     在同频副屏与异频副屏场景下均拒绝误用主屏相位；刷新率一致性校验仅作双保险兜底。</p>
 */
public final class DisplayVBlankClock {
    // DWM_TIMING_INFO 采用 #include <pshpack1.h> 1 字节紧凑对齐（x64 / x86 布局一致，总长 292 字节）
    private static final int DWM_TIMING_INFO_SIZE = 292;
    private static final int OFFSET_QPC_REFRESH_PERIOD = 12;
    private static final int OFFSET_QPC_VBLANK = 28;

    private static final Object SAMPLE_LOCK = new Object();
    private static volatile boolean initialized = false;
    private static volatile boolean available = false;
    private static final AnchorCache ANCHOR_CACHE = new AnchorCache();

    //? if gte_1_13 {
    private static SharedLibrary dwmapiLib = null;
    private static SharedLibrary kernel32Lib = null;
    private static long fnDwmGetCompositionTimingInfo = 0L;
    private static long fnQueryPerformanceCounter = 0L;
    private static long qpcFreq = 0L;
    private static long dwmInfoBuf = 0L;
    private static long qpcNowBuf = 0L;
    //?}

    /**
     * VBlank 相位锚点缓存与模周期续推器（纯 Java 8，可无头单测）。
     *
     * <p>解决 Windows Vulkan DirectFlip / 独占全屏下 DWM 暂停更新 {@code qpcVBlank} 导致超过 500ms 后
     * VBlank 时钟间歇失效的问题：
     * <ul>
     *   <li>每当 DWM 返回新鲜 {@code qpcVBlank} 时立刻重锚 {@code (anchorNs, periodNs)}；</li>
     *   <li>当 DWM 暂停更新 {@code qpcVBlank} 但刷新周期不变且满足多屏刷新率安全门时，
     *       沿用上次有效锚点按 {@code floorDiv(now - anchor, period)} 无漂移模周期续推到当前时刻附近；</li>
     *   <li>仅在显示器刷新率切换（周期变化 > 1%）或窗口移至异频副屏时失效重置。</li>
     * </ul></p>
     */
    public static final class AnchorCache {
        /** 判定 DWM qpcVBlank 属于"新鲜实测"的最大滞后阈值（500ms 或 4 个刷新周期取大值）。 */
        public static final long FRESH_STALENESS_FLOOR_NS = 500_000_000L;
        /** 冷启动首次尚无锚点时，允许接受稍旧 DWM 锚点建仓的最大窗口（10s）。 */
        public static final long COLD_SEED_MAX_STALENESS_NS = 10_000_000_000L;

        private long cachedAnchorNs = 0L;
        private long cachedPeriodNs = 0L;
        private boolean hasAnchor = false;

        public void reset() {
            cachedAnchorNs = 0L;
            cachedPeriodNs = 0L;
            hasAnchor = false;
        }

        public boolean hasAnchor() {
            return hasAnchor;
        }

        public static boolean matchesExpectedRefresh(double measuredHz, double expectedRefreshHz) {
            if (measuredHz < 20.0 || measuredHz > 1000.0 || Double.isNaN(measuredHz) || Double.isInfinite(measuredHz)) {
                return false;
            }
            if (expectedRefreshHz > 1.0 && !Double.isNaN(expectedRefreshHz) && !Double.isInfinite(expectedRefreshHz)) {
                double toleranceHz = Math.max(2.0, expectedRefreshHz * 0.03);
                return Math.abs(measuredHz - expectedRefreshHz) <= toleranceHz;
            }
            return true;
        }

        /** 将任意历史锚点按严格整数倍周期折叠至 {@code (nowNs - periodNs, nowNs]} 区间。 */
        public static long extrapolateAnchorNear(long anchorNs, long periodNs, long nowNs) {
            long steps = Math.floorDiv(nowNs - anchorNs, periodNs);
            return anchorNs + steps * periodNs;
        }

        /**
         * 消费一次 DWM 原始观测并输出当前有效 {@code [anchorNs, periodNs]}。
         *
         * @param nowNs                {@link System#nanoTime()} 当前单调时刻
         * @param rawAnchorNs          由 DWM {@code qpcVBlank} 换算到 {@code nanoTime()} 域的原始锚点
         * @param periodNs             DWM 报告的硬件刷新周期（ns）
         * @param expectedRefreshHz    当前窗口所在显示器刷新率（Hz，<=0 表示未知）
         * @param outAnchorAndPeriodNs 输出缓冲（长度 >= 2）
         * @return true 表示输出有效（新鲜实测或无缝续推）；false 表示刷新率不匹配或时钟无效
         */
        public boolean resolve(
                long nowNs,
                long rawAnchorNs,
                long periodNs,
                double expectedRefreshHz,
                long[] outAnchorAndPeriodNs) {
            return resolve(nowNs, rawAnchorNs, periodNs, expectedRefreshHz, true, outAnchorAndPeriodNs);
        }

        public boolean resolve(
                long nowNs,
                long rawAnchorNs,
                long periodNs,
                double expectedRefreshHz,
                boolean onPrimaryMonitor,
                long[] outAnchorAndPeriodNs) {
            if (!onPrimaryMonitor) {
                reset();
                return false;
            }
            if (outAnchorAndPeriodNs == null || outAnchorAndPeriodNs.length < 2) {
                return false;
            }
            if (periodNs < 1_000_000L || periodNs > 50_000_000L) {
                return false;
            }
            double dwmHz = 1_000_000_000.0 / (double) periodNs;
            if (!matchesExpectedRefresh(dwmHz, expectedRefreshHz)) {
                reset();
                return false;
            }

            // 刷新率切换检测（周期相对变化 > 1%）：立即清掉旧锚点，防止沿用旧刷新率网格
            if (hasAnchor && Math.abs(periodNs - cachedPeriodNs) > Math.max(50_000L, cachedPeriodNs / 100L)) {
                reset();
            }

            long freshLimitNs = Math.max(periodNs * 4L, FRESH_STALENESS_FLOOR_NS);
            long stalenessNs = Math.abs(rawAnchorNs - nowNs);
            if (stalenessNs <= freshLimitNs) {
                cachedAnchorNs = rawAnchorNs;
                cachedPeriodNs = periodNs;
                hasAnchor = true;
                outAnchorAndPeriodNs[0] = rawAnchorNs;
                outAnchorAndPeriodNs[1] = periodNs;
                return true;
            }

            // DirectFlip / 独占全屏下 DWM 暂停推进 qpcVBlank：沿用有效缓存锚点模周期续推
            if (hasAnchor) {
                cachedPeriodNs = periodNs;
                long extrapolated = extrapolateAnchorNear(cachedAnchorNs, cachedPeriodNs, nowNs);
                cachedAnchorNs = extrapolated;
                outAnchorAndPeriodNs[0] = extrapolated;
                outAnchorAndPeriodNs[1] = cachedPeriodNs;
                return true;
            }

            // 冷启动直入全屏：若 DWM 末次合成锚点仍在 10s 内，先借其相位建仓，待 DWM 恢复后自动重锚
            if (stalenessNs <= COLD_SEED_MAX_STALENESS_NS) {
                long extrapolated = extrapolateAnchorNear(rawAnchorNs, periodNs, nowNs);
                cachedAnchorNs = extrapolated;
                cachedPeriodNs = periodNs;
                hasAnchor = true;
                outAnchorAndPeriodNs[0] = extrapolated;
                outAnchorAndPeriodNs[1] = periodNs;
                return true;
            }

            return false;
        }

        /** DWM API 偶发返回错误时，若已有匹配当前窗口刷新率的有效缓存，则平滑续推而非瞬间掉锁。 */
        public boolean extrapolateCachedOnly(long nowNs, double expectedRefreshHz, long[] outAnchorAndPeriodNs) {
            return extrapolateCachedOnly(nowNs, expectedRefreshHz, true, outAnchorAndPeriodNs);
        }

        public boolean extrapolateCachedOnly(
                long nowNs,
                double expectedRefreshHz,
                boolean onPrimaryMonitor,
                long[] outAnchorAndPeriodNs) {
            if (!onPrimaryMonitor) {
                reset();
                return false;
            }
            if (!hasAnchor || cachedPeriodNs <= 0L || outAnchorAndPeriodNs == null || outAnchorAndPeriodNs.length < 2) {
                return false;
            }
            double cachedHz = 1_000_000_000.0 / (double) cachedPeriodNs;
            if (!matchesExpectedRefresh(cachedHz, expectedRefreshHz)) {
                reset();
                return false;
            }
            long extrapolated = extrapolateAnchorNear(cachedAnchorNs, cachedPeriodNs, nowNs);
            cachedAnchorNs = extrapolated;
            outAnchorAndPeriodNs[0] = extrapolated;
            outAnchorAndPeriodNs[1] = cachedPeriodNs;
            return true;
        }
    }

    private DisplayVBlankClock() {
    }

    private static void ensureInitialized() {
        if (initialized) {
            return;
        }
        synchronized (DisplayVBlankClock.class) {
            if (initialized) {
                return;
            }
            //? if gte_1_13 {
            try {
                String os = System.getProperty("os.name", "");
                if (os.regionMatches(true, 0, "Windows", 0, 7)) {
                    kernel32Lib = APIUtil.apiCreateLibrary("kernel32");
                    long fnQpf = kernel32Lib.getFunctionAddress("QueryPerformanceFrequency");
                    long fnQpc = kernel32Lib.getFunctionAddress("QueryPerformanceCounter");
                    dwmapiLib = APIUtil.apiCreateLibrary("dwmapi");
                    long fnDwm = dwmapiLib.getFunctionAddress("DwmGetCompositionTimingInfo");
                    if (fnQpf != 0L && fnQpc != 0L && fnDwm != 0L) {
                        long freqBuf = MemoryUtil.nmemCalloc(1, 8);
                        try {
                            int ok = JNI.callPI(freqBuf, fnQpf);
                            long freq = (ok != 0) ? MemoryUtil.memGetLong(freqBuf) : 0L;
                            if (freq > 0L) {
                                qpcFreq = freq;
                                fnQueryPerformanceCounter = fnQpc;
                                fnDwmGetCompositionTimingInfo = fnDwm;
                                dwmInfoBuf = MemoryUtil.nmemCalloc(1, DWM_TIMING_INFO_SIZE);
                                qpcNowBuf = MemoryUtil.nmemCalloc(1, 8);
                                MemoryUtil.memPutInt(dwmInfoBuf, DWM_TIMING_INFO_SIZE);
                                // 冒烟校验一次，确保桌面合成器开启且结构体大小被系统认可
                                int hr = JNI.callPPI(0L, dwmInfoBuf, fnDwmGetCompositionTimingInfo);
                                if (hr == 0 && MemoryUtil.memGetLong(dwmInfoBuf + OFFSET_QPC_REFRESH_PERIOD) > 0L) {
                                    available = true;
                                }
                            }
                        } finally {
                            MemoryUtil.nmemFree(freqBuf);
                        }
                    }
                }
            } catch (Throwable ignored) {
                available = false;
            }
            //?}
            initialized = true;
        }
    }

    public static boolean isAvailable() {
        ensureInitialized();
        return available;
    }

    /**
     * 采样当前硬件 VBlank 相位锚点与精确刷新周期（写入 {@code outAnchorAndPeriodNs[0..1]}）。
     *
     * <p>通过轻量互斥锁保护静态本地缓冲区，支持渲染主线程与异步重投影接收器安全并发调用（单次 < 1 us，零堆分配）。</p>
     *
     * @param expectedRefreshHz    当前游戏窗口所在显示器的刷新率（Hz，<=0 表示未知）
     * @param outAnchorAndPeriodNs 长度至少为 2 的输出数组：[0] = VBlank 时刻（{@link System#nanoTime()} 域），[1] = 刷新周期（ns）
     * @return true 表示采样有效且与当前窗口刷新率匹配；false 表示不可用或不匹配
     */
    public static boolean sample(double expectedRefreshHz, long[] outAnchorAndPeriodNs) {
        return sample(expectedRefreshHz, true, outAnchorAndPeriodNs);
    }

    /**
     * 采样当前硬件 VBlank 相位锚点与精确刷新周期（写入 {@code outAnchorAndPeriodNs[0..1]}）。
     *
     * @param expectedRefreshHz    当前游戏窗口所在显示器的刷新率（Hz，<=0 表示未知）
     * @param onPrimaryMonitor     当前游戏窗口是否位于系统主显示器（由 SDL3/GLFW 显式判定；为 false 时立即拒用主屏 DWM 相位）
     * @param outAnchorAndPeriodNs 长度至少为 2 的输出数组：[0] = VBlank 时刻（{@link System#nanoTime()} 域），[1] = 刷新周期（ns）
     * @return true 表示采样有效、位于主显示器且与当前窗口刷新率匹配；false 表示不可用、位于副屏或不匹配
     */
    public static boolean sample(double expectedRefreshHz, boolean onPrimaryMonitor, long[] outAnchorAndPeriodNs) {
        if (!onPrimaryMonitor) {
            synchronized (SAMPLE_LOCK) {
                ANCHOR_CACHE.reset();
            }
            return false;
        }
        if (outAnchorAndPeriodNs == null || outAnchorAndPeriodNs.length < 2) {
            return false;
        }
        ensureInitialized();
        if (!available) {
            return false;
        }
        //? if gte_1_13 {
        synchronized (SAMPLE_LOCK) {
            try {
                MemoryUtil.memPutInt(dwmInfoBuf, DWM_TIMING_INFO_SIZE);
                long tBefore = System.nanoTime();
                int qpcOk = JNI.callPI(qpcNowBuf, fnQueryPerformanceCounter);
                long tAfter = System.nanoTime();
                if (qpcOk == 0) {
                    return ANCHOR_CACHE.extrapolateCachedOnly(tAfter, expectedRefreshHz, true, outAnchorAndPeriodNs);
                }
                int hr = JNI.callPPI(0L, dwmInfoBuf, fnDwmGetCompositionTimingInfo);
                if (hr != 0) {
                    return ANCHOR_CACHE.extrapolateCachedOnly(tAfter, expectedRefreshHz, true, outAnchorAndPeriodNs);
                }
                long qpcNow = MemoryUtil.memGetLong(qpcNowBuf);
                long qpcPeriod = MemoryUtil.memGetLong(dwmInfoBuf + OFFSET_QPC_REFRESH_PERIOD);
                long qpcVBlank = MemoryUtil.memGetLong(dwmInfoBuf + OFFSET_QPC_VBLANK);
                long nanoMid = tBefore + ((tAfter - tBefore) >>> 1);
                if (qpcPeriod <= 0L || qpcVBlank <= 0L || qpcFreq <= 0L) {
                    return ANCHOR_CACHE.extrapolateCachedOnly(nanoMid, expectedRefreshHz, true, outAnchorAndPeriodNs);
                }

                long periodNs = Math.round((double) qpcPeriod * 1_000_000_000.0 / (double) qpcFreq);
                long deltaQpc = qpcVBlank - qpcNow;
                long deltaNs = Math.round((double) deltaQpc * 1_000_000_000.0 / (double) qpcFreq);
                long rawAnchorNs = nanoMid + deltaNs;
                return ANCHOR_CACHE.resolve(nanoMid, rawAnchorNs, periodNs, expectedRefreshHz, true, outAnchorAndPeriodNs);
            } catch (Throwable ignored) {
                return false;
            }
        }
        //?} else {
        /*return false;
        *///?}
    }
}
