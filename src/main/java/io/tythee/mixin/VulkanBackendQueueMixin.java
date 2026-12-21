package io.tythee.mixin;

//? if gte_26_3 {
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import io.tythee.ReflexClient;
import io.tythee.warp.VulkanDedicatedQueueRegistry;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/**
 * MC 26.4 RenderPearl 设备创建钩子：在 {@code VulkanBackend#createDevice} 调用
 * {@code vkCreateDevice} 时，于主图形队列族额外预留 1 条独立的高优先级 {@code VkQueue}
 * （{@code priority = 1.0f} vs 主图形队列 {@code 0.5f}），专供异步 Frame Warp 接收器线程执行
 * Compute 重投影、Y-Flip Blit 与 {@code vkQueuePresentKHR}。
 *
 * <p>同族独立队列无需跨队列族所有权转移（零 QFOT 屏障开销）、直接支持 Blit 与 Present，
 * 硬件仅提供单队列或驱动拒绝时自动无缝回退共享图形队列。</p>
 */
@Mixin(VulkanBackend.class)
public abstract class VulkanBackendQueueMixin {
    @WrapOperation(
            method = "createDevice(Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;)Lorg/lwjgl/vulkan/VkDevice;",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCreateDevice(Lorg/lwjgl/vulkan/VkPhysicalDevice;Lorg/lwjgl/vulkan/VkDeviceCreateInfo;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Lorg/lwjgl/PointerBuffer;)I"
            )
    )
    private static int reflex$createDeviceWithDedicatedWarpQueue(
            VkPhysicalDevice physDev,
            VkDeviceCreateInfo createInfo,
            VkAllocationCallbacks allocator,
            PointerBuffer pDevice,
            Operation<Integer> original) {
        if (physDev == null || createInfo == null || pDevice == null) {
            return original.call(physDev, createInfo, allocator, pDevice);
        }
        VkDeviceQueueCreateInfo.Buffer qcis = createInfo.pQueueCreateInfos();
        int qciCount = createInfo.queueCreateInfoCount();
        if (qcis == null || qciCount <= 0) {
            return original.call(physDev, createInfo, allocator, pDevice);
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer pFamilyCount = stack.mallocInt(1);
            VK10.vkGetPhysicalDeviceQueueFamilyProperties(physDev, pFamilyCount, null);
            int familyCount = pFamilyCount.get(0);
            if (familyCount <= 0) {
                return original.call(physDev, createInfo, allocator, pDevice);
            }
            VkQueueFamilyProperties.Buffer familyProps = VkQueueFamilyProperties.calloc(familyCount, stack);
            VK10.vkGetPhysicalDeviceQueueFamilyProperties(physDev, pFamilyCount, familyProps);

            int targetEntry = -1;
            int targetFamily = -1;
            int oldQueueCount = 0;
            int maxQueueCount = 0;
            for (int i = 0; i < qciCount; i++) {
                VkDeviceQueueCreateInfo qci = qcis.get(i);
                int fam = qci.queueFamilyIndex();
                if (fam >= 0 && fam < familyCount) {
                    int flags = familyProps.get(fam).queueFlags();
                    if ((flags & (VK10.VK_QUEUE_GRAPHICS_BIT | VK10.VK_QUEUE_COMPUTE_BIT))
                            == (VK10.VK_QUEUE_GRAPHICS_BIT | VK10.VK_QUEUE_COMPUTE_BIT)) {
                        int curCnt = qci.queueCount();
                        int maxCnt = familyProps.get(fam).queueCount();
                        if (curCnt > 0 && curCnt < maxCnt) {
                            targetEntry = i;
                            targetFamily = fam;
                            oldQueueCount = curCnt;
                            maxQueueCount = maxCnt;
                            break;
                        }
                    }
                }
            }

            if (targetEntry < 0) {
                return original.call(physDev, createInfo, allocator, pDevice);
            }

            VkDeviceQueueCreateInfo qci = qcis.get(targetEntry);
            FloatBuffer origPriorities = qci.pQueuePriorities();
            FloatBuffer newPriorities = stack.mallocFloat(oldQueueCount + 1);
            for (int k = 0; k < oldQueueCount; k++) {
                newPriorities.put(k, 0.5f);
            }
            newPriorities.put(oldQueueCount, 1.0f);
            qci.pQueuePriorities(newPriorities);

            int res;
            try {
                res = original.call(physDev, createInfo, allocator, pDevice);
            } finally {
                if (origPriorities != null) {
                    qci.pQueuePriorities(origPriorities);
                }
            }

            if (res == VK10.VK_SUCCESS && pDevice.remaining() > 0) {
                long devHandle = pDevice.get(pDevice.position());
                VulkanDedicatedQueueRegistry.register(devHandle, targetFamily, oldQueueCount, maxQueueCount);
                ReflexClient.LOGGER.info(
                        "[Reflex FrameWarp] 已预留独立高优先级重投影呈现队列 (family={}, queueIdx={}/{}, prio=1.0 vs 0.5)",
                        targetFamily, oldQueueCount, maxQueueCount);
                return res;
            }

            ReflexClient.LOGGER.warn(
                    "[Reflex FrameWarp] 预留独立重投影队列失败 (VkResult={})，回退共享图形队列", res);
            return original.call(physDev, createInfo, allocator, pDevice);
        } catch (Throwable t) {
            ReflexClient.LOGGER.warn(
                    "[Reflex FrameWarp] 预留独立重投影队列异常 ({})，回退共享图形队列", t.toString());
            return original.call(physDev, createInfo, allocator, pDevice);
        }
    }
}
//?}