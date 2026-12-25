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
 *   <li>528 字节 std140 {@code WarpParams} 布局与标志位编码（含空洞时域淡入所需的上一拍视角矩阵与世界帧切换门控）；</li>
 *   <li>18 槽位 Warp DescriptorSet 绑定（含半分辨率 JFA 双乒乓种子 {@code uJfaSeedA/B}、障碍深度 {@code uJfaBarrier}、洁净世界色 {@code uCleanWorld} 与双槽空洞时域淡入缓冲 {@code uPrevTemporal / uCurrTemporal}）；</li>
 *   <li>Splat → Init → 6/8 轮半分辨率深度优先 JFA → Composite（去重深度隔离 2×2 种子查表 + 空洞时域淡入）完整计算 Pass 录制。</li>
 * </ul>
 * </p>
 */
final class WarpComputeRecorder {
    static final int WORKGROUP_SIZE = 16;
    /** std140 WarpParams 总长 528 字节（7×mat4 + 5×vec4/ivec4），按 768 字节步进满足所有 GPU 的 minUniformBufferOffsetAlignment (<=256)。 */
    static final int UBO_STRIDE_BYTES = 768;
    static final int UBO_USED_BYTES = 528;

    static final int FLAG_USE_6DOF = 1;
    static final int FLAG_HAS_HUD = 2;
    static final int FLAG_IS_IDENTITY = 4;
    static final int FLAG_HAS_HAND_MASK = 8;
    static final int FLAG_HAS_HISTORY = 16;
    static final int FLAG_HAS_HIST_HAND_MASK = 32;
    static final int FLAG_FLIP_Y = 64;
    static final int FLAG_SWIZZLE_BGRA = 128;
    static final int FLAG_TEMPORAL_FADE_ACTIVE = 256;
    static final int FLAG_PREV_USE_6DOF = 512;
    /** 本拍刚切换到新的世界帧：仅此时允许处于活动空洞态的像素启动淡入，彻底杜绝同帧内物体回扫产生残影。 */
    static final int FLAG_WORLD_FRAME_CHANGED = 1024;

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
        return packFlags(use6DoF, hasHud, isIdentity, hasHandMask, hasHistory, hasHistHandMask,
                false, false, false, false, false);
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
        return packFlags(use6DoF, hasHud, isIdentity, hasHandMask, hasHistory, hasHistHandMask,
                flipY, swizzleBgra, false, false, false);
    }

    static int packFlags(
            boolean use6DoF,
            boolean hasHud,
            boolean isIdentity,
            boolean hasHandMask,
            boolean hasHistory,
            boolean hasHistHandMask,
            boolean flipY,
            boolean swizzleBgra,
            boolean temporalFadeActive,
            boolean prevUse6DoF,
            boolean worldFrameChanged) {
        int flags = 0;
        if (use6DoF) flags |= FLAG_USE_6DOF;
        if (hasHud) flags |= FLAG_HAS_HUD;
        if (isIdentity) flags |= FLAG_IS_IDENTITY;
        if (hasHandMask) flags |= FLAG_HAS_HAND_MASK;
        if (hasHistory) flags |= FLAG_HAS_HISTORY;
        if (hasHistory && hasHistHandMask) flags |= FLAG_HAS_HIST_HAND_MASK;
        if (flipY) flags |= FLAG_FLIP_Y;
        if (swizzleBgra) flags |= FLAG_SWIZZLE_BGRA;
        if (temporalFadeActive) {
            flags |= FLAG_TEMPORAL_FADE_ACTIVE;
            if (prevUse6DoF) flags |= FLAG_PREV_USE_6DOF;
            if (worldFrameChanged) flags |= FLAG_WORLD_FRAME_CHANGED;
        }
        return flags;
    }

    /** 将 {@code WarpParams} 按严格 std140 布局写入指定堆外映射地址（同步回退重载，关闭时域淡入）。 */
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
        writeWarpParamsUbo(
                mappedAddr, dstWidth, dstHeight, srcWidth, srcHeight, marginX, marginY, flags,
                invOldVP, newVP, invNewVP, oldVP, invHistVP, histVP,
                deltaPosOldMinusNew, histDeltaPosOldMinusNew,
                newVP, null, 1.0f);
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
            Vector3fc histDeltaPosOldMinusNew,
            Matrix4fc prevNewVP,
            Vector3fc prevDeltaPosOldMinusNew,
            float holeFadeStep) {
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
        (prevNewVP != null ? prevNewVP : newVP).get(448, uboBuf);
        uboBuf.putFloat(512, prevDeltaPosOldMinusNew != null ? prevDeltaPosOldMinusNew.x() : 0.0f);
        uboBuf.putFloat(516, prevDeltaPosOldMinusNew != null ? prevDeltaPosOldMinusNew.y() : 0.0f);
        uboBuf.putFloat(520, prevDeltaPosOldMinusNew != null ? prevDeltaPosOldMinusNew.z() : 0.0f);
        uboBuf.putFloat(524, Float.isFinite(holeFadeStep) ? Math.max(0.0f, Math.min(1.0f, holeFadeStep)) : 1.0f);
    }

    /** 绑定 17 槽位 Warp DescriptorSet（同步回退便捷重载，时域槽位默认指向 0/1）。 */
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
        updateWarpDescriptorSet(vkDevice, stack, descriptorSet, uboBuffer, uboOffset, engine,
                curIdx, histIdx, hudVkView, 0, 1);
    }

    /** 绑定 17 槽位 Warp DescriptorSet（含洁净世界色缓冲与双槽时域淡入缓冲）。 */
    static void updateWarpDescriptorSet(
            VkDevice vkDevice,
            MemoryStack stack,
            long descriptorSet,
            long uboBuffer,
            long uboOffset,
            VulkanFrameWarpEngine engine,
            int curIdx,
            int histIdx,
            long hudVkView,
            int prevTemporalSlot,
            int currTemporalSlot) {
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

        VkDescriptorImageInfo.Buffer imgInfos = VkDescriptorImageInfo.calloc(14, stack);
        imgInfos.get(0).sampler(linearSampler).imageView(engine.getSnapColorView(curIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(1).sampler(nearestSampler).imageView(engine.getSnapDepthView(curIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(2).sampler(nearestSampler).imageView(engine.getSnapHandMaskView(curIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(3).sampler(nearestSampler).imageView(hudVkView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(4).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getWarpOutStorageView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(5).sampler(linearSampler).imageView(engine.getSnapColorView(histIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(6).sampler(nearestSampler).imageView(engine.getSnapDepthView(histIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(7).sampler(nearestSampler).imageView(engine.getSnapHandMaskView(histIdx)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(8).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getJfaSeedView(0)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(9).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getJfaSeedView(1)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(10).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getCleanWorldView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(11).sampler(nearestSampler).imageView(engine.getTemporalView(prevTemporalSlot)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(12).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getTemporalView(currTemporalSlot)).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
        imgInfos.get(13).sampler(VK10.VK_NULL_HANDLE).imageView(engine.getJfaBarrierView()).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(18, stack);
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
        writes.get(14).sType$Default().dstSet(descriptorSet).dstBinding(14).descriptorCount(1)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(10), 1));
        writes.get(15).sType$Default().dstSet(descriptorSet).dstBinding(15).descriptorCount(1)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(11), 1));
        writes.get(16).sType$Default().dstSet(descriptorSet).dstBinding(16).descriptorCount(1)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(12), 1));
        writes.get(17).sType$Default().dstSet(descriptorSet).dstBinding(17).descriptorCount(1)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .pImageInfo(VkDescriptorImageInfo.create(imgInfos.address(13), 1));
        VK10.vkUpdateDescriptorSets(vkDevice, writes, null);
    }

    /**
     * 录制完整 Frame Warp Compute 管线：
     * <ul>
     *   <li>恒等帧（{@code isIdentity == true}）：单次 Composite 中心裁切 + HUD 直出，零空洞缓冲清零与零 JFA；</li>
     *   <li>非恒等帧：可选 6DoF Splat → 单 Pass 直出 {@code WARP_INIT}（同时片上归约半分辨率 JFA 种子/障碍并检测内部遮挡空洞）→
     *       全 GPU 间接调度的 6/8 轮半分辨率深度优先 JFA 与稀疏补洞（无内部空洞时零工作组自动跳过）。</li>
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

        // Pass 1: 单 Pass 直出有效世界/手部/离屏边缘 + HUD，片上归约写出半分辨率 JFA 种子与屏障，并按需填充间接空洞调度表
        VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getWarpInitPipeline());
        VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpLayout, 0, setBuf, null);
        VK10.vkCmdDispatch(cb, dstGx, dstGy, 1);
        barrier.emit(cb, stack, false, true, true);

        // Pass 2: 仅当存在真实内部遮挡空洞时由 GPU 间接调度执行半分辨率深度优先 JFA（<=1440p 6 轮 32→1，4K 8 轮 64→1+1，偶数轮结果收敛回 uJfaSeedA）
        int jfaW = engine.getJfaWidth();
        int jfaH = engine.getJfaHeight();
        if (jfaW > 0 && jfaH > 0) {
            long jfaLayout = engine.getJfaPipelineLayout();
            float depthPenaltyScale = 22000.0f * (Math.max(720, dstHeight) / 1440.0f);
            int depthPenaltyBits = Float.floatToRawIntBits(depthPenaltyScale);
            IntBuffer pc = stack.mallocInt(4);
            LongBuffer jfaSetBuf = stack.mallocLong(1);
            VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getJfaStepPipeline());
            int[] steps = (dstHeight > 1600)
                    ? VulkanFrameWarpEngine.JFA_STEPS_HALF_4K
                    : VulkanFrameWarpEngine.JFA_STEPS_HALF_STD;
            for (int pass = 0; pass < steps.length; pass++) {
                jfaSetBuf.put(0, engine.getJfaStepSet(pass));
                VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, jfaLayout, 0, jfaSetBuf, null);
                pc.put(0, jfaW).put(1, jfaH).put(2, steps[pass]).put(3, depthPenaltyBits);
                VK10.vkCmdPushConstants(cb, jfaLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
                VK10.vkCmdDispatchIndirect(cb, holeBuf, 16L);
                barrier.emit(cb, stack, false, true, false);
            }
        }

        // Pass 3: 稀疏空洞回填（仅修补 uWarpOut.a == 0 的像素；无空洞时 cmds[1] 为 0 直接跳过） [cmds[1] @ offset 32]
        VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getCompositePipeline());
        VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpLayout, 0, setBuf, null);
        VK10.vkCmdDispatchIndirect(cb, holeBuf, 32L);

        // Pass 4: 仅 6DoF 非恒等帧执行深度轮廓解析覆盖率抗锯齿（95%+ 连续表面经片上共享深度早退，HUD 前混合）
        if (use6DoF) {
            barrier.emit(cb, stack, false, true, false);
            VK10.vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, engine.getSilhouetteAaPipeline());
            VK10.vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpLayout, 0, setBuf, null);
            VK10.vkCmdDispatch(cb, dstGx, dstGy, 1);
        }
    }
}
//?}