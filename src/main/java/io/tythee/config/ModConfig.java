package io.tythee.config;

import java.io.File;
import java.io.FileWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

public class ModConfig {
    public static ModConfig INSTANCE = load();

    /** config/reflex.json 的上次观测修改时间: 运行时热重载用 (见 reloadIfChanged)。 */
    private static long lastSeenMtime = currentMtime();
    private static long lastFailedMtime = -1L;
    private static long reloadCount = 0L;

    private static long currentMtime() {
        try {
            File f = new File("config/reflex.json");
            return f.exists() ? f.lastModified() : 0L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    /**
     * 运行时热重载: config/reflex.json 的修改时间变了就重新读取并整体替换 INSTANCE。
     *
     * 由 ReflexMetrics 在每秒边界调用(1Hz), 因此不落在逐帧热路径上。
     * 用途: 让"同一局游戏内切换 mod 开关 / 改配置"可被外部脚本驱动, 也不必让用户重启游戏。
     * 容错: 若外部进程正在截断/重写文件导致读到空文件或半截 JSON, 严格保留现有内存配置 INSTANCE
     * 且不推进 lastSeenMtime, 待下一秒自动重试, 避免热重载瞬间回退为默认配置 (如 frameWarpMode=OFF)。
     * 注意: 控制器状态(offset/bias)在切换时**有意保留** —— 这样才观测得到重新收敛的过程。
     */
    public static boolean reloadIfChanged() {
        File configFile = new File("config/reflex.json");
        long m = currentMtime();
        if (m == lastSeenMtime) {
            return false;
        }
        if (!configFile.exists() || m == 0L) {
            // 文件处于原子替换间隙时保留现有内存配置，不回退默认值
            return false;
        }
        ModConfig fresh = tryLoadFromFile(configFile, false);
        if (fresh == null) {
            if (m != lastFailedMtime) {
                lastFailedMtime = m;
                try {
                    io.tythee.ReflexClient.LOGGER.warn(
                            "[Reflex Config] skipped hot-reload of incomplete/invalid config/reflex.json (mtime={}); keeping active config",
                            m);
                } catch (Throwable ignored) {
                }
            }
            return false;
        }
        lastSeenMtime = m;
        lastFailedMtime = -1L;
        INSTANCE = fresh;
        reloadCount++;
        try {
            io.tythee.NativeLatencyBridge.onConfigChanged();
        } catch (Throwable ignored) {
        }
        try {
            io.tythee.ReflexClient.LOGGER.info(
                    "[Reflex Config] hot-reloaded (#{}) from config/reflex.json: {}",
                    reloadCount, fresh.toLogString());
        } catch (Throwable ignored) {
        }
        return true;
    }

    /**
     * 低延迟调度后端模式:
     *   AUTO     - Vulkan 后端下优先使用原厂抗延迟（NVIDIA Reflex / AMD Anti-Lag 2），不支持时自动回退软件调度
     *   SOFTWARE - 强制使用本 Mod 自研软件帧对齐调度器
     */
    public enum LatencyBackendMode {
        AUTO,
        SOFTWARE
    }

    /**
     * 软件 Frame Warp（帧尾重投影降延迟，MC 26.4+ Vulkan 专用）:
     *   OFF       - 关闭
     *   LATE_3DOF - 3DoF 帧尾视角重投影 + HUD 分离（纯旋转零畸变，开销极低）
     *   LATE_6DOF - 6DoF 帧尾旋转+位移深度重投影 + 深度感知背景补洞 + Iris/原版手部抠图
     */
    public enum FrameWarpMode {
        OFF,
        LATE_3DOF,
        LATE_6DOF
    }

    private boolean reflexEnabled = true;
    private LatencyBackendMode latencyBackendMode = LatencyBackendMode.AUTO;
    private FrameWarpMode frameWarpMode = FrameWarpMode.OFF;
    private int frameWarpTargetFps = 0;
    private int frameWarpOverscanXPercent = 0;
    private int frameWarpOverscanYPercent = 0;
    private boolean lowLatencyBoost = false;
    private boolean syncNativeFpsLimit = true;
    private boolean frameStartFpsCap = true;
    private boolean vrrAutoFpsCap = false;
    private int customFpsLimit = 0;
    private boolean vulkanPresentWait = true;
    private boolean vulkanSemaphoreWait = true;
    private boolean showLatencyMetrics = true;
    private boolean timelineDiagram = true;
    private boolean enableDiagnosticLogging = isDevEnvironment();
    private double manualSleepOffsetMs = 0.0;

    public boolean isReflexEnabled() {
        return reflexEnabled;
    }

    public void setReflexEnabled(boolean enabled) {
        this.reflexEnabled = enabled;
    }

    public LatencyBackendMode getLatencyBackendMode() {
        return latencyBackendMode != null ? latencyBackendMode : LatencyBackendMode.AUTO;
    }

    public void setLatencyBackendMode(LatencyBackendMode mode) {
        this.latencyBackendMode = (mode != null) ? mode : LatencyBackendMode.AUTO;
    }

    public boolean isSoftwareBackendForced() {
        return getLatencyBackendMode() == LatencyBackendMode.SOFTWARE;
    }

    public FrameWarpMode getFrameWarpMode() {
        return frameWarpMode != null ? frameWarpMode : FrameWarpMode.OFF;
    }

    public void setFrameWarpMode(FrameWarpMode mode) {
        this.frameWarpMode = (mode != null) ? mode : FrameWarpMode.OFF;
    }

    public int getFrameWarpTargetFps() {
        return frameWarpTargetFps;
    }

    public void setFrameWarpTargetFps(int targetFps) {
        if (targetFps <= 0) {
            this.frameWarpTargetFps = 0;
        } else {
            this.frameWarpTargetFps = Math.max(1, Math.min(1000, targetFps));
        }
    }

    public int getFrameWarpOverscanXPercent() {
        return frameWarpOverscanXPercent;
    }

    public void setFrameWarpOverscanXPercent(int percent) {
        this.frameWarpOverscanXPercent = Math.max(0, Math.min(40, percent));
    }

    public int getFrameWarpOverscanYPercent() {
        return frameWarpOverscanYPercent;
    }

    public void setFrameWarpOverscanYPercent(int percent) {
        this.frameWarpOverscanYPercent = Math.max(0, Math.min(40, percent));
    }

    public static String formatOverscanPercent(int xPercent, int yPercent) {
        int x = Math.max(0, xPercent);
        int y = Math.max(0, yPercent);
        return (x == y) ? (x + "%") : (x + "x" + y + "%");
    }

    public boolean isLowLatencyBoost() {
        return lowLatencyBoost;
    }

    public void setLowLatencyBoost(boolean lowLatencyBoost) {
        this.lowLatencyBoost = lowLatencyBoost;
    }

    public boolean isSyncNativeFpsLimit() {
        return syncNativeFpsLimit;
    }

    public void setSyncNativeFpsLimit(boolean syncNativeFpsLimit) {
        this.syncNativeFpsLimit = syncNativeFpsLimit;
    }

    public boolean isFrameStartFpsCap() {
        return frameStartFpsCap;
    }

    public void setFrameStartFpsCap(boolean frameStartFpsCap) {
        this.frameStartFpsCap = frameStartFpsCap;
    }

    public boolean isVrrAutoFpsCap() {
        return vrrAutoFpsCap;
    }

    public void setVrrAutoFpsCap(boolean vrrAutoFpsCap) {
        this.vrrAutoFpsCap = vrrAutoFpsCap;
    }

    public int getCustomFpsLimit() {
        return customFpsLimit;
    }

    public void setCustomFpsLimit(int customFpsLimit) {
        if (customFpsLimit <= 0) {
            this.customFpsLimit = 0;
        } else {
            this.customFpsLimit = Math.max(1, Math.min(1000, customFpsLimit));
        }
    }

    public boolean isVulkanPresentWait() {
        return vulkanPresentWait;
    }

    public void setVulkanPresentWait(boolean vulkanPresentWait) {
        this.vulkanPresentWait = vulkanPresentWait;
    }

    public boolean isVulkanSemaphoreWait() {
        return vulkanSemaphoreWait;
    }

    public void setVulkanSemaphoreWait(boolean vulkanSemaphoreWait) {
        this.vulkanSemaphoreWait = vulkanSemaphoreWait;
    }

    public boolean isTimelineDiagram() {
        return timelineDiagram;
    }

    public void setTimelineDiagram(boolean timelineDiagram) {
        this.timelineDiagram = timelineDiagram;
    }

    public boolean isShowLatencyMetrics() {
        return showLatencyMetrics;
    }

    public void setShowLatencyMetrics(boolean showLatencyMetrics) {
        this.showLatencyMetrics = showLatencyMetrics;
    }

    public boolean isEnableDiagnosticLogging() {
        return enableDiagnosticLogging;
    }

    public void setEnableDiagnosticLogging(boolean enableDiagnosticLogging) {
        this.enableDiagnosticLogging = enableDiagnosticLogging;
    }

    public double getManualSleepOffsetMs() {
        return manualSleepOffsetMs;
    }

    public void setManualSleepOffsetMs(double manualSleepOffsetMs) {
        this.manualSleepOffsetMs = manualSleepOffsetMs;
    }

    public long getManualSleepOffsetNs() {
        return (long) (manualSleepOffsetMs * 1_000_000.0);
    }

    public void setManualSleepOffsetNs(long manualSleepOffsetNs) {
        this.manualSleepOffsetMs = manualSleepOffsetNs / 1_000_000.0;
    }

    /**
     * 严格解析 JSON 文本为 {@link ModConfig}；空文本、半截对象或语法错误时返回 {@code null}，
     * 供热重载路径安全保底及单元测试校验使用。
     */
    public static ModConfig parseJsonStrict(String json) {
        if (json == null) {
            return null;
        }
        String trimmed = json.trim();
        if (trimmed.isEmpty() || trimmed.charAt(0) != '{' || trimmed.charAt(trimmed.length() - 1) != '}') {
            return null;
        }
        try {
            Gson gson = new Gson();
            ModConfig config = gson.fromJson(trimmed, ModConfig.class);
            if (config == null) {
                return null;
            }
            // 键名迁移:
            // 1) manualWaitOffsetNs(纳秒) → manualWaitOffsetMs(毫秒) → manualSleepOffsetMs
            // 2) frameWarpOverscanPercent(旧统一百分比) → frameWarpOverscanXPercent / frameWarpOverscanYPercent
            // 用已建好的 Gson 实例反序列化, 而不是 JsonParser.parseString ——
            // 后者是 Gson 2.8.6+ 才有的静态方法, 1.17.x 自带的 Gson 2.8.0 上没有。
            if (config.manualSleepOffsetMs == 0.0
                    || config.frameWarpOverscanXPercent == 0
                    || config.frameWarpOverscanYPercent == 0) {
                try {
                    com.google.gson.JsonObject obj = gson.fromJson(trimmed, com.google.gson.JsonObject.class);
                    if (obj != null) {
                        if (config.manualSleepOffsetMs == 0.0 && !obj.has("manualSleepOffsetMs")) {
                            if (obj.has("manualWaitOffsetMs")) {
                                config.manualSleepOffsetMs = obj.get("manualWaitOffsetMs").getAsDouble();
                            } else if (obj.has("manualWaitOffsetNs")) {
                                config.manualSleepOffsetMs = obj.get("manualWaitOffsetNs").getAsLong() / 1_000_000.0;
                            }
                        }
                        if (obj.has("frameWarpOverscanPercent")) {
                            int legacyOs = obj.get("frameWarpOverscanPercent").getAsInt();
                            if (!obj.has("frameWarpOverscanXPercent")) {
                                config.frameWarpOverscanXPercent = legacyOs;
                            }
                            if (!obj.has("frameWarpOverscanYPercent")) {
                                config.frameWarpOverscanYPercent = legacyOs;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            if (config.latencyBackendMode == null) {
                config.latencyBackendMode = LatencyBackendMode.AUTO;
            }
            if (config.frameWarpMode == null) {
                config.frameWarpMode = FrameWarpMode.OFF;
            }
            config.setFrameWarpTargetFps(config.frameWarpTargetFps);
            config.setFrameWarpOverscanXPercent(config.frameWarpOverscanXPercent);
            config.setFrameWarpOverscanYPercent(config.frameWarpOverscanYPercent);
            config.setCustomFpsLimit(config.customFpsLimit);
            return config;
        } catch (Exception e) {
            return null;
        }
    }

    public static ModConfig tryLoadFromFile(File configFile, boolean logError) {
        if (configFile == null || !configFile.exists()) {
            return null;
        }
        try {
            byte[] raw = Files.readAllBytes(configFile.toPath());
            if (raw.length == 0) {
                return null;
            }
            ModConfig parsed = parseJsonStrict(new String(raw, StandardCharsets.UTF_8));
            if (parsed == null && logError) {
                System.err.println("[Reflex Config] Failed to parse config file: " + configFile.getPath());
            }
            return parsed;
        } catch (Exception e) {
            if (logError) {
                e.printStackTrace();
            }
            return null;
        }
    }

    public static ModConfig load() {
        ModConfig loaded = tryLoadFromFile(new File("config/reflex.json"), true);
        return (loaded != null) ? loaded : new ModConfig();
    }

    /** 全部配置项的一行摘要: 启动时与每次改动后写入日志, 便于事后确认"当时是什么设置"。 */
    public String toLogString() {
        return String.format(Locale.ROOT,
                "[Reflex Config] reflexEnabled=%s | backendMode=%s | frameWarpMode=%s | frameWarpTargetFps=%d | frameWarpOverscan=%s | boost=%s | syncFpsLimit=%s | frameStartFpsCap=%s | vrrAutoFpsCap=%s | customFpsLimit=%d | vulkanPresentWait=%s | vulkanSemaphoreWait=%s | manualSleepOffsetMs=%.3f | timelineDiagram=%s | showLatencyMetrics=%s | enableDiagnosticLogging=%s",
                reflexEnabled, getLatencyBackendMode(), getFrameWarpMode(), frameWarpTargetFps,
                formatOverscanPercent(frameWarpOverscanXPercent, frameWarpOverscanYPercent),
                lowLatencyBoost, syncNativeFpsLimit,
                frameStartFpsCap, vrrAutoFpsCap, customFpsLimit, vulkanPresentWait, vulkanSemaphoreWait,
                manualSleepOffsetMs, timelineDiagram, showLatencyMetrics, enableDiagnosticLogging);
    }

    /** 精简开关摘要: 只含影响调度行为的项, 随逐秒诊断日志输出。 */
    public String toShortLogString() {
        return String.format(Locale.ROOT,
                "reflex:%s mode:%s warp:%s(fps:%d,os:%s) boost:%s cap:%s(vrr:%s,custom:%d) pw:%s sem:%s manualOffset:%+.3fms",
                reflexEnabled ? "on" : "off",
                getLatencyBackendMode().name().toLowerCase(Locale.ROOT),
                getFrameWarpMode().name().toLowerCase(Locale.ROOT),
                frameWarpTargetFps,
                formatOverscanPercent(frameWarpOverscanXPercent, frameWarpOverscanYPercent),
                lowLatencyBoost ? "on" : "off",
                frameStartFpsCap ? "on" : "off",
                vrrAutoFpsCap ? "on" : "off",
                customFpsLimit,
                vulkanPresentWait ? "on" : "off",
                vulkanSemaphoreWait ? "on" : "off",
                manualSleepOffsetMs);
    }

    public static boolean isDevEnvironment() {
        try {
            // 1.13 ~ 26.3 有 SharedConstants.IS_RUNNING_IN_IDE；26.4 起该字段被移除。
            // 用反射读取可避免版本差异导致编译失败，并自动兼容 1.12.2 与 26.4+。
            Class<?> sc = Class.forName("net.minecraft.SharedConstants");
            if (sc.getField("IS_RUNNING_IN_IDE").getBoolean(null)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> fl = Class.forName("net.fabricmc.loader.api.FabricLoader");
            Object inst = fl.getMethod("getInstance").invoke(null);
            if ((boolean) fl.getMethod("isDevelopmentEnvironment").invoke(inst)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> fml = Class.forName("net.neoforged.fml.loading.FMLLoader");
            if (!(boolean) fml.getMethod("isProduction").invoke(null)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> fml = Class.forName("net.minecraftforge.fml.loading.FMLLoader");
            if (!(boolean) fml.getMethod("isProduction").invoke(null)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static void save() {
        Gson gson = new GsonBuilder().setPrettyPrinting().create();
        String json = gson.toJson(ModConfig.INSTANCE);
        File configFile = new File("config/reflex.json");
        try {
            File parent = configFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            try (FileWriter writer = new FileWriter(configFile)) {
                writer.write(json);
            }
            // 自己写的这次不算"外部改动", 刷新观测时间避免立刻触发一次多余的热重载
            lastSeenMtime = currentMtime();
        } catch (Exception e) {
            e.printStackTrace();
        }
        // 每次改动落盘后同步通知原生驱动后端，并把完整配置写入日志
        try {
            io.tythee.NativeLatencyBridge.onConfigChanged();
        } catch (Throwable ignored) {
        }
        try {
            io.tythee.ReflexClient.LOGGER.info(INSTANCE.toLogString());
        } catch (Throwable ignored) {
        }
    }
}