package io.tythee.mixin;

//? if gte_26_2 {
//? if gte_26_3 {
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
//?} else {
/*import com.mojang.blaze3d.vulkan.VulkanGpuSurface;
*///?}
//? if gte_26_3 {
import com.mojang.renderpearl.api.device.SurfaceException;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import io.tythee.ReflexClient;
import io.tythee.warp.AsyncWarpReceiver;
import io.tythee.warp.VulkanDedicatedQueueRegistry;
import io.tythee.warp.VulkanQueueLock;
import io.tythee.warp.VulkanSwapchainAccess;
import it.unimi.dsi.fastutil.longs.LongList;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
//?}
import io.tythee.vulkan.VulkanLatencyManager;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.IntBuffer;
import java.nio.LongBuffer;

/**
 * 拦截 Vulkan Swapchain 创建/销毁与 {@code vkQueuePresentKHR}，
 * 挂载 NVIDIA {@code VkSwapchainLatencyCreateInfoNV} / {@code VkPresentIdKHR} 或触发 AMD PRESENT 阶段；
 * 在 26.4 上同时暴露 {@link VulkanSwapchainAccess} 并在 Swapchain 销毁/重建前安全暂停异步接收器。
 */
//? if gte_26_3 {
@Mixin(VulkanGpuSurface.class)
public abstract class VulkanGpuSurfaceMixin implements VulkanSwapchainAccess {
    @Shadow
    @Final
    private VulkanDevice device;

    @Shadow
    @Final
    private VkQueue presentQueue;

    @Shadow
    @Final
    private long surface;

    @Shadow
    @Final
    private int swapchainImageFormat;

    @Shadow
    private long swapchain;

    @Shadow
    private int swapchainWidth;

    @Shadow
    private int swapchainHeight;

    @Shadow
    @Final
    private LongList swapchainImages;

    @Shadow
    private boolean swapchainSuboptimal;

    @Shadow
    private boolean swapchainOutOfDate;

    @Shadow
    private SurfaceException eatenException;

    @org.spongepowered.asm.mixin.Unique
    private final VulkanSwapchainAccess.AsyncInvalidation reflex$asyncInvalidation =
            new VulkanSwapchainAccess.AsyncInvalidation();

    @org.spongepowered.asm.mixin.Unique
    private volatile int reflex$presentMode = -1;

    @org.spongepowered.asm.mixin.Unique
    private volatile boolean reflex$asyncComputePresentSupported = false;

    @Override
    public VulkanDevice reflex$getDevice() {
        return this.device;
    }

    @Override
    public VkQueue reflex$getPresentQueue() {
        return this.presentQueue;
    }

    @Override
    public long reflex$getSwapchain() {
        return this.swapchain;
    }

    @Override
    public int reflex$getSwapchainWidth() {
        return this.swapchainWidth;
    }

    @Override
    public int reflex$getSwapchainHeight() {
        return this.swapchainHeight;
    }

    @Override
    public int reflex$getSwapchainImageCount() {
        return this.swapchainImages != null ? this.swapchainImages.size() : 0;
    }

    @Override
    public long reflex$getSwapchainImage(int index) {
        return this.swapchainImages.getLong(index);
    }

    @Override
    public boolean reflex$isOutOfDateOrSuboptimal() {
        return this.swapchainOutOfDate
                || this.swapchainSuboptimal
                || this.eatenException != null
                || this.swapchain == 0L
                || this.reflex$asyncInvalidation.isSuboptimalOrOutOfDate();
    }

    @Override
    public boolean reflex$isFifoPresentMode() {
        int m = this.reflex$presentMode;
        return m == KHRSurface.VK_PRESENT_MODE_FIFO_KHR || m == KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR;
    }

    @Override
    public int reflex$getPresentMode() {
        return this.reflex$presentMode;
    }

    @Override
    public int reflex$getSwapchainImageFormat() {
        return this.swapchainImageFormat;
    }

    @Override
    public boolean reflex$isAsyncComputePresentSupported() {
        return this.reflex$asyncComputePresentSupported;
    }

