package io.tythee.mixin;

//? if gte_26_3 {
import io.tythee.warp.FrameWarpController;
import net.minecraft.client.renderer.Projection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * MC 26.3–26.4 {@link Projection} 超视场手部宽高比同步钩子：
 * 当手部未走独立 {@code HudRT} 分层（Iris 光影或原版后处理链激活）且开启水平/垂直超视场时，
 * 原版 {@code GameRenderer#render3dHud} 与 Iris {@code HandRenderer#setupGlState} 会将手部绘制到
 * 超视场尺寸的 {@code mainRenderTarget (worldW × worldH)}，但传入 {@code setupPerspective} 的仍是名义窗口宽高。
 * 在该受控窗口期内将匹配名义窗口尺寸的透视宽高同步为 {@code (worldW, worldH)}，配合 {@code hudFov} 垂直同步，
 * 使手部在任意非等比横纵超视场比例下保持严格 1:1 像素密度与零偏移。
 */
@Mixin(Projection.class)
public abstract class ProjectionWarpMixin {
    @Shadow
    private float width;

    @Shadow
    private float height;

    @Shadow
    private boolean isMatrixDirty;

    @Inject(method = "setupPerspective", at = @At("RETURN"))
    private void reflex$syncHandOverscanAspect(
            float zNear, float zFar, float fov, float width, float height, CallbackInfo ci) {
        if (FrameWarpController.INSTANCE.shouldOverrideHandProjectionSize(width, height)) {
            float worldW = FrameWarpController.INSTANCE.getOverscanWorldWidth();
            float worldH = FrameWarpController.INSTANCE.getOverscanWorldHeight();
            if (worldW > 0.0f && worldH > 0.0f && (this.width != worldW || this.height != worldH)) {
                this.width = worldW;
                this.height = worldH;
                this.isMatrixDirty = true;
            }
        }
    }
}
//?}
