package io.tythee.warp;

//? if gte_26_3 {
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.util.Util;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.lang.ref.WeakReference;

/**
 * 主线程统一原版相机亚毫秒位姿采样器与显式事件驱动连续性纪元追踪器（仅主线程读写）。
 *
 * <p>职责边界：
 * <ul>
 *   <li>通过只读 {@link SubMsDeltaTracker} 补回 {@code Util.getMillis()} 截断掉的纳秒余数并严格钳制在 {@code [0, 1]}；</li>
 *   <li>直接调用原版 {@code Camera#update}、{@code Camera#extractRenderState} 与 {@code GameRenderer#bobHurt/bobView}，
 *       经 {@link FrameWarpMath#foldLocalViewPose} 刚体归一后发布至 {@link FrameMailbox}；</li>
 *   <li>仅由引擎精确语义（切维度/切世界/切附身实体、传送包/实体硬改坐标）递增 {@code continuityEpoch}，
 *       绝不做基于位移/速度阈值的黑盒猜测。</li>
 * </ul>
 * </p>
 */
final class LivePoseSampler {
    /**
     * 纯只读亚毫秒 {@link DeltaTracker} 包装器：不修改原版计时器状态、绝不越界外推。
     */
    private static final class SubMsDeltaTracker implements DeltaTracker {
        private DeltaTracker delegate;
        private float cachedPartialNotFrozen;
        private float cachedPartialIgnoreFreeze;
        private long effectiveMoveClockNs;

        void prepare(Minecraft mc) {
            long nowSys = System.nanoTime();
            long nowUtil = Util.getNanos();
            DeltaTracker base = (mc != null) ? mc.getDeltaTracker() : null;
            this.delegate = base;
            this.effectiveMoveClockNs = nowSys;
            if (base == null) {
                this.cachedPartialNotFrozen = 0.0f;
                this.cachedPartialIgnoreFreeze = 0.0f;
                return;
            }
            float baseP0 = base.getGameTimeDeltaPartialTick(false);
            float baseP1 = base.getGameTimeDeltaPartialTick(true);
            this.cachedPartialNotFrozen = baseP0;
            this.cachedPartialIgnoreFreeze = baseP1;
            if (mc.level == null || !(base instanceof DeltaTrackerTimerAccess timer)) {
                return;
            }
            long timerClockUtilNs = FrameWarpMath.resolveTimerClockNs(nowUtil, timer.reflex$getLastMs());
            long baseClockAgeNs = Math.max(0L, nowUtil - timerClockUtilNs);
            long baseClockSysNs = nowSys - baseClockAgeNs;
            this.effectiveMoveClockNs = baseClockSysNs;
            if (timer.reflex$isPaused() || mc.isPaused()) {
                return;
            }
            float mspt = mc.level.tickRateManager().millisecondsPerTick();
            if (!(mspt >= 1.0f && Float.isFinite(mspt))) {
                return;
            }
            double msptNs = (double) mspt * 1_000_000.0;
            long maxSubMsNs = Math.round(msptNs);
            long subMsNs = FrameWarpMath.computeSubMsRemainderNs(nowUtil, timer.reflex$getLastMs(), maxSubMsNs);
            if (subMsNs <= 0L) {
                return;
            }
            double extraTicks = (double) subMsNs / msptNs;
            if (!timer.reflex$isFrozen()) {
                double clampedP0D = Math.max(0.0, Math.min(1.0, (double) baseP0 + extraTicks));
                this.cachedPartialNotFrozen = (float) clampedP0D;
                double effectiveAdvTicks = Math.max(0.0, clampedP0D - (double) baseP0);
                long effectiveAdvNs = Math.round(effectiveAdvTicks * msptNs);
                this.effectiveMoveClockNs = Math.min(nowSys, baseClockSysNs + effectiveAdvNs);
            }
            this.cachedPartialIgnoreFreeze = (float) Math.max(0.0, Math.min(1.0, (double) baseP1 + extraTicks));
        }

        long getEffectiveMoveClockNs() {
            return effectiveMoveClockNs;
        }

        @Override
        public float getGameTimeDeltaTicks() {
            return (delegate != null) ? delegate.getGameTimeDeltaTicks() : 0.0f;
        }

        @Override
        public float getGameTimeDeltaPartialTick(boolean runsNormally) {
            return runsNormally ? cachedPartialIgnoreFreeze : cachedPartialNotFrozen;
        }

        @Override
        public float getRealtimeDeltaTicks() {
            return (delegate != null) ? delegate.getRealtimeDeltaTicks() : 0.0f;
        }
    }

    private final SubMsDeltaTracker subMsDeltaTracker = new SubMsDeltaTracker();
    private CameraRenderState scratchCameraState = null;
    private final PoseStack scratchPoseStack = new PoseStack();
    private final double[] liveEffPosScratch = new double[3];
    private final Matrix4f liveEffViewRotScratch = new Matrix4f();

    private long continuityEpoch = 1L;
    private WeakReference<Object> trackedLevelRef = null;
    private WeakReference<Entity> trackedEntityRef = null;

    long getContinuityEpoch() {
        return continuityEpoch;
    }

