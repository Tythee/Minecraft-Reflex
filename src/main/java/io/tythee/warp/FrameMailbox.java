package io.tythee.warp;

//? if gte_26_3 {
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.lang.ref.WeakReference;

/**
 * MC 26.4 解耦式异步重投影帧信箱（4 槽环形信箱 + 实时真实相机位姿发布器）。
 *
 * <p>生产者（MC 主线程）与消费者（{@link AsyncWarpReceiver} 独立线程）的职责边界：
 * <ul>
 *   <li>主线程将世界颜色、世界深度、双位手部掩码与独立透明 HUD 写入空闲槽位，记录渲染时刻的精确相机位姿与
 *       {@code submitIndex} 后立刻交回控制权，绝不在帧尾阻塞等显卡；</li>
 *   <li>主线程在每一轮高频主循环中通过原版/Mod 共同驱动的 {@code Camera#update(DeltaTracker)}
 *       原子发布最新真实平滑插值位姿 {@link LiveCameraPose}，零猜测、零实体物理侵入；</li>
 *   <li>独立异步接收器线程只消费 {@code submitSemaphore >= slot.submitIndex} 的已完工槽位，
 *       读取最新 {@link LiveCameraPose} 做纯几何重投影上屏；4 槽保证「主线程写槽 / GPU 在途槽 /
 *       接收器当前槽 / 接收器历史槽」四方永不争用。</li>
 * </ul>
 * </p>
 */
public final class FrameMailbox {
    public static final int SLOT_COUNT = 4;

    /**
     * 主线程原子发布的最新标准相机位姿（不可变对象，供独立异步接收器无锁只读消费）。
     *
     * <p>黑盒契约：上游主线程已通过原版 {@code Camera} 与 {@code GameRenderer#bobHurt/bobView}
     * 完成所有视角晃动与 Mod 变换的刚体归一，此处仅携带标准无平移投影 {@code projMatrix}、
     * 有效视图旋转 {@code viewRot} 与有效世界坐标 {@code camPos}。</p>
     */
    public static final class LiveCameraPose {
        public final long sequence;
        public final long timestampNs;
        /** 本位姿视角朝向对应的真实鼠标轮询时刻（System.nanoTime 域）。 */
        public final long viewOriginNs;
        /** 本位姿相机位置对应的真实有效游戏时钟时刻（SubMsDeltaTracker 钳制后的连续时钟，剥离 +1t 前）。 */
        public final long moveOriginNs;
        public final double camPosX;
        public final double camPosY;
        public final double camPosZ;
        public final double rawCamPosX;
        public final double rawCamPosY;
        public final double rawCamPosZ;
        public final float yRot;
        public final float xRot;
        public final Matrix4f viewRot = new Matrix4f();
        public final Matrix4f rawViewRot = new Matrix4f();
        public final Matrix4f projMatrix = new Matrix4f();
        public final boolean hasProjMatrix;
        public final boolean valid;
        public final WeakReference<Object> levelRef;
        public final long continuityEpoch;
        /** 异步位置现算运动段（当前 Tick 内严格钳制在 [moveSegBasePartial, 1.0]，绝不跨 Tick 外推）。 */
        public final boolean hasMoveSegment;
        public final long moveSegAnchorNs;
        public final float moveSegBasePartial;
        public final double moveSegMsptNs;
        public final double moveVelX;
        public final double moveVelY;
        public final double moveVelZ;
        /** 异步 6DoF 专用无死区自适应 Tick 轨迹快照（零外推，覆盖任意时刻的慢 Tick 与抖动插值）。 */
        public final TickTrajectoryBuffer.Snapshot tickTrajectory;

        public LiveCameraPose(
                long sequence,
                long timestampNs,
                double camPosX,
                double camPosY,
                double camPosZ,
                float yRot,
                float xRot,
                Matrix4fc viewRotMatrix,
                Object levelObj) {
            this(sequence, timestampNs, timestampNs, timestampNs,
                    camPosX, camPosY, camPosZ,
                    camPosX, camPosY, camPosZ,
                    yRot, xRot,
                    viewRotMatrix, viewRotMatrix, null, levelObj, 0L);
        }

        public LiveCameraPose(
                long sequence,
                long timestampNs,
                double camPosX,
                double camPosY,
                double camPosZ,
                double rawCamPosX,
                double rawCamPosY,
                double rawCamPosZ,
                float yRot,
                float xRot,
                Matrix4fc viewRotMatrix,
                Matrix4fc rawViewRotMatrix,
                Matrix4fc projMatrix,
                Object levelObj,
                long continuityEpoch) {
            this(sequence, timestampNs, timestampNs, timestampNs,
                    camPosX, camPosY, camPosZ,
                    rawCamPosX, rawCamPosY, rawCamPosZ,
                    yRot, xRot,
                    viewRotMatrix, rawViewRotMatrix, projMatrix, levelObj, continuityEpoch);
        }

