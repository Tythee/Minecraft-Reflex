package io.tythee.mixin;

//? if gte_26_3 {
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.tythee.warp.CameraEyeHeightAccess;
import io.tythee.warp.FrameWarpController;
import net.minecraft.client.Camera;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * MC 26.4 Camera 超视场（Overscan）与眼高只读钩子（全量采用可叠加 {@code @WrapOperation}，与缩放/第三人称相机 Mod 兼容）：
 * 仅在世界帧渲染的 {@code GameRenderer#update -> Camera#update} 期间按像素密度恒等原则扩展世界垂直 FOV、
 * 透视宽高比与视锥剔除（{@code createCullFrustum}），彻底避免超视场外圈区块/实体被提前剔除；
 * 在异步接收器的名义位姿采样（{@code sampleAndPublishLivePose}）与非 Frame Warp 帧中完全透传原版行为。
 */
@Mixin(Camera.class)
public abstract class CameraWarpMixin implements CameraEyeHeightAccess {
    @Shadow
    private float eyeHeight;

    @Shadow
    private float eyeHeightOld;

    @Override
    public float reflex$getEyeHeight() {
        return this.eyeHeight;
    }

    @Override
    public float reflex$getEyeHeightOld() {
        return this.eyeHeightOld;
    }
    @WrapOperation(
            method = "update",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/Camera;calculateFov(F)F"
            )
    )
    private float reflex$applyOverscanFov(Camera self, float partialTick, Operation<Float> original) {
        float nominalFov = original.call(self, partialTick);
        return FrameWarpController.INSTANCE.onCameraCalculateFov(nominalFov);
    }

    @WrapOperation(
            method = "update",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/Camera;setupPerspective(FFFFF)V"
            )
    )
    private void reflex$applyOverscanPerspectiveSize(
            Camera self, float zNear, float zFar, float fov, float width, float height, Operation<Void> original) {
        float targetW = FrameWarpController.INSTANCE.getOverscanPerspectiveWidth(width);
        float targetH = FrameWarpController.INSTANCE.getOverscanPerspectiveHeight(height);
        original.call(self, zNear, zFar, fov, targetW, targetH);
    }

    @WrapOperation(
            //? if gte_26_4 {
            method = "createCullFrustum",
            //?} else {
            /*method = "createProjectionMatrixForCulling",
            *///?}
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/joml/Matrix4f;perspective(FFFFZ)Lorg/joml/Matrix4f;"
            )
    )
    private Matrix4f reflex$applyOverscanCullFrustum(
            Matrix4f matrix, float fovyRad, float aspect, float zNear, float zFar, boolean zZeroToOne,
            Operation<Matrix4f> original) {
        float effectiveFovyRad = FrameWarpController.INSTANCE.getOverscanCullFovyRad(fovyRad);
        float effectiveAspect = FrameWarpController.INSTANCE.getOverscanCullAspect(aspect);
        return original.call(matrix, effectiveFovyRad, effectiveAspect, zNear, zFar, zZeroToOne);
    }
}
//?}