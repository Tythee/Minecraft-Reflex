package io.tythee.mixin;

//? if gte_1_15 && !gte_26_1 {
/*import com.mojang.blaze3d.systems.RenderSystem;
import io.tythee.ReflexClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// MC 1.15~1.21.11 帧尾限帧退让钩子：
// 直接在 RenderSystem#limitDisplayFPS(int) 入口使用可链式组合的 @Inject(HEAD, cancellable = true)，
// 避免在 Minecraft#runTick 中使用独占式 @Redirect 与 SuperResolution 等 Mod 发生启动崩溃冲突。
@Mixin(RenderSystem.class)
public abstract class RenderSystemMixin {
    @Inject(method = "limitDisplayFPS", at = @At("HEAD"), cancellable = true, remap = false)
    private static void reflex$maybeSkipVanillaFpsLimit(int framerateLimit, CallbackInfo ci) {
        if (ReflexClient.getScheduler().shouldSkipVanillaFpsLimiter()) {
            ci.cancel();
        }
    }
}
*///?}