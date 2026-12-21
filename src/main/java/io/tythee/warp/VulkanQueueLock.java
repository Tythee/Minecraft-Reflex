package io.tythee.warp;

//? if gte_26_3 {
import java.util.concurrent.locks.ReentrantLock;

/**
 * MC 26.4 Vulkan 队列线程互斥锁。
 *
 * <p>Vulkan 规范要求对同一底层 {@code VkQueue} 句柄的 {@code vkQueueSubmit2KHR}、
 * {@code vkQueuePresentKHR} 与 {@code vkQueueWaitIdle} 调用必须外部同步。
 * 在大多数桌面 GPU 上，RenderPearl 的 {@code graphicsQueue} 与 {@code presentQueue}
 * 共用同一队列句柄；本锁仅在提交/呈现 API 调用的微秒级瞬间加锁，绝不在等待信号量或围栏期间持有。</p>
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
}
//?}