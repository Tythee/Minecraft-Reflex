package io.tythee.warp;

//? if gte_26_4 {
/**
 * 由 {@link io.tythee.mixin.VulkanCommandEncoderMixin} 实现的 MC 26.4 Vulkan 提交与信号量访问接口：
 * <ul>
 *   <li>支持解耦主循环纳秒级非阻塞查询 {@code submitSemaphore} 完成进度，以及按短超时做硬件中断唤醒；</li>
 *   <li>保留同步两阶段提交回退接口 {@link #reflex$flushWorldBatchAndWait(long)}（供 DXGI Surface 等非 Vulkan Swapchain 场景使用）。</li>
 * </ul>
 */
public interface VulkanSplitSubmitAccess {
    /** 返回当前编码器底层 Timeline Semaphore 句柄（0 表示不可用）。 */
    long reflex$getSubmitSemaphore();

    /** 返回下一次 {@code submit()} 将要 signal 的 Timeline Semaphore 计数值。 */
    long reflex$getCurrentSubmitIndex();

    /**
     * 纳秒级非阻塞查询 {@code submitSemaphore} 当前 GPU 已完成计数。
     * 若查询失败返回上次缓存的 {@code completedSubmitIndex}。
     */
    long reflex$queryCompletedSubmitIndex();

    /**
     * 在 {@code submitSemaphore} 上以给定超时（纳秒）等待 GPU 达到 {@code targetSubmitIndex}。
     * 返回 {@code true} 表示 GPU 已到达或超过目标值；{@code false} 表示超时或不可用。
     */
    boolean reflex$waitSubmitIndex(long targetSubmitIndex, long timeoutNs);

    /**
     * 同步回退接口：提交当前已录制命令（Batch 1）并在 {@code submitSemaphore} 上阻塞等待其 GPU 完成。
     */
    long reflex$flushWorldBatchAndWait(long timeoutNs);
}
//?}