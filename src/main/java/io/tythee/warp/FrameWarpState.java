package io.tythee.warp;

import java.util.Locale;

/**
 * Frame Warp（软件异步/帧尾重投影）运行态与诊断观测桥接（纯 Java 8，跨版本零 Vulkan 依赖）。
 *
 * <p>供 F3 面板、诊断日志及配置系统读取当前重投影状态，不直接引用 LWJGL Vulkan 或 MC 26.4 类。</p>
 */
public final class FrameWarpState {
    public static final FrameWarpState INSTANCE = new FrameWarpState();

    private volatile boolean engineReady = false;
    private volatile boolean activeLastFrame = false;
    private volatile boolean mode6DoF = false;
    private volatile boolean irisDepthActive = false;
    private volatile boolean hudSeparated = false;
    private volatile boolean handLayered = false;
    private volatile boolean historyCacheActive = false;
    private volatile boolean asyncReceiverActive = false;
    private volatile String inactiveReason = "off";
    private volatile String faultReason = null;
    private volatile boolean overscanOomDegraded = false;
    private volatile String overscanOomDetail = null;
    private volatile boolean overscanSrPaused = false;
    private volatile boolean overscanGgtuPaused = false;
    private volatile boolean srScaledDepthActive = false;
    private volatile boolean asyncSrSwapchainDegraded = false;

    private volatile float lastDeltaYawDeg = 0.0f;
    private volatile float lastDeltaPitchDeg = 0.0f;
    private volatile float lastDeltaPosBlocks = 0.0f;

    private volatile double lastGpuWaitMs = 0.0;
    private volatile double lastWarpRecordMs = 0.0;
    private volatile double lastSavedLatencyMs = 0.0;
    private volatile long warpedFrameCount = 0L;
    private volatile long asyncPresentedCount = 0L;
    private volatile long decoupledTickOnlyCount = 0L;
    private volatile double asyncPresentHz = 0.0;
    private volatile int targetOutputFps = 0;
    private volatile int presentModeCode = -1;
    private volatile boolean vsyncActive = false;
    private volatile boolean vblankAligned = false;
    private volatile boolean dedicatedQueueActive = false;
    private volatile boolean asyncComputeQueueActive = false;
    private volatile int overscanXPercent = 0;
    private volatile int overscanYPercent = 0;

    private FrameWarpState() {
    }

    public void setEngineReady(boolean ready) {
        this.engineReady = ready;
        if (!ready) {
            this.activeLastFrame = false;
        }
    }

    public void setFault(String reason) {
        this.faultReason = reason;
        this.engineReady = false;
        this.activeLastFrame = false;
        this.asyncReceiverActive = false;
        this.asyncPresentHz = 0.0;
        this.inactiveReason = "fault";
    }

    public void clearFault() {
        this.faultReason = null;
        this.overscanOomDegraded = false;
        this.overscanOomDetail = null;
        this.overscanSrPaused = false;
        this.overscanGgtuPaused = false;
        this.srScaledDepthActive = false;
        this.asyncSrSwapchainDegraded = false;
    }

    public void setOverscanOomDegraded(int worldW, int worldH) {
        this.overscanOomDegraded = true;
        this.overscanOomDetail = (worldW > 0 && worldH > 0) ? (worldW + "x" + worldH) : null;
    }

    public void clearOverscanOomDegraded() {
        this.overscanOomDegraded = false;
        this.overscanOomDetail = null;
    }

    public boolean isOverscanOomDegraded() {
        return overscanOomDegraded;
    }

    public void setOverscanSrPaused(boolean paused) {
        this.overscanSrPaused = paused;
    }

    public boolean isOverscanSrPaused() {
        return overscanSrPaused;
    }

    public void setOverscanGgtuPaused(boolean paused) {
        this.overscanGgtuPaused = paused;
    }

    public boolean isOverscanGgtuPaused() {
        return overscanGgtuPaused;
    }

    public void setSrScaledDepthActive(boolean active) {
        this.srScaledDepthActive = active;
    }

    public boolean isSrScaledDepthActive() {
        return srScaledDepthActive;
    }

    public void setAsyncSrSwapchainDegraded(boolean degraded) {
        this.asyncSrSwapchainDegraded = degraded;
    }

    public boolean isAsyncSrSwapchainDegraded() {
        return asyncSrSwapchainDegraded;
    }

