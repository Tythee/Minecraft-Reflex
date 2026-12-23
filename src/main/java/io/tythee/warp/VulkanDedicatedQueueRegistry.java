package io.tythee.warp;

//? if gte_26_3 {
import org.lwjgl.vulkan.VkDevice;

import java.util.concurrent.ConcurrentHashMap;

/**
 * MC 26.4 专用高优先级异步重投影 Vulkan 队列注册表。
 *
 * <p>在 {@code VulkanBackend#createDevice} 创建逻辑设备时，由
 * {@link io.tythee.mixin.VulkanBackendQueueMixin} 按硬件能力分级预留独立高优先级队列
 * （{@code priority = 1.0f}）：
 * <ol>
 *   <li>优先选择支持呈现的独立硬件异步计算队列族（{@code !GRAPHICS && COMPUTE}，如 NVIDIA ACE / AMD Async Compute），
 *       在硬件调度器层与主线程 3D 光影渲染彻底并行，消除重度光影帧对异步重投影的 20~25ms GPU 抢占阻塞；</li>
 *   <li>若硬件无支持呈现的独立计算队列族，自动回退为主图形队列族的独立高优先级队列；</li>
 *   <li>若仅提供单队列，则无缝回退共享图形队列。</li>
 * </ol>
 * </p>
 */
public final class VulkanDedicatedQueueRegistry {
    public static final class QueueInfo {
        public final int graphicsFamilyIndex;
        public final int warpFamilyIndex;
        public final int dedicatedQueueIndex;
        public final int maxFamilyQueueCount;
        public final boolean asyncComputeFamily;
        /** 实际生效的 VkQueueGlobalPriority 值（256=MEDIUM, 512=HIGH, 1024=REALTIME；0 表示未显式指定）。 */
        public final int globalPriority;

        public QueueInfo(int graphicsFamilyIndex, int dedicatedQueueIndex, int maxFamilyQueueCount) {
            this(graphicsFamilyIndex, graphicsFamilyIndex, dedicatedQueueIndex, maxFamilyQueueCount, false, 0);
        }

        public QueueInfo(
                int graphicsFamilyIndex,
                int warpFamilyIndex,
                int dedicatedQueueIndex,
                int maxFamilyQueueCount,
                boolean asyncComputeFamily) {
            this(graphicsFamilyIndex, warpFamilyIndex, dedicatedQueueIndex, maxFamilyQueueCount, asyncComputeFamily, 0);
        }

        public QueueInfo(
                int graphicsFamilyIndex,
                int warpFamilyIndex,
                int dedicatedQueueIndex,
                int maxFamilyQueueCount,
                boolean asyncComputeFamily,
                int globalPriority) {
            this.graphicsFamilyIndex = graphicsFamilyIndex;
            this.warpFamilyIndex = warpFamilyIndex;
            this.dedicatedQueueIndex = dedicatedQueueIndex;
            this.maxFamilyQueueCount = maxFamilyQueueCount;
            this.asyncComputeFamily = asyncComputeFamily && (warpFamilyIndex != graphicsFamilyIndex);
            this.globalPriority = globalPriority;
        }

        public boolean isAsyncComputeFamily() {
            return asyncComputeFamily && warpFamilyIndex != graphicsFamilyIndex;
        }

        public String globalPriorityName() {
            switch (globalPriority) {
                case 1024: return "REALTIME";
                case 512: return "HIGH";
                case 256: return "MEDIUM";
                case 128: return "LOW";
                default: return "default";
            }
        }
    }

    private static final ConcurrentHashMap<Long, QueueInfo> BY_DEVICE = new ConcurrentHashMap<>();

    private VulkanDedicatedQueueRegistry() {
    }

    public static void register(long vkDeviceHandle, int graphicsFamilyIndex, int dedicatedQueueIndex, int maxFamilyQueueCount) {
        register(vkDeviceHandle, graphicsFamilyIndex, graphicsFamilyIndex, dedicatedQueueIndex, maxFamilyQueueCount, false, 0);
    }

    public static void register(
            long vkDeviceHandle,
            int graphicsFamilyIndex,
            int warpFamilyIndex,
            int dedicatedQueueIndex,
            int maxFamilyQueueCount,
            boolean asyncComputeFamily) {
        register(vkDeviceHandle, graphicsFamilyIndex, warpFamilyIndex, dedicatedQueueIndex, maxFamilyQueueCount, asyncComputeFamily, 0);
    }

    public static void register(
            long vkDeviceHandle,
            int graphicsFamilyIndex,
            int warpFamilyIndex,
            int dedicatedQueueIndex,
            int maxFamilyQueueCount,
            boolean asyncComputeFamily,
            int globalPriority) {
        if (vkDeviceHandle == 0L || graphicsFamilyIndex < 0 || warpFamilyIndex < 0 || dedicatedQueueIndex < 0) {
            return;
        }
        BY_DEVICE.put(vkDeviceHandle, new QueueInfo(
                graphicsFamilyIndex, warpFamilyIndex, dedicatedQueueIndex, maxFamilyQueueCount, asyncComputeFamily, globalPriority));
    }

    public static QueueInfo get(VkDevice vkDevice) {
        if (vkDevice == null) {
            return null;
        }
        return getByHandle(vkDevice.address());
    }

    public static QueueInfo getByHandle(long vkDeviceHandle) {
        if (vkDeviceHandle == 0L) {
            return null;
        }
        return BY_DEVICE.get(vkDeviceHandle);
    }

    public static void unregister(VkDevice vkDevice) {
        if (vkDevice != null) {
            unregisterByHandle(vkDevice.address());
        }
    }

    public static void unregisterByHandle(long vkDeviceHandle) {
        if (vkDeviceHandle != 0L) {
            BY_DEVICE.remove(vkDeviceHandle);
        }
    }
}
//?}