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
 *   - 若多显示器下 DWM 主屏刷新率与当前游戏窗口所在显示器刷新率偏差超过 3%（且 > 2Hz），
 *     判定为副屏异频场景并拒绝误用主屏相位，避免锁错刷新率。</p>
 */
public final class DisplayVBlankClock {
    // DWM_TIMING_INFO 采用 #include <pshpack1.h> 1 字节紧凑对齐（x64 / x86 布局一致，总长 292 字节）
    private static final int DWM_TIMING_INFO_SIZE = 292;
    private static final int OFFSET_QPC_REFRESH_PERIOD = 12;
    private static final int OFFSET_QPC_VBLANK = 28;

    private static volatile boolean initialized = false;
    private static volatile boolean available = false;

    //? if gte_1_13 {
    private static SharedLibrary dwmapiLib = null;
    private static SharedLibrary kernel32Lib = null;
    private static long fnDwmGetCompositionTimingInfo = 0L;
    private static long fnQueryPerformanceCounter = 0L;
    private static long qpcFreq = 0L;
    private static long dwmInfoBuf = 0L;
    private static long qpcNowBuf = 0L;
    //?}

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
     * <p>调用方仅在单渲染线程调用（复用了静态本地缓冲区，避免每帧分配堆/原生内存）。</p>
     *
     * @param expectedRefreshHz    当前游戏窗口所在显示器的刷新率（Hz，<=0 表示未知）
     * @param outAnchorAndPeriodNs 长度至少为 2 的输出数组：[0] = VBlank 时刻（{@link System#nanoTime()} 域），[1] = 刷新周期（ns）
     * @return true 表示采样有效且与当前窗口刷新率匹配；false 表示不可用或不匹配
     */
    public static boolean sample(double expectedRefreshHz, long[] outAnchorAndPeriodNs) {
        if (outAnchorAndPeriodNs == null || outAnchorAndPeriodNs.length < 2) {
            return false;
        }
        ensureInitialized();
        if (!available) {
            return false;
        }
        //? if gte_1_13 {
        try {
            MemoryUtil.memPutInt(dwmInfoBuf, DWM_TIMING_INFO_SIZE);
            long tBefore = System.nanoTime();
            int qpcOk = JNI.callPI(qpcNowBuf, fnQueryPerformanceCounter);
            long tAfter = System.nanoTime();
            if (qpcOk == 0) {
                return false;
            }
            int hr = JNI.callPPI(0L, dwmInfoBuf, fnDwmGetCompositionTimingInfo);
            if (hr != 0) {
                return false;
            }
            long qpcNow = MemoryUtil.memGetLong(qpcNowBuf);
            long qpcPeriod = MemoryUtil.memGetLong(dwmInfoBuf + OFFSET_QPC_REFRESH_PERIOD);
            long qpcVBlank = MemoryUtil.memGetLong(dwmInfoBuf + OFFSET_QPC_VBLANK);
            if (qpcPeriod <= 0L || qpcVBlank <= 0L || qpcFreq <= 0L) {
                return false;
            }

            double dwmHz = (double) qpcFreq / (double) qpcPeriod;
            if (dwmHz < 20.0 || dwmHz > 1000.0) {
                return false;
            }
            // 多屏异频安全门：若游戏窗口所在屏幕的刷新率与 DWM 主屏相差超过 3%（且 >2Hz），拒绝误用主屏相位
            if (expectedRefreshHz > 1.0 && !Double.isNaN(expectedRefreshHz) && !Double.isInfinite(expectedRefreshHz)) {
                double toleranceHz = Math.max(2.0, expectedRefreshHz * 0.03);
                if (Math.abs(dwmHz - expectedRefreshHz) > toleranceHz) {
                    return false;
                }
            }

            long periodNs = Math.round((double) qpcPeriod * 1_000_000_000.0 / (double) qpcFreq);
            if (periodNs < 1_000_000L || periodNs > 50_000_000L) {
                return false;
            }
            long deltaQpc = qpcVBlank - qpcNow;
            // 异常陈旧或过远的时间戳（超过 4 个刷新周期）视为无效
            if (Math.abs(deltaQpc) > qpcPeriod * 4L) {
                return false;
            }
            long deltaNs = Math.round((double) deltaQpc * 1_000_000_000.0 / (double) qpcFreq);
            long nanoMid = tBefore + ((tAfter - tBefore) >>> 1);
            outAnchorAndPeriodNs[0] = nanoMid + deltaNs;
            outAnchorAndPeriodNs[1] = periodNs;
            return true;
        } catch (Throwable ignored) {
            return false;
        }
        //?} else {
        /*return false;
        *///?}
    }
}