    public void recordBypass(String reason) {
        this.activeLastFrame = false;
        this.asyncReceiverActive = false;
        this.asyncPresentHz = 0.0;
        this.inactiveReason = (reason != null && !reason.isEmpty()) ? reason : "bypass";
    }

    public void onAsyncReceiverPaused() {
        this.activeLastFrame = false;
        this.asyncReceiverActive = false;
        this.asyncPresentHz = 0.0;
    }

    public void recordDecoupledTickOnly() {
        this.decoupledTickOnlyCount++;
    }

    public void recordAsyncPresent(
            boolean is6DoF,
            boolean irisActive,
            boolean hudSplit,
            boolean historyActive,
            float dYawDeg,
            float dPitchDeg,
            float dPosBlocks,
            double recordMs,
            double frameAgeMs,
            double presentHz) {
        recordAsyncPresent(is6DoF, irisActive, hudSplit, historyActive, false,
                dYawDeg, dPitchDeg, dPosBlocks, recordMs, frameAgeMs, presentHz);
    }

    public void recordAsyncPresent(
            boolean is6DoF,
            boolean irisActive,
            boolean hudSplit,
            boolean historyActive,
            boolean handLayeredActive,
            float dYawDeg,
            float dPitchDeg,
            float dPosBlocks,
            double recordMs,
            double frameAgeMs,
            double presentHz) {
        recordAsyncPresent(is6DoF, irisActive, hudSplit, historyActive, handLayeredActive,
                0, -1, false,
                dYawDeg, dPitchDeg, dPosBlocks, recordMs, frameAgeMs, presentHz);
    }

    public void recordAsyncPresent(
            boolean is6DoF,
            boolean irisActive,
            boolean hudSplit,
            boolean historyActive,
            boolean handLayeredActive,
            int targetFps,
            int vkPresentMode,
            boolean vblankPaced,
            float dYawDeg,
            float dPitchDeg,
            float dPosBlocks,
            double recordMs,
            double frameAgeMs,
            double presentHz) {
        recordAsyncPresent(is6DoF, irisActive, hudSplit, historyActive, handLayeredActive,
                targetFps, vkPresentMode, vblankPaced, false,
                dYawDeg, dPitchDeg, dPosBlocks, recordMs, frameAgeMs, presentHz);
    }

    public void recordAsyncPresent(
            boolean is6DoF,
            boolean irisActive,
            boolean hudSplit,
            boolean historyActive,
            boolean handLayeredActive,
            int targetFps,
            int vkPresentMode,
            boolean vblankPaced,
            boolean dedicatedQueue,
            float dYawDeg,
            float dPitchDeg,
            float dPosBlocks,
            double recordMs,
            double frameAgeMs,
            double presentHz) {
        boolean inferredVsync = vblankPaced || (vkPresentMode != FrameWarpPacing.MODE_IMMEDIATE && vkPresentMode >= 0);
        recordAsyncPresent(is6DoF, irisActive, hudSplit, historyActive, handLayeredActive,
                targetFps, vkPresentMode, inferredVsync, vblankPaced, dedicatedQueue,
                dYawDeg, dPitchDeg, dPosBlocks, recordMs, frameAgeMs, presentHz);
    }

    public void recordAsyncPresent(
            boolean is6DoF,
            boolean irisActive,
            boolean hudSplit,
            boolean historyActive,
            boolean handLayeredActive,
            int targetFps,
            int vkPresentMode,
            boolean vsyncEnabled,
            boolean vblankPaced,
            boolean dedicatedQueue,
            float dYawDeg,
            float dPitchDeg,
            float dPosBlocks,
            double recordMs,
            double frameAgeMs,
            double presentHz) {
        recordAsyncPresent(is6DoF, irisActive, hudSplit, historyActive, handLayeredActive,
                targetFps, vkPresentMode, vsyncEnabled, vblankPaced, dedicatedQueue, 0,
                dYawDeg, dPitchDeg, dPosBlocks, recordMs, frameAgeMs, presentHz);
    }

