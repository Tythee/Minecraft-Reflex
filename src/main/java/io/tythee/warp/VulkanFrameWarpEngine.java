package io.tythee.warp;

//? if gte_26_3 {
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import io.tythee.ReflexClient;
import org.joml.Matrix4fc;
import org.joml.Vector3fc;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * MC 26.4 RenderPearl Vulkan 软件 Frame Warp 计算管线引擎。
 *
 * <p>职责：
 * <ul>
 *   <li>使用 LWJGL Shaderc 在首次启用时将 6 个 GLSL 450 Compute Shader 编译为 SPIR-V 并创建 Vulkan Compute Pipeline；</li>
 *   <li>管理帧内快照纹理（{@code snapColor / snapDepth / snapHandMask / snapHud}）、6DoF Reversed-Z 原子深度缓冲、
 *       深度感知 Push-Pull 金字塔、输出存储纹理（{@code warpOutStorage}）及上屏/截图辅助目标；</li>
 *   <li>维护独立的 {@link TextureTarget}（{@code hudTarget}）用于原版手部与 2D HUD 分离渲染；</li>
 *   <li>通过 {@link WarpComputeRecorder} 与 {@link AsyncWarpReceiver} 共享 UBO 编码、描述符绑定与计算 Pass 录制。</li>
 * </ul>
 * </p>
 */
public final class VulkanFrameWarpEngine {
    public static final VulkanFrameWarpEngine INSTANCE = new VulkanFrameWarpEngine();

    private static final int WORKGROUP_SIZE = WarpComputeRecorder.WORKGROUP_SIZE;
    private static final int CAPTURE_RING_SIZE = 16;
    private static final int WARP_RING_SIZE = 4;
    /** 半分辨率深度优先 JFA（Jump Flooding Algorithm）：双乒乓种子缓冲（RG32_UINT）；1440p 及以下 6 轮（32→1 覆盖 252px 洞宽），4K 8 轮（64→1+1 覆盖 512px 洞宽），均为偶数轮收敛回 A。 */
    static final int JFA_PINGPONG_COUNT = 2;
    static final int[] JFA_STEPS_HALF_STD = {32, 16, 8, 4, 2, 1};
    static final int[] JFA_STEPS_HALF_4K  = {64, 32, 16, 8, 4, 2, 1, 1};
    static final long HOLE_INDIRECT_BYTES = 128L;
    private static final int UBO_STRIDE_BYTES = WarpComputeRecorder.UBO_STRIDE_BYTES;
    private static final int UBO_USED_BYTES = WarpComputeRecorder.UBO_USED_BYTES;
    private static final int SNAP_SLOT_COUNT = FrameMailbox.SLOT_COUNT;
    static final int TEMPORAL_SLOT_COUNT = 2;

    private VulkanDevice device = null;
    private VkDevice vkDevice = null;
    private long vma = 0L;

    private boolean pipelinesReady = false;
    private boolean faulted = false;
    private volatile long overscanOomMinFailedPixels = Long.MAX_VALUE;
    private volatile boolean warpOutputValid = false;
    private volatile boolean warpOutputFlippedY = false;
    private volatile boolean warpOutputSwizzledBgra = false;

    // 静态 Vulkan 对象（设备生命周期）
    private long linearSampler = VK10.VK_NULL_HANDLE;
    private long nearestSampler = VK10.VK_NULL_HANDLE;
    private long captureSetLayout = VK10.VK_NULL_HANDLE;
    private long capturePipelineLayout = VK10.VK_NULL_HANDLE;
    private long capturePipeline = VK10.VK_NULL_HANDLE;
    private long srRawCapturePipeline = VK10.VK_NULL_HANDLE;
    private long srGuidedCapturePipeline = VK10.VK_NULL_HANDLE;
    private long warpSetLayout = VK10.VK_NULL_HANDLE;
    private long warpPipelineLayout = VK10.VK_NULL_HANDLE;
    private long splatPipeline = VK10.VK_NULL_HANDLE;
    private long warpInitPipeline = VK10.VK_NULL_HANDLE;
    private long compositePipeline = VK10.VK_NULL_HANDLE;
    private long silhouetteAaPipeline = VK10.VK_NULL_HANDLE;
    private long jfaSetLayout = VK10.VK_NULL_HANDLE;
    private long jfaPipelineLayout = VK10.VK_NULL_HANDLE;
    private long jfaStepPipeline = VK10.VK_NULL_HANDLE;
    private long unflipSetLayout = VK10.VK_NULL_HANDLE;
    private long unflipPipelineLayout = VK10.VK_NULL_HANDLE;
    private long unflipPipeline = VK10.VK_NULL_HANDLE;
    private long descriptorPool = VK10.VK_NULL_HANDLE;
    private final long[] captureSets = new long[CAPTURE_RING_SIZE];
    private final long[] warpSets = new long[WARP_RING_SIZE];
    private final long[] jfaStepSets = new long[JFA_PINGPONG_COUNT];
    private long unflipSet = VK10.VK_NULL_HANDLE;
    private int captureRingCursor = 0;
    private int warpRingCursor = 0;

    // 持久映射的 Host-Visible UBO 环形缓冲
    private long paramsUboBuffer = VK10.VK_NULL_HANDLE;
    private long paramsUboAlloc = VK10.VK_NULL_HANDLE;
    private long paramsUboMappedAddr = 0L;

    // 分辨率相关资源（4 槽环形快照 + 深度感知 Push-Pull 金字塔）
    // srcWidth/srcHeight = 世界快照分辨率（开启超视场时大于显示分辨率）；dstWidth/dstHeight = 最终输出/HUD/金字塔分辨率
    private int srcWidth = 0;
    private int srcHeight = 0;
    private int dstWidth = 0;
    private int dstHeight = 0;
    private int curSnapSlot = 0;
    private final long[] snapColorImages = new long[SNAP_SLOT_COUNT];
    private final long[] snapColorAllocs = new long[SNAP_SLOT_COUNT];
    private final long[] snapColorViews = new long[SNAP_SLOT_COUNT];

    private final long[] snapDepthImages = new long[SNAP_SLOT_COUNT];
    private final long[] snapDepthAllocs = new long[SNAP_SLOT_COUNT];
    private final long[] snapDepthViews = new long[SNAP_SLOT_COUNT];

    private final long[] snapHandMaskImages = new long[SNAP_SLOT_COUNT];
    private final long[] snapHandMaskAllocs = new long[SNAP_SLOT_COUNT];
    private final long[] snapHandMaskViews = new long[SNAP_SLOT_COUNT];

    private final long[] snapHudImages = new long[SNAP_SLOT_COUNT];
    private final long[] snapHudAllocs = new long[SNAP_SLOT_COUNT];
    private final long[] snapHudViews = new long[SNAP_SLOT_COUNT];

    // SuperResolution 缩放深度颜色引导联合双边上采样暂存（仅在开启 SR 缩放渲染时按需懒分配，仅图形队列使用）
    private int srRawWidth = 0;
    private int srRawHeight = 0;
    private long srRawDepthImage = VK10.VK_NULL_HANDLE;
    private long srRawDepthAlloc = 0L;
    private long srRawDepthView = VK10.VK_NULL_HANDLE;
    private long srRawHandImage = VK10.VK_NULL_HANDLE;
    private long srRawHandAlloc = 0L;
    private long srRawHandView = VK10.VK_NULL_HANDLE;

    private int jfaWidth = 0;
    private int jfaHeight = 0;
    private final long[] jfaSeedImages = new long[JFA_PINGPONG_COUNT];
    private final long[] jfaSeedAllocs = new long[JFA_PINGPONG_COUNT];
    private final long[] jfaSeedViews = new long[JFA_PINGPONG_COUNT];
    private long jfaBarrierImage = VK10.VK_NULL_HANDLE;
    private long jfaBarrierAlloc = 0L;
    private long jfaBarrierView = VK10.VK_NULL_HANDLE;

    private long warpOutStorageImage = VK10.VK_NULL_HANDLE;
    private long warpOutStorageAlloc = VK10.VK_NULL_HANDLE;
    private long warpOutStorageView = VK10.VK_NULL_HANDLE;

    // 极线定向背景外推与镜像用的全分辨率洁净世界色缓冲（RGBA8_UNORM，正向无 HUD/无手部：a=1.0 当前实体, 0.75 历史实体, 0.50 天空, 0.25 离屏边缘, 0.0 空洞/手部）
    private long cleanWorldImage = VK10.VK_NULL_HANDLE;
    private long cleanWorldAlloc = 0L;
    private long cleanWorldView = VK10.VK_NULL_HANDLE;

    // 空洞时域淡入双槽乒乓缓冲（RGBA8_UNORM，正向无 HUD：rgb=世界色，a=1.0 活动空洞 / (0..0.92] 淡入剩余权重 / 0.0 有效几何）
    private final long[] temporalImages = new long[TEMPORAL_SLOT_COUNT];
    private final long[] temporalAllocs = new long[TEMPORAL_SLOT_COUNT];
    private final long[] temporalViews = new long[TEMPORAL_SLOT_COUNT];

    private long depthAtomicBuffer = VK10.VK_NULL_HANDLE;
    private long depthAtomicAlloc = VK10.VK_NULL_HANDLE;
    private long histDepthAtomicBuffer = VK10.VK_NULL_HANDLE;
    private long histDepthAtomicAlloc = VK10.VK_NULL_HANDLE;
    private long holeIndirectBuffer = VK10.VK_NULL_HANDLE;
    private long holeIndirectAlloc = VK10.VK_NULL_HANDLE;
    private long depthAtomicBytes = 0L;

    private GpuTexture warpOutPresentTexture = null;
    private GpuTextureView warpOutPresentView = null;
    private TextureTarget hudTarget = null;
    private TextureTarget screenshotTarget = null;

    private static final class ExternalDepthViewEntry {
        final WeakReference<VulkanGpuTexture> textureRef;
        final long vkImage;
        final int vkFormat;
        final long vkImageView;

        ExternalDepthViewEntry(VulkanGpuTexture tex, long vkImage, int vkFormat, long vkImageView) {
            this.textureRef = new WeakReference<>(tex);
            this.vkImage = vkImage;
            this.vkFormat = vkFormat;
            this.vkImageView = vkImageView;
        }
    }

    // 外部深度纹理（含 Iris depthtex1/2）的临时 ImageView 缓存：
    // 按 (纹理对象引用, vkImage, vkFormat) 绑定，避免驱动复用同一 VkImage 句柄导致悬空视图误命中；
    // 已关闭或被 GC 的纹理视图先迁入待销毁队列，待分辨率重建或积压上限时统一安全销毁，热路径零 waitIdle 停顿。
    private final List<ExternalDepthViewEntry> externalDepthViewCache = new ArrayList<>();
    private final List<Long> retiredExternalDepthViews = new ArrayList<>();

    private VulkanFrameWarpEngine() {
    }

    public synchronized void onDeviceCreated(VulkanDevice vulkanDevice) {
        if (vulkanDevice == null) {
            return;
        }
        if (this.device != null && this.device != vulkanDevice) {
            destroyAllResources(false);
        }
        this.device = vulkanDevice;
        this.vkDevice = vulkanDevice.vkDevice();
        this.vma = vulkanDevice.vma();
        this.faulted = false;
        this.overscanOomMinFailedPixels = Long.MAX_VALUE;
        this.warpOutputValid = false;
        this.warpOutputFlippedY = false;
        this.warpOutputSwizzledBgra = false;
        FrameWarpState.INSTANCE.clearFault();
        FrameWarpState.INSTANCE.setEngineReady(false);
    }

