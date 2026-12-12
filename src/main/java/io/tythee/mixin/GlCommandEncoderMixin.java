package io.tythee.mixin;

//? if gte_26_2 {
import io.tythee.ReflexClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 26.2+ OpenGL 后端对等钩子: 在 {@code GlCommandEncoder#submit()} 打完 {@code glFenceSync}
 * 之后、进入 {@code awaitSubmit(currentSubmitIndex - 2)} 背压阻塞前立即回调
 * {@link io.tythee.ReflexScheduler#onCommandSubmitted()}，避免阻塞等待污染软件调度器的 {@code estSub}。
 *
 * <p>使用 {@code targets} 字符串引用包级私有类 {@code GlCommandEncoder}。</p>
 */
//? if gte_26_3 {
@Mixin(targets = "com.mojang.renderpearl.backend.opengl.GlCommandEncoder")
//?} else {
/*@Mixin(targets = "com.mojang.blaze3d.opengl.GlCommandEncoder")
*///?}
public abstract class GlCommandEncoderMixin {
    @Inject(
            method = "submit",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/opengl/GL33C;glFenceSync(II)J",
                    shift = At.Shift.AFTER
            )
    )
    private void reflex$afterGlFenceSubmit(CallbackInfo ci) {
        ReflexClient.getScheduler().onCommandSubmitted();
    }
}
//?}