    void resetContinuityTracking(boolean bumpEpoch) {
        if (bumpEpoch) {
            continuityEpoch++;
        }
        trackedLevelRef = null;
        trackedEntityRef = null;
    }

    /** 仅在维度/世界或相机附着实体发生真实切换时递增 {@code continuityEpoch}。 */
    void updateCameraDomainContinuity(Minecraft mc, Camera cam) {
        Object curLevel = (mc != null) ? mc.level : null;
        Entity camEntity = (cam != null) ? cam.entity() : ((mc != null) ? mc.player : null);

        Object prevLevel = (trackedLevelRef != null) ? trackedLevelRef.get() : null;
        Entity prevEntity = (trackedEntityRef != null) ? trackedEntityRef.get() : null;
        if (curLevel == null || curLevel != prevLevel || camEntity != prevEntity) {
            resetContinuityTracking(prevLevel != null || prevEntity != null);
            trackedLevelRef = (curLevel != null) ? new WeakReference<>(curLevel) : null;
            trackedEntityRef = (camEntity != null) ? new WeakReference<>(camEntity) : null;
        }
    }

    /**
     * 上游 MC 精确传送事件入口（由 {@code ClientPacketListener} 硬传送包或 {@code Entity#snapTo/absSnapTo/teleportSetPosition} 触发）：
     * 仅当被硬改坐标的实体就是当前相机实体或其承载载具时递增 {@code continuityEpoch}。
     */
    void onClientEntityHardTeleport(Entity target) {
        if (target == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || !mc.isSameThread() || mc.level == null) {
            return;
        }
        Entity camEntity = null;
        if (mc.gameRenderer != null && mc.gameRenderer.mainCamera() != null) {
            camEntity = mc.gameRenderer.mainCamera().entity();
        }
        if (camEntity == null) {
            camEntity = mc.player;
        }
        if (camEntity == null) {
            return;
        }
        if (target == camEntity || target.hasIndirectPassenger(camEntity)) {
            continuityEpoch++;
        }
    }

    /**
     * 通过原版 {@code Camera#update} + {@code bobHurt/bobView} 采样最新标准名义相机位姿并原子发布到 {@link FrameMailbox}。
     */
    FrameMailbox.LiveCameraPose sampleAndPublish(
            Minecraft mc,
            FrameMailbox mailbox,
            boolean notifyReceiverIfChanged) {
        if (mc == null || mc.level == null || mc.gameRenderer == null || mailbox == null) {
            return null;
        }
        Camera cam = mc.gameRenderer.mainCamera();
        if (cam == null) {
            return null;
        }
        subMsDeltaTracker.prepare(mc);
        cam.update(subMsDeltaTracker);
        if (!cam.isInitialized() || cam.isDetached() || cam.isPanoramicMode()) {
            return null;
        }
        if (scratchCameraState == null) {
            scratchCameraState = new CameraRenderState();
        }
        cam.extractRenderState(scratchCameraState, subMsDeltaTracker);
        Vec3 pos = (scratchCameraState.pos != null) ? scratchCameraState.pos : cam.position();
        if (pos == null) {
            return null;
        }

        updateCameraDomainContinuity(mc, cam);

        scratchPoseStack.setIdentity();
        boolean applyBobView = mc.options != null && Boolean.TRUE.equals(mc.options.bobView().get());
        if (mc.gameRenderer instanceof GameRendererWarpAccess grAccess) {
            grAccess.reflex$applyCameraPoseEffects(scratchCameraState, scratchPoseStack, applyBobView);
        }
        boolean folded = FrameWarpMath.foldLocalViewPose(
                pos.x, pos.y, pos.z,
                scratchCameraState.viewRotationMatrix,
                scratchPoseStack.last().pose(),
                liveEffPosScratch,
                liveEffViewRotScratch);
        double pubX = folded ? liveEffPosScratch[0] : pos.x;
        double pubY = folded ? liveEffPosScratch[1] : pos.y;
        double pubZ = folded ? liveEffPosScratch[2] : pos.z;
        Matrix4fc pubViewRot = folded ? liveEffViewRotScratch : scratchCameraState.viewRotationMatrix;

        FrameMailbox.LiveCameraPose prevPose = mailbox.getLivePose();
        long nowSys = System.nanoTime();
        long pollNs = io.tythee.ReflexClient.getScheduler().getLastInputPollNs();
        long viewOriginNs = (pollNs > 0L && pollNs <= nowSys) ? pollNs : nowSys;
        long moveOriginNs = subMsDeltaTracker.getEffectiveMoveClockNs();
        FrameMailbox.LiveCameraPose curPose = mailbox.publishLivePose(
                viewOriginNs,
                moveOriginNs,
                pubX, pubY, pubZ,
                pos.x, pos.y, pos.z,
                scratchCameraState.yRot, scratchCameraState.xRot,
                pubViewRot,
                scratchCameraState.viewRotationMatrix,
                scratchCameraState.projectionMatrix,
                mc.level,
                continuityEpoch);
        if (notifyReceiverIfChanged && !curPose.isEquivalentTo(prevPose)) {
            AsyncWarpReceiver.INSTANCE.notifyWorkAvailable();
        }
        return curPose;
    }
}
//?}