    public synchronized void onDeviceDestroyed(VulkanDevice vulkanDevice) {
        if (this.device == null || (vulkanDevice != null && this.device != vulkanDevice)) {
            return;
        }
        AsyncWarpReceiver.INSTANCE.shutdown();
        destroyAllResources(true);
        FrameWarpController.INSTANCE.releaseResources();
        VulkanDedicatedQueueRegistry.unregister(this.vkDevice);
        this.device = null;
        this.vkDevice = null;
        this.vma = 0L;
        FrameWarpState.INSTANCE.setEngineReady(false);
    }

    public boolean isAvailable() {
        return device != null && vkDevice != null && vma != 0L && !faulted;
    }

    /** 判断指定超视场像素总量是否已触发过显存分配失败（用户调低超视场百分比或分辨率后自动放行重试）。 */
    public boolean isOverscanSizeBlockedByOom(int worldW, int worldH) {
        long pixels = (long) worldW * (long) worldH;
        return pixels >= overscanOomMinFailedPixels;
    }

    public void resetOverscanOomFlag() {
        overscanOomMinFailedPixels = Long.MAX_VALUE;
        FrameWarpState.INSTANCE.clearOverscanOomDegraded();
    }

    public boolean hasResolutionResources() {
        return srcWidth > 0 || dstWidth > 0
                || hudTarget != null || screenshotTarget != null
                || warpOutStorageImage != VK10.VK_NULL_HANDLE
                || warpOutPresentTexture != null;
    }

    /**
     * 当用户热切换关闭 Frame Warp（OFF）时释放分辨率级显存缓冲（4 槽快照、金字塔、HUD/截图目标），
     * 同时保留轻量级已编译 Compute Pipeline，重新开启时无需再次调用 Shaderc 编译着色器。
     */
    public synchronized void releaseResolutionResources() {
        if (!hasResolutionResources()) {
            return;
        }
        AsyncWarpReceiver.INSTANCE.pauseAndDrain();
        if (device != null) {
            try {
                device.graphicsQueue().waitIdle();
            } catch (Throwable ignored) {
            }
        }
        if (hudTarget != null) {
            try { hudTarget.destroyBuffers(); } catch (Throwable ignored) {}
            hudTarget = null;
        }
        if (screenshotTarget != null) {
            try { screenshotTarget.destroyBuffers(); } catch (Throwable ignored) {}
            screenshotTarget = null;
        }
        destroyResolutionResources();
        this.overscanOomMinFailedPixels = Long.MAX_VALUE;
        FrameWarpState.INSTANCE.clearOverscanOomDegraded();
        FrameWarpState.INSTANCE.setEngineReady(false);
        ReflexClient.LOGGER.info("[Reflex FrameWarp] 已释放分辨率级显存缓冲（保留已编译计算管线）");
    }

    public boolean hasValidWarpOutput() {
        return isAvailable() && pipelinesReady && warpOutputValid
                && dstWidth > 0 && dstHeight > 0
                && warpOutStorageImage != VK10.VK_NULL_HANDLE;
    }

    void markWarpOutputValid() {
        markWarpOutputValid(false, false);
    }

    void markWarpOutputValid(boolean flippedY, boolean swizzledBgra) {
        this.warpOutputFlippedY = flippedY;
        this.warpOutputSwizzledBgra = swizzledBgra;
        this.warpOutputValid = true;
    }

    public boolean isReadyForAsync() {
        return isAvailable() && pipelinesReady && srcWidth > 0 && srcHeight > 0 && dstWidth > 0 && dstHeight > 0
                && warpOutStorageImage != VK10.VK_NULL_HANDLE
                && cleanWorldView != VK10.VK_NULL_HANDLE
                && temporalViews[0] != VK10.VK_NULL_HANDLE
                && temporalViews[1] != VK10.VK_NULL_HANDLE
                && depthAtomicBuffer != VK10.VK_NULL_HANDLE
                && holeIndirectBuffer != VK10.VK_NULL_HANDLE
                && jfaWidth > 0 && jfaHeight > 0
                && jfaSeedViews[0] != VK10.VK_NULL_HANDLE
                && jfaSeedViews[1] != VK10.VK_NULL_HANDLE
                && jfaBarrierView != VK10.VK_NULL_HANDLE;
    }

    VulkanDevice getVulkanDevice() { return device; }
    int getSrcWidth() { return srcWidth; }
    int getSrcHeight() { return srcHeight; }
    int getDstWidth() { return dstWidth; }
    int getDstHeight() { return dstHeight; }
    int getResWidth() { return dstWidth; }
    int getResHeight() { return dstHeight; }
    long getLinearSampler() { return linearSampler; }
    long getNearestSampler() { return nearestSampler; }
    long getWarpSetLayout() { return warpSetLayout; }
    long getWarpPipelineLayout() { return warpPipelineLayout; }
    long getSplatPipeline() { return splatPipeline; }
    long getWarpInitPipeline() { return warpInitPipeline; }
    long getCompositePipeline() { return compositePipeline; }
    long getSilhouetteAaPipeline() { return silhouetteAaPipeline; }
    long getJfaPipelineLayout() { return jfaPipelineLayout; }
    long getJfaStepPipeline() { return jfaStepPipeline; }
    int getJfaWidth() { return jfaWidth; }
    int getJfaHeight() { return jfaHeight; }
    long getJfaSeedView(int slot) { return jfaSeedViews[slot & 1]; }
    long getJfaBarrierView() { return jfaBarrierView; }
    long getJfaStepSet(int passIndex) { return jfaStepSets[passIndex & 1]; }
    long getSnapColorView(int slot) { return snapColorViews[slot]; }
    long getSnapDepthView(int slot) { return snapDepthViews[slot]; }
    long getSnapHandMaskView(int slot) { return snapHandMaskViews[slot]; }
    long getSnapHudView(int slot) { return snapHudViews[slot]; }
    long getWarpOutStorageImage() { return warpOutStorageImage; }
    long getWarpOutStorageView() { return warpOutStorageView; }
    long getCleanWorldView() { return cleanWorldView; }
    long getTemporalView(int slot) { return temporalViews[slot & 1]; }
    long getDepthAtomicBuffer() { return depthAtomicBuffer; }
    long getHistDepthAtomicBuffer() { return histDepthAtomicBuffer; }
    long getHoleIndirectBuffer() { return holeIndirectBuffer; }
    long getDepthAtomicBytes() { return depthAtomicBytes; }

    /**
     * 懒初始化计算管线及匹配指定分辨率的 GPU 资源（非超视场快捷重载）。
     */
    public synchronized boolean ensureReady(VulkanCommandEncoder encoder, int width, int height) {
        return ensureReady(encoder, width, height, width, height);
    }

    /**
     * 懒初始化计算管线及匹配指定世界源分辨率（{@code worldSrcW × worldSrcH}）与显示输出分辨率（{@code outputDstW × outputDstH}）的 GPU 资源。
     */
    public synchronized boolean ensureReady(
            VulkanCommandEncoder encoder, int worldSrcW, int worldSrcH, int outputDstW, int outputDstH) {
        if (!isAvailable() || encoder == null || worldSrcW <= 0 || worldSrcH <= 0 || outputDstW <= 0 || outputDstH <= 0) {
            return false;
        }
        try {
            if (!pipelinesReady) {
                createStaticResources();
                pipelinesReady = true;
                ReflexClient.LOGGER.info("[Reflex FrameWarp] Vulkan Compute 管线编译与初始化完成 (3DoF/6DoF + 超视场 + Iris 深度适配)");
            }
            if (srcWidth != worldSrcW || srcHeight != worldSrcH
                    || dstWidth != outputDstW || dstHeight != outputDstH
                    || warpOutPresentView == null) {
                boolean isOverscanRequest = (worldSrcW > outputDstW || worldSrcH > outputDstH);
                try {
                    recreateResolutionResources(encoder, worldSrcW, worldSrcH, outputDstW, outputDstH);
                    if (isOverscanRequest) {
                        FrameWarpState.INSTANCE.clearOverscanOomDegraded();
                    }
                } catch (Throwable allocErr) {
                    if (isOverscanRequest) {
                        // 超视场显存不足时仅降级关闭超视场并回落名义分辨率，不整套熔断 Frame Warp
                        try {
                            destroyResolutionResources();
                        } catch (Throwable ignored) {
                        }
                        long failedPx = (long) worldSrcW * (long) worldSrcH;
                        if (failedPx < overscanOomMinFailedPixels) {
                            overscanOomMinFailedPixels = failedPx;
                        }
                        FrameWarpState.INSTANCE.setOverscanOomDegraded(worldSrcW, worldSrcH);
                        ReflexClient.LOGGER.warn(
                                "[Reflex FrameWarp] 超视场资源分配失败 ({}x{} -> {}x{}): {}，已自动降级回名义分辨率（调低超视场比例后可自动重试）",
                                worldSrcW, worldSrcH, outputDstW, outputDstH, allocErr.toString());
                        return false;
                    }
                    throw allocErr;
                }
            }
            FrameWarpState.INSTANCE.setEngineReady(true);
            return true;
        } catch (Throwable t) {
            tripFault("init:" + t.getClass().getSimpleName(), t);
            return false;
        }
    }

    public synchronized TextureTarget getOrCreateHudTarget(int width, int height) {
        if (!isAvailable() || width <= 0 || height <= 0) {
            return null;
        }
        if (hudTarget == null) {
            hudTarget = new TextureTarget("reflex_warp_hud", width, height, GpuFormat.RGBA8_UNORM, GpuFormat.D32_FLOAT);
        } else if (hudTarget.width != width || hudTarget.height != height) {
            hudTarget.resize(width, height);
        }
        return hudTarget;
    }

    public TextureTarget getHudTarget() {
        return hudTarget;
    }

    /**
     * 录制世界深度快照与手部掩码计算。
     *
     * @param mode 0 = 原版世界深度（清零手部掩码）；1 = Iris 世界深度 + depthtex1/2 差分手部掩码；2 = 原版 render3dHud 手部掩码叠加
     */
    public synchronized boolean recordCaptureDepthAndMask(
            VulkanCommandEncoder encoder,
            GpuTexture mainDepth,
            GpuTexture irisNoTransDepth,
            GpuTexture irisNoHandDepth,
            int mode,
            int targetSlot) {
        int dw = (mainDepth != null) ? mainDepth.getWidth(0) : 0;
        int dh = (mainDepth != null) ? mainDepth.getHeight(0) : 0;
        return recordCaptureDepthAndMask(
                encoder, mainDepth, irisNoTransDepth, irisNoHandDepth,
                mode, targetSlot, 0, 0, dw, dh);
    }

