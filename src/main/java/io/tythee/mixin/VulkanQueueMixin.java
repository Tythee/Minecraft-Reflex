package io.tythee.mixin;

//? if gte_26_4 {
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import io.tythee.warp.VulkanQueueLock;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkQueue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * 为 {@code VulkanQueue#waitIdle()} 加上微秒级队列互斥锁，
 * 避免主线程排空队列时与独立异步接收器线程并发访问同一 {@code VkQueue}。
 */
@Mixin(VulkanQueue.class)
public abstract class VulkanQueueMixin {
    @Redirect(
            method = "waitIdle",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkQueueWaitIdle(Lorg/lwjgl/vulkan/VkQueue;)I"
            )
    )
    private int reflex$lockedQueueWaitIdle(VkQueue queue) {
        VulkanQueueLock.lock();
        try {
            return VK12.vkQueueWaitIdle(queue);
        } finally {
            VulkanQueueLock.unlock();
        }
    }
}
//?}