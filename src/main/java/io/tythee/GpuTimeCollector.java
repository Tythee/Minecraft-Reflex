package io.tythee;

import static io.tythee.ReflexClient.LOGGER;

//? if gte_26_2 {
//? if gte_26_3 {
/*import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
*///?}
//? if !gte_26_3 {
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.DeviceInfo;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.GpuQueryPool;
//?}
import com.mojang.blaze3d.systems.RenderSystem;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.OptionalLong;

public class GpuTimeCollector {
    public long frameId = 0;
    public long sleepReturnTime;
    /** INPUT_SAMPLE: 输入轮询完成的时刻。26+ 由 pollEvents 之后的注入点写入; pre-26 等于 sleepReturnTime。 */
    public long inputSampleTime;
    /** SIMULATION_START: Minecraft.tick() 入口时刻; 该帧未 tick(菜单/加载)时为 0。 */
    public long simulationStartTime;
    /** SIMULATION_END: Minecraft.tick() 返回时刻; 该帧未 tick 时为 0。 */
    public long simulationEndTime;
    public long renderSubmitStartTime;
    public long renderSubmitEndTime;
    public long presentStartTime;
    public long presentEndTime;
    public long sleepDurationNs;
    /** 本帧等待决策时对"GPU 何时空闲"的预测值(系统时钟), 用于事后核对投影误差; 仅诊断用。 */
    public Long projectedGpuFinishNs = null;
    /** 本帧是否真的执行过一次对齐(sleep 拿到过正目标)。false 时 AlignErr 无意义。 */
    public boolean alignmentPerformed = false;

    public Long startTimeSystem = null;
    public Long endTimeSystem = null;
    public long clockOffset = 0;
    public Long startTimeGpu = null;
    public Long endTimeGpu = null;

    public boolean startQueryInserted = false;
    public boolean endQueryInserted = false;
    public boolean isReady = false;

    private static GpuQueryPool queryPool = null;
    private static boolean loggedInit = false;
    private static MethodHandle getTimestampNowHandle = null;
    private static long cachedOffset26 = 0;
    private static long lastCalibrateNs26 = 0;
    private static int nextCollectorId = 0;

    private final int slotId;
    private final int startSlot;
    private final int endSlot;

    static {
        try {
            Method m = GpuDevice.class.getDeclaredMethod("getTimestampNow");
            m.setAccessible(true);
            getTimestampNowHandle = MethodHandles.lookup().unreflect(m);
        } catch (Throwable ignored) {
        }
    }

    public static synchronized void ensureInitialized() {
        if (queryPool == null) {
            GpuDevice device = RenderSystem.tryGetDevice();
            if (device != null) {
                queryPool = device.createTimestampQueryPool(64);
                if (!loggedInit) {
                    loggedInit = true;
                    DeviceInfo info = device.getDeviceInfo();
                    LOGGER.info("[Reflex] Initialized on MC {} | Backend: {} | TimestampPeriod: {}ns | TimerPool: OK",
                            ReflexClient.MINECRAFT,
                            info.backendName(),
                            info.timestampPeriod());
                }
            }
        }
    }

    public static long getGpuToSystemOffset26(GpuDevice device) {
        long now = System.nanoTime();
        if (now - lastCalibrateNs26 >= 1_000_000_000L || lastCalibrateNs26 == 0) {
            float period = device.getDeviceInfo().timestampPeriod();
            try {
                if (getTimestampNowHandle != null) {
                    long rawGpu = (long) getTimestampNowHandle.invoke(device);
                    long gpuNs = (period == 1.0f) ? rawGpu : Math.round(rawGpu * (double) period);
                    cachedOffset26 = System.nanoTime() - gpuNs;
                    lastCalibrateNs26 = now;
                    return cachedOffset26;
                }
            } catch (Throwable ignored) {
            }
            if (device.getDeviceInfo().backendName().contains("OpenGL")) {
                long[] t = new long[1];
                org.lwjgl.opengl.GL33C.glGetInteger64v(org.lwjgl.opengl.GL33C.GL_TIMESTAMP, t);
                long gpuNs = (period == 1.0f) ? t[0] : Math.round(t[0] * (double) period);
                cachedOffset26 = System.nanoTime() - gpuNs;
                lastCalibrateNs26 = now;
                return cachedOffset26;
            }
        }
        return cachedOffset26;
    }

