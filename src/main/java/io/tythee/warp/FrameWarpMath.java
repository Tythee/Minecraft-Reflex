package io.tythee.warp;

//? if gte_26_3 {
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Quaternionf;
import org.joml.Vector2f;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.joml.Vector4f;

/**
 * Frame Warp 6DoF 数学与输入/位移预测工具（MC 26.4 JOML，纯数学可单测）。
 *
 * <p>严格对齐 MC 26.4 字节码约定：
 * <ul>
 *   <li>{@code Camera#setRotation(yRot, xRot)}: {@code rotationYXZ(PI - yRot*DEG2RAD, -xRot*DEG2RAD, 0)}，
 *       {@code viewRotationMatrix = rotation(conjugate(q))}；</li>
 *   <li>{@code Projection#getMatrix}: Vulkan 下为 Reversed-Z（{@code zNear -> 1.0, zFar -> 0.0}）；</li>
 *   <li>{@code MouseHandler#turnPlayer} + {@code Entity#turn}:
 *       {@code f = sens * 0.6 + 0.2; scale = scoping ? f^3 : 8*f^3; deg = raw * scale * 0.15}。</li>
 * </ul>
 * </p>
 */
public final class FrameWarpMath {
    private static final float DEG_TO_RAD = (float) (Math.PI / 180.0);

    /** 小于此旋转角与位移量时走零损恒等快速路径。 */
    public static final float IDENTITY_ANGLE_EPS_DEG = 0.002f;
    public static final float IDENTITY_POS_EPS_BLOCKS = 0.0002f;

    /** 超视场渲染百分比上限（单边外扩最多 20%，宽高最高 1.40×）与安全最大垂直视场角。 */
    public static final int MAX_OVERSCAN_PERCENT = 40;
    public static final float MAX_OVERSCAN_FOV_DEG = 170.0f;

    private FrameWarpMath() {
    }

    /**
     * 计算超视场渲染（Overscan）的像素保真整数布局：
     * 保证 {@code worldW = displayW + 2 * marginX}、{@code worldH = displayH + 2 * marginY}，
     * 使静止/恒等中心裁切偏移 {@code (marginX, marginY)} 为严格整数像素，零亚像素重采样模糊。
     *
     * @param displayW        显示窗口宽（像素）
     * @param displayH        显示窗口高（像素）
     * @param overscanPercent 超视场百分比（0 = 关闭，1~40）
     * @param maxTextureSize  GPU 最大 2D 纹理边长上限（<= 0 时按 8192 兜底）
     * @param outLayout       长度 >= 4 的输出数组：{@code [worldW, worldH, marginX, marginY]}
     */
    public static void computeOverscanLayout(
            int displayW,
            int displayH,
            int overscanPercent,
            int maxTextureSize,
            int[] outLayout) {
        if (outLayout == null || outLayout.length < 4) {
            return;
        }
        if (displayW <= 0 || displayH <= 0 || overscanPercent <= 0) {
            outLayout[0] = Math.max(0, displayW);
            outLayout[1] = Math.max(0, displayH);
            outLayout[2] = 0;
            outLayout[3] = 0;
            return;
        }
        int pct = Math.max(0, Math.min(MAX_OVERSCAN_PERCENT, overscanPercent));
        int limit = (maxTextureSize > 0) ? maxTextureSize : 8192;
        if (displayW >= limit || displayH >= limit) {
            outLayout[0] = displayW;
            outLayout[1] = displayH;
            outLayout[2] = 0;
            outLayout[3] = 0;
            return;
        }
        int maxMarginX = Math.max(0, (limit - displayW) / 2);
        int maxMarginY = Math.max(0, (limit - displayH) / 2);
        if (maxMarginX <= 0 || maxMarginY <= 0) {
            outLayout[0] = displayW;
            outLayout[1] = displayH;
            outLayout[2] = 0;
            outLayout[3] = 0;
            return;
        }
        double reqScale = 1.0 + pct / 100.0;
        double maxScaleX = (displayW + 2.0 * maxMarginX) / (double) displayW;
        double maxScaleY = (displayH + 2.0 * maxMarginY) / (double) displayH;
        double maxUniformScale = Math.min(maxScaleX, maxScaleY);
        double effScale = Math.min(reqScale, maxUniformScale);
        if (effScale <= 1.0001) {
            outLayout[0] = displayW;
            outLayout[1] = displayH;
            outLayout[2] = 0;
            outLayout[3] = 0;
            return;
        }
        int marginY = (int) Math.round(displayH * (effScale - 1.0) * 0.5);
        marginY = Math.min(marginY, maxMarginY);
        // 防止贴近 maxTextureSize 上限时 marginY 向上取整导致横向 marginX 被单独钳制，破坏等比缩放
        if ((displayH + 2.0 * marginY) / (double) displayH > maxScaleX + 1e-9) {
            marginY = (int) Math.floor(displayH * (maxScaleX - 1.0) * 0.5);
        }
        if (marginY <= 0) {
            outLayout[0] = displayW;
            outLayout[1] = displayH;
            outLayout[2] = 0;
            outLayout[3] = 0;
            return;
        }

        double actualScaleY = (displayH + 2.0 * marginY) / (double) displayH;
        int marginX = (int) Math.round(displayW * (actualScaleY - 1.0) * 0.5);
        marginX = Math.min(marginX, maxMarginX);

        if (marginX <= 0 || marginY <= 0) {
            outLayout[0] = displayW;
            outLayout[1] = displayH;
            outLayout[2] = 0;
            outLayout[3] = 0;
            return;
        }
        outLayout[0] = displayW + 2 * marginX;
        outLayout[1] = displayH + 2 * marginY;
        outLayout[2] = marginX;
        outLayout[3] = marginY;
    }