        public LiveCameraPose(
                long sequence,
                long timestampNs,
                long viewOriginNs,
                long moveOriginNs,
                double camPosX,
                double camPosY,
                double camPosZ,
                double rawCamPosX,
                double rawCamPosY,
                double rawCamPosZ,
                float yRot,
                float xRot,
                Matrix4fc viewRotMatrix,
                Matrix4fc rawViewRotMatrix,
                Matrix4fc projMatrix,
                Object levelObj,
                long continuityEpoch) {
            this(sequence, timestampNs, viewOriginNs, moveOriginNs,
                    camPosX, camPosY, camPosZ,
                    rawCamPosX, rawCamPosY, rawCamPosZ,
                    yRot, xRot,
                    viewRotMatrix, rawViewRotMatrix, projMatrix,
                    levelObj, continuityEpoch,
                    false, 0L, 1.0f, 0.0, 0.0, 0.0, 0.0);
        }

        public LiveCameraPose(
                long sequence,
                long timestampNs,
                long viewOriginNs,
                long moveOriginNs,
                double camPosX,
                double camPosY,
                double camPosZ,
                double rawCamPosX,
                double rawCamPosY,
                double rawCamPosZ,
                float yRot,
                float xRot,
                Matrix4fc viewRotMatrix,
                Matrix4fc rawViewRotMatrix,
                Matrix4fc projMatrix,
                Object levelObj,
                long continuityEpoch,
                boolean hasMoveSegment,
                long moveSegAnchorNs,
                float moveSegBasePartial,
                double moveSegMsptNs,
                double moveVelX,
                double moveVelY,
                double moveVelZ) {
            this(sequence, timestampNs, viewOriginNs, moveOriginNs,
                    camPosX, camPosY, camPosZ,
                    rawCamPosX, rawCamPosY, rawCamPosZ,
                    yRot, xRot,
                    viewRotMatrix, rawViewRotMatrix, projMatrix,
                    levelObj, continuityEpoch,
                    hasMoveSegment, moveSegAnchorNs, moveSegBasePartial, moveSegMsptNs,
                    moveVelX, moveVelY, moveVelZ, null);
        }

        public LiveCameraPose(
                long sequence,
                long timestampNs,
                long viewOriginNs,
                long moveOriginNs,
                double camPosX,
                double camPosY,
                double camPosZ,
                double rawCamPosX,
                double rawCamPosY,
                double rawCamPosZ,
                float yRot,
                float xRot,
                Matrix4fc viewRotMatrix,
                Matrix4fc rawViewRotMatrix,
                Matrix4fc projMatrix,
                Object levelObj,
                long continuityEpoch,
                boolean hasMoveSegment,
                long moveSegAnchorNs,
                float moveSegBasePartial,
                double moveSegMsptNs,
                double moveVelX,
                double moveVelY,
                double moveVelZ,
                TickTrajectoryBuffer.Snapshot tickTrajectory) {
            this.sequence = sequence;
            this.timestampNs = timestampNs;
            this.viewOriginNs = (viewOriginNs > 0L) ? viewOriginNs : timestampNs;
            this.moveOriginNs = (moveOriginNs > 0L) ? moveOriginNs : timestampNs;
            this.camPosX = camPosX;
            this.camPosY = camPosY;
            this.camPosZ = camPosZ;
            this.rawCamPosX = rawCamPosX;
            this.rawCamPosY = rawCamPosY;
            this.rawCamPosZ = rawCamPosZ;
            this.yRot = yRot;
            this.xRot = xRot;
            if (viewRotMatrix != null) {
                this.viewRot.set(viewRotMatrix);
            }
            if (rawViewRotMatrix != null) {
                this.rawViewRot.set(rawViewRotMatrix);
            } else if (viewRotMatrix != null) {
                this.rawViewRot.set(viewRotMatrix);
            }
            if (projMatrix != null) {
                this.projMatrix.set(projMatrix);
                this.hasProjMatrix = true;
            } else {
                this.hasProjMatrix = false;
            }
            this.valid = viewRotMatrix != null
                    && Double.isFinite(camPosX) && Double.isFinite(camPosY) && Double.isFinite(camPosZ);
            this.levelRef = (levelObj != null) ? new WeakReference<>(levelObj) : null;
            this.continuityEpoch = continuityEpoch;
            boolean segValid = hasMoveSegment
                    && moveSegAnchorNs > 0L
                    && Float.isFinite(moveSegBasePartial)
                    && Double.isFinite(moveSegMsptNs) && moveSegMsptNs >= 1_000_000.0
                    && Double.isFinite(moveVelX) && Double.isFinite(moveVelY) && Double.isFinite(moveVelZ);
            this.hasMoveSegment = segValid;
            this.moveSegAnchorNs = segValid ? moveSegAnchorNs : 0L;
            this.moveSegBasePartial = segValid ? Math.max(0.0f, Math.min(1.0f, moveSegBasePartial)) : 1.0f;
            this.moveSegMsptNs = segValid ? moveSegMsptNs : 0.0;
            this.moveVelX = segValid ? moveVelX : 0.0;
            this.moveVelY = segValid ? moveVelY : 0.0;
            this.moveVelZ = segValid ? moveVelZ : 0.0;
            this.tickTrajectory = (tickTrajectory != null && tickTrajectory.isUsable()
                    && tickTrajectory.continuityEpoch == continuityEpoch)
                    ? tickTrajectory : null;
        }

