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
        private long tickBoundaryGameSysNs;
        private long sampleSysNs;
        private double cachedMsptNs;
        private boolean cachedClockAdvancing;

        void prepare(Minecraft mc) {
            long nowSys = System.nanoTime();
            long nowUtil = Util.getNanos();
            DeltaTracker base = (mc != null) ? mc.getDeltaTracker() : null;
            this.delegate = base;
            this.sampleSysNs = nowSys;
            this.effectiveMoveClockNs = nowSys;
            this.tickBoundaryGameSysNs = 0L;
            this.cachedMsptNs = 0.0;
            this.cachedClockAdvancing = false;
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
            this.cachedMsptNs = msptNs;
            this.cachedClockAdvancing = true;
            double clampedBaseP0 = Math.max(0.0, Math.min(1.0, (double) baseP0));
            this.tickBoundaryGameSysNs = baseClockSysNs - Math.round(clampedBaseP0 * msptNs);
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

        long getTickBoundaryGameSysNs() {
            return tickBoundaryGameSysNs;
        }

        long getSampleSysNs() {
            return sampleSysNs;
        }

        double getCachedMsptNs() {
            return cachedMsptNs;
        }

        boolean isClockAdvancing() {
            return cachedClockAdvancing;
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
    private final TickTrajectoryBuffer tickTrajectoryBuffer = new TickTrajectoryBuffer();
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

    TickTrajectoryBuffer getTickTrajectoryBuffer() {
        return tickTrajectoryBuffer;
    }

    void resetContinuityTracking(boolean bumpEpoch) {
        if (bumpEpoch) {
            continuityEpoch++;
            tickTrajectoryBuffer.invalidateTrajectory();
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
            tickTrajectoryBuffer.invalidateTrajectory();
        }
    }

    /**
     * 通过原版 {@code Camera#update} + {@code bobHurt/bobView} 采样最新标准名义相机位姿并原子发布到 {@link FrameMailbox}。
     */
    FrameMailbox.LiveCameraPose sampleAndPublish(
            Minecraft mc,
            FrameMailbox mailbox,
            boolean notifyReceiverIfChanged) {
        return sampleAndPublish(mc, mailbox, notifyReceiverIfChanged, false, 0L);
    }

    /**
     * 在主线程采样最新相机位姿；若 {@code recordCompletedTickNow=true}（刚完成一次 {@code Minecraft#tick()}），
     * 同步把本次已算完的离散位移 {@code p0 -> p1} 推入无死区自适应 {@link TickTrajectoryBuffer} 并随位姿无锁发布。
     */
    FrameMailbox.LiveCameraPose sampleAndPublish(
            Minecraft mc,
            FrameMailbox mailbox,
            boolean notifyReceiverIfChanged,
            boolean recordCompletedTickNow,
            long completedTickStartNs) {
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

        // 提取当前 Tick 内有效相机端点与线性运动段，驱动无死区 Tick 轨迹缓冲（主路径）及冷启动单段现算（回退）；
        // 若检测到相机位置与原版插值公式偏差超过 1e-3 格（例如自定义轨迹相机 Mod），自动降级不启用现算，零兼容性冲突。
        boolean hasMoveSegment = false;
        boolean vanillaEndpointsValid = false;
        double ep0X = 0.0, ep0Y = 0.0, ep0Z = 0.0;
        double ep1X = 0.0, ep1Y = 0.0, ep1Z = 0.0;
        long moveSegAnchorNs = subMsDeltaTracker.getSampleSysNs();
        float moveSegBasePartial = 1.0f;
        double moveSegMsptNs = subMsDeltaTracker.getCachedMsptNs();
        double moveVelX = 0.0;
        double moveVelY = 0.0;
        double moveVelZ = 0.0;
        Entity camEntity = cam.entity();
        if (subMsDeltaTracker.isClockAdvancing()
                && moveSegMsptNs >= 1_000_000.0
                && camEntity != null
                && !mc.level.tickRateManager().isEntityFrozen(camEntity)) {
            float pNow = Math.max(0.0f, Math.min(1.0f, cam.getCameraEntityPartialTicks(subMsDeltaTracker)));
            moveSegBasePartial = pNow;
            float eyeCur = (cam instanceof CameraEyeHeightAccess eh) ? eh.reflex$getEyeHeight() : camEntity.getEyeHeight();
            float eyeOld = (cam instanceof CameraEyeHeightAccess eh) ? eh.reflex$getEyeHeightOld() : eyeCur;
            if (camEntity.isPassenger()
                    && camEntity.getVehicle() instanceof net.minecraft.world.entity.vehicle.minecart.Minecart cart
                    && cart.getBehavior() instanceof net.minecraft.world.entity.vehicle.minecart.NewMinecartBehavior nmb
                    && nmb.cartHasPosRotLerp()) {
                Vec3 cartStart = nmb.getCartLerpPosition(0.0f);
                Vec3 cartNow = nmb.getCartLerpPosition(pNow);
                Vec3 cartEnd = nmb.getCartLerpPosition(1.0f);
                if (cartStart != null && cartNow != null && cartEnd != null) {
                    double rideOffX = pos.x - cartNow.x;
                    double rideOffY = pos.y - cartNow.y;
                    double rideOffZ = pos.z - cartNow.z;
                    double dEye = (double) (eyeCur - eyeOld);
                    double p0X = cartStart.x + rideOffX;
                    double p0Y = cartStart.y + rideOffY - (double) pNow * dEye;
                    double p0Z = cartStart.z + rideOffZ;
                    double p1X = cartEnd.x + rideOffX;
                    double p1Y = cartEnd.y + rideOffY + (1.0 - (double) pNow) * dEye;
                    double p1Z = cartEnd.z + rideOffZ;
                    if (Double.isFinite(p0X) && Double.isFinite(p0Y) && Double.isFinite(p0Z)
                            && Double.isFinite(p1X) && Double.isFinite(p1Y) && Double.isFinite(p1Z)) {
                        ep0X = p0X; ep0Y = p0Y; ep0Z = p0Z;
                        ep1X = p1X; ep1Y = p1Y; ep1Z = p1Z;
                        vanillaEndpointsValid = true;
                    }
                    if (pNow < 0.999f) {
                        double invRem = 1.0 / (1.0 - (double) pNow);
                        double vx = (cartEnd.x - cartNow.x) * invRem;
                        double vy = (cartEnd.y - cartNow.y) * invRem + dEye;
                        double vz = (cartEnd.z - cartNow.z) * invRem;
                        if (Double.isFinite(vx) && Double.isFinite(vy) && Double.isFinite(vz)) {
                            moveVelX = vx;
                            moveVelY = vy;
                            moveVelZ = vz;
                            hasMoveSegment = true;
                        }
                    }
                }
            } else {
                double p0X = camEntity.xo;
                double p1X = camEntity.getX();
                double p0Y = camEntity.yo + (double) eyeOld;
                double p1Y = camEntity.getY() + (double) eyeCur;
                double p0Z = camEntity.zo;
                double p1Z = camEntity.getZ();
                double pd = (double) pNow;
                double expX = p0X + pd * (p1X - p0X);
                double expY = p0Y + pd * (p1Y - p0Y);
                double expZ = p0Z + pd * (p1Z - p0Z);
                if (Math.abs(pos.x - expX) < 1e-3
                        && Math.abs(pos.y - expY) < 1e-3
                        && Math.abs(pos.z - expZ) < 1e-3
                        && Double.isFinite(p0X) && Double.isFinite(p0Y) && Double.isFinite(p0Z)
                        && Double.isFinite(p1X) && Double.isFinite(p1Y) && Double.isFinite(p1Z)) {
                    ep0X = p0X; ep0Y = p0Y; ep0Z = p0Z;
                    ep1X = p1X; ep1Y = p1Y; ep1Z = p1Z;
                    vanillaEndpointsValid = true;
                    if (pNow < 1.0f) {
                        moveVelX = p1X - p0X;
                        moveVelY = p1Y - p0Y;
                        moveVelZ = p1Z - p0Z;
                        hasMoveSegment = true;
                    }
                }
            }
        }

        long nowSys = System.nanoTime();
        TickTrajectoryBuffer.Snapshot trajSnap = null;
        if (vanillaEndpointsValid) {
            if (recordCompletedTickNow) {
                trajSnap = tickTrajectoryBuffer.recordCompletedTick(
                        ep0X, ep0Y, ep0Z,
                        ep1X, ep1Y, ep1Z,
                        completedTickStartNs,
                        nowSys,
                        subMsDeltaTracker.getTickBoundaryGameSysNs(),
                        moveSegMsptNs,
                        continuityEpoch);
            } else {
                trajSnap = tickTrajectoryBuffer.getLatestSnapshot();
            }
        }

        FrameMailbox.LiveCameraPose prevPose = mailbox.getLivePose();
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
                continuityEpoch,
                hasMoveSegment,
                moveSegAnchorNs,
                moveSegBasePartial,
                moveSegMsptNs,
                moveVelX,
                moveVelY,
                moveVelZ,
                trajSnap);
        if (notifyReceiverIfChanged && !curPose.isEquivalentTo(prevPose)) {
            AsyncWarpReceiver.INSTANCE.notifyWorkAvailable();
        }
        return curPose;
    }
}
//?}