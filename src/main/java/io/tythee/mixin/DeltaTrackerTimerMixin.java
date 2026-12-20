package io.tythee.mixin;

//? if gte_26_4 {
import io.tythee.warp.DeltaTrackerTimerAccess;
import net.minecraft.client.DeltaTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(DeltaTracker.Timer.class)
public abstract class DeltaTrackerTimerMixin implements DeltaTrackerTimerAccess {
    @Shadow
    private long lastMs;

    @Shadow
    private boolean paused;

    @Shadow
    private boolean frozen;

    @Override
    public long reflex$getLastMs() {
        return this.lastMs;
    }

    @Override
    public boolean reflex$isPaused() {
        return this.paused;
    }

    @Override
    public boolean reflex$isFrozen() {
        return this.frozen;
    }
}
//?}