    /**
     * 按像素密度恒等原则由名义垂直 FOV 计算超视场垂直 FOV：
     * {@code tan(fov_os / 2) = tan(fov_nom / 2) * (worldH / displayH)}。
     */
    public static float computeOverscanFovDeg(float nominalFovDeg, int displayH, int worldH) {
        if (worldH <= displayH || displayH <= 0
                || !Float.isFinite(nominalFovDeg)
                || nominalFovDeg <= 1.0f
                || nominalFovDeg >= MAX_OVERSCAN_FOV_DEG) {
            return nominalFovDeg;
        }
        double scaleY = (double) worldH / (double) displayH;
        double halfRad = Math.toRadians((double) nominalFovDeg * 0.5);
        double tanHalf = Math.tan(halfRad) * scaleY;
        if (!Double.isFinite(tanHalf) || tanHalf <= 0.0) {
            return nominalFovDeg;
        }
        double osDeg = Math.toDegrees(2.0 * Math.atan(tanHalf));
        if (!Double.isFinite(osDeg)) {
            return nominalFovDeg;
        }
        return (float) Math.min((double) MAX_OVERSCAN_FOV_DEG, Math.max((double) nominalFovDeg, osDeg));
    }

    /**
     * 判断给定名义 FOV 与超视场高度是否未触及 {@link #MAX_OVERSCAN_FOV_DEG} 钳制：
     * 为 true 时静止恒等帧满足精确整数偏移中心裁切（零模糊），否则须走完整投影重投影。
     */
    public static boolean isOverscanFovExact(float nominalFovDeg, int displayH, int worldH) {
        if (worldH <= displayH || displayH <= 0) {
            return true;
        }
        if (!Float.isFinite(nominalFovDeg) || nominalFovDeg <= 1.0f || nominalFovDeg >= MAX_OVERSCAN_FOV_DEG) {
            return false;
        }
        double scaleY = (double) worldH / (double) displayH;
        double osDeg = Math.toDegrees(2.0 * Math.atan(Math.tan(Math.toRadians((double) nominalFovDeg * 0.5)) * scaleY));
        return Double.isFinite(osDeg) && osDeg < (double) MAX_OVERSCAN_FOV_DEG - 1e-3;
    }

    /**
     * 将超视场投影矩阵（含可能的右乘 bob/portal 变换）左乘 {@code diag(scaleX, scaleY, 1, 1)}
     * 精确还原为名义显示投影矩阵（支持 {@code dest == overscanProj} 原地写入，零堆分配）。
     */
    public static Matrix4f unscaleOverscanProjection(
            Matrix4fc overscanProj,
            float scaleX,
            float scaleY,
            Matrix4f dest) {
        dest.set(overscanProj);
        if (Math.abs(scaleX - 1.0f) < 1e-6f && Math.abs(scaleY - 1.0f) < 1e-6f) {
            return dest;
        }
        // JOML Matrix4f 按列优先命名 m{col}{row}：左乘 diag(sx, sy, 1, 1) 缩放第 0 行与第 1 行
        dest.m00(dest.m00() * scaleX);
        dest.m10(dest.m10() * scaleX);
        dest.m20(dest.m20() * scaleX);
        dest.m30(dest.m30() * scaleX);
        dest.m01(dest.m01() * scaleY);
        dest.m11(dest.m11() * scaleY);
        dest.m21(dest.m21() * scaleY);
        dest.m31(dest.m31() * scaleY);
        return dest;
    }

