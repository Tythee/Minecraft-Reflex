package io.tythee.mixin;

//? if gte_26_2 {
//? if gte_26_3 {
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
//?} else {
/*import com.mojang.blaze3d.vulkan.VulkanGpuSurface;
*///?}
import io.tythee.vulkan.VulkanLatencyManager;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.LongBuffer;

/**
 * 拦截 Vulkan Swapchain 创建/销毁与 {@code vkQueuePresentKHR}，
 * 挂载 NVIDIA {@code VkSwapchainLatencyCreateInfoNV} / {@code VkPresentIdKHR} 或触发 AMD PRESENT 阶段。
 */
@Mixin(VulkanGpuSurface.class)
public abstract class VulkanGpuSurfaceMixin {
    @Shadow
    private long swapchain;

    @Inject(method = "destroySwapchain", at = @At("HEAD"))
    private void reflex$beforeDestroySwapchain(CallbackInfo ci) {
        if (this.swapchain != 0L) {
            VulkanLatencyManager.INSTANCE.onSwapchainDestroyed(this.swapchain);
        }
    }

    @Redirect(
            method = "configure",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkCreateSwapchainKHR(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"
            )
    )
    private int reflex$createSwapchainWithLatency(
            VkDevice vkDevice,
            VkSwapchainCreateInfoKHR createInfo,
            VkAllocationCallbacks allocator,
            LongBuffer pSwapchain) {
        long savedPNext = createInfo.pNext();
        int savedFlags = createInfo.flags();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VulkanLatencyManager.INSTANCE.prepareSwapchainCreateInfo(createInfo, stack);
            int res = KHRSwapchain.vkCreateSwapchainKHR(vkDevice, createInfo, allocator, pSwapchain);
            if (res == VK10.VK_SUCCESS && pSwapchain != null && pSwapchain.remaining() > 0) {
                VulkanLatencyManager.INSTANCE.onSwapchainCreated(
                        vkDevice, pSwapchain.get(pSwapchain.position()), createInfo.presentMode());
            }
            return res;
        } finally {
            createInfo.pNext(savedPNext);
            createInfo.flags(savedFlags);
        }
    }

    @Redirect(
            method = "present",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkQueuePresentKHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkPresentInfoKHR;)I"
            )
    )
    private int reflex$queuePresentWithLatency(VkQueue queue, VkPresentInfoKHR presentInfo) {
        long savedPNext = presentInfo.pNext();
        int res = VK10.VK_ERROR_UNKNOWN;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            savedPNext = VulkanLatencyManager.INSTANCE.beforeQueuePresent(presentInfo, stack);
            res = KHRSwapchain.vkQueuePresentKHR(queue, presentInfo);
            return res;
        } finally {
            VulkanLatencyManager.INSTANCE.afterQueuePresent(presentInfo, savedPNext, res);
        }
    }
}
//?}