package io.tythee.mixin;

//? if gte_26_3 {
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import org.lwjgl.vulkan.AMDAntiLag;
import org.lwjgl.vulkan.EXTGlobalPriority;
import org.lwjgl.vulkan.KHRGlobalPriority;
import org.lwjgl.vulkan.KHRPresentId;
import org.lwjgl.vulkan.KHRPresentId2;
import org.lwjgl.vulkan.KHRPresentWait;
import org.lwjgl.vulkan.NVComputeOccupancyPriority;
import org.lwjgl.vulkan.NVLowLatency2;
import org.lwjgl.vulkan.VkPhysicalDeviceAntiLagFeaturesAMD;
import org.lwjgl.vulkan.VkPhysicalDeviceComputeOccupancyPriorityFeaturesNV;
import org.lwjgl.vulkan.VkPhysicalDevicePresentId2FeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDevicePresentIdFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDevicePresentWaitFeaturesKHR;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;

// 26.3+ RenderPearl 可选 Vulkan 特性集注入:
// 把 NVIDIA VK_NV_low_latency2 (+ present_id / present_id2) 与 AMD VK_AMD_anti_lag
// 追加到 VulkanFeatureSets#optionalFeatureSets()，由 RenderPearl 原生框架完成支持度检测、
// 条件互斥与 pNext 结构体链拼接，对不支持的硬件零副作用。
@Mixin(VulkanFeatureSets.class)
public abstract class VulkanFeatureSetsMixin {
    @Unique
    private static final FeatureSet REFLEX_NV_PRESENT_ID = new FeatureSet(
            "Reflex NVIDIA Low Latency 2 (present_id)",
            Set.of(
                    NVLowLatency2.VK_NV_LOW_LATENCY_2_EXTENSION_NAME,
                    KHRPresentId.VK_KHR_PRESENT_ID_EXTENSION_NAME
            ),
            Set.of(
                    new VulkanFeature(
                            new VulkanPNextStruct(VkPhysicalDevicePresentIdFeaturesKHR.class),
                            "presentId"
                    )
            )
    );

    @Unique
    private static final FeatureSet REFLEX_NV_PRESENT_ID2 = new FeatureSet(
            "Reflex NVIDIA Low Latency 2 (present_id2)",
            Set.of(
                    NVLowLatency2.VK_NV_LOW_LATENCY_2_EXTENSION_NAME,
                    KHRPresentId2.VK_KHR_PRESENT_ID_2_EXTENSION_NAME
            ),
            Set.of(
                    new VulkanFeature(
                            new VulkanPNextStruct(VkPhysicalDevicePresentId2FeaturesKHR.class),
                            "presentId2"
                    )
            ),
            phys -> !REFLEX_NV_PRESENT_ID.isSupported(phys)
    );

    @Unique
    private static final FeatureSet REFLEX_AMD_ANTI_LAG = new FeatureSet(
            "Reflex AMD Anti-Lag 2",
            Set.of(AMDAntiLag.VK_AMD_ANTI_LAG_EXTENSION_NAME),
            Set.of(
                    new VulkanFeature(
                            new VulkanPNextStruct(VkPhysicalDeviceAntiLagFeaturesAMD.class),
                            "antiLag"
                    )
            ),
            phys -> !REFLEX_NV_PRESENT_ID.isSupported(phys) && !REFLEX_NV_PRESENT_ID2.isSupported(phys)
    );

    // 跨厂商通用（N/A/I）固定刷新率 V-Sync 低延迟队列深度控制：VK_KHR_present_id + VK_KHR_present_wait
    @Unique
    private static final FeatureSet REFLEX_PRESENT_WAIT = new FeatureSet(
            "Reflex Vulkan Present Wait (V-Sync)",
            Set.of(
                    KHRPresentId.VK_KHR_PRESENT_ID_EXTENSION_NAME,
                    KHRPresentWait.VK_KHR_PRESENT_WAIT_EXTENSION_NAME
            ),
            Set.of(
                    new VulkanFeature(
                            new VulkanPNextStruct(VkPhysicalDevicePresentIdFeaturesKHR.class),
                            "presentId"
                    ),
                    new VulkanFeature(
                            new VulkanPNextStruct(VkPhysicalDevicePresentWaitFeaturesKHR.class),
                            "presentWait"
                    )
            )
    );

    // 跨厂商硬件全局队列优先级：赋予独立异步 Frame Warp 队列高于 3D 图形队列的系统级抢占权重
    @Unique
    private static final FeatureSet REFLEX_GLOBAL_PRIORITY = new FeatureSet(
            "Reflex Vulkan Global Queue Priority (KHR)",
            Set.of(KHRGlobalPriority.VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME),
            Set.of()
    );

    @Unique
    private static final FeatureSet REFLEX_GLOBAL_PRIORITY_EXT = new FeatureSet(
            "Reflex Vulkan Global Queue Priority (EXT)",
            Set.of(EXTGlobalPriority.VK_EXT_GLOBAL_PRIORITY_EXTENSION_NAME),
            Set.of(),
            phys -> !REFLEX_GLOBAL_PRIORITY.isSupported(phys)
    );

    // NVIDIA 硬件 SM 计算占用率优先级：在重度 3D 光影并发执行时为延迟敏感的异步重投影 Compute 优先分配 SM 算力
    @Unique
    private static final FeatureSet REFLEX_NV_COMPUTE_OCCUPANCY_PRIORITY = new FeatureSet(
            "Reflex NVIDIA Compute Occupancy Priority",
            Set.of(NVComputeOccupancyPriority.VK_NV_COMPUTE_OCCUPANCY_PRIORITY_EXTENSION_NAME),
            Set.of(
                    new VulkanFeature(
                            new VulkanPNextStruct(VkPhysicalDeviceComputeOccupancyPriorityFeaturesNV.class),
                            "computeOccupancyPriority"
                    )
            )
    );

    // 原版 optionalFeatureSets() 返回可变 ObjectOpenHashSet；严禁使用 cancellable = true + cir.setReturnValue()，
    // 否则在先于 Iris 等其他 Mod 应用 Mixin 时会提前 areturn，直接跳过对方在同一 RETURN 点的注入。
    @Inject(method = "optionalFeatureSets", at = @At("RETURN"))
    private static void reflex$appendLowLatencyFeatureSets(CallbackInfoReturnable<Set<FeatureSet>> cir) {
        Set<FeatureSet> sets = cir.getReturnValue();
        sets.add(REFLEX_NV_PRESENT_ID);
        sets.add(REFLEX_NV_PRESENT_ID2);
        sets.add(REFLEX_AMD_ANTI_LAG);
        sets.add(REFLEX_PRESENT_WAIT);
        sets.add(REFLEX_GLOBAL_PRIORITY);
        sets.add(REFLEX_GLOBAL_PRIORITY_EXT);
        sets.add(REFLEX_NV_COMPUTE_OCCUPANCY_PRIORITY);
    }
}
//?}