        /**
         * 优先使用无死区自适应 Tick 轨迹缓冲与平滑播放头在任意时刻 {@code evalTimeNs} 无锁现算精确 6DoF 相机坐标；
         * 当尚未积累首批 Tick 轨迹或自定义相机 Mod 接管位置时，自动无缝回退至单段现算或静态坐标。
         */
        public long evaluatePositionAt(
                long evalTimeNs,
                boolean useFoldedSpace,
                TickTrajectoryBuffer.Playhead playhead,
                double[] outPos) {
            if (this.tickTrajectory != null && playhead != null) {
                double offX = useFoldedSpace ? (this.camPosX - this.rawCamPosX) : 0.0;
                double offY = useFoldedSpace ? (this.camPosY - this.rawCamPosY) : 0.0;
                double offZ = useFoldedSpace ? (this.camPosZ - this.rawCamPosZ) : 0.0;
                long clk = playhead.evaluate(this.tickTrajectory, evalTimeNs, offX, offY, offZ, outPos);
                if (clk > 0L) {
                    return clk;
                }
            }
            return evaluatePositionAt(evalTimeNs, useFoldedSpace, outPos);
        }

        /**
         * 在异步接收器线程按当前单调时钟 {@code evalTimeNs} 无锁现算精确亚毫秒相机坐标与有效移动出厂时刻：
         * 严格限制在当前已模拟完成的 Tick 区间 {@code [moveSegBasePartial, 1.0]} 内，绝不跨 Tick 外推。
         *
         * @param evalTimeNs     评估时刻（System.nanoTime 域）
         * @param useFoldedSpace true 取刚体归一坐标 {@code camPos}，false 取原始坐标 {@code rawCamPos}
         * @param outPos         长度 >= 3 的输出数组 {@code [x, y, z]}
         * @return 对应的有效移动出厂时刻（System.nanoTime 域）
         */
        public long evaluatePositionAt(long evalTimeNs, boolean useFoldedSpace, double[] outPos) {
            double bx = useFoldedSpace ? this.camPosX : this.rawCamPosX;
            double by = useFoldedSpace ? this.camPosY : this.rawCamPosY;
            double bz = useFoldedSpace ? this.camPosZ : this.rawCamPosZ;
            if (!this.hasMoveSegment || this.moveSegMsptNs < 1_000_000.0 || evalTimeNs <= this.moveSegAnchorNs) {
                outPos[0] = bx;
                outPos[1] = by;
                outPos[2] = bz;
                return this.moveOriginNs;
            }
            double remTicks = Math.max(0.0, 1.0 - (double) this.moveSegBasePartial);
            if (remTicks <= 0.0) {
                outPos[0] = bx;
                outPos[1] = by;
                outPos[2] = bz;
                return this.moveOriginNs;
            }
            double dtNs = (double) (evalTimeNs - this.moveSegAnchorNs);
            double advTicks = Math.min(remTicks, dtNs / this.moveSegMsptNs);
            if (advTicks <= 0.0) {
                outPos[0] = bx;
                outPos[1] = by;
                outPos[2] = bz;
                return this.moveOriginNs;
            }
            outPos[0] = bx + this.moveVelX * advTicks;
            outPos[1] = by + this.moveVelY * advTicks;
            outPos[2] = bz + this.moveVelZ * advTicks;
            long advNs = Math.round(advTicks * this.moveSegMsptNs);
            long baseMoveClock = (this.moveOriginNs > 0L) ? this.moveOriginNs : this.moveSegAnchorNs;
            return Math.min(evalTimeNs, baseMoveClock + advNs);
        }

        /** 完整比对世界归属、连续性纪元、双精度坐标、运动段速度、3x3 视图旋转矩阵与投影内参。 */
        public boolean isEquivalentTo(LiveCameraPose other) {
            if (other == null || !this.valid || !other.valid) {
                return false;
            }
            if (this.continuityEpoch != other.continuityEpoch) {
                return false;
            }
            Object l1 = (this.levelRef != null) ? this.levelRef.get() : null;
            Object l2 = (other.levelRef != null) ? other.levelRef.get() : null;
            if (l1 != l2) {
                return false;
            }
            if (Math.abs(this.camPosX - other.camPosX) >= 1e-6
                    || Math.abs(this.camPosY - other.camPosY) >= 1e-6
                    || Math.abs(this.camPosZ - other.camPosZ) >= 1e-6) {
                return false;
            }
            if (this.hasMoveSegment != other.hasMoveSegment) {
                return false;
            }
            if (this.tickTrajectory != other.tickTrajectory) {
                return false;
            }
            if (this.hasMoveSegment
                    && (Math.abs(this.moveVelX - other.moveVelX) >= 1e-6
                        || Math.abs(this.moveVelY - other.moveVelY) >= 1e-6
                        || Math.abs(this.moveVelZ - other.moveVelZ) >= 1e-6)) {
                return false;
            }
            if (!matricesClose(this.viewRot, other.viewRot)) {
                return false;
            }
            if (this.hasProjMatrix != other.hasProjMatrix) {
                return false;
            }
            return !this.hasProjMatrix || matricesClose4x4(this.projMatrix, other.projMatrix);
        }