    /**
     * 按 MC {@code Camera#setRotation} 与 {@code Camera#getViewRotationMatrix} 精确构造视图旋转矩阵。
     */
    public static Matrix4f buildViewRotationMatrix(float yRotDeg, float xRotDeg, Matrix4f dest) {
        Quaternionf q = new Quaternionf().rotationYXZ(
                (float) Math.PI - yRotDeg * DEG_TO_RAD,
                -xRotDeg * DEG_TO_RAD,
                0.0f);
        q.conjugate();
        return dest.rotation(q);
    }

    /**
     * 按 MC {@code MouseHandler#turnPlayer} + {@code Entity#turn} 将原始鼠标增量转为视角增量（度）。
     */
    public static float computeAngleDeltaDeg(
            double rawDelta,
            double sensitivityOption,
            boolean scoping,
            boolean invert) {
        if (rawDelta == 0.0 || !Double.isFinite(rawDelta)) {
            return 0.0f;
        }
        double f = sensitivityOption * 0.6000000238418579d + 0.20000000298023224d;
        double cube = f * f * f;
        double scale = scoping ? cube : (cube * 8.0d);
        double turned = rawDelta * scale;
        if (invert) {
            turned = -turned;
        }
        return (float) (turned * 0.15d);
    }

    public static float clampPitch(float pitchDeg) {
        return Math.max(-90.0f, Math.min(90.0f, pitchDeg));
    }

    /**
     * 同步 DXGI 回退路径的零外推精确插值位移计算：{@code deltaPos = posOld - posNew}。
     *
     * <p>为什么返回 {@code posOld - posNew}：
     * 旧帧中相对旧相机的点为 {@code p_old = P_world - posOld}；
     * 转换到新相机坐标系后为 {@code p_new = P_world - posNew = p_old + (posOld - posNew)}。</p>
     *
     * <p>与异步主路径保持同一核心不变量：
     * <ul>
     *   <li>仅在当前已模拟完成的 {@code [prevPos, curPos]}（{@code partialTick ∈ [0, 1]}）内推进插值，
     *       到达 {@code 1.0} 即停止，绝不跨 Tick 外推、也不靠碰撞标志猜测；</li>
     *   <li>通过显式连续性纪元 {@code continuityEpoch} 判别传送/切维度，不做单 Tick 距离阈值猜测或低位移硬钳制。</li>
     * </ul></p>
     *
     * @param prevX,prevY,prevZ         实体上一 tick 位置 ({@code xo, yo, zo})
     * @param curX,curY,curZ            实体当前 tick 位置 ({@code position()})
     * @param eyeHeightOld,eyeHeightCur 实体上一/当前 tick 眼高
     * @param partialTickAtExtract      {@code extract()} 时的 {@code partialTick} ([0, 1])
     * @param elapsedMs                 距离 {@code extract()} 已过去的毫秒数
     * @param msPerTick                 当前每 tick 毫秒数（正常 50ms）
     * @param extractEpoch              {@code extract()} 时的连续性纪元
     * @param currentEpoch              当前连续性纪元（与 {@code extractEpoch} 不一致说明途中发生传送/切维）
     * @param destOldMinusNew           输出向量：{@code posOld - posNew}
     * @return 位移向量长度（方块）
     */
    public static float computeInterpolatedCameraDeltaOldMinusNew(
            double prevX, double prevY, double prevZ,
            double curX, double curY, double curZ,
            float eyeHeightOld, float eyeHeightCur,
            float partialTickAtExtract,
            double elapsedMs,
            float msPerTick,
            long extractEpoch,
            long currentEpoch,
            Vector3f destOldMinusNew) {
        destOldMinusNew.set(0.0f, 0.0f, 0.0f);
        if (extractEpoch != currentEpoch
                || elapsedMs <= 0.0
                || msPerTick <= 1.0f
                || !Double.isFinite(elapsedMs)
                || !Float.isFinite(partialTickAtExtract)
                || !Double.isFinite(prevX) || !Double.isFinite(prevY) || !Double.isFinite(prevZ)
                || !Double.isFinite(curX) || !Double.isFinite(curY) || !Double.isFinite(curZ)) {
            return 0.0f;
        }
        double vx = curX - prevX;
        double vy = (curY + eyeHeightCur) - (prevY + eyeHeightOld);
        double vz = curZ - prevZ;
        double tickDistSq = vx * vx + vy * vy + vz * vz;
        if (!Double.isFinite(tickDistSq) || tickDistSq <= 1e-12) {
            return 0.0f;
        }

        double clampedOldPartial = Math.max(0.0, Math.min(1.0, (double) partialTickAtExtract));
        double targetPartial = Math.min(1.0, clampedOldPartial + elapsedMs / (double) msPerTick);
        double effectiveDeltaTicks = targetPartial - clampedOldPartial;
        if (effectiveDeltaTicks <= 0.0) {
            return 0.0f;
        }

        // posNew - posOld = v * effectiveDeltaTicks  =>  posOld - posNew = -v * effectiveDeltaTicks
        double dx = -vx * effectiveDeltaTicks;
        double dy = -vy * effectiveDeltaTicks;
        double dz = -vz * effectiveDeltaTicks;
        double lenSq = dx * dx + dy * dy + dz * dz;
        if (!Double.isFinite(lenSq) || lenSq <= 1e-12) {
            return 0.0f;
        }

        destOldMinusNew.set((float) dx, (float) dy, (float) dz);
        return (float) Math.sqrt(lenSq);
    }

