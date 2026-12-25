package io.tythee.warp;

//? if gte_26_3 {
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import io.tythee.ReflexClient;
import io.tythee.ReflexScheduler;
import io.tythee.config.ModConfig;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.sdl.SDLEvents;
import org.lwjgl.sdl.SDL_Event;
import org.lwjgl.sdl.SDL_MouseMotionEvent;

import java.lang.ref.WeakReference;
import java.util.Collection;
import java.util.Optional;

/**
 * MC 26.4 Frame Warp 生命周期编排器（解耦非阻塞主循环 + 独立异步接收器 + DXGI 同步回退）。
 *
 * <p>解耦架构（Vulkan Swapchain 默认主路径）：
 * <ol>
 *   <li>{@link #onMainLoopStart}：在主循环入口通过 {@code submitSemaphore} 做纳秒级非阻塞查询与短超时硬件等待；
 *       GPU 仍在忙或未到锁帧节拍时跳过 {@code renderFrame()}，让主线程高频收输入、准点跑 20Hz 真实 {@code tick()}；</li>
 *   <li>{@link #onDecoupledTickOnlyIteration}：跳过渲染的迭代中调用原版 {@code Camera#update(DeltaTracker)}，
 *       将原版与所有 Mod 共同算出的最新真实平滑相机位姿发布到 {@link FrameMailbox} 并唤醒 {@link AsyncWarpReceiver}；</li>
 *   <li>GPU 就绪时进入 {@code renderFrame()}，跳过主线程 {@code acquire / blit / present}，将世界颜色、深度、
 *       双位手部掩码与独立透明 HUD 写入 4 槽环形信箱空闲槽，提交命令后立刻撒手释放主线程；</li>
 *   <li>独立线程 {@link AsyncWarpReceiver} 消费 GPU 已完工槽位 + 最新真实 {@link FrameMailbox.LiveCameraPose}，
 *       按显示器刷新率执行重投影与 HUD 合成上屏；零实体碰撞入侵、零 20Hz 顿挫、零帧尾阻塞。</li>
 * </ol>
 * </p>
 */
public final class FrameWarpController {
    public static final FrameWarpController INSTANCE = new FrameWarpController();

    private static final Vector4f TRANSPARENT_CLEAR = new Vector4f(0.0f, 0.0f, 0.0f, 0.0f);
    /** 堆外复用的 SDL 事件窥视容量（供 DXGI 同步回退路径使用）。 */
    private static final int SDL_PEEP_CAPACITY = 1024;
    /** 同步回退路径 Batch 1 GPU 完成等待硬超时（250ms）。 */
    private static final long WORLD_BATCH_WAIT_TIMEOUT_NS = 250_000_000L;
    /** 同步回退路径历史帧缓存最大有效时长（500ms）。 */
    private static final long HISTORY_MAX_AGE_NS = 500_000_000L;

    private final FrameMailbox mailbox = new FrameMailbox();
    private final OverscanManager overscan = new OverscanManager();
    private final LivePoseSampler livePoseSampler = new LivePoseSampler();
    private final IrisDepthBridge.IrisDepthSnapshot irisSnapshot = new IrisDepthBridge.IrisDepthSnapshot();
    private SDL_Event.Buffer sdlPeepBuffer = null;
    private final double[] sdlPeepScratch = new double[2];
    private final int[] srDepthRegionScratch = new int[4];
    private long lastWaitTimeoutWarnNs = 0L;
    private boolean loggedSrSwapchainSyncFallback = false;

    // 解耦主循环与异步接收器协同状态
    private boolean decoupledAsyncActive = false;
    private boolean skipRenderThisIteration = false;
    private boolean asyncRenderFrameActive = false;
    private boolean asyncNativeFrameActive = false;
    private boolean asyncCommittedThisFrame = false;
    private boolean pendingAsyncDeactivateAfterSubmit = false;
    private boolean screenshotCapturePendingSubmit = false;
    private long screenshotPendingSubmitIndex = 0L;
    private int activeWriteSlot = -1;
    private long lastLivePosePublishNs = 0L;
    private long currentTickStartNs = 0L;
    private boolean ranTickThisIteration = false;
    private boolean yieldedRenderThisIteration = false;
    private boolean resumedDeferredRenderThisIteration = false;

    // 世界帧刚体归一缓冲（直接调用原版 bobHurt/bobView，按最终组合 VP 核对以同时兼容原版与 Iris 等将 bob 移入视图矩阵的光影）
    private final PoseStack scratchPoseStack = new PoseStack();
    private final Matrix4f oldBaseProj = new Matrix4f();
    private final Matrix4f oldNominalBaseProj = new Matrix4f();
    private final Matrix4f oldExpectedCombinedVP = new Matrix4f();
    private final Matrix4f actualLevelViewRot = new Matrix4f();
    private final Matrix4f actualCombinedVPScratch = new Matrix4f();
    private final Matrix4f oldFoldedViewRot = new Matrix4f();
    private final Matrix4f nominalProjScratch = new Matrix4f();
    private final Matrix4f nominalVPScratch = new Matrix4f();
    private final Matrix4f invNominalVPScratch = new Matrix4f();
    private final double[] oldFoldedCamPos = new double[3];
    private boolean oldPoseFolded = false;
    private boolean actualLevelViewRotCaptured = false;
    private boolean canUseLiveProjThisFrame = false;
    // 交换链呈现模式切换按配置签名去重：若驱动拒绝或回退所选模式，每组配置仅尝试重建一次，绝不周期循环重建
    private boolean surfaceReconfigAttempted = false;
    private ModConfig.FrameWarpMode lastReconfigWarpMode = null;
    private boolean lastReconfigMultiFrameAsync = false;
    private boolean lastReconfigVanillaVsync = false;
    private boolean lastReconfigVrrAutoCap = false;
    private boolean lastReconfigHasVBlank = false;
    private GpuSurface.PresentMode lastReconfigDesiredMode = null;
    private final long[] vblankProbeScratch = new long[2];
    private final io.tythee.FrameDeadlinePolicy.ConsumerSignal rxDisplayProbeSignal =
            new io.tythee.FrameDeadlinePolicy.ConsumerSignal();
    private final io.tythee.FrameDeadlinePolicy.ConsumerSignal rxUpstreamSignal =
            new io.tythee.FrameDeadlinePolicy.ConsumerSignal();

    // 每帧捕获状态
    private boolean frameEligible = false;
    private boolean mode6DoF = false;
    private boolean projCaptured = false;
    private boolean depthCaptured = false;
    private boolean colorCaptured = false;
    private boolean irisActiveThisFrame = false;
    private boolean handMaskCaptured = false;
    private boolean handLayerRedirectActive = false;
    private boolean handLayeredThisFrame = false;
    private boolean hudRedirectActive = false;
    private boolean hudDrawnThisFrame = false;
    private boolean srPendingGuidedDepthCapture = false;
    private int srPendingCaptureMode = 0;
    private int srPendingDepthW = 0;
    private int srPendingDepthH = 0;

    private int frameWidth = 0;
    private int frameHeight = 0;
    private int frameDstWidth = 0;
    private int frameDstHeight = 0;
    private int frameMarginX = 0;
    private int frameMarginY = 0;
    private int frameOverscanXPercent = 0;
    private int frameOverscanYPercent = 0;
    private boolean frameExactCenterCrop = true;
    private long extractTimestampNs = 0L;
    private long frameViewOriginNs = 0L;
    private long frameWorldOriginNs = 0L;

    // extract() 时刻相机姿态（同步 DXGI 回退路径另保留实体位移参数）
    private float oldYRot = 0.0f;
    private float oldXRot = 0.0f;
    private double curCamPosX, curCamPosY, curCamPosZ;
    private boolean curCamPosValid = false;
    private double prevEntityX, prevEntityY, prevEntityZ;
    private double curEntityX, curEntityY, curEntityZ;
    private float eyeHeightOld = 0.0f;
    private float eyeHeightCur = 0.0f;
    private float partialTickAtExtract = 0.0f;
    private float msPerTick = 50.0f;
    private long curContinuityEpoch = 0L;
    private boolean translationAllowed = false;

    private final Matrix4f capturedProj = new Matrix4f();
    private final Matrix4f oldViewRot = new Matrix4f();
    private final Matrix4f newViewRot = new Matrix4f();
    private final Matrix4f oldVP = new Matrix4f();
    private final Matrix4f invOldVP = new Matrix4f();
    private final Matrix4f newVP = new Matrix4f();
    private final Matrix4f invNewVP = new Matrix4f();
    private final Vector3f deltaPosOldMinusNew = new Vector3f();

    // 同步 DXGI 回退路径的上一帧历史缓存元数据
    private boolean historyValid = false;
    private boolean histHandMaskCaptured = false;
    private boolean histIrisActive = false;
    private int histWidth = 0;
    private int histHeight = 0;
    private int histDstWidth = 0;
    private int histDstHeight = 0;
    private long histExtractTimestampNs = 0L;
    private long histContinuityEpoch = 0L;
    private double histCamPosX, histCamPosY, histCamPosZ;
    private WeakReference<Object> histLevelRef = null;
    private final Matrix4f histVP = new Matrix4f();
    private final Matrix4f invHistVP = new Matrix4f();
    private final Vector3f histDeltaPosOldMinusNew = new Vector3f();

    private final long[] tickScheduleScratch = new long[2];

    private FrameWarpController() {
    }

    public FrameMailbox getMailbox() {
        return mailbox;
    }

    public TickTrajectoryBuffer getTickTrajectoryBuffer() {
        return livePoseSampler.getTickTrajectoryBuffer();
    }

    public boolean isDecoupledAsyncActive() {
        return decoupledAsyncActive;
    }

    public boolean isSkipRenderThisIteration() {
        return skipRenderThisIteration;
    }

    public boolean isAsyncRenderFrameActive() {
        return asyncRenderFrameActive;
    }

    private void resetFrameFlags() {
        frameEligible = false;
        mode6DoF = false;
        projCaptured = false;
        depthCaptured = false;
        colorCaptured = false;
        irisActiveThisFrame = false;
        handMaskCaptured = false;
        handLayerRedirectActive = false;
        handLayeredThisFrame = false;
        hudRedirectActive = false;
        hudDrawnThisFrame = false;
        srPendingGuidedDepthCapture = false;
        srPendingCaptureMode = 0;
        srPendingDepthW = 0;
        srPendingDepthH = 0;
        translationAllowed = false;
        curCamPosValid = false;
        curContinuityEpoch = 0L;
        oldPoseFolded = false;
        actualLevelViewRotCaptured = false;
        canUseLiveProjThisFrame = false;
        frameDstWidth = 0;
        frameDstHeight = 0;
        frameMarginX = 0;
        frameMarginY = 0;
        frameOverscanXPercent = 0;
        frameOverscanYPercent = 0;
        frameExactCenterCrop = true;
        irisSnapshot.reset();
    }

    /**
     * 帧尾统一收尾清理（同时覆盖异步与同步路径）：清空每帧状态与超视场规划，
     * 防止绕过 {@code extract()} 的界面切换或第三方 Mod 重绘误沿用上一帧的超视场尺寸。
     */
    private void endFrameCleanup() {
        resetFrameFlags();
        overscan.clear();
        activeWriteSlot = -1;
    }

    public void onBeforeGameRendererUpdate(Minecraft mc, Camera camera) {
        overscan.beginWorldCameraUpdate(mc, camera, isGameplayEligibleForAsync(mc));
    }

    public void onAfterGameRendererUpdate() {
        overscan.endWorldCameraUpdate();
    }

    public float onCameraCalculateFov(float nominalFovDeg) {
        return overscan.onCameraCalculateFov(nominalFovDeg);
    }

    public float getOverscanPerspectiveWidth(float nominalWidth) {
        return overscan.getPerspectiveWidth(nominalWidth);
    }

    public float getOverscanPerspectiveHeight(float nominalHeight) {
        return overscan.getPerspectiveHeight(nominalHeight);
    }

    public float getOverscanCullFovyRad(float fovyRad) {
        return overscan.getCullFovyRad(fovyRad);
    }

    public float getOverscanCullAspect(float nominalAspect) {
        return overscan.getCullAspect(nominalAspect);
    }

    public int getDesiredMainTargetWidth(int windowWidth) {
        return overscan.getDesiredMainTargetWidth(frameEligible, windowWidth);
    }

