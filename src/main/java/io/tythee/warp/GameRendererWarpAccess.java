package io.tythee.warp;

//? if gte_26_4 {
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.state.level.CameraRenderState;

/**
 * 由 {@link io.tythee.mixin.GameRendererWarpMixin} 实现，直接调用原版 {@code GameRenderer#bobHurt}
 * 与 {@code GameRenderer#bobView}（自动包含所有注入到原版方法的相机 Mod），不在 Mod 中复刻任何原版公式。
 */
public interface GameRendererWarpAccess {
    void reflex$applyCameraPoseEffects(CameraRenderState cameraState, PoseStack poseStack, boolean applyBobView);
}
//?}