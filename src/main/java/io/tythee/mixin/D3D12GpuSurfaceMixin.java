package io.tythee.mixin;

//? if gte_26_4 {
import com.mojang.renderpearl.backend.vulkan.D3D12GpuSurface;
import io.tythee.vulkan.VulkanLatencyManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// 26.4 Windows 实验性 DXGI Present 路径适配:
//   - AMD VK_AMD_anti_lag 仅绑定 VkDevice，在 DXGI Present 前照常触发 PRESENT 阶段；
//   - NVIDIA VK_NV_low_latency2 依赖 VkSwapchainKHR，检测到此路径时自动回退软件并在 F3 提示。
@Mixin(D3D12GpuSurface.class)
public abstract class D3D12GpuSurfaceMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void reflex$onDxgiSurfaceInit(CallbackInfo ci) {
        VulkanLatencyManager.INSTANCE.onDxgiSurfaceActive();
    }

    @Inject(method = "present", at = @At("HEAD"))
    private void reflex$beforeDxgiPresent(CallbackInfo ci) {
        VulkanLatencyManager.INSTANCE.onDxgiPresentStart();
    }
}
//?}