    /**
     * 组合投影与视图旋转矩阵并同时求出逆矩阵，供 Compute Shader 做 6DoF 正/反向重投影。
     */
    public static boolean computeWarpMatrices(
            Matrix4fc projMatrix,
            Matrix4fc oldViewRot,
            Matrix4fc newViewRot,
            Matrix4f outOldVP,
            Matrix4f outInvOldVP,
            Matrix4f outNewVP,
            Matrix4f outInvNewVP) {
        outOldVP.set(projMatrix).mul(oldViewRot);
        outNewVP.set(projMatrix).mul(newViewRot);

        outInvOldVP.set(outOldVP).invert();
        outInvNewVP.set(outNewVP).invert();

        return Float.isFinite(outInvOldVP.m00()) && Float.isFinite(outInvNewVP.m00())
                && Float.isFinite(outInvOldVP.m33()) && Float.isFinite(outInvNewVP.m33());
    }

    /**
     * 将原版 {@code GameRenderer#bobHurt / bobView}（及注入其中的相机 Mod）输出的相机空间局部仿射变换
     * {@code localPose} 代数归一到标准无平移相机参数 {@code (effCamPos, effViewRot)}：
     * <pre>
     *   R_eff = A_pose * R_view
     *   P_eff = P_cam - R_eff^{-1} * t_pose
     * </pre>
     * 使得任意世界点满足 {@code P_base * M_pose * R_view * (X - P_cam) == P_base * R_eff * (X - P_eff)}。
     * 重投影黑盒由此始终只消费纯透视 {@code proj} + 纯线性 {@code viewRot} + 有效相机坐标 {@code effCamPos}。
     */
    public static boolean foldLocalViewPose(
            double camPosX, double camPosY, double camPosZ,
            Matrix4fc viewRot,
            Matrix4fc localPose,
            double[] outEffCamPos,
            Matrix4f outEffViewRot) {
        if (viewRot == null || outEffCamPos == null || outEffCamPos.length < 3 || outEffViewRot == null) {
            return false;
        }
        if (localPose == null) {
            outEffCamPos[0] = camPosX;
            outEffCamPos[1] = camPosY;
            outEffCamPos[2] = camPosZ;
            outEffViewRot.set(viewRot);
            return true;
        }
        // 仅对标准仿射变换（底行 0,0,0,1）做刚体/仿射归一；若遇非仿射透视扭曲则安全拒折
        if (Math.abs(localPose.m03()) > 1e-5f
                || Math.abs(localPose.m13()) > 1e-5f
                || Math.abs(localPose.m23()) > 1e-5f
                || Math.abs(localPose.m33() - 1.0f) > 1e-5f) {
            outEffCamPos[0] = camPosX;
            outEffCamPos[1] = camPosY;
            outEffCamPos[2] = camPosZ;
            outEffViewRot.set(viewRot);
            return false;
        }
        Matrix4f linearPose = new Matrix4f(localPose);
        linearPose.m30(0.0f).m31(0.0f).m32(0.0f).m33(1.0f);
        linearPose.m03(0.0f).m13(0.0f).m23(0.0f);
        outEffViewRot.set(linearPose).mul(viewRot);
        outEffViewRot.m30(0.0f).m31(0.0f).m32(0.0f).m33(1.0f);
        outEffViewRot.m03(0.0f).m13(0.0f).m23(0.0f);

        float tx = localPose.m30();
        float ty = localPose.m31();
        float tz = localPose.m32();
        if (Math.abs(tx) < 1e-7f && Math.abs(ty) < 1e-7f && Math.abs(tz) < 1e-7f) {
            outEffCamPos[0] = camPosX;
            outEffCamPos[1] = camPosY;
            outEffCamPos[2] = camPosZ;
            return true;
        }

        Matrix3f invReff = new Matrix3f();
        outEffViewRot.get3x3(invReff);
        float det = invReff.determinant();
        if (!Float.isFinite(det) || Math.abs(det) < 1e-6f) {
            outEffCamPos[0] = camPosX;
            outEffCamPos[1] = camPosY;
            outEffCamPos[2] = camPosZ;
            outEffViewRot.set(viewRot);
            return false;
        }
        invReff.invert();
        Vector3f worldOffset = new Vector3f(tx, ty, tz);
        invReff.transform(worldOffset);
        if (!Float.isFinite(worldOffset.x) || !Float.isFinite(worldOffset.y) || !Float.isFinite(worldOffset.z)) {
            outEffCamPos[0] = camPosX;
            outEffCamPos[1] = camPosY;
            outEffCamPos[2] = camPosZ;
            outEffViewRot.set(viewRot);
            return false;
        }
        outEffCamPos[0] = camPosX - (double) worldOffset.x;
        outEffCamPos[1] = camPosY - (double) worldOffset.y;
        outEffCamPos[2] = camPosZ - (double) worldOffset.z;
        return true;
    }