    @Override
    public void reflex$markSuboptimal() {
        this.reflex$asyncInvalidation.markSuboptimal();
    }

    @Override
    public void reflex$markOutOfDate() {
        this.reflex$asyncInvalidation.markOutOfDate(null);
    }

    @Override
    public void reflex$markOutOfDate(String reason) {
        this.reflex$asyncInvalidation.markOutOfDate(reason);
    }
//?} else {
/*@Mixin(VulkanGpuSurface.class)
public abstract class VulkanGpuSurfaceMixin {
    @Shadow
    private long swapchain;
*///?}

    @Inject(method = "destroySwapchain", at = @At("HEAD"))
    private void reflex$beforeDestroySwapchain(CallbackInfo ci) {
        //? if gte_26_3 {
        AsyncWarpReceiver.INSTANCE.pauseAndDrain();
        this.reflex$asyncInvalidation.clear();
        this.eatenException = null;
        //?}
        if (this.swapchain != 0L) {
            VulkanLatencyManager.INSTANCE.onSwapchainDestroyed(this.swapchain);
        }
    }

    //? if gte_26_3 {
    @Inject(method = "close", at = @At("HEAD"))
    private void reflex$beforeSurfaceClose(CallbackInfo ci) {
        AsyncWarpReceiver.INSTANCE.pauseAndDrain();
        this.reflex$asyncInvalidation.clear();
        this.eatenException = null;
        AsyncWarpReceiver.INSTANCE.unbindSurface((VulkanSwapchainAccess) this);
    }

    @Inject(method = "isSuboptimal", at = @At("RETURN"), cancellable = true)
    private void reflex$afterIsSuboptimal(CallbackInfoReturnable<Boolean> cir) {
        if (!Boolean.TRUE.equals(cir.getReturnValue()) && this.reflex$asyncInvalidation.isSuboptimalOrOutOfDate()) {
            cir.setReturnValue(true);
        }
    }

    @Inject(method = "acquireNextTexture", at = @At("HEAD"))
    private void reflex$beforeMainAcquireNextTexture(CallbackInfo ci) {
        // 兜底防线：任何路径进入主线程 VulkanGpuSurface#acquireNextTexture 时，确保异步接收器已归还 Swapchain 所有权
        if (AsyncWarpReceiver.INSTANCE.isEnabledOrInCycle()) {
            AsyncWarpReceiver.INSTANCE.pauseAndDrain();
        }
        // 将异步线程观测到的交换链失效安全同步到 RenderPearl 主线程状态：
        // 必须同时填充 eatenException，使 VulkanGpuSurface#acquireNextTexture 抛出可被 Minecraft#renderFrame
        // 捕获并置位 surfaceIsInvalid 的 SurfaceException，避免窗口最小化跳过 configure() 时抛出致命 IllegalStateException。
        String asyncOutOfDateReason = this.reflex$asyncInvalidation.consumeOutOfDateForMainAcquire();
        if (asyncOutOfDateReason != null) {
            this.swapchainSuboptimal = true;
            this.swapchainOutOfDate = true;
            if (this.eatenException == null) {
                this.eatenException = new SurfaceException(asyncOutOfDateReason);
            }
        } else if (this.reflex$asyncInvalidation.consumeSuboptimalForMainAcquire()) {
            this.swapchainSuboptimal = true;
        }
        // 兜底防线：若 swapchainOutOfDate 已置位或 swapchain 已销毁但 eatenException 为空，
        // 同样补齐可恢复的 SurfaceException，防止最小化/切屏竞态触发未捕获的 IllegalStateException 崩溃。
        if ((this.swapchainOutOfDate || this.swapchain == 0L) && this.eatenException == null) {
            this.swapchainSuboptimal = true;
            this.swapchainOutOfDate = true;
            this.eatenException = new SurfaceException("Swapchain out of date or destroyed");
        }
    }

    @Inject(method = "configure", at = @At("RETURN"))
    private void reflex$afterConfigure(CallbackInfo ci) {
        this.reflex$asyncInvalidation.clear();
        this.eatenException = null;
        AsyncWarpReceiver.INSTANCE.onSwapchainConfigured((VulkanSwapchainAccess) this);
    }
    //?}