    public void recordAsyncPresent(
            boolean is6DoF,
            boolean irisActive,
            boolean hudSplit,
            boolean historyActive,
            boolean handLayeredActive,
            int targetFps,
            int vkPresentMode,
            boolean vsyncEnabled,
            boolean vblankPaced,
            boolean dedicatedQueue,
            int activeOverscanPercent,
            float dYawDeg,
            float dPitchDeg,
            float dPosBlocks,
            double recordMs,
            double frameAgeMs,
            double presentHz) {
        recordAsyncPresent(is6DoF, irisActive, hudSplit, historyActive, handLayeredActive,
                targetFps, vkPresentMode, vsyncEnabled, vblankPaced, dedicatedQueue,
                activeOverscanPercent, activeOverscanPercent,
                dYawDeg, dPitchDeg, dPosBlocks, recordMs, frameAgeMs, presentHz);
    }

    public void recordAsyncPresent(
            boolean is6DoF,
            boolean irisActive,
            boolean hudSplit,
            boolean historyActive,
            boolean handLayeredActive,
            int targetFps,
            int vkPresentMode,
            boolean vsyncEnabled,
            boolean vblankPaced,
            boolean dedicatedQueue,
            int activeOverscanXPercent,
            int activeOverscanYPercent,
            float dYawDeg,
            float dPitchDeg,
            float dPosBlocks,
            double recordMs,
            double frameAgeMs,
            double presentHz) {
        recordAsyncPresent(is6DoF, irisActive, hudSplit, historyActive, handLayeredActive,
                targetFps, vkPresentMode, vsyncEnabled, vblankPaced, dedicatedQueue, false,
                activeOverscanXPercent, activeOverscanYPercent,
                dYawDeg, dPitchDeg, dPosBlocks, recordMs, frameAgeMs, presentHz);
    }

    public void recordAsyncPresent(
            boolean is6DoF,
            boolean irisActive,
            boolean hudSplit,
            boolean historyActive,
            boolean handLayeredActive,
            int targetFps,
            int vkPresentMode,
            boolean vsyncEnabled,
            boolean vblankPaced,
            boolean dedicatedQueue,
            boolean asyncComputeQueue,
            int activeOverscanXPercent,
            int activeOverscanYPercent,
            float dYawDeg,
            float dPitchDeg,
            float dPosBlocks,
            double recordMs,
            double frameAgeMs,
            double presentHz) {
        this.activeLastFrame = true;
        this.asyncReceiverActive = true;
        this.mode6DoF = is6DoF;
        this.irisDepthActive = irisActive;
        this.hudSeparated = hudSplit;
        this.handLayered = handLayeredActive;
        this.historyCacheActive = historyActive;
        this.targetOutputFps = Math.max(0, targetFps);
        this.presentModeCode = vkPresentMode;
        this.vsyncActive = vsyncEnabled;
        this.vblankAligned = vblankPaced;
        this.dedicatedQueueActive = dedicatedQueue;
        this.asyncComputeQueueActive = dedicatedQueue && asyncComputeQueue;
        this.overscanXPercent = Math.max(0, activeOverscanXPercent);
        this.overscanYPercent = Math.max(0, activeOverscanYPercent);
        this.inactiveReason = null;
        this.lastDeltaYawDeg = dYawDeg;
        this.lastDeltaPitchDeg = dPitchDeg;
        this.lastDeltaPosBlocks = dPosBlocks;
        this.lastGpuWaitMs = 0.0;
        this.lastWarpRecordMs = recordMs;
        this.lastSavedLatencyMs = frameAgeMs;
        this.asyncPresentHz = presentHz;
        this.asyncPresentedCount++;
        this.warpedFrameCount++;
    }

    public void recordWarpedFrame(
            boolean is6DoF,
            boolean irisActive,
            boolean hudSplit,
            float dYawDeg,
            float dPitchDeg,
            float dPosBlocks,
            double gpuWaitMs,
            double recordMs,
            double savedMs) {
        recordWarpedFrame(is6DoF, irisActive, hudSplit, false, false,
                dYawDeg, dPitchDeg, dPosBlocks, gpuWaitMs, recordMs, savedMs);
    }

    public void recordWarpedFrame(
            boolean is6DoF,
            boolean irisActive,
            boolean hudSplit,
            boolean historyActive,
            float dYawDeg,
            float dPitchDeg,
            float dPosBlocks,
            double gpuWaitMs,
            double recordMs,
            double savedMs) {
        recordWarpedFrame(is6DoF, irisActive, hudSplit, historyActive, false,
                dYawDeg, dPitchDeg, dPosBlocks, gpuWaitMs, recordMs, savedMs);
    }

