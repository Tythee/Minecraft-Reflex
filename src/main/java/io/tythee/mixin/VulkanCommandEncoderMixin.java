package io.tythee.mixin;

//? if gte_26_2 {
//? if gte_26_3 {
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
//?} else {
/*import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanDevice;
*///?}
import io.tythee.ReflexClient;
import io.tythee.vulkan.VulkanLatencyManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 26.2+ VulkanCommandEncoder 钩子:
 *   1) 在 {@code submit()} 完成 {@code VulkanQueue$Submission#close()}（即 {@code vkQueueSubmit2KHR}）
 *      之后、进入 {@code awaitSubmitCompletion(currentSubmitIndex - 2)} 背压阻塞等待之前，立即触发
 *      {@link io.tythee.ReflexScheduler#onVulkanCommandSubmitted(long)}，同时上报本批提交对应的
 *      Timeline Semaphore 计数器值（{@code currentSubmitIndex} 此时尚未递增，恰为本次提交的信号值）；
 *   2) 在构造/销毁时向 {@link VulkanLatencyManager} 注册/注销 {@code submitSemaphore}，供软件调度器使用
 *      {@code vkWaitSemaphores} 硬件中断唤醒替代 1ms 轮询。
 *
 * <p>为什么不能等整个 {@code CommandEncoder#submit()} 返回:
 * 当 GPU 满载且帧首未休眠时，{@code awaitSubmitCompletion} 会阻塞 4~8ms 等待两帧前的命令完成；
 * 若把这段阻塞算进 {@code renderSubmitEnd}，软件调度器的 {@code estSub} 会被虚抬到接近 {@code estGpu}，
 * 导致 {@code sleep = gpuFree - lead <= 0} 形成死锁（软件模式彻底停睡）。</p>
 */
//? if gte_26_3 {
@Mixin(VulkanCommandEncoder.class)
public abstract class VulkanCommandEncoderMixin implements io.tythee.warp.VulkanSplitSubmitAccess {
//?} else {
/*@Mixin(VulkanCommandEncoder.class)
public abstract class VulkanCommandEncoderMixin {
*///?}
    @Shadow
    @Final
    private VulkanDevice device;

    @Shadow
    @Final
    private long submitSemaphore;

    @Shadow
    private long currentSubmitIndex;

    //? if gte_26_3 {
    @Shadow
    private long completedSubmitIndex;

    @Shadow
    public abstract void submit();
    //?}

    //? if gte_26_3 {
    @Unique
    private static final String SUBMISSION_CLOSE_TARGET =
            "Lcom/mojang/renderpearl/backend/vulkan/VulkanQueue$Submission;close()V";
    //?} else {
    /*@Unique
    private static final String SUBMISSION_CLOSE_TARGET =
            "Lcom/mojang/blaze3d/vulkan/VulkanQueue$Submission;close()V";
    *///?}

    @Inject(method = "<init>", at = @At("RETURN"))
    private void reflex$onCommandEncoderInit(CallbackInfo ci) {
        VulkanLatencyManager.INSTANCE.registerSubmitSemaphore(this.device, this.submitSemaphore);
    }

    @Inject(method = "destroy", at = @At("HEAD"))
    private void reflex$onCommandEncoderDestroy(CallbackInfo ci) {
        VulkanLatencyManager.INSTANCE.unregisterSubmitSemaphore(this.device, this.submitSemaphore);
    }

    @Inject(
            method = "submit",
            at = @At(
                    value = "INVOKE",
                    target = SUBMISSION_CLOSE_TARGET,
                    shift = At.Shift.AFTER
            )
    )
    private void reflex$afterVulkanQueueSubmit(CallbackInfo ci) {
        // 字节码验证：Submission#close() 刚结束时 currentSubmitIndex 尚未 +1，正是本次 signalSemaphore 的值
        ReflexClient.getScheduler().onVulkanCommandSubmitted(this.currentSubmitIndex);
    }

    //? if gte_26_3 {
    @Override
    public long reflex$getSubmitSemaphore() {
        return this.submitSemaphore;
    }

    @Override
    public long reflex$getCurrentSubmitIndex() {
        return this.currentSubmitIndex;
    }

    @Override
    public long reflex$queryCompletedSubmitIndex() {
        if (this.device == null || this.submitSemaphore == 0L) {
            return this.completedSubmitIndex;
        }
        try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            java.nio.LongBuffer pVal = stack.mallocLong(1);
            int res = org.lwjgl.vulkan.VK12.vkGetSemaphoreCounterValue(
                    this.device.vkDevice(), this.submitSemaphore, pVal);
            if (res == org.lwjgl.vulkan.VK10.VK_SUCCESS) {
                long v = pVal.get(0);
                if (v > this.completedSubmitIndex) {
                    this.completedSubmitIndex = v;
                }
                return v;
            }
        } catch (Throwable ignored) {
        }
        return this.completedSubmitIndex;
    }

    @Override
    public boolean reflex$waitSubmitIndex(long targetSubmitIndex, long timeoutNs) {
        if (targetSubmitIndex <= 0L || this.completedSubmitIndex >= targetSubmitIndex) {
            return true;
        }
        if (this.device == null || this.submitSemaphore == 0L) {
            return false;
        }
        long clampedTimeout = Math.max(0L, timeoutNs);
        try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            org.lwjgl.vulkan.VkSemaphoreWaitInfo waitInfo = org.lwjgl.vulkan.VkSemaphoreWaitInfo.calloc(stack)
                    .sType$Default()
                    .flags(0)
                    .semaphoreCount(1)
                    .pSemaphores(stack.longs(this.submitSemaphore))
                    .pValues(stack.longs(targetSubmitIndex));
            int res = org.lwjgl.vulkan.VK12.vkWaitSemaphores(this.device.vkDevice(), waitInfo, clampedTimeout);
            if (res == org.lwjgl.vulkan.VK10.VK_SUCCESS) {
                if (this.completedSubmitIndex < targetSubmitIndex) {
                    this.completedSubmitIndex = targetSubmitIndex;
                }
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    @Override
    public long reflex$flushWorldBatchAndWait(long timeoutNs) {
        long worldSubmitIdx = this.currentSubmitIndex;
        // 完整走 RenderPearl 原生 submit() 生命周期，保证 VulkanTransientMemory、
        // CommandPool、DestructionQueue 与 Iris MixinVulkanCommandEncoder 状态严格一致。
        this.submit();

        if (this.completedSubmitIndex >= worldSubmitIdx) {
            return 0L;
        }
        if (this.device == null || this.submitSemaphore == 0L || timeoutNs <= 0L) {
            return Long.MIN_VALUE;
        }
        long waitStartNs = System.nanoTime();
        try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            org.lwjgl.vulkan.VkSemaphoreWaitInfo waitInfo = org.lwjgl.vulkan.VkSemaphoreWaitInfo.calloc(stack)
                    .sType$Default()
                    .flags(0)
                    .semaphoreCount(1)
                    .pSemaphores(stack.longs(this.submitSemaphore))
                    .pValues(stack.longs(worldSubmitIdx));
            int res = org.lwjgl.vulkan.VK12.vkWaitSemaphores(this.device.vkDevice(), waitInfo, timeoutNs);
            long waitedNs = Math.max(0L, System.nanoTime() - waitStartNs);
            if (res == org.lwjgl.vulkan.VK10.VK_SUCCESS) {
                if (this.completedSubmitIndex < worldSubmitIdx) {
                    this.completedSubmitIndex = worldSubmitIdx;
                }
                return waitedNs;
            }
            if (res == org.lwjgl.vulkan.VK10.VK_TIMEOUT) {
                return -(waitedNs + 1L);
            }
            return Long.MIN_VALUE;
        } catch (Throwable ignored) {
            return Long.MIN_VALUE;
        }
    }
    //?}
}
//?}