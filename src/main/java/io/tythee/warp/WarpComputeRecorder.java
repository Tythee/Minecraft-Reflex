package io.tythee.warp;

//? if gte_26_3 {
import org.joml.Matrix4fc;
import org.joml.Vector3fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;

/**
 * Frame Warp 共享无状态 Vulkan Compute 录制器与 std140 {@code WarpParams} UBO 编码器。
 *
 * <p>作为 {@link VulkanFrameWarpEngine}（同步回退 / 中心裁切）与 {@link AsyncWarpReceiver}（独立异步接收线程）
 * 的唯一公共契约，集中维护：
 * <ul>
 *   <li>448 字节 std140 {@code WarpParams} 布局与标志位编码；</li>
 *   <li>15 槽位 Warp DescriptorSet 绑定；</li>
 *   <li>Splat → Init → Depth-Aware Push-Pull 金字塔 → Composite 完整计算 Pass 录制。</li>
 * </ul>
 * </p>
 */
final class WarpComputeRecorder {
    static final int WORKGROUP_SIZE = 16;
    /** std140 WarpParams 总长 448 字节（6×mat4 + 4×vec4/ivec4），按 512 字节步进满足所有 GPU 的 minUniformBufferOffsetAlignment (<=256)。 */
    static final int UBO_STRIDE_BYTES = 512;
    static final int UBO_USED_BYTES = 448;

    static final int FLAG_USE_6DOF = 1;
    static final int FLAG_HAS_HUD = 2;
    static final int FLAG_IS_IDENTITY = 4;
    static final int FLAG_HAS_HAND_MASK = 8;
    static final int FLAG_HAS_HISTORY = 16;
    static final int FLAG_HAS_HIST_HAND_MASK = 32;
    static final int FLAG_FLIP_Y = 64;
    static final int FLAG_SWIZZLE_BGRA = 128;

    @FunctionalInterface
    interface BarrierEmitter {
        /**
         * 在相邻计算/传输 Pass 之间插入内存屏障。
         *
         * @param cb                    当前录制中的命令缓冲
         * @param stack                 当前栈分配器
         * @param fromTransfer          true 表示前序为 {@code vkCmdFillBuffer} 等 Transfer 写入；false 表示 Compute Shader 写入
         * @param needComputeWriteAfter true 表示后续 Compute Pass 同时有读与写（如金字塔 Push/Pull 链）
         * @param forIndirect           true 表示前序写出了 {@code vkCmdDispatchIndirect} 参数，需要同步到 {@code DRAW_INDIRECT} 阶段
         */
        void emit(VkCommandBuffer cb, MemoryStack stack, boolean fromTransfer, boolean needComputeWriteAfter, boolean forIndirect);
    }

    private WarpComputeRecorder() {
    }

    static int divUp(int n, int d) {
        return (n + d - 1) / d;
    }

    static int packFlags(
            boolean use6DoF,
            boolean hasHud,
            boolean isIdentity,
            boolean hasHandMask,
            boolean hasHistory,
            boolean hasHistHandMask) {
        return packFlags(use6DoF, hasHud, isIdentity, hasHandMask, hasHistory, hasHistHandMask, false, false);
    }

    static int packFlags(
            boolean use6DoF,
            boolean hasHud,
            boolean isIdentity,
            boolean hasHandMask,
            boolean hasHistory,
            boolean hasHistHandMask,
            boolean flipY,
            boolean swizzleBgra) {
        int flags = 0;
        if (use6DoF) flags |= FLAG_USE_6DOF;
        if (hasHud) flags |= FLAG_HAS_HUD;
        if (isIdentity) flags |= FLAG_IS_IDENTITY;
        if (hasHandMask) flags |= FLAG_HAS_HAND_MASK;
        if (hasHistory) flags |= FLAG_HAS_HISTORY;
        if (hasHistory && hasHistHandMask) flags |= FLAG_HAS_HIST_HAND_MASK;
        if (flipY) flags |= FLAG_FLIP_Y;
        if (swizzleBgra) flags |= FLAG_SWIZZLE_BGRA;
        return flags;
    }

