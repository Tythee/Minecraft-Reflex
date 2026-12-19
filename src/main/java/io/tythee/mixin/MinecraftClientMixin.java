package io.tythee.mixin;

import io.tythee.ReflexClient;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public abstract class MinecraftClientMixin {
    //? if !gte_1_21_2 {
    /*@Shadow
    private int getFramerateLimit() {
        throw new AssertionError();
    }
    *///?}
    //? if !gte_1_15 {
    /*@Shadow
    public com.mojang.blaze3d.platform.Window window;
    *///?}

    @Unique
    private double reflex$cachedRefreshHz = 0.0;
    @Unique
    private long reflex$lastRefreshQueryNs = 0L;

    @Unique
    private void reflex$syncFrameEnvironment() {
        int vanillaLimit = 0;
        boolean iconified = false;
        long now = System.nanoTime();
        boolean queryHz = (now - reflex$lastRefreshQueryNs) >= 1_000_000_000L || reflex$cachedRefreshHz <= 0.0;
        try {
            //? if gte_1_21_2 {
            Minecraft mc = (Minecraft) (Object) this;
            if (mc.getFramerateLimitTracker() != null) {
                vanillaLimit = mc.getFramerateLimitTracker().getFramerateLimit();
            }
            com.mojang.blaze3d.platform.Window win = mc.getWindow();
            if (win != null) {
                iconified = win.isIconified();
                if (queryHz) {
                    reflex$lastRefreshQueryNs = now;
                    //? if gte_26_3 {
                    com.mojang.blaze3d.platform.VideoMode vm = win.getActiveVideoMode();
                    if (vm != null && vm.getRefreshRate() > 1.0f) {
                        reflex$cachedRefreshHz = vm.getRefreshRate();
                    }
                    //?} else {
                    /*int hz = win.getRefreshRate();
                    if (hz > 1) {
                        reflex$cachedRefreshHz = hz;
                    }
                    *///?}
                }
            }
            //?} elif gte_1_15 {
            /*vanillaLimit = this.getFramerateLimit();
            Minecraft mc = (Minecraft) (Object) this;
            com.mojang.blaze3d.platform.Window win = mc.getWindow();
            if (win != null) {
                iconified = (win.getWidth() <= 0 || win.getHeight() <= 0);
                if (queryHz) {
                    reflex$lastRefreshQueryNs = now;
                    int hz = win.getRefreshRate();
                    if (hz > 1) {
                        reflex$cachedRefreshHz = hz;
                    }
                }
            }
            *///?} else {
            /*vanillaLimit = this.getFramerateLimit();
            com.mojang.blaze3d.platform.Window win = this.window;
            if (win != null) {
                iconified = (win.getWidth() <= 0 || win.getHeight() <= 0);
                if (queryHz) {
                    reflex$lastRefreshQueryNs = now;
                    com.mojang.blaze3d.platform.Monitor monitor = win.findBestMonitor();
                    if (monitor != null && monitor.getCurrentMode() != null) {
                        int hz = monitor.getCurrentMode().getRefreshRate();
                        if (hz > 1) {
                            reflex$cachedRefreshHz = hz;
                        }
                    }
                }
            }
            *///?}
        } catch (Throwable ignored) {
        }
        ReflexClient.getScheduler().updateFrameEnvironment(vanillaLimit, reflex$cachedRefreshHz, iconified);
    }
    // Mojang renamed this method from runTick(Z)V (pre-26.1) to renderFrame(Z)V (26.1+)
    @Unique
    private static final String RENDER_FRAME = /*$ render_frame_method*/ "renderFrame(Z)V";

    // Call site immediately before input events are polled
    // Pre-26: runTick(Z)V; 26.0+: RenderSystem#pollEvents()V
    @Unique
    private static final String FRAME_START_TARGET = /*$ frame_start_target*/ "Lcom/mojang/blaze3d/systems/RenderSystem;pollEvents(Lcom/mojang/blaze3d/platform/SDLEventHandler;)V";

    // The frame-present call site keeps getting renamed by Mojang release to release:
    // Window#updateDisplay (<26), RenderSystem#flipFrame (26.1.x), GpuSurface#present (26.2+).
    @Unique
    private static final String FLIP_FRAME_TARGET = /*$ flip_frame_target*/ "Lcom/mojang/renderpearl/api/device/GpuSurface;present()V";

    @Unique
    private static final String GAME_RENDERER_RENDER = /*$ game_renderer_render_target*/ "Lnet/minecraft/client/renderer/GameRenderer;render()V";

    //? if gte_26_2 {
    @Unique
    private static final String COMMAND_SUBMIT_TARGET = /*$ command_submit_target*/ "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V";
    //?}

    @Inject(
            method = "run",
            at = @At(value = "INVOKE", target = FRAME_START_TARGET)
    )
    private void onFrameStart(CallbackInfo ci) {
        reflex$syncFrameEnvironment();
        long sleepNs = ReflexClient.getScheduler().sleep();
        //? if lt_26 {
        /*org.lwjgl.glfw.GLFW.glfwPollEvents();*///?}
        long sleepReturnTime = System.nanoTime();
        ReflexClient.getScheduler().startFrame(sleepReturnTime, sleepNs);
    }

    // INPUT_SAMPLE: 26+ 的 FRAME_START_TARGET 就是 pollEvents, AFTER 即输入轮询完成时刻。
    // pre-26 的 FRAME_START_TARGET 是 runTick 调用点, AFTER 会落到整帧末尾, 故排除 ——
    // 那边 onFrameStart 已自行 glfwPollEvents() 后取 sleepReturnTime 充当采样点。
    //? if !lt_26 {
    @Inject(
            method = "run",
            at = @At(value = "INVOKE", target = FRAME_START_TARGET, shift = At.Shift.AFTER)
    )
    private void afterInputPoll(CallbackInfo ci) {
        ReflexClient.getScheduler().afterInputPoll(System.nanoTime());
    }
    //?}

    // SIMULATION_START: Minecraft#tick() 是四个版本组一致的模拟入口(1.21.11/26.1.2/26.2/26.3
    // 均有 tick()V, 且 runTick 内每帧仅调用一次)。26+ 的 tick() 在 runTick 里而渲染在 renderFrame 里,
    // 所以不能拿 renderFrame 的 HEAD 当模拟起点 —— 那时模拟已经结束了。
    @Inject(method = "tick", at = @At("HEAD"))
    private void onSimulationStart(CallbackInfo ci) {
        ReflexClient.getScheduler().beforeSimulation();
    }

    // SIMULATION_END: 用 RETURN 而非 TAIL —— 四个版本组的 tick() 实测都只有 1 个 return
    // 指令, 两者等价; 但若未来版本加入早退分支, RETURN 仍能覆盖所有出口而 TAIL 会静默漏打。
    @Inject(method = "tick", at = @At("RETURN"))
    private void onSimulationEnd(CallbackInfo ci) {
        ReflexClient.getScheduler().afterSimulation();
    }

    @Inject(
            method = RENDER_FRAME,
            at = @At(
                    value = "INVOKE",
                    target = GAME_RENDERER_RENDER
            )
    )
    private void beforeRenderSubmit(CallbackInfo ci) {
        ReflexClient.getScheduler().beforeRenderSubmit();
    }

    //? if gte_26_2 {
    // 26.2+ 在 CommandEncoder#submit() 之前落 GPU 结束时间戳（使其随本帧命令缓冲一并提交），
    // 在 submit() 返回之后再落 RENDERSUBMIT_END，保证真正的 vkQueueSubmit2KHR 落在 RENDERSUBMIT 区间内。
    @Inject(
            method = RENDER_FRAME,
            at = @At(
                    value = "INVOKE",
                    target = COMMAND_SUBMIT_TARGET
            )
    )
    private void beforeCommandSubmit(CallbackInfo ci) {
        ReflexClient.getScheduler().beforeCommandSubmit();
    }

    @Inject(
            method = RENDER_FRAME,
            at = @At(
                    value = "INVOKE",
                    target = COMMAND_SUBMIT_TARGET,
                    shift = At.Shift.AFTER
            )
    )
    private void afterRenderSubmit(CallbackInfo ci) {
        ReflexClient.getScheduler().afterCommandSubmitFallback();
    }
    //?} else {
    /*@Inject(
            method = RENDER_FRAME,
            at = @At(
                    value = "INVOKE",
                    target = GAME_RENDERER_RENDER,
                    shift = At.Shift.AFTER
            )
    )
    private void afterRenderSubmit(CallbackInfo ci) {
        ReflexClient.getScheduler().afterRenderSubmit();
    }*///?}

    //? if gte_1_15 {
    @Inject(
            method = RENDER_FRAME,
            at = @At(value = "INVOKE", target = FLIP_FRAME_TARGET)
    )
    private void beforePresent(CallbackInfo ci) {
        ReflexClient.getScheduler().beforePresent();
    }

    @Inject(
            method = RENDER_FRAME,
            at = @At(value = "INVOKE", target = FLIP_FRAME_TARGET, shift = At.Shift.AFTER)
    )
    private void afterPresent(CallbackInfo ci) {
        long presentEndTime = System.nanoTime();
        ReflexClient.getScheduler().endFrame(presentEndTime);
    }
    //?} else {
    /*@Inject(
            method = "updateDisplay(Z)V",
            at = @At(value = "INVOKE", target = FLIP_FRAME_TARGET)
    )
    private void beforePresent(CallbackInfo ci) {
        ReflexClient.getScheduler().beforePresent();
    }

    @Inject(
            method = "updateDisplay(Z)V",
            at = @At(value = "INVOKE", target = FLIP_FRAME_TARGET, shift = At.Shift.AFTER)
    )
    private void afterPresent(CallbackInfo ci) {
        long presentEndTime = System.nanoTime();
        ReflexClient.getScheduler().endFrame(presentEndTime);
    }
    *///?}

    // 当原厂驱动（minimumIntervalUs / maxFPS）或软件调度器已在帧首接管限帧时，
    // 跳过原版帧尾的 limitDisplayFPS，避免帧首与帧尾两套节拍器相位打架造成额外抖动。
    //? if gte_26_1 {
    @Redirect(
            method = RENDER_FRAME,
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/FramerateLimiter;limitDisplayFPS(I)V"
            )
    )
    private void reflex$maybeSkipVanillaFpsLimit(int framerateLimit) {
        if (!ReflexClient.getScheduler().shouldSkipVanillaFpsLimiter()) {
            net.minecraft.client.FramerateLimiter.limitDisplayFPS(framerateLimit);
        }
    }
    //?} elif gte_1_15 {
    /*@Redirect(
            method = RENDER_FRAME,
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/systems/RenderSystem;limitDisplayFPS(I)V",
                    remap = false
            )
    )
    private void reflex$maybeSkipVanillaFpsLimit(int framerateLimit) {
        if (!ReflexClient.getScheduler().shouldSkipVanillaFpsLimiter()) {
            com.mojang.blaze3d.systems.RenderSystem.limitDisplayFPS(framerateLimit);
        }
    }
    *///?} else {
    /*@Redirect(
            method = "updateDisplay(Z)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/platform/Window;limitDisplayFPS()V"
            )
    )
    private void reflex$maybeSkipVanillaFpsLimit(com.mojang.blaze3d.platform.Window win) {
        if (!ReflexClient.getScheduler().shouldSkipVanillaFpsLimiter()) {
            win.limitDisplayFPS();
        }
    }
    *///?}
}