    // 26+ 由 DeviceInfo.timestampPeriod() 直接给出换算系数, 不需要运行时标定。
    // 这里保留同名方法只为让诊断行(ReflexScheduler)在三个分支上都能编译;
    // 返回值直接反映驱动上报的 period, 便于横向对比。
    public static String tickScaleDebug() {
        try {
            GpuDevice device = RenderSystem.tryGetDevice();
            if (device != null) {
                return String.format(java.util.Locale.ROOT, "%.6f(driver)",
                        (double) device.getDeviceInfo().timestampPeriod());
            }
        } catch (Throwable ignored) {
        }
        return "n/a";
    }

    public GpuTimeCollector() {
        this.slotId = (nextCollectorId++) % 32;
        this.startSlot = this.slotId * 2;
        this.endSlot = this.slotId * 2 + 1;
    }

    public void startQueryInsert() {
        ensureInitialized();
        if (queryPool != null) {
            GpuDevice device = RenderSystem.tryGetDevice();
            if (device != null) {
                CommandEncoder encoder = device.createCommandEncoder();
                encoder.writeTimestamp(queryPool, startSlot);
                startQueryInserted = true;
            }
        }
    }

    public void endQueryInsert() {
        if (!startQueryInserted || queryPool == null) {
            return;
        }
        GpuDevice device = RenderSystem.tryGetDevice();
        if (device != null) {
            CommandEncoder encoder = device.createCommandEncoder();
            encoder.writeTimestamp(queryPool, endSlot);
            endQueryInserted = true;
        }
    }

    public boolean checkQuery() {
        if (!startQueryInserted || queryPool == null) {
            return false;
        }
        if (isReady) {
            return true;
        }

        GpuDevice device = RenderSystem.tryGetDevice();
        if (device == null) {
            return false;
        }
        float period = device.getDeviceInfo().timestampPeriod();

        // 1. Independently fetch start timestamp
        if (startTimeSystem == null) {
            OptionalLong startVal = queryPool.getValue(startSlot);
            if (startVal.isPresent()) {
                long rawStart = startVal.getAsLong();
                startTimeGpu = (period == 1.0f) ? rawStart : Math.round(rawStart * (double) period);
                long offset = getGpuToSystemOffset26(device);
                if (offset == 0) {
                    offset = sleepReturnTime - startTimeGpu;
                }
                this.clockOffset = offset;
                startTimeSystem = startTimeGpu + offset;
            }
        }

        // 2. Independently fetch end timestamp
        if (endQueryInserted && endTimeSystem == null) {
            OptionalLong endVal = queryPool.getValue(endSlot);
            if (endVal.isPresent()) {
                long rawEnd = endVal.getAsLong();
                endTimeGpu = (period == 1.0f) ? rawEnd : Math.round(rawEnd * (double) period);
                long offset = (this.clockOffset != 0) ? this.clockOffset : getGpuToSystemOffset26(device);
                this.clockOffset = offset;
                endTimeSystem = endTimeGpu + offset;
                if (startTimeSystem == null) {
                    startTimeSystem = Math.max(0, endTimeSystem - 15_000_000L);
                }
                isReady = true;
                return true;
            }
        }

        return isReady;
    }