    /**
     * 录制世界深度快照与手部掩码计算（支持 SuperResolution {@code shader_compat} 缩放深度子区域重映射）。
     *
     * @param mode    0 = 原版世界深度（清零手部掩码）；1 = Iris 世界深度 + depthtex1/2 差分手部掩码；2 = 原版 render3dHud 手部掩码叠加
     * @param depthRx 有效深度子区域左上角 X（1:1 时为 0）
     * @param depthRy 有效深度子区域左上角 Y（1:1 时为 0）
     * @param depthRw 有效深度子区域宽（1:1 时等于 {@code srcWidth}）
     * @param depthRh 有效深度子区域高（1:1 时等于 {@code srcHeight}）
     */
    public synchronized boolean recordCaptureDepthAndMask(
            VulkanCommandEncoder encoder,
            GpuTexture mainDepth,
            GpuTexture irisNoTransDepth,
            GpuTexture irisNoHandDepth,
            int mode,
            int targetSlot,
            int depthRx,
            int depthRy,
            int depthRw,
            int depthRh) {
        int slot = (targetSlot >= 0 && targetSlot < SNAP_SLOT_COUNT) ? targetSlot : curSnapSlot;
        if (!pipelinesReady || faulted || encoder == null || !(mainDepth instanceof VulkanGpuTexture)) {
            return false;
        }
        int mainDepthW = mainDepth.getWidth(0);
        int mainDepthH = mainDepth.getHeight(0);
        if (depthRx < 0 || depthRy < 0 || depthRw <= 0 || depthRh <= 0
                || (long) depthRx + (long) depthRw > mainDepthW
                || (long) depthRy + (long) depthRh > mainDepthH) {
            return false;
        }
        boolean scaledDepthRegion = (depthRx != 0 || depthRy != 0 || depthRw != srcWidth || depthRh != srcHeight);
        try {
            VulkanGpuTexture mainDepthVk = (VulkanGpuTexture) mainDepth;
            long mainDepthView = getOrCreateDepthImageView(mainDepthVk);

            long irisNoTransView = mainDepthView;
            long irisNoHandView = mainDepthView;
            int effectiveMode = mode;
            if (mode == 1) {
                if (irisNoTransDepth instanceof VulkanGpuTexture && irisNoHandDepth instanceof VulkanGpuTexture
                        && (long) depthRx + (long) depthRw <= irisNoTransDepth.getWidth(0)
                        && (long) depthRy + (long) depthRh <= irisNoTransDepth.getHeight(0)
                        && (long) depthRx + (long) depthRw <= irisNoHandDepth.getWidth(0)
                        && (long) depthRy + (long) depthRh <= irisNoHandDepth.getHeight(0)) {
                    irisNoTransView = getOrCreateDepthImageView((VulkanGpuTexture) irisNoTransDepth);
                    irisNoHandView = getOrCreateDepthImageView((VulkanGpuTexture) irisNoHandDepth);
                } else {
                    effectiveMode = 0;
                }
            }

            long set = captureSets[captureRingCursor];
            captureRingCursor = (captureRingCursor + 1) % CAPTURE_RING_SIZE;

            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkDescriptorImageInfo.Buffer imgInfos = VkDescriptorImageInfo.calloc(5, stack);
                imgInfos.get(0).sampler(nearestSampler).imageView(mainDepthView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(1).sampler(nearestSampler).imageView(irisNoTransView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(2).sampler(nearestSampler).imageView(irisNoHandView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(3).sampler(VK10.VK_NULL_HANDLE).imageView(snapDepthViews[slot]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(4).sampler(VK10.VK_NULL_HANDLE).imageView(snapHandMaskViews[slot]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

                VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(5, stack);
                for (int i = 0; i < 3; i++) {
                    writes.get(i)
                            .sType$Default()
                            .dstSet(set)
                            .dstBinding(i)
                            .descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(i), 1));
                }
                for (int i = 3; i < 5; i++) {
                    writes.get(i)
                            .sType$Default()
                            .dstSet(set)
                            .dstBinding(i)
                            .descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                            .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(i), 1));
                }
                VK10.vkUpdateDescriptorSets(vkDevice, writes, null);

                VkCommandBuffer cb = encoder.allocateAndBeginTransientCommandBuffer();
                VulkanCommandEncoder.memoryBarrier(cb, stack);

                VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, capturePipeline);
                VK10.vkCmdBindDescriptorSets(
                        cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, capturePipelineLayout,
                        0, stack.longs(set), null);
                int flags = scaledDepthRegion ? 1 : 0;
                IntBuffer pc = stack.ints(
                        srcWidth, srcHeight, effectiveMode, flags,
                        depthRx, depthRy, depthRw, depthRh);
                VK10.vkCmdPushConstants(cb, capturePipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
                VK10.vkCmdDispatch(cb, divUp(srcWidth, WORKGROUP_SIZE), divUp(srcHeight, WORKGROUP_SIZE), 1);

                VulkanCommandEncoder.memoryBarrier(cb, stack);
                checkVk(VK12.vkEndCommandBuffer(cb), "vkEndCommandBuffer(capture)");
                encoder.execute(cb);
            }
            return true;
        } catch (Throwable t) {
            tripFault("capture:" + t.getClass().getSimpleName(), t);
            return false;
        }
    }

    /**
     * SuperResolution 缩放深度 Step A（{@code onAfterLevelRender}）：
     * 以原始低分辨率 {@code (depthRw, depthRh)} 紧凑提取世界深度与 Iris 手部标记至暂存缓冲，
     * 待 {@link #recordCaptureWorldColor} 捕获高分超分世界色后由 {@link #recordUpsampleSrDepthAndMask} 完成颜色引导联合双边上采样。
     */
    public synchronized boolean recordCaptureSrRawDepth(
            VulkanCommandEncoder encoder,
            GpuTexture mainDepth,
            GpuTexture irisNoTransDepth,
            GpuTexture irisNoHandDepth,
            int mode,
            int targetSlot,
            int depthRx,
            int depthRy,
            int depthRw,
            int depthRh) {
        int slot = (targetSlot >= 0 && targetSlot < SNAP_SLOT_COUNT) ? targetSlot : curSnapSlot;
        if (!pipelinesReady || faulted || encoder == null || !(mainDepth instanceof VulkanGpuTexture)
                || srRawCapturePipeline == VK10.VK_NULL_HANDLE) {
            return false;
        }
        int mainDepthW = mainDepth.getWidth(0);
        int mainDepthH = mainDepth.getHeight(0);
        if (depthRx < 0 || depthRy < 0 || depthRw <= 0 || depthRh <= 0
                || (long) depthRx + (long) depthRw > mainDepthW
                || (long) depthRy + (long) depthRh > mainDepthH) {
            return false;
        }
        try {
            if (!ensureSrRawResources(encoder, depthRw, depthRh)) {
                return false;
            }
            VulkanGpuTexture mainDepthVk = (VulkanGpuTexture) mainDepth;
            long mainDepthView = getOrCreateDepthImageView(mainDepthVk);

            long irisNoTransView = mainDepthView;
            long irisNoHandView = mainDepthView;
            int effectiveMode = mode;
            if (mode == 1) {
                if (irisNoTransDepth instanceof VulkanGpuTexture && irisNoHandDepth instanceof VulkanGpuTexture
                        && (long) depthRx + (long) depthRw <= irisNoTransDepth.getWidth(0)
                        && (long) depthRy + (long) depthRh <= irisNoTransDepth.getHeight(0)
                        && (long) depthRx + (long) depthRw <= irisNoHandDepth.getWidth(0)
                        && (long) depthRy + (long) depthRh <= irisNoHandDepth.getHeight(0)) {
                    irisNoTransView = getOrCreateDepthImageView((VulkanGpuTexture) irisNoTransDepth);
                    irisNoHandView = getOrCreateDepthImageView((VulkanGpuTexture) irisNoHandDepth);
                } else {
                    effectiveMode = 0;
                }
            }

            long set = captureSets[captureRingCursor];
            captureRingCursor = (captureRingCursor + 1) % CAPTURE_RING_SIZE;

            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkDescriptorImageInfo.Buffer imgInfos = VkDescriptorImageInfo.calloc(5, stack);
                imgInfos.get(0).sampler(nearestSampler).imageView(mainDepthView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(1).sampler(nearestSampler).imageView(irisNoTransView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(2).sampler(nearestSampler).imageView(irisNoHandView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(3).sampler(VK10.VK_NULL_HANDLE).imageView(srRawDepthView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(4).sampler(VK10.VK_NULL_HANDLE).imageView(srRawHandView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

                VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(5, stack);
                for (int i = 0; i < 3; i++) {
                    writes.get(i).sType$Default().dstSet(set).dstBinding(i).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(i), 1));
                }
                for (int i = 3; i < 5; i++) {
                    writes.get(i).sType$Default().dstSet(set).dstBinding(i).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                            .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(i), 1));
                }
                VK10.vkUpdateDescriptorSets(vkDevice, writes, null);

                VkCommandBuffer cb = encoder.allocateAndBeginTransientCommandBuffer();
                VulkanCommandEncoder.memoryBarrier(cb, stack);

                // 原版模式预先清零本槽手部掩码，确保若随后执行 mode=2 后处理手部采集，不会混入上一帧旧掩码位
                if (effectiveMode == 0 && snapHandMaskImages[slot] != VK10.VK_NULL_HANDLE) {
                    org.lwjgl.vulkan.VkClearColorValue zeroClear = org.lwjgl.vulkan.VkClearColorValue.calloc(stack);
                    org.lwjgl.vulkan.VkImageSubresourceRange clearRange = org.lwjgl.vulkan.VkImageSubresourceRange.calloc(stack)
                            .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                            .baseMipLevel(0).levelCount(1)
                            .baseArrayLayer(0).layerCount(1);
                    VK10.vkCmdClearColorImage(cb, snapHandMaskImages[slot], VK10.VK_IMAGE_LAYOUT_GENERAL, zeroClear, clearRange);
                }

                VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, srRawCapturePipeline);
                VK10.vkCmdBindDescriptorSets(
                        cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, capturePipelineLayout,
                        0, stack.longs(set), null);
                IntBuffer pc = stack.ints(
                        depthRw, depthRh, effectiveMode, 0,
                        depthRx, depthRy, depthRw, depthRh);
                VK10.vkCmdPushConstants(cb, capturePipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
                VK10.vkCmdDispatch(cb, divUp(depthRw, WORKGROUP_SIZE), divUp(depthRh, WORKGROUP_SIZE), 1);

                VulkanCommandEncoder.memoryBarrier(cb, stack);
                checkVk(VK12.vkEndCommandBuffer(cb), "vkEndCommandBuffer(captureSrRaw)");
                encoder.execute(cb);
            }
            return true;
        } catch (Throwable t) {
            tripFault("captureSrRaw:" + t.getClass().getSimpleName(), t);
            return false;
        }
    }

    /**
     * SuperResolution 缩放深度 Step B（{@code onAfterWorldPostEffects}）：
     * 利用刚刚快照完毕的高分超分世界色 {@code snapColorImages[slot]} 执行颜色引导联合双边深度上采样，
     * 写出 1px 颜色对齐的 {@code snapDepthImages[slot]} 与 {@code snapHandMaskImages[slot]}。
     */
    public synchronized boolean recordUpsampleSrDepthAndMask(
            VulkanCommandEncoder encoder,
            int targetSlot,
            int mode,
            int depthRw,
            int depthRh,
            boolean preserveExistingHand) {
        int slot = (targetSlot >= 0 && targetSlot < SNAP_SLOT_COUNT) ? targetSlot : curSnapSlot;
        if (!pipelinesReady || faulted || encoder == null
                || srGuidedCapturePipeline == VK10.VK_NULL_HANDLE
                || srRawDepthView == VK10.VK_NULL_HANDLE
                || srRawHandView == VK10.VK_NULL_HANDLE
                || srRawWidth != depthRw || srRawHeight != depthRh
                || snapColorViews[slot] == VK10.VK_NULL_HANDLE
                || snapDepthViews[slot] == VK10.VK_NULL_HANDLE
                || snapHandMaskViews[slot] == VK10.VK_NULL_HANDLE) {
            return false;
        }
        try {
            long set = captureSets[captureRingCursor];
            captureRingCursor = (captureRingCursor + 1) % CAPTURE_RING_SIZE;

            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkDescriptorImageInfo.Buffer imgInfos = VkDescriptorImageInfo.calloc(5, stack);
                imgInfos.get(0).sampler(nearestSampler).imageView(srRawDepthView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(1).sampler(nearestSampler).imageView(srRawHandView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(2).sampler(linearSampler).imageView(snapColorViews[slot]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(3).sampler(VK10.VK_NULL_HANDLE).imageView(snapDepthViews[slot]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(4).sampler(VK10.VK_NULL_HANDLE).imageView(snapHandMaskViews[slot]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

                VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(5, stack);
                for (int i = 0; i < 3; i++) {
                    writes.get(i).sType$Default().dstSet(set).dstBinding(i).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(i), 1));
                }
                for (int i = 3; i < 5; i++) {
                    writes.get(i).sType$Default().dstSet(set).dstBinding(i).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                            .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(i), 1));
                }
                VK10.vkUpdateDescriptorSets(vkDevice, writes, null);

                VkCommandBuffer cb = encoder.allocateAndBeginTransientCommandBuffer();
                VulkanCommandEncoder.memoryBarrier(cb, stack);

                VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, srGuidedCapturePipeline);
                VK10.vkCmdBindDescriptorSets(
                        cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, capturePipelineLayout,
                        0, stack.longs(set), null);
                int flags = preserveExistingHand ? 1 : 0;
                IntBuffer pc = stack.ints(
                        srcWidth, srcHeight, mode, flags,
                        depthRw, depthRh, 0, 0);
                VK10.vkCmdPushConstants(cb, capturePipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
                VK10.vkCmdDispatch(cb, divUp(srcWidth, WORKGROUP_SIZE), divUp(srcHeight, WORKGROUP_SIZE), 1);

                VulkanCommandEncoder.memoryBarrier(cb, stack);
                checkVk(VK12.vkEndCommandBuffer(cb), "vkEndCommandBuffer(upsampleSrDepth)");
                encoder.execute(cb);
            }
            return true;
        } catch (Throwable t) {
            tripFault("upsampleSrDepth:" + t.getClass().getSimpleName(), t);
            return false;
        }
    }

