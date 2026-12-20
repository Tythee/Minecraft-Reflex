package io.tythee.warp;

//? if gte_26_4 {
import org.lwjgl.vulkan.VkDevice;

import java.util.concurrent.ConcurrentHashMap;

/**
 * MC 26.4 专用高优先级异步重投影 Vulkan 队列注册表。
 *
 * <p>在 {@code VulkanBackend#createDevice} 创建逻辑设备时，由
 * {@link io.tythee.mixin.VulkanBackendQueueMixin} 在主图形队列族（支持 Graphics + Compute + Present）
 * 额外申请一条独立的最高优先级队列（{@code priority = 1.0f}，主世界渲染队列为 {@code 0.5f}），
 * 并将映射关系按 {@code VkDevice} 原生句柄登记于此。
 * {@link AsyncWarpReceiver} 从此处提取独立 {@code VkQueue} 句柄执行重投影、Blit 与 Present，
 * 与主线程的光影世界渲染在队列层彻底解耦，避免 0.2ms 重投影任务被 13~20ms 的光影帧堵在单队列后方。</p>
 */
public final class VulkanDedicatedQueueRegistry {
    public static final class QueueInfo {
        public final int graphicsFamilyIndex;
        public final int dedicatedQueueIndex;
        public final int maxFamilyQueueCount;

        public QueueInfo(int graphicsFamilyIndex, int dedicatedQueueIndex, int maxFamilyQueueCount) {
            this.graphicsFamilyIndex = graphicsFamilyIndex;
            this.dedicatedQueueIndex = dedicatedQueueIndex;
            this.maxFamilyQueueCount = maxFamilyQueueCount;
        }
    }

    private static final ConcurrentHashMap<Long, QueueInfo> BY_DEVICE = new ConcurrentHashMap<>();

    private VulkanDedicatedQueueRegistry() {
    }

    public static void register(long vkDeviceHandle, int graphicsFamilyIndex, int dedicatedQueueIndex, int maxFamilyQueueCount) {
        if (vkDeviceHandle == 0L || graphicsFamilyIndex < 0 || dedicatedQueueIndex < 0) {
            return;
        }
        BY_DEVICE.put(vkDeviceHandle, new QueueInfo(graphicsFamilyIndex, dedicatedQueueIndex, maxFamilyQueueCount));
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