    public void recordWarpedFrame(
            boolean is6DoF,
            boolean irisActive,
            boolean hudSplit,
            boolean historyActive,
            boolean handLayeredActive,
            float dYawDeg,
            float dPitchDeg,
            float dPosBlocks,
            double gpuWaitMs,
            double recordMs,
            double savedMs) {
        recordWarpedFrame(is6DoF, irisActive, hudSplit, historyActive, handLayeredActive, 0,
                dYawDeg, dPitchDeg, dPosBlocks, gpuWaitMs, recordMs, savedMs);
    }

    public void recordWarpedFrame(
            boolean is6DoF,
            boolean irisActive,
            boolean hudSplit,
            boolean historyActive,
            boolean handLayeredActive,
            int activeOverscanPercent,
            float dYawDeg,
            float dPitchDeg,
            float dPosBlocks,
            double gpuWaitMs,
            double recordMs,
            double savedMs) {
        recordWarpedFrame(is6DoF, irisActive, hudSplit, historyActive, handLayeredActive,
                activeOverscanPercent, activeOverscanPercent,
                dYawDeg, dPitchDeg, dPosBlocks, gpuWaitMs, recordMs, savedMs);
    }

    public void recordWarpedFrame(
            boolean is6DoF,
            boolean irisActive,
            boolean hudSplit,
            boolean historyActive,
            boolean handLayeredActive,
            int activeOverscanXPercent,
            int activeOverscanYPercent,
            float dYawDeg,
            float dPitchDeg,
            float dPosBlocks,
            double gpuWaitMs,
            double recordMs,
            double savedMs) {
        this.activeLastFrame = true;
        this.asyncReceiverActive = false;
        this.mode6DoF = is6DoF;
        this.irisDepthActive = irisActive;
        this.hudSeparated = hudSplit;
        this.handLayered = handLayeredActive;
        this.historyCacheActive = historyActive;
        this.overscanXPercent = Math.max(0, activeOverscanXPercent);
        this.overscanYPercent = Math.max(0, activeOverscanYPercent);
        this.inactiveReason = null;
        this.lastDeltaYawDeg = dYawDeg;
        this.lastDeltaPitchDeg = dPitchDeg;
        this.lastDeltaPosBlocks = dPosBlocks;
        this.lastGpuWaitMs = gpuWaitMs;
        this.lastWarpRecordMs = recordMs;
        this.lastSavedLatencyMs = savedMs;
        this.warpedFrameCount++;
    }

    public boolean isEngineReady() {
        return engineReady;
    }

    public boolean isActiveLastFrame() {
        return activeLastFrame;
    }

    public String getFaultReason() {
        return faultReason;
    }

    public long getWarpedFrameCount() {
        return warpedFrameCount;
    }

    public boolean isAsyncReceiverActive() {
        return activeLastFrame && asyncReceiverActive;
    }

    public double getAsyncPresentHz() {
        return asyncPresentHz;
    }

    public int getTargetOutputFps() {
        return targetOutputFps;
    }

    public int getPresentModeCode() {
        return presentModeCode;
    }

    public boolean isVsyncActive() {
        return vsyncActive;
    }

    public boolean isVblankAligned() {
        return vblankAligned;
    }

    public boolean isDedicatedQueueActive() {
        return dedicatedQueueActive;
    }

    public boolean isAsyncComputeQueueActive() {
        return asyncComputeQueueActive;
    }

    public int getOverscanPercent() {
        return Math.max(overscanXPercent, overscanYPercent);
    }

    public int getOverscanXPercent() {
        return overscanXPercent;
    }

    public int getOverscanYPercent() {
        return overscanYPercent;
    }

    public boolean isMode6DoF() {
        return mode6DoF;
    }

    public double getLastFrameAgeMs() {
        return lastSavedLatencyMs;
    }

    public String getBadgeForF3() {
        if (!activeLastFrame) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        if (asyncReceiverActive && targetOutputFps > 0) {
            sb.append("Async ");
        }
        sb.append(mode6DoF ? "Warp 6DoF" : "Warp 3DoF");
        if (irisDepthActive) {
            sb.append("+Iris");
        }
        if (overscanXPercent > 0 || overscanYPercent > 0) {
            sb.append("+OS").append(io.tythee.config.ModConfig.formatOverscanPercent(overscanXPercent, overscanYPercent));
        }
        if (asyncReceiverActive) {
            if (targetOutputFps > 0) {
                sb.append(" @").append(targetOutputFps);
            } else {
                sb.append(" 1:1");
            }
            String vsBadge = FrameWarpPacing.presentModeBadge(presentModeCode, vsyncActive);
            if (vsBadge != null) {
                sb.append(' ').append(vsBadge);
            }
        }
        return sb.toString();
    }