    private boolean ensureSrRawResources(VulkanCommandEncoder encoder, int rw, int rh) {
        if (srRawWidth == rw && srRawHeight == rh
                && srRawDepthView != VK10.VK_NULL_HANDLE
                && srRawHandView != VK10.VK_NULL_HANDLE) {
            return true;
        }
        if (srRawDepthImage != VK10.VK_NULL_HANDLE || srRawHandImage != VK10.VK_NULL_HANDLE) {
            device.graphicsQueue().waitIdle();
            destroySrRawResources();
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long[] out = new long[2];
            createVmaImage2D(stack, rw, rh, VK10.VK_FORMAT_R32_SFLOAT,
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT, out);
            srRawDepthImage = out[0];
            srRawDepthAlloc = out[1];
            srRawDepthView = createImageView2D(stack, srRawDepthImage, VK10.VK_FORMAT_R32_SFLOAT, VK10.VK_IMAGE_ASPECT_COLOR_BIT);

            createVmaImage2D(stack, rw, rh, VK10.VK_FORMAT_R8_UINT,
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT, out);
            srRawHandImage = out[0];
            srRawHandAlloc = out[1];
            srRawHandView = createImageView2D(stack, srRawHandImage, VK10.VK_FORMAT_R8_UINT, VK10.VK_IMAGE_ASPECT_COLOR_BIT);

            VkCommandBuffer cb = encoder.allocateAndBeginTransientCommandBuffer();
            VkImageMemoryBarrier.Buffer barriers = VkImageMemoryBarrier.calloc(2, stack);
            long[] imgs = {srRawDepthImage, srRawHandImage};
            for (int i = 0; i < 2; i++) {
                barriers.get(i).sType$Default()
                        .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                        .newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                        .srcAccessMask(0)
                        .dstAccessMask(VK10.VK_ACCESS_MEMORY_READ_BIT | VK10.VK_ACCESS_MEMORY_WRITE_BIT)
                        .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .image(imgs[i]);
                barriers.get(i).subresourceRange()
                        .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(0).levelCount(1)
                        .baseArrayLayer(0).layerCount(1);
            }
            VK10.vkCmdPipelineBarrier(
                    cb,
                    VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                    VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    0, null, null, barriers);
            checkVk(VK12.vkEndCommandBuffer(cb), "vkEndCommandBuffer(initSrRawLayouts)");
            encoder.execute(cb);

            srRawWidth = rw;
            srRawHeight = rh;
            return true;
        } catch (Throwable t) {
            destroySrRawResources();
            throw t;
        }
    }

    private void destroySrRawResources() {
        if (vkDevice != null) {
            destroyView(srRawDepthView); srRawDepthView = VK10.VK_NULL_HANDLE;
            destroyView(srRawHandView); srRawHandView = VK10.VK_NULL_HANDLE;
        }
        if (vma != 0L) {
            destroyImage(srRawDepthImage, srRawDepthAlloc); srRawDepthImage = 0L; srRawDepthAlloc = 0L;
            destroyImage(srRawHandImage, srRawHandAlloc); srRawHandImage = 0L; srRawHandAlloc = 0L;
        }
        srRawWidth = 0;
        srRawHeight = 0;
    }

    /**
     * 拷贝世界颜色（后处理完成、2D HUD 渲染之前）到 {@code snapColor}（尺寸为 {@code srcWidth × srcHeight}）。
     */
    public synchronized boolean recordCaptureWorldColor(VulkanCommandEncoder encoder, GpuTexture mainColor, int targetSlot) {
        int slot = (targetSlot >= 0 && targetSlot < SNAP_SLOT_COUNT) ? targetSlot : curSnapSlot;
        return recordCopyColorToSlot(encoder, mainColor, snapColorImages[slot], srcWidth, srcHeight, "captureColor");
    }

    /** 拷贝本帧独立透明 HUD 颜色到指定信箱槽位（尺寸为 {@code dstWidth × dstHeight}），确保异步接收器读取时零竞争。 */
    public synchronized boolean recordCaptureHudColor(VulkanCommandEncoder encoder, GpuTexture hudColor, int targetSlot) {
        if (targetSlot < 0 || targetSlot >= SNAP_SLOT_COUNT) {
            return false;
        }
        return recordCopyColorToSlot(encoder, hudColor, snapHudImages[targetSlot], dstWidth, dstHeight, "captureHud");
    }

    private boolean recordCopyColorToSlot(
            VulkanCommandEncoder encoder, GpuTexture srcColor, long dstVkImage, int expectedW, int expectedH, String opName) {
        if (!pipelinesReady || faulted || encoder == null || !(srcColor instanceof VulkanGpuTexture)
                || dstVkImage == VK10.VK_NULL_HANDLE) {
            return false;
        }
        if (srcColor.getFormat() != GpuFormat.RGBA8_UNORM
                || srcColor.getWidth(0) != expectedW
                || srcColor.getHeight(0) != expectedH) {
            return false;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long srcImage = ((VulkanGpuTexture) srcColor).vkImage();
            VkCommandBuffer cb = encoder.allocateAndBeginTransientCommandBuffer();
            VulkanCommandEncoder.memoryBarrier(cb, stack);

            VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
            region.srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.srcOffset().set(0, 0, 0);
            region.dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.dstOffset().set(0, 0, 0);
            region.extent().set(expectedW, expectedH, 1);

            VK10.vkCmdCopyImage(
                    cb,
                    srcImage, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    dstVkImage, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    region);

            VulkanCommandEncoder.memoryBarrier(cb, stack);
            checkVk(VK12.vkEndCommandBuffer(cb), "vkEndCommandBuffer(" + opName + ")");
            encoder.execute(cb);
            return true;
        } catch (Throwable t) {
            tripFault(opName + ":" + t.getClass().getSimpleName(), t);
            return false;
        }
    }

    /**
     * 将信箱槽位中的超视场世界快照按中心偏移 {@code (marginX, marginY)} 裁切拷贝到目标颜色纹理（{@code cropW × cropH}），
     * 供帧中遇到菜单背景模糊（gui-blur）退回原版路径时恢复完整名义画面，避免被 {@code blitFromTexture} 从左上角错位截断。
     */
    public synchronized boolean recordCropSlotColorToTexture(
            VulkanCommandEncoder encoder,
            int targetSlot,
            int marginX,
            int marginY,
            int cropW,
            int cropH,
            GpuTexture dstColor) {
        int slot = (targetSlot >= 0 && targetSlot < SNAP_SLOT_COUNT) ? targetSlot : curSnapSlot;
        if (!pipelinesReady || faulted || encoder == null || !(dstColor instanceof VulkanGpuTexture)
                || snapColorImages[slot] == VK10.VK_NULL_HANDLE) {
            return false;
        }
        if (marginX < 0 || marginY < 0 || cropW <= 0 || cropH <= 0
                || marginX + cropW > srcWidth || marginY + cropH > srcHeight
                || dstColor.getWidth(0) != cropW || dstColor.getHeight(0) != cropH) {
            return false;
        }
        return recordSubImageCopy(
                encoder,
                snapColorImages[slot],
                ((VulkanGpuTexture) dstColor).vkImage(),
                marginX, marginY, 0, 0, cropW, cropH,
                "cropSlotToMain");
    }

    /**
     * 从任意 Vulkan 颜色纹理裁切中心区域 {@code (marginX, marginY, cropW, cropH)} 到独立截图目标（仅颜色，无深度），
     * 供世界自动缩略图在开启超视场时输出名义视场画面。
     */
    public synchronized TextureTarget prepareScreenshotTargetFromOverscanCrop(
            VulkanCommandEncoder encoder,
            GpuTexture srcColor,
            int marginX,
            int marginY,
            int cropW,
            int cropH) {
        if (!isAvailable() || encoder == null || !(srcColor instanceof VulkanGpuTexture) || srcColor.isClosed()) {
            return null;
        }
        if (marginX < 0 || marginY < 0 || cropW <= 0 || cropH <= 0
                || marginX + cropW > srcColor.getWidth(0) || marginY + cropH > srcColor.getHeight(0)) {
            return null;
        }
        TextureTarget target = getOrCreateScreenshotTarget(cropW, cropH);
        if (target == null || !(target.getColorTexture() instanceof VulkanGpuTexture dstTex) || dstTex.isClosed()) {
            return null;
        }
        if (!recordSubImageCopy(
                encoder,
                ((VulkanGpuTexture) srcColor).vkImage(),
                dstTex.vkImage(),
                marginX, marginY, 0, 0, cropW, cropH,
                "cropScreenshot")) {
            return null;
        }
        return target;
    }

    /**
     * 将最近一次完整合成（已裁切、保手部、叠 2D HUD）的 {@code warpOutStorageImage} 拷贝到独立截图目标，
     * 供 F2 截图在 Frame Warp 生效时做到所见即所得（包含独立 HUD 与原版分层手部且无超视场外圈）。
     */
    public synchronized TextureTarget prepareScreenshotTargetFromWarpOut(
            VulkanCommandEncoder encoder, int expectedW, int expectedH) {
        if (!hasValidWarpOutput() || encoder == null || dstWidth != expectedW || dstHeight != expectedH) {
            return null;
        }
        TextureTarget target = getOrCreateScreenshotTarget(dstWidth, dstHeight);
        if (target == null || !(target.getColorTexture() instanceof VulkanGpuTexture dstTex) || dstTex.isClosed()) {
            return null;
        }
        if ((warpOutputFlippedY || warpOutputSwizzledBgra) && unflipPipeline != VK10.VK_NULL_HANDLE
                && unflipSet != VK10.VK_NULL_HANDLE && warpOutStorageView != VK10.VK_NULL_HANDLE) {
            if (!recordUnflipWarpOutInPlace(encoder, warpOutputFlippedY, warpOutputSwizzledBgra)) {
                return null;
            }
            warpOutputFlippedY = false;
            warpOutputSwizzledBgra = false;
        }
        if (!recordSubImageCopy(
                encoder,
                warpOutStorageImage,
                dstTex.vkImage(),
                0, 0, 0, 0, dstWidth, dstHeight,
                "warpOutScreenshot")) {
            return null;
        }
        return target;
    }

    private boolean recordUnflipWarpOutInPlace(VulkanCommandEncoder encoder, boolean flipY, boolean swizzleBgra) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer imgInfo = VkDescriptorImageInfo.calloc(1, stack);
            imgInfo.get(0).sampler(VK10.VK_NULL_HANDLE)
                    .imageView(warpOutStorageView)
                    .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(1, stack);
            write.get(0).sType$Default()
                    .dstSet(unflipSet)
                    .dstBinding(0)
                    .descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(imgInfo);
            VK10.vkUpdateDescriptorSets(vkDevice, write, null);

