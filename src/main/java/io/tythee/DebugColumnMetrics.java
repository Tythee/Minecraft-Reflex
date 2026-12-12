package io.tythee;

/**
 * 26.4+ {@code DebugColumn} 的卡片实测宽度接口（由 {@code DebugColumnMixin} 实现）。
 * 让 {@code DebugOverlayMixin} 直接查询对侧列在当前纵向区间内实际占用的像素宽，
 * 替代硬编码的右栏宽度估算，同时覆盖右栏偏宽或偏窄的场景。
 */
public interface DebugColumnMetrics {
    /**
     * 返回本帧该列中所有与纵向区间 {@code [yMin, yMax]} 重叠的卡片的最大占用宽（含边距/边框）。
     * 若该区间内无任何卡片重叠，返回 {@code 0}。
     */
    int reflex$getMaxOccupiedWidthInRange(int yMin, int yMax);
}