    public int getDesiredMainTargetHeight(int windowHeight) {
        return overscan.getDesiredMainTargetHeight(frameEligible, windowHeight);
    }

    private boolean hasFrameOverscan() {
        return frameOverscanXPercent > 0 || frameOverscanYPercent > 0;
    }

    public float resolveHandHudFovForLevelRender(float nominalHudFovDeg, boolean hasPostEffects) {
        return overscan.resolveHandHudFovForLevelRender(frameEligible, nominalHudFovDeg, hasPostEffects);
    }

    public void beginLevelRenderHandProjection(boolean hasPostEffects) {
        overscan.beginLevelRenderHandProjection(frameEligible, hasPostEffects);
    }

    public void endLevelRenderHandProjection() {
        overscan.endLevelRenderHandProjection();
    }

    public boolean shouldOverrideHandProjectionSize(float width, float height) {
        return overscan.shouldOverrideHandProjectionSize(width, height);
    }

    public float getOverscanWorldWidth() {
        return overscan.getWorldW();
    }

    public float getOverscanWorldHeight() {
        return overscan.getWorldH();
    }

    /**
     * 供 {@link io.tythee.mixin.ScreenshotWarpMixin} 在玩家按 F2 截图时调用：
     * 当 Frame Warp 激活且最近一次重投影合成缓冲有效时，暂停异步接收器排空在途写操作，
     * 将已裁切、含分层手部与 2D HUD 的完整显示画面拷贝到截图目标返回，做到所见即所得。
     */
    public RenderTarget resolveF2ScreenshotTarget(Minecraft mc, RenderTarget vanillaMainTarget) {
        if (mc == null || vanillaMainTarget == null) {
            return vanillaMainTarget;
        }
        if (ModConfig.INSTANCE.getFrameWarpMode() == ModConfig.FrameWarpMode.OFF) {
            return vanillaMainTarget;
        }
        if (!isGameplayEligibleForAsync(mc)) {
            return vanillaMainTarget;
        }
        if (!VulkanFrameWarpEngine.INSTANCE.hasValidWarpOutput()) {
            return vanillaMainTarget;
        }
        int dispW = mc.getWindow().getWidth();
        int dispH = mc.getWindow().getHeight();
        if (dispW <= 0 || dispH <= 0) {
            return vanillaMainTarget;
        }
        VulkanCommandEncoder vce = currentVulkanEncoder();
        if (vce == null) {
            return vanillaMainTarget;
        }
        // 排空异步接收器：确保 warpOutStorageImage 写完且在本次 CommandEncoder#submit() 完成前不会被覆写
        if (AsyncWarpReceiver.INSTANCE.isEnabledOrInCycle()) {
            AsyncWarpReceiver.INSTANCE.pauseAndDrain();
        }
        TextureTarget ssTarget = VulkanFrameWarpEngine.INSTANCE.prepareScreenshotTargetFromWarpOut(vce, dispW, dispH);
        if (ssTarget != null) {
            screenshotCapturePendingSubmit = true;
            screenshotPendingSubmitIndex = (vce instanceof VulkanSplitSubmitAccess s) ? s.reflex$getCurrentSubmitIndex() : 0L;
            return ssTarget;
        }
        return vanillaMainTarget;
    }

    /**
     * 供 {@link io.tythee.mixin.GameRendererWarpMixin} 在单人世界自动缩略图（{@code takeAutoScreenshot}）时调用：
     * 若本帧开启超视场，将超视场 {@code mainRenderTarget} 中心裁切回名义分辨率，避免缩略图带入广角外圈。
     */
    public RenderTarget resolveWorldAutoScreenshotTarget(RenderTarget mainTarget) {
        if (mainTarget == null || !frameEligible || !hasFrameOverscan()
                || frameDstWidth <= 0 || frameDstHeight <= 0
                || mainTarget.width != frameWidth || mainTarget.height != frameHeight) {
            return mainTarget;
        }
        VulkanCommandEncoder vce = currentVulkanEncoder();
        if (vce == null) {
            return mainTarget;
        }
        TextureTarget cropped = VulkanFrameWarpEngine.INSTANCE.prepareScreenshotTargetFromOverscanCrop(
                vce, mainTarget.getColorTexture(), frameMarginX, frameMarginY, frameDstWidth, frameDstHeight);
        return (cropped != null) ? cropped : mainTarget;
    }

    /** 使同步历史缓存与异步信箱失效（分辨率变更、切世界/菜单、设备重建或关闭 Warp 时调用）。 */
    public void invalidateHistory() {
        historyValid = false;
        histHandMaskCaptured = false;
        histWidth = 0;
        histHeight = 0;
        histDstWidth = 0;
        histDstHeight = 0;
        histExtractTimestampNs = 0L;
        histContinuityEpoch = 0L;
        histLevelRef = null;
        livePoseSampler.resetContinuityTracking(true);
        mailbox.invalidateAll();
    }

    private static VulkanCommandEncoder unwrapVulkanEncoder(CommandEncoder encoder) {
        if (encoder instanceof FrontendCommandEncoder fce && fce.backend() instanceof VulkanCommandEncoder vce) {
            return vce;
        }
        return null;
    }