            VkCommandBuffer cb = encoder.allocateAndBeginTransientCommandBuffer();
            VulkanCommandEncoder.memoryBarrier(cb, stack);
            VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, unflipPipeline);
            VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, unflipPipelineLayout,
                    0, stack.longs(unflipSet), null);
            IntBuffer pc = stack.ints(dstWidth, dstHeight, flipY ? 1 : 0, swizzleBgra ? 1 : 0);
            VK10.vkCmdPushConstants(cb, unflipPipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
            int dispatchH = flipY ? ((dstHeight + 1) >> 1) : dstHeight;
            VK10.vkCmdDispatch(cb, divUp(dstWidth, WORKGROUP_SIZE), divUp(dispatchH, WORKGROUP_SIZE), 1);
            VulkanCommandEncoder.memoryBarrier(cb, stack);
            checkVk(VK12.vkEndCommandBuffer(cb), "vkEndCommandBuffer(unflipScreenshot)");
            encoder.execute(cb);
            return true;
        } catch (Throwable t) {
            ReflexClient.LOGGER.warn("[Reflex FrameWarp] F2 截图正向还原失败: {}", t.toString());
            return false;
        }
    }

    /**
     * 当同步回退路径中途退回原版且当前处于超视场时，直接将当前世界快照中心裁切到 {@code warpOutPresentTexture}
     * （{@code dstWidth × dstHeight}）返回，避免 {@code VulkanGpuSurface#blitFromTexture} 从左上角错位截断。
     */
    public synchronized GpuTextureView recordFallbackCenterCropView(
            VulkanCommandEncoder encoder, int marginX, int marginY, int cropW, int cropH) {
        if (!isAvailable() || encoder == null || warpOutPresentView == null
                || !(warpOutPresentTexture instanceof VulkanGpuTexture dstTex) || dstTex.isClosed()
                || snapColorImages[curSnapSlot] == VK10.VK_NULL_HANDLE) {
            return null;
        }
        if (marginX < 0 || marginY < 0 || cropW != dstWidth || cropH != dstHeight
                || marginX + cropW > srcWidth || marginY + cropH > srcHeight) {
            return null;
        }
        if (!recordSubImageCopy(
                encoder,
                snapColorImages[curSnapSlot],
                dstTex.vkImage(),
                marginX, marginY, 0, 0, cropW, cropH,
                "fallbackCenterCrop")) {
            return null;
        }
        return warpOutPresentView;
    }

    private TextureTarget getOrCreateScreenshotTarget(int width, int height) {
        if (!isAvailable() || width <= 0 || height <= 0) {
            return null;
        }
        if (screenshotTarget == null) {
            screenshotTarget = new TextureTarget("reflex_warp_screenshot", width, height, GpuFormat.RGBA8_UNORM, null);
        } else if (screenshotTarget.width != width || screenshotTarget.height != height) {
            screenshotTarget.resize(width, height);
        }
        return screenshotTarget;
    }

    private boolean recordSubImageCopy(
            VulkanCommandEncoder encoder,
            long srcVkImage,
            long dstVkImage,
            int srcX, int srcY,
            int dstX, int dstY,
            int copyW, int copyH,
            String opName) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandBuffer cb = encoder.allocateAndBeginTransientCommandBuffer();
            VulkanCommandEncoder.memoryBarrier(cb, stack);

            VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
            region.srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.srcOffset().set(srcX, srcY, 0);
            region.dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.dstOffset().set(dstX, dstY, 0);
            region.extent().set(copyW, copyH, 1);

            VK10.vkCmdCopyImage(
                    cb,
                    srcVkImage, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    dstVkImage, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    region);

            VulkanCommandEncoder.memoryBarrier(cb, stack);
            checkVk(VK12.vkEndCommandBuffer(cb), "vkEndCommandBuffer(" + opName + ")");
            encoder.execute(cb);
            return true;
        } catch (Throwable t) {
            ReflexClient.LOGGER.warn("[Reflex FrameWarp] {} 拷贝失败: {}", opName, t.toString());
            return false;
        }
    }

    /**
     * 录制 3DoF/6DoF 重投影 + 历史帧空洞回退 + 深度感知 Push-Pull 补洞 + 第一人称手部零畸变保留 + HUD 预乘合成，
     * 并返回可直接传给 {@code GpuSurface#blitFromTexture} 的 {@link GpuTextureView}。
     */
    public synchronized GpuTextureView recordWarpAndComposite(
            VulkanCommandEncoder encoder,
            GpuTextureView hudColorView,
            boolean use6DoF,
            boolean hasHud,
            boolean isIdentity,
            boolean hasHandMask,
            boolean hasHistory,
            boolean hasHistHandMask,
            int marginX,
            int marginY,
            Matrix4fc invOldVP,
            Matrix4fc newVP,
            Matrix4fc invNewVP,
            Matrix4fc oldVP,
            Matrix4fc invHistVP,
            Matrix4fc histVP,
            Vector3fc deltaPosOldMinusNew,
            Vector3fc histDeltaPosOldMinusNew) {
        if (!pipelinesReady || faulted || encoder == null || warpOutPresentView == null
                || !(warpOutPresentTexture instanceof VulkanGpuTexture)) {
            return null;
        }
        try {
            int slot = warpRingCursor;
            warpRingCursor = (warpRingCursor + 1) % WARP_RING_SIZE;
            long set = warpSets[slot];
            long uboOffset = (long) slot * UBO_STRIDE_BYTES;

            int curIdx = curSnapSlot;
            int histIdx = hasHistory ? (1 - curIdx) : curIdx;

            boolean effectiveHasHud = hasHud && hudColorView instanceof VulkanGpuTextureView && !hudColorView.isClosed();
            long hudVkView = effectiveHasHud
                    ? ((VulkanGpuTextureView) hudColorView).vkImageView()
                    : snapColorViews[curIdx];
            int flags = WarpComputeRecorder.packFlags(
                    use6DoF, effectiveHasHud, isIdentity, hasHandMask, hasHistory, hasHistHandMask);

            WarpComputeRecorder.writeWarpParamsUbo(
                    paramsUboMappedAddr + uboOffset,
                    dstWidth, dstHeight, srcWidth, srcHeight, marginX, marginY, flags,
                    invOldVP, newVP, invNewVP, oldVP, invHistVP, histVP,
                    deltaPosOldMinusNew, histDeltaPosOldMinusNew);
            Vma.vmaFlushAllocation(vma, paramsUboAlloc, uboOffset, UBO_USED_BYTES);

            try (MemoryStack stack = MemoryStack.stackPush()) {
                WarpComputeRecorder.updateWarpDescriptorSet(
                        vkDevice, stack, set, paramsUboBuffer, uboOffset, this, curIdx, histIdx, hudVkView);

                VkCommandBuffer cb = encoder.allocateAndBeginTransientCommandBuffer();
                VulkanCommandEncoder.memoryBarrier(cb, stack);

                WarpComputeRecorder.recordWarpComputePasses(
                        cb, stack, this, set,
                        srcWidth, srcHeight, dstWidth, dstHeight,
                        isIdentity, use6DoF, hasHistory,
                        (cmdBuf, memStack, fromTransfer, needWrite, forIndirect) -> {
                            if (forIndirect) {
                                org.lwjgl.vulkan.VkMemoryBarrier.Buffer mb = org.lwjgl.vulkan.VkMemoryBarrier.calloc(1, memStack);
                                mb.sType$Default()
                                        .srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT)
                                        .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT
                                                | VK10.VK_ACCESS_SHADER_WRITE_BIT
                                                | VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
                                VK10.vkCmdPipelineBarrier(
                                        cmdBuf,
                                        VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                                        VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                                        0, mb, null, null);
                            } else {
                                VulkanCommandEncoder.memoryBarrier(cmdBuf, memStack);
                            }
                        });
                VulkanCommandEncoder.memoryBarrier(cb, stack);

                long presentVkImage = ((VulkanGpuTexture) warpOutPresentTexture).vkImage();
                VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
                region.srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                region.srcOffset().set(0, 0, 0);
                region.dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                region.dstOffset().set(0, 0, 0);
                region.extent().set(dstWidth, dstHeight, 1);

                VK10.vkCmdCopyImage(
                        cb,
                        warpOutStorageImage, VK10.VK_IMAGE_LAYOUT_GENERAL,
                        presentVkImage, VK10.VK_IMAGE_LAYOUT_GENERAL,
                        region);
                VulkanCommandEncoder.memoryBarrier(cb, stack);

                checkVk(VK12.vkEndCommandBuffer(cb), "vkEndCommandBuffer(warpComposite)");
                encoder.execute(cb);
            }
            markWarpOutputValid(false, false);
            return warpOutPresentView;
        } catch (Throwable t) {
            tripFault("warp:" + t.getClass().getSimpleName(), t);
            return null;
        }
    }

    /** 同步回退路径使用：将当前快照槽位在 [0, 1] 间翻转作为上一帧历史缓存。 */
    public synchronized void advanceSnapshotSlot() {
        curSnapSlot = (curSnapSlot == 0) ? 1 : 0;
    }

    private void createStaticResources() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            linearSampler = createSampler(stack, VK10.VK_FILTER_LINEAR);
            nearestSampler = createSampler(stack, VK10.VK_FILTER_NEAREST);

            // Capture set layout: 3 combined samplers + 2 storage images
            VkDescriptorSetLayoutBinding.Buffer capBindings = VkDescriptorSetLayoutBinding.calloc(5, stack);
            for (int i = 0; i < 3; i++) {
                capBindings.get(i).binding(i).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            for (int i = 3; i < 5; i++) {
                capBindings.get(i).binding(i).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            captureSetLayout = createSetLayout(stack, capBindings);

            VkPushConstantRange.Buffer capPc = VkPushConstantRange.calloc(1, stack);
            capPc.stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(32);
            capturePipelineLayout = createPipelineLayout(stack, captureSetLayout, capPc);

            // Warp set layout: 1 UBO + 4 current samplers + 1 current SSBO + 1 out storage + 3 history samplers + 1 history SSBO + 2 JFA seed storage images + 1 indirect hole SSBO + 1 clean world storage + 1 prev temporal sampler + 1 curr temporal storage + 1 JFA barrier storage
            VkDescriptorSetLayoutBinding.Buffer warpBindings = VkDescriptorSetLayoutBinding.calloc(18, stack);
            warpBindings.get(0).binding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            for (int i = 1; i <= 4; i++) {
                warpBindings.get(i).binding(i).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            warpBindings.get(5).binding(5).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            warpBindings.get(6).binding(6).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            for (int i = 7; i <= 9; i++) {
                warpBindings.get(i).binding(i).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            warpBindings.get(10).binding(10).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            for (int i = 11; i <= 12; i++) {
                warpBindings.get(i).binding(i).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            warpBindings.get(13).binding(13).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            warpBindings.get(14).binding(14).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            warpBindings.get(15).binding(15).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            warpBindings.get(16).binding(16).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            warpBindings.get(17).binding(17).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            warpSetLayout = createSetLayout(stack, warpBindings);
            warpPipelineLayout = createPipelineLayout(stack, warpSetLayout, null);

            // Depth-priority JFA set layout: 3 storage images (inSeed, outSeed, barrier) + 16B push constants
            VkDescriptorSetLayoutBinding.Buffer jfaBindings = VkDescriptorSetLayoutBinding.calloc(3, stack);
            for (int i = 0; i < 3; i++) {
                jfaBindings.get(i).binding(i).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            jfaSetLayout = createSetLayout(stack, jfaBindings);
            VkPushConstantRange.Buffer jfaPc = VkPushConstantRange.calloc(1, stack);
            jfaPc.stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(16);
            jfaPipelineLayout = createPipelineLayout(stack, jfaSetLayout, jfaPc);

            // F2 截图正向还原（冷路径）：1 storage image + 16B push constants
            VkDescriptorSetLayoutBinding.Buffer unflipBindings = VkDescriptorSetLayoutBinding.calloc(1, stack);
            unflipBindings.get(0).binding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            unflipSetLayout = createSetLayout(stack, unflipBindings);
            VkPushConstantRange.Buffer unflipPc = VkPushConstantRange.calloc(1, stack);
            unflipPc.stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(16);
            unflipPipelineLayout = createPipelineLayout(stack, unflipSetLayout, unflipPc);

            // 编译 Compute Pipeline（Capture + SR Raw/Guided Capture + Splat + Init + JFA Step + Composite + Silhouette AA + Unflip）
            capturePipeline = createComputePipeline("reflex_capture_mask.comp", FrameWarpShaders.CAPTURE_MASK_GLSL, capturePipelineLayout);
            srRawCapturePipeline = createComputePipeline("reflex_capture_sr_raw.comp", FrameWarpShaders.CAPTURE_SR_RAW_GLSL, capturePipelineLayout);
            srGuidedCapturePipeline = createComputePipeline("reflex_capture_sr_guided.comp", FrameWarpShaders.CAPTURE_SR_GUIDED_GLSL, capturePipelineLayout);
            splatPipeline = createComputePipeline("reflex_warp_splat.comp", FrameWarpShaders.WARP_SPLAT_DEPTH_GLSL, warpPipelineLayout);
            warpInitPipeline = createComputePipeline("reflex_warp_init.comp", FrameWarpShaders.WARP_INIT_GLSL, warpPipelineLayout);
            jfaStepPipeline = createComputePipeline("reflex_warp_jfa.comp", FrameWarpShaders.WARP_JFA_STEP_GLSL, jfaPipelineLayout);
            compositePipeline = createComputePipeline("reflex_warp_composite.comp", FrameWarpShaders.WARP_COMPOSITE_GLSL, warpPipelineLayout);
            silhouetteAaPipeline = createComputePipeline("reflex_warp_silhouette_aa.comp", FrameWarpShaders.WARP_SILHOUETTE_AA_GLSL, warpPipelineLayout);
            unflipPipeline = createComputePipeline("reflex_warp_unflip.comp", FrameWarpShaders.WARP_UNFLIP_INPLACE_GLSL, unflipPipelineLayout);

            // Descriptor Pool & Ring Sets
            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(4, stack);
            poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(WARP_RING_SIZE);
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(CAPTURE_RING_SIZE * 3 + WARP_RING_SIZE * 8);
            poolSizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(WARP_RING_SIZE * 3);
            poolSizes.get(3).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(CAPTURE_RING_SIZE * 2 + WARP_RING_SIZE * 6 + JFA_PINGPONG_COUNT * 3 + 1);

            VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType$Default()
                    .maxSets(CAPTURE_RING_SIZE + WARP_RING_SIZE + JFA_PINGPONG_COUNT + 1)
                    .pPoolSizes(poolSizes);
            LongBuffer pPool = stack.mallocLong(1);
            checkVk(VK10.vkCreateDescriptorPool(vkDevice, poolInfo, null, pPool), "vkCreateDescriptorPool");
            descriptorPool = pPool.get(0);

            allocateDescriptorSetRing(stack, captureSetLayout, captureSets);
            allocateDescriptorSetRing(stack, warpSetLayout, warpSets);
            allocateDescriptorSetRing(stack, jfaSetLayout, jfaStepSets);
            long[] singleUnflipSet = new long[1];
            allocateDescriptorSetRing(stack, unflipSetLayout, singleUnflipSet);
            unflipSet = singleUnflipSet[0];

            // Host-Visible Mapped UBO Ring Buffer
            long totalUboBytes = (long) WARP_RING_SIZE * UBO_STRIDE_BYTES;
            VkBufferCreateInfo uboCi = VkBufferCreateInfo.calloc(stack)
                    .sType$Default()
                    .size(totalUboBytes)
                    .usage(VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo uboAllocCi = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_AUTO)
                    .flags(Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT
                            | Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
            VmaAllocationInfo allocOut = VmaAllocationInfo.calloc(stack);
            LongBuffer pBuf = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            checkVk(Vma.vmaCreateBuffer(vma, uboCi, uboAllocCi, pBuf, pAlloc, allocOut), "vmaCreateBuffer(ubo)");
            paramsUboBuffer = pBuf.get(0);
            paramsUboAlloc = pAlloc.get(0);
            paramsUboMappedAddr = allocOut.pMappedData();
            if (paramsUboMappedAddr == 0L) {
                throw new IllegalStateException("VMA returned null pMappedData for WarpParams UBO");
            }
        }
    }

    private void recreateResolutionResources(
            VulkanCommandEncoder encoder, int worldSrcW, int worldSrcH, int outputDstW, int outputDstH) {
        AsyncWarpReceiver.INSTANCE.pauseAndDrain();
        if (srcWidth > 0 || dstWidth > 0) {
            // 等待在途命令完成后再替换分辨率相关图像，避免 resize 瞬间释放正在使用的图像
            device.graphicsQueue().waitIdle();
            destroyResolutionResources();
        }
        FrameWarpController.INSTANCE.invalidateHistory();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long[] out = new long[2];
            curSnapSlot = 0;

            for (int s = 0; s < SNAP_SLOT_COUNT; s++) {
                // 世界快照（颜色/深度/手部掩码）按超视场世界尺寸分配
                createVmaImage2D(stack, worldSrcW, worldSrcH, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                        VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT, out);
                snapColorImages[s] = out[0];
                snapColorAllocs[s] = out[1];
                snapColorViews[s] = createImageView2D(stack, snapColorImages[s], VK10.VK_FORMAT_R8G8B8A8_UNORM, VK10.VK_IMAGE_ASPECT_COLOR_BIT);

                createVmaImage2D(stack, worldSrcW, worldSrcH, VK10.VK_FORMAT_R32_SFLOAT,
                        VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT, out);
                snapDepthImages[s] = out[0];
                snapDepthAllocs[s] = out[1];
                snapDepthViews[s] = createImageView2D(stack, snapDepthImages[s], VK10.VK_FORMAT_R32_SFLOAT, VK10.VK_IMAGE_ASPECT_COLOR_BIT);

                createVmaImage2D(stack, worldSrcW, worldSrcH, VK10.VK_FORMAT_R8_UINT,
                        VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT, out);
                snapHandMaskImages[s] = out[0];
                snapHandMaskAllocs[s] = out[1];
                snapHandMaskViews[s] = createImageView2D(stack, snapHandMaskImages[s], VK10.VK_FORMAT_R8_UINT, VK10.VK_IMAGE_ASPECT_COLOR_BIT);

                // HUD 快照保持显示分辨率
                createVmaImage2D(stack, outputDstW, outputDstH, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                        VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT, out);
                snapHudImages[s] = out[0];
                snapHudAllocs[s] = out[1];
                snapHudViews[s] = createImageView2D(stack, snapHudImages[s], VK10.VK_FORMAT_R8G8B8A8_UNORM, VK10.VK_IMAGE_ASPECT_COLOR_BIT);
            }

            createVmaImage2D(stack, outputDstW, outputDstH, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT, out);
            warpOutStorageImage = out[0];
            warpOutStorageAlloc = out[1];
            warpOutStorageView = createImageView2D(stack, warpOutStorageImage, VK10.VK_FORMAT_R8G8B8A8_UNORM, VK10.VK_IMAGE_ASPECT_COLOR_BIT);

            createVmaImage2D(stack, outputDstW, outputDstH, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT, out);
            cleanWorldImage = out[0];
            cleanWorldAlloc = out[1];
            cleanWorldView = createImageView2D(stack, cleanWorldImage, VK10.VK_FORMAT_R8G8B8A8_UNORM, VK10.VK_IMAGE_ASPECT_COLOR_BIT);

            for (int t = 0; t < TEMPORAL_SLOT_COUNT; t++) {
                createVmaImage2D(stack, outputDstW, outputDstH, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                        VK10.VK_IMAGE_USAGE_STORAGE_BIT
                                | VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                                | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT, out);
                temporalImages[t] = out[0];
                temporalAllocs[t] = out[1];
                temporalViews[t] = createImageView2D(stack, temporalImages[t], VK10.VK_FORMAT_R8G8B8A8_UNORM, VK10.VK_IMAGE_ASPECT_COLOR_BIT);
            }

            // 半分辨率深度优先 JFA 资源（双乒乓 RG32_UINT 种子图 + R32_SFLOAT 屏障深度图）
            jfaWidth = Math.max(1, (outputDstW + 1) >> 1);
            jfaHeight = Math.max(1, (outputDstH + 1) >> 1);
            for (int s = 0; s < JFA_PINGPONG_COUNT; s++) {
                createVmaImage2D(stack, jfaWidth, jfaHeight, VK10.VK_FORMAT_R32G32_UINT,
                        VK10.VK_IMAGE_USAGE_STORAGE_BIT, out);
                jfaSeedImages[s] = out[0];
                jfaSeedAllocs[s] = out[1];
                jfaSeedViews[s] = createImageView2D(stack, jfaSeedImages[s], VK10.VK_FORMAT_R32G32_UINT, VK10.VK_IMAGE_ASPECT_COLOR_BIT);
            }
            createVmaImage2D(stack, jfaWidth, jfaHeight, VK10.VK_FORMAT_R32_SFLOAT,
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT, out);
            jfaBarrierImage = out[0];
            jfaBarrierAlloc = out[1];
            jfaBarrierView = createImageView2D(stack, jfaBarrierImage, VK10.VK_FORMAT_R32_SFLOAT, VK10.VK_IMAGE_ASPECT_COLOR_BIT);

            // 预写入 JFA 乒乓静态描述符集（整个分辨率生命周期内只读不变，供同步路径与异步接收器零更新复用）
            updateJfaDescriptorSet(stack, jfaStepSets[0], jfaSeedViews[0], jfaSeedViews[1], jfaBarrierView);
            updateJfaDescriptorSet(stack, jfaStepSets[1], jfaSeedViews[1], jfaSeedViews[0], jfaBarrierView);

            // 6DoF Reversed-Z 32-bit 原子深度缓冲（按显示输出分辨率分配，当前帧 + 历史帧各一份）与零空洞间接调度缓冲
            depthAtomicBytes = 4L * (long) outputDstW * (long) outputDstH;
            VkBufferCreateInfo ssboCi = VkBufferCreateInfo.calloc(stack)
                    .sType$Default()
                    .size(depthAtomicBytes)
                    .usage(VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            applyConcurrentQueueSharingIfNeeded(stack, ssboCi);
            VmaAllocationCreateInfo ssboAllocCi = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
            LongBuffer pBuf = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            checkVk(Vma.vmaCreateBuffer(vma, ssboCi, ssboAllocCi, pBuf, pAlloc, null), "vmaCreateBuffer(depthAtomic)");
            depthAtomicBuffer = pBuf.get(0);
            depthAtomicAlloc = pAlloc.get(0);
            checkVk(Vma.vmaCreateBuffer(vma, ssboCi, ssboAllocCi, pBuf, pAlloc, null), "vmaCreateBuffer(histDepthAtomic)");
            histDepthAtomicBuffer = pBuf.get(0);
            histDepthAtomicAlloc = pAlloc.get(0);

            VkBufferCreateInfo indCi = VkBufferCreateInfo.calloc(stack)
                    .sType$Default()
                    .size(HOLE_INDIRECT_BYTES)
                    .usage(VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                            | VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT
                            | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            applyConcurrentQueueSharingIfNeeded(stack, indCi);
            checkVk(Vma.vmaCreateBuffer(vma, indCi, ssboAllocCi, pBuf, pAlloc, null), "vmaCreateBuffer(holeIndirect)");
            holeIndirectBuffer = pBuf.get(0);
            holeIndirectAlloc = pAlloc.get(0);

            // 将全部自管 VMA 图像（4 槽 × 4 张 + warpOut + cleanWorld + 2 张时域乒乓 + 2 张 JFA 种子 + 1 张 JFA 屏障 = 23 张）一次性过渡为 VK_IMAGE_LAYOUT_GENERAL
            VkCommandBuffer cb = encoder.allocateAndBeginTransientCommandBuffer();
            long[] imgs = new long[SNAP_SLOT_COUNT * 4 + 2 + TEMPORAL_SLOT_COUNT + JFA_PINGPONG_COUNT + 1];
            int p = 0;
            for (int s = 0; s < SNAP_SLOT_COUNT; s++) {
                imgs[p++] = snapColorImages[s];
                imgs[p++] = snapDepthImages[s];
                imgs[p++] = snapHandMaskImages[s];
                imgs[p++] = snapHudImages[s];
            }
            imgs[p++] = warpOutStorageImage;
            imgs[p++] = cleanWorldImage;
            for (int t = 0; t < TEMPORAL_SLOT_COUNT; t++) {
                imgs[p++] = temporalImages[t];
            }
            for (int s = 0; s < JFA_PINGPONG_COUNT; s++) {
                imgs[p++] = jfaSeedImages[s];
            }
            imgs[p++] = jfaBarrierImage;
            VkImageMemoryBarrier.Buffer barriers = VkImageMemoryBarrier.calloc(imgs.length, stack);
            for (int i = 0; i < imgs.length; i++) {
                barriers.get(i)
                        .sType$Default()
                        .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                        .newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                        .srcAccessMask(0)
                        .dstAccessMask(VK10.VK_ACCESS_MEMORY_READ_BIT | VK10.VK_ACCESS_MEMORY_WRITE_BIT)
                        .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .image(imgs[i]);
                barriers.get(i).subresourceRange()
                        .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(0)
                        .levelCount(1)
                        .baseArrayLayer(0)
                        .layerCount(1);
            }
            VK10.vkCmdPipelineBarrier(
                    cb,
                    VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                    VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    0, null, null, barriers);
            // 清零双槽时域淡入缓冲，防止首帧读到未定义 alpha
            org.lwjgl.vulkan.VkClearColorValue zeroClear = org.lwjgl.vulkan.VkClearColorValue.calloc(stack);
            org.lwjgl.vulkan.VkImageSubresourceRange clearRange = org.lwjgl.vulkan.VkImageSubresourceRange.calloc(stack)
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(1)
                    .baseArrayLayer(0).layerCount(1);
            for (int t = 0; t < TEMPORAL_SLOT_COUNT; t++) {
                VK10.vkCmdClearColorImage(cb, temporalImages[t], VK10.VK_IMAGE_LAYOUT_GENERAL, zeroClear, clearRange);
            }
            VulkanCommandEncoder.memoryBarrier(cb, stack);
            checkVk(VK12.vkEndCommandBuffer(cb), "vkEndCommandBuffer(initLayouts)");
            encoder.execute(cb);

            // 标准 RenderPearl 纹理用于安全交给 GpuSurface#blitFromTexture（兼容 Vulkan 与 DXGI 表面）
            int presentUsage = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_TEXTURE_BINDING;
            warpOutPresentTexture = device.createTexture("reflex_warp_present", presentUsage, GpuFormat.RGBA8_UNORM, outputDstW, outputDstH, 1, 1);
            warpOutPresentView = device.createTextureView(warpOutPresentTexture, 0, 1);

            srcWidth = worldSrcW;
            srcHeight = worldSrcH;
            dstWidth = outputDstW;
            dstHeight = outputDstH;
        }
    }

    private long getOrCreateDepthImageView(VulkanGpuTexture depthTex) {
        long vkImage = depthTex.vkImage();
        int vkFormat = VulkanConst.toVk(depthTex.getFormat());
        long matchedView = VK10.VK_NULL_HANDLE;

        Iterator<ExternalDepthViewEntry> it = externalDepthViewCache.iterator();
        while (it.hasNext()) {
            ExternalDepthViewEntry entry = it.next();
            VulkanGpuTexture ref = entry.textureRef.get();
            if (ref == null || ref.isClosed() || ref.vkImage() != entry.vkImage) {
                it.remove();
                if (entry.vkImageView != VK10.VK_NULL_HANDLE) {
                    retiredExternalDepthViews.add(entry.vkImageView);
                }
                continue;
            }
            if (ref == depthTex && entry.vkImage == vkImage && entry.vkFormat == vkFormat) {
                matchedView = entry.vkImageView;
            }
        }
        if (matchedView != VK10.VK_NULL_HANDLE) {
            return matchedView;
        }
        // 避免长时间切换光影累积过多废弃视图或活跃条目：仅当达到阈值时同步并统一回收
        if (externalDepthViewCache.size() >= 16 || retiredExternalDepthViews.size() >= 32) {
            device.graphicsQueue().waitIdle();
            clearExternalDepthViewCache();
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long view = createImageView2D(stack, vkImage, vkFormat, VK10.VK_IMAGE_ASPECT_DEPTH_BIT);
            externalDepthViewCache.add(new ExternalDepthViewEntry(depthTex, vkImage, vkFormat, view));
            return view;
        }
    }

    private void clearExternalDepthViewCache() {
        if (vkDevice != null) {
            for (ExternalDepthViewEntry entry : externalDepthViewCache) {
                if (entry != null && entry.vkImageView != VK10.VK_NULL_HANDLE) {
                    VK10.vkDestroyImageView(vkDevice, entry.vkImageView, null);
                }
            }
            for (Long v : retiredExternalDepthViews) {
                if (v != null && v != VK10.VK_NULL_HANDLE) {
                    VK10.vkDestroyImageView(vkDevice, v, null);
                }
            }
        }
        externalDepthViewCache.clear();
        retiredExternalDepthViews.clear();
    }

    private long createSampler(MemoryStack stack, int filter) {
        VkSamplerCreateInfo ci = VkSamplerCreateInfo.calloc(stack)
                .sType$Default()
                .magFilter(filter)
                .minFilter(filter)
                .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .maxLod(0.0f)
                .compareEnable(false);
        LongBuffer pSampler = stack.mallocLong(1);
        checkVk(VK10.vkCreateSampler(vkDevice, ci, null, pSampler), "vkCreateSampler");
        return pSampler.get(0);
    }

    private long createSetLayout(MemoryStack stack, VkDescriptorSetLayoutBinding.Buffer bindings) {
        VkDescriptorSetLayoutCreateInfo ci = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                .sType$Default()
                .pBindings(bindings);
        LongBuffer pLayout = stack.mallocLong(1);
        checkVk(VK10.vkCreateDescriptorSetLayout(vkDevice, ci, null, pLayout), "vkCreateDescriptorSetLayout");
        return pLayout.get(0);
    }

    private long createPipelineLayout(MemoryStack stack, long setLayout, VkPushConstantRange.Buffer pushConstants) {
        VkPipelineLayoutCreateInfo ci = VkPipelineLayoutCreateInfo.calloc(stack)
                .sType$Default()
                .pSetLayouts(stack.longs(setLayout));
        if (pushConstants != null) {
            ci.pPushConstantRanges(pushConstants);
        }
        LongBuffer pLayout = stack.mallocLong(1);
        checkVk(VK10.vkCreatePipelineLayout(vkDevice, ci, null, pLayout), "vkCreatePipelineLayout");
        return pLayout.get(0);
    }

    private void allocateDescriptorSetRing(MemoryStack stack, long setLayout, long[] dest) {
        LongBuffer layouts = stack.mallocLong(dest.length);
        for (int i = 0; i < dest.length; i++) {
            layouts.put(i, setLayout);
        }
        VkDescriptorSetAllocateInfo ai = VkDescriptorSetAllocateInfo.calloc(stack)
                .sType$Default()
                .descriptorPool(descriptorPool)
                .pSetLayouts(layouts);
        LongBuffer sets = stack.mallocLong(dest.length);
        checkVk(VK10.vkAllocateDescriptorSets(vkDevice, ai, sets), "vkAllocateDescriptorSets");
        for (int i = 0; i < dest.length; i++) {
            dest[i] = sets.get(i);
        }
    }

    private long createComputePipeline(String name, String glsl, long pipelineLayout) {
        ByteBuffer spirv = FrameWarpShaders.compileComputeToSpirv(name, glsl);
        long module = VK10.VK_NULL_HANDLE;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkShaderModuleCreateInfo modCi = VkShaderModuleCreateInfo.calloc(stack)
                    .sType$Default()
                    .pCode(spirv);
            LongBuffer pMod = stack.mallocLong(1);
            checkVk(VK10.vkCreateShaderModule(vkDevice, modCi, null, pMod), "vkCreateShaderModule(" + name + ")");
            module = pMod.get(0);

            VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
                    .sType$Default()
                    .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .module(module)
                    .pName(stack.UTF8("main"));
            VkComputePipelineCreateInfo.Buffer pipeCi = VkComputePipelineCreateInfo.calloc(1, stack);
            pipeCi.sType$Default().stage(stage).layout(pipelineLayout);

            LongBuffer pPipe = stack.mallocLong(1);
            checkVk(VK10.vkCreateComputePipelines(vkDevice, VK10.VK_NULL_HANDLE, pipeCi, null, pPipe),
                    "vkCreateComputePipelines(" + name + ")");
            return pPipe.get(0);
        } finally {
            if (module != VK10.VK_NULL_HANDLE && vkDevice != null) {
                VK10.vkDestroyShaderModule(vkDevice, module, null);
            }
            MemoryUtil.memFree(spirv);
        }
    }

    private void createVmaImage2D(MemoryStack stack, int w, int h, int vkFormat, int usage, long[] outImageAndAlloc) {
        createVmaImage2DMip(stack, w, h, 1, vkFormat, usage, outImageAndAlloc);
    }

    private void applyConcurrentQueueSharingIfNeeded(MemoryStack stack, VkImageCreateInfo ci) {
        VulkanDedicatedQueueRegistry.QueueInfo qInfo = VulkanDedicatedQueueRegistry.get(vkDevice);
        if (qInfo != null && qInfo.isAsyncComputeFamily()) {
            ci.sharingMode(VK10.VK_SHARING_MODE_CONCURRENT)
                    .pQueueFamilyIndices(stack.ints(qInfo.graphicsFamilyIndex, qInfo.warpFamilyIndex));
        }
    }

    private void applyConcurrentQueueSharingIfNeeded(MemoryStack stack, VkBufferCreateInfo ci) {
        VulkanDedicatedQueueRegistry.QueueInfo qInfo = VulkanDedicatedQueueRegistry.get(vkDevice);
        if (qInfo != null && qInfo.isAsyncComputeFamily()) {
            ci.sharingMode(VK10.VK_SHARING_MODE_CONCURRENT)
                    .pQueueFamilyIndices(stack.ints(qInfo.graphicsFamilyIndex, qInfo.warpFamilyIndex));
        }
    }

    private void createVmaImage2DMip(MemoryStack stack, int w, int h, int mipLevels, int vkFormat, int usage, long[] outImageAndAlloc) {
        VkImageCreateInfo ci = VkImageCreateInfo.calloc(stack)
                .sType$Default()
                .imageType(VK10.VK_IMAGE_TYPE_2D)
                .format(vkFormat)
                .mipLevels(mipLevels)
                .arrayLayers(1)
                .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                .usage(usage)
                .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
        applyConcurrentQueueSharingIfNeeded(stack, ci);
        ci.extent().set(w, h, 1);

        VmaAllocationCreateInfo allocCi = VmaAllocationCreateInfo.calloc(stack)
                .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
        LongBuffer pImg = stack.mallocLong(1);
        PointerBuffer pAlloc = stack.mallocPointer(1);
        checkVk(Vma.vmaCreateImage(vma, ci, allocCi, pImg, pAlloc, null), "vmaCreateImage");
        outImageAndAlloc[0] = pImg.get(0);
        outImageAndAlloc[1] = pAlloc.get(0);
    }

    private long createImageView2D(MemoryStack stack, long vkImage, int vkFormat, int aspectMask) {
        return createImageView2DMip(stack, vkImage, vkFormat, aspectMask, 0);
    }

    private long createImageView2DMip(MemoryStack stack, long vkImage, int vkFormat, int aspectMask, int mipLevel) {
        VkImageViewCreateInfo ci = VkImageViewCreateInfo.calloc(stack)
                .sType$Default()
                .image(vkImage)
                .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                .format(vkFormat);
        ci.subresourceRange()
                .aspectMask(aspectMask)
                .baseMipLevel(mipLevel)
                .levelCount(1)
                .baseArrayLayer(0)
                .layerCount(1);
        LongBuffer pView = stack.mallocLong(1);
        checkVk(VK10.vkCreateImageView(vkDevice, ci, null, pView), "vkCreateImageView");
        return pView.get(0);
    }

    private void updateJfaDescriptorSet(
            MemoryStack stack, long dstSet,
            long inSeedView, long outSeedView, long barrierView) {
        VkDescriptorImageInfo.Buffer infos = VkDescriptorImageInfo.calloc(3, stack);
        infos.get(0).sampler(VK10.VK_NULL_HANDLE).imageView(inSeedView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        infos.get(1).sampler(VK10.VK_NULL_HANDLE).imageView(outSeedView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        infos.get(2).sampler(VK10.VK_NULL_HANDLE).imageView(barrierView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(3, stack);
        for (int i = 0; i < 3; i++) {
            writes.get(i).sType$Default()
                    .dstSet(dstSet)
                    .dstBinding(i)
                    .descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(infos.address(i), 1));
        }
        VK10.vkUpdateDescriptorSets(vkDevice, writes, null);
    }

    private void destroyResolutionResources() {
        if (warpOutPresentView != null) {
            try { warpOutPresentView.close(); } catch (Throwable ignored) {}
            warpOutPresentView = null;
        }
        if (warpOutPresentTexture != null) {
            try { warpOutPresentTexture.close(); } catch (Throwable ignored) {}
            warpOutPresentTexture = null;
        }
        if (vkDevice != null) {
            for (int s = 0; s < SNAP_SLOT_COUNT; s++) {
                destroyView(snapColorViews[s]); snapColorViews[s] = VK10.VK_NULL_HANDLE;
                destroyView(snapDepthViews[s]); snapDepthViews[s] = VK10.VK_NULL_HANDLE;
                destroyView(snapHandMaskViews[s]); snapHandMaskViews[s] = VK10.VK_NULL_HANDLE;
                destroyView(snapHudViews[s]); snapHudViews[s] = VK10.VK_NULL_HANDLE;
            }
            for (int s = 0; s < JFA_PINGPONG_COUNT; s++) {
                destroyView(jfaSeedViews[s]); jfaSeedViews[s] = VK10.VK_NULL_HANDLE;
            }
            destroyView(jfaBarrierView); jfaBarrierView = VK10.VK_NULL_HANDLE;
            destroyView(warpOutStorageView); warpOutStorageView = VK10.VK_NULL_HANDLE;
            destroyView(cleanWorldView); cleanWorldView = VK10.VK_NULL_HANDLE;
            for (int t = 0; t < TEMPORAL_SLOT_COUNT; t++) {
                destroyView(temporalViews[t]); temporalViews[t] = VK10.VK_NULL_HANDLE;
            }
        }
        if (vma != 0L) {
            for (int s = 0; s < SNAP_SLOT_COUNT; s++) {
                destroyImage(snapColorImages[s], snapColorAllocs[s]); snapColorImages[s] = 0L; snapColorAllocs[s] = 0L;
                destroyImage(snapDepthImages[s], snapDepthAllocs[s]); snapDepthImages[s] = 0L; snapDepthAllocs[s] = 0L;
                destroyImage(snapHandMaskImages[s], snapHandMaskAllocs[s]); snapHandMaskImages[s] = 0L; snapHandMaskAllocs[s] = 0L;
                destroyImage(snapHudImages[s], snapHudAllocs[s]); snapHudImages[s] = 0L; snapHudAllocs[s] = 0L;
            }
            for (int s = 0; s < JFA_PINGPONG_COUNT; s++) {
                destroyImage(jfaSeedImages[s], jfaSeedAllocs[s]); jfaSeedImages[s] = 0L; jfaSeedAllocs[s] = 0L;
            }
            destroyImage(jfaBarrierImage, jfaBarrierAlloc); jfaBarrierImage = 0L; jfaBarrierAlloc = 0L;
            destroyImage(warpOutStorageImage, warpOutStorageAlloc); warpOutStorageImage = 0L; warpOutStorageAlloc = 0L;
            destroyImage(cleanWorldImage, cleanWorldAlloc); cleanWorldImage = 0L; cleanWorldAlloc = 0L;
            for (int t = 0; t < TEMPORAL_SLOT_COUNT; t++) {
                destroyImage(temporalImages[t], temporalAllocs[t]); temporalImages[t] = 0L; temporalAllocs[t] = 0L;
            }
            destroyBuffer(depthAtomicBuffer, depthAtomicAlloc); depthAtomicBuffer = 0L; depthAtomicAlloc = 0L;
            destroyBuffer(histDepthAtomicBuffer, histDepthAtomicAlloc); histDepthAtomicBuffer = 0L; histDepthAtomicAlloc = 0L;
            destroyBuffer(holeIndirectBuffer, holeIndirectAlloc); holeIndirectBuffer = 0L; holeIndirectAlloc = 0L;
        }
        destroySrRawResources();
        clearExternalDepthViewCache();
        warpOutputValid = false;
        warpOutputFlippedY = false;
        warpOutputSwizzledBgra = false;
        jfaWidth = 0;
        jfaHeight = 0;
        depthAtomicBytes = 0L;
        curSnapSlot = 0;
        srcWidth = 0;
        srcHeight = 0;
        dstWidth = 0;
        dstHeight = 0;
    }

    private void destroyAllResources(boolean waitIdle) {
        if (waitIdle && device != null) {
            try { device.graphicsQueue().waitIdle(); } catch (Throwable ignored) {}
        }
        if (hudTarget != null) {
            try { hudTarget.destroyBuffers(); } catch (Throwable ignored) {}
            hudTarget = null;
        }
        if (screenshotTarget != null) {
            try { screenshotTarget.destroyBuffers(); } catch (Throwable ignored) {}
            screenshotTarget = null;
        }
        destroyResolutionResources();
        if (vma != 0L) {
            destroyBuffer(paramsUboBuffer, paramsUboAlloc);
            paramsUboBuffer = 0L;
            paramsUboAlloc = 0L;
            paramsUboMappedAddr = 0L;
        }
        if (vkDevice != null) {
            if (capturePipeline != 0L) { VK10.vkDestroyPipeline(vkDevice, capturePipeline, null); capturePipeline = 0L; }
            if (srRawCapturePipeline != 0L) { VK10.vkDestroyPipeline(vkDevice, srRawCapturePipeline, null); srRawCapturePipeline = 0L; }
            if (srGuidedCapturePipeline != 0L) { VK10.vkDestroyPipeline(vkDevice, srGuidedCapturePipeline, null); srGuidedCapturePipeline = 0L; }
            if (splatPipeline != 0L) { VK10.vkDestroyPipeline(vkDevice, splatPipeline, null); splatPipeline = 0L; }
            if (warpInitPipeline != 0L) { VK10.vkDestroyPipeline(vkDevice, warpInitPipeline, null); warpInitPipeline = 0L; }
            if (jfaStepPipeline != 0L) { VK10.vkDestroyPipeline(vkDevice, jfaStepPipeline, null); jfaStepPipeline = 0L; }
            if (compositePipeline != 0L) { VK10.vkDestroyPipeline(vkDevice, compositePipeline, null); compositePipeline = 0L; }
            if (silhouetteAaPipeline != 0L) { VK10.vkDestroyPipeline(vkDevice, silhouetteAaPipeline, null); silhouetteAaPipeline = 0L; }
            if (unflipPipeline != 0L) { VK10.vkDestroyPipeline(vkDevice, unflipPipeline, null); unflipPipeline = 0L; }
            if (capturePipelineLayout != 0L) { VK10.vkDestroyPipelineLayout(vkDevice, capturePipelineLayout, null); capturePipelineLayout = 0L; }
            if (warpPipelineLayout != 0L) { VK10.vkDestroyPipelineLayout(vkDevice, warpPipelineLayout, null); warpPipelineLayout = 0L; }
            if (jfaPipelineLayout != 0L) { VK10.vkDestroyPipelineLayout(vkDevice, jfaPipelineLayout, null); jfaPipelineLayout = 0L; }
            if (unflipPipelineLayout != 0L) { VK10.vkDestroyPipelineLayout(vkDevice, unflipPipelineLayout, null); unflipPipelineLayout = 0L; }
            if (captureSetLayout != 0L) { VK10.vkDestroyDescriptorSetLayout(vkDevice, captureSetLayout, null); captureSetLayout = 0L; }
            if (warpSetLayout != 0L) { VK10.vkDestroyDescriptorSetLayout(vkDevice, warpSetLayout, null); warpSetLayout = 0L; }
            if (jfaSetLayout != 0L) { VK10.vkDestroyDescriptorSetLayout(vkDevice, jfaSetLayout, null); jfaSetLayout = 0L; }
            if (unflipSetLayout != 0L) { VK10.vkDestroyDescriptorSetLayout(vkDevice, unflipSetLayout, null); unflipSetLayout = 0L; }
            if (descriptorPool != 0L) { VK10.vkDestroyDescriptorPool(vkDevice, descriptorPool, null); descriptorPool = 0L; unflipSet = VK10.VK_NULL_HANDLE; }
            if (linearSampler != 0L) { VK10.vkDestroySampler(vkDevice, linearSampler, null); linearSampler = 0L; }
            if (nearestSampler != 0L) { VK10.vkDestroySampler(vkDevice, nearestSampler, null); nearestSampler = 0L; }
        }
        pipelinesReady = false;
    }

    private void destroyView(long view) {
        if (view != VK10.VK_NULL_HANDLE) {
            VK10.vkDestroyImageView(vkDevice, view, null);
        }
    }

    private void destroyImage(long image, long alloc) {
        if (image != VK10.VK_NULL_HANDLE && alloc != 0L) {
            Vma.vmaDestroyImage(vma, image, alloc);
        }
    }

    private void destroyBuffer(long buf, long alloc) {
        if (buf != VK10.VK_NULL_HANDLE && alloc != 0L) {
            Vma.vmaDestroyBuffer(vma, buf, alloc);
        }
    }

    private void tripFault(String reason, Throwable t) {
        this.faulted = true;
        FrameWarpState.INSTANCE.setFault(reason);
        ReflexClient.LOGGER.error("[Reflex FrameWarp] Vulkan 引擎异常，已自动熔断并回退原版路径 ({}): {}", reason, t.toString(), t);
    }

    private static void checkVk(int res, String op) {
        if (res != VK10.VK_SUCCESS) {
            throw new IllegalStateException(op + " failed with VkResult=" + res);
        }
    }

    private static int divUp(int n, int d) {
        return (n + d - 1) / d;
    }
}
//?}