        public static boolean matricesClose(Matrix4fc a, Matrix4fc b) {
            if (a == null || b == null) {
                return false;
            }
            return Math.abs(a.m00() - b.m00()) < 1e-5f
                    && Math.abs(a.m01() - b.m01()) < 1e-5f
                    && Math.abs(a.m02() - b.m02()) < 1e-5f
                    && Math.abs(a.m10() - b.m10()) < 1e-5f
                    && Math.abs(a.m11() - b.m11()) < 1e-5f
                    && Math.abs(a.m12() - b.m12()) < 1e-5f
                    && Math.abs(a.m20() - b.m20()) < 1e-5f
                    && Math.abs(a.m21() - b.m21()) < 1e-5f
                    && Math.abs(a.m22() - b.m22()) < 1e-5f;
        }

        public static boolean matricesClose4x4(Matrix4fc a, Matrix4fc b) {
            return matricesClose4x4(a, b, 1e-4f);
        }

        public static boolean matricesClose4x4(Matrix4fc a, Matrix4fc b, float eps) {
            if (a == null || b == null) {
                return false;
            }
            return Math.abs(a.m00() - b.m00()) < eps
                    && Math.abs(a.m01() - b.m01()) < eps
                    && Math.abs(a.m02() - b.m02()) < eps
                    && Math.abs(a.m03() - b.m03()) < eps
                    && Math.abs(a.m10() - b.m10()) < eps
                    && Math.abs(a.m11() - b.m11()) < eps
                    && Math.abs(a.m12() - b.m12()) < eps
                    && Math.abs(a.m13() - b.m13()) < eps
                    && Math.abs(a.m20() - b.m20()) < eps
                    && Math.abs(a.m21() - b.m21()) < eps
                    && Math.abs(a.m22() - b.m22()) < eps
                    && Math.abs(a.m23() - b.m23()) < eps
                    && Math.abs(a.m30() - b.m30()) < eps
                    && Math.abs(a.m31() - b.m31()) < eps
                    && Math.abs(a.m32() - b.m32()) < eps
                    && Math.abs(a.m33() - b.m33()) < eps;
        }
    }

    /**
     * 单个帧信箱槽位的元数据（对应 {@link VulkanFrameWarpEngine} 中的同索引 GPU 纹理组）。
     */
    public static final class FrameSlot {
        public final int index;
        public boolean populated = false;
        public long frameSeq = 0L;
        public long reflexFrameId = 0L;
        public long submitIndex = 0L;
        public long extractTimestampNs = 0L;
        /** 该世界帧对应的输入轮询时刻（当 livePose 不可用回退旧旋转时的视角出厂时刻）。 */
        public long viewOriginNs = 0L;
        /** 该世界帧对应的 advanceGameTime 冻结游戏时钟时刻（世界与未 6DoF 推进时的移动出厂时刻）。 */
        public long worldOriginNs = 0L;
        public long continuityEpoch = 0L;
        public int width = 0;
        public int height = 0;
        public int dstWidth = 0;
        public int dstHeight = 0;
        public int marginX = 0;
        public int marginY = 0;
        public int overscanXPercent = 0;
        public int overscanYPercent = 0;
        public boolean exactCenterCrop = true;
        public boolean mode6DoF = false;
        public boolean hasHud = false;
        public boolean hasHandMask = false;
        public boolean handLayered = false;
        public boolean irisActive = false;
        /** 为 true 表示本槽已完成刚体归一（projMatrix 为纯透视投影），允许接收器直接消费实时透视投影（如疾跑 FOV）。 */
        public boolean canUseLiveProj = false;
        public double camPosX = 0.0;
        public double camPosY = 0.0;
        public double camPosZ = 0.0;
        public float oldYRot = 0.0f;
        public float oldXRot = 0.0f;
        /** 名义显示投影矩阵（用于静止帧比较与实时投影不可用时的默认目标投影）。 */
        public final Matrix4f projMatrix = new Matrix4f();
        public final Matrix4f oldViewRot = new Matrix4f();
        /** 世界渲染实际使用的 VP（开启超视场时含外扩视场角）。 */
        public final Matrix4f oldVP = new Matrix4f();
        public final Matrix4f invOldVP = new Matrix4f();
        /** 名义显示 VP（与 {@code livePose.projMatrix * livePose.viewRot} 同域，用于精确恒等判别与回退）。 */
        public final Matrix4f nominalVP = new Matrix4f();
        public final Matrix4f invNominalVP = new Matrix4f();
        public WeakReference<Object> levelRef = null;

        FrameSlot(int index) {
            this.index = index;
        }

        void clear() {
            populated = false;
            frameSeq = 0L;
            reflexFrameId = 0L;
            submitIndex = 0L;
            extractTimestampNs = 0L;
            viewOriginNs = 0L;
            worldOriginNs = 0L;
            continuityEpoch = 0L;
            width = 0;
            height = 0;
            dstWidth = 0;
            dstHeight = 0;
            marginX = 0;
            marginY = 0;
            overscanXPercent = 0;
            overscanYPercent = 0;
            exactCenterCrop = true;
            mode6DoF = false;
            hasHud = false;
            hasHandMask = false;
            handLayered = false;
            irisActive = false;
            canUseLiveProj = false;
            levelRef = null;
        }
    }