    /**
     * 与 {@link FrameWarpShaders#WARP_INIT_GLSL} 中 {@code reprojectDirectionToSrcUv} 严格等价的 CPU 参考实现
     * （用于单元测试直接验证天空/无穷远纯方向重投影的零平移视差不变量）。
     */
    public static boolean reprojectDirectionUv(
            float dstUvX, float dstUvY,
            Matrix4fc invNewVP,
            Matrix4fc srcVP,
            Vector2f outSrcUv) {
        if (invNewVP == null || srcVP == null || outSrcUv == null) {
            return false;
        }
        float ndcX = dstUvX * 2.0f - 1.0f;
        float ndcY = dstUvY * 2.0f - 1.0f;
        Vector4f wNear = new Vector4f(ndcX, ndcY, 0.5f, 1.0f).mul(invNewVP);
        Vector4f wFar = new Vector4f(ndcX, ndcY, 0.25f, 1.0f).mul(invNewVP);
        if (Math.abs(wNear.w) < 1e-7f || Math.abs(wFar.w) < 1e-7f) {
            return false;
        }
        float dx = (wFar.x / wFar.w) - (wNear.x / wNear.w);
        float dy = (wFar.y / wFar.w) - (wNear.y / wNear.w);
        float dz = (wFar.z / wFar.w) - (wNear.z / wNear.w);
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1e-7f || !Float.isFinite(len)) {
            return false;
        }
        Vector4f clipSrc = new Vector4f(dx / len, dy / len, dz / len, 0.0f).mul(srcVP);
        if (clipSrc.w <= 1e-5f || !Float.isFinite(clipSrc.w)) {
            return false;
        }
        float ux = (clipSrc.x / clipSrc.w) * 0.5f + 0.5f;
        float uy = (clipSrc.y / clipSrc.w) * 0.5f + 0.5f;
        outSrcUv.set(ux, uy);
        return ux >= 0.0f && ux <= 1.0f && uy >= 0.0f && uy <= 1.0f;
    }

    /**
     * 核对实际渲染使用的组合投影视图矩阵 {@code actualProj * actualViewRot} 是否与原版刚体归一前预期矩阵
     * {@code expectedCombinedVP = baseProj * localPose * baseViewRot} 一致：
     * <ul>
     *   <li>原版将 {@code bobHurt/bobView} 乘入投影矩阵（{@code P_final = P_base * M_bob, V = R_view}）；</li>
     *   <li>Iris {@code MixinModelViewBobbing} 将 {@code M_bob} 改乘入视图矩阵（{@code P_final = P_base, V = M_bob * R_view}）；</li>
     *   <li>两者组合乘积 {@code P_final * V_actual} 严格相等，统一按组合矩阵核对即可零特判兼容原版与所有光影/Mod。</li>
     * </ul>
     */
    public static boolean matchesExpectedCombinedVP(
            Matrix4fc expectedCombinedVP,
            Matrix4fc actualProj,
            Matrix4fc actualViewRot,
            Matrix4f scratchActualVP,
            float eps) {
        if (expectedCombinedVP == null || actualProj == null || actualViewRot == null || scratchActualVP == null) {
            return false;
        }
        scratchActualVP.set(actualProj).mul(actualViewRot);
        return FrameMailbox.LiveCameraPose.matricesClose4x4(expectedCombinedVP, scratchActualVP, eps);
    }

    /**
     * 在双精度世界坐标下直接计算「旧渲染相机 → 最新真实插值相机」的相对位移 {@code posOld - posNew}
     * （基于连续性纪元 {@code continuityEpoch} 判别传送/切维度，取消武断的世界空间米数硬钳制，
     * 既不拉橡皮筋也不误杀低世界帧率移动与高速飞行 Mod）。
     */
    public static float computeContinuousCameraDeltaOldMinusNew(
            double oldCamX, double oldCamY, double oldCamZ,
            double newCamX, double newCamY, double newCamZ,
            long oldEpoch, long newEpoch,
            Vector3f destOldMinusNew) {
        destOldMinusNew.set(0.0f, 0.0f, 0.0f);
        if (oldEpoch != newEpoch
                || !Double.isFinite(oldCamX) || !Double.isFinite(oldCamY) || !Double.isFinite(oldCamZ)
                || !Double.isFinite(newCamX) || !Double.isFinite(newCamY) || !Double.isFinite(newCamZ)) {
            return 0.0f;
        }
        double dx = oldCamX - newCamX;
        double dy = oldCamY - newCamY;
        double dz = oldCamZ - newCamZ;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (!Double.isFinite(distSq) || distSq <= 1e-12) {
            return 0.0f;
        }
        destOldMinusNew.set((float) dx, (float) dy, (float) dz);
        return (float) Math.sqrt(distSq);
    }

    /**
     * 在双精度世界坐标下计算「历史帧相机 → 最新真实插值相机」的相对位移（基于连续性纪元判别传送）。
     */
    public static boolean computeContinuousHistoryDeltaOldMinusNew(
            double histCamX, double histCamY, double histCamZ,
            double newCamX, double newCamY, double newCamZ,
            long histEpoch, long newEpoch,
            Vector3f destHistOldMinusNew) {
        destHistOldMinusNew.set(0.0f, 0.0f, 0.0f);
        if (histEpoch != newEpoch
                || !Double.isFinite(histCamX) || !Double.isFinite(histCamY) || !Double.isFinite(histCamZ)
                || !Double.isFinite(newCamX) || !Double.isFinite(newCamY) || !Double.isFinite(newCamZ)) {
            return false;
        }
        double dx = histCamX - newCamX;
        double dy = histCamY - newCamY;
        double dz = histCamZ - newCamZ;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (!Double.isFinite(distSq)) {
            return false;
        }
        destHistOldMinusNew.set((float) dx, (float) dy, (float) dz);
        return true;
    }

    /**
     * 计算当前纳秒时钟相对 {@code DeltaTracker.Timer#lastMs}（由 {@code Util.getMillis() = Util.getNanos() / 1_000_000L} 截断）
     * 尚未计入整数毫秒的亚毫秒余数（纳秒），兼容正/负 {@code nanoTime}，严格单调连续不跨界。
     *
     * @param nowNanos {@code Util.getNanos()} 当前读数
     * @param lastMs   {@code DeltaTracker.Timer#lastMs}
     * @param maxNs    上限保护（通常为 1 个 tick 周期）
     */
    /**
     * 将 {@code DeltaTracker.Timer#lastMs}（由 {@code Util.getMillis() = Util.getNanos() / 1_000_000L} 截断）
     * 还原到与 {@code System.nanoTime()} 同域且不越过 {@code nowNanos} 的整毫秒冻结游戏时钟时刻。
     */
    public static long resolveTimerClockNs(long nowNanos, long lastMs) {
        long clockNs = lastMs * 1_000_000L;
        if (nowNanos < 0L) {
            clockNs -= 1_000_000L;
        }
        return Math.min(clockNs, nowNanos);
    }

    /**
     * 计算同步帧尾 6DoF 重投影在严格不越过 {@code partialTick = 1.0} 边界前提下，
     * 实际将相机位置推进了多少纳秒（与 {@link #computeInterpolatedCameraDeltaOldMinusNew} 使用同一钳制公式）。
     */
    public static long computeEffectiveMoveAdvanceNs(float partialTickAtExtract, double elapsedMs, float msPerTick) {
        if (elapsedMs <= 0.0 || msPerTick <= 1.0f
                || !Double.isFinite(elapsedMs) || !Float.isFinite(partialTickAtExtract)) {
            return 0L;
        }
        double clampedOldPartial = Math.max(0.0, Math.min(1.0, (double) partialTickAtExtract));
        double targetPartial = Math.min(1.0, clampedOldPartial + elapsedMs / (double) msPerTick);
        double effectiveDeltaTicks = Math.max(0.0, targetPartial - clampedOldPartial);
        return Math.round(effectiveDeltaTicks * (double) msPerTick * 1_000_000.0);
    }

    public static long computeSubMsRemainderNs(long nowNanos, long lastMs, long maxNs) {
        if (maxNs <= 0L) {
            return 0L;
        }
        long diff = nowNanos - lastMs * 1_000_000L;
        if (nowNanos < 0L) {
            diff += 1_000_000L;
        }
        if (diff <= 0L) {
            return 0L;
        }
        return Math.min(diff, maxNs);
    }

    /**
     * 在双精度世界坐标下计算历史帧相机到本帧重投影目标相机的相对位移 {@code posHist - posNew}
     * （基于显式连续性纪元判别传送/切维度，取消 3.0 格距离阈值猜测）。
     *
     * <p>数学关系：
     * {@code posHist - posNew = (posHist - posCur) + (posCur - posNew)}。
     * 先在 double 域对大坐标做差，避免远离世界原点（百万格坐标）时的单精度浮点击穿。</p>
     *
     * @return {@code true} 表示历史帧同纪元且位移合法可用；{@code false} 表示发生传送/切维或数值非法
     */
    public static boolean computeContinuousHistoryDeltaOldMinusNew(
            double histX, double histY, double histZ,
            double curX, double curY, double curZ,
            Vector3fc curDeltaOldMinusNew,
            long histEpoch, long curEpoch,
            Vector3f destHistOldMinusNew) {
        destHistOldMinusNew.set(0.0f, 0.0f, 0.0f);
        if (histEpoch != curEpoch
                || curDeltaOldMinusNew == null
                || !Double.isFinite(histX) || !Double.isFinite(histY) || !Double.isFinite(histZ)
                || !Double.isFinite(curX) || !Double.isFinite(curY) || !Double.isFinite(curZ)) {
            return false;
        }
        double dx = (histX - curX) + curDeltaOldMinusNew.x();
        double dy = (histY - curY) + curDeltaOldMinusNew.y();
        double dz = (histZ - curZ) + curDeltaOldMinusNew.z();
        if (!Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz)) {
            return false;
        }
        destHistOldMinusNew.set((float) dx, (float) dy, (float) dz);
        return true;
    }

    public static boolean isNegligibleDelta(float dYawDeg, float dPitchDeg, float dPosBlocks) {
        return Math.abs(dYawDeg) < IDENTITY_ANGLE_EPS_DEG
                && Math.abs(dPitchDeg) < IDENTITY_ANGLE_EPS_DEG
                && Math.abs(dPosBlocks) < IDENTITY_POS_EPS_BLOCKS;
    }
}
//?}