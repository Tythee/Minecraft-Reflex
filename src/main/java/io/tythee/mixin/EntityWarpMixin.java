package io.tythee.mixin;

//? if gte_26_3 {
import io.tythee.warp.FrameWarpController;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;

/**
 * MC 26.4 客户端实体硬改坐标精确信号钩子：
 * 正常速度积分移动走 {@code Entity#move}，不会触发以下硬设坐标入口；
 * 仅在 {@code snapTo / absSnapTo / teleportSetPosition} 直接覆写实体坐标与旧坐标时通知
 * {@link FrameWarpController} 递增相机连续性纪元。
 */
@Mixin(Entity.class)
public abstract class EntityWarpMixin {
    @Unique
    private void reflex$notifyClientHardTeleport() {
        Entity self = (Entity) (Object) this;
        Level lvl = self.level();
        if (lvl != null && lvl.isClientSide()) {
            FrameWarpController.INSTANCE.onClientEntityHardTeleport(self);
        }
    }

    @Inject(method = "snapTo(DDDFF)V", at = @At("TAIL"))
    private void reflex$onSnapTo(double x, double y, double z, float yRot, float xRot, CallbackInfo ci) {
        reflex$notifyClientHardTeleport();
    }

    @Inject(method = "absSnapTo(DDD)V", at = @At("TAIL"))
    private void reflex$onAbsSnapTo(double x, double y, double z, CallbackInfo ci) {
        reflex$notifyClientHardTeleport();
    }

    @Inject(
            method = "teleportSetPosition(Lnet/minecraft/world/entity/PositionMoveRotation;Lnet/minecraft/world/entity/PositionMoveRotation;Ljava/util/Set;)V",
            at = @At("TAIL")
    )
    private void reflex$onTeleportSetPosition(
            PositionMoveRotation current,
            PositionMoveRotation target,
            Set<Relative> relatives,
            CallbackInfo ci) {
        reflex$notifyClientHardTeleport();
    }
}
//?}
