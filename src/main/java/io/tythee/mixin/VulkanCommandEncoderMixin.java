package io.tythee.mixin;

//? if gte_26_2 {
//? if gte_26_3 {
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
//?} else {
/*import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
*///?}
import io.tythee.ReflexClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 在 {@code VulkanCommandEncoder#submit()} 完成 {@code VulkanQueue$Submission#close()}（即 {@code vkQueueSubmit2KHR}）
 * 之后、进入 {@code awaitSubmitCompletion(currentSubmitIndex - 2)} 背压阻塞等待之前，立即触发
 * {@link io.tythee.ReflexScheduler#onCommandSubmitted()}。
 *
 * <p>为什么不能等整个 {@code CommandEncoder#submit()} 返回:
 * 当 GPU 满载且帧首未休眠时，{@code awaitSubmitCompletion} 会阻塞 4~8ms 等待两帧前的命令完成；
 * 若把这段阻塞算进 {@code renderSubmitEnd}，软件调度器的 {@code estSub} 会被虚抬到接近 {@code estGpu}，
 * 导致 {@code sleep = gpuFree - lead <= 0} 形成死锁（软件模式彻底停睡）。</p>
 */
@Mixin(VulkanCommandEncoder.class)
public abstract class VulkanCommandEncoderMixin {
    //? if gte_26_3 {
    @Unique
    private static final String SUBMISSION_CLOSE_TARGET =
            "Lcom/mojang/renderpearl/backend/vulkan/VulkanQueue$Submission;close()V";
    //?} else {
    /*@Unique
    private static final String SUBMISSION_CLOSE_TARGET =
            "Lcom/mojang/blaze3d/vulkan/VulkanQueue$Submission;close()V";
    *///?}

    @Inject(
            method = "submit",
            at = @At(
                    value = "INVOKE",
                    target = SUBMISSION_CLOSE_TARGET,
                    shift = At.Shift.AFTER
            )
    )
    private void reflex$afterVulkanQueueSubmit(CallbackInfo ci) {
        ReflexClient.getScheduler().onCommandSubmitted();
    }
}
//?}