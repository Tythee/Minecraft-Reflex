package io.tythee.mixin;

//? if gte_26_3 {
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import io.tythee.warp.VulkanQueueLock;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSubmitInfo2;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * 为 {@code VulkanQueue$Submission#close()} 中的 {@code vkQueueSubmit2KHR} 加上微秒级队列互斥锁，
 * 保障主线程世界提交与独立异步接收器线程的重投影提交严格线程安全。
 */
@Mixin(VulkanQueue.Submission.class)
public abstract class VulkanQueueSubmissionMixin {
    @WrapOperation(
            method = "close",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/KHRSynchronization2;vkQueueSubmit2KHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkSubmitInfo2$Buffer;J)I"
            )
    )
    private int reflex$lockedQueueSubmit2(
            VkQueue queue, VkSubmitInfo2.Buffer submits, long fence, Operation<Integer> original) {
        VulkanQueueLock.lock();
        try {
            return original.call(queue, submits, fence);
        } finally {
            VulkanQueueLock.unlock();
        }
    }
}
//?}