    private static VulkanCommandEncoder currentVulkanEncoder() {
        try {
            return unwrapVulkanEncoder(RenderSystem.getDevice().createCommandEncoder());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static VulkanSwapchainAccess unwrapVulkanSurface(Minecraft mc) {
        if (mc == null) {
            return null;
        }
        GpuSurface surf = mc.windowSurface();
        if (surf instanceof FrontendGpuSurfaceAccess front
                && front.reflex$getBackend() instanceof VulkanSwapchainAccess vkSurf) {
            return vkSurf;
        }
        return null;
    }

    private boolean isGameplayEligibleForAsync(Minecraft mc) {
        if (mc == null || mc.level == null || mc.player == null) {
            return false;
        }
        if (mc.isPaused() || mc.gui.screen() != null || mc.gui.overlay() != null) {
            return false;
        }
        if (!mc.isWindowActive() || !mc.mouseHandler.isMouseGrabbed()) {
            return false;
        }
        if (mc.options.smoothCamera || !mc.options.getCameraType().isFirstPerson()) {
            return false;
        }
        if (mc.getWindow() == null || mc.getWindow().isIconified()
                || mc.getWindow().getWidth() <= 0 || mc.getWindow().getHeight() <= 0) {
            return false;
        }
        Camera cam = mc.gameRenderer != null ? mc.gameRenderer.mainCamera() : null;
        if (cam != null && (cam.isPanoramicMode() || cam.isDetached())) {
            return false;
        }
        return true;
    }

    private void deactivateAsyncReceiver(boolean clearMailbox) {
        if (decoupledAsyncActive || AsyncWarpReceiver.INSTANCE.isEnabledOrInCycle()) {
            AsyncWarpReceiver.INSTANCE.pauseAndDrain();
        }
        io.tythee.vulkan.VulkanLatencyManager.INSTANCE.setAsyncWarpActive(false);
        FrameWarpState.INSTANCE.onAsyncReceiverPaused();
        decoupledAsyncActive = false;
        skipRenderThisIteration = false;
        asyncRenderFrameActive = false;
        asyncNativeFrameActive = false;
        asyncCommittedThisFrame = false;
        pendingAsyncDeactivateAfterSubmit = false;
        activeWriteSlot = -1;
        lastLivePosePublishNs = 0L;
        currentTickStartNs = 0L;
        ranTickThisIteration = false;
        yieldedRenderThisIteration = false;
        resumedDeferredRenderThisIteration = false;
        ReflexClient.getScheduler().resetDecoupledWaitState();
        overscan.clear();
        if (clearMailbox) {
            livePoseSampler.resetContinuityTracking(true);
            mailbox.invalidateAll();
        } else {
            mailbox.abortWriteSlot();
            mailbox.clearLivePose();
        }
    }

    /**
     * 在 {@code Minecraft#run()} 每轮主循环起点（{@code pollEvents} 之前）调用：
     * 决定本轮是进入「解耦 Tick-Only 迭代」（跳过 {@code renderFrame}、零 GPU 阻塞）、「解耦异步渲染迭代」，
     * 还是回退原版/同步调度路径。
     *
     * @return {@code true} 表示本轮帧首休眠与 {@code startFrame} 已由本控制器接管；
     *         {@code false} 表示走原有 {@link ReflexScheduler#sleep()} + {@code startFrame()} 路径
     */
    private boolean isVBlankClockUsableForCurrentMonitor() {
        ReflexScheduler sched = ReflexClient.getScheduler();
        double hz = sched.getLastRefreshRateHz();
        return io.tythee.DisplayVBlankClock.sample(
                hz > 1.0 ? hz : 0.0, sched.isWindowOnPrimaryMonitor(), vblankProbeScratch);
    }

    /**
     * 供 {@code MinecraftClientMixin} 重定向 {@code GpuSurface.PresentMode.getSupportedVsyncMode}：
     * 垂直同步统一由 Minecraft 原版开关驱动；Frame Warp 开启且原版 V-Sync 开启（非 VRR）且硬件 VBlank 时钟可用时，
     * 底层自动优先选用 {@code MAILBOX}（零撕裂且无 FIFO 阻塞背压），否则回退 {@code FIFO}；关闭时完全保持原版行为。
     */
    public GpuSurface.PresentMode selectSwapchainPresentMode(
            Collection<GpuSurface.PresentMode> supported,
            boolean vanillaVsync) {
        if (supported == null || supported.isEmpty()) {
            return GpuSurface.PresentMode.getSupportedVsyncMode(supported, vanillaVsync);
        }
        ModConfig.FrameWarpMode warpMode = ModConfig.INSTANCE.getFrameWarpMode();
        if (warpMode == ModConfig.FrameWarpMode.OFF
                || io.tythee.compat.SuperResolutionBridge.isVulkanPresentationActive()
                || io.tythee.compat.SuperResolutionBridge.shouldBypassFrameWarp()
                || io.tythee.compat.GgtuBridge.shouldBypassFrameWarp()) {
            return GpuSurface.PresentMode.getSupportedVsyncMode(supported, vanillaVsync);
        }
        boolean multiFrameAsync = ModConfig.INSTANCE.getFrameWarpTargetFps() > 0;
        boolean vrrAutoCap = ModConfig.INSTANCE.isVrrAutoFpsCap();
        boolean hasVBlankClock = multiFrameAsync && vanillaVsync && !vrrAutoCap && isVBlankClockUsableForCurrentMonitor();
        boolean hasImm = supported.contains(GpuSurface.PresentMode.IMMEDIATE);
        boolean hasMbx = supported.contains(GpuSurface.PresentMode.MAILBOX);
        boolean hasFifo = supported.contains(GpuSurface.PresentMode.FIFO);
        boolean hasRelaxed = supported.contains(GpuSurface.PresentMode.FIFO_RELAXED);
        int code = FrameWarpPacing.selectPresentModeCode(
                warpMode, multiFrameAsync, vanillaVsync, vrrAutoCap, hasVBlankClock, hasImm, hasMbx, hasFifo, hasRelaxed);
        GpuSurface.PresentMode mapped = mapCodeToPresentMode(code);
        if (mapped != null && supported.contains(mapped)) {
            return mapped;
        }
        return GpuSurface.PresentMode.getSupportedVsyncMode(supported, vanillaVsync);
    }

    private static GpuSurface.PresentMode mapCodeToPresentMode(int code) {
        switch (code) {
            case FrameWarpPacing.MODE_IMMEDIATE: return GpuSurface.PresentMode.IMMEDIATE;
            case FrameWarpPacing.MODE_MAILBOX: return GpuSurface.PresentMode.MAILBOX;
            case FrameWarpPacing.MODE_FIFO: return GpuSurface.PresentMode.FIFO;
            case FrameWarpPacing.MODE_FIFO_RELAXED: return GpuSurface.PresentMode.FIFO_RELAXED;
            default: return null;
        }
    }

    /**
     * 检测用户热切换 Frame Warp 开关、原版垂直同步或 VRR 选项后，当前交换链呈现模式是否与期望不一致：
     * 若不一致则安全暂停接收器并触发 {@code mc.invalidateSurfaceConfiguration()}，让本帧原版流程无缝重建交换链。
     */
    private boolean syncSurfacePresentModeIfNeeded(Minecraft mc, boolean surfaceNeedsReconfig) {
        if (mc == null || surfaceNeedsReconfig
                || io.tythee.compat.SuperResolutionBridge.isVulkanPresentationActive()
                || io.tythee.compat.SuperResolutionBridge.shouldBypassFrameWarp()
                || io.tythee.compat.GgtuBridge.shouldBypassFrameWarp()) {
            return false;
        }
        GpuSurface surf = mc.windowSurface();
        if (surf == null) {
            return false;
        }
        Optional<GpuSurface.Configuration> curOpt = surf.currentConfiguration();
        if (curOpt.isEmpty()) {
            return false;
        }
        Collection<GpuSurface.PresentMode> supported = surf.supportedPresentModes();
        if (supported == null || supported.isEmpty()) {
            return false;
        }
        boolean vanillaVsync = mc.options != null && Boolean.TRUE.equals(mc.options.enableVsync().get());
        ModConfig.FrameWarpMode warpMode = ModConfig.INSTANCE.getFrameWarpMode();
        boolean multiFrameAsync = ModConfig.INSTANCE.getFrameWarpTargetFps() > 0;
        boolean vrrAutoCap = ModConfig.INSTANCE.isVrrAutoFpsCap();
        boolean hasVBlank = multiFrameAsync && vanillaVsync && !vrrAutoCap && isVBlankClockUsableForCurrentMonitor();
        GpuSurface.PresentMode desired = selectSwapchainPresentMode(supported, vanillaVsync);
        GpuSurface.PresentMode current = curOpt.get().presentMode();
        if (desired == null || desired == current) {
            surfaceReconfigAttempted = false;
            return false;
        }
        boolean sameRequest = surfaceReconfigAttempted
                && lastReconfigWarpMode == warpMode
                && lastReconfigMultiFrameAsync == multiFrameAsync
                && lastReconfigVanillaVsync == vanillaVsync
                && lastReconfigVrrAutoCap == vrrAutoCap
                && lastReconfigHasVBlank == hasVBlank
                && lastReconfigDesiredMode == desired;
        if (sameRequest) {
            return false;
        }
        surfaceReconfigAttempted = true;
        lastReconfigWarpMode = warpMode;
        lastReconfigMultiFrameAsync = multiFrameAsync;
        lastReconfigVanillaVsync = vanillaVsync;
        lastReconfigVrrAutoCap = vrrAutoCap;
        lastReconfigHasVBlank = hasVBlank;
        lastReconfigDesiredMode = desired;
        deactivateAsyncReceiver(true);
        mc.invalidateSurfaceConfiguration();
        ReflexClient.LOGGER.info(
                "[Reflex FrameWarp] 切换交换链呈现模式: {} -> {} (warp={}, vanillaVsync={}, vrr={})",
                current, desired, warpMode, vanillaVsync, vrrAutoCap);
        return true;
    }

    public boolean onMainLoopStart(Minecraft mc, boolean surfaceNeedsReconfig) {
        skipRenderThisIteration = false;
        asyncRenderFrameActive = false;
        asyncNativeFrameActive = false;
        asyncCommittedThisFrame = false;
        pendingAsyncDeactivateAfterSubmit = false;
        ranTickThisIteration = false;
        yieldedRenderThisIteration = false;
        resumedDeferredRenderThisIteration = false;

        if (syncSurfacePresentModeIfNeeded(mc, surfaceNeedsReconfig)) {
            return false;
        }

        ModConfig.FrameWarpMode cfgMode = ModConfig.INSTANCE.getFrameWarpMode();
        if (cfgMode == ModConfig.FrameWarpMode.OFF) {
            if (decoupledAsyncActive || AsyncWarpReceiver.INSTANCE.isEnabled()) {
                deactivateAsyncReceiver(true);
            }
            if (VulkanFrameWarpEngine.INSTANCE.hasResolutionResources()) {
                invalidateHistory();
                endFrameCleanup();
                VulkanFrameWarpEngine.INSTANCE.releaseResolutionResources();
            }
            FrameWarpState.INSTANCE.setOverscanSrPaused(false);
            FrameWarpState.INSTANCE.setOverscanGgtuPaused(false);
            FrameWarpState.INSTANCE.setSrScaledDepthActive(false);
            FrameWarpState.INSTANCE.setAsyncSrSwapchainDegraded(false);
            return false;
        }
        if (io.tythee.compat.SuperResolutionBridge.shouldBypassFrameWarp()) {
            if (decoupledAsyncActive || AsyncWarpReceiver.INSTANCE.isEnabled()) {
                deactivateAsyncReceiver(true);
            }
            FrameWarpState.INSTANCE.setOverscanSrPaused(false);
            FrameWarpState.INSTANCE.setOverscanGgtuPaused(false);
            FrameWarpState.INSTANCE.setSrScaledDepthActive(false);
            FrameWarpState.INSTANCE.setAsyncSrSwapchainDegraded(false);
            FrameWarpState.INSTANCE.recordBypass("sr-framegen");
            return false;
        }
        if (io.tythee.compat.GgtuBridge.shouldBypassFrameWarp()) {
            if (decoupledAsyncActive || AsyncWarpReceiver.INSTANCE.isEnabled()) {
                deactivateAsyncReceiver(true);
            }
            FrameWarpState.INSTANCE.setOverscanSrPaused(false);
            FrameWarpState.INSTANCE.setOverscanGgtuPaused(false);
            FrameWarpState.INSTANCE.setSrScaledDepthActive(false);
            FrameWarpState.INSTANCE.setAsyncSrSwapchainDegraded(false);
            FrameWarpState.INSTANCE.recordBypass("ggtu-framegen");
            return false;
        }

        VulkanSwapchainAccess vkSurf = unwrapVulkanSurface(mc);
        boolean srTookSwapchain = VulkanFrameWarpEngine.INSTANCE.isAvailable()
                && (vkSurf == null)
                && io.tythee.compat.SuperResolutionBridge.isVulkanPresentationActive();
        FrameWarpState.INSTANCE.setAsyncSrSwapchainDegraded(srTookSwapchain);
        if (srTookSwapchain && !loggedSrSwapchainSyncFallback) {
            loggedSrSwapchainSyncFallback = true;
            ReflexClient.LOGGER.info(
                    "[Reflex Compat] SuperResolution 已接管 Vulkan 呈现交换链，异步重投影已自动降级为同步帧尾重投影"
                            + "（未启用 SR 帧生成时，将 SR 呈现后端改为 OpenGL 并重启即可恢复异步重投影）");
        }
        boolean canAsync = VulkanFrameWarpEngine.INSTANCE.isAvailable()
                && !AsyncWarpReceiver.INSTANCE.isFaulted()
                && !surfaceNeedsReconfig
                && vkSurf != null
                && !vkSurf.reflex$isOutOfDateOrSuboptimal()
                && isGameplayEligibleForAsync(mc);

        if (!canAsync) {
            if (decoupledAsyncActive || AsyncWarpReceiver.INSTANCE.isEnabledOrInCycle()) {
                deactivateAsyncReceiver(surfaceNeedsReconfig || vkSurf == null || vkSurf.reflex$isOutOfDateOrSuboptimal());
            }
            return false;
        }

        VulkanCommandEncoder vce = currentVulkanEncoder();
        VulkanSplitSubmitAccess split = (vce instanceof VulkanSplitSubmitAccess s) ? s : null;
        if (split == null || split.reflex$getSubmitSemaphore() == 0L) {
            deactivateAsyncReceiver(false);
            return false;
        }

        ReflexScheduler sched = ReflexClient.getScheduler();
        boolean vanillaVsync = mc.options != null && Boolean.TRUE.equals(mc.options.enableVsync().get());
        boolean multiFrameAsync = ModConfig.INSTANCE.getFrameWarpTargetFps() > 0;
        // 异步多倍补帧（1→N）显式关闭原生驱动休眠防止状态机残留；
        // 1:1 仅降延迟模式（targetFps == 0）天然 1 世界帧 ↔ 1 Present，允许 NV Reflex / AMD Anti-Lag 2 原厂调度与重投影并存。
        io.tythee.vulkan.VulkanLatencyManager.INSTANCE.setAsyncWarpActive(multiFrameAsync);

        AsyncWarpReceiver.INSTANCE.setTargetRefreshHz(sched.getLastRefreshRateHz());
        AsyncWarpReceiver.INSTANCE.setOnPrimaryMonitor(sched.isWindowOnPrimaryMonitor());
        AsyncWarpReceiver.INSTANCE.setVsyncEnabled(vanillaVsync);
        sched.checkCompletedQueries();

        decoupledAsyncActive = true;

        // 首帧、刚重建资源信箱为空或上一轮 F2 截图等待提交：立即执行一次异步世界渲染以触发 CommandEncoder#submit()
        if (screenshotCapturePendingSubmit
                || mailbox.getLatestSubmittedFrameSeq() == 0L
                || !VulkanFrameWarpEngine.INSTANCE.isReadyForAsync()) {
            sched.resetDecoupledWaitState();
            asyncRenderFrameActive = true;
            asyncNativeFrameActive = !multiFrameAsync && io.tythee.NativeLatencyBridge.isNativeSchedulingActive();
            sched.startFrame(System.nanoTime(), 0L);
            return true;
        }

        // 上一轮在 tick() 后因欠异步重投影一拍鼠标而顺延了 renderFrame()：本轮零等待恢复，立刻跑 pollEvents() 并提交世界帧
        if (sched.hasDeferredDecoupledFrame()) {
            computeInputAndTickSliceNs(mc, sched);
            if (sched.resumeDeferredDecoupledFrame(System.nanoTime())) {
                asyncRenderFrameActive = true;
                asyncNativeFrameActive = false;
                resumedDeferredRenderThisIteration = true;
                return true;
            }
        }

        long completedSub = split.reflex$queryCompletedSubmitIndex();
        int inFlightFrames = mailbox.countInFlightSlots(completedSub);
        long earliestInFlightSub = mailbox.getEarliestInFlightSubmitIndex(completedSub);
        long maxWaitSliceNs = computeInputAndTickSliceNs(mc, sched);

        // 1:1 仅降延迟 + 原厂 Reflex / Anti-Lag 2 并存路径：
        // 保证 RenderPearl 命令池深度不超限且未呈现积压不超过 1 帧，确保严格的 1:1 sleep <-> present 归因；
        // 由原生驱动执行切片式休眠，主线程保持高频输入与 20Hz Tick。
        if (!multiFrameAsync && io.tythee.NativeLatencyBridge.isNativeSchedulingActive()) {
            long unpresented = mailbox.getLatestSubmittedFrameSeq() - AsyncWarpReceiver.INSTANCE.getLastPresentedFrameSeq();
            if (inFlightFrames >= 2 || unpresented >= 2L) {
                if (earliestInFlightSub > 0L) {
                    if (maxWaitSliceNs > io.tythee.SleepOvershootTracker.DEFAULT_MIN_SLEEP_BUDGET_NS) {
                        split.reflex$waitSubmitIndex(earliestInFlightSub, maxWaitSliceNs);
                    }
                } else if (maxWaitSliceNs > io.tythee.SleepOvershootTracker.DEFAULT_MIN_SLEEP_BUDGET_NS) {
                    java.util.concurrent.locks.LockSupport.parkNanos(Math.min(1_000_000L, maxWaitSliceNs));
                }
                skipRenderThisIteration = true;
                return true;
            }
            long nextFrameId = sched.peekNextFrameId();
            long nativeRes = io.tythee.NativeLatencyBridge.pollSlicedSleep(nextFrameId, maxWaitSliceNs);
            if (nativeRes == io.tythee.NativeLatencyBridge.SLICE_PENDING) {
                skipRenderThisIteration = true;
                return true;
            }
            if (nativeRes >= 0L) {
                sched.startFrameForNativeDecoupled(System.nanoTime(), nativeRes);
                asyncRenderFrameActive = true;
                asyncNativeFrameActive = true;
                return true;
            }
        }

        boolean vsyncActive = vanillaVsync || vkSurf.reflex$isFifoPresentMode();
        boolean windowIconified = mc.getWindow() != null && mc.getWindow().isIconified();
        AsyncWarpReceiver.INSTANCE.resolveUpstreamSignal(
                System.nanoTime(),
                multiFrameAsync,
                vsyncActive,
                ModConfig.INSTANCE.isVrrAutoFpsCap(),
                windowIconified,
                vblankProbeScratch,
                rxDisplayProbeSignal,
                rxUpstreamSignal);

        if (sched.pollDecoupledFrameWake(
                maxWaitSliceNs, inFlightFrames, earliestInFlightSub, rxUpstreamSignal)) {
            asyncRenderFrameActive = true;
            asyncNativeFrameActive = false;
            return true;
        }
        // 距对齐点或锁帧节拍尚有余量、或队列已达 2 帧：本轮跳过 renderFrame()，只跑输入轮询 + 准点 20Hz Tick + 实时相机更新
        skipRenderThisIteration = true;
        return true;
    }

    /**
     * 纯物理截止点解耦切片计算（无半刷新周期魔法数与硬钳制）：
     * <ul>
     *   <li>下一次游戏 Tick 截止点（扣回 {@code DeltaTracker.Timer} 整毫秒截断余数，冻结/暂停时不触发）；</li>
     *   <li>异步接收器下一次重投影起跑前的实时位姿采样截止点（自动叠加主线程实测睡眠过冲，同拍已采则步进下一拍）。</li>
     * </ul>
     */
    /**
     * 计算距离下一次原版 {@code DeltaTracker.Timer#advanceGameTime} 触发 {@code >= 1 Tick} 的带符号纳秒偏移与 Tick 周期：
     * <ul>
     *   <li>{@code out[0] >= 0}：距下一次 Tick 边界的剩余纳秒；</li>
     *   <li>{@code out[0] < 0}：Tick 边界已被阻塞拖过，绝对值为滞后纳秒（供只读 {@code align[tick->20hz]} 探针完整度量延迟）；</li>
     *   <li>{@code out[1]}：当前 Tick 周期（纳秒，标准 20Hz 为 50ms）；</li>
     *   <li>暂停、冻结或无世界时返回 {@code false}。</li>
     * </ul>
     */
    private static boolean computeTickSchedule(Minecraft mc, long[] outSignedRemAndPeriodNs) {
        try {
            if (mc != null && mc.level != null && mc.getDeltaTracker() != null) {
                net.minecraft.client.DeltaTracker dt = mc.getDeltaTracker();
                boolean ticking = !mc.isPaused() && !mc.level.tickRateManager().isFrozen();
                long elapsedSinceTimerMsNs = 0L;
                if (dt instanceof DeltaTrackerTimerAccess timer) {
                    ticking = ticking && !timer.reflex$isPaused() && !timer.reflex$isFrozen();
                    if (ticking) {
                        long nowUtil = net.minecraft.util.Util.getNanos();
                        long timerClockUtilNs = FrameWarpMath.resolveTimerClockNs(nowUtil, timer.reflex$getLastMs());
                        elapsedSinceTimerMsNs = Math.max(0L, nowUtil - timerClockUtilNs);
                    }
                }
                if (ticking) {
                    float mspt = Math.max(1.0f, mc.level.tickRateManager().millisecondsPerTick());
                    float partial = Math.max(0.0f, Math.min(1.0f, dt.getGameTimeDeltaPartialTick(false)));
                    // 对齐原版 DeltaTracker.Timer#advanceGameTime 的整毫秒阶跃：仅当 Util.getMillis() 跨过
                    // lastMs + deltaMs 时才真正产出 >= 1 Tick，避免在最后亚毫秒内提前空转
                    long deltaMs = (partial >= 1.0f) ? 0L : Math.max(1L, (long) Math.ceil((1.0 - (double) partial) * (double) mspt));
                    if (deltaMs > 0L && (partial + ((float) deltaMs / mspt)) < 1.0f) {
                        deltaMs++;
                    }
                    outSignedRemAndPeriodNs[0] = deltaMs * 1_000_000L - elapsedSinceTimerMsNs;
                    outSignedRemAndPeriodNs[1] = Math.max(1_000_000L, Math.round((double) mspt * 1_000_000.0));
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        outSignedRemAndPeriodNs[0] = Long.MIN_VALUE;
        outSignedRemAndPeriodNs[1] = 0L;
        return false;
    }

    private long computeRemainingToNextTickNs(Minecraft mc) {
        if (!computeTickSchedule(mc, tickScheduleScratch)) {
            return -1L;
        }
        return Math.max(0L, tickScheduleScratch[0]);
    }

    private long computeInputAndTickSliceNs(Minecraft mc, ReflexScheduler sched) {
        long nowNs = System.nanoTime();
        long toNextTickNs = -1L;
        if (computeTickSchedule(mc, tickScheduleScratch)) {
            long signedRemNs = tickScheduleScratch[0];
            toNextTickNs = Math.max(0L, signedRemNs);
            if (sched != null) {
                sched.armPendingTickDeadline(nowNs + signedRemNs, tickScheduleScratch[1]);
            }
        } else if (sched != null) {
            sched.clearPendingTickDeadline();
        }

        long nextWarpStartNs = 0L;
        long rxPeriodNs = 0L;
        if (AsyncWarpReceiver.INSTANCE.isEnabled()) {
            nextWarpStartNs = AsyncWarpReceiver.INSTANCE.getPublishedNextWarpStartNs();
            io.tythee.FrameDeadlinePolicy.ConsumerSignal rxSig = AsyncWarpReceiver.INSTANCE.getPublishedConsumerSignal();
            if (rxSig != null && rxSig.isFixedRate()) {
                rxPeriodNs = rxSig.periodNs;
            }
        }
        long mainOvershootNs = (sched != null) ? sched.getEstimatedSliceOvershootNs() : 0L;
        return FrameWarpPacing.computeDecoupledWaitSliceNs(
                nowNs, toNextTickNs, nextWarpStartNs, rxPeriodNs, lastLivePosePublishNs, mainOvershootNs);
    }

    public void onClientEntityHardTeleport(Entity target) {
        livePoseSampler.onClientEntityHardTeleport(target);
    }

    private FrameMailbox.LiveCameraPose sampleAndPublishLivePose(Minecraft mc, boolean notifyReceiverIfChanged) {
        return sampleAndPublishLivePose(mc, notifyReceiverIfChanged, false, 0L);
    }

    private FrameMailbox.LiveCameraPose sampleAndPublishLivePose(
            Minecraft mc,
            boolean notifyReceiverIfChanged,
            boolean recordCompletedTickNow,
            long completedTickStartNs) {
        FrameMailbox.LiveCameraPose pose = livePoseSampler.sampleAndPublish(
                mc, mailbox, notifyReceiverIfChanged, recordCompletedTickNow, completedTickStartNs);
        if (pose != null) {
            long originNs = (pose.viewOriginNs > 0L) ? pose.viewOriginNs : System.nanoTime();
            lastLivePosePublishNs = originNs;
        }
        return pose;
    }

    /** 在 {@code Minecraft#tick()} 入口记录本次 Tick 实际启动墙钟时刻。 */
    public void onBeforeTick() {
        currentTickStartNs = System.nanoTime();
        if (decoupledAsyncActive) {
            ranTickThisIteration = true;
        }
    }

    /**
     * 在 {@code Minecraft#tick()} 返回处即刻把刚算完的离散位移推入无死区自适应 {@link TickTrajectoryBuffer}
     * 并原子发布至 {@link FrameMailbox}，消除 {@code tick() -> renderFrame()} 交接死区（兼容单轮追赶多 Tick）。
     */
    public void onAfterTick(Minecraft mc) {
        if (!decoupledAsyncActive || !isGameplayEligibleForAsync(mc)) {
            return;
        }
        try {
            sampleAndPublishLivePose(mc, true, true, currentTickStartNs);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 在 {@code Minecraft#runTick} 准备调用 {@code renderFrame()} 前决定是否跳过本轮世界渲染：
     * <ul>
     *   <li>若帧首已决定本轮为解耦 Tick-Only 迭代（{@code skipRenderThisIteration}），直接跳过；</li>
     *   <li>若本轮刚跑完 {@code tick()} 且按统一位姿拍点碰撞规则
     *       （{@link FrameWarpPacing#shouldYieldRenderForPoseBeat}）判定此刻欠异步重投影一拍新鲜鼠标，
     *       则撤回未提交的帧采集器并顺延到紧接着下一轮（跑完一次 {@code pollEvents()} 后）立即渲染，
     *       且严格防饿死（顺延恢复轮次绝不再让位）。</li>
     * </ul>
     */
    public boolean shouldSkipDecoupledRenderFrame(Minecraft mc) {
        if (skipRenderThisIteration) {
            return true;
        }
        if (!decoupledAsyncActive
                || !asyncRenderFrameActive
                || asyncNativeFrameActive
                || !ranTickThisIteration
                || resumedDeferredRenderThisIteration
                || yieldedRenderThisIteration
                || screenshotCapturePendingSubmit
                || mailbox.getLatestSubmittedFrameSeq() <= 0L
                || !VulkanFrameWarpEngine.INSTANCE.isReadyForAsync()
                || !AsyncWarpReceiver.INSTANCE.isEnabled()) {
            return false;
        }
        long nextWarpStartNs = AsyncWarpReceiver.INSTANCE.getPublishedNextWarpStartNs();
        if (nextWarpStartNs <= 0L) {
            return false;
        }
        io.tythee.FrameDeadlinePolicy.ConsumerSignal rxSig = AsyncWarpReceiver.INSTANCE.getPublishedConsumerSignal();
        long rxPeriodNs = (rxSig != null && rxSig.isFixedRate()) ? rxSig.periodNs : 0L;
        ReflexScheduler sched = ReflexClient.getScheduler();
        Long estSub = sched.getEstimateSubmissionTimeNs();
        long expectedRenderCpuNs = (estSub != null && estSub > 0L) ? estSub : 3_000_000L;
        expectedRenderCpuNs += Math.max(1_000_000L, expectedRenderCpuNs >>> 1);
        long nowNs = System.nanoTime();
        if (!FrameWarpPacing.shouldYieldRenderForPoseBeat(
                nowNs, sched.getLastInputPollNs(), expectedRenderCpuNs, nextWarpStartNs, rxPeriodNs)) {
            return false;
        }
        if (!sched.deferCurrentDecoupledFrame()) {
            return false;
        }
        asyncRenderFrameActive = false;
        yieldedRenderThisIteration = true;
        return true;
    }

    /**
     * 按需撞车预发布（方案 A）：
     * 在主线程刚完成 {@code RenderSystem#pollEvents} 后，仅当本轮即将进入阻塞区（到点的 {@code tick()}
     * 或即将录制世界帧 {@code renderFrame()}）且异步接收器下一次重投影起跑点落在预计阻塞窗口内时，
     * 才提前消费鼠标并发布最新视角位姿；非阻塞的常规唤醒轮次完全跳过，消除冗余重复采样。
     */
    public void onAfterInputPoll(Minecraft mc) {
        if (!decoupledAsyncActive || !AsyncWarpReceiver.INSTANCE.isEnabled() || !isGameplayEligibleForAsync(mc)) {
            return;
        }
        long toNextTickNs = computeRemainingToNextTickNs(mc);
        boolean tickImminent = (toNextTickNs >= 0L && toNextTickNs <= 1_500_000L);
        boolean renderThisIter = this.asyncRenderFrameActive;
        if (!tickImminent && !renderThisIter) {
            return;
        }
        ReflexScheduler sched = ReflexClient.getScheduler();
        long expectedBlockNs = 0L;
        if (tickImminent) {
            Long estSim = sched.getEstimateSimTimeNs();
            expectedBlockNs += (estSim != null && estSim > 0L) ? estSim : 1_500_000L;
        }
        if (renderThisIter) {
            Long estSub = sched.getEstimateSubmissionTimeNs();
            expectedBlockNs += (estSub != null && estSub > 0L) ? estSub : 3_000_000L;
        }
        expectedBlockNs += Math.max(1_000_000L, expectedBlockNs >>> 1);
        long nextWarpStartNs = AsyncWarpReceiver.INSTANCE.getPublishedNextWarpStartNs();
        io.tythee.FrameDeadlinePolicy.ConsumerSignal rxSig = AsyncWarpReceiver.INSTANCE.getPublishedConsumerSignal();
        long rxPeriodNs = (rxSig != null && rxSig.isFixedRate()) ? rxSig.periodNs : 0L;
        if (!FrameWarpPacing.shouldPrePublishPoseBeforeBlock(
                System.nanoTime(), expectedBlockNs, nextWarpStartNs, rxPeriodNs)) {
            return;
        }
        try {
            mc.mouseHandler.handleAccumulatedMovement();
            sampleAndPublishLivePose(mc, true);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 解耦 Tick-Only 迭代（跳过 {@code renderFrame()}）：
     * 在主线程直接调用原版 {@code Camera} 与 {@code bobHurt/bobView} 产出最新标准相机位姿并发布给异步接收器。
     */
    public void onDecoupledTickOnlyIteration(Minecraft mc) {
        skipRenderThisIteration = false;
        VulkanSwapchainAccess vkSurf = unwrapVulkanSurface(mc);
        boolean badSurface = (vkSurf == null || vkSurf.reflex$isOutOfDateOrSuboptimal());
        if (badSurface || !isGameplayEligibleForAsync(mc)) {
            deactivateAsyncReceiver(badSurface);
            return;
        }
        try {
            sampleAndPublishLivePose(mc, true);
        } catch (Throwable ignored) {
        }
        FrameWarpState.INSTANCE.recordDecoupledTickOnly();
        ReflexClient.getScheduler().checkCompletedQueries();
    }

    /** 在 {@code Minecraft#renderFrame} 调用 {@code windowSurface.acquireNextTexture()} 前决定是否交由异步接收器独占。 */
    public boolean shouldBypassMainSurfaceAcquire(Minecraft mc, GpuSurface surface) {
        if (!asyncRenderFrameActive) {
            // 关键不变量：setScreenAndShow / disconnect / exitWorldAndClose 会绕过 Minecraft#run() 直接调用 renderFrame()，
            // 此时 asyncRenderFrameActive 为 false 但异步接收器可能仍在运行；必须先暂停并排空接收器归还 Swapchain 所有权，
            // 严禁主线程与接收器并发调用 vkAcquireNextImageKHR 导致交换链死锁。
            if (decoupledAsyncActive || AsyncWarpReceiver.INSTANCE.isEnabledOrInCycle()) {
                deactivateAsyncReceiver(false);
            }
            return false;
        }
        VulkanSwapchainAccess vkSurf = unwrapVulkanSurface(mc);
        boolean badSurface = (vkSurf == null || vkSurf.reflex$isOutOfDateOrSuboptimal());
        if (badSurface || !isGameplayEligibleForAsync(mc)) {
            deactivateAsyncReceiver(badSurface);
            return false;
        }
        return true;
    }

    /** 在 {@code Minecraft#renderFrame} 因窗口缩放/切全屏准备调用 {@code windowSurface.configure()} 前安全暂停接收器。 */
    public void onBeforeSurfaceConfigure() {
        deactivateAsyncReceiver(true);
    }

    /** 在游戏退出或窗口关闭时彻底关闭异步接收器线程。 */
    public void onGameShutdown() {
        AsyncWarpReceiver.INSTANCE.shutdown();
        releaseResources();
    }

    /**
     * 在 {@code GameRenderer#extract} 入口清空每帧标志，避免主菜单/窗口最小化等跳过渲染时残留上一帧状态。
     */
    public void onBeginExtract(boolean renderLevel) {
        resetFrameFlags();
        activeWriteSlot = -1;
        if (!renderLevel) {
            overscan.clear();
        }
        if (ModConfig.INSTANCE.getFrameWarpMode() == ModConfig.FrameWarpMode.OFF) {
            overscan.clear();
            invalidateHistory();
            FrameWarpState.INSTANCE.recordBypass("off");
        }
    }

    /**
     * 在 {@code GameRenderer#extractCamera} 刚结束后调用，决定本帧是否进入 Frame Warp 并记录基准姿态。
     */
    public void onAfterCameraExtract(Minecraft mc, Camera camera, CameraRenderState state) {
        resetFrameFlags();

        ModConfig.FrameWarpMode cfgMode = ModConfig.INSTANCE.getFrameWarpMode();
        if (cfgMode == ModConfig.FrameWarpMode.OFF) {
            overscan.abortAndRestoreProjection(state);
            invalidateHistory();
            FrameWarpState.INSTANCE.setOverscanSrPaused(false);
            FrameWarpState.INSTANCE.setOverscanGgtuPaused(false);
            FrameWarpState.INSTANCE.setSrScaledDepthActive(false);
            FrameWarpState.INSTANCE.setAsyncSrSwapchainDegraded(false);
            FrameWarpState.INSTANCE.recordBypass("off");
            return;
        }
        if (io.tythee.compat.SuperResolutionBridge.shouldBypassFrameWarp()) {
            overscan.abortAndRestoreProjection(state);
            invalidateHistory();
            FrameWarpState.INSTANCE.setOverscanSrPaused(false);
            FrameWarpState.INSTANCE.setOverscanGgtuPaused(false);
            FrameWarpState.INSTANCE.setSrScaledDepthActive(false);
            FrameWarpState.INSTANCE.setAsyncSrSwapchainDegraded(false);
            FrameWarpState.INSTANCE.recordBypass("sr-framegen");
            return;
        }
        if (io.tythee.compat.GgtuBridge.shouldBypassFrameWarp()) {
            overscan.abortAndRestoreProjection(state);
            invalidateHistory();
            FrameWarpState.INSTANCE.setOverscanSrPaused(false);
            FrameWarpState.INSTANCE.setOverscanGgtuPaused(false);
            FrameWarpState.INSTANCE.setSrScaledDepthActive(false);
            FrameWarpState.INSTANCE.setAsyncSrSwapchainDegraded(false);
            FrameWarpState.INSTANCE.recordBypass("ggtu-framegen");
            return;
        }
        if (!VulkanFrameWarpEngine.INSTANCE.isAvailable()) {
            overscan.abortAndRestoreProjection(state);
            invalidateHistory();
            FrameWarpState.INSTANCE.recordBypass("no-vulkan");
            return;
        }
        if (mc == null || camera == null || state == null || mc.level == null || mc.player == null) {
            overscan.abortAndRestoreProjection(state);
            invalidateHistory();
            FrameWarpState.INSTANCE.recordBypass("no-world");
            return;
        }
        if (mc.isPaused() || mc.gui.screen() != null || mc.gui.overlay() != null) {
            overscan.abortAndRestoreProjection(state);
            invalidateHistory();
            FrameWarpState.INSTANCE.recordBypass("gui-open");
            return;
        }
        if (!mc.isWindowActive() || !mc.mouseHandler.isMouseGrabbed()) {
            overscan.abortAndRestoreProjection(state);
            invalidateHistory();
            FrameWarpState.INSTANCE.recordBypass("ungrabbed");
            return;
        }
        if (mc.options.smoothCamera) {
            overscan.abortAndRestoreProjection(state);
            invalidateHistory();
            FrameWarpState.INSTANCE.recordBypass("smooth-cam");
            return;
        }
        if (!state.initialized || !state.isFirstPerson || state.isPanoramicMode || camera.isDetached()) {
            overscan.abortAndRestoreProjection(state);
            invalidateHistory();
            FrameWarpState.INSTANCE.recordBypass("non-fpv");
            return;
        }

        // 核对窗口是否已最小化或退化为零尺寸，以及超视场布局与当前窗口尺寸是否一致
        int curWinW = mc.getWindow().getWidth();
        int curWinH = mc.getWindow().getHeight();
        if (mc.getWindow().isIconified() || curWinW <= 0 || curWinH <= 0) {
            overscan.abortAndRestoreProjection(state);
            invalidateHistory();
            FrameWarpState.INSTANCE.recordBypass("iconified");
            return;
        }
        if (overscan.isPlanned() && (curWinW != overscan.getDisplayW() || curWinH != overscan.getDisplayH())) {
            overscan.abortAndRestoreProjection(state);
        }

        frameEligible = true;
        mode6DoF = (cfgMode == ModConfig.FrameWarpMode.LATE_6DOF);
        extractTimestampNs = System.nanoTime();
        frameViewOriginNs = ReflexClient.getScheduler().getCurrentFrameInputSampleTime();
        if (frameViewOriginNs <= 0L) {
            frameViewOriginNs = extractTimestampNs;
        }
        frameWorldOriginNs = ReflexClient.getScheduler().getCurrentFrameWorldOriginTime();
        if (frameWorldOriginNs <= 0L) {
            frameWorldOriginNs = frameViewOriginNs;
        }
        oldYRot = state.yRot;
        oldXRot = state.xRot;
        oldViewRot.set(state.viewRotationMatrix);
        capturedProj.set(state.projectionMatrix);
        oldBaseProj.set(state.projectionMatrix);
        if (overscan.isPlanned()) {
            overscan.unscaleProjection(oldBaseProj, oldNominalBaseProj);
            frameDstWidth = overscan.getDisplayW();
            frameDstHeight = overscan.getDisplayH();
            frameMarginX = overscan.getMarginX();
            frameMarginY = overscan.getMarginY();
            frameOverscanXPercent = overscan.getPlannedPercentX();
            frameOverscanYPercent = overscan.getPlannedPercentY();
            frameExactCenterCrop = overscan.isExactCenterCrop();
        } else {
            oldNominalBaseProj.set(oldBaseProj);
            frameDstWidth = curWinW;
            frameDstHeight = curWinH;
            frameMarginX = 0;
            frameMarginY = 0;
            frameOverscanXPercent = 0;
            frameOverscanYPercent = 0;
            frameExactCenterCrop = true;
        }
        oldPoseFolded = false;
        actualLevelViewRotCaptured = false;
        canUseLiveProjThisFrame = false;

        Vec3 camPos = (state.pos != null) ? state.pos : camera.position();
        if (camPos != null) {
            curCamPosX = camPos.x;
            curCamPosY = camPos.y;
            curCamPosZ = camPos.z;
            curCamPosValid = true;
            livePoseSampler.updateCameraDomainContinuity(mc, camera);
            curContinuityEpoch = livePoseSampler.getContinuityEpoch();
        }

        if (asyncRenderFrameActive) {
            if (curCamPosValid) {
                // 直接调用原版 bobHurt / bobView 取得本帧局部相机变换并刚体归一，不复刻原版公式
                scratchPoseStack.setIdentity();
                boolean applyBobView = mc.options != null && Boolean.TRUE.equals(mc.options.bobView().get());
                if (mc.gameRenderer instanceof GameRendererWarpAccess grAccess) {
                    grAccess.reflex$applyCameraPoseEffects(state, scratchPoseStack, applyBobView);
                }
                Matrix4f poseMat = scratchPoseStack.last().pose();
                oldExpectedCombinedVP.set(oldBaseProj).mul(poseMat).mul(oldViewRot);
                oldPoseFolded = FrameWarpMath.foldLocalViewPose(
                        curCamPosX, curCamPosY, curCamPosZ,
                        oldViewRot,
                        poseMat,
                        oldFoldedCamPos,
                        oldFoldedViewRot);
                // 冷启动尚无 livePose 时先种子发布名义投影位姿；常态下不以 1ms 截断的 extract 坐标倒退覆盖亚毫秒 livePose
                if (mailbox.getLivePose() == null) {
                    double pubX = oldPoseFolded ? oldFoldedCamPos[0] : curCamPosX;
                    double pubY = oldPoseFolded ? oldFoldedCamPos[1] : curCamPosY;
                    double pubZ = oldPoseFolded ? oldFoldedCamPos[2] : curCamPosZ;
                    Matrix4fc pubRot = oldPoseFolded ? oldFoldedViewRot : oldViewRot;
                    mailbox.publishLivePose(
                            frameViewOriginNs,
                            frameWorldOriginNs,
                            pubX, pubY, pubZ,
                            curCamPosX, curCamPosY, curCamPosZ,
                            oldYRot, oldXRot,
                            pubRot,
                            oldViewRot,
                            oldPoseFolded ? oldNominalBaseProj : null,
                            mc.level,
                            livePoseSampler.getContinuityEpoch());
                }
            }
            VulkanCommandEncoder vce = currentVulkanEncoder();
            long completed = (vce instanceof VulkanSplitSubmitAccess s) ? s.reflex$queryCompletedSubmitIndex() : 0L;
            activeWriteSlot = mailbox.acquireWriteSlot(completed);
            if (activeWriteSlot < 0) {
                overscan.abortAndRestoreProjection(state);
                frameEligible = false;
                return;
            }
            // 解耦异步路径不依赖旧式外推路径
            translationAllowed = false;
            return;
        }

        // 同步 DXGI 回退路径：仅在当前已模拟完成的 [prevPos, curPos] (partialTick ∈ [0, 1]) 内零外推精确插值，
        // 复用与异步主路径完全一致的事件驱动 continuityEpoch，不做距离阈值或碰撞状态猜测
        Entity camEntity = camera.entity();
        if (camEntity != null && !camEntity.isSpectator() && !mc.level.tickRateManager().isFrozen()) {
            prevEntityX = camEntity.xo;
            prevEntityY = camEntity.yo;
            prevEntityZ = camEntity.zo;
            curEntityX = camEntity.position().x;
            curEntityY = camEntity.position().y;
            curEntityZ = camEntity.position().z;
            float eyeH = camEntity.getEyeHeight();
            eyeHeightOld = eyeH;
            eyeHeightCur = eyeH;
            partialTickAtExtract = state.cameraEntityPartialTicks;
            msPerTick = Math.max(1.0f, mc.level.tickRateManager().millisecondsPerTick());
            translationAllowed = true;
        } else {
            translationAllowed = false;
        }
    }

    /**
     * 在 {@code GameRenderer#renderLevel} 上传最终投影矩阵时记录 {@code capturedProj}，
     * 待 {@link #onAfterLevelRender} 拿到最终视图矩阵后按组合 {@code VP = P_final * V_actual} 统一核对。
     */
    public void onLevelProjectionUploaded(Matrix4fc finalProj) {
        if (!frameEligible || finalProj == null) {
            return;
        }
        capturedProj.set(finalProj);
        projCaptured = true;
    }

    /**
     * 在 {@code LevelRenderer#render} 完成之后、{@code render3dHud} 清空主深度缓冲之前：
     * <ol>
     *   <li>按最终组合矩阵 {@code capturedProj * cameraState.viewRotationMatrix} 核对是否与预期
     *       {@code oldBaseProj * bobPose * oldViewRot} 一致（原版将 {@code bobView} 乘入投影矩阵，
     *       Iris {@code MixinModelViewBobbing} 则改乘入视图矩阵，两者组合 {@code VP} 严格相等）；</li>
     *   <li>捕获世界深度；若当前激活了 Iris 光影管线，同时借助 {@code depthtex1/depthtex2} 差分提取像素级手部掩码。</li>
     * </ol>
     */
    public void onAfterLevelRender(RenderTarget mainTarget, CameraRenderState cameraState) {
        if (!frameEligible || mainTarget == null) {
            return;
        }
        if (cameraState != null && cameraState.viewRotationMatrix != null) {
            actualLevelViewRot.set(cameraState.viewRotationMatrix);
            actualLevelViewRotCaptured = true;
            if (projCaptured) {
                canUseLiveProjThisFrame = oldPoseFolded
                        && FrameWarpMath.matchesExpectedCombinedVP(
                                oldExpectedCombinedVP,
                                capturedProj,
                                actualLevelViewRot,
                                actualCombinedVPScratch,
                                1e-4f);
            }
        }
        VulkanCommandEncoder vce = currentVulkanEncoder();
        if (vce == null) {
            frameEligible = false;
            FrameWarpState.INSTANCE.recordBypass("no-vk-enc");
            return;
        }
        int w = mainTarget.width;
        int h = mainTarget.height;
        int dstW = (overscan.isPlanned() && w == overscan.getWorldW() && h == overscan.getWorldH() && frameDstWidth > 0)
                ? frameDstWidth : w;
        int dstH = (overscan.isPlanned() && w == overscan.getWorldW() && h == overscan.getWorldH() && frameDstHeight > 0)
                ? frameDstHeight : h;
        if (dstW == w && dstH == h) {
            frameDstWidth = w;
            frameDstHeight = h;
            frameMarginX = 0;
            frameMarginY = 0;
            frameOverscanXPercent = 0;
            frameOverscanYPercent = 0;
            frameExactCenterCrop = true;
        }
        if (!VulkanFrameWarpEngine.INSTANCE.ensureReady(vce, w, h, dstW, dstH)) {
            frameEligible = false;
            return;
        }
        // ensureReady 可能因分辨率变化重建资源并清空 mailbox，若在异步路径则重新申请写入槽
        if (asyncRenderFrameActive && mailbox.getWritingSlot() < 0) {
            long completed = (vce instanceof VulkanSplitSubmitAccess s) ? s.reflex$queryCompletedSubmitIndex() : 0L;
            activeWriteSlot = mailbox.acquireWriteSlot(completed);
            if (activeWriteSlot < 0) {
                frameEligible = false;
                return;
            }
        }
        frameWidth = w;
        frameHeight = h;

        GpuTexture mainDepth = mainTarget.getDepthTexture();
        if (mainDepth == null || mainDepth.isClosed()) {
            frameEligible = false;
            FrameWarpState.INSTANCE.recordBypass("no-depth");
            return;
        }

        boolean irisOn = IrisDepthBridge.queryIrisDepths(irisSnapshot);
        irisActiveThisFrame = irisOn;
        int captureMode = (irisOn && irisSnapshot.noTranslucentsDepth != null && irisSnapshot.noHandDepth != null) ? 1 : 0;

        int depthRx = 0;
        int depthRy = 0;
        int depthRw = mainDepth.getWidth(0);
        int depthRh = mainDepth.getHeight(0);
        boolean srScaledDepth = io.tythee.compat.SuperResolutionBridge.resolveActiveDepthRegion(
                depthRw, depthRh, w, h, srDepthRegionScratch);
        if (srScaledDepth) {
            depthRx = srDepthRegionScratch[0];
            depthRy = srDepthRegionScratch[1];
            depthRw = srDepthRegionScratch[2];
            depthRh = srDepthRegionScratch[3];
        }
        FrameWarpState.INSTANCE.setSrScaledDepthActive(srScaledDepth);

        int slot = asyncRenderFrameActive ? activeWriteSlot : -1;
        if (srScaledDepth && (depthRw < w || depthRh < h)) {
            if (VulkanFrameWarpEngine.INSTANCE.recordCaptureSrRawDepth(
                    vce, mainDepth, irisSnapshot.noTranslucentsDepth, irisSnapshot.noHandDepth,
                    captureMode, slot, depthRx, depthRy, depthRw, depthRh)) {
                depthCaptured = true;
                srPendingGuidedDepthCapture = true;
                srPendingCaptureMode = captureMode;
                srPendingDepthW = depthRw;
                srPendingDepthH = depthRh;
                if (captureMode == 1) {
                    handMaskCaptured = true;
                }
            } else {
                frameEligible = false;
            }
        } else if (VulkanFrameWarpEngine.INSTANCE.recordCaptureDepthAndMask(
                vce, mainDepth, irisSnapshot.noTranslucentsDepth, irisSnapshot.noHandDepth,
                captureMode, slot, depthRx, depthRy, depthRw, depthRh)) {
            depthCaptured = true;
            if (captureMode == 1) {
                handMaskCaptured = true;
            }
        } else {
            frameEligible = false;
        }
    }

    /**
     * 在 {@code GameRenderer#render3dHud} 入口调用：
     * 原版且无后处理链时，将第一人称手部/手持物品/屏幕特效/3D 准星重定向到独立的透明 {@code HudRT}，
     * 使 {@code mainRenderTarget} 保留 100% 完整无遮挡的世界颜色与深度，彻底消除原版手部背后的遮挡空洞与双倍手部残影。
     * Iris 光影激活时手部已在 {@code LevelRenderer#render} 内随光影着色并由 {@code depthtex1/2} 标记，此处不介入。
     */
    public void onBeforeRender3dHud(RenderTarget mainTarget, boolean hasPostEffects) {
        handLayerRedirectActive = false;
        handLayeredThisFrame = false;
        if (!frameEligible || !depthCaptured || irisActiveThisFrame || hasPostEffects || mainTarget == null) {
            return;
        }
        if (mainTarget.width != frameWidth || mainTarget.height != frameHeight) {
            return;
        }
        TextureTarget hud = VulkanFrameWarpEngine.INSTANCE.getOrCreateHudTarget(frameDstWidth, frameDstHeight);
        if (hud != null && hud.getColorTexture() != null && hud.getDepthTexture() != null
                && !hud.getColorTexture().isClosed() && !hud.getDepthTexture().isClosed()) {
            CommandEncoder enc = RenderSystem.getDevice().createCommandEncoder();
            enc.clearColorAndDepthTextures(hud.getColorTexture(), TRANSPARENT_CLEAR, hud.getDepthTexture(), 0.0);
            handLayerRedirectActive = true;
            handLayeredThisFrame = true;
        }
    }

    /**
     * 供 {@code GameRendererWarpMixin} 在 {@code render3dHud} / {@code renderItemInHand} 中重定向 {@code mainRenderTarget}。
     */
    public RenderTarget maybeRedirect3dHudTarget(RenderTarget vanillaMainTarget) {
        if (!handLayerRedirectActive) {
            return vanillaMainTarget;
        }
        TextureTarget hud = VulkanFrameWarpEngine.INSTANCE.getHudTarget();
        if (hud == null) {
            handLayerRedirectActive = false;
            handLayeredThisFrame = false;
            return vanillaMainTarget;
        }
        return hud;
    }

    /**
     * 在 {@code GameRenderer#render3dHud} 结束时调用：
     * 若本帧已完成原版独立手部分层，则无需采集手部掩码（世界图本身不含手部）；
     * 若因存在原版后处理链未能分层，则回退为深度掩码模式（{@code mode=2}）。
     */
    public void onAfterRender3dHud(RenderTarget mainTarget, GpuTexture handDepthTexture, boolean hasPostEffects) {
        handLayerRedirectActive = false;
        if (handLayeredThisFrame) {
            return;
        }
        if (!frameEligible || !depthCaptured || irisActiveThisFrame || handDepthTexture == null || handDepthTexture.isClosed()) {
            return;
        }
        VulkanCommandEncoder vce = currentVulkanEncoder();
        if (vce == null) {
            return;
        }
        int slot = asyncRenderFrameActive ? activeWriteSlot : -1;
        if (VulkanFrameWarpEngine.INSTANCE.recordCaptureDepthAndMask(vce, handDepthTexture, null, null, 2, slot)) {
            handMaskCaptured = true;
        }
    }

    /**
     * 在世界与后处理全部绘制完成、{@code guiRenderer.render()} 开始前调用：
     * 快照世界颜色并准备独立透明 {@code HudRT} 接管 2D HUD 绘制（若已分层渲染手部，则仅清深度保留手部颜色，使 2D HUD 叠加在手部之上）。
     */
    public void onAfterWorldPostEffects(RenderTarget mainTarget) {
        hudRedirectActive = false;
        hudDrawnThisFrame = false;
        if (!frameEligible || !depthCaptured || mainTarget == null) {
            restoreHandLayerToTargetIfNeeded(mainTarget);
            return;
        }
        if (mainTarget.width != frameWidth || mainTarget.height != frameHeight) {
            restoreHandLayerToTargetIfNeeded(mainTarget);
            frameEligible = false;
            FrameWarpState.INSTANCE.recordBypass("resize");
            return;
        }
        VulkanCommandEncoder vce = currentVulkanEncoder();
        if (vce == null) {
            restoreHandLayerToTargetIfNeeded(mainTarget);
            frameEligible = false;
            return;
        }
        GpuTexture mainColor = mainTarget.getColorTexture();
        if (mainColor == null || mainColor.isClosed()) {
            restoreHandLayerToTargetIfNeeded(mainTarget);
            frameEligible = false;
            FrameWarpState.INSTANCE.recordBypass("no-color");
            return;
        }
        int slot = asyncRenderFrameActive ? activeWriteSlot : -1;
        if (!VulkanFrameWarpEngine.INSTANCE.recordCaptureWorldColor(vce, mainColor, slot)) {
            restoreHandLayerToTargetIfNeeded(mainTarget);
            frameEligible = false;
            return;
        }
        if (srPendingGuidedDepthCapture) {
            boolean preserveExistingHand = (srPendingCaptureMode == 0 && handMaskCaptured);
            boolean upsampleOk = VulkanFrameWarpEngine.INSTANCE.recordUpsampleSrDepthAndMask(
                    vce, slot, srPendingCaptureMode, srPendingDepthW, srPendingDepthH, preserveExistingHand);
            srPendingGuidedDepthCapture = false;
            if (!upsampleOk) {
                restoreHandLayerToTargetIfNeeded(mainTarget);
                frameEligible = false;
                return;
            }
        }
        colorCaptured = true;

        TextureTarget hud = VulkanFrameWarpEngine.INSTANCE.getOrCreateHudTarget(frameDstWidth, frameDstHeight);
        if (hud != null && hud.getColorTexture() != null && hud.getDepthTexture() != null) {
            CommandEncoder enc = RenderSystem.getDevice().createCommandEncoder();
            if (handLayeredThisFrame) {
                // 手部/3D HUD 已在透明 HudRT 中，仅清空深度缓冲让 2D HUD 无遮挡叠加在手部前景之上
                enc.clearDepthTexture(hud.getDepthTexture(), 0.0);
                hudDrawnThisFrame = true;
            } else {
                enc.clearColorAndDepthTextures(hud.getColorTexture(), TRANSPARENT_CLEAR, hud.getDepthTexture(), 0.0);
            }
            hudRedirectActive = true;
        } else if (handLayeredThisFrame) {
            restoreHandLayerToTargetIfNeeded(mainTarget);
        }
    }

    /**
     * 当本帧已启用超视场且中途退回原版绘制/上屏路径（例如 {@code gui-blur}）时，
     * 将 {@code mainRenderTarget} 恢复为名义显示尺寸并用已快照的世界颜色中心裁切回填，
     * 确保后续原版手部叠合、模糊 GUI 与 {@code VulkanGpuSurface#blitFromTexture} 保持严格 1:1 居中对齐。
     */
    private void restoreOverscanMainTargetForVanillaFallback(RenderTarget mainTarget) {
        if (mainTarget == null || !colorCaptured || !hasFrameOverscan()
                || frameDstWidth <= 0 || frameDstHeight <= 0
                || (mainTarget.width == frameDstWidth && mainTarget.height == frameDstHeight)) {
            return;
        }
        VulkanCommandEncoder vce = currentVulkanEncoder();
        if (vce == null) {
            return;
        }
        try {
            int slot = asyncRenderFrameActive ? activeWriteSlot : -1;
            mainTarget.resize(frameDstWidth, frameDstHeight);
            GpuTexture resizedColor = mainTarget.getColorTexture();
            if (resizedColor != null && !resizedColor.isClosed()) {
                VulkanFrameWarpEngine.INSTANCE.recordCropSlotColorToTexture(
                        vce, slot, frameMarginX, frameMarginY, frameDstWidth, frameDstHeight, resizedColor);
            }
            frameWidth = frameDstWidth;
            frameHeight = frameDstHeight;
            frameMarginX = 0;
            frameMarginY = 0;
            frameOverscanXPercent = 0;
            frameOverscanYPercent = 0;
            overscan.clear();
        } catch (Throwable ignored) {
        }
    }

    private void restoreHandLayerToTargetIfNeeded(RenderTarget mainTarget) {
        if (!handLayeredThisFrame) {
            return;
        }
        handLayeredThisFrame = false;
        handLayerRedirectActive = false;
        if (mainTarget == null || mainTarget.getColorTextureView() == null || mainTarget.getColorTextureView().isClosed()) {
            return;
        }
        TextureTarget hud = VulkanFrameWarpEngine.INSTANCE.getHudTarget();
        if (hud != null && hud.getColorTextureView() != null && !hud.getColorTextureView().isClosed()) {
            try {
                //? if gte_26_4 {
                hud.blitAndBlendToTexture(mainTarget.getColorTextureView());
                //?} else {
                /*hud.blitAndBlendToTexture(mainTarget.getColorTextureView(), null);*/
                //?}
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 供 {@code GuiRendererWarpMixin} 重定向 {@code GameRenderer#mainRenderTarget()}。
     */
    public RenderTarget maybeRedirectGuiTarget(RenderTarget vanillaMainTarget, boolean hasBlurDraws) {
        if (!hudRedirectActive) {
            return vanillaMainTarget;
        }
        if (hasBlurDraws) {
            // 出现菜单背景模糊等需要读取底层世界的 GUI 时：
            // 若当前处于超视场，先将主缓冲缩回名义分辨率并从世界快照中心裁切还原，避免原版菜单/手部/blitFromTexture 错位
            restoreOverscanMainTargetForVanillaFallback(vanillaMainTarget);
            restoreHandLayerToTargetIfNeeded(vanillaMainTarget);
            hudRedirectActive = false;
            hudDrawnThisFrame = false;
            frameEligible = false;
            if (asyncRenderFrameActive) {
                pendingAsyncDeactivateAfterSubmit = true;
            }
            FrameWarpState.INSTANCE.recordBypass("gui-blur");
            return vanillaMainTarget;
        }
        TextureTarget hud = VulkanFrameWarpEngine.INSTANCE.getHudTarget();
        if (hud == null) {
            restoreHandLayerToTargetIfNeeded(vanillaMainTarget);
            hudRedirectActive = false;
            return vanillaMainTarget;
        }
        hudDrawnThisFrame = true;
        return hud;
    }

    public void onAfterGuiRender() {
        hudRedirectActive = false;
        if (asyncRenderFrameActive && frameEligible && hudDrawnThisFrame && activeWriteSlot >= 0) {
            TextureTarget hud = VulkanFrameWarpEngine.INSTANCE.getHudTarget();
            VulkanCommandEncoder vce = currentVulkanEncoder();
            if (hud != null && hud.getColorTexture() != null && !hud.getColorTexture().isClosed() && vce != null) {
                if (!VulkanFrameWarpEngine.INSTANCE.recordCaptureHudColor(vce, hud.getColorTexture(), activeWriteSlot)) {
                    hudDrawnThisFrame = false;
                }
            } else {
                hudDrawnThisFrame = false;
            }
        }
    }

    /**
     * 在 {@code Minecraft#renderFrame} 调用 {@code CommandEncoder#submit()} 之前触发（解耦异步路径）：
     * 将本帧世界+HUD 信箱槽位绑定即将发出的 {@code currentSubmitIndex} 并提交元数据，不阻塞等显卡。
     */
    public void onBeforeCommandSubmit(Minecraft mc) {
        asyncCommittedThisFrame = false;
        if (!asyncRenderFrameActive) {
            return;
        }
        VulkanCommandEncoder vce = currentVulkanEncoder();
        VulkanSplitSubmitAccess split = (vce instanceof VulkanSplitSubmitAccess s) ? s : null;
        if (frameEligible && depthCaptured && colorCaptured && curCamPosValid
                && activeWriteSlot >= 0 && split != null && mc != null) {
            Matrix4fc slotOldProj = canUseLiveProjThisFrame ? oldBaseProj : capturedProj;
            Matrix4fc slotNominalProj;
            if (canUseLiveProjThisFrame) {
                slotNominalProj = oldNominalBaseProj;
            } else if (hasFrameOverscan()) {
                slotNominalProj = overscan.unscaleProjection(capturedProj, nominalProjScratch);
            } else {
                slotNominalProj = capturedProj;
            }
            Matrix4fc slotViewRot = canUseLiveProjThisFrame
                    ? oldFoldedViewRot
                    : (actualLevelViewRotCaptured ? actualLevelViewRot : oldViewRot);
            double slotCamX = canUseLiveProjThisFrame ? oldFoldedCamPos[0] : curCamPosX;
            double slotCamY = canUseLiveProjThisFrame ? oldFoldedCamPos[1] : curCamPosY;
            double slotCamZ = canUseLiveProjThisFrame ? oldFoldedCamPos[2] : curCamPosZ;
            boolean matOk = FrameWarpMath.computeWarpMatrices(
                    slotOldProj, slotViewRot, slotViewRot,
                    oldVP, invOldVP, newVP, invNewVP);
            if (matOk && hasFrameOverscan()) {
                nominalVPScratch.set(slotNominalProj).mul(slotViewRot);
                invNominalVPScratch.set(nominalVPScratch).invert();
                matOk = Float.isFinite(invNominalVPScratch.m00()) && Float.isFinite(invNominalVPScratch.m33());
            } else if (matOk) {
                nominalVPScratch.set(oldVP);
                invNominalVPScratch.set(invOldVP);
            }
            if (matOk) {
                long submitIdx = split.reflex$getCurrentSubmitIndex();
                long reflexFrameId = asyncNativeFrameActive ? ReflexClient.getScheduler().getCurrentFrameId() : 0L;
                FrameMailbox.FrameSlot committed = mailbox.commitWriteSlot(
                        reflexFrameId,
                        submitIdx,
                        extractTimestampNs,
                        frameViewOriginNs,
                        frameWorldOriginNs,
                        livePoseSampler.getContinuityEpoch(),
                        frameWidth,
                        frameHeight,
                        frameDstWidth,
                        frameDstHeight,
                        frameMarginX,
                        frameMarginY,
                        frameOverscanXPercent,
                        frameOverscanYPercent,
                        frameExactCenterCrop,
                        mode6DoF,
                        hudDrawnThisFrame,
                        handMaskCaptured,
                        handLayeredThisFrame,
                        irisActiveThisFrame,
                        canUseLiveProjThisFrame,
                        slotCamX, slotCamY, slotCamZ,
                        oldYRot, oldXRot,
                        slotNominalProj,
                        slotViewRot,
                        oldVP,
                        invOldVP,
                        nominalVPScratch,
                        invNominalVPScratch,
                        mc.level);
                if (committed != null) {
                    asyncCommittedThisFrame = true;
                }
            }
        }
        if (!asyncCommittedThisFrame) {
            mailbox.abortWriteSlot();
        }
        endFrameCleanup();
    }

    /**
     * 在 {@code Minecraft#renderFrame} 调用 {@code CommandEncoder#submit()} 之后触发：
     * <ul>
     *   <li>统一清零所有每帧状态与超视场规划，杜绝残留到非 Warp 帧或跨界面重绘；</li>
     *   <li>解耦异步路径下唤醒独立异步接收器线程，并替被跳过的原版 {@code present()} 闭合 {@link ReflexScheduler#endFrameForAsyncWarp}。</li>
     * </ul>
     */
    public void onAfterCommandSubmit(Minecraft mc) {
        boolean screenshotSubmitted = screenshotCapturePendingSubmit;
        long screenshotSubIdx = screenshotPendingSubmitIndex;
        screenshotCapturePendingSubmit = false;
        screenshotPendingSubmitIndex = 0L;
        if (!asyncRenderFrameActive) {
            endFrameCleanup();
            return;
        }
        boolean committed = asyncCommittedThisFrame;
        boolean needDeactivate = pendingAsyncDeactivateAfterSubmit;
        boolean nativeThisFrame = asyncNativeFrameActive;
        asyncCommittedThisFrame = false;
        pendingAsyncDeactivateAfterSubmit = false;
        asyncRenderFrameActive = false;
        asyncNativeFrameActive = false;
        endFrameCleanup();

        long now = System.nanoTime();
        // 解耦路径下主线程未调用 windowSurface.present()，在此精确闭合 ReflexScheduler 的帧统计；
        // 若为 1:1 原厂 Reflex/Anti-Lag 帧且已提交进信箱，PRESENT_START/END 留给接收器线程围绕真实 vkQueuePresentKHR 补齐。
        ReflexClient.getScheduler().endFrameForAsyncWarp(now, committed && nativeThisFrame);

        if (needDeactivate) {
            deactivateAsyncReceiver(false);
            return;
        }
        if (committed || screenshotSubmitted) {
            if (screenshotSubmitted && screenshotSubIdx > 0L) {
                AsyncWarpReceiver.INSTANCE.setMinSubmitIndexBeforeNextWrite(screenshotSubIdx);
            }
            // 世界渲染帧提交完毕后刷新实时运动段（lastLivePosePublishNs 锚定 pose.viewOriginNs，不会阻断下一拍鼠标轮询）。
            try {
                sampleAndPublishLivePose(mc, false);
            } catch (Throwable ignored) {
            }
            VulkanSwapchainAccess vkSurf = unwrapVulkanSurface(mc);
            VulkanCommandEncoder vce = currentVulkanEncoder();
            long sem = (vce instanceof VulkanSplitSubmitAccess s) ? s.reflex$getSubmitSemaphore() : 0L;
            if (vkSurf != null && sem != 0L
                    && !vkSurf.reflex$isOutOfDateOrSuboptimal()
                    && isGameplayEligibleForAsync(mc)) {
                if (!AsyncWarpReceiver.INSTANCE.isEnabled()) {
                    AsyncWarpReceiver.INSTANCE.resume(vkSurf, sem);
                } else {
                    AsyncWarpReceiver.INSTANCE.notifyWorkAvailable();
                }
            } else if (decoupledAsyncActive || AsyncWarpReceiver.INSTANCE.isEnabledOrInCycle()) {
                deactivateAsyncReceiver(vkSurf == null || vkSurf.reflex$isOutOfDateOrSuboptimal());
            }
        }
    }

    /**
     * 同步回退路径（仅在 DXGI Surface 等无法由异步接收器接管 Vulkan Swapchain 时运行）：
     * 在 {@code blitFromTexture} 前执行两阶段等待 + 帧尾重投影。
     */
    public GpuTextureView onBeforeBlitToSurface(Minecraft mc, CommandEncoder encoder, GpuTextureView originalView) {
        if (asyncRenderFrameActive) {
            return originalView;
        }
        if (!frameEligible || !depthCaptured || !colorCaptured || mc == null) {
            return fallbackRestoreHudIfNeeded(originalView);
        }
        VulkanCommandEncoder vce = unwrapVulkanEncoder(encoder);
        if (vce == null) {
            return fallbackRestoreHudIfNeeded(originalView);
        }

        long gpuWaitNs = 0L;
        if (vce instanceof VulkanSplitSubmitAccess splitAccess) {
            long waitRet = splitAccess.reflex$flushWorldBatchAndWait(WORLD_BATCH_WAIT_TIMEOUT_NS);
            if (waitRet >= 0L) {
                gpuWaitNs = waitRet;
            } else if (waitRet != Long.MIN_VALUE) {
                gpuWaitNs = -(waitRet + 1L);
                long now = System.nanoTime();
                if (now - lastWaitTimeoutWarnNs >= 5_000_000_000L) {
                    lastWaitTimeoutWarnNs = now;
                    ReflexClient.LOGGER.warn(
                            "[Reflex FrameWarp] 等待世界渲染批完成超时 ({}ms)，本帧已直接继续提交重投影",
                            String.format(java.util.Locale.ROOT, "%.1f", gpuWaitNs / 1_000_000.0));
                }
            }
            if (gpuWaitNs > 0L) {
                ReflexClient.getScheduler().recordWarpGpuWait(gpuWaitNs);
            }
        }

        long warpStartNs = System.nanoTime();
        double elapsedMs = Math.max(0.0, (warpStartNs - extractTimestampNs) / 1_000_000.0);

        double rawDx = 0.0;
        double rawDy = 0.0;
        try {
            long winHandle = mc.getWindow().handle();
            peekPendingSdlMouseMotion(winHandle, sdlPeepScratch);
            rawDx = sdlPeepScratch[0];
            rawDy = sdlPeepScratch[1];
        } catch (Throwable ignored) {
        }

        double sens = mc.options.sensitivity().get();
        boolean scoping = mc.player != null && mc.player.isScoping();
        boolean invertX = mc.options.invertMouseX().get();
        boolean invertY = mc.options.invertMouseY().get();

        float dYawDeg = FrameWarpMath.computeAngleDeltaDeg(rawDx, sens, scoping, invertX);
        float dPitchDeg = FrameWarpMath.computeAngleDeltaDeg(rawDy, sens, scoping, invertY);

        float newYRot = oldYRot + dYawDeg;
        float newXRot = FrameWarpMath.clampPitch(oldXRot + dPitchDeg);
        float appliedPitchDelta = newXRot - oldXRot;

        float dPosBlocks = 0.0f;
        deltaPosOldMinusNew.set(0.0f, 0.0f, 0.0f);
        long curEpoch = livePoseSampler.getContinuityEpoch();
        if (mode6DoF && translationAllowed) {
            dPosBlocks = FrameWarpMath.computeInterpolatedCameraDeltaOldMinusNew(
                    prevEntityX, prevEntityY, prevEntityZ,
                    curEntityX, curEntityY, curEntityZ,
                    eyeHeightOld, eyeHeightCur,
                    partialTickAtExtract,
                    elapsedMs,
                    msPerTick,
                    curContinuityEpoch,
                    curEpoch,
                    deltaPosOldMinusNew);
        }

        boolean negligibleDelta = FrameWarpMath.isNegligibleDelta(dYawDeg, appliedPitchDelta, dPosBlocks);
        boolean isIdentity = frameExactCenterCrop && negligibleDelta;
        if (negligibleDelta) {
            newViewRot.set(oldViewRot);
        } else {
            FrameWarpMath.buildViewRotationMatrix(newYRot, newXRot, newViewRot);
        }

        Matrix4fc targetProj = hasFrameOverscan()
                ? overscan.unscaleProjection(capturedProj, nominalProjScratch)
                : capturedProj;
        oldVP.set(capturedProj).mul(oldViewRot);
        newVP.set(targetProj).mul(newViewRot);
        invOldVP.set(oldVP).invert();
        invNewVP.set(newVP).invert();
        boolean matOk = Float.isFinite(invOldVP.m00()) && Float.isFinite(invNewVP.m00())
                && Float.isFinite(invOldVP.m33()) && Float.isFinite(invNewVP.m33());
        if (!matOk) {
            isIdentity = true;
            oldVP.identity();
            invOldVP.identity();
            newVP.identity();
            invNewVP.identity();
            deltaPosOldMinusNew.zero();
        }

        boolean useHistory = false;
        histDeltaPosOldMinusNew.zero();
        if (!isIdentity && matOk && historyValid
                && histWidth == frameWidth && histHeight == frameHeight
                && histDstWidth == frameDstWidth && histDstHeight == frameDstHeight
                && histIrisActive == irisActiveThisFrame
                && curCamPosValid
                && histContinuityEpoch == curContinuityEpoch
                && curContinuityEpoch == curEpoch
                && (warpStartNs - histExtractTimestampNs) <= HISTORY_MAX_AGE_NS
                && histLevelRef != null && histLevelRef.get() == mc.level) {
            useHistory = FrameWarpMath.computeContinuousHistoryDeltaOldMinusNew(
                    histCamPosX, histCamPosY, histCamPosZ,
                    curCamPosX, curCamPosY, curCamPosZ,
                    deltaPosOldMinusNew,
                    histContinuityEpoch,
                    curEpoch,
                    histDeltaPosOldMinusNew);
        }

        TextureTarget hud = hudDrawnThisFrame ? VulkanFrameWarpEngine.INSTANCE.getHudTarget() : null;
        GpuTextureView hudView = (hud != null) ? hud.getColorTextureView() : null;
        boolean hasHud = (hudView != null && !hudView.isClosed());

        boolean effective6DoF = mode6DoF && !isIdentity && (dPosBlocks >= FrameWarpMath.IDENTITY_POS_EPS_BLOCKS);

        GpuTextureView warpedView = VulkanFrameWarpEngine.INSTANCE.recordWarpAndComposite(
                vce,
                hudView,
                effective6DoF,
                hasHud,
                isIdentity,
                handMaskCaptured,
                useHistory,
                histHandMaskCaptured,
                frameMarginX,
                frameMarginY,
                invOldVP,
                newVP,
                invNewVP,
                oldVP,
                invHistVP,
                histVP,
                deltaPosOldMinusNew,
                histDeltaPosOldMinusNew);

        if (warpedView == null) {
            invalidateHistory();
            return fallbackRestoreHudIfNeeded(originalView);
        }

        if (matOk && curCamPosValid) {
            histVP.set(oldVP);
            invHistVP.set(invOldVP);
            histCamPosX = curCamPosX;
            histCamPosY = curCamPosY;
            histCamPosZ = curCamPosZ;
            histHandMaskCaptured = handMaskCaptured;
            histIrisActive = irisActiveThisFrame;
            histWidth = frameWidth;
            histHeight = frameHeight;
            histDstWidth = frameDstWidth;
            histDstHeight = frameDstHeight;
            histExtractTimestampNs = extractTimestampNs;
            histContinuityEpoch = curContinuityEpoch;
            histLevelRef = new WeakReference<>(mc.level);
            historyValid = true;
            VulkanFrameWarpEngine.INSTANCE.advanceSnapshotSlot();
        } else {
            invalidateHistory();
        }

        double recordMs = (System.nanoTime() - warpStartNs) / 1_000_000.0;
        boolean moveAdvanced = mode6DoF && translationAllowed && matOk && curContinuityEpoch == curEpoch;
        long moveAdvanceNs = moveAdvanced
                ? FrameWarpMath.computeEffectiveMoveAdvanceNs(partialTickAtExtract, elapsedMs, msPerTick)
                : 0L;
        ReflexClient.getScheduler().recordSyncWarpProvenance(warpStartNs, moveAdvanceNs, moveAdvanced);
        FrameWarpState.INSTANCE.recordWarpedFrame(
                mode6DoF,
                irisActiveThisFrame,
                hasHud,
                useHistory,
                handLayeredThisFrame,
                frameOverscanXPercent,
                frameOverscanYPercent,
                dYawDeg,
                appliedPitchDelta,
                dPosBlocks,
                gpuWaitNs / 1_000_000.0,
                recordMs,
                elapsedMs);

        endFrameCleanup();
        return warpedView;
    }

    /** 释放堆外 SDL 窥视缓冲并清空历史缓存（设备销毁时调用）。 */
    public void releaseResources() {
        deactivateAsyncReceiver(true);
        invalidateHistory();
        endFrameCleanup();
        if (sdlPeepBuffer != null) {
            try {
                sdlPeepBuffer.free();
            } catch (Throwable ignored) {
            }
            sdlPeepBuffer = null;
        }
    }

    private GpuTextureView fallbackRestoreHudIfNeeded(GpuTextureView originalView) {
        GpuTextureView targetView = originalView;
        // 超视场帧中途退回同步上屏：先将超视场画面中心裁切到名义显示分辨率，避免 VulkanGpuSurface#blitFromTexture 截取左上角偏位
        if (originalView != null && !originalView.isClosed()
                && hasFrameOverscan() && frameDstWidth > 0 && frameDstHeight > 0
                && (originalView.getWidth(0) > frameDstWidth || originalView.getHeight(0) > frameDstHeight)) {
            VulkanCommandEncoder vce = currentVulkanEncoder();
            if (vce != null) {
                GpuTextureView cropped = null;
                if (colorCaptured) {
                    cropped = VulkanFrameWarpEngine.INSTANCE.recordFallbackCenterCropView(
                            vce, frameMarginX, frameMarginY, frameDstWidth, frameDstHeight);
                }
                if (cropped == null) {
                    TextureTarget ssCrop = VulkanFrameWarpEngine.INSTANCE.prepareScreenshotTargetFromOverscanCrop(
                            vce, originalView.texture(), frameMarginX, frameMarginY, frameDstWidth, frameDstHeight);
                    if (ssCrop != null && ssCrop.getColorTextureView() != null && !ssCrop.getColorTextureView().isClosed()) {
                        cropped = ssCrop.getColorTextureView();
                    }
                }
                if (cropped != null) {
                    targetView = cropped;
                }
            }
        }
        if (hudDrawnThisFrame && targetView != null && !targetView.isClosed()) {
            TextureTarget hud = VulkanFrameWarpEngine.INSTANCE.getHudTarget();
            if (hud != null) {
                try {
                    //? if gte_26_4 {
                    hud.blitAndBlendToTexture(targetView);
                    //?} else {
                    /*hud.blitAndBlendToTexture(targetView, null);*/
                    //?}
                } catch (Throwable ignored) {
                }
            }
        }
        endFrameCleanup();
        return targetView;
    }

    private void peekPendingSdlMouseMotion(long targetWindowHandle, double[] outDxDy) {
        double sumX = 0.0;
        double sumY = 0.0;
        SDLEvents.SDL_PumpEvents();
        SDL_Event.Buffer buf = this.sdlPeepBuffer;
        if (buf == null) {
            buf = SDL_Event.malloc(SDL_PEEP_CAPACITY);
            this.sdlPeepBuffer = buf;
        }
        buf.clear();
        int count = SDLEvents.SDL_PeepEvents(
                buf,
                SDLEvents.SDL_PEEKEVENT,
                SDLEvents.SDL_EVENT_MOUSE_MOTION,
                SDLEvents.SDL_EVENT_MOUSE_MOTION);
        for (int i = 0; i < count; i++) {
            SDL_Event ev = buf.get(i);
            long evWin = SDLEvents.SDL_GetWindowFromEvent(ev);
            if (targetWindowHandle == 0L || evWin == 0L || evWin == targetWindowHandle) {
                SDL_MouseMotionEvent motion = ev.motion();
                sumX += motion.xrel();
                sumY += motion.yrel();
            }
        }
        outDxDy[0] = sumX;
        outDxDy[1] = sumY;
    }
}
//?}