    /** 将 {@code WarpParams} 按严格 std140 布局写入指定堆外映射地址（共 {@value #UBO_USED_BYTES} 字节）。 */
    static void writeWarpParamsUbo(
            long mappedAddr,
            int dstWidth,
            int dstHeight,
            int srcWidth,
            int srcHeight,
            int marginX,
            int marginY,
            int flags,
            Matrix4fc invOldVP,
            Matrix4fc newVP,
            Matrix4fc invNewVP,
            Matrix4fc oldVP,
            Matrix4fc invHistVP,
            Matrix4fc histVP,
            Vector3fc deltaPosOldMinusNew,
            Vector3fc histDeltaPosOldMinusNew) {
        ByteBuffer uboBuf = MemoryUtil.memByteBuffer(mappedAddr, UBO_USED_BYTES);
        invOldVP.get(0, uboBuf);
        newVP.get(64, uboBuf);
        invNewVP.get(128, uboBuf);
        oldVP.get(192, uboBuf);
        (invHistVP != null ? invHistVP : invOldVP).get(256, uboBuf);
        (histVP != null ? histVP : oldVP).get(320, uboBuf);
        uboBuf.putFloat(384, deltaPosOldMinusNew != null ? deltaPosOldMinusNew.x() : 0.0f);
        uboBuf.putFloat(388, deltaPosOldMinusNew != null ? deltaPosOldMinusNew.y() : 0.0f);
        uboBuf.putFloat(392, deltaPosOldMinusNew != null ? deltaPosOldMinusNew.z() : 0.0f);
        uboBuf.putFloat(396, 0.0f);
        uboBuf.putFloat(400, histDeltaPosOldMinusNew != null ? histDeltaPosOldMinusNew.x() : 0.0f);
        uboBuf.putFloat(404, histDeltaPosOldMinusNew != null ? histDeltaPosOldMinusNew.y() : 0.0f);
        uboBuf.putFloat(408, histDeltaPosOldMinusNew != null ? histDeltaPosOldMinusNew.z() : 0.0f);
        uboBuf.putFloat(412, 0.0f);
        uboBuf.putInt(416, dstWidth);
        uboBuf.putInt(420, dstHeight);
        uboBuf.putInt(424, flags);
        uboBuf.putInt(428, 0);
        uboBuf.putInt(432, srcWidth);
        uboBuf.putInt(436, srcHeight);
        uboBuf.putInt(440, marginX);
        uboBuf.putInt(444, marginY);
    }

