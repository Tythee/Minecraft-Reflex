package io.tythee.warp;

//? if gte_26_4 {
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
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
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

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * MC 26.4 RenderPearl Vulkan 软件 Frame Warp 计算管线引擎。
 *
 * <p>职责：
 * <ul>
 *   <li>使用 LWJGL Shaderc 在首次启用时将 3 个 GLSL 450 Compute Shader 编译为 SPIR-V 并创建 Vulkan Compute Pipeline；</li>
 *   <li>管理帧内快照纹理（{@code snapColor / snapDepth / snapHandMask}）、6DoF Reversed-Z 原子深度缓冲（{@code depthAtomicBuf}）、
 *       输出存储纹理（{@code warpOutStorage}）及可供 {@code GpuSurface#blitFromTexture} 直接上屏的 {@code warpOutPresent}；</li>
 *   <li>维护独立的 {@link TextureTarget}（{@code hudTarget}）用于 HUD 与世界画面分离渲染；</li>
 *   <li>使用 4 槽 UBO 环形缓冲 + 多槽 DescriptorSet 环形池，与 MC 26.4 的 {@code MAX_SUBMITS_IN_FLIGHT = 2} 并发提交完全无竞争。</li>
 * </ul>
 * </p>
 */
public final class VulkanFrameWarpEngine {
    public static final VulkanFrameWarpEngine INSTANCE = new VulkanFrameWarpEngine();

    private static final int WORKGROUP_SIZE = 16;
    private static final int CAPTURE_RING_SIZE = 8;
    private static final int WARP_RING_SIZE = 4;
    private static final int MAX_PYR_LEVELS = 14;
    /** std140 WarpParams 为 432 字节（6×mat4 + 3×vec4），按 512 字节步进满足所有 GPU 的 minUniformBufferOffsetAlignment (<=256)。 */
    private static final int UBO_STRIDE_BYTES = 512;
    private static final int UBO_USED_BYTES = 432;
    private static final int SNAP_SLOT_COUNT = FrameMailbox.SLOT_COUNT;

    private VulkanDevice device = null;
    private VkDevice vkDevice = null;
    private long vma = 0L;

    private boolean pipelinesReady = false;
    private boolean faulted = false;

    // 静态 Vulkan 对象（设备生命周期）
    private long linearSampler = VK10.VK_NULL_HANDLE;
    private long nearestSampler = VK10.VK_NULL_HANDLE;
    private long captureSetLayout = VK10.VK_NULL_HANDLE;
    private long capturePipelineLayout = VK10.VK_NULL_HANDLE;
    private long capturePipeline = VK10.VK_NULL_HANDLE;
    private long warpSetLayout = VK10.VK_NULL_HANDLE;
    private long warpPipelineLayout = VK10.VK_NULL_HANDLE;
    private long splatPipeline = VK10.VK_NULL_HANDLE;
    private long warpInitPipeline = VK10.VK_NULL_HANDLE;
    private long compositePipeline = VK10.VK_NULL_HANDLE;
    private long pyrSetLayout = VK10.VK_NULL_HANDLE;
    private long pyrPipelineLayout = VK10.VK_NULL_HANDLE;
    private long pyrPullPipeline = VK10.VK_NULL_HANDLE;
    private long pyrPushPipeline = VK10.VK_NULL_HANDLE;
    private long descriptorPool = VK10.VK_NULL_HANDLE;
    private final long[] captureSets = new long[CAPTURE_RING_SIZE];
    private final long[] warpSets = new long[WARP_RING_SIZE];
    private final long[] pyrPullSets = new long[MAX_PYR_LEVELS];
    private final long[] pyrPushSets = new long[MAX_PYR_LEVELS];
    private int captureRingCursor = 0;
    private int warpRingCursor = 0;

    // 持久映射的 Host-Visible UBO 环形缓冲
    private long paramsUboBuffer = VK10.VK_NULL_HANDLE;
    private long paramsUboAlloc = VK10.VK_NULL_HANDLE;
    private long paramsUboMappedAddr = 0L;

    // 分辨率相关资源（4 槽环形快照 + 深度感知 Push-Pull 金字塔）
    private int resWidth = 0;
    private int resHeight = 0;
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

    private int pyrLevels = 0;
    private final int[] pyrWidths = new int[MAX_PYR_LEVELS];
    private final int[] pyrHeights = new int[MAX_PYR_LEVELS];
    private long pyrColorImage = VK10.VK_NULL_HANDLE;
    private long pyrColorAlloc = VK10.VK_NULL_HANDLE;
    private final long[] pyrColorViews = new long[MAX_PYR_LEVELS];
    private long pyrDepthImage = VK10.VK_NULL_HANDLE;
    private long pyrDepthAlloc = VK10.VK_NULL_HANDLE;
    private final long[] pyrDepthViews = new long[MAX_PYR_LEVELS];

    private long warpOutStorageImage = VK10.VK_NULL_HANDLE;
    private long warpOutStorageAlloc = VK10.VK_NULL_HANDLE;
    private long warpOutStorageView = VK10.VK_NULL_HANDLE;

    private long depthAtomicBuffer = VK10.VK_NULL_HANDLE;
    private long depthAtomicAlloc = VK10.VK_NULL_HANDLE;
    private long histDepthAtomicBuffer = VK10.VK_NULL_HANDLE;
    private long histDepthAtomicAlloc = VK10.VK_NULL_HANDLE;
    private long depthAtomicBytes = 0L;

    private GpuTexture warpOutPresentTexture = null;
    private GpuTextureView warpOutPresentView = null;
    private TextureTarget hudTarget = null;

    // Iris 外部深度纹理的临时 ImageView 缓存（vkImage -> vkImageView）
    private final Map<Long, Long> externalDepthViewCache = new HashMap<>();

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

    public boolean isReadyForAsync() {
        return isAvailable() && pipelinesReady && resWidth > 0 && resHeight > 0
                && warpOutStorageImage != VK10.VK_NULL_HANDLE
                && depthAtomicBuffer != VK10.VK_NULL_HANDLE
                && pyrLevels >= 2
                && pyrColorImage != VK10.VK_NULL_HANDLE
                && pyrDepthImage != VK10.VK_NULL_HANDLE;
    }

    VulkanDevice getVulkanDevice() { return device; }
    int getResWidth() { return resWidth; }
    int getResHeight() { return resHeight; }
    long getLinearSampler() { return linearSampler; }
    long getNearestSampler() { return nearestSampler; }
    long getWarpSetLayout() { return warpSetLayout; }
    long getWarpPipelineLayout() { return warpPipelineLayout; }
    long getSplatPipeline() { return splatPipeline; }
    long getWarpInitPipeline() { return warpInitPipeline; }
    long getCompositePipeline() { return compositePipeline; }
    long getPyrPipelineLayout() { return pyrPipelineLayout; }
    long getPyrPullPipeline() { return pyrPullPipeline; }
    long getPyrPushPipeline() { return pyrPushPipeline; }
    int getPyrLevels() { return pyrLevels; }
    int getPyrWidth(int level) { return pyrWidths[level]; }
    int getPyrHeight(int level) { return pyrHeights[level]; }
    long getPyrColorView(int level) { return pyrColorViews[level]; }
    long getPyrDepthView(int level) { return pyrDepthViews[level]; }
    long getPyrPullSet(int srcLevel) { return pyrPullSets[srcLevel]; }
    long getPyrPushSet(int fineLevelMinusOne) { return pyrPushSets[fineLevelMinusOne]; }
    long getSnapColorView(int slot) { return snapColorViews[slot]; }
    long getSnapDepthView(int slot) { return snapDepthViews[slot]; }
    long getSnapHandMaskView(int slot) { return snapHandMaskViews[slot]; }
    long getSnapHudView(int slot) { return snapHudViews[slot]; }
    long getWarpOutStorageImage() { return warpOutStorageImage; }
    long getWarpOutStorageView() { return warpOutStorageView; }
    long getDepthAtomicBuffer() { return depthAtomicBuffer; }
    long getHistDepthAtomicBuffer() { return histDepthAtomicBuffer; }
    long getDepthAtomicBytes() { return depthAtomicBytes; }

    /**
     * 懒初始化计算管线及匹配指定分辨率的 GPU 资源。
     */
    public synchronized boolean ensureReady(VulkanCommandEncoder encoder, int width, int height) {
        if (!isAvailable() || encoder == null || width <= 0 || height <= 0) {
            return false;
        }
        try {
            if (!pipelinesReady) {
                createStaticResources();
                pipelinesReady = true;
                ReflexClient.LOGGER.info("[Reflex FrameWarp] Vulkan Compute 管线编译与初始化完成 (3DoF/6DoF + Iris 深度适配)");
            }
            if (resWidth != width || resHeight != height || warpOutPresentView == null) {
                recreateResolutionResources(encoder, width, height);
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
        int slot = (targetSlot >= 0 && targetSlot < SNAP_SLOT_COUNT) ? targetSlot : curSnapSlot;
        if (!pipelinesReady || faulted || encoder == null || !(mainDepth instanceof VulkanGpuTexture)) {
            return false;
        }
        if (mainDepth.getWidth(0) != resWidth || mainDepth.getHeight(0) != resHeight) {
            return false;
        }
        try {
            VulkanGpuTexture mainDepthVk = (VulkanGpuTexture) mainDepth;
            long mainDepthView = getOrCreateDepthImageView(mainDepthVk);

            long irisNoTransView = mainDepthView;
            long irisNoHandView = mainDepthView;
            int effectiveMode = mode;
            if (mode == 1) {
                if (irisNoTransDepth instanceof VulkanGpuTexture && irisNoHandDepth instanceof VulkanGpuTexture
                        && irisNoTransDepth.getWidth(0) == resWidth && irisNoTransDepth.getHeight(0) == resHeight
                        && irisNoHandDepth.getWidth(0) == resWidth && irisNoHandDepth.getHeight(0) == resHeight) {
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
                IntBuffer pc = stack.ints(resWidth, resHeight, effectiveMode, 0);
                VK10.vkCmdPushConstants(cb, capturePipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
                VK10.vkCmdDispatch(cb, divUp(resWidth, WORKGROUP_SIZE), divUp(resHeight, WORKGROUP_SIZE), 1);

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
     * 拷贝世界颜色（后处理完成、2D HUD 渲染之前）到 {@code snapColor}。
     */
    public synchronized boolean recordCaptureWorldColor(VulkanCommandEncoder encoder, GpuTexture mainColor, int targetSlot) {
        int slot = (targetSlot >= 0 && targetSlot < SNAP_SLOT_COUNT) ? targetSlot : curSnapSlot;
        return recordCopyColorToSlot(encoder, mainColor, snapColorImages[slot], "captureColor");
    }

    /** 拷贝本帧独立透明 HUD 颜色到指定信箱槽位，确保异步接收器读取时与主线程下一帧 HUD 清空/绘制零竞争。 */
    public synchronized boolean recordCaptureHudColor(VulkanCommandEncoder encoder, GpuTexture hudColor, int targetSlot) {
        if (targetSlot < 0 || targetSlot >= SNAP_SLOT_COUNT) {
            return false;
        }
        return recordCopyColorToSlot(encoder, hudColor, snapHudImages[targetSlot], "captureHud");
    }

    private boolean recordCopyColorToSlot(VulkanCommandEncoder encoder, GpuTexture srcColor, long dstVkImage, String opName) {
        if (!pipelinesReady || faulted || encoder == null || !(srcColor instanceof VulkanGpuTexture)
                || dstVkImage == VK10.VK_NULL_HANDLE) {
            return false;
        }
        if (srcColor.getFormat() != GpuFormat.RGBA8_UNORM
                || srcColor.getWidth(0) != resWidth
                || srcColor.getHeight(0) != resHeight) {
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
            region.extent().set(resWidth, resHeight, 1);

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
     * 录制 3DoF/6DoF 重投影 + 历史帧空洞回退 + 大半径深度感知背景拉取 + 第一人称手部零畸变保留 + HUD 预乘合成，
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

            int flags = 0;
            if (use6DoF) flags |= 1;
            if (hasHud) flags |= 2;
            if (isIdentity) flags |= 4;
            if (hasHandMask) flags |= 8;
            if (hasHistory) flags |= 16;
            if (hasHistory && hasHistHandMask) flags |= 32;

            // 写入 std140 UBO（总长 432 字节）
            ByteBuffer uboBuf = MemoryUtil.memByteBuffer(paramsUboMappedAddr + uboOffset, UBO_USED_BYTES);
            invOldVP.get(0, uboBuf);
            newVP.get(64, uboBuf);
            invNewVP.get(128, uboBuf);
            oldVP.get(192, uboBuf);
            (invHistVP != null ? invHistVP : invOldVP).get(256, uboBuf);
            (histVP != null ? histVP : oldVP).get(320, uboBuf);
            uboBuf.putFloat(384, deltaPosOldMinusNew.x());
            uboBuf.putFloat(388, deltaPosOldMinusNew.y());
            uboBuf.putFloat(392, deltaPosOldMinusNew.z());
            uboBuf.putFloat(396, 0.0f);
            uboBuf.putFloat(400, histDeltaPosOldMinusNew != null ? histDeltaPosOldMinusNew.x() : 0.0f);
            uboBuf.putFloat(404, histDeltaPosOldMinusNew != null ? histDeltaPosOldMinusNew.y() : 0.0f);
            uboBuf.putFloat(408, histDeltaPosOldMinusNew != null ? histDeltaPosOldMinusNew.z() : 0.0f);
            uboBuf.putFloat(412, 0.0f);
            uboBuf.putInt(416, resWidth);
            uboBuf.putInt(420, resHeight);
            uboBuf.putInt(424, flags);
            uboBuf.putInt(428, 0);

            long hudVkView = snapColorViews[curIdx];
            if (hasHud && hudColorView instanceof VulkanGpuTextureView && !hudColorView.isClosed()) {
                hudVkView = ((VulkanGpuTextureView) hudColorView).vkImageView();
            } else if (hasHud) {
                flags &= ~2;
                uboBuf.putInt(424, flags);
            }
            Vma.vmaFlushAllocation(vma, paramsUboAlloc, uboOffset, UBO_USED_BYTES);

            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkDescriptorBufferInfo.Buffer uboInfo = VkDescriptorBufferInfo.calloc(1, stack);
                uboInfo.buffer(paramsUboBuffer).offset(uboOffset).range(UBO_USED_BYTES);

                VkDescriptorBufferInfo.Buffer ssboInfo = VkDescriptorBufferInfo.calloc(1, stack);
                ssboInfo.buffer(depthAtomicBuffer).offset(0L).range(depthAtomicBytes);

                VkDescriptorBufferInfo.Buffer histSsboInfo = VkDescriptorBufferInfo.calloc(1, stack);
                histSsboInfo.buffer(histDepthAtomicBuffer).offset(0L).range(depthAtomicBytes);

                int l1 = (pyrLevels >= 2) ? 1 : 0;
                VkDescriptorImageInfo.Buffer imgInfos = VkDescriptorImageInfo.calloc(12, stack);
                imgInfos.get(0).sampler(linearSampler).imageView(snapColorViews[curIdx]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(1).sampler(nearestSampler).imageView(snapDepthViews[curIdx]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(2).sampler(nearestSampler).imageView(snapHandMaskViews[curIdx]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(3).sampler(nearestSampler).imageView(hudVkView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(4).sampler(VK10.VK_NULL_HANDLE).imageView(warpOutStorageView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(5).sampler(linearSampler).imageView(snapColorViews[histIdx]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(6).sampler(nearestSampler).imageView(snapDepthViews[histIdx]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(7).sampler(nearestSampler).imageView(snapHandMaskViews[histIdx]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(8).sampler(VK10.VK_NULL_HANDLE).imageView(pyrColorViews[0]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(9).sampler(VK10.VK_NULL_HANDLE).imageView(pyrDepthViews[0]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(10).sampler(VK10.VK_NULL_HANDLE).imageView(pyrColorViews[l1]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                imgInfos.get(11).sampler(VK10.VK_NULL_HANDLE).imageView(pyrDepthViews[l1]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

                VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(15, stack);
                writes.get(0).sType$Default().dstSet(set).dstBinding(0).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(uboInfo);
                for (int i = 0; i < 4; i++) {
                    writes.get(1 + i).sType$Default().dstSet(set).dstBinding(1 + i).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(i), 1));
                }
                writes.get(5).sType$Default().dstSet(set).dstBinding(5).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(ssboInfo);
                writes.get(6).sType$Default().dstSet(set).dstBinding(6).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(4), 1));
                for (int i = 0; i < 3; i++) {
                    writes.get(7 + i).sType$Default().dstSet(set).dstBinding(7 + i).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(5 + i), 1));
                }
                writes.get(10).sType$Default().dstSet(set).dstBinding(10).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(histSsboInfo);
                for (int i = 0; i < 4; i++) {
                    writes.get(11 + i).sType$Default().dstSet(set).dstBinding(11 + i).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                            .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(8 + i), 1));
                }
                VK10.vkUpdateDescriptorSets(vkDevice, writes, null);

                VkCommandBuffer cb = encoder.allocateAndBeginTransientCommandBuffer();
                VulkanCommandEncoder.memoryBarrier(cb, stack);

                int gx = divUp(resWidth, WORKGROUP_SIZE);
                int gy = divUp(resHeight, WORKGROUP_SIZE);
                LongBuffer setBuf = stack.longs(set);

                if (!isIdentity) {
                    if (use6DoF) {
                        VK10.vkCmdFillBuffer(cb, depthAtomicBuffer, 0L, depthAtomicBytes, 0);
                        if (hasHistory) {
                            VK10.vkCmdFillBuffer(cb, histDepthAtomicBuffer, 0L, depthAtomicBytes, 0);
                        }
                        VulkanCommandEncoder.memoryBarrier(cb, stack);

                        VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, splatPipeline);
                        VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpPipelineLayout, 0, setBuf, null);
                        VK10.vkCmdDispatch(cb, gx, gy, 1);
                        VulkanCommandEncoder.memoryBarrier(cb, stack);
                    }

                    // Pass 1: 重投影与历史帧回退写入金字塔 L0
                    VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpInitPipeline);
                    VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpPipelineLayout, 0, setBuf, null);
                    VK10.vkCmdDispatch(cb, gx, gy, 1);
                    VulkanCommandEncoder.memoryBarrier(cb, stack);

                    // Pass 2: 深度感知 Pull（L0 -> L1 -> ... -> L[pyrLevels-1]）
                    if (pyrLevels >= 2) {
                        IntBuffer pc = stack.mallocInt(4);
                        LongBuffer pyrSetBuf = stack.mallocLong(1);
                        VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pyrPullPipeline);
                        for (int lvl = 0; lvl < pyrLevels - 1; lvl++) {
                            int sw = pyrWidths[lvl];
                            int sh = pyrHeights[lvl];
                            int dw = pyrWidths[lvl + 1];
                            int dh = pyrHeights[lvl + 1];
                            pyrSetBuf.put(0, pyrPullSets[lvl]);
                            VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pyrPipelineLayout, 0, pyrSetBuf, null);
                            pc.put(0, sw).put(1, sh).put(2, dw).put(3, dh);
                            VK10.vkCmdPushConstants(cb, pyrPipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
                            VK10.vkCmdDispatch(cb, divUp(dw, WORKGROUP_SIZE), divUp(dh, WORKGROUP_SIZE), 1);
                            VulkanCommandEncoder.memoryBarrier(cb, stack);
                        }

                        // Pass 3: 深度感知 Push（L[pyrLevels-1] -> ... -> L1；最后一级 L1->L0 融合进 Composite）
                        if (pyrLevels >= 3) {
                            VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pyrPushPipeline);
                            for (int fine = pyrLevels - 2; fine >= 1; fine--) {
                                int cw = pyrWidths[fine + 1];
                                int ch = pyrHeights[fine + 1];
                                int fw = pyrWidths[fine];
                                int fh = pyrHeights[fine];
                                pyrSetBuf.put(0, pyrPushSets[fine - 1]);
                                VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pyrPipelineLayout, 0, pyrSetBuf, null);
                                pc.put(0, cw).put(1, ch).put(2, fw).put(3, fh);
                                VK10.vkCmdPushConstants(cb, pyrPipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
                                VK10.vkCmdDispatch(cb, divUp(fw, WORKGROUP_SIZE), divUp(fh, WORKGROUP_SIZE), 1);
                                VulkanCommandEncoder.memoryBarrier(cb, stack);
                            }
                        }
                    }
                }

                VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, compositePipeline);
                VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpPipelineLayout, 0, setBuf, null);
                VK10.vkCmdDispatch(cb, gx, gy, 1);
                VulkanCommandEncoder.memoryBarrier(cb, stack);

                long presentVkImage = ((VulkanGpuTexture) warpOutPresentTexture).vkImage();
                VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
                region.srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                region.srcOffset().set(0, 0, 0);
                region.dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                region.dstOffset().set(0, 0, 0);
                region.extent().set(resWidth, resHeight, 1);

                VK10.vkCmdCopyImage(
                        cb,
                        warpOutStorageImage, VK10.VK_IMAGE_LAYOUT_GENERAL,
                        presentVkImage, VK10.VK_IMAGE_LAYOUT_GENERAL,
                        region);
                VulkanCommandEncoder.memoryBarrier(cb, stack);

                checkVk(VK12.vkEndCommandBuffer(cb), "vkEndCommandBuffer(warpComposite)");
                encoder.execute(cb);
            }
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
            capPc.stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(16);
            capturePipelineLayout = createPipelineLayout(stack, captureSetLayout, capPc);

            // Warp set layout: 1 UBO + 4 current samplers + 1 current SSBO + 1 out storage + 3 history samplers + 1 history SSBO + 4 pyramid L0/L1 storage images
            VkDescriptorSetLayoutBinding.Buffer warpBindings = VkDescriptorSetLayoutBinding.calloc(15, stack);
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
            for (int i = 11; i <= 14; i++) {
                warpBindings.get(i).binding(i).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            warpSetLayout = createSetLayout(stack, warpBindings);
            warpPipelineLayout = createPipelineLayout(stack, warpSetLayout, null);

            // Pyramid Pull/Push set layout: 4 storage images (srcColor, srcDepth, dstColor, dstDepth) + 16B push constants
            VkDescriptorSetLayoutBinding.Buffer pyrBindings = VkDescriptorSetLayoutBinding.calloc(4, stack);
            for (int i = 0; i < 4; i++) {
                pyrBindings.get(i).binding(i).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            pyrSetLayout = createSetLayout(stack, pyrBindings);
            VkPushConstantRange.Buffer pyrPc = VkPushConstantRange.calloc(1, stack);
            pyrPc.stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(16);
            pyrPipelineLayout = createPipelineLayout(stack, pyrSetLayout, pyrPc);

            // 编译 6 个 Compute Pipeline（Capture + Splat + Init + Pull + Push + Composite）
            capturePipeline = createComputePipeline("reflex_capture_mask.comp", FrameWarpShaders.CAPTURE_MASK_GLSL, capturePipelineLayout);
            splatPipeline = createComputePipeline("reflex_warp_splat.comp", FrameWarpShaders.WARP_SPLAT_DEPTH_GLSL, warpPipelineLayout);
            warpInitPipeline = createComputePipeline("reflex_warp_init.comp", FrameWarpShaders.WARP_INIT_GLSL, warpPipelineLayout);
            pyrPullPipeline = createComputePipeline("reflex_warp_pyr_pull.comp", FrameWarpShaders.WARP_PYRAMID_PULL_GLSL, pyrPipelineLayout);
            pyrPushPipeline = createComputePipeline("reflex_warp_pyr_push.comp", FrameWarpShaders.WARP_PYRAMID_PUSH_GLSL, pyrPipelineLayout);
            compositePipeline = createComputePipeline("reflex_warp_composite.comp", FrameWarpShaders.WARP_COMPOSITE_GLSL, warpPipelineLayout);

            // Descriptor Pool & Ring Sets
            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(4, stack);
            poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(WARP_RING_SIZE);
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(CAPTURE_RING_SIZE * 3 + WARP_RING_SIZE * 7);
            poolSizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(WARP_RING_SIZE * 2);
            poolSizes.get(3).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(CAPTURE_RING_SIZE * 2 + WARP_RING_SIZE * 5 + MAX_PYR_LEVELS * 2 * 4);

            VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType$Default()
                    .maxSets(CAPTURE_RING_SIZE + WARP_RING_SIZE + MAX_PYR_LEVELS * 2)
                    .pPoolSizes(poolSizes);
            LongBuffer pPool = stack.mallocLong(1);
            checkVk(VK10.vkCreateDescriptorPool(vkDevice, poolInfo, null, pPool), "vkCreateDescriptorPool");
            descriptorPool = pPool.get(0);

            allocateDescriptorSetRing(stack, captureSetLayout, captureSets);
            allocateDescriptorSetRing(stack, warpSetLayout, warpSets);
            allocateDescriptorSetRing(stack, pyrSetLayout, pyrPullSets);
            allocateDescriptorSetRing(stack, pyrSetLayout, pyrPushSets);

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

    private void recreateResolutionResources(VulkanCommandEncoder encoder, int width, int height) {
        AsyncWarpReceiver.INSTANCE.pauseAndDrain();
        if (resWidth > 0) {
            // 等待在途命令完成后再替换分辨率相关图像，避免 resize 瞬间释放正在使用的图像
            device.graphicsQueue().waitIdle();
            destroyResolutionResources();
        }
        FrameWarpController.INSTANCE.invalidateHistory();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long[] out = new long[2];
            curSnapSlot = 0;

            for (int s = 0; s < SNAP_SLOT_COUNT; s++) {
                createVmaImage2D(stack, width, height, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                        VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT, out);
                snapColorImages[s] = out[0];
                snapColorAllocs[s] = out[1];
                snapColorViews[s] = createImageView2D(stack, snapColorImages[s], VK10.VK_FORMAT_R8G8B8A8_UNORM, VK10.VK_IMAGE_ASPECT_COLOR_BIT);

                createVmaImage2D(stack, width, height, VK10.VK_FORMAT_R32_SFLOAT,
                        VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT, out);
                snapDepthImages[s] = out[0];
                snapDepthAllocs[s] = out[1];
                snapDepthViews[s] = createImageView2D(stack, snapDepthImages[s], VK10.VK_FORMAT_R32_SFLOAT, VK10.VK_IMAGE_ASPECT_COLOR_BIT);

                createVmaImage2D(stack, width, height, VK10.VK_FORMAT_R8_UINT,
                        VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT, out);
                snapHandMaskImages[s] = out[0];
                snapHandMaskAllocs[s] = out[1];
                snapHandMaskViews[s] = createImageView2D(stack, snapHandMaskImages[s], VK10.VK_FORMAT_R8_UINT, VK10.VK_IMAGE_ASPECT_COLOR_BIT);

                createVmaImage2D(stack, width, height, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                        VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT, out);
                snapHudImages[s] = out[0];
                snapHudAllocs[s] = out[1];
                snapHudViews[s] = createImageView2D(stack, snapHudImages[s], VK10.VK_FORMAT_R8G8B8A8_UNORM, VK10.VK_IMAGE_ASPECT_COLOR_BIT);
            }

            createVmaImage2D(stack, width, height, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT, out);
            warpOutStorageImage = out[0];
            warpOutStorageAlloc = out[1];
            warpOutStorageView = createImageView2D(stack, warpOutStorageImage, VK10.VK_FORMAT_R8G8B8A8_UNORM, VK10.VK_IMAGE_ASPECT_COLOR_BIT);

            // 深度感知 Push-Pull 金字塔（RGBA16F 颜色+有效性 + R32F Reversed-Z 深度，完整 mip 链直达 1x1）
            int pw = width;
            int ph = height;
            int lvlCount = 0;
            while (lvlCount < MAX_PYR_LEVELS) {
                pyrWidths[lvlCount] = pw;
                pyrHeights[lvlCount] = ph;
                lvlCount++;
                if (pw == 1 && ph == 1) {
                    break;
                }
                pw = Math.max(1, pw >> 1);
                ph = Math.max(1, ph >> 1);
            }
            pyrLevels = lvlCount;

            createVmaImage2DMip(stack, width, height, pyrLevels, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT, out);
            pyrColorImage = out[0];
            pyrColorAlloc = out[1];
            createVmaImage2DMip(stack, width, height, pyrLevels, VK10.VK_FORMAT_R32_SFLOAT,
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT, out);
            pyrDepthImage = out[0];
            pyrDepthAlloc = out[1];
            for (int lvl = 0; lvl < pyrLevels; lvl++) {
                pyrColorViews[lvl] = createImageView2DMip(stack, pyrColorImage, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, VK10.VK_IMAGE_ASPECT_COLOR_BIT, lvl);
                pyrDepthViews[lvl] = createImageView2DMip(stack, pyrDepthImage, VK10.VK_FORMAT_R32_SFLOAT, VK10.VK_IMAGE_ASPECT_COLOR_BIT, lvl);
            }
            // 预写入金字塔 Pull / Push 静态描述符集（整个分辨率生命周期内只读不变，供同步路径与异步接收器零更新复用）
            for (int lvl = 0; lvl < pyrLevels - 1; lvl++) {
                updatePyramidDescriptorSet(stack, pyrPullSets[lvl],
                        pyrColorViews[lvl], pyrDepthViews[lvl],
                        pyrColorViews[lvl + 1], pyrDepthViews[lvl + 1]);
            }
            for (int fine = 1; fine <= pyrLevels - 2; fine++) {
                updatePyramidDescriptorSet(stack, pyrPushSets[fine - 1],
                        pyrColorViews[fine + 1], pyrDepthViews[fine + 1],
                        pyrColorViews[fine], pyrDepthViews[fine]);
            }

            // 6DoF Reversed-Z 32-bit 原子深度缓冲（当前帧 + 历史帧各一份）
            depthAtomicBytes = 4L * (long) width * (long) height;
            VkBufferCreateInfo ssboCi = VkBufferCreateInfo.calloc(stack)
                    .sType$Default()
                    .size(depthAtomicBytes)
                    .usage(VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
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

            // 将全部自管 VMA 图像（4 槽 × 4 张 + warpOut + 2 张多级金字塔 = 19 张）一次性过渡为 VK_IMAGE_LAYOUT_GENERAL
            VkCommandBuffer cb = encoder.allocateAndBeginTransientCommandBuffer();
            long[] imgs = new long[SNAP_SLOT_COUNT * 4 + 3];
            int[] mipCounts = new int[SNAP_SLOT_COUNT * 4 + 3];
            int p = 0;
            for (int s = 0; s < SNAP_SLOT_COUNT; s++) {
                imgs[p] = snapColorImages[s]; mipCounts[p++] = 1;
                imgs[p] = snapDepthImages[s]; mipCounts[p++] = 1;
                imgs[p] = snapHandMaskImages[s]; mipCounts[p++] = 1;
                imgs[p] = snapHudImages[s]; mipCounts[p++] = 1;
            }
            imgs[p] = warpOutStorageImage; mipCounts[p++] = 1;
            imgs[p] = pyrColorImage; mipCounts[p++] = pyrLevels;
            imgs[p] = pyrDepthImage; mipCounts[p] = pyrLevels;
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
                        .levelCount(mipCounts[i])
                        .baseArrayLayer(0)
                        .layerCount(1);
            }
            VK10.vkCmdPipelineBarrier(
                    cb,
                    VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                    VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    0, null, null, barriers);
            checkVk(VK12.vkEndCommandBuffer(cb), "vkEndCommandBuffer(initLayouts)");
            encoder.execute(cb);

            // 标准 RenderPearl 纹理用于安全交给 GpuSurface#blitFromTexture（兼容 Vulkan 与 DXGI 表面）
            int presentUsage = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_TEXTURE_BINDING;
            warpOutPresentTexture = device.createTexture("reflex_warp_present", presentUsage, GpuFormat.RGBA8_UNORM, width, height, 1, 1);
            warpOutPresentView = device.createTextureView(warpOutPresentTexture, 0, 1);

            resWidth = width;
            resHeight = height;
        }
    }

    private long getOrCreateDepthImageView(VulkanGpuTexture depthTex) {
        long vkImage = depthTex.vkImage();
        Long cached = externalDepthViewCache.get(vkImage);
        if (cached != null) {
            return cached;
        }
        // 避免长时间切换光影/resize 累积过多旧视图：上限 16 个，超出则先同步后清缓存
        if (externalDepthViewCache.size() >= 16) {
            device.graphicsQueue().waitIdle();
            clearExternalDepthViewCache();
        }
        int vkFormat = VulkanConst.toVk(depthTex.getFormat());
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long view = createImageView2D(stack, vkImage, vkFormat, VK10.VK_IMAGE_ASPECT_DEPTH_BIT);
            externalDepthViewCache.put(vkImage, view);
            return view;
        }
    }

    private void clearExternalDepthViewCache() {
        if (vkDevice != null) {
            for (Long v : externalDepthViewCache.values()) {
                if (v != null && v != VK10.VK_NULL_HANDLE) {
                    VK10.vkDestroyImageView(vkDevice, v, null);
                }
            }
        }
        externalDepthViewCache.clear();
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

    private void updatePyramidDescriptorSet(
            MemoryStack stack, long dstSet,
            long srcColorView, long srcDepthView,
            long dstColorView, long dstDepthView) {
        VkDescriptorImageInfo.Buffer infos = VkDescriptorImageInfo.calloc(4, stack);
        infos.get(0).sampler(VK10.VK_NULL_HANDLE).imageView(srcColorView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        infos.get(1).sampler(VK10.VK_NULL_HANDLE).imageView(srcDepthView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        infos.get(2).sampler(VK10.VK_NULL_HANDLE).imageView(dstColorView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        infos.get(3).sampler(VK10.VK_NULL_HANDLE).imageView(dstDepthView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(4, stack);
        for (int i = 0; i < 4; i++) {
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
            for (int lvl = 0; lvl < MAX_PYR_LEVELS; lvl++) {
                destroyView(pyrColorViews[lvl]); pyrColorViews[lvl] = VK10.VK_NULL_HANDLE;
                destroyView(pyrDepthViews[lvl]); pyrDepthViews[lvl] = VK10.VK_NULL_HANDLE;
                pyrWidths[lvl] = 0;
                pyrHeights[lvl] = 0;
            }
            destroyView(warpOutStorageView); warpOutStorageView = VK10.VK_NULL_HANDLE;
        }
        if (vma != 0L) {
            for (int s = 0; s < SNAP_SLOT_COUNT; s++) {
                destroyImage(snapColorImages[s], snapColorAllocs[s]); snapColorImages[s] = 0L; snapColorAllocs[s] = 0L;
                destroyImage(snapDepthImages[s], snapDepthAllocs[s]); snapDepthImages[s] = 0L; snapDepthAllocs[s] = 0L;
                destroyImage(snapHandMaskImages[s], snapHandMaskAllocs[s]); snapHandMaskImages[s] = 0L; snapHandMaskAllocs[s] = 0L;
                destroyImage(snapHudImages[s], snapHudAllocs[s]); snapHudImages[s] = 0L; snapHudAllocs[s] = 0L;
            }
            destroyImage(pyrColorImage, pyrColorAlloc); pyrColorImage = 0L; pyrColorAlloc = 0L;
            destroyImage(pyrDepthImage, pyrDepthAlloc); pyrDepthImage = 0L; pyrDepthAlloc = 0L;
            destroyImage(warpOutStorageImage, warpOutStorageAlloc); warpOutStorageImage = 0L; warpOutStorageAlloc = 0L;
            destroyBuffer(depthAtomicBuffer, depthAtomicAlloc); depthAtomicBuffer = 0L; depthAtomicAlloc = 0L;
            destroyBuffer(histDepthAtomicBuffer, histDepthAtomicAlloc); histDepthAtomicBuffer = 0L; histDepthAtomicAlloc = 0L;
        }
        clearExternalDepthViewCache();
        pyrLevels = 0;
        depthAtomicBytes = 0L;
        curSnapSlot = 0;
        resWidth = 0;
        resHeight = 0;
    }

    private void destroyAllResources(boolean waitIdle) {
        if (waitIdle && device != null) {
            try { device.graphicsQueue().waitIdle(); } catch (Throwable ignored) {}
        }
        if (hudTarget != null) {
            try { hudTarget.destroyBuffers(); } catch (Throwable ignored) {}
            hudTarget = null;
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
            if (splatPipeline != 0L) { VK10.vkDestroyPipeline(vkDevice, splatPipeline, null); splatPipeline = 0L; }
            if (warpInitPipeline != 0L) { VK10.vkDestroyPipeline(vkDevice, warpInitPipeline, null); warpInitPipeline = 0L; }
            if (pyrPullPipeline != 0L) { VK10.vkDestroyPipeline(vkDevice, pyrPullPipeline, null); pyrPullPipeline = 0L; }
            if (pyrPushPipeline != 0L) { VK10.vkDestroyPipeline(vkDevice, pyrPushPipeline, null); pyrPushPipeline = 0L; }
            if (compositePipeline != 0L) { VK10.vkDestroyPipeline(vkDevice, compositePipeline, null); compositePipeline = 0L; }
            if (capturePipelineLayout != 0L) { VK10.vkDestroyPipelineLayout(vkDevice, capturePipelineLayout, null); capturePipelineLayout = 0L; }
            if (warpPipelineLayout != 0L) { VK10.vkDestroyPipelineLayout(vkDevice, warpPipelineLayout, null); warpPipelineLayout = 0L; }
            if (pyrPipelineLayout != 0L) { VK10.vkDestroyPipelineLayout(vkDevice, pyrPipelineLayout, null); pyrPipelineLayout = 0L; }
            if (captureSetLayout != 0L) { VK10.vkDestroyDescriptorSetLayout(vkDevice, captureSetLayout, null); captureSetLayout = 0L; }
            if (warpSetLayout != 0L) { VK10.vkDestroyDescriptorSetLayout(vkDevice, warpSetLayout, null); warpSetLayout = 0L; }
            if (pyrSetLayout != 0L) { VK10.vkDestroyDescriptorSetLayout(vkDevice, pyrSetLayout, null); pyrSetLayout = 0L; }
            if (descriptorPool != 0L) { VK10.vkDestroyDescriptorPool(vkDevice, descriptorPool, null); descriptorPool = 0L; }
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