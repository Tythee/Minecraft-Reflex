package io.tythee.mixin;

//? if gte_26_3 {
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import io.tythee.warp.FrameWarpController;
import io.tythee.warp.GameRendererWarpAccess;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.PostChain;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.WindowRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import org.joml.Matrix4f;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.function.Consumer;

/**
 * MC 26.4 GameRenderer 钩子：驱动 Frame Warp 姿态采样、投影捕获、世界深度/手部掩码快照及世界颜色快照。
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererWarpMixin implements GameRendererWarpAccess {
    @Shadow
    @Final
    private Minecraft minecraft;

    @Shadow
    @Final
    private GameRenderState gameRenderState;

    @Shadow
    @Final
    private Camera mainCamera;

    @Shadow
    @Final
    private RenderTarget mainRenderTarget;

    @Shadow
    @Final
    private RenderTarget hud3DTarget;

    @Shadow
    @Final
    private List<PostChain> appliedPostEffects;

    @Shadow
    public abstract void resize(int width, int height);

    @Unique
    private float reflex$savedNominalHudFov = Float.NaN;

    @Shadow
    private void bobHurt(CameraRenderState cameraState, PoseStack poseStack) {
        throw new AssertionError();
    }

    @Shadow
    private void bobView(CameraRenderState cameraState, PoseStack poseStack) {
        throw new AssertionError();
    }

    @Override
    public void reflex$applyCameraPoseEffects(CameraRenderState cameraState, PoseStack poseStack, boolean applyBobView) {
        this.bobHurt(cameraState, poseStack);
        if (applyBobView) {
            this.bobView(cameraState, poseStack);
        }
    }

    @Inject(method = "update", at = @At("HEAD"))
    private void reflex$onBeforeGameRendererUpdate(DeltaTracker deltaTracker, CallbackInfo ci) {
        FrameWarpController.INSTANCE.onBeforeGameRendererUpdate(this.minecraft, this.mainCamera);
    }

    @Inject(method = "update", at = @At("RETURN"))
    private void reflex$onAfterGameRendererUpdate(DeltaTracker deltaTracker, CallbackInfo ci) {
        FrameWarpController.INSTANCE.onAfterGameRendererUpdate();
    }

    @Inject(method = "extract", at = @At("HEAD"))
    private void reflex$onBeginExtract(DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo ci) {
        FrameWarpController.INSTANCE.onBeginExtract(renderLevel);
    }

    @Inject(method = "extractCamera", at = @At("TAIL"))
    private void reflex$onAfterExtractCamera(DeltaTracker deltaTracker, float partialTick, CallbackInfo ci) {
        FrameWarpController.INSTANCE.onAfterCameraExtract(
                this.minecraft,
                this.mainCamera,
                this.gameRenderState.levelRenderState.cameraRenderState);
    }

    @Inject(method = "render", at = @At("HEAD"))
    private void reflex$syncMainRenderTargetForOverscan(CallbackInfo ci) {
        WindowRenderState win = this.gameRenderState.windowRenderState;
        if (win == null || win.width <= 0 || win.height <= 0) {
            return;
        }
        int desiredW = FrameWarpController.INSTANCE.getDesiredMainTargetWidth(win.width);
        int desiredH = FrameWarpController.INSTANCE.getDesiredMainTargetHeight(win.height);
        if (desiredW > 0 && desiredH > 0
                && (this.mainRenderTarget.width != desiredW || this.mainRenderTarget.height != desiredH)) {
            this.resize(desiredW, desiredH);
        }
    }

    @WrapOperation(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;resize(II)V"
            )
    )
    private void reflex$wrapMainTargetResize(
            GameRenderer self, int winWidth, int winHeight, Operation<Void> original) {
        int desiredW = FrameWarpController.INSTANCE.getDesiredMainTargetWidth(winWidth);
        int desiredH = FrameWarpController.INSTANCE.getDesiredMainTargetHeight(winHeight);
        if (desiredW > 0 && desiredH > 0
                && (this.mainRenderTarget.width != desiredW || this.mainRenderTarget.height != desiredH)) {
            original.call(self, desiredW, desiredH);
        }
    }

    @WrapOperation(
            method = "takeAutoScreenshot",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/Screenshot;takeScreenshot(Lcom/mojang/blaze3d/pipeline/RenderTarget;Ljava/util/function/Consumer;)V"
            )
    )
    private void reflex$cropAutoScreenshotIfOverscan(
            RenderTarget target, Consumer<NativeImage> callback, Operation<Void> original) {
        RenderTarget effective = FrameWarpController.INSTANCE.resolveWorldAutoScreenshotTarget(target);
        original.call(effective, callback);
    }

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void reflex$beforeRenderLevel(CallbackInfo ci) {
        this.reflex$savedNominalHudFov = Float.NaN;
        CameraRenderState camState = this.gameRenderState.levelRenderState.cameraRenderState;
        if (camState == null) {
            FrameWarpController.INSTANCE.endLevelRenderHandProjection();
            return;
        }
        boolean hasPostEffects = this.appliedPostEffects != null && !this.appliedPostEffects.isEmpty();
        FrameWarpController.INSTANCE.beginLevelRenderHandProjection(hasPostEffects);
        float adjusted = FrameWarpController.INSTANCE.resolveHandHudFovForLevelRender(camState.hudFov, hasPostEffects);
        if (adjusted != camState.hudFov) {
            this.reflex$savedNominalHudFov = camState.hudFov;
            camState.hudFov = adjusted;
        }
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void reflex$afterRenderLevelReturn(CallbackInfo ci) {
        FrameWarpController.INSTANCE.endLevelRenderHandProjection();
        if (Float.isFinite(this.reflex$savedNominalHudFov)) {
            CameraRenderState camState = this.gameRenderState.levelRenderState.cameraRenderState;
            if (camState != null) {
                camState.hudFov = this.reflex$savedNominalHudFov;
            }
            this.reflex$savedNominalHudFov = Float.NaN;
        }
    }

    @WrapOperation(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"
            )
    )
    private GpuBufferSlice reflex$captureFinalLevelProjection(
            ProjectionMatrixBuffer buffer, Matrix4f projMatrix, Operation<GpuBufferSlice> original) {
        FrameWarpController.INSTANCE.onLevelProjectionUploaded(projMatrix);
        return original.call(buffer, projMatrix);
    }

    @Inject(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    //? if gte_26_4 {
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Z)V",
                    //?} else {
                    /*target = "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lorg/joml/Vector4f;ZZ)V",
                    *///?}
                    shift = At.Shift.AFTER
            )
    )
    private void reflex$afterLevelRender(CallbackInfo ci) {
        FrameWarpController.INSTANCE.onAfterLevelRender(
                this.mainRenderTarget,
                this.gameRenderState.levelRenderState.cameraRenderState);
    }

    @Inject(method = "render3dHud", at = @At("HEAD"))
    private void reflex$beforeRender3dHud(
            CameraRenderState cameraState,
            PlayerRenderState playerState,
            OptionsRenderState optionsState,
            boolean hasPostEffects,
            CallbackInfo ci) {
        FrameWarpController.INSTANCE.onBeforeRender3dHud(this.mainRenderTarget, hasPostEffects);
    }

    @WrapOperation(
            method = {"render3dHud", "renderItemInHand"},
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;mainRenderTarget:Lcom/mojang/blaze3d/pipeline/RenderTarget;",
                    opcode = Opcodes.GETFIELD
            )
    )
    private RenderTarget reflex$wrapVanilla3dHudTarget(GameRenderer self, Operation<RenderTarget> original) {
        return FrameWarpController.INSTANCE.maybeRedirect3dHudTarget(original.call(self));
    }

    @Inject(method = "render3dHud", at = @At("RETURN"))
    private void reflex$afterRender3dHud(
            CameraRenderState cameraState,
            PlayerRenderState playerState,
            OptionsRenderState optionsState,
            boolean hasPostEffects,
            CallbackInfo ci) {
        GpuTexture handDepth = hasPostEffects
                ? (this.hud3DTarget != null ? this.hud3DTarget.getDepthTexture() : null)
                : (this.mainRenderTarget != null ? this.mainRenderTarget.getDepthTexture() : null);
        FrameWarpController.INSTANCE.onAfterRender3dHud(this.mainRenderTarget, handDepth, hasPostEffects);
    }

    @Inject(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V"
            )
    )
    private void reflex$beforeGuiRender(CallbackInfo ci) {
        FrameWarpController.INSTANCE.onAfterWorldPostEffects(this.mainRenderTarget);
    }

    @Inject(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V",
                    shift = At.Shift.AFTER
            )
    )
    private void reflex$afterGuiRender(CallbackInfo ci) {
        FrameWarpController.INSTANCE.onAfterGuiRender();
    }
}
//?}