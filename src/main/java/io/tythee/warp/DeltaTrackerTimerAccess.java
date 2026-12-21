package io.tythee.warp;

//? if gte_26_3 {
/**
 * 由 {@link io.tythee.mixin.DeltaTrackerTimerMixin} 实现的纯只读访问器，
 * 用于在 {@code DeltaTracker.Timer} 的整数毫秒基准上无状态补回亚毫秒余数，消除 1ms 截断锯齿且永不越界外推。
 */
public interface DeltaTrackerTimerAccess {
    long reflex$getLastMs();

    boolean reflex$isPaused();

    boolean reflex$isFrozen();
}
//?}