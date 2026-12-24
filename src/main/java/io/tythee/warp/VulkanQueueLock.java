package io.tythee.warp;

//? if gte_26_3 {
import io.tythee.compat.SuperResolutionBridge;
import org.lwjgl.vulkan.VkQueue;

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;

/**
 * MC 26.4 Vulkan 队列线程互斥锁。
 *
 * <p>Vulkan 规范要求对同一底层 {@code VkQueue} 句柄的 {@code vkQueueSubmit2KHR}、
 * {@code vkQueuePresentKHR} 与 {@code vkQueueWaitIdle} 调用必须外部同步。
 * 在大多数桌面 GPU 上，RenderPearl 的 {@code graphicsQueue} 与 {@code presentQueue}
 * 共用同一队列句柄；本锁仅在提交/呈现 API 调用的微秒级瞬间加锁，绝不在等待信号量或围栏期间持有。</p>
 *
 * <p>与 SuperResolution 协同：当 SuperResolution 安装时，其 {@code MinecraftVulkanQueueSubmitMixin}
 * 在 Reflex {@code @WrapOperation} 内部获取 {@code VulkanQueue.submissionLock(VkQueue)}；
 * 因此所有 Reflex 直接调用 {@code vkQueueSubmit2KHR}/{@code vkQueuePresentKHR} 的共享队列路径
 * 通过 {@link #callWithQueueLock(VkQueue, IntSupplier)} 统一按 {@code VulkanQueueLock -> SR submissionLock}
 * 的严格顺序加锁，彻底杜绝跨 Mod 队列并发与死锁。</p>
 */
public final class VulkanQueueLock {
    private static final ReentrantLock LOCK = new ReentrantLock();

    private VulkanQueueLock() {
    }

    public static void lock() {
        LOCK.lock();
    }

    public static void unlock() {
        LOCK.unlock();
    }

    /**
     * 以与 Mixin 链严格一致的顺序（{@code VulkanQueueLock -> SR submissionLock}）保护对共享
     * {@code VkQueue} 的单次原生 Vulkan 调用。
     */
    public static int callWithQueueLock(VkQueue queue, IntSupplier action) {
        LOCK.lock();
        try {
            Object srLock = SuperResolutionBridge.getVulkanQueueSubmissionLock(queue);
            if (srLock != null) {
                synchronized (srLock) {
                    return action.getAsInt();
                }
            }
            return action.getAsInt();
        } finally {
            LOCK.unlock();
        }
    }
}
//?}