package io.tythee.warp;

//? if gte_26_4 {
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;

/**
 * 由 {@link io.tythee.mixin.FrontendGpuSurfaceMixin} 实现，暴露 {@code FrontendGpuSurface#backend}，
 * 以便判断当前窗口表面是否为可由独立异步接收器接管的原生 {@code VulkanGpuSurface}（区分实验性 DXGI Surface）。
 */
public interface FrontendGpuSurfaceAccess {
    GpuSurfaceBackend reflex$getBackend();
}
//?}