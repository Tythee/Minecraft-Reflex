package io.tythee.mixin;

//? if gte_26_4 {
import io.tythee.warp.FrameWarpController;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;

/**
 * MC 26.4 服务端硬传送包精确信号钩子：
 * {@code setValuesFromPositionPacket} 返回 {@code false} 表示该实体执行了非插值硬传送
 * （{@code /tp}、末影珍珠、紫颂果、传送门或远距离载具传送），直接通知 {@link FrameWarpController}
 * 递增相机连续性纪元，无需任何速度阈值猜测。
 */
@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerWarpMixin {
    @Inject(method = "setValuesFromPositionPacket", at = @At("RETURN"))
    private static void reflex$onPositionPacketApplied(
            PositionMoveRotation change,
            Set<Relative> relatives,
            Entity entity,
            boolean interpolate,
            CallbackInfoReturnable<Boolean> cir) {
        if (!Boolean.TRUE.equals(cir.getReturnValue())) {
            FrameWarpController.INSTANCE.onClientEntityHardTeleport(entity);
        }
    }
}
//?}
