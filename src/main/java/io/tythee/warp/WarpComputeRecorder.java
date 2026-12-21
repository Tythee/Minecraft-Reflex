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

    @FunctionalInterface
    interface BarrierEmitter {
        /**
         * 在相邻计算/传输 Pass 之间插入内存屏障。
         *
         * @param cb                    当前录制中的命令缓冲
         * @param stack                 当前栈分配器
         * @param fromTransfer          true 表示前序为 {@code vkCmdFillBuffer} 等 Transfer 写入；false 表示 Compute Shader 写入
         * @param needComputeWriteAfter true 表示后续 Compute Pass 同时有读与写（如金字塔 Push/Pull 链）
         */
        void emit(VkCommandBuffer cb, MemoryStack stack, boolean fromTransfer, boolean needComputeWriteAfter);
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
        int flags = 0;
        if (use6DoF) flags |= FLAG_USE_6DOF;
        if (hasHud) flags |= FLAG_HAS_HUD;
        if (isIdentity) flags |= FLAG_IS_IDENTITY;
        if (hasHandMask) flags |= FLAG_HAS_HAND_MASK;
        if (hasHistory) flags |= FLAG_HAS_HISTORY;
        if (hasHistory && hasHistHandMask) flags |= FLAG_HAS_HIST_HAND_MASK;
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

    /** 绑定 15 槽位 Warp DescriptorSet（UBO + 当前/历史世界快照 + HUD + 原子深度 SSBO + 输出与金字塔 L0/L1）。 */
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

        int pyrLevels = engine.getPyrLevels();
        int l1 = (pyrLevels >= 2) ? 1 : 0;
        long linearSampler = engine.getLinearSampler();
        long nearestSampler = engine.getNearestSampler();

        VkDescriptorImageInfo.Buffer imgInfos = VkDescriptorImageInfo.calloc(12, stack);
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
        imgInfos.get(10).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getPyrColorView(l1)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(11).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getPyrDepthView(l1)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(15, stack);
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
        for (int i = 0; i < 4; i++) {
            writes.get(11 + i).sType$Default().dstSet(descriptorSet).dstBinding(11 + i).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(8 + i), 1));
        }
        VK10.vkUpdateDescriptorSets(vkDevice, writes, null);
    }

    /**
     * 录制完整 Frame Warp Compute 管线（Splat -> Init -> Push-Pull 金字塔 -> Composite）。
     * 恒等帧（{@code isIdentity == true}）自动跳过 Splat、Init 与整套金字塔，仅执行单次 O(1) Composite 中心裁切+HUD 合成。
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

        if (!isIdentity) {
            if (use6DoF) {
                VK10.vkCmdFillBuffer(cb, engine.getDepthAtomicBuffer(), 0L, engine.getDepthAtomicBytes(), 0);
                if (hasHistory) {
                    VK10.vkCmdFillBuffer(cb, engine.getHistDepthAtomicBuffer(), 0L, engine.getDepthAtomicBytes(), 0);
                }
                barrier.emit(cb, stack, true, true);

                VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getSplatPipeline());
                VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpLayout, 0, setBuf, null);
                VK10.vkCmdDispatch(cb, srcGx, srcGy, 1);
                barrier.emit(cb, stack, false, false);
            }

            // Pass 1: 重投影与历史帧回退写入金字塔 L0
            VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getWarpInitPipeline());
            VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpLayout, 0, setBuf, null);
            VK10.vkCmdDispatch(cb, dstGx, dstGy, 1);
            barrier.emit(cb, stack, false, false);

            // Pass 2 & 3: 深度感知 Push-Pull 金字塔补洞（单像素 O(1) 常量开销，零射线步进条纹）
            int pyrLevels = engine.getPyrLevels();
            if (pyrLevels >= 2) {
                long pyrLayout = engine.getPyrPipelineLayout();
                IntBuffer pc = stack.mallocInt(4);
                LongBuffer pyrSetBuf = stack.mallocLong(1);

                VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getPyrPullPipeline());
                for (int lvl = 0; lvl < pyrLevels - 1; lvl++) {
                    int sw = engine.getPyrWidth(lvl);
                    int sh = engine.getPyrHeight(lvl);
                    int dw = engine.getPyrWidth(lvl + 1);
                    int dh = engine.getPyrHeight(lvl + 1);
                    pyrSetBuf.put(0, engine.getPyrPullSet(lvl));
                    VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pyrLayout, 0, pyrSetBuf, null);
                    pc.put(0, sw).put(1, sh).put(2, dw).put(3, dh);
                    VK10.vkCmdPushConstants(cb, pyrLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
                    VK10.vkCmdDispatch(cb, divUp(dw, WORKGROUP_SIZE), divUp(dh, WORKGROUP_SIZE), 1);
                    barrier.emit(cb, stack, false, true);
                }

                if (pyrLevels >= 3) {
                    VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getPyrPushPipeline());
                    for (int fine = pyrLevels - 2; fine >= 1; fine--) {
                        int cw = engine.getPyrWidth(fine + 1);
                        int ch = engine.getPyrHeight(fine + 1);
                        int fw = engine.getPyrWidth(fine);
                        int fh = engine.getPyrHeight(fine);
                        pyrSetBuf.put(0, engine.getPyrPushSet(fine - 1));
                        VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pyrLayout, 0, pyrSetBuf, null);
                        pc.put(0, cw).put(1, ch).put(2, fw).put(3, fh);
                        VK10.vkCmdPushConstants(cb, pyrLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
                        VK10.vkCmdDispatch(cb, divUp(fw, WORKGROUP_SIZE), divUp(fh, WORKGROUP_SIZE), 1);
                        barrier.emit(cb, stack, false, true);
                    }
                }
            }
        }

        // Pass 4: 最终合成（L1->L0 融合 + 手部原位保留 + 透明 HUD 预乘 Over）
        VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getCompositePipeline());
        VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpLayout, 0, setBuf, null);
        VK10.vkCmdDispatch(cb, dstGx, dstGy, 1);
    }
}
//?}