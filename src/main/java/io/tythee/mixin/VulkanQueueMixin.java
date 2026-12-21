package io.tythee.mixin;

//? if gte_26_3 {
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import io.tythee.warp.VulkanQueueLock;
import org.lwjgl.vulkan.VkQueue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * 为 {@code VulkanQueue#waitIdle()} 加上微秒级队列互斥锁，
 * 避免主线程排空队列时与独立异步接收器线程并发访问同一 {@code VkQueue}。
 */
@Mixin(VulkanQueue.class)
public abstract class VulkanQueueMixin {
    @WrapOperation(
            method = "waitIdle",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkQueueWaitIdle(Lorg/lwjgl/vulkan/VkQueue;)I"
            )
    )
    private int reflex$lockedQueueWaitIdle(VkQueue queue, Operation<Integer> original) {
        VulkanQueueLock.lock();
        try {
            return original.call(queue);
        } finally {
            VulkanQueueLock.unlock();
        }
    }
}
//?}