    /** 接收器借用的一组（当前已完工帧 + 可选上一已完工历史帧）。 */
    public static final class AcquiredPair {
        public FrameSlot current;
        public FrameSlot history;
    }

    private final FrameSlot[] slots = new FrameSlot[SLOT_COUNT];
    private int writingSlot = -1;
    private int receiverCurSlot = -1;
    private int receiverHistSlot = -1;
    private long nextFrameSeq = 1L;
    private long nextPoseSeq = 1L;

    private volatile LiveCameraPose livePose = null;
    private volatile long latestSubmittedIndex = 0L;
    private volatile long latestSubmittedFrameSeq = 0L;

    public FrameMailbox() {
        for (int i = 0; i < SLOT_COUNT; i++) {
            slots[i] = new FrameSlot(i);
        }
    }

    /** 主线程无条件发布最新标准相机位姿（无锁，不做生产端过滤；静止去重由消费端按自身上次呈现位姿比对）。 */
    public LiveCameraPose publishLivePose(
            double camPosX,
            double camPosY,
            double camPosZ,
            float yRot,
            float xRot,
            Matrix4fc viewRotMatrix,
            Object levelObj) {
        return publishLivePose(
                camPosX, camPosY, camPosZ,
                camPosX, camPosY, camPosZ,
                yRot, xRot,
                viewRotMatrix, viewRotMatrix, null, levelObj, 0L);
    }

    public LiveCameraPose publishLivePose(
            double camPosX,
            double camPosY,
            double camPosZ,
            double rawCamPosX,
            double rawCamPosY,
            double rawCamPosZ,
            float yRot,
            float xRot,
            Matrix4fc viewRotMatrix,
            Matrix4fc rawViewRotMatrix,
            Matrix4fc projMatrix,
            Object levelObj,
            long continuityEpoch) {
        long nowNs = System.nanoTime();
        return publishLivePose(
                nowNs, nowNs,
                camPosX, camPosY, camPosZ,
                rawCamPosX, rawCamPosY, rawCamPosZ,
                yRot, xRot,
                viewRotMatrix, rawViewRotMatrix, projMatrix,
                levelObj, continuityEpoch);
    }

    public LiveCameraPose publishLivePose(
            long viewOriginNs,
            long moveOriginNs,
            double camPosX,
            double camPosY,
            double camPosZ,
            double rawCamPosX,
            double rawCamPosY,
            double rawCamPosZ,
            float yRot,
            float xRot,
            Matrix4fc viewRotMatrix,
            Matrix4fc rawViewRotMatrix,
            Matrix4fc projMatrix,
            Object levelObj,
            long continuityEpoch) {
        return publishLivePose(
                viewOriginNs, moveOriginNs,
                camPosX, camPosY, camPosZ,
                rawCamPosX, rawCamPosY, rawCamPosZ,
                yRot, xRot,
                viewRotMatrix, rawViewRotMatrix, projMatrix,
                levelObj, continuityEpoch,
                false, 0L, 1.0f, 0.0, 0.0, 0.0, 0.0);
    }

    public LiveCameraPose publishLivePose(
            long viewOriginNs,
            long moveOriginNs,
            double camPosX,
            double camPosY,
            double camPosZ,
            double rawCamPosX,
            double rawCamPosY,
            double rawCamPosZ,
            float yRot,
            float xRot,
            Matrix4fc viewRotMatrix,
            Matrix4fc rawViewRotMatrix,
            Matrix4fc projMatrix,
            Object levelObj,
            long continuityEpoch,
            boolean hasMoveSegment,
            long moveSegAnchorNs,
            float moveSegBasePartial,
            double moveSegMsptNs,
            double moveVelX,
            double moveVelY,
            double moveVelZ) {
        return publishLivePose(
                viewOriginNs, moveOriginNs,
                camPosX, camPosY, camPosZ,
                rawCamPosX, rawCamPosY, rawCamPosZ,
                yRot, xRot,
                viewRotMatrix, rawViewRotMatrix, projMatrix,
                levelObj, continuityEpoch,
                hasMoveSegment, moveSegAnchorNs, moveSegBasePartial, moveSegMsptNs,
                moveVelX, moveVelY, moveVelZ, null);
    }

    public LiveCameraPose publishLivePose(
            long viewOriginNs,
            long moveOriginNs,
            double camPosX,
            double camPosY,
            double camPosZ,
            double rawCamPosX,
            double rawCamPosY,
            double rawCamPosZ,
            float yRot,
            float xRot,
            Matrix4fc viewRotMatrix,
            Matrix4fc rawViewRotMatrix,
            Matrix4fc projMatrix,
            Object levelObj,
            long continuityEpoch,
            boolean hasMoveSegment,
            long moveSegAnchorNs,
            float moveSegBasePartial,
            double moveSegMsptNs,
            double moveVelX,
            double moveVelY,
            double moveVelZ,
            TickTrajectoryBuffer.Snapshot tickTrajectory) {
        long nowNs = System.nanoTime();
        LiveCameraPose pose = new LiveCameraPose(
                nextPoseSeq++,
                nowNs,
                viewOriginNs,
                moveOriginNs,
                camPosX, camPosY, camPosZ,
                rawCamPosX, rawCamPosY, rawCamPosZ,
                yRot, xRot,
                viewRotMatrix,
                rawViewRotMatrix,
                projMatrix,
                levelObj,
                continuityEpoch,
                hasMoveSegment,
                moveSegAnchorNs,
                moveSegBasePartial,
                moveSegMsptNs,
                moveVelX,
                moveVelY,
                moveVelZ,
                tickTrajectory);
        this.livePose = pose;
        return pose;
    }

