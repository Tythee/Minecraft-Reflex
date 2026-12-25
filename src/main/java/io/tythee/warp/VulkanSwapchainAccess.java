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

    default void reflex$markOutOfDate(String reason) {
        reflex$markOutOfDate();
    }

    /**
     * 跨线程交换链失效状态桥（由独立异步接收器线程写入，由渲染主线程在 {@code isSuboptimal / acquireNextTexture / destroySwapchain / configure} 消费）：
     * <ul>
     *   <li>异步线程绝不直接改写 RenderPearl {@code VulkanGpuSurface} 的非 volatile 字段，消除跨线程数据竞争；</li>
     *   <li>当窗口最小化导致主线程跳过 {@code configure()} 并直接进入 {@code acquireNextTexture()} 时，
     *       主线程将挂起的 out-of-date 同步转化为 {@code swapchainOutOfDate + eatenException}，
     *       使其遵循原版 RenderPearl 契约抛出可恢复的 {@code SurfaceException}（而非致命 {@code IllegalStateException}）。</li>
     * </ul>
     */
    final class AsyncInvalidation {
        private static final String DEFAULT_REASON = "Async swapchain out of date";

        private volatile boolean suboptimal;
        private volatile boolean outOfDate;
        private volatile String outOfDateReason;

        public void markSuboptimal() {
            this.suboptimal = true;
        }

        public void markOutOfDate(String reason) {
            this.outOfDateReason = (reason != null && !reason.isEmpty()) ? reason : DEFAULT_REASON;
            this.suboptimal = true;
            this.outOfDate = true;
        }

        public boolean isSuboptimalOrOutOfDate() {
            return this.outOfDate || this.suboptimal;
        }

        public boolean isOutOfDate() {
            return this.outOfDate;
        }

        public String consumeOutOfDateForMainAcquire() {
            if (!this.outOfDate) {
                return null;
            }
            String reason = this.outOfDateReason;
            this.outOfDate = false;
            this.suboptimal = false;
            this.outOfDateReason = null;
            return (reason != null && !reason.isEmpty()) ? reason : DEFAULT_REASON;
        }

        public boolean consumeSuboptimalForMainAcquire() {
            if (!this.suboptimal) {
                return false;
            }
            this.suboptimal = false;
            return true;
        }

        public void clear() {
            this.outOfDate = false;
            this.suboptimal = false;
            this.outOfDateReason = null;
        }
    }
}
//?}