package io.tythee.warp;

//? if gte_26_3 {
/**
 * 由 {@link io.tythee.mixin.CameraWarpMixin} 实现的纯只读眼高访问器，
 * 供 {@link LivePoseSampler} 构造当前 Tick 线性运动段（含蹲起平滑眼高）交由异步接收器按时钟现算坐标。
 */
public interface CameraEyeHeightAccess {
    float reflex$getEyeHeight();

    float reflex$getEyeHeightOld();
}
//?}