    public LiveCameraPose getLivePose() {
        return livePose;
    }

    public void clearLivePose() {
        this.livePose = null;
    }

    public long getLatestSubmittedIndex() {
        return latestSubmittedIndex;
    }

    public long getLatestSubmittedFrameSeq() {
        return latestSubmittedFrameSeq;
    }

    /** 统计信箱中尚未在 GPU 上完工的真实世界帧数（不受帧内资源上传/光影额外 submit 序号递增干扰）。 */
    public synchronized int countInFlightSlots(long completedSubmitIndex) {
        int count = 0;
        for (int i = 0; i < SLOT_COUNT; i++) {
            FrameSlot s = slots[i];
            if (s.populated && s.submitIndex > completedSubmitIndex) {
                count++;
            }
        }
        return count;
    }

    /** 返回信箱中最早一个尚未在 GPU 上完工的世界帧 submitIndex（0 表示全部已完工）。 */
    public synchronized long getEarliestInFlightSubmitIndex(long completedSubmitIndex) {
        long earliest = 0L;
        for (int i = 0; i < SLOT_COUNT; i++) {
            FrameSlot s = slots[i];
            if (s.populated && s.submitIndex > completedSubmitIndex) {
                if (earliest == 0L || s.submitIndex < earliest) {
                    earliest = s.submitIndex;
                }
            }
        }
        return earliest;
    }

    /**
     * 主线程为即将录制的下一帧挑选一个空闲写入槽：
     * 严格避开接收器正在读的 {@code receiverCurSlot / receiverHistSlot} 与最新已提交的槽位，
     * 从剩余槽位中挑最旧（或未填充）的一个。
     *
     * @return 空闲槽索引 {@code [0, SLOT_COUNT)}，若无可用（理论上 4 槽不会发生）返回 {@code -1}
     */
    public synchronized int acquireWriteSlot(long completedSubmitIndex) {
        int latestSlot = findLatestPopulatedSlotLocked();
        int bestIdx = -1;
        long bestSeq = Long.MAX_VALUE;
        for (int i = 0; i < SLOT_COUNT; i++) {
            if (i == receiverCurSlot || i == receiverHistSlot || i == latestSlot) {
                continue;
            }
            FrameSlot s = slots[i];
            if (s.populated && s.submitIndex > completedSubmitIndex) {
                continue;
            }
            long key = s.populated ? s.frameSeq : 0L;
            if (key < bestSeq) {
                bestSeq = key;
                bestIdx = i;
            }
        }
        if (bestIdx < 0) {
            for (int i = 0; i < SLOT_COUNT; i++) {
                if (i == receiverCurSlot || i == receiverHistSlot) {
                    continue;
                }
                FrameSlot s = slots[i];
                if (s.populated && s.submitIndex > completedSubmitIndex) {
                    continue;
                }
                long key = s.populated ? s.frameSeq : 0L;
                if (key < bestSeq) {
                    bestSeq = key;
                    bestIdx = i;
                }
            }
        }
        writingSlot = bestIdx;
        if (bestIdx >= 0) {
            slots[bestIdx].clear();
        }
        return bestIdx;
    }

    public synchronized int getWritingSlot() {
        return writingSlot;
    }

    /** 取消本次未提交的写入槽。 */
    public synchronized void abortWriteSlot() {
        if (writingSlot >= 0) {
            slots[writingSlot].clear();
            writingSlot = -1;
        }
    }

    /**
     * 主线程在 {@code CommandEncoder#submit()} 之前提交该槽位元数据并释放写入锁定。
     * 接收器只会在 {@code submitSemaphore >= submitIndex} 时消费它。
     */
    public synchronized FrameSlot commitWriteSlot(
            long submitIndex,
            long extractTimestampNs,
            int width,
            int height,
            boolean mode6DoF,
            boolean hasHud,
            boolean hasHandMask,
            boolean irisActive,
            double camPosX,
            double camPosY,
            double camPosZ,
            float oldYRot,
            float oldXRot,
            Matrix4fc projMatrix,
            Matrix4fc oldViewRot,
            Matrix4fc oldVP,
            Matrix4fc invOldVP,
            Object levelObj) {
        return commitWriteSlot(
                submitIndex, extractTimestampNs, width, height,
                mode6DoF, hasHud, hasHandMask, false, irisActive,
                camPosX, camPosY, camPosZ, oldYRot, oldXRot,
                projMatrix, oldViewRot, oldVP, invOldVP, levelObj);
    }

