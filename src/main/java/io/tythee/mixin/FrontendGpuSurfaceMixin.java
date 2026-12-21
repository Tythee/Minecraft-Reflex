package io.tythee.mixin;

//? if gte_26_3 {
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import com.mojang.renderpearl.frontend.FrontendGpuSurface;
import io.tythee.warp.FrontendGpuSurfaceAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(FrontendGpuSurface.class)
public abstract class FrontendGpuSurfaceMixin implements FrontendGpuSurfaceAccess {
    @Shadow
    @Final
    private GpuSurfaceBackend backend;

    @Override
    public GpuSurfaceBackend reflex$getBackend() {
        return this.backend;
    }
}
//?}