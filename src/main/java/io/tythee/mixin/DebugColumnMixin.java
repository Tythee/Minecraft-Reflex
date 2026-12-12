package io.tythee.mixin;

//? if gte_26_4 {
import io.tythee.DebugColumnMetrics;
import net.minecraft.client.gui.components.debug.DebugColumn;
import net.minecraft.client.renderer.Rect2i;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 在 26.4 双列卡片式 F3 面板的 {@link DebugColumn#add} 中直接截取每张卡片的实测 {@link Rect2i}，
 * 供 {@link DebugOverlayMixin} 按对侧列真实占宽精确约束 Reflex 卡片的最大像素宽度。
 */
@Mixin(DebugColumn.class)
public abstract class DebugColumnMixin implements DebugColumnMetrics {
    @Unique
    private static final int REFLEX_CARD_CAPACITY = 64;
    /** 单侧边距(3px) + 卡片背景外扩(1px) + 1px 余量 */
    @Unique
    private static final int REFLEX_CARD_HORIZONTAL_CHROME_PX = 5;

    @Unique
    private final int[] reflex$cardTop = new int[REFLEX_CARD_CAPACITY];
    @Unique
    private final int[] reflex$cardBottom = new int[REFLEX_CARD_CAPACITY];
    @Unique
    private final int[] reflex$cardWidth = new int[REFLEX_CARD_CAPACITY];
    @Unique
    private int reflex$cardCount = 0;

    @Inject(method = "newFrame", at = @At("HEAD"))
    private void reflex$onNewFrame(CallbackInfo ci) {
        this.reflex$cardCount = 0;
    }

    @Inject(method = "clear", at = @At("HEAD"))
    private void reflex$onClear(CallbackInfo ci) {
        this.reflex$cardCount = 0;
    }

    @ModifyVariable(method = "add", at = @At("STORE"), ordinal = 0)
    private Rect2i reflex$captureCardBounds(Rect2i rect) {
        if (rect != null && this.reflex$cardCount < REFLEX_CARD_CAPACITY) {
            int idx = this.reflex$cardCount++;
            this.reflex$cardTop[idx] = rect.getY() - 1;
            this.reflex$cardBottom[idx] = rect.getY() + rect.getHeight() + 1;
            this.reflex$cardWidth[idx] = rect.getWidth() + REFLEX_CARD_HORIZONTAL_CHROME_PX;
        }
        return rect;
    }

    @Override
    public int reflex$getMaxOccupiedWidthInRange(int yMin, int yMax) {
        int maxW = 0;
        for (int i = 0; i < this.reflex$cardCount; i++) {
            if (this.reflex$cardBottom[i] >= yMin && this.reflex$cardTop[i] <= yMax) {
                if (this.reflex$cardWidth[i] > maxW) {
                    maxW = this.reflex$cardWidth[i];
                }
            }
        }
        return maxW;
    }
}
//?}