    /** 绑定 14 槽位 Warp DescriptorSet（UBO + 当前/历史世界快照 + HUD + 原子深度 SSBO + 输出 + 金字塔 L1 + 间接空洞调度缓冲）。 */
    static void updateWarpDescriptorSet(
            VkDevice vkDevice,
            MemoryStack stack,
            long descriptorSet,
            long uboBuffer,
            long uboOffset,
            VulkanFrameWarpEngine engine,
            int curIdx,
            int histIdx,
            long hudVkView) {
        VkDescriptorBufferInfo.Buffer uboInfo = VkDescriptorBufferInfo.calloc(1, stack);
        uboInfo.buffer(uboBuffer).offset(uboOffset).range(UBO_USED_BYTES);

        VkDescriptorBufferInfo.Buffer ssboInfo = VkDescriptorBufferInfo.calloc(1, stack);
        ssboInfo.buffer(engine.getDepthAtomicBuffer()).offset(0L).range(engine.getDepthAtomicBytes());

        VkDescriptorBufferInfo.Buffer histSsboInfo = VkDescriptorBufferInfo.calloc(1, stack);
        histSsboInfo.buffer(engine.getHistDepthAtomicBuffer()).offset(0L).range(engine.getDepthAtomicBytes());

        VkDescriptorBufferInfo.Buffer holeSsboInfo = VkDescriptorBufferInfo.calloc(1, stack);
        holeSsboInfo.buffer(engine.getHoleIndirectBuffer()).offset(0L).range(VulkanFrameWarpEngine.HOLE_INDIRECT_BYTES);

        long linearSampler = engine.getLinearSampler();
        long nearestSampler = engine.getNearestSampler();

        VkDescriptorImageInfo.Buffer imgInfos = VkDescriptorImageInfo.calloc(10, stack);
        imgInfos.get(0).sampler(linearSampler).imageView(engine.getSnapColorView(curIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(1).sampler(nearestSampler).imageView(engine.getSnapDepthView(curIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(2).sampler(nearestSampler).imageView(engine.getSnapHandMaskView(curIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(3).sampler(nearestSampler).imageView(hudVkView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(4).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getWarpOutStorageView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(5).sampler(linearSampler).imageView(engine.getSnapColorView(histIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(6).sampler(nearestSampler).imageView(engine.getSnapDepthView(histIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(7).sampler(nearestSampler).imageView(engine.getSnapHandMaskView(histIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(8).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getPyrColorView(0)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(9).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getPyrDepthView(0)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(14, stack);
        writes.get(0).sType$Default().dstSet(descriptorSet).dstBinding(0).descriptorCount(1)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(uboInfo);
        for (int i = 0; i < 4; i++) {
            writes.get(1 + i).sType$Default().dstSet(descriptorSet).dstBinding(1 + i).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(i), 1));
        }
        writes.get(5).sType$Default().dstSet(descriptorSet).dstBinding(5).descriptorCount(1)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(ssboInfo);
        writes.get(6).sType$Default().dstSet(descriptorSet).dstBinding(6).descriptorCount(1)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(4), 1));
        for (int i = 0; i < 3; i++) {
            writes.get(7 + i).sType$Default().dstSet(descriptorSet).dstBinding(7 + i).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(5 + i), 1));
        }
        writes.get(10).sType$Default().dstSet(descriptorSet).dstBinding(10).descriptorCount(1)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(histSsboInfo);
        for (int i = 0; i < 2; i++) {
            writes.get(11 + i).sType$Default().dstSet(descriptorSet).dstBinding(11 + i).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(8 + i), 1));
        }
        writes.get(13).sType$Default().dstSet(descriptorSet).dstBinding(13).descriptorCount(1)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(holeSsboInfo);
        VK10.vkUpdateDescriptorSets(vkDevice, writes, null);
    }

    /**
     * 录制完整 Frame Warp Compute 管线：
     * <ul>
     *   <li>恒等帧（{@code isIdentity == true}）：单次 Composite 中心裁切 + HUD 直出，零空洞缓冲清零与零金字塔；</li>
     *   <li>非恒等帧：可选 6DoF Splat → 单 Pass 直出 {@code WARP_INIT}（同时片上归约 L1 与检测内部遮挡空洞）→
     *       全 GPU 间接调度的紧凑 4 级 Push-Pull 金字塔与稀疏补洞（无内部空洞时零工作组自动跳过，彻底省去 10+ 级冗余屏障与显存带宽）。</li>
     * </ul>
     */
    static void recordWarpComputePasses(
            VkCommandBuffer cb,
            MemoryStack stack,
            VulkanFrameWarpEngine engine,
            long descriptorSet,
            int srcWidth,
            int srcHeight,
            int dstWidth,
            int dstHeight,
            boolean isIdentity,
            boolean use6DoF,
            boolean hasHistory,
            BarrierEmitter barrier) {
        int srcGx = divUp(srcWidth, WORKGROUP_SIZE);
        int srcGy = divUp(srcHeight, WORKGROUP_SIZE);
        int dstGx = divUp(dstWidth, WORKGROUP_SIZE);
        int dstGy = divUp(dstHeight, WORKGROUP_SIZE);
        LongBuffer setBuf = stack.longs(descriptorSet);
        long warpLayout = engine.getWarpPipelineLayout();

        if (isIdentity) {
            VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getCompositePipeline());
            VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpLayout, 0, setBuf, null);
            VK10.vkCmdDispatch(cb, dstGx, dstGy, 1);
            return;
        }

        long holeBuf = engine.getHoleIndirectBuffer();
        VK10.vkCmdFillBuffer(cb, holeBuf, 0L, VulkanFrameWarpEngine.HOLE_INDIRECT_BYTES, 0);
        if (use6DoF) {
            VK10.vkCmdFillBuffer(cb, engine.getDepthAtomicBuffer(), 0L, engine.getDepthAtomicBytes(), 0);
            if (hasHistory) {
                VK10.vkCmdFillBuffer(cb, engine.getHistDepthAtomicBuffer(), 0L, engine.getDepthAtomicBytes(), 0);
            }
            barrier.emit(cb, stack, true, true, false);

            VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getSplatPipeline());
            VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpLayout, 0, setBuf, null);
            VK10.vkCmdDispatch(cb, srcGx, srcGy, 1);
            barrier.emit(cb, stack, false, true, false);
        } else {
            barrier.emit(cb, stack, true, true, false);
        }

        // Pass 1: 单 Pass 直出有效世界/手部/离屏边缘 + HUD，片上归约写出半分辨率 L1 并按需填充间接空洞调度表
        VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getWarpInitPipeline());
        VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpLayout, 0, setBuf, null);
        VK10.vkCmdDispatch(cb, dstGx, dstGy, 1);
        barrier.emit(cb, stack, false, true, true);

