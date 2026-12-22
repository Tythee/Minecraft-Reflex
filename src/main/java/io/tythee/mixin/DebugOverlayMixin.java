package io.tythee.mixin;

import io.tythee.ReflexMetrics;
import io.tythee.config.ModConfig;
import net.minecraft.client.gui.components.DebugScreenOverlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//? if !gte_1_20 {
/*import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
*///?}
//? if gte_26_4 {
import com.mojang.blaze3d.platform.Window;
import io.tythee.DebugColumnMetrics;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.debug.DebugColumn;
import net.minecraft.client.gui.components.debug.DebugGroup;
import net.minecraft.client.gui.components.debug.DebugGroupContents;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
//?}

import java.util.List;

@Mixin(DebugScreenOverlay.class)
public abstract class DebugOverlayMixin {
    //? if gte_26_4 {
    @Shadow
    @Final
    private Minecraft minecraft;

    @Shadow
    @Final
    private DebugColumn leftColumn;

    @Shadow
    @Final
    private DebugColumn rightColumn;

    @Shadow
    @Final
    private Font font;

    @Unique
    private static final DebugGroup REFLEX_DEBUG_GROUP = DebugGroup.Builder.titleless()
            .withAccentColor(0xFFAA00)
            .withPreferredColumn(DebugColumn.Side.LEFT)
            .build();

    // 26.4 重构了 F3 面板为双列分组卡片布局 (DebugColumn / DebugGroupContents)。
    // 在所有原版与 Mod 分组完成排版之后（第二次 nextStratum 切换图表层之前）插入 Reflex 卡片:
    //   1) 计算与原版一致的 debug 逻辑宽高 scaledWidth / scaledHeight；
    //   2) 通过 DebugColumnMixin 实测对侧列在 Reflex 卡片纵向区间内的真实占用宽度，
    //      无重叠时释放整行宽度，有重叠时精确扣减对侧占宽并留出列间距，避免经验估算误差。
    @Inject(
            method = "extractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;nextStratum()V",
                    ordinal = 1
            )
    )
    private void onExtractRenderState(GuiGraphicsExtractor extractor, CallbackInfo ci) {
        if (!ModConfig.INSTANCE.isShowLatencyMetrics()) {
            return;
        }
        int scaledWidth = extractor.guiWidth();
        int scaledHeight = extractor.guiHeight();
        try {
            Window window = this.minecraft.getWindow();
            int guiScale = window.getGuiScale();
            int debugScale = this.minecraft.options.debugGuiScale().get();
            if (debugScale == -1) {
                debugScale = guiScale;
            } else if (debugScale == 0) {
                debugScale = window.calculateScale(0, this.minecraft.isEnforceUnicode()) / 2;
            } else {
                debugScale = window.calculateScale(debugScale, this.minecraft.isEnforceUnicode());
            }
            if (debugScale < guiScale && debugScale > 0) {
                scaledWidth = window.getWidth() / debugScale;
                scaledHeight = window.getHeight() / debugScale;
            }
        } catch (Throwable ignored) {
        }

        int estCardHeight = (ModConfig.INSTANCE.isTimelineDiagram() ? 106 : 38)
                + (io.tythee.warp.FrameWarpState.INSTANCE.isAsyncReceiverActive() ? 10 : 0);
        int leftH = this.leftColumn.getHeightSoFar();
        int rightH = this.rightColumn.getHeightSoFar();
        // 左栏空间不足且右栏能容纳时才落右栏；无论落哪一侧，都查询对侧列在目标纵向区间的实测占宽
        boolean useRightColumn = leftH + estCardHeight > scaledHeight && rightH + estCardHeight <= scaledHeight;
        DebugColumn targetColumn = useRightColumn ? this.rightColumn : this.leftColumn;
        DebugColumn otherColumn = useRightColumn ? this.leftColumn : this.rightColumn;
        int targetY = useRightColumn ? rightH : leftH;
        int otherOccupied = (otherColumn instanceof DebugColumnMetrics metrics)
                ? metrics.reflex$getMaxOccupiedWidthInRange(targetY - 2, targetY + estCardHeight + 2)
                : 0;
        int maxWidthPx = (otherOccupied > 0)
                ? Math.max(160, scaledWidth - otherOccupied - 12)
                : Math.max(160, scaledWidth - 10);

        List<String> lines = ReflexMetrics.getInstance().getMetricsLines(maxWidthPx, this.font::width);
        if (!lines.isEmpty()) {
            DebugGroupContents contents = new DebugGroupContents(REFLEX_DEBUG_GROUP);
            contents.lines().addAll(lines);
            targetColumn.add(contents, extractor, this.font, scaledWidth);
        }
    }
    //?} elif !gte_1_20 {
    /*// 1.17 ~ 1.19.x 没有 renderLines(GuiGraphics,...) 这一步: 左栏内容由 getSystemInformation()
    // 产出后交给 drawSystemInformation(PoseStack) 画。故在返回处追加本 mod 的指标行,
    // 用 setReturnValue 而不是原地 addAll —— 原实现可能返回不可变列表。
    @Inject(method = "getSystemInformation", at = @At("RETURN"), cancellable = true)
    private void onSystemInformation(CallbackInfoReturnable<List<String>> cir) {
        if (ModConfig.INSTANCE.isShowLatencyMetrics()) {
            List<String> lines = new java.util.ArrayList<>(cir.getReturnValue());
            lines.addAll(ReflexMetrics.getInstance().getMetricsLines());
            cir.setReturnValue(lines);
        }
    }
    *///?} elif gte_26_3 {
    /*@Inject(method = "extractLines", at = @At("HEAD"))
    private void onExtractLines(net.minecraft.client.gui.GuiGraphicsExtractor extractor, List<String> lines, boolean isLeft, int lineLimit, CallbackInfo ci) {
        if (isLeft && ModConfig.INSTANCE.isShowLatencyMetrics()) {
            lines.addAll(ReflexMetrics.getInstance().getMetricsLines());
        }
    }
    *///?} elif gte_26_1 {
    /*@Inject(method = "extractLines", at = @At("HEAD"))
    private void onExtractLines(net.minecraft.client.gui.GuiGraphicsExtractor extractor, List<String> lines, boolean isLeft, CallbackInfo ci) {
        if (isLeft && ModConfig.INSTANCE.isShowLatencyMetrics()) {
            lines.addAll(ReflexMetrics.getInstance().getMetricsLines());
        }
    }
    *///?} else {
    /*@Inject(method = "renderLines", at = @At("HEAD"))
    private void onRenderLines(net.minecraft.client.gui.GuiGraphics graphics, List<String> lines, boolean isLeft, CallbackInfo ci) {
        if (isLeft && ModConfig.INSTANCE.isShowLatencyMetrics()) {
            lines.addAll(ReflexMetrics.getInstance().getMetricsLines());
        }
    }*///?}
}
