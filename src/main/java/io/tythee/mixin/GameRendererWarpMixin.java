package io.tythee.mixin;

//? if gte_26_4 {
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import io.tythee.warp.FrameWarpController;
import io.tythee.warp.GameRendererWarpAccess;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import org.joml.Matrix4f;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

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

    @Inject(method = "extract", at = @At("HEAD"))
    private void reflex$onBeginExtract(DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo ci) {
        FrameWarpController.INSTANCE.onBeginExtract();
    }

    @Inject(method = "extractCamera", at = @At("TAIL"))
    private void reflex$onAfterExtractCamera(DeltaTracker deltaTracker, float partialTick, CallbackInfo ci) {
        FrameWarpController.INSTANCE.onAfterCameraExtract(
                this.minecraft,
                this.mainCamera,
                this.gameRenderState.levelRenderState.cameraRenderState);
    }

    @Redirect(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"
            )
    )
    private GpuBufferSlice reflex$captureFinalLevelProjection(ProjectionMatrixBuffer buffer, Matrix4f projMatrix) {
        FrameWarpController.INSTANCE.onLevelProjectionUploaded(projMatrix);
        return buffer.getBuffer(projMatrix);
    }

    @Inject(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Z)V",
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

    @Redirect(
            method = {"render3dHud", "renderItemInHand"},
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;mainRenderTarget:Lcom/mojang/blaze3d/pipeline/RenderTarget;",
                    opcode = Opcodes.GETFIELD
            )
    )
    private RenderTarget reflex$redirectVanilla3dHudTarget(GameRenderer self) {
        return FrameWarpController.INSTANCE.maybeRedirect3dHudTarget(this.mainRenderTarget);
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