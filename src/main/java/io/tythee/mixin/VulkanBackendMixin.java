package io.tythee.mixin;

//? if gte_26_2 && !gte_26_3 {
/*import com.mojang.blaze3d.vulkan.VulkanBackend;
import com.mojang.blaze3d.vulkan.VulkanPhysicalDevice;
import com.mojang.blaze3d.vulkan.init.VulkanFeature;
import com.mojang.blaze3d.vulkan.init.VulkanPNextStruct;
import io.tythee.ReflexClient;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.AMDAntiLag;
import org.lwjgl.vulkan.KHRPresentId;
import org.lwjgl.vulkan.KHRPresentId2;
import org.lwjgl.vulkan.KHRPresentWait;
import org.lwjgl.vulkan.NVLowLatency2;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkPhysicalDeviceAntiLagFeaturesAMD;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDevicePresentId2FeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDevicePresentIdFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDevicePresentWaitFeaturesKHR;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Collection;
import java.util.Set;

/^*
 * 26.2 Blaze3D Vulkan 设备初始化扩展注入。
 *
 * 在 {@code VulkanBackend#createDevice} 真正调用 {@code vkCreateDevice} 前，探测物理设备是否支持
 * {@code VK_NV_low_latency2} (+ present_id / present_id2) 或 {@code VK_AMD_anti_lag}，
 * 并把对应的扩展名与 feature 位加入本次建设备请求。
 ^/
@Mixin(VulkanBackend.class)
public abstract class VulkanBackendMixin {
    @Unique
    private static final VulkanPNextStruct REFLEX_PRESENT_ID_STRUCT = new VulkanPNextStruct(
            KHRPresentId.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PRESENT_ID_FEATURES_KHR,
            VkPhysicalDevicePresentIdFeaturesKHR.SIZEOF
    );
    @Unique
    private static final VulkanFeature REFLEX_PRESENT_ID_FEATURE = new VulkanFeature(
            REFLEX_PRESENT_ID_STRUCT,
            "presentId",
            VkPhysicalDevicePresentIdFeaturesKHR.PRESENTID
    );

    @Unique
    private static final VulkanPNextStruct REFLEX_PRESENT_ID2_STRUCT = new VulkanPNextStruct(
            KHRPresentId2.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PRESENT_ID_2_FEATURES_KHR,
            VkPhysicalDevicePresentId2FeaturesKHR.SIZEOF
    );
    @Unique
    private static final VulkanFeature REFLEX_PRESENT_ID2_FEATURE = new VulkanFeature(
            REFLEX_PRESENT_ID2_STRUCT,
            "presentId2",
            VkPhysicalDevicePresentId2FeaturesKHR.PRESENTID2
    );

    @Unique
    private static final VulkanPNextStruct REFLEX_AMD_ANTI_LAG_STRUCT = new VulkanPNextStruct(
            AMDAntiLag.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ANTI_LAG_FEATURES_AMD,
            VkPhysicalDeviceAntiLagFeaturesAMD.SIZEOF
    );
    @Unique
    private static final VulkanFeature REFLEX_AMD_ANTI_LAG_FEATURE = new VulkanFeature(
            REFLEX_AMD_ANTI_LAG_STRUCT,
            "antiLag",
            VkPhysicalDeviceAntiLagFeaturesAMD.ANTILAG
    );

    @Unique
    private static final VulkanPNextStruct REFLEX_PRESENT_WAIT_STRUCT = new VulkanPNextStruct(
            KHRPresentWait.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PRESENT_WAIT_FEATURES_KHR,
            VkPhysicalDevicePresentWaitFeaturesKHR.SIZEOF
    );
    @Unique
    private static final VulkanFeature REFLEX_PRESENT_WAIT_FEATURE = new VulkanFeature(
            REFLEX_PRESENT_WAIT_STRUCT,
            "presentWait",
            VkPhysicalDevicePresentWaitFeaturesKHR.PRESENTWAIT
    );

    @Inject(
            method = "createDevice(Ljava/util/Collection;Lcom/mojang/blaze3d/vulkan/VulkanPhysicalDevice;Ljava/util/Set;)Lorg/lwjgl/vulkan/VkDevice;",
            at = @At("HEAD")
    )
    private static void reflex$addLowLatencyExtensions(
            Collection<String> extensions,
            VulkanPhysicalDevice physicalDevice,
            Set<VulkanFeature> features,
            CallbackInfoReturnable<org.lwjgl.vulkan.VkDevice> cir) {
        try {
            boolean nvSelected = false;
            if (physicalDevice.hasDeviceExtension(NVLowLatency2.VK_NV_LOW_LATENCY_2_EXTENSION_NAME)) {
                if (physicalDevice.hasDeviceExtension(KHRPresentId.VK_KHR_PRESENT_ID_EXTENSION_NAME)
                        && reflex$isFeatureSupported(physicalDevice, REFLEX_PRESENT_ID_FEATURE)) {
                    reflex$addUnique(extensions, NVLowLatency2.VK_NV_LOW_LATENCY_2_EXTENSION_NAME);
                    reflex$addUnique(extensions, KHRPresentId.VK_KHR_PRESENT_ID_EXTENSION_NAME);
                    features.add(REFLEX_PRESENT_ID_FEATURE);
                    ReflexClient.LOGGER.info("[Reflex Native] 26.2 Vulkan 请求启用 VK_NV_low_latency2 + VK_KHR_present_id");
                    nvSelected = true;
                } else if (physicalDevice.hasDeviceExtension(KHRPresentId2.VK_KHR_PRESENT_ID_2_EXTENSION_NAME)
                        && reflex$isFeatureSupported(physicalDevice, REFLEX_PRESENT_ID2_FEATURE)) {
                    reflex$addUnique(extensions, NVLowLatency2.VK_NV_LOW_LATENCY_2_EXTENSION_NAME);
                    reflex$addUnique(extensions, KHRPresentId2.VK_KHR_PRESENT_ID_2_EXTENSION_NAME);
                    features.add(REFLEX_PRESENT_ID2_FEATURE);
                    ReflexClient.LOGGER.info("[Reflex Native] 26.2 Vulkan 请求启用 VK_NV_low_latency2 + VK_KHR_present_id2");
                    nvSelected = true;
                }
            }

            if (!nvSelected
                    && physicalDevice.hasDeviceExtension(AMDAntiLag.VK_AMD_ANTI_LAG_EXTENSION_NAME)
                    && reflex$isFeatureSupported(physicalDevice, REFLEX_AMD_ANTI_LAG_FEATURE)) {
                reflex$addUnique(extensions, AMDAntiLag.VK_AMD_ANTI_LAG_EXTENSION_NAME);
                features.add(REFLEX_AMD_ANTI_LAG_FEATURE);
                ReflexClient.LOGGER.info("[Reflex Native] 26.2 Vulkan 请求启用 VK_AMD_anti_lag");
            }

            // 跨厂商通用 VK_KHR_present_wait（供软件模式在固定刷新率 V-Sync 下压低呈现队列深度）
            if (physicalDevice.hasDeviceExtension(KHRPresentId.VK_KHR_PRESENT_ID_EXTENSION_NAME)
                    && physicalDevice.hasDeviceExtension(KHRPresentWait.VK_KHR_PRESENT_WAIT_EXTENSION_NAME)
                    && reflex$isFeatureSupported(physicalDevice, REFLEX_PRESENT_ID_FEATURE)
                    && reflex$isFeatureSupported(physicalDevice, REFLEX_PRESENT_WAIT_FEATURE)) {
                reflex$addUnique(extensions, KHRPresentId.VK_KHR_PRESENT_ID_EXTENSION_NAME);
                reflex$addUnique(extensions, KHRPresentWait.VK_KHR_PRESENT_WAIT_EXTENSION_NAME);
                features.add(REFLEX_PRESENT_ID_FEATURE);
                features.add(REFLEX_PRESENT_WAIT_FEATURE);
                ReflexClient.LOGGER.info("[Reflex Vulkan] 26.2 Vulkan 请求启用 VK_KHR_present_wait");
            }
        } catch (Throwable t) {
            ReflexClient.LOGGER.warn("[Reflex Native] 探测 26.2 Vulkan 低延迟扩展时发生异常，跳过原生扩展注入: {}", t.toString());
        }
    }

    @Unique
    private static void reflex$addUnique(Collection<String> extensions, String name) {
        if (!extensions.contains(name)) {
            extensions.add(name);
        }
    }

    @Unique
    private static boolean reflex$isFeatureSupported(VulkanPhysicalDevice physicalDevice, VulkanFeature feature) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceFeatures2 f2 = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default();
            feature.struct().findOrCreateStructInPNextChain(f2, stack);
            VK11.vkGetPhysicalDeviceFeatures2(physicalDevice.vkPhysicalDevice(), f2);
            return feature.get(f2);
        }
    }
}
*///?}