    public void reset() {
        startTimeSystem = null;
        endTimeSystem = null;
        startTimeGpu = null;
        endTimeGpu = null;
        startQueryInserted = false;
        endQueryInserted = false;
        isReady = false;
        sleepDurationNs = 0;
        frameId = 0;
        sleepReturnTime = 0;
        presentEndTime = 0;
        inputSampleTime = 0;
        simulationStartTime = 0;
        simulationEndTime = 0;
        renderSubmitStartTime = 0;
        renderSubmitEndTime = 0;
        presentStartTime = 0;
        clockOffset = 0;
        projectedGpuFinishNs = null;
        alignmentPerformed = false;
    }
}
//?} elif gte_1_13 {
/*import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GL33C;

import java.util.Locale;

import io.tythee.config.ModConfig;

// GL_TRUE 恒为 1; 用 LWJGL 常量可避开 blaze3d 在 1.21.5 把 GlConst 从
// com.mojang.blaze3d.platform 搬到 com.mojang.blaze3d.opengl 的包名变化。
import static org.lwjgl.opengl.GL11.GL_TRUE;

public class GpuTimeCollector {
    public long frameId = 0;
    public long sleepReturnTime;
    // INPUT_SAMPLE: 输入轮询完成的时刻。26+ 由 pollEvents 之后的注入点写入; pre-26 等于 sleepReturnTime。
    public long inputSampleTime;
    // SIMULATION_START: Minecraft.tick() 入口时刻; 该帧未 tick(菜单/加载)时为 0。
    public long simulationStartTime;
    // SIMULATION_END: Minecraft.tick() 返回时刻; 该帧未 tick 时为 0。
    public long simulationEndTime;
    public long renderSubmitStartTime;
    public long renderSubmitEndTime;
    public long presentStartTime;
    public long presentEndTime;
    public long sleepDurationNs;
    // 本帧等待决策时对"GPU 何时空闲"的预测值(系统时钟), 用于事后核对投影误差; 仅诊断用。
    public Long projectedGpuFinishNs = null;
    // 本帧是否真的执行过一次对齐(sleep 拿到过正目标)。false 时 AlignErr 无意义。
    public boolean alignmentPerformed = false;

    public Long startTimeSystem = null;
    public Long endTimeSystem = null;
    public long clockOffset = 0;
    public Long startTimeGpu = null;
    public Long endTimeGpu = null;

    public Integer startTimeQuery = null;
    public Integer endTimeQuery = null;

    public boolean startQueryInserted = false;
    public boolean endQueryInserted = false;
    public boolean isReady = false;

    private static long cachedOffset = 0;
    private static long lastCalibrateNs = 0;

    // ===== tick→纳秒 换算系数(机会式标定) =====
    //
    // 问题: GL_TIMESTAMP 返回的是 GPU 计数器的原始 tick, 不是纳秒。tick 频率因厂商而异:
    //   - NVIDIA / Intel: 1 tick = 1ns (period=1.0), 直接当纳秒是恒等变换, 所以该缺陷长期隐形
    //   - AMD Radeon (含 APU): 计数器约 2GHz, 1 tick = 0.5ns
    // 若一律按 1.0 处理, 换算出的绝对时刻会以墙钟 2 倍速前进, 误差无界累积。
    // 实测证据(#22): age 从 -91s 漂到 -181s, 每 30 秒墙钟恰好漂移约 30 秒, 比值 1.000。
    //
    // GL 规范不暴露 timestampPeriod(Vulkan/WebGPU 才有), Mojang 的 DeviceInfo 也要 26+ 才有,
    // 所以 1.13~1.21.11 只能自己测。
    //
    // 标定方法: 复用每秒一次的 offset 重标点 —— 记下相邻两次读 GPU 计数器时的
    // (tick, nanoTime) 对, 两点即可解出斜率。不额外插入 glFinish/sleep, 对帧时间零开销;
    // 两点间隔约 1 秒, 量化误差可忽略。
    private static double tickToNanos = 1.0;      // 默认 1.0(即 NVIDIA/Intel 的行为)
    private static boolean tickScaleCalibrated = false;
    private static long calibTickA = 0, calibNsA = 0;
    private static long calibTickB = 0, calibNsB = 0;

    // 标定一次 tick→ns 斜率; 数据不足或结果离谱时保持默认 1.0。
    private static void calibrateTickScale(long rawTick, long nanoTime) {
        calibTickB = calibTickA;
        calibNsB = calibNsA;
        calibTickA = rawTick;
        calibNsA = nanoTime;
        if (calibTickB == 0 || calibTickA == calibTickB) {
            return;
        }
        long dTick = calibTickA - calibTickB;
        long dNs = calibNsA - calibNsB;
        if (dTick <= 0 || dNs <= 0) {
            return;   // 计数器回绕 / 数据异常
        }
        double scale = (double) dNs / (double) dTick;
        // 合理性: 常见显卡 tick 在 0.25ns(4GHz) ~ 1ns(1GHz) 之间。留宽到 [0.1, 10] 以容忍
        // 低于 1GHz 的计数器; 超出说明采样点被污染, 宁可保留旧值。
        if (scale < 0.1 || scale > 10.0) {
            return;
        }
        tickToNanos = scale;
        tickScaleCalibrated = true;
    }

    // 把原始 tick 换算成纳秒(按已标定的斜率)。
    private static long tickToNs(long rawTick) {
        if (tickToNanos == 1.0) {
            return rawTick;
        }
        return Math.round(rawTick * tickToNanos);
    }

    // 诊断用: 当前 tick→ns 斜率与是否已标定。
    public static String tickScaleDebug() {
        return String.format(Locale.ROOT, "%.6f%s", tickToNanos,
                tickScaleCalibrated ? "" : "(default)");
    }

    public static long getGpuToSystemOffset() {
        long now = System.nanoTime();
        if (now - lastCalibrateNs >= 1_000_000_000L || lastCalibrateNs == 0) {
            long[] t = new long[1];
            GL33C.glGetInteger64v(GL33C.GL_TIMESTAMP, t);
            // 先标定斜率, 再做偏移换算(顺序无关, 但斜率会立即影响本次 offset)
            calibrateTickScale(t[0], now);
            cachedOffset = System.nanoTime() - tickToNs(t[0]);
            lastCalibrateNs = now;
            logRawTickDiagnostic(t[0], now);
        }
        return cachedOffset;
    }

    // ===== 原始时间戳诊断(#22 定位用) =====
    //
    // 目的: 区分两种截然不同的病因 ——
    //   A) rawTick 在正常增长, 只是"每秒涨多少"与 nanoTime 不成比例  => 纯换算系数问题, 标定可救
    //   B) rawTick 增长极慢 / 不增长 / 跳变                       => 驱动的时间域根本不与 GPU 时钟同步, 必须放弃绝对时刻
    // 只看 age 分不出来(两种都会表现为 age 漂移), 所以必须把 rawTick 与 nanoTime 并排打出来。
    //
    // 输出频率: 每秒一次(与 offset 重标同频), 且只在诊断日志开启时打, 避免刷屏生产日志。
    private static long dbgLastRawTick = 0;
    private static long dbgLastNs = 0;

    private static void logRawTickDiagnostic(long rawTick, long now) {
        if (!ModConfig.INSTANCE.isEnableDiagnosticLogging()) {
            return;
        }
        long dTick = (dbgLastRawTick == 0) ? 0 : (rawTick - dbgLastRawTick);
        long dNs = (dbgLastNs == 0) ? 0 : (now - dbgLastNs);
        // 每秒 nanoTime 应前进约 1e9; 若 dTick 与之严重不成比例, 即上面情形 A/B
        String ratio = (dNs > 0 && dTick > 0)
                ? String.format(Locale.ROOT, "%.4f", (double) dNs / (double) dTick)
                : "n/a";
        LOGGER.info("[Reflex GPURaw] rawTick={} nowNs={} | dTick={} dNs={} | nsPerTick={} (期望 1.0=1GHz, 0.5=2GHz) | tickScale={} offset={}ms",
                rawTick, now, dTick, dNs, ratio, tickScaleDebug(),
                String.format(Locale.ROOT, "%.2f", cachedOffset / 1_000_000.0));
        dbgLastRawTick = rawTick;
        dbgLastNs = now;
    }

    public GpuTimeCollector() {
    }

    public void startQueryInsert() {
        startTimeQuery = GL32C.glGenQueries();
        GL33C.glQueryCounter(startTimeQuery, GL33C.GL_TIMESTAMP);
        startQueryInserted = true;
    }

    public void endQueryInsert() {
        if (!startQueryInserted) {
            return;
        }
        endTimeQuery = GL32C.glGenQueries();
        GL33C.glQueryCounter(endTimeQuery, GL33C.GL_TIMESTAMP);
        endQueryInserted = true;
    }

    public boolean checkQuery() {
        if (!startQueryInserted) {
            return false;
        }
        if (isReady) {
            return true;
        }

        // 1. Independently fetch start timestamp
        if (startTimeSystem == null && startTimeQuery != null) {
            if (GL33C.glGetQueryObjecti64(startTimeQuery, GL33C.GL_QUERY_RESULT_AVAILABLE) == GL_TRUE) {
                // 原始 tick 必须按标定斜率换算成纳秒, 不能直接当 ns 用(见 tickToNanos 的说明)
                startTimeGpu = tickToNs(GL33C.glGetQueryObjecti64(startTimeQuery, GL33C.GL_QUERY_RESULT));
                GL32C.glDeleteQueries(startTimeQuery);
                startTimeQuery = null;

                long offset = getGpuToSystemOffset();
                this.clockOffset = offset;
                startTimeSystem = startTimeGpu + offset;
            }
        }

        // 2. Independently fetch end timestamp
        if (endQueryInserted && endTimeSystem == null && endTimeQuery != null) {
            if (GL33C.glGetQueryObjecti64(endTimeQuery, GL33C.GL_QUERY_RESULT_AVAILABLE) == GL_TRUE) {
                endTimeGpu = tickToNs(GL33C.glGetQueryObjecti64(endTimeQuery, GL33C.GL_QUERY_RESULT));
                GL32C.glDeleteQueries(endTimeQuery);
                endTimeQuery = null;

                long offset = (this.clockOffset != 0) ? this.clockOffset : getGpuToSystemOffset();
                this.clockOffset = offset;
                endTimeSystem = endTimeGpu + offset;
                if (startTimeSystem == null) {
                    startTimeSystem = Math.max(0, endTimeSystem - 15_000_000L);
                }
                isReady = true;
                return true;
            }
        }

        return isReady;
    }

    public void reset() {
        if (startTimeQuery != null) {
            GL32C.glDeleteQueries(startTimeQuery);
            startTimeQuery = null;
        }
        if (endTimeQuery != null) {
            GL32C.glDeleteQueries(endTimeQuery);
            endTimeQuery = null;
        }
        startTimeSystem = null;
        endTimeSystem = null;
        startTimeGpu = null;
        endTimeGpu = null;
        startQueryInserted = false;
        endQueryInserted = false;
        isReady = false;
        sleepDurationNs = 0;
        frameId = 0;
        sleepReturnTime = 0;
        presentEndTime = 0;
        inputSampleTime = 0;
        simulationStartTime = 0;
        simulationEndTime = 0;
        renderSubmitStartTime = 0;
        renderSubmitEndTime = 0;
        presentStartTime = 0;
        clockOffset = 0;
        projectedGpuFinishNs = null;
        alignmentPerformed = false;
    }
}
*///?} else {
/*// ===== 1.13 之前(1.12.2 及更早): Forge + MCP 映射 + LWJGL2, 硬件计时走 ARB_timer_query =====
// 与上面 LWJGL3 分支同构, 只换 API; 对外字段与方法名保持一致,
// 因此 ReflexScheduler / ReflexMetrics 一行都不用改。
import org.lwjgl.opengl.ARBTimerQuery;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GLContext;

import java.util.Locale;

public class GpuTimeCollector {
    public long frameId = 0;
    public long sleepReturnTime;
    public long inputSampleTime;
    public long simulationStartTime;
    public long simulationEndTime;
    public long renderSubmitStartTime;
    public long renderSubmitEndTime;
    public long presentStartTime;
    public long presentEndTime;
    public long sleepDurationNs;
    public Long projectedGpuFinishNs = null;
    public boolean alignmentPerformed = false;

    public Long startTimeSystem = null;
    public Long endTimeSystem = null;
    public long clockOffset = 0;
    public Long startTimeGpu = null;
    public Long endTimeGpu = null;

    public Integer startTimeQuery = null;
    public Integer endTimeQuery = null;

    public boolean startQueryInserted = false;
    public boolean endQueryInserted = false;
    public boolean isReady = false;

    private static Boolean supported = null;
    private static long cachedOffset = 0;
    private static long lastCalibrateNs = 0;
    private static int clockQuery = -1;
    private static boolean loggedWarn = false;

    // 1.12.2 及更早(LWJGL2)的 tick→ns 换算, 与 LWJGL3 分支同构:
    // AMD 的 ARB_timer_query 同样是 2GHz 计数器, 不换算照样会以 2 倍速漂移。
    private static double tickToNanos1712 = 1.0;
    private static boolean tickScaleCalibrated1712 = false;
    private static long calibTickA1712 = 0, calibNsA1712 = 0;
    private static long calibTickB1712 = 0, calibNsB1712 = 0;

    private static void calibrateTickScale1712(long rawTick, long nanoTime) {
        calibTickB1712 = calibTickA1712;
        calibNsB1712 = calibNsA1712;
        calibTickA1712 = rawTick;
        calibNsA1712 = nanoTime;
        if (calibTickB1712 == 0 || calibTickA1712 == calibTickB1712) {
            return;
        }
        long dTick = calibTickA1712 - calibTickB1712;
        long dNs = calibNsA1712 - calibNsB1712;
        if (dTick <= 0 || dNs <= 0) {
            return;
        }
        double scale = (double) dNs / (double) dTick;
        if (scale < 0.1 || scale > 10.0) {
            return;
        }
        tickToNanos1712 = scale;
        tickScaleCalibrated1712 = true;
    }

    private static long tickToNs1712(long rawTick) {
        if (tickToNanos1712 == 1.0) {
            return rawTick;
        }
        return Math.round(rawTick * tickToNanos1712);
    }

    public static String tickScaleDebug() {
        return String.format(Locale.ROOT, "%.6f%s", tickToNanos1712,
                tickScaleCalibrated1712 ? "" : "(default)");
    }

    public static boolean isSupported() {
        if (supported == null) {
            boolean ok;
            try {
                ok = GLContext.getCapabilities().GL_ARB_timer_query;
            } catch (Throwable t) {
                ok = false;
            }
            supported = ok;
            if (ok) {
                LOGGER.info("[Reflex] Initialized on MC {} | GPU 时间戳: ARB_timer_query (LWJGL2) | TimerPool: OK",
                        ReflexClient.MINECRAFT);
            } else if (!loggedWarn) {
                loggedWarn = true;
                LOGGER.warn("[Reflex] MC {} | 驱动/上下文不支持 ARB_timer_query, GPU 指标关闭(调度不受影响)",
                        ReflexClient.MINECRAFT);
            }
        }
        return supported;
    }

    // GPU 时钟与 System.nanoTime 的偏移, 每秒重标一次。
    public static long getGpuToSystemOffset() {
        long now = System.nanoTime();
        if (now - lastCalibrateNs >= 1_000_000_000L || lastCalibrateNs == 0) {
            if (!isSupported()) {
                return 0;
            }
            try {
                if (clockQuery == -1) {
                    clockQuery = GL15.glGenQueries();
                }
                ARBTimerQuery.glQueryCounter(clockQuery, ARBTimerQuery.GL_TIMESTAMP);
                // GL_QUERY_RESULT 会阻塞到结果就绪, 读回来就是"此刻"的 GPU 时钟
                long rawTick = ARBTimerQuery.glGetQueryObjecti64(clockQuery, GL15.GL_QUERY_RESULT);
                calibrateTickScale1712(rawTick, now);
                cachedOffset = System.nanoTime() - tickToNs1712(rawTick);
                lastCalibrateNs = now;
            } catch (Throwable t) {
                supported = false;
                return 0;
            }
        }
        return cachedOffset;
    }

    public GpuTimeCollector() {
    }

    public void startQueryInsert() {
        if (!isSupported()) {
            return;
        }
        try {
            startTimeQuery = GL15.glGenQueries();
            ARBTimerQuery.glQueryCounter(startTimeQuery, ARBTimerQuery.GL_TIMESTAMP);
            startQueryInserted = true;
        } catch (Throwable t) {
            supported = false;
        }
    }

    public void endQueryInsert() {
        if (!startQueryInserted || !isSupported()) {
            return;
        }
        try {
            endTimeQuery = GL15.glGenQueries();
            ARBTimerQuery.glQueryCounter(endTimeQuery, ARBTimerQuery.GL_TIMESTAMP);
            endQueryInserted = true;
        } catch (Throwable t) {
            supported = false;
        }
    }

    public boolean checkQuery() {
        if (!startQueryInserted || !isSupported()) {
            return false;
        }
        if (isReady) {
            return true;
        }

        try {
            // 1. 先独立取起始时间戳
            if (startTimeSystem == null && startTimeQuery != null) {
                if (ARBTimerQuery.glGetQueryObjecti64(startTimeQuery, GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
                    startTimeGpu = tickToNs1712(ARBTimerQuery.glGetQueryObjecti64(startTimeQuery, GL15.GL_QUERY_RESULT));
                    GL15.glDeleteQueries(startTimeQuery);
                    startTimeQuery = null;

                    long offset = getGpuToSystemOffset();
                    this.clockOffset = offset;
                    startTimeSystem = startTimeGpu + offset;
                }
            }

            // 2. 再独立取结束时间戳
            if (endQueryInserted && endTimeSystem == null && endTimeQuery != null) {
                if (ARBTimerQuery.glGetQueryObjecti64(endTimeQuery, GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
                    endTimeGpu = tickToNs1712(ARBTimerQuery.glGetQueryObjecti64(endTimeQuery, GL15.GL_QUERY_RESULT));
                    GL15.glDeleteQueries(endTimeQuery);
                    endTimeQuery = null;

                    long offset = (this.clockOffset != 0) ? this.clockOffset : getGpuToSystemOffset();
                    this.clockOffset = offset;
                    endTimeSystem = endTimeGpu + offset;
                    if (startTimeSystem == null) {
                        startTimeSystem = Math.max(0, endTimeSystem - 15_000_000L);
                    }
                    isReady = true;
                    return true;
                }
            }
        } catch (Throwable t) {
            supported = false;
        }

        return isReady;
    }

    public void reset() {
        try {
            if (startTimeQuery != null) {
                GL15.glDeleteQueries(startTimeQuery);
                startTimeQuery = null;
            }
            if (endTimeQuery != null) {
                GL15.glDeleteQueries(endTimeQuery);
                endTimeQuery = null;
            }
        } catch (Throwable ignored) {
        }
        startTimeSystem = null;
        endTimeSystem = null;
        startTimeGpu = null;
        endTimeGpu = null;
        startQueryInserted = false;
        endQueryInserted = false;
        isReady = false;
        sleepDurationNs = 0;
        frameId = 0;
        sleepReturnTime = 0;
        presentEndTime = 0;
        inputSampleTime = 0;
        simulationStartTime = 0;
        simulationEndTime = 0;
        renderSubmitStartTime = 0;
        renderSubmitEndTime = 0;
        presentStartTime = 0;
        clockOffset = 0;
        projectedGpuFinishNs = null;
        alignmentPerformed = false;
    }
}
*///?}
