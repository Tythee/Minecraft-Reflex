package io.tythee.mixin;

//? if gte_26_3 {
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import io.tythee.warp.FrameWarpController;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

/**
 * MC 26.4 GuiRenderer 钩子（可叠加 {@code @WrapOperation}）：
 * 在 Frame Warp 生效时把 2D HUD / 准星重定向到独立透明 {@code HudRT}，
 * 避免 HUD 随世界画面一起畸变；遇到菜单背景模糊时自动退回原版主缓冲。
 */
@Mixin(GuiRenderer.class)
public abstract class GuiRendererWarpMixin {
    @Shadow
    @Final
    private List<?> draws;

    @Shadow
    private int firstDrawIndexAfterBlur;

    @WrapOperation(
            method = "draw",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;mainRenderTarget()Lcom/mojang/blaze3d/pipeline/RenderTarget;"
            )
    )
    private RenderTarget reflex$wrapGuiTarget(GameRenderer gameRenderer, Operation<RenderTarget> original) {
        RenderTarget vanilla = original.call(gameRenderer);
        boolean hasBlur = this.draws != null && this.draws.size() > this.firstDrawIndexAfterBlur;
        return FrameWarpController.INSTANCE.maybeRedirectGuiTarget(vanilla, hasBlur);
    }
}
//?}