    @WrapOperation(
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
            LongBuffer pSwapchain,
            Operation<Integer> original) {
        long savedPNext = createInfo.pNext();
        int savedFlags = createInfo.flags();
        int savedSharingMode = createInfo.imageSharingMode();
        int savedQueueFamilyCount = createInfo.queueFamilyIndexCount();
        IntBuffer savedQueueFamilies = createInfo.pQueueFamilyIndices();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VulkanLatencyManager.INSTANCE.prepareSwapchainCreateInfo(createInfo, stack);
            boolean useConcurrentAsyncCompute = false;
            //? if gte_26_3 {
            VulkanDedicatedQueueRegistry.QueueInfo qInfo = VulkanDedicatedQueueRegistry.get(vkDevice);
            if (qInfo != null && qInfo.isAsyncComputeFamily() && this.surface != 0L) {
                IntBuffer pSupported = stack.mallocInt(1);
                int suppRes = KHRSurface.vkGetPhysicalDeviceSurfaceSupportKHR(
                        vkDevice.getPhysicalDevice(), qInfo.warpFamilyIndex, this.surface, pSupported);
                if (suppRes == VK10.VK_SUCCESS && pSupported.get(0) == VK10.VK_TRUE) {
                    createInfo.imageSharingMode(VK10.VK_SHARING_MODE_CONCURRENT);
                    createInfo.pQueueFamilyIndices(stack.ints(qInfo.graphicsFamilyIndex, qInfo.warpFamilyIndex));
                    useConcurrentAsyncCompute = true;
                }
            }
            //?}
            int res = original.call(vkDevice, createInfo, allocator, pSwapchain);
            //? if gte_26_3 {
            if (useConcurrentAsyncCompute && res != VK10.VK_SUCCESS) {
                ReflexClient.LOGGER.warn(
                        "[Reflex FrameWarp] 交换链 CONCURRENT 跨队列族创建失败 (VkResult={})，回退 EXCLUSIVE", res);
                createInfo.imageSharingMode(savedSharingMode);
                createInfo.pQueueFamilyIndices(savedQueueFamilies);
                createInfo.queueFamilyIndexCount(savedQueueFamilyCount);
                useConcurrentAsyncCompute = false;
                res = original.call(vkDevice, createInfo, allocator, pSwapchain);
            }
            //?}
            if (res == VK10.VK_SUCCESS && pSwapchain != null && pSwapchain.remaining() > 0) {
                //? if gte_26_3 {
                this.reflex$presentMode = createInfo.presentMode();
                this.reflex$asyncComputePresentSupported = useConcurrentAsyncCompute;
                //?}
                VulkanLatencyManager.INSTANCE.onSwapchainCreated(
                        vkDevice, pSwapchain.get(pSwapchain.position()), createInfo.presentMode());
            }
            return res;
        } finally {
            createInfo.pNext(savedPNext);
            createInfo.flags(savedFlags);
            createInfo.imageSharingMode(savedSharingMode);
            createInfo.pQueueFamilyIndices(savedQueueFamilies);
            createInfo.queueFamilyIndexCount(savedQueueFamilyCount);
        }
    }

    @WrapOperation(
            method = "present",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkQueuePresentKHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkPresentInfoKHR;)I"
            )
    )
    private int reflex$queuePresentWithLatency(
            VkQueue queue, VkPresentInfoKHR presentInfo, Operation<Integer> original) {
        long savedPNext = presentInfo.pNext();
        int res = VK10.VK_ERROR_UNKNOWN;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            savedPNext = VulkanLatencyManager.INSTANCE.beforeQueuePresent(presentInfo, stack);
            //? if gte_26_3 {
            res = VulkanQueueLock.callWithQueueLock(queue, () -> original.call(queue, presentInfo));
            //?} else {
            /*res = original.call(queue, presentInfo);
            *///?}
            return res;
        } finally {
            VulkanLatencyManager.INSTANCE.afterQueuePresent(presentInfo, savedPNext, res);
        }
    }
}
//?}