        // Pass 2 & 3: 仅当存在真实内部遮挡空洞时由 GPU 间接调度执行 2 次融合 Pull + 3 次 Push + 1 次稀疏回填
        if (engine.getPyrLevels() >= VulkanFrameWarpEngine.PYR_LEVEL_COUNT) {
            long pullLayout = engine.getPyrPullPipelineLayout();
            long pushLayout = engine.getPyrPushPipelineLayout();
            IntBuffer pc = stack.mallocInt(4);
            LongBuffer pyrSetBuf = stack.mallocLong(1);

            int w1 = engine.getPyrWidth(0); int h1 = engine.getPyrHeight(0);
            int w3 = engine.getPyrWidth(1); int h3 = engine.getPyrHeight(1);
            int w5 = engine.getPyrWidth(2); int h5 = engine.getPyrHeight(2);
            int w9 = engine.getPyrWidth(3); int h9 = engine.getPyrHeight(3);

            // Pull Pass 0: L1 -> L3 (mid) & L5 (top)  [cmds[0] @ offset 16]
            VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getPyrPullPipeline());
            pyrSetBuf.put(0, engine.getPyrPullSet(0));
            VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pullLayout, 0, pyrSetBuf, null);
            pc.put(0, w1).put(1, h1).put(2, 1).put(3, 0);
            VK10.vkCmdPushConstants(cb, pullLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
            VK10.vkCmdDispatchIndirect(cb, holeBuf, 16L);
            barrier.emit(cb, stack, false, true, false);

            // Pull Pass 1: L5 -> L9 (top)             [cmds[1] @ offset 32]
            pyrSetBuf.put(0, engine.getPyrPullSet(1));
            VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pullLayout, 0, pyrSetBuf, null);
            pc.put(0, w5).put(1, h5).put(2, 0).put(3, 0);
            VK10.vkCmdPushConstants(cb, pullLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
            VK10.vkCmdDispatchIndirect(cb, holeBuf, 32L);
            barrier.emit(cb, stack, false, true, false);

            // Push Pass 0: L9 -> L5                   [cmds[2] @ offset 48]
            VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getPyrPushPipeline());
            pyrSetBuf.put(0, engine.getPyrPushSet(0));
            VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pushLayout, 0, pyrSetBuf, null);
            pc.put(0, w9).put(1, h9).put(2, w5).put(3, h5);
            VK10.vkCmdPushConstants(cb, pushLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
            VK10.vkCmdDispatchIndirect(cb, holeBuf, 48L);
            barrier.emit(cb, stack, false, true, false);

            // Push Pass 1: L5 -> L3                   [cmds[3] @ offset 64]
            pyrSetBuf.put(0, engine.getPyrPushSet(1));
            VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pushLayout, 0, pyrSetBuf, null);
            pc.put(0, w5).put(1, h5).put(2, w3).put(3, h3);
            VK10.vkCmdPushConstants(cb, pushLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
            VK10.vkCmdDispatchIndirect(cb, holeBuf, 64L);
            barrier.emit(cb, stack, false, true, false);

            // Push Pass 2: L3 -> L1                   [cmds[4] @ offset 80]
            pyrSetBuf.put(0, engine.getPyrPushSet(2));
            VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pushLayout, 0, pyrSetBuf, null);
            pc.put(0, w3).put(1, h3).put(2, w1).put(3, h1);
            VK10.vkCmdPushConstants(cb, pushLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
            VK10.vkCmdDispatchIndirect(cb, holeBuf, 80L);
            barrier.emit(cb, stack, false, true, false);
        }

        // Pass 4: 稀疏空洞回填（仅修补 uWarpOut.a == 0 的像素；无空洞时 cmds[5] 为 0 直接跳过） [cmds[5] @ offset 96]
        VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getCompositePipeline());
        VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpLayout, 0, setBuf, null);
        VK10.vkCmdDispatchIndirect(cb, holeBuf, 96L);
    }
}
//?}