package io.tythee.warp;

//? if gte_26_3 {
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.vulkan.VkQueue;

/**
 * 由 {@link io.tythee.mixin.VulkanGpuSurfaceMixin} 实现的交换链只读访问与异常回传接口，
 * 供独立异步接收器线程 {@link AsyncWarpReceiver} 安全接管 {@code acquire / present}。
 */
public interface VulkanSwapchainAccess {
    VulkanDevice reflex$getDevice();

    VkQueue reflex$getPresentQueue();

    long reflex$getSwapchain();

    int reflex$getSwapchainWidth();

    int reflex$getSwapchainHeight();

    int reflex$getSwapchainImageCount();

    long reflex$getSwapchainImage(int index);

    boolean reflex$isOutOfDateOrSuboptimal();

    boolean reflex$isFifoPresentMode();

    int reflex$getPresentMode();

    int reflex$getSwapchainImageFormat();

    boolean reflex$isAsyncComputePresentSupported();

    void reflex$markSuboptimal();

    void reflex$markOutOfDate();
}
//?}