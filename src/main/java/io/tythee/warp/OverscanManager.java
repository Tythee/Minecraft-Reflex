package io.tythee.warp;

//? if gte_26_3 {
import com.mojang.blaze3d.systems.RenderSystem;
import io.tythee.config.ModConfig;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * MC 26.4 超视场渲染（Overscan）每帧生命周期与相机投影状态管理器（仅主线程读写）。
 *
 * <p>职责边界：
 * <ul>
 *   <li>根据窗口名义尺寸、配置百分比与 GPU {@code maxTextureSize} 规划对称整数像素边距
 *       {@code (worldW, worldH, marginX, marginY)}；</li>
 *   <li>仅在世界帧 {@code GameRenderer#update -> Camera#update} 期间开启相机钩子，同步扩展垂直 FOV、
 *       透视宽高比与视锥剔除（{@code createCullFrustum}），绝不污染异步接收器的名义位姿采样；</li>
 *   <li>为 {@code GameRenderer#render} 提供主世界目标尺寸决策，为 Iris/原版后处理回退提供手部 {@code hudFov} 同步；</li>
 *   <li>在帧中途退回或帧尾统一清理状态，避免残留到非 Warp 帧或跨界面重绘。</li>
 * </ul>
 * </p>
 */
final class OverscanManager {
    private final int[] layoutScratch = new int[4];
    private boolean cameraHookActive = false;
    private boolean handProjectionOverrideActive = false;
    private boolean plannedThisFrame = false;
    private int plannedPercentX = 0;
    private int plannedPercentY = 0;
    private int displayW = 0;
    private int displayH = 0;
    private int worldW = 0;
    private int worldH = 0;
    private int marginX = 0;
    private int marginY = 0;
    private float nominalFovDeg = 70.0f;
    private float effectiveFovDeg = 70.0f;
    private float projScaleX = 1.0f;
    private float projScaleY = 1.0f;
    private boolean exactCenterCrop = true;

    void clear() {
        cameraHookActive = false;
        handProjectionOverrideActive = false;
        plannedThisFrame = false;
        plannedPercentX = 0;
        plannedPercentY = 0;
        displayW = 0;
        displayH = 0;
        worldW = 0;
        worldH = 0;
        marginX = 0;
        marginY = 0;
        projScaleX = 1.0f;
        projScaleY = 1.0f;
        exactCenterCrop = true;
    }

    boolean isPlanned() {
        return plannedThisFrame;
    }

    int getPlannedPercentX() {
        return plannedPercentX;
    }

    int getPlannedPercentY() {
        return plannedPercentY;
    }

    int getDisplayW() {
        return displayW;
    }

    int getDisplayH() {
        return displayH;
    }

    int getWorldW() {
        return worldW;
    }

    int getWorldH() {
        return worldH;
    }

    int getMarginX() {
        return marginX;
    }

    int getMarginY() {
        return marginY;
    }

    float getProjScaleX() {
        return projScaleX;
    }

    float getProjScaleY() {
        return projScaleY;
    }

    boolean isExactCenterCrop() {
        return exactCenterCrop;
    }

    private static int queryMaxTextureSize() {
        try {
            int max = RenderSystem.getDevice().getDeviceInfo().limits().maxTextureSize();
            if (max > 0) {
                return max;
            }
        } catch (Throwable ignored) {
        }
        return 8192;
    }

    /** 在 {@code GameRenderer#update} 入口规划本世界帧的超视场布局并开启相机钩子。 */
    void beginWorldCameraUpdate(Minecraft mc, Camera camera, boolean gameplayEligible) {
        clear();
        if (!gameplayEligible || ModConfig.INSTANCE.getFrameWarpMode() == ModConfig.FrameWarpMode.OFF) {
            FrameWarpState.INSTANCE.setOverscanSrPaused(false);
            FrameWarpState.INSTANCE.setOverscanGgtuPaused(false);
            return;
        }
        int cfgPctX = ModConfig.INSTANCE.getFrameWarpOverscanXPercent();
        int cfgPctY = ModConfig.INSTANCE.getFrameWarpOverscanYPercent();
        if (cfgPctX <= 0 && cfgPctY <= 0) {
            VulkanFrameWarpEngine.INSTANCE.resetOverscanOomFlag();
            FrameWarpState.INSTANCE.setOverscanSrPaused(false);
            FrameWarpState.INSTANCE.setOverscanGgtuPaused(false);
            return;
        }
        if (io.tythee.compat.SuperResolutionBridge.shouldDisableOverscan()) {
            FrameWarpState.INSTANCE.setOverscanSrPaused(true);
            FrameWarpState.INSTANCE.setOverscanGgtuPaused(false);
            return;
        }
        FrameWarpState.INSTANCE.setOverscanSrPaused(false);
        if (io.tythee.compat.GgtuBridge.shouldDisableOverscan()) {
            FrameWarpState.INSTANCE.setOverscanGgtuPaused(true);
            return;
        }
        FrameWarpState.INSTANCE.setOverscanGgtuPaused(false);
        if (!VulkanFrameWarpEngine.INSTANCE.isAvailable()) {
            return;
        }
        if (camera != null && (camera.isPanoramicMode() || camera.isDetached())) {
            return;
        }
        int dispW = mc.getWindow().getWidth();
        int dispH = mc.getWindow().getHeight();
        if (dispW <= 0 || dispH <= 0) {
            return;
        }
        FrameWarpMath.computeOverscanLayout(dispW, dispH, cfgPctX, cfgPctY, queryMaxTextureSize(), layoutScratch);
        int wW = layoutScratch[0];
        int wH = layoutScratch[1];
        int mX = layoutScratch[2];
        int mY = layoutScratch[3];
        if ((wW <= dispW && wH <= dispH) || (mX <= 0 && mY <= 0)) {
            return;
        }
        if (VulkanFrameWarpEngine.INSTANCE.isOverscanSizeBlockedByOom(wW, wH)) {
            FrameWarpState.INSTANCE.setOverscanOomDegraded(wW, wH);
            return;
        }
        plannedThisFrame = true;
        plannedPercentX = (mX > 0) ? cfgPctX : 0;
        plannedPercentY = (mY > 0) ? cfgPctY : 0;
        displayW = dispW;
        displayH = dispH;
        worldW = wW;
        worldH = wH;
        marginX = mX;
        marginY = mY;
        projScaleX = (float) wW / (float) dispW;
        projScaleY = (float) wH / (float) dispH;
        exactCenterCrop = true;
        cameraHookActive = true;
    }

    void endWorldCameraUpdate() {
        cameraHookActive = false;
    }

    /** 若本帧中途放弃 Frame Warp 或窗口尺寸已变，原地恢复 {@code CameraRenderState.projectionMatrix} 为名义视场并清空规划。 */
    void abortAndRestoreProjection(CameraRenderState state) {
        if (plannedThisFrame && state != null && state.projectionMatrix != null) {
            FrameWarpMath.unscaleOverscanProjection(
                    state.projectionMatrix, projScaleX, projScaleY, state.projectionMatrix);
        }
        clear();
    }

    Matrix4f unscaleProjection(Matrix4fc overscanProj, Matrix4f dest) {
        return FrameWarpMath.unscaleOverscanProjection(overscanProj, projScaleX, projScaleY, dest);
    }

    float onCameraCalculateFov(float nominalFov) {
        if (!cameraHookActive || !plannedThisFrame) {
            return nominalFov;
        }
        nominalFovDeg = nominalFov;
        float osFov = FrameWarpMath.computeOverscanFovDeg(nominalFov, displayH, worldH);
        effectiveFovDeg = osFov;
        exactCenterCrop = FrameWarpMath.isOverscanFovExact(nominalFov, displayH, worldH);

        double nomTan = Math.tan(Math.toRadians((double) nominalFov * 0.5));
        double osTan = Math.tan(Math.toRadians((double) osFov * 0.5));
        if (Double.isFinite(nomTan) && nomTan > 1e-6 && Double.isFinite(osTan) && osTan > 1e-6) {
            double sy = osTan / nomTan;
            double aspectRatioFactor = ((double) worldW / (double) worldH)
                    / ((double) displayW / (double) displayH);
            projScaleY = (float) sy;
            projScaleX = (float) (sy * aspectRatioFactor);
        } else {
            projScaleX = (float) worldW / (float) displayW;
            projScaleY = (float) worldH / (float) displayH;
        }
        return osFov;
    }

    float getPerspectiveWidth(float nominalWidth) {
        return (cameraHookActive && plannedThisFrame && worldW > 0) ? (float) worldW : nominalWidth;
    }

    float getPerspectiveHeight(float nominalHeight) {
        return (cameraHookActive && plannedThisFrame && worldH > 0) ? (float) worldH : nominalHeight;
    }

    float getCullFovyRad(float fovyRad) {
        if (!cameraHookActive || !plannedThisFrame) {
            return fovyRad;
        }
        return Math.max(fovyRad, (float) Math.toRadians(effectiveFovDeg));
    }

    float getCullAspect(float nominalAspect) {
        return (cameraHookActive && plannedThisFrame && worldW > 0 && worldH > 0)
                ? ((float) worldW / (float) worldH) : nominalAspect;
    }

    int getDesiredMainTargetWidth(boolean frameEligible, int windowWidth) {
        if (frameEligible && plannedThisFrame && displayW == windowWidth && worldW > windowWidth) {
            return worldW;
        }
        return windowWidth;
    }

    int getDesiredMainTargetHeight(boolean frameEligible, int windowHeight) {
        if (frameEligible && plannedThisFrame && displayH == windowHeight && worldH > windowHeight) {
            return worldH;
        }
        return windowHeight;
    }

    float resolveHandHudFovForLevelRender(boolean frameEligible, float nominalHudFovDeg, boolean hasPostEffects) {
        if (!frameEligible || !plannedThisFrame || worldH <= displayH) {
            return nominalHudFovDeg;
        }
        if (hasPostEffects || IrisDepthBridge.isIrisPipelineActive()) {
            return FrameWarpMath.computeOverscanFovDeg(nominalHudFovDeg, displayH, worldH);
        }
        return nominalHudFovDeg;
    }

    /**
     * 在非独立分层手部绘制路径（Iris 光影或原版后处理链激活）进入 {@code GameRenderer#renderLevel} 时启用，
     * 供 {@link io.tythee.mixin.ProjectionWarpMixin} 将手部透视投影的名义宽高同步为超视场宽高
     * {@code (worldW, worldH)}，消除非等比水平/垂直超视场下的手部拉伸或偏移。
     */
    void beginLevelRenderHandProjection(boolean frameEligible, boolean hasPostEffects) {
        handProjectionOverrideActive = frameEligible
                && plannedThisFrame
                && (worldW > displayW || worldH > displayH)
                && (hasPostEffects || IrisDepthBridge.isIrisPipelineActive());
    }

    void endLevelRenderHandProjection() {
        handProjectionOverrideActive = false;
    }

    boolean shouldOverrideHandProjectionSize(float width, float height) {
        return handProjectionOverrideActive
                && displayW > 0 && displayH > 0
                && Math.abs(width - displayW) < 0.5f
                && Math.abs(height - displayH) < 0.5f;
    }
}
//?}