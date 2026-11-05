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

    // 诊断用: 26+ 分支同样保留, 供 ReflexScheduler 统一调用。
    // 该分支的 offset 来自 getGpuToSystemOffset26(驱动 period + getTimestampNow), 不走两级回退。
    public static String offsetSourceDebug() {
        return "timestampPeriod";
    }

    public static long offsetValueNs() {
        return cachedOffset26;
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
        // 只在【从未取得】或【每隔 60 秒】时重标。
        // 关键: glFinish 回退路径会阻塞, 绝不能每秒都走 —— 否则就是每秒卡一帧。
        // 取得一次后 offset 长期有效(GPU 与 CPU 振荡器漂移很慢), 60 秒重标足够跟上。
        boolean neverCalibrated = (offsetSource == 0);
        boolean due = (now - lastCalibrateNs >= 60_000_000_000L) && lastCalibrateNs != 0;
        if (neverCalibrated || lastCalibrateNs == 0 || due) {
            int scratch = GL32C.glGenQueries();
            try {
                computeGpuToSystemOffset(scratch);
            } finally {
                GL32C.glDeleteQueries(scratch);
            }
            lastCalibrateNs = now;
            logRawTickDiagnostic(0, now);
        }
        return cachedOffset;
    }

    // ===== GPU 时钟 → 系统时钟 的偏移(offset) =====
    //
    // 目标: 拿到精确的 offset, 之后每一帧都能把 glQueryCounter 打下的 GPU 时间戳
    // 换算成 System.nanoTime 域的绝对时刻, 全程零阻塞。
    //
    // 取"当前 GPU 时钟"有两条路, 按优先级:
    //   1) glGetInteger64v(GL_TIMESTAMP) —— 零阻塞, 首选。
    //   2) 若上面返回 0(实测 AMD 5600G APU 的驱动就是这样, 50+ 次采样恒为 0),
    //      则退回"打桩 + glFinish + 读回"——这一次会阻塞到 GPU 执行完, 但只做一次(可在加载屏做),
    //      之后靠缓存值跑, 不影响游戏中任何一帧。
    //
    // 关键点: glFinish 读回的是"桩被执行的那一刻"的 GPU 时钟, 而 glFinish 返回时 GPU 已经空转,
    // 两者几乎同时, 所以 System.nanoTime() - gpuTick 就是可信的 offset。
    private static long offsetSource = 0;   // 0=未取得 1=glGetInteger64v 2=glFinish 回退
    // 上次走 glFinish 回退的时刻; 0 表示尚未走过。用于限制阻塞路径的频率。
    private static long lastFinishCalibNs = 0;
    // 按规范查到的 TIMESTAMP 计数器位数; 0 表示该 target 无有用信息(结果恒为 0)。
    private static int counterBits = -1;

    // 尝试用 glGetInteger64v 读当前 GPU 时钟; 返回 0 表示该接口在本机不可用。
    private static long readGpuClockFast() {
        long[] t = new long[1];
        GL33C.glGetInteger64v(GL33C.GL_TIMESTAMP, t);
        return t[0];
    }

    // 按规范查询 TIMESTAMP target 的计数器位数。
    //
    // ARB_timer_query 规范原文:
    //   "If <pname> is QUERY_COUNTER_BITS, the implementation-dependent number of bits used to
    //    hold the query result for <target> will be placed in <params>. The number of query
    //    counter bits may be zero, in which case the counter contains no useful information."
    //   "For timer queries (TIME_ELAPSED and TIMESTAMP), if the number of bits is non-zero,
    //    the minimum number of bits allowed is 30."
    //   "If the number of query counter bits for target is zero, then the result is returned
    //    as a single integer with the value zero."
    //
    // 也就是说: 位数为 0 => 结果必然恒为 0, 这是驱动【合规】的行为, 不是 bug。
    // 因此这里按规范先问能力, 而不是靠"读出来是 0 就猜它坏了"。
    private static int queryTimestampCounterBits() {
        try {
            int[] bits = new int[1];
            GL33C.glGetQueryiv(GL33C.GL_TIMESTAMP, GL33C.GL_QUERY_COUNTER_BITS, bits);
            return bits[0];
        } catch (Throwable t) {
            return -1;   // 查询本身失败(极老驱动/上下文异常), 按不可用处理
        }
    }

    // 回退路径: 打桩 + glFinish + 读回, 拿到一个精确的 GPU 时刻(会阻塞到 GPU 执行完)。
    private static long readGpuClockViaFinish(int scratchQuery) {
        GL33C.glQueryCounter(scratchQuery, GL33C.GL_TIMESTAMP);
        GL33C.glFinish();                                    // 唯一一次阻塞: 等 GPU 真的执行到那个桩
        return GL33C.glGetQueryObjecti64(scratchQuery, GL33C.GL_QUERY_RESULT);
    }

    // 计算并缓存 GPU→系统时钟的 offset。
    // 返回值 0 表示两条路都失败(本机无法取得 GPU 时钟), 此时调用方应放弃 GPU 对齐。
    private static long computeGpuToSystemOffset(int scratchQuery) {
        // 先按规范问能力: 位数为 0 表示该 target "contains no useful information",
        // 此时任何读取都必然返回 0, 不必浪费一次调用去试。
        counterBits = queryTimestampCounterBits();

        long tick = 0;
        if (counterBits > 0) {
            tick = readGpuClockFast();
            if (tick != 0) {
                offsetSource = 1;
                cachedOffset = System.nanoTime() - tick;
                lastFinishCalibNs = 0;
                return cachedOffset;
            }
        }
        // 位数为 0(或读出来仍是 0): 走 glQueryCounter + glFinish 回退。
        // 该路径会阻塞, 因此: 首次必须做一次, 得到有效 offset;
        // 之后每 60 秒最多重标一次(漂移补偿), 而不是每次调用都做。
        long now2 = System.nanoTime();
        boolean firstEver = (lastFinishCalibNs == 0);
        boolean finishDue = !firstEver && (now2 - lastFinishCalibNs >= 60_000_000_000L);
        if (firstEver || finishDue) {
            tick = readGpuClockViaFinish(scratchQuery);
            lastFinishCalibNs = now2;
            if (tick != 0) {
                offsetSource = 2;
                cachedOffset = System.nanoTime() - tick;
                return cachedOffset;
            }
            offsetSource = 0;
            cachedOffset = 0;
            return 0;
        }
        // 未到重标时间: 沿用上次用 glFinish 取得的 offset
        return cachedOffset;
    }

    // 诊断用: offset 的来源。
    public static String offsetSourceDebug() {
        switch ((int) offsetSource) {
            case 1:  return "glGetInteger64v";
            case 2:  return "glFinish";
            default: return "unavailable";
        }
    }

    // 诊断用: 当前缓存的 offset(纳秒), 供调度器诊断行展示。
    public static long offsetValueNs() {
        return cachedOffset;
    }

    // ===== GPU 时钟 offset 诊断 =====
    //
    // 每次重标 offset 后打一行, 说明:
    //   - 从哪条路径取到的 GPU 时钟(glGetInteger64v 零阻塞 / glFinish 回退)
    //   - offset 的具体数值
    //   - 原始 GPU tick 与当前 nanoTime, 便于人工核对
    // 只在诊断日志开启时输出。
    private static void logRawTickDiagnostic(long rawTick, long now) {
        if (!ModConfig.INSTANCE.isEnableDiagnosticLogging()) {
            return;
        }
        LOGGER.info("[Reflex GPUOffset] source={} | counterBits={} | offset={}ms ({}) | gpuTick={} nowNs={} | 换算校验: gpuTick+offset={} vs now={} 差={}us",
                offsetSourceDebug(),
                counterBits < 0 ? "query-failed" : (counterBits + (counterBits == 0 ? "(规范:无有用信息)" : "")),
                String.format(Locale.ROOT, "%.3f", cachedOffset / 1_000_000.0),
                cachedOffset,
                rawTick, now,
                rawTick + cachedOffset, now,
                String.format(Locale.ROOT, "%.1f", Math.abs(rawTick + cachedOffset - now) / 1000.0));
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
                startTimeGpu = tickToNs(GL33C.glGetQueryObjecti64(startTimeQuery, GL33C.GL_QUERY_RESULT));
                GL32C.glDeleteQueries(startTimeQuery);
                startTimeQuery = null;

                // 用 GPU→系统时钟 offset 换算成绝对时刻(offset 见 computeGpuToSystemOffset;
                // 优先零阻塞路径, 仅在该接口不可用时用 glFinish 回退取一次)
                long offset = (clockOffset != 0) ? clockOffset : getGpuToSystemOffset();
                this.clockOffset = offset;
                if (offset != 0) {
                    startTimeSystem = startTimeGpu + offset;
                }
            }
        }

        // 2. Independently fetch end timestamp
        if (endQueryInserted && endTimeSystem == null && endTimeQuery != null) {
            if (GL33C.glGetQueryObjecti64(endTimeQuery, GL33C.GL_QUERY_RESULT_AVAILABLE) == GL_TRUE) {
                endTimeGpu = tickToNs(GL33C.glGetQueryObjecti64(endTimeQuery, GL33C.GL_QUERY_RESULT));
                GL32C.glDeleteQueries(endTimeQuery);
                endTimeQuery = null;

                long offset = (clockOffset != 0) ? clockOffset : getGpuToSystemOffset();
                this.clockOffset = offset;

                if (offset != 0) {
                    // 正常路径: 用 offset 把 GPU 时刻精确换算到系统时钟。
                    // offset 由 glGetInteger64v(零阻塞)或 glFinish(回退, 仅一次)取得,
                    // 二者都保证"GPU 时刻 + offset = 系统时刻"成立。
                    endTimeSystem = endTimeGpu + offset;
                    if (startTimeSystem == null && startTimeGpu != null) {
                        startTimeSystem = startTimeGpu + offset;
                    }
                } else {
                    // 兜底: 两条路都取不到 GPU 时钟(极罕见)。退回"结果就绪时刻"当锚点,
                    // 精度差一些但不会让整条链路失效。
                    long anchorNs = System.nanoTime();
                    endTimeSystem = anchorNs;
                    if (startTimeSystem == null) {
                        long spanNs = Math.max(0, endTimeGpu - (startTimeGpu != null ? startTimeGpu : endTimeGpu));
                        startTimeSystem = endTimeSystem - spanNs;
                    }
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

    // 诊断用: LWJGL2 分支保留, 供 ReflexScheduler 统一调用。
    public static String offsetSourceDebug() {
        return "ARB_timer_query";
    }

    public static long offsetValueNs() {
        return cachedOffset;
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
