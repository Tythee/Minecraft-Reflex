package io.tythee;

import static io.tythee.ReflexClient.LOGGER;

//? if gte_26_2 {
//? if gte_26_3 {
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
//?}
//? if !gte_26_3 {
/*import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.DeviceInfo;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.GpuQueryPool;
*///?}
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
    /** 26.2+ Vulkan 帧末提交对应的 Timeline Semaphore 计数器值（0 表示非 Vulkan 或尚未提交）。 */
    public long vulkanSubmitIndex = 0L;
    /** 本帧并行 VBlank 对齐瞄准的上屏信号时刻（System.nanoTime 域；0 表示未启用 VBlank 对齐）。 */
    public long targetVBlankNs = 0L;
    /** 本帧 VBlank 对齐时绑定的精确刷新周期（纳秒；0 表示未启用 VBlank 对齐）。 */
    public long targetVBlankPeriodNs = 0L;
    /** 26.4 两阶段 Late Warp 等待世界批 GPU 完成的阻塞纳秒数（不计入 CPU 提交耗时，避免污染 estSub）。 */
    public long warpGpuWaitNs = 0L;
    /** 本帧世界物理与实体插值的冻结游戏时钟时刻（DeltaTracker.Timer#lastMs 换算至 System.nanoTime 域）。 */
    public long worldOriginTime = 0L;
    /** 本帧相机朝向（视角）成分出厂时刻（默认等于 inputSampleTime；同步帧尾 Warp 现读 SDL 时覆写为 warpStartNs）。 */
    public long viewOriginTime = 0L;
    /** 本帧相机位置（移动）成分出厂时刻（默认等于 worldOriginTime；同步帧尾 6DoF 推进位置时按未钳制增量覆写）。 */
    public long moveOriginTime = 0L;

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
    private static MethodHandle getCalibrationOffsetHandle = null;
    private static long cachedOffset26 = 0;
    private static long lastBracketNs26 = 0;
    private static boolean hasValidOffset26 = false;
    private static String offsetSource26 = "uncalibrated";
    private static long lastCalibrateNs26 = 0;
    private static final long[] calibScratch26 = new long[2];
    private static int nextCollectorId = 0;

    private final int slotId;
    private final int startSlot;
    private final int endSlot;

    static {
        //? if gte_26_3 {
        // 26.3+ RenderPearl: GpuDevice 变为接口，校准偏移由 FrontendGpuDevice#getTimestampCalibrationOffset()
        // 直接提供（Vulkan 下若支持 VK_EXT_calibrated_timestamps 则零阻塞且高精度）。
        try {
            Class<?> frontendCls = Class.forName("com.mojang.renderpearl.frontend.FrontendGpuDevice");
            Method m = frontendCls.getDeclaredMethod("getTimestampCalibrationOffset");
            m.setAccessible(true);
            getCalibrationOffsetHandle = MethodHandles.lookup().unreflect(m);
        } catch (Throwable ignored) {
        }
        //?} else {
        /*try {
            Method m = GpuDevice.class.getDeclaredMethod("getTimestampNow");
            m.setAccessible(true);
            getTimestampNowHandle = MethodHandles.lookup().unreflect(m);
        } catch (Throwable ignored) {
        }
        *///?}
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

    private static boolean isOffsetPlausible(long offset, long sampleGpuNs, long lowerBoundSysNs, long now) {
        return GpuClockCalibrator.isConvertedTimestampPlausible(offset, sampleGpuNs, lowerBoundSysNs, now);
    }

    public static long getGpuToSystemOffset26(GpuDevice device) {
        return getGpuToSystemOffset26(device, 0L, 0L);
    }

    public static long getGpuToSystemOffset26(GpuDevice device, long sampleGpuNs) {
        return getGpuToSystemOffset26(device, sampleGpuNs, 0L);
    }

    public static long getGpuToSystemOffset26(GpuDevice device, long sampleGpuNs, long lowerBoundSysNs) {
        long now = System.nanoTime();
        boolean cachePlausible = hasValidOffset26
                && isOffsetPlausible(cachedOffset26, sampleGpuNs, lowerBoundSysNs, now);
        if (cachePlausible
                && lastCalibrateNs26 != 0L
                && (now - lastCalibrateNs26 < GpuClockCalibrator.DEFAULT_REFRESH_INTERVAL_NS)) {
            return cachedOffset26;
        }

        float period = device.getDeviceInfo().timestampPeriod();

        // 1. 首选: 跨平台零阻塞 Vulkan DEVICE 单域最小括号采样（4 次择最窄括号，避开原版 Windows Bug 与 OS 抢占噪声）
        long vkOffset = io.tythee.vulkan.VulkanLatencyManager.INSTANCE.calibrateGpuToSystemOffset(period, calibScratch26);
        if (vkOffset != Long.MIN_VALUE) {
            long vkBracket = calibScratch26[1];
            if (isOffsetPlausible(vkOffset, sampleGpuNs, lowerBoundSysNs, System.nanoTime())) {
                if (GpuClockCalibrator.shouldAcceptRefresh(cachePlausible, lastBracketNs26, vkBracket)) {
                    cachedOffset26 = vkOffset;
                    lastBracketNs26 = vkBracket;
                    hasValidOffset26 = true;
                    lastCalibrateNs26 = now;
                    offsetSource26 = "vkCalibratedDevice";
                }
                // 若本轮采样均被 OS 抢占导致括号过宽，保留已有紧括号缓存，不推进 lastCalibrateNs26 以便下帧重试
                return cachedOffset26;
            }
        }

        // 2. 次选: 26.3+ RenderPearl 原生校准（OpenGL 或未开启 calibrated_timestamps 的 Vulkan）
        try {
            if (getCalibrationOffsetHandle != null) {
                long candidate = (long) getCalibrationOffsetHandle.invoke(device);
                if (isOffsetPlausible(candidate, sampleGpuNs, lowerBoundSysNs, System.nanoTime())) {
                    cachedOffset26 = candidate;
                    lastBracketNs26 = 0L;
                    hasValidOffset26 = true;
                    lastCalibrateNs26 = now;
                    offsetSource26 = "frontendCalibration";
                    return cachedOffset26;
                }
            }
        } catch (Throwable ignored) {
        }

        // 3. 26.2 Blaze3D GpuDevice#getTimestampNow()（同样走最小括号择优）
        try {
            if (getTimestampNowHandle != null) {
                boolean ok = GpuClockCalibrator.sampleMinBracket(() -> {
                    try {
                        long rawGpu = (long) getTimestampNowHandle.invoke(device);
                        if (rawGpu == 0L) {
                            return Long.MIN_VALUE;
                        }
                        return (period == 1.0f) ? rawGpu : Math.round(rawGpu * (double) period);
                    } catch (Throwable t) {
                        return Long.MIN_VALUE;
                    }
                }, GpuClockCalibrator.DEFAULT_PROBE_COUNT, calibScratch26);
                if (ok && isOffsetPlausible(calibScratch26[0], sampleGpuNs, lowerBoundSysNs, System.nanoTime())) {
                    if (GpuClockCalibrator.shouldAcceptRefresh(cachePlausible, lastBracketNs26, calibScratch26[1])) {
                        cachedOffset26 = calibScratch26[0];
                        lastBracketNs26 = calibScratch26[1];
                        hasValidOffset26 = true;
                        lastCalibrateNs26 = now;
                        offsetSource26 = "getTimestampNow";
                    }
                    return cachedOffset26;
                }
            }
        } catch (Throwable ignored) {
        }

        // 4. OpenGL GL_TIMESTAMP 兜底（最小括号择优）
        if (device.getDeviceInfo().backendName().contains("OpenGL")) {
            long[] t = new long[1];
            boolean ok = GpuClockCalibrator.sampleMinBracket(() -> {
                t[0] = 0L;
                org.lwjgl.opengl.GL33C.glGetInteger64v(org.lwjgl.opengl.GL33C.GL_TIMESTAMP, t);
                if (t[0] == 0L) {
                    return Long.MIN_VALUE;
                }
                return (period == 1.0f) ? t[0] : Math.round(t[0] * (double) period);
            }, GpuClockCalibrator.DEFAULT_PROBE_COUNT, calibScratch26);
            if (ok && isOffsetPlausible(calibScratch26[0], sampleGpuNs, lowerBoundSysNs, System.nanoTime())) {
                if (GpuClockCalibrator.shouldAcceptRefresh(cachePlausible, lastBracketNs26, calibScratch26[1])) {
                    cachedOffset26 = calibScratch26[0];
                    lastBracketNs26 = calibScratch26[1];
                    hasValidOffset26 = true;
                    lastCalibrateNs26 = now;
                    offsetSource26 = "glTimestamp";
                }
                return cachedOffset26;
            }
        }

        // 全部校准路径不可用或未通过物理因果校验: 若旧缓存仍满足因果律则沿用，否则交由 checkQuery() 走查询就绪锚点兜底
        if (cachePlausible) {
            return cachedOffset26;
        }
        hasValidOffset26 = false;
        cachedOffset26 = 0L;
        lastBracketNs26 = 0L;
        lastCalibrateNs26 = now;
        offsetSource26 = "queryAnchor";
        return Long.MIN_VALUE;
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

    // 诊断用: 返回当前实际生效的 GPU->系统时钟偏移来源。
    public static String offsetSourceDebug() {
        return offsetSource26;
    }

    public static long offsetValueNs() {
        return cachedOffset26;
    }

    // F3 面板用: 26+ 由驱动直接给 timestampPeriod, 不存在回退, 故永不显示回退行。
    public static String fallbackStatusForF3() {
        return null;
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

        long frameLowerBoundNs = (this.sleepReturnTime != 0L) ? this.sleepReturnTime : this.renderSubmitStartTime;

        // 1. Independently fetch start timestamp
        if (startTimeGpu == null) {
            OptionalLong startVal = queryPool.getValue(startSlot);
            if (startVal.isPresent()) {
                long rawStart = startVal.getAsLong();
                startTimeGpu = (period == 1.0f) ? rawStart : Math.round(rawStart * (double) period);
                long offset = getGpuToSystemOffset26(device, startTimeGpu, frameLowerBoundNs);
                if (offset != Long.MIN_VALUE) {
                    this.clockOffset = offset;
                    startTimeSystem = startTimeGpu + offset;
                }
            }
        }

        // 2. Independently fetch end timestamp
        if (endQueryInserted && endTimeSystem == null) {
            OptionalLong endVal = queryPool.getValue(endSlot);
            if (endVal.isPresent()) {
                long rawEnd = endVal.getAsLong();
                endTimeGpu = (period == 1.0f) ? rawEnd : Math.round(rawEnd * (double) period);
                long offset = (this.clockOffset != 0)
                        ? this.clockOffset
                        : getGpuToSystemOffset26(device, endTimeGpu, frameLowerBoundNs);
                if (offset != Long.MIN_VALUE) {
                    this.clockOffset = offset;
                    endTimeSystem = endTimeGpu + offset;
                    if (startTimeSystem == null && startTimeGpu != null) {
                        startTimeSystem = startTimeGpu + offset;
                    }
                } else {
                    // 校准不可用时的兜底: 以结果就绪时刻为锚点，用同一时钟域的 gpuSpan 反推起点
                    long anchorNs = System.nanoTime();
                    this.clockOffset = 0L;
                    endTimeSystem = anchorNs;
                    long spanNs = (startTimeGpu != null) ? Math.max(0L, endTimeGpu - startTimeGpu) : 0L;
                    startTimeSystem = endTimeSystem - spanNs;
                }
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
        vulkanSubmitIndex = 0L;
        targetVBlankNs = 0L;
        targetVBlankPeriodNs = 0L;
        warpGpuWaitNs = 0L;
        worldOriginTime = 0L;
        viewOriginTime = 0L;
        moveOriginTime = 0L;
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
    // 26.2+ Vulkan 帧末提交对应的 Timeline Semaphore 计数器值（OpenGL 下恒为 0）。
    public long vulkanSubmitIndex = 0L;
    public long targetVBlankNs = 0L;
    public long targetVBlankPeriodNs = 0L;
    public long warpGpuWaitNs = 0L;
    public long worldOriginTime = 0L;
    public long viewOriginTime = 0L;
    public long moveOriginTime = 0L;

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
    private static long lastFastCalibNs = 0;
    private static long lastFastBracketNs = 0;
    private static final long[] glCalibScratch = new long[2];
    private static final long[] glFastReadBuf = new long[1];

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

    // ===== GPU 时钟 → 系统时钟 的偏移(offset) =====
    //
    // 目标: 拿到精确的 offset, 之后每一帧都能把 glQueryCounter 打下的 GPU 时间戳
    // 换算成 System.nanoTime 域的绝对时刻, 快路径全程零阻塞且不分配 GL 查询对象。
    //
    // 取"当前 GPU 时钟"有两条路, 按优先级:
    //   1) glGetInteger64v(GL_TIMESTAMP) —— 零阻塞最小括号采样(每 1s 刷新一次, 4 次取最窄括号), 首选。
    //   2) 若上面返回 0(实测 AMD 5600G APU 的驱动就是这样, 50+ 次采样恒为 0),
    //      则仅在需要重标时按需创建/销毁临时查询对象并执行 "glQueryCounter + glFinish + 读回",
    //      配合 8 点滑窗最小二乘漂移补偿将重标间隔放宽至 120s。
    public static long getGpuToSystemOffset() {
        return computeGpuToSystemOffset();
    }
    private static long offsetSource = 0;   // 0=未取得 1=glGetInteger64v 2=glFinish 回退
    // 上次走 glFinish 回退的时刻; 0 表示尚未走过。用于限制阻塞路径的频率。
    private static long lastFinishCalibNs = 0;
    // 按规范查到的 TIMESTAMP 计数器位数。仅作诊断: 实测存在"报 64 位但恒读回 0"的驱动,
    // 所以它不能当可用性判据, 见 queryTimestampCounterBits 的说明。
    private static int counterBits = -1;

    // ===== 回退路径的漂移补偿 =====
    // 只有走 glFinish 回退的机器(glGetInteger64v 读回 0)才用得上, 快路径完全不受影响。
    // 原理: 两次 glFinish 样本即可解出 offset 随时间变化的斜率, 之后按时间线性推算,
    // 从而把"卡一帧"的重标间隔从 60s 放宽到 120s。
    // 边界: 补偿只消除趋势, 消不掉残差(本机实测残差约 343us), 详见 computeGpuToSystemOffset 注释。
    private static final long FALLBACK_REBASE_INTERVAL_NS = 120_000_000_000L;   // 120 秒
    private static long driftBaseOffset = 0;   // 上一次 glFinish 标定得到的 offset 基准
    private static long driftBaseNs = 0;       // 上述基准对应的系统时刻
    private static double driftPerSecNs = 0.0; // 滑窗回归得到的漂移斜率(纳秒/秒)
    // 斜率滑窗: 每次重标压入一个样本, 用窗内多点最小二乘重算斜率 => 斜率持续更新且抗噪。
    private static final int driftCapacity = 8;
    private static final long[] driftNs = new long[driftCapacity];
    private static final long[] driftOffset = new long[driftCapacity];
    private static int driftCount = 0;
    private static long lastFastLogNs = 0;     // 快路径日志限频用的上次输出时刻

    // 尝试用 glGetInteger64v 读当前 GPU 时钟; 返回 0 表示该接口在本机不可用。
    private static long readGpuClockFast() {
        glFastReadBuf[0] = 0L;
        GL33C.glGetInteger64v(GL33C.GL_TIMESTAMP, glFastReadBuf);
        return glFastReadBuf[0];
    }

    // 查询 TIMESTAMP target 的计数器位数(诊断用, 帮助判断该驱动属于哪种情况)。
    //
    // ARB_timer_query 规范:
    //   "The number of query counter bits may be zero, in which case the counter contains
    //    no useful information."
    //   "If the number of query counter bits for target is zero, then the result is returned
    //    as a single integer with the value zero."
    //   "For timer queries (TIME_ELAPSED and TIMESTAMP), if the number of bits is non-zero,
    //    the minimum number of bits allowed is 30."
    //
    // 实测更正(2026-11, 用户 #22 用自己的诊断 mod 测得):
    //   该 AMD 驱动报 QUERY_COUNTER_BITS = 64, 且 glGetError() 全程 GL_NO_ERROR,
    //   但 glGetInteger64v(GL_TIMESTAMP) 恒返回 0。
    //   也就是说这【不是】"规范允许位数为 0"的情形, 而是驱动在该路径上返回了与
    //   自己上报的能力不符的值 —— 按规范 64 位非零就应该给有效值。
    //
    // 因此: counterBits 只能作为诊断信息, 不能作为"是否可用"的判据。
    // 真正的判据永远是"读一次看它是否为 0"。
    private static int queryTimestampCounterBits() {
        try {
            int[] bits = new int[1];
            GL33C.glGetQueryiv(GL33C.GL_TIMESTAMP, GL33C.GL_QUERY_COUNTER_BITS, bits);
            return bits[0];
        } catch (Throwable t) {
            return -1;   // 查询本身失败(极老驱动/上下文异常)
        }
    }

    // 回退路径: 仅在真正重标时按需创建并释放临时查询对象(打桩 + glFinish + 读回), 避免快路径每帧分配/销毁 GL 查询。
    private static long readGpuClockViaFinish() {
        int scratchQuery = GL32C.glGenQueries();
        try {
            GL33C.glQueryCounter(scratchQuery, GL33C.GL_TIMESTAMP);
            GL33C.glFinish();                                    // 唯一一次阻塞: 等 GPU 真的执行到那个桩
            return GL33C.glGetQueryObjecti64(scratchQuery, GL33C.GL_QUERY_RESULT);
        } finally {
            GL32C.glDeleteQueries(scratchQuery);
        }
    }

    // 计算并缓存 GPU→系统时钟的 offset。
    // 返回值 0 表示两条路都失败(本机无法取得 GPU 时钟), 此时调用方应放弃 GPU 对齐。
    private static long computeGpuToSystemOffset() {
        long now = System.nanoTime();
        // 快路径缓存有效（1 秒内直接复用紧括号偏移，零 GL 调用、零分配）
        if (offsetSource == 1
                && lastFastCalibNs != 0L
                && (now - lastFastCalibNs < GpuClockCalibrator.DEFAULT_REFRESH_INTERVAL_NS)) {
            return cachedOffset;
        }

        // counterBits 只作诊断记录, 【不参与】可用性判断。
        // 实测(#22): AMD 报 64 位、GL_NO_ERROR, 但 glGetInteger64v 仍返回 0 ——
        // 所以"看位数决定要不要读"是错的, 必须真的读一次看结果。
        if (counterBits < 0) {
            counterBits = queryTimestampCounterBits();
        }

        // 快路径: 零阻塞最小括号采样（4 次择最窄括号，抗 OS 抢占毛刺）
        final long[] lastNonZeroTick = {0L};
        boolean fastOk = GpuClockCalibrator.sampleMinBracket(() -> {
            long tick = readGpuClockFast();
            if (tick == 0L) {
                return Long.MIN_VALUE;
            }
            lastNonZeroTick[0] = tick;
            return tick;
        }, GpuClockCalibrator.DEFAULT_PROBE_COUNT, glCalibScratch);
        if (fastOk) {
            boolean hadFast = (offsetSource == 1 && lastFastCalibNs != 0L);
            if (GpuClockCalibrator.shouldAcceptRefresh(hadFast, lastFastBracketNs, glCalibScratch[1])) {
                offsetSource = 1;
                cachedOffset = glCalibScratch[0];
                lastFastBracketNs = glCalibScratch[1];
                lastFastCalibNs = now;
                lastFinishCalibNs = 0;
                driftPerSecNs = 0.0;
                if (lastFastLogNs == 0 || now - lastFastLogNs >= 10_000_000_000L) {
                    lastFastLogNs = now;
                    logRawTickDiagnostic(lastNonZeroTick[0], now);
                }
            }
            return cachedOffset;
        }

        // ===== 回退路径(glGetInteger64v 读回 0, 如 AMD 这类驱动): glQueryCounter + glFinish =====
        //
        // 该路径会阻塞, 所以尽量减少调用次数。办法是测出漂移斜率后按时间线性推算,
        // 把重标间隔从 60s 放宽到 120s(每次重标卡一帧)。
        //
        // 斜率不是"测一次就固定"—— 每次重标都会把新的 (时间, offset) 样本压进滑窗,
        // 再用窗内多点做最小二乘, 让斜率持续跟随。理由:
        //   - 单看相邻两点噪声极大(几百 us 的残差平摊到 120s 仍会歪)
        //   - GPU 电源管理会随负载改变时钟, 斜率本身会缓慢变化
        // 窗内点数上限 8(约 16 分钟历史), 既平滑又能跟上慢漂。
        long now2 = System.nanoTime();
        boolean firstEver = (lastFinishCalibNs == 0);
        boolean finishDue = !firstEver && (now2 - lastFinishCalibNs >= FALLBACK_REBASE_INTERVAL_NS);

        if (firstEver || finishDue) {
            long tick = readGpuClockViaFinish();
            lastFinishCalibNs = now2;
            if (tick != 0) {
                offsetSource = 2;
                long newOffset = System.nanoTime() - tick;
                pushDriftSample(now2, newOffset);
                driftBaseOffset = newOffset;
                driftBaseNs = now2;
                cachedOffset = newOffset;
                // 每次真正重标后打一行(含当前斜率与样本数), 便于判断补偿是否正常
                logRawTickDiagnostic(tick, now2);
                return cachedOffset;
            }
            offsetSource = 0;
            cachedOffset = 0;
            return 0;
        }

        // 未到重标时间: 用基准 offset + 斜率 × 已经过的时间推算。
        // 斜率来自滑窗回归(见 pushDriftSample), 并随每次重标持续更新。
        cachedOffset = driftBaseOffset + (long) (driftPerSecNs * ((now2 - driftBaseNs) / 1e9));
        return cachedOffset;
    }

    // 把一次 glFinish 标定结果压入滑窗, 并用窗内全部样本重算斜率(最小二乘)。
    // 这是"斜率持续更新"的实现: 每次重标都会调用, 而不是只在第二次调用时算一次。
    private static void pushDriftSample(long ns, long offset) {
        int slot = driftCount % driftCapacity;
        driftNs[slot] = ns;
        driftOffset[slot] = offset;
        driftCount++;

        int n = Math.min(driftCount, driftCapacity);
        if (n < 2) {
            return;
        }
        // 最小二乘: slope = Σ(t-t̄)(o-ō) / Σ(t-t̄)²
        double meanT = 0, meanO = 0;
        for (int i = 0; i < n; i++) {
            meanT += driftNs[i];
            meanO += driftOffset[i];
        }
        meanT /= n;
        meanO /= n;
        double num = 0, den = 0;
        for (int i = 0; i < n; i++) {
            double dt = driftNs[i] - meanT;
            num += dt * (driftOffset[i] - meanO);
            den += dt * dt;
        }
        if (den <= 0) {
            return;
        }
        // den 单位是 ns², num 是 ns·ns => 得到的单位是 ns/ns, 再乘 1e9 换成 ns/s
        double slopePerSec = num / den * 1e9;
        // 合理区间: ±500 us/s(±500ppm)。超出多半是样本污染, 保留旧值。
        if (Math.abs(slopePerSec) <= 500_000.0) {
            driftPerSecNs = slopePerSec;
        }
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

    // F3 面板用的回退状态行; 只有走 glFinish 回退时才返回内容, 快路径返回 null 以保持面板简洁。
    public static String fallbackStatusForF3() {
        if (offsetSource != 2) {
            return null;
        }
        int n = Math.min(driftCount, driftCapacity);
        // 斜率未建立(samples<2)时明确说出来, 免得用户以为补偿已生效
        String slopeText = n < 2
                ? "未建立(等下次标定)"
                : String.format(Locale.ROOT, "%+.1fus/s", driftPerSecNs / 1000.0);
        return String.format(Locale.ROOT,
                "§6[Reflex GPU Clock] §e回退模式 §7(glGetInteger64v 读回0, 走 glFinish 标定)"
                        + " §7| drift: §e%s §7[%d/%d] §7| 每 %ds 重标",
                slopeText, n, driftCapacity,
                (int) (FALLBACK_REBASE_INTERVAL_NS / 1_000_000_000L));
    }

    // 描述 counterBits 的观测结果, 并把"报的位数"与"实际读回值"的矛盾直接标出来。
    // 这个矛盾本身就是判断驱动异常的强证据(#22: AMD 报 64 位却恒返回 0, GL 无错误)。
    private static String counterBitsDesc() {
        if (counterBits < 0) {
            return "query-failed";
        }
        if (counterBits == 0) {
            return "0(规范允许, 此时读回0属正常)";
        }
        if (offsetSource == 2) {
            return counterBits + "(驱动报非0但读回0, 属该驱动异常)";
        }
        return String.valueOf(counterBits);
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
        // 换算校验只在拿到真实 GPU tick 时有意义: offset 的定义就是 now - gpuTick,
        // 所以 gpuTick + offset 必然等于 now, 这一步实际是自检(差应≈0)。
        // rawTick 为 0 表示本次没抓到 tick(例如走了快路径但只记 offset), 此时标 n/a,
        // 不要打出 0 + offset 这种无意义数字误导排查。
        String verify;
        String gpuTickText;
        if (rawTick != 0) {
            gpuTickText = String.valueOf(rawTick);
            verify = String.format(Locale.ROOT,
                    "%d vs %d 差=%.1fus", rawTick + cachedOffset, now,
                    Math.abs(rawTick + cachedOffset - now) / 1000.0);
        } else {
            gpuTickText = "n/a";
            verify = "n/a(本次未捕获 tick)";
        }
        LOGGER.info("[Reflex GPUOffset] source={} | counterBits={} | offset={}ms | gpuTick={} nowNs={}"
                        + " | 校验:{} | drift{slope={}us/s samples={}}",
                offsetSourceDebug(),
                counterBitsDesc(),
                String.format(Locale.ROOT, "%.3f", cachedOffset / 1_000_000.0),
                gpuTickText, now,
                verify,
                String.format(Locale.ROOT, "%+.3f", driftPerSecNs / 1000.0),
                Math.min(driftCount, driftCapacity));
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
        vulkanSubmitIndex = 0L;
        targetVBlankNs = 0L;
        targetVBlankPeriodNs = 0L;
        warpGpuWaitNs = 0L;
        worldOriginTime = 0L;
        viewOriginTime = 0L;
        moveOriginTime = 0L;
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
    public long vulkanSubmitIndex = 0L;
    public long targetVBlankNs = 0L;
    public long targetVBlankPeriodNs = 0L;
    public long warpGpuWaitNs = 0L;
    public long worldOriginTime = 0L;
    public long viewOriginTime = 0L;
    public long moveOriginTime = 0L;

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

    // F3 面板用: LWJGL2 分支的 ARB_timer_query 路径不存在该回退分支, 故不显示。
    public static String fallbackStatusForF3() {
        return null;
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
        vulkanSubmitIndex = 0L;
        targetVBlankNs = 0L;
        targetVBlankPeriodNs = 0L;
        warpGpuWaitNs = 0L;
        worldOriginTime = 0L;
        viewOriginTime = 0L;
        moveOriginTime = 0L;
    }
}
*///?}
