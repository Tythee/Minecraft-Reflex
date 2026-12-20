package io.tythee.mixin;

//? if gte_26_2 {
//? if gte_26_3 {
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
//?} else {
/*import com.mojang.blaze3d.systems.DeviceInfo;
import com.mojang.blaze3d.vulkan.VulkanDevice;
*///?}
import io.tythee.vulkan.VulkanLatencyManager;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 监听 VulkanDevice 的创建与销毁，驱动 {@link VulkanLatencyManager} 绑定或释放原生抗延迟资源。
 */
@Mixin(VulkanDevice.class)
public abstract class VulkanDeviceMixin {
    @Shadow
    @Final
    private VkDevice vkDevice;

    @Shadow
    @Final
    private DeviceInfo deviceInfo;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void reflex$onVulkanDeviceInit(CallbackInfo ci) {
        String name = (this.deviceInfo != null) ? this.deviceInfo.name() : "Unknown Vulkan GPU";
        VulkanLatencyManager.INSTANCE.onDeviceCreated(this, this.vkDevice, name);
        //? if gte_26_4 {
        io.tythee.warp.VulkanFrameWarpEngine.INSTANCE.onDeviceCreated((VulkanDevice) (Object) this);
        //?}
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void reflex$onVulkanDeviceClose(CallbackInfo ci) {
        //? if gte_26_4 {
        io.tythee.warp.VulkanFrameWarpEngine.INSTANCE.onDeviceDestroyed((VulkanDevice) (Object) this);
        //?}
        VulkanLatencyManager.INSTANCE.onDeviceDestroyed(this, this.vkDevice);
    }
}
//?}