    public synchronized FrameSlot commitWriteSlot(
            long submitIndex,
            long extractTimestampNs,
            int width,
            int height,
            boolean mode6DoF,
            boolean hasHud,
            boolean hasHandMask,
            boolean handLayered,
            boolean irisActive,
            double camPosX,
            double camPosY,
            double camPosZ,
            float oldYRot,
            float oldXRot,
            Matrix4fc projMatrix,
            Matrix4fc oldViewRot,
            Matrix4fc oldVP,
            Matrix4fc invOldVP,
            Object levelObj) {
        return commitWriteSlot(
                0L, submitIndex, extractTimestampNs, 0L, width, height,
                mode6DoF, hasHud, hasHandMask, handLayered, irisActive, false,
                camPosX, camPosY, camPosZ, oldYRot, oldXRot,
                projMatrix, oldViewRot, oldVP, invOldVP, levelObj);
    }

    public synchronized FrameSlot commitWriteSlot(
            long reflexFrameId,
            long submitIndex,
            long extractTimestampNs,
            long continuityEpoch,
            int width,
            int height,
            boolean mode6DoF,
            boolean hasHud,
            boolean hasHandMask,
            boolean handLayered,
            boolean irisActive,
            boolean canUseLiveProj,
            double camPosX,
            double camPosY,
            double camPosZ,
            float oldYRot,
            float oldXRot,
            Matrix4fc projMatrix,
            Matrix4fc oldViewRot,
            Matrix4fc oldVP,
            Matrix4fc invOldVP,
            Object levelObj) {
        return commitWriteSlot(
                reflexFrameId, submitIndex, extractTimestampNs, continuityEpoch,
                width, height, width, height, 0, 0, 0, true,
                mode6DoF, hasHud, hasHandMask, handLayered, irisActive, canUseLiveProj,
                camPosX, camPosY, camPosZ, oldYRot, oldXRot,
                projMatrix, oldViewRot, oldVP, invOldVP, oldVP, invOldVP, levelObj);
    }

    public synchronized FrameSlot commitWriteSlot(
            long reflexFrameId,
            long submitIndex,
            long extractTimestampNs,
            long continuityEpoch,
            int srcWidth,
            int srcHeight,
            int dstWidth,
            int dstHeight,
            int marginX,
            int marginY,
            int overscanPercent,
            boolean exactCenterCrop,
            boolean mode6DoF,
            boolean hasHud,
            boolean hasHandMask,
            boolean handLayered,
            boolean irisActive,
            boolean canUseLiveProj,
            double camPosX,
            double camPosY,
            double camPosZ,
            float oldYRot,
            float oldXRot,
            Matrix4fc nominalProjMatrix,
            Matrix4fc oldViewRot,
            Matrix4fc oldVP,
            Matrix4fc invOldVP,
            Matrix4fc nominalVP,
            Matrix4fc invNominalVP,
            Object levelObj) {
        return commitWriteSlot(
                reflexFrameId, submitIndex, extractTimestampNs,
                extractTimestampNs, extractTimestampNs, continuityEpoch,
                srcWidth, srcHeight, dstWidth, dstHeight, marginX, marginY,
                overscanPercent, overscanPercent, exactCenterCrop, mode6DoF, hasHud, hasHandMask,
                handLayered, irisActive, canUseLiveProj,
                camPosX, camPosY, camPosZ, oldYRot, oldXRot,
                nominalProjMatrix, oldViewRot, oldVP, invOldVP, nominalVP, invNominalVP, levelObj);
    }

    public synchronized FrameSlot commitWriteSlot(
            long reflexFrameId,
            long submitIndex,
            long extractTimestampNs,
            long viewOriginNs,
            long worldOriginNs,
            long continuityEpoch,
            int srcWidth,
            int srcHeight,
            int dstWidth,
            int dstHeight,
            int marginX,
            int marginY,
            int overscanXPercent,
            int overscanYPercent,
            boolean exactCenterCrop,
            boolean mode6DoF,
            boolean hasHud,
            boolean hasHandMask,
            boolean handLayered,
            boolean irisActive,
            boolean canUseLiveProj,
            double camPosX,
            double camPosY,
            double camPosZ,
            float oldYRot,
            float oldXRot,
            Matrix4fc nominalProjMatrix,
            Matrix4fc oldViewRot,
            Matrix4fc oldVP,
            Matrix4fc invOldVP,
            Matrix4fc nominalVP,
            Matrix4fc invNominalVP,
            Object levelObj) {
        if (writingSlot < 0) {
            return null;
        }
        FrameSlot s = slots[writingSlot];
        s.populated = true;
        s.frameSeq = nextFrameSeq++;
        s.reflexFrameId = reflexFrameId;
        s.submitIndex = submitIndex;
        s.extractTimestampNs = extractTimestampNs;
        s.viewOriginNs = (viewOriginNs > 0L) ? viewOriginNs : extractTimestampNs;
        s.worldOriginNs = (worldOriginNs > 0L) ? worldOriginNs : extractTimestampNs;
        s.continuityEpoch = continuityEpoch;
        s.width = srcWidth;
        s.height = srcHeight;
        s.dstWidth = dstWidth;
        s.dstHeight = dstHeight;
        s.marginX = marginX;
        s.marginY = marginY;
        s.overscanXPercent = Math.max(0, overscanXPercent);
        s.overscanYPercent = Math.max(0, overscanYPercent);
        s.exactCenterCrop = exactCenterCrop;
        s.mode6DoF = mode6DoF;
        s.hasHud = hasHud;
        s.hasHandMask = hasHandMask;
        s.handLayered = handLayered;
        s.irisActive = irisActive;
        s.canUseLiveProj = canUseLiveProj;
        s.camPosX = camPosX;
        s.camPosY = camPosY;
        s.camPosZ = camPosZ;
        s.oldYRot = oldYRot;
        s.oldXRot = oldXRot;
        s.projMatrix.set(nominalProjMatrix);
        s.oldViewRot.set(oldViewRot);
        s.oldVP.set(oldVP);
        s.invOldVP.set(invOldVP);
        s.nominalVP.set(nominalVP != null ? nominalVP : oldVP);
        s.invNominalVP.set(invNominalVP != null ? invNominalVP : invOldVP);
        s.levelRef = (levelObj != null) ? new WeakReference<>(levelObj) : null;

        writingSlot = -1;
        latestSubmittedIndex = submitIndex;
        latestSubmittedFrameSeq = s.frameSeq;
        return s;
    }

    /**
     * 无锁定探测最新已完工槽位的帧序号（不占用 {@code receiverCurSlot / receiverHistSlot}）。
     * 供异步接收器在等待 {@code rxFence} 与 VBlank/帧率节拍休眠前先做空闲去重判断，
     * 避免在睡眠期间提前借走旧槽位，从而在唤醒提交瞬间直接消费刚完工的最新世界帧。
     *
     * @return 最新已完工槽位的 {@code frameSeq}；若尚无已完工槽位返回 {@code 0L}
     */
    public synchronized long peekLatestCompletedFrameSeq(long completedSubmitIndex) {
        long bestSeq = 0L;
        for (int i = 0; i < SLOT_COUNT; i++) {
            if (i == writingSlot) {
                continue;
            }
            FrameSlot s = slots[i];
            if (!s.populated || s.submitIndex <= 0L || s.submitIndex > completedSubmitIndex) {
                continue;
            }
            if (s.frameSeq > bestSeq) {
                bestSeq = s.frameSeq;
            }
        }
        return bestSeq;
    }

    /**
     * 接收器借用「最新已完工槽位」及「次新已完工历史槽位（若存在且分辨率/光影/世界一致）」。
     * 调用方必须在用完后调用 {@link #releaseReadPair()}。
     */
    public synchronized boolean acquireLatestCompletedPair(long completedSubmitIndex, AcquiredPair out) {
        out.current = null;
        out.history = null;

        FrameSlot newest = null;
        FrameSlot second = null;
        for (int i = 0; i < SLOT_COUNT; i++) {
            if (i == writingSlot) {
                continue;
            }
            FrameSlot s = slots[i];
            if (!s.populated || s.submitIndex <= 0L || s.submitIndex > completedSubmitIndex) {
                continue;
            }
            if (newest == null || s.frameSeq > newest.frameSeq) {
                second = newest;
                newest = s;
            } else if (second == null || s.frameSeq > second.frameSeq) {
                second = s;
            }
        }
        if (newest == null) {
            receiverCurSlot = -1;
            receiverHistSlot = -1;
            return false;
        }

        if (second != null) {
            Object curLvl = newest.levelRef != null ? newest.levelRef.get() : null;
            Object histLvl = second.levelRef != null ? second.levelRef.get() : null;
            long ageNs = newest.extractTimestampNs - second.extractTimestampNs;
            if (second.width != newest.width
                    || second.height != newest.height
                    || second.dstWidth != newest.dstWidth
                    || second.dstHeight != newest.dstHeight
                    || second.irisActive != newest.irisActive
                    || curLvl == null || curLvl != histLvl
                    || ageNs < 0L || ageNs > 500_000_000L) {
                second = null;
            }
        }

        receiverCurSlot = newest.index;
        receiverHistSlot = (second != null) ? second.index : -1;
        out.current = newest;
        out.history = second;
        return true;
    }

    public synchronized void releaseReadPair() {
        receiverCurSlot = -1;
        receiverHistSlot = -1;
    }

    /** 清空全部槽位（分辨率变化、切世界、关闭 Warp 或重建设备时调用）。 */
    public synchronized void invalidateAll() {
        for (int i = 0; i < SLOT_COUNT; i++) {
            slots[i].clear();
        }
        writingSlot = -1;
        receiverCurSlot = -1;
        receiverHistSlot = -1;
        latestSubmittedIndex = 0L;
        latestSubmittedFrameSeq = 0L;
        livePose = null;
    }

    private int findLatestPopulatedSlotLocked() {
        int best = -1;
        long bestSeq = -1L;
        for (int i = 0; i < SLOT_COUNT; i++) {
            if (slots[i].populated && slots[i].frameSeq > bestSeq) {
                bestSeq = slots[i].frameSeq;
                best = i;
            }
        }
        return best;
    }
}
//?}