package io.tythee.vulkan;

//? if gte_26_2 {
import io.tythee.NativeFrameTimingReport;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;

/**
 * Vulkan 原生厂家抗延迟后端统一接口（仅 26.2+ 编译）。
 */
public interface NativeLatencyBackend {
    /** 后端简短名称（用于日志），如 "NVIDIA Reflex (VK_NV_low_latency2)"。 */
    String name();

    /** F3 面板展示标签，如 "NV Reflex" / "NV Reflex+Boost" / "AMD Anti-Lag 2"。 */
    String displayLabel(boolean boostEnabled, int syncedFpsLimit);

    /** 当前后端是否需要 Vulkan Swapchain（NVIDIA 需要，AMD 仅需 VkDevice）。 */
    boolean requiresVulkanSwapchain();

    /** 当前后端是否已准备好执行原厂休眠与标记。 */
    boolean isReady();

    /** 在 vkCreateSwapchainKHR 前向 createInfo.pNext / flags 注入扩展结构。 */
    void prepareSwapchainCreateInfo(VkSwapchainCreateInfoKHR createInfo, MemoryStack stack);

    /** Swapchain 创建成功后绑定句柄并应用初始模式。 */
    void onSwapchainCreated(long swapchain, boolean enabled, boolean boost, int maxFps);

    /** Swapchain 销毁前解绑并清理关联状态。 */
    void onSwapchainDestroyed(long swapchain);

    /** 同步驱动侧低延迟开关、Boost 与帧率上限。 */
    void updateSleepMode(boolean enabled, boolean boost, int maxFps);

    /** 切片式原生休眠返回值：驱动休眠信号量尚未到达，主线程可先执行输入/Tick 后下轮续等。 */
    long SLICE_PENDING = Long.MIN_VALUE;

    /** 执行原厂帧首休眠，返回实际休眠纳秒数；<0 表示本次未由原厂休眠。 */
    long sleep(long frameId);

    /**
     * 切片式原厂帧首休眠（供 26.4 1:1 Frame Warp 解耦主循环使用）：
     * 支持非阻塞驱动信号量（如 NVIDIA {@code vkLatencySleepNV + vkWaitSemaphores}）的后端按
     * {@code sliceTimeoutNs} 有界等待，超时返回 {@link #SLICE_PENDING} 让主线程刷新键鼠与 20Hz Tick；
     * 同步阻塞式后端（如 AMD {@code vkAntiLagUpdateAMD}）默认直接执行完整 {@link #sleep(long)}。
     */
    default long pollSlicedSleep(long frameId, long sliceTimeoutNs) {
        return sleep(frameId);
    }

    void markInputSample(long frameId);

    void markSimulationStart(long frameId);

    void markSimulationEnd(long frameId);

    void markRenderSubmitStart(long frameId);

    void markRenderSubmitEnd(long frameId);

    void markPresentStart(long frameId);

    void markPresentEnd(long frameId);

    /** 在 vkQueuePresentKHR 前挂载 PresentID 或通知 AMD PRESENT 阶段，返回旧 pNext。 */
    long beforeQueuePresent(VkPresentInfoKHR presentInfo, long currentFrameId, MemoryStack stack);

    /** 在 vkQueuePresentKHR 后恢复 presentInfo.pNext。 */
    void afterQueuePresent(VkPresentInfoKHR presentInfo, long savedPNext);

    /** 26.4 DXGI 呈现路径回调（仅不依赖 VkSwapchain 的后端，如 AMD，响应）。 */
    void onDxgiPresentStart(long currentFrameId);

    /** 拉取最新一帧原厂遥测报告；无新数据或后端无回读接口时返回 null。 */
    NativeFrameTimingReport pollLatestTimingReport();

    /** 设备销毁前释放信号量与原生堆缓冲。 */
    void close(VkDevice device);
}
//?}