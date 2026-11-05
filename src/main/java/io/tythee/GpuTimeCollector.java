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

    // ===== GPU tick → 纳秒: 固定 1:1, 不做标定 =====
    //
    // 曾经这里有一整套"自动标定 tick 频率"的逻辑, 现已全部删除。原因:
    //   1) 实测两台机器结论一致 —— NVIDIA (dNs/dTick = 1.0011) 与用户那台 AMD APU
    //      (从日志反推 endTimeGpu 与 nanoTime 同数值、仅起点差恒定) 都是 1 tick = 1ns;
    //   2) 更关键: 对齐的基准点已改为"查询结果就绪时刻"的 System.nanoTime(),
    //      tick 差值只用于估算"这一帧在 GPU 上跑了多久", 而该估算只跨一帧(几毫秒),
    //      即便某台机器的比例不是 1.0, 误差也只是这一帧内的固定偏差, 不会逐帧累积;
    //   3) 1.1.5 的事故正是这套标定造成的 —— 它从坏接口取系数, 把一个本应恒为 1.0 的
    //      值算成 0.5, 反而把误差放大了 60 倍。少一套自动状态机 = 少一个出错来源。
    //
    // 因此: 原始读数直接当纳秒用(tickToNs 变为恒等), 保留方法名以免大范围改动调用点。
    private static long tickToNs(long rawTick) {
        return rawTick;
    }

    // 诊断用: 固定 1.0, 保留方法以兼容 ReflexScheduler 的诊断行。
    public static String tickScaleDebug() {
        return "1.000000(fixed)";
    }

    // ===== 保留但停用: 基于 glGetInteger64v 的偏移换算 =====
    //
    // 该路径在 AMD 5600G APU 上实测失效: glGetInteger64v(GL_TIMESTAMP) 恒返回 0,
    // 于是 cachedOffset 退化成整段 nanoTime, 换算出的 GPU 时刻永远远小于当前时刻
    // (age 跑到 -500 万毫秒)。对齐锚点已改走"查询结果就绪时刻"(见 checkQuery),
    // 故此方法不再参与对齐, 仅保留给需要读原始 tick 的诊断场景。
    public static long getGpuToSystemOffset() {
        long now = System.nanoTime();
        if (now - lastCalibrateNs >= 1_000_000_000L || lastCalibrateNs == 0) {
            long[] t = new long[1];
            GL33C.glGetInteger64v(GL33C.GL_TIMESTAMP, t);
            cachedOffset = System.nanoTime() - t[0];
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
                // 读数直接当纳秒(tick:ns = 1:1, 见 tickToNs 的说明)
                startTimeGpu = GL33C.glGetQueryObjecti64(startTimeQuery, GL33C.GL_QUERY_RESULT);
                GL32C.glDeleteQueries(startTimeQuery);
                startTimeQuery = null;

                // 起始时刻不再由 GPU 绝对时钟换算(该路径在 AMD APU 上不可用, 见下方 end 分支的说明)。
                // 这里只记下时间戳供差值使用; 系统时刻等 end 就绪后由"锚点 - span"反推。
            }
        }

        // 2. Independently fetch end timestamp
        if (endQueryInserted && endTimeSystem == null && endTimeQuery != null) {
            if (GL33C.glGetQueryObjecti64(endTimeQuery, GL33C.GL_QUERY_RESULT_AVAILABLE) == GL_TRUE) {
                long rawEndTick = GL33C.glGetQueryObjecti64(endTimeQuery, GL33C.GL_QUERY_RESULT);
                endTimeGpu = tickToNs(rawEndTick);
                GL32C.glDeleteQueries(endTimeQuery);
                endTimeQuery = null;

                // ===== 系统时钟锚点(不依赖 GPU 绝对时钟) =====
                //
                // 走到这里意味着 GL_QUERY_RESULT_AVAILABLE 刚刚变为就绪 => GPU 已经执行完这批命令。
                // 因此"现在"这个 System.nanoTime() 就是 GPU 空闲时刻在系统时钟上的锚点。
                //
                // 为什么不沿用 GPU 时钟换算: 实测(#22, AMD 5600G APU) glGetInteger64v(GL_TIMESTAMP)
                // 在该驱动上恒返回 0, 导致 offset 退化成整段 nanoTime, 任何换算出来的 GPU 时刻
                // 都远小于当前时刻, age 直接跑到 -500 万毫秒。而 glQueryCounter + glGetQueryObjecti64
                // 这条路径在同一台机器上是正常的(span 0.47~2.77ms 与实际渲染耗时相符)。
                // 所以锚点改走"结果就绪的时刻", 只用可信 API, 且全程非阻塞、不插入 glFinish。
                //
                // 代价: 锚点精度受轮询粒度限制(每帧一次, 约一帧时间), 属偏晚的上界。
                // 对"GPU 何时空闲"这个量级在十几毫秒的目标来说够用, 且永远不会把时刻锚到过去。
                long anchorNs = System.nanoTime();
                this.clockOffset = 0;                 // 不再使用 GPU 绝对时钟换算
                endTimeSystem = anchorNs;
                if (startTimeSystem == null) {
                    // 起始时刻由本帧的 GPU 工作跨度反推(差值可信, 见 span 的实测记录)
                    long spanNs = Math.max(0, endTimeGpu - (startTimeGpu != null ? startTimeGpu : endTimeGpu));
                    startTimeSystem = endTimeSystem - spanNs;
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

    // 1.12.2 及更早(LWJGL2): tick 与纳秒同样按 1:1 处理, 不做标定。
    // 理由与 LWJGL3 分支一致 —— 对齐锚点已改为"结果就绪时刻"的 nanoTime,
    // 原始读数只用于算本帧 span(只跨一帧, 误差不累积)。
    private static long tickToNs1712(long rawTick) {
        return rawTick;
    }

    public static String tickScaleDebug() {
        return "1.000000(fixed)";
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
                    // 与 LWJGL3 分支同理: 起始时刻不再由 GPU 绝对时钟换算,
                    // 只记下 tick 供差值; 系统时刻等 end 就绪后由"锚点 - span"反推。
                }
            }

            // 2. 再独立取结束时间戳
            if (endQueryInserted && endTimeSystem == null && endTimeQuery != null) {
                if (ARBTimerQuery.glGetQueryObjecti64(endTimeQuery, GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
                    endTimeGpu = tickToNs1712(ARBTimerQuery.glGetQueryObjecti64(endTimeQuery, GL15.GL_QUERY_RESULT));
                    GL15.glDeleteQueries(endTimeQuery);
                    endTimeQuery = null;

                    // 锚点 = 查询结果刚就绪的时刻(GPU 已执行完这批命令), 全程非阻塞。
                    long anchorNs = System.nanoTime();
                    this.clockOffset = 0;
                    endTimeSystem = anchorNs;
                    if (startTimeSystem == null) {
                        long spanNs = Math.max(0, endTimeGpu - (startTimeGpu != null ? startTimeGpu : endTimeGpu));
                        startTimeSystem = endTimeSystem - spanNs;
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