    public String getStatusNoticeForF3() {
        if (faultReason != null && !faultReason.isEmpty()) {
            return "Frame Warp fault: " + faultReason;
        }
        if (overscanOomDegraded) {
            return (overscanOomDetail != null)
                    ? ("Overscan auto-disabled (VRAM limit at " + overscanOomDetail + "; lower % to retry)")
                    : "Overscan auto-disabled (VRAM limit; lower % to retry)";
        }
        if (asyncSrSwapchainDegraded) {
            return overscanSrPaused
                    ? "异步重投影已降级为同步，超视场已暂停 §7(SR 接管了交换链，呈现后端改 OpenGL 重启可恢复)"
                    : "异步重投影已降级为同步 §7(SR 接管了交换链，SR 呈现后端改 OpenGL 重启可恢复)";
        }
        if (overscanSrPaused) {
            return "Overscan auto-paused (SuperResolution active)";
        }
        if (overscanGgtuPaused) {
            return "Overscan auto-paused (GGTU active)";
        }
        return null;
    }

    public String getInternalsSuffix() {
        if (faultReason != null && !faultReason.isEmpty()) {
            return "warp{fault:" + faultReason + "}";
        }
        if (!activeLastFrame) {
            if ("off".equals(inactiveReason)) {
                return null;
            }
            return "warp{" + inactiveReason + "}";
        }
        String handTag = handLayered ? "layer" : (irisDepthActive ? "iris-mask" : "mask");
        String osTag = (overscanXPercent > 0 || overscanYPercent > 0)
                ? (" os:" + io.tythee.config.ModConfig.formatOverscanPercent(overscanXPercent, overscanYPercent))
                : (overscanOomDegraded
                        ? " os:oom-off"
                        : (overscanSrPaused ? " os:sr-off" : (overscanGgtuPaused ? " os:ggtu-off" : "")));
        if (srScaledDepthActive) {
            osTag = osTag + " srDepth:on";
        }
        if (asyncReceiverActive) {
            String tgtTag = (targetOutputFps > 0) ? Integer.toString(targetOutputFps) : "1:1";
            String vsTag = (presentModeCode >= 0) ? FrameWarpPacing.presentModeTag(presentModeCode) : "unk";
            if (vblankAligned) {
                vsTag = vsTag + "+vb";
            }
            return String.format(Locale.ROOT,
                    "warp{async %s iris:%s hud:%s hist:%s hand:%s%s q:%s tgt:%s vs:%s dYaw:%+.2f dPitch:%+.2f dPos:%.3f rx:%.1fHz age:%.2fms tk:%d n:%d}",
                    mode6DoF ? "6DoF" : "3DoF",
                    irisDepthActive ? "on" : "off",
                    hudSeparated ? "split" : "off",
                    historyCacheActive ? "on" : "off",
                    handTag,
                    osTag,
                    asyncComputeQueueActive ? "acmp" : (dedicatedQueueActive ? "ded" : "shr"),
                    tgtTag,
                    vsTag,
                    lastDeltaYawDeg,
                    lastDeltaPitchDeg,
                    lastDeltaPosBlocks,
                    asyncPresentHz,
                    lastSavedLatencyMs,
                    decoupledTickOnlyCount,
                    asyncPresentedCount);
        }
        if (asyncSrSwapchainDegraded) {
            osTag = osTag + " async:sr-vkpres";
        }
        return String.format(Locale.ROOT,
                "warp{%s iris:%s hud:%s hist:%s hand:%s%s dYaw:%+.2f dPitch:%+.2f dPos:%.3f wait:%.2fms save:%.2fms n:%d}",
                mode6DoF ? "6DoF" : "3DoF",
                irisDepthActive ? "on" : "off",
                hudSeparated ? "split" : "off",
                historyCacheActive ? "on" : "off",
                handTag,
                osTag,
                lastDeltaYawDeg,
                lastDeltaPitchDeg,
                lastDeltaPosBlocks,
                lastGpuWaitMs,
                lastSavedLatencyMs,
                warpedFrameCount);
    }
}