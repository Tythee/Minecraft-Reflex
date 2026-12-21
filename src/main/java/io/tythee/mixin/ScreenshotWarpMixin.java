package io.tythee.mixin;

//? if gte_26_3 {
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import io.tythee.warp.FrameWarpController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * MC 26.4 F2 截图适配：
 * Frame Warp 开启时，原版独立手部与 2D HUD 位于独立 {@code hudTarget}，叠加超视场时 {@code mainRenderTarget}
 * 还带有广角外圈；此处在 {@code Screenshot#grab(Minecraft, boolean)} 中改为抓取已裁切并叠合 HUD 的最终合成输出，
 * 做到所见即所得，同时避免独占式 {@code @Redirect} 冲突。
 */
@Mixin(Screenshot.class)
public abstract class ScreenshotWarpMixin {
    @WrapOperation(
            method = "grab(Lnet/minecraft/client/Minecraft;Z)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;mainRenderTarget()Lcom/mojang/blaze3d/pipeline/RenderTarget;"
            )
    )
    private static RenderTarget reflex$resolveF2ScreenshotTarget(
            GameRenderer gameRenderer, Operation<RenderTarget> original) {
        RenderTarget vanilla = original.call(gameRenderer);
        return FrameWarpController.INSTANCE.resolveF2ScreenshotTarget(Minecraft.getInstance(), vanilla);
    }
}
//?}