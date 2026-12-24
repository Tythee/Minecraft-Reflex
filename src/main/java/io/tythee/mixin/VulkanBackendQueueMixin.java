package io.tythee.mixin;

//? if gte_26_3 {
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import io.tythee.ReflexClient;
import io.tythee.warp.VulkanDedicatedQueueRegistry;
import org.lwjgl.PointerBuffer;
import org.lwjgl.sdl.SDLVulkan;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTGlobalPriority;
import org.lwjgl.vulkan.KHRGlobalPriority;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueGlobalPriorityCreateInfoKHR;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkQueueFamilyGlobalPriorityPropertiesKHR;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkQueueFamilyProperties2;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/**
 * MC 26.4 RenderPearl 设备创建钩子：在 {@code VulkanBackend#createDevice} 调用
 * {@code vkCreateDevice} 时，按硬件能力分级为异步 Frame Warp 接收器预留独立高优先级 {@code VkQueue}
 * （{@code priority = 1.0f}）：
 * <ol>
 *   <li>优先选择支持呈现的独立硬件异步计算队列族（{@code !GRAPHICS && COMPUTE}），在硬件计算引擎层与
 *       3D 图形队列真正并行，彻底消除重度光影帧对异步重投影的 GPU 抢占停顿；</li>
 *   <li>若硬件不支持独立计算队列呈现，回退至主图形队列族的独立高优先级队列；</li>
 *   <li>若硬件仅提供单队列或驱动拒绝，自动无缝回退共享图形队列。</li>
 * </ol>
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
        if (io.tythee.compat.SuperResolutionBridge.isVulkanPresentationRequestedAtStartup()) {
            ReflexClient.LOGGER.info(
                    "[Reflex Compat] 检测到 SuperResolution Vulkan 呈现后端已启用，跳过独立重投影队列预留与主队列优先级调整");
            return original.call(physDev, createInfo, allocator, pDevice);
        }
        VkDeviceQueueCreateInfo.Buffer origQcis = createInfo.pQueueCreateInfos();
        int qciCount = createInfo.queueCreateInfoCount();
        if (origQcis == null || qciCount <= 0) {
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

            int gfxEntry = -1;
            int gfxFamily = -1;
            int gfxOldCount = 0;
            int gfxMaxCount = 0;
            for (int i = 0; i < qciCount; i++) {
                VkDeviceQueueCreateInfo qci = origQcis.get(i);
                int fam = qci.queueFamilyIndex();
                if (fam >= 0 && fam < familyCount) {
                    int flags = familyProps.get(fam).queueFlags();
                    if ((flags & (VK10.VK_QUEUE_GRAPHICS_BIT | VK10.VK_QUEUE_COMPUTE_BIT))
                            == (VK10.VK_QUEUE_GRAPHICS_BIT | VK10.VK_QUEUE_COMPUTE_BIT)) {
                        gfxEntry = i;
                        gfxFamily = fam;
                        gfxOldCount = qci.queueCount();
                        gfxMaxCount = familyProps.get(fam).queueCount();
                        break;
                    }
                }
            }
            if (gfxEntry < 0 || gfxFamily < 0) {
                return original.call(physDev, createInfo, allocator, pDevice);
            }

            // Tier 1: 查找独立硬件异步计算队列族（非 GRAPHICS + 支持 COMPUTE + 支持 WSI 呈现），
            // 优先选择显式声明 TRANSFER 位且空闲队列充足的族。
            VkInstance vkInst = physDev.getInstance();
            int asyncFamily = -1;
            int asyncExistingEntry = -1;
            int asyncOldCount = 0;
            int asyncMaxCount = 0;
            boolean asyncHasTransfer = false;
            if (vkInst != null) {
                for (int fam = 0; fam < familyCount; fam++) {
                    if (fam == gfxFamily) {
                        continue;
                    }
                    int flags = familyProps.get(fam).queueFlags();
                    if ((flags & VK10.VK_QUEUE_GRAPHICS_BIT) != 0 || (flags & VK10.VK_QUEUE_COMPUTE_BIT) == 0) {
                        continue;
                    }
                    int maxCnt = familyProps.get(fam).queueCount();
                    if (maxCnt <= 0) {
                        continue;
                    }
                    boolean presentOk = false;
                    try {
                        presentOk = SDLVulkan.SDL_Vulkan_GetPresentationSupport(vkInst, physDev, fam);
                    } catch (Throwable ignored) {
                    }
                    if (!presentOk) {
                        continue;
                    }
                    int existingIdx = -1;
                    int curCnt = 0;
                    for (int i = 0; i < qciCount; i++) {
                        if (origQcis.get(i).queueFamilyIndex() == fam) {
                            existingIdx = i;
                            curCnt = origQcis.get(i).queueCount();
                            break;
                        }
                    }
                    if (existingIdx >= 0 && curCnt >= maxCnt) {
                        continue;
                    }
                    boolean hasTransfer = (flags & VK10.VK_QUEUE_TRANSFER_BIT) != 0;
                    if (asyncFamily < 0 || (hasTransfer && !asyncHasTransfer)) {
                        asyncFamily = fam;
                        asyncExistingEntry = existingIdx;
                        asyncOldCount = curCnt;
                        asyncMaxCount = maxCnt;
                        asyncHasTransfer = hasTransfer;
                    }
                }
            }

            // 尝试 Tier 1：独立硬件异步计算队列（若设备已启用 VK_KHR/EXT_global_priority，按 REALTIME -> HIGH -> 默认 逐级申请跨队列硬件抢占优先级）
            if (asyncFamily >= 0) {
                boolean hasGlobalPrioExt = reflex$hasExtensionEnabled(createInfo, KHRGlobalPriority.VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME)
                        || reflex$hasExtensionEnabled(createInfo, EXTGlobalPriority.VK_EXT_GLOBAL_PRIORITY_EXTENSION_NAME);
                int[] candidateGlobalPriorities = hasGlobalPrioExt
                        ? reflex$buildGlobalPriorityCandidates(physDev, asyncFamily, familyCount)
                        : new int[]{0};

                int res = VK10.VK_ERROR_INITIALIZATION_FAILED;
                int appliedGlobalPriority = 0;
                int appliedGfxGlobalPriority = 0;

                // 若驱动/OS（如非管理员 Windows WDDM）不开放 HIGH/REALTIME，导致异步队列只能停留在默认 MEDIUM，
                // 查验主图形队列族是否支持 LOW：若支持，主动把主图形队列降为 LOW（相对 DWM 与异步队列让出抢占权），
                // 防止重度光影 30ms 单批 3D 命令长期锁死 WDDM 3D 引擎导致 DWM 合成与呈现卡顿。
                boolean asyncHasHigh = false;
                for (int gp : candidateGlobalPriorities) {
                    if (gp == KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_REALTIME_KHR
                            || gp == KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR) {
                        asyncHasHigh = true;
                        break;
                    }
                }
                boolean gfxSupportsLow = hasGlobalPrioExt && !asyncHasHigh
                        && reflex$familySupportsGlobalPriority(
                                physDev, gfxFamily, familyCount, KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR);

                if (asyncExistingEntry >= 0) {
                    VkDeviceQueueCreateInfo qci = origQcis.get(asyncExistingEntry);
                    VkDeviceQueueCreateInfo gfxQci = origQcis.get(gfxEntry);
                    FloatBuffer origPriorities = qci.pQueuePriorities();
                    long origPNext = qci.pNext();
                    long gfxOrigPNext = gfxQci.pNext();
                    FloatBuffer newPriorities = stack.mallocFloat(asyncOldCount + 1);
                    for (int k = 0; k < asyncOldCount; k++) {
                        newPriorities.put(k, 0.5f);
                    }
                    newPriorities.put(asyncOldCount, 1.0f);
                    qci.pQueuePriorities(newPriorities);
                    VkDeviceQueueGlobalPriorityCreateInfoKHR gpCi =
                            VkDeviceQueueGlobalPriorityCreateInfoKHR.calloc(stack).sType$Default();
                    VkDeviceQueueGlobalPriorityCreateInfoKHR gfxGpCi =
                            VkDeviceQueueGlobalPriorityCreateInfoKHR.calloc(stack).sType$Default();
                    try {
                        for (int gp : candidateGlobalPriorities) {
                            if (gp > 0) {
                                gpCi.pNext(origPNext).globalPriority(gp);
                                qci.pNext(gpCi.address());
                            } else {
                                qci.pNext(origPNext);
                            }
                            if (gp == 0 && gfxSupportsLow) {
                                gfxGpCi.pNext(gfxOrigPNext)
                                        .globalPriority(KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR);
                                gfxQci.pNext(gfxGpCi.address());
                                res = original.call(physDev, createInfo, allocator, pDevice);
                                if (res == VK10.VK_SUCCESS) {
                                    appliedGlobalPriority = KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_MEDIUM_KHR;
                                    appliedGfxGlobalPriority = KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR;
                                    break;
                                }
                                ReflexClient.LOGGER.info(
                                        "[Reflex FrameWarp] 主图形队列降级全局优先级 LOW 失败 (VkResult={})，回退默认优先级", res);
                                gfxQci.pNext(gfxOrigPNext);
                            }
                            res = original.call(physDev, createInfo, allocator, pDevice);
                            if (res == VK10.VK_SUCCESS) {
                                appliedGlobalPriority = gp;
                                break;
                            }
                            if (gp == 0) {
                                break;
                            }
                            ReflexClient.LOGGER.info(
                                    "[Reflex FrameWarp] 全局队列优先级 {} 未获许可或被拒绝 (VkResult={})，尝试下一档位",
                                    reflex$globalPriorityName(gp), res);
                        }
                    } finally {
                        qci.pNext(origPNext);
                        gfxQci.pNext(gfxOrigPNext);
                        if (origPriorities != null) {
                            qci.pQueuePriorities(origPriorities);
                        }
                    }
                } else {
                    VkDeviceQueueCreateInfo.Buffer expanded = VkDeviceQueueCreateInfo.calloc(qciCount + 1, stack);
                    for (int i = 0; i < qciCount; i++) {
                        expanded.get(i).set(origQcis.get(i));
                    }
                    FloatBuffer asyncPrio = stack.floats(1.0f);
                    VkDeviceQueueCreateInfo asyncQci = expanded.get(qciCount)
                            .sType$Default()
                            .queueFamilyIndex(asyncFamily)
                            .pQueuePriorities(asyncPrio);
                    VkDeviceQueueCreateInfo gfxExpQci = expanded.get(gfxEntry);
                    long gfxOrigPNext = gfxExpQci.pNext();
                    VkDeviceQueueGlobalPriorityCreateInfoKHR gpCi =
                            VkDeviceQueueGlobalPriorityCreateInfoKHR.calloc(stack).sType$Default();
                    VkDeviceQueueGlobalPriorityCreateInfoKHR gfxGpCi =
                            VkDeviceQueueGlobalPriorityCreateInfoKHR.calloc(stack).sType$Default();
                    createInfo.pQueueCreateInfos(expanded);
                    try {
                        for (int gp : candidateGlobalPriorities) {
                            if (gp > 0) {
                                gpCi.pNext(0L).globalPriority(gp);
                                asyncQci.pNext(gpCi.address());
                            } else {
                                asyncQci.pNext(0L);
                            }
                            if (gp == 0 && gfxSupportsLow) {
                                gfxGpCi.pNext(gfxOrigPNext)
                                        .globalPriority(KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR);
                                gfxExpQci.pNext(gfxGpCi.address());
                                res = original.call(physDev, createInfo, allocator, pDevice);
                                if (res == VK10.VK_SUCCESS) {
                                    appliedGlobalPriority = KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_MEDIUM_KHR;
                                    appliedGfxGlobalPriority = KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR;
                                    break;
                                }
                                ReflexClient.LOGGER.info(
                                        "[Reflex FrameWarp] 主图形队列降级全局优先级 LOW 失败 (VkResult={})，回退默认优先级", res);
                                gfxExpQci.pNext(gfxOrigPNext);
                            }
                            res = original.call(physDev, createInfo, allocator, pDevice);
                            if (res == VK10.VK_SUCCESS) {
                                appliedGlobalPriority = gp;
                                break;
                            }
                            if (gp == 0) {
                                break;
                            }
                            ReflexClient.LOGGER.info(
                                    "[Reflex FrameWarp] 全局队列优先级 {} 未获许可或被拒绝 (VkResult={})，尝试下一档位",
                                    reflex$globalPriorityName(gp), res);
                        }
                    } finally {
                        createInfo.pQueueCreateInfos(origQcis);
                    }
                }

                if (res == VK10.VK_SUCCESS && pDevice.remaining() > 0) {
                    long devHandle = pDevice.get(pDevice.position());
                    VulkanDedicatedQueueRegistry.register(
                            devHandle, gfxFamily, asyncFamily, asyncOldCount, asyncMaxCount, true, appliedGlobalPriority);
                    ReflexClient.LOGGER.info(
                            "[Reflex FrameWarp] 已预留独立硬件异步计算呈现队列 (gfxFamily={}({}), asyncFamily={}({}), queueIdx={}/{}, prio=1.0)",
                            gfxFamily, reflex$globalPriorityName(appliedGfxGlobalPriority),
                            asyncFamily, reflex$globalPriorityName(appliedGlobalPriority),
                            asyncOldCount, asyncMaxCount);
                    return res;
                }
                ReflexClient.LOGGER.warn(
                        "[Reflex FrameWarp] 预留独立异步计算队列失败 (asyncFamily={}, VkResult={})，回退同族独立队列",
                        asyncFamily, res);
            }

            // Tier 2: 回退主图形队列族的独立高优先级队列
            if (gfxOldCount <= 0 || gfxOldCount >= gfxMaxCount) {
                return original.call(physDev, createInfo, allocator, pDevice);
            }
            VkDeviceQueueCreateInfo gfxQci = origQcis.get(gfxEntry);
            FloatBuffer origPriorities = gfxQci.pQueuePriorities();
            FloatBuffer newPriorities = stack.mallocFloat(gfxOldCount + 1);
            for (int k = 0; k < gfxOldCount; k++) {
                newPriorities.put(k, 0.5f);
            }
            newPriorities.put(gfxOldCount, 1.0f);
            gfxQci.pQueuePriorities(newPriorities);

            int res;
            try {
                res = original.call(physDev, createInfo, allocator, pDevice);
            } finally {
                if (origPriorities != null) {
                    gfxQci.pQueuePriorities(origPriorities);
                }
            }

            if (res == VK10.VK_SUCCESS && pDevice.remaining() > 0) {
                long devHandle = pDevice.get(pDevice.position());
                VulkanDedicatedQueueRegistry.register(devHandle, gfxFamily, gfxOldCount, gfxMaxCount);
                ReflexClient.LOGGER.info(
                        "[Reflex FrameWarp] 已预留同族独立高优先级重投影呈现队列 (family={}, queueIdx={}/{}, prio=1.0 vs 0.5)",
                        gfxFamily, gfxOldCount, gfxMaxCount);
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

    @Unique
    private static boolean reflex$hasExtensionEnabled(VkDeviceCreateInfo createInfo, String extName) {
        int count = createInfo.enabledExtensionCount();
        PointerBuffer exts = createInfo.ppEnabledExtensionNames();
        if (count <= 0 || exts == null) {
            return false;
        }
        for (int i = 0; i < count; i++) {
            long addr = exts.get(i);
            if (addr != 0L && extName.equals(MemoryUtil.memUTF8Safe(addr))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 查询指定队列族支持的全局优先级列表，并构造由高到低的尝试序列（REALTIME -> HIGH -> 0=默认）。
     * 若物理设备不支持查询接口，则保守尝试 HIGH -> 默认。
     */
    @Unique
    private static int[] reflex$buildGlobalPriorityCandidates(VkPhysicalDevice physDev, int familyIdx, int familyCount) {
        boolean supportsRealtime = false;
        boolean supportsHigh = false;
        boolean queried = false;
        try {
            if (physDev.getCapabilities().vkGetPhysicalDeviceQueueFamilyProperties2 != 0L
                    && familyIdx >= 0 && familyIdx < familyCount) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    VkQueueFamilyProperties2.Buffer props2 = VkQueueFamilyProperties2.calloc(familyCount, stack);
                    VkQueueFamilyGlobalPriorityPropertiesKHR gpProps =
                            VkQueueFamilyGlobalPriorityPropertiesKHR.calloc(stack).sType$Default();
                    for (int i = 0; i < familyCount; i++) {
                        props2.get(i).sType$Default();
                    }
                    props2.get(familyIdx).pNext(gpProps.address());
                    IntBuffer pCount = stack.ints(familyCount);
                    VK11.vkGetPhysicalDeviceQueueFamilyProperties2(physDev, pCount, props2);
                    int pCnt = Math.min(gpProps.priorityCount(), KHRGlobalPriority.VK_MAX_GLOBAL_PRIORITY_SIZE_KHR);
                    if (pCnt > 0) {
                        queried = true;
                        StringBuilder sb = new StringBuilder();
                        for (int k = 0; k < pCnt; k++) {
                            int p = gpProps.priorities(k);
                            if (k > 0) sb.append(',');
                            sb.append(reflex$globalPriorityName(p));
                            if (p == KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_REALTIME_KHR) {
                                supportsRealtime = true;
                            } else if (p == KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR) {
                                supportsHigh = true;
                            }
                        }
                        ReflexClient.LOGGER.info(
                                "[Reflex FrameWarp] 队列族 {} 支持全局优先级: [{}]", familyIdx, sb);
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        if (!queried) {
            return new int[]{KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR, 0};
        }
        if (supportsRealtime && supportsHigh) {
            return new int[]{
                    KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_REALTIME_KHR,
                    KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR,
                    0
            };
        }
        if (supportsRealtime) {
            return new int[]{KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_REALTIME_KHR, 0};
        }
        if (supportsHigh) {
            return new int[]{KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR, 0};
        }
        return new int[]{0};
    }

    @Unique
    private static boolean reflex$familySupportsGlobalPriority(
            VkPhysicalDevice physDev, int familyIdx, int familyCount, int targetPriority) {
        try {
            if (physDev.getCapabilities().vkGetPhysicalDeviceQueueFamilyProperties2 != 0L
                    && familyIdx >= 0 && familyIdx < familyCount) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    VkQueueFamilyProperties2.Buffer props2 = VkQueueFamilyProperties2.calloc(familyCount, stack);
                    VkQueueFamilyGlobalPriorityPropertiesKHR gpProps =
                            VkQueueFamilyGlobalPriorityPropertiesKHR.calloc(stack).sType$Default();
                    for (int i = 0; i < familyCount; i++) {
                        props2.get(i).sType$Default();
                    }
                    props2.get(familyIdx).pNext(gpProps.address());
                    IntBuffer pCount = stack.ints(familyCount);
                    VK11.vkGetPhysicalDeviceQueueFamilyProperties2(physDev, pCount, props2);
                    int pCnt = Math.min(gpProps.priorityCount(), KHRGlobalPriority.VK_MAX_GLOBAL_PRIORITY_SIZE_KHR);
                    StringBuilder sb = new StringBuilder();
                    boolean found = false;
                    for (int k = 0; k < pCnt; k++) {
                        int p = gpProps.priorities(k);
                        if (k > 0) sb.append(',');
                        sb.append(reflex$globalPriorityName(p));
                        if (p == targetPriority) {
                            found = true;
                        }
                    }
                    if (pCnt > 0) {
                        ReflexClient.LOGGER.info(
                                "[Reflex FrameWarp] 队列族 {} 支持全局优先级: [{}]", familyIdx, sb);
                    }
                    return found;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    @Unique
    private static String reflex$globalPriorityName(int gp) {
        switch (gp) {
            case KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_REALTIME_KHR: return "REALTIME";
            case KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR: return "HIGH";
            case KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_MEDIUM_KHR: return "MEDIUM";
            case KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR: return "LOW";
            default: return "default";
        }
    }
}
//?}