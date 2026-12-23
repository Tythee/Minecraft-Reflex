package io.tythee.config;

import me.shedaniel.clothconfig2.api.ConfigBuilder;
import me.shedaniel.clothconfig2.api.ConfigCategory;
import me.shedaniel.clothconfig2.api.ConfigEntryBuilder;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

public class ConfigScreen {

    /**
     * 取本地化文本, 但以 String 形态返回。
     *
     * 只有 1.16+ 的 Cloth Config 才接受 Component; 1.14/1.15 的 2.x 只收 String。
     * 所以这里统一产出 String, 由 label()/tooltip() 按版本决定要不要再包成 Component。
     *
     * 翻译键的解析方式也分版本:
     *   - 1.19+ : Component.translatable(key).getString()  (getString 在 1.19 才有)
     *   - 1.16~1.18: new TranslatableComponent(key).getString()  (1.18 及更早有 getString)
     *   - 1.14/1.15: I18n.exists/get 都是 String 通道, 直接用
     */
    private static String raw(String key) {
        //? if gte_1_19 {
        return Component.translatable(key).getString();
        //?} elif gte_1_16 {
        /*return new net.minecraft.network.chat.TranslatableComponent(key).getString();
        *///?} else {
        /*return net.minecraft.client.resources.language.I18n.get(key);
        *///?}
    }

    /** 构造纯文本 Component: 1.19 起才有 Component.literal, 更早只有 TextComponent。 */
    private static Component text(String literal) {
        //? if lt_1_19 {
        /*return new net.minecraft.network.chat.TextComponent(literal);
        *///?} else {
        return Component.literal(literal);
        //?}
    }

    /**
     * Cloth Config 的标题/提示载体换过代: 2.x(1.14/1.15) 收 String, 4.x(1.16) 起收 Component。
     * 这里用泛型让编译器按目标参数类型推断, 调用点因此只保留一条路径,
     * 不必把整个界面按版本复制两份 (复制出来的两份迟早会改歪一份)。
     */
    @SuppressWarnings("unchecked")
    private static <T> T label(String key) {
        //? if !gte_1_16 {
        /*return (T) raw(key);
        *///?} else {
        return (T) text(raw(key));
        //?}
    }

    public static Screen create(Screen parent) {
        ConfigBuilder builder = ConfigBuilder.create()
                .setParentScreen(parent)
                .setTitle(label("reflex.config.title"));

        builder.setSavingRunnable(ModConfig::save);

        ConfigCategory generalCategory = builder.getOrCreateCategory(label("reflex.config.category.general"));
        ConfigCategory displayDebugCategory = builder.getOrCreateCategory(label("reflex.config.category.display_debug"));
        ConfigEntryBuilder entryBuilder = builder.entryBuilder();

        // ---- 常规设置：只保留存在真实权衡或需要用户主动选择的项（底层自动优化默认常开，仅留 JSON 兜底） ----
        generalCategory.addEntry(
                entryBuilder.startBooleanToggle(
                                label("reflex.config.reflexEnabled"),
                                ModConfig.INSTANCE.isReflexEnabled())
                        .setDefaultValue(true)
                        //? if !gte_1_16 {
                        /*.setTooltip(raw("reflex.config.reflexEnabled.tooltip"))
                        *///?} else {
                        .setTooltip(text(raw("reflex.config.reflexEnabled.tooltip")))
                        //?}
                        .setSaveConsumer(ModConfig.INSTANCE::setReflexEnabled)
                        .build());

        //? if gte_26_2 {
        generalCategory.addEntry(
                entryBuilder.startEnumSelector(
                                label("reflex.config.latencyBackendMode"),
                                ModConfig.LatencyBackendMode.class,
                                ModConfig.INSTANCE.getLatencyBackendMode())
                        .setDefaultValue(ModConfig.LatencyBackendMode.AUTO)
                        .setEnumNameProvider(v -> text(raw(
                                v == ModConfig.LatencyBackendMode.AUTO
                                        ? "reflex.config.latencyBackendMode.auto"
                                        : "reflex.config.latencyBackendMode.software")))
                        .setTooltip(text(raw("reflex.config.latencyBackendMode.tooltip")))
                        .setSaveConsumer(ModConfig.INSTANCE::setLatencyBackendMode)
                        .build());

        generalCategory.addEntry(
                entryBuilder.startBooleanToggle(
                                label("reflex.config.lowLatencyBoost"),
                                ModConfig.INSTANCE.isLowLatencyBoost())
                        .setDefaultValue(false)
                        .setTooltip(text(raw("reflex.config.lowLatencyBoost.tooltip")))
                        .setSaveConsumer(ModConfig.INSTANCE::setLowLatencyBoost)
                        .build());
        //?}

        //? if gte_26_3 {
        generalCategory.addEntry(
                entryBuilder.startEnumSelector(
                                label("reflex.config.frameWarpMode"),
                                ModConfig.FrameWarpMode.class,
                                ModConfig.INSTANCE.getFrameWarpMode())
                        .setDefaultValue(ModConfig.FrameWarpMode.OFF)
                        .setEnumNameProvider(v -> {
                            if (v == ModConfig.FrameWarpMode.LATE_3DOF) {
                                return text(raw("reflex.config.frameWarpMode.late_3dof"));
                            } else if (v == ModConfig.FrameWarpMode.LATE_6DOF) {
                                return text(raw("reflex.config.frameWarpMode.late_6dof"));
                            }
                            return text(raw("reflex.config.frameWarpMode.off"));
                        })
                        .setTooltip(text(raw("reflex.config.frameWarpMode.tooltip")))
                        .setSaveConsumer(ModConfig.INSTANCE::setFrameWarpMode)
                        .build());

        generalCategory.addEntry(
                entryBuilder.startIntField(
                                label("reflex.config.frameWarpTargetFps"),
                                ModConfig.INSTANCE.getFrameWarpTargetFps())
                        .setDefaultValue(0)
                        .setMin(0)
                        .setMax(1000)
                        .setTooltip(text(raw("reflex.config.frameWarpTargetFps.tooltip")))
                        .setSaveConsumer(ModConfig.INSTANCE::setFrameWarpTargetFps)
                        .build());

        generalCategory.addEntry(
                entryBuilder.startIntSlider(
                                label("reflex.config.frameWarpOverscanXPercent"),
                                ModConfig.INSTANCE.getFrameWarpOverscanXPercent(),
                                0,
                                40)
                        .setDefaultValue(0)
                        .setTextGetter(v -> v <= 0
                                ? text(raw("reflex.config.frameWarpOverscanPercent.off"))
                                : text("+" + v + "%"))
                        .setTooltip(text(raw("reflex.config.frameWarpOverscanXPercent.tooltip")))
                        .setSaveConsumer(ModConfig.INSTANCE::setFrameWarpOverscanXPercent)
                        .build());

        generalCategory.addEntry(
                entryBuilder.startIntSlider(
                                label("reflex.config.frameWarpOverscanYPercent"),
                                ModConfig.INSTANCE.getFrameWarpOverscanYPercent(),
                                0,
                                40)
                        .setDefaultValue(0)
                        .setTextGetter(v -> v <= 0
                                ? text(raw("reflex.config.frameWarpOverscanPercent.off"))
                                : text("+" + v + "%"))
                        .setTooltip(text(raw("reflex.config.frameWarpOverscanYPercent.tooltip")))
                        .setSaveConsumer(ModConfig.INSTANCE::setFrameWarpOverscanYPercent)
                        .build());
        //?}

        generalCategory.addEntry(
                entryBuilder.startBooleanToggle(
                                label("reflex.config.vrrAutoFpsCap"),
                                ModConfig.INSTANCE.isVrrAutoFpsCap())
                        .setDefaultValue(false)
                        //? if !gte_1_16 {
                        /*.setTooltip(raw("reflex.config.vrrAutoFpsCap.tooltip"))
                        *///?} else {
                        .setTooltip(text(raw("reflex.config.vrrAutoFpsCap.tooltip")))
                        //?}
                        .setSaveConsumer(ModConfig.INSTANCE::setVrrAutoFpsCap)
                        .build());

        generalCategory.addEntry(
                entryBuilder.startIntField(
                                label("reflex.config.customFpsLimit"),
                                ModConfig.INSTANCE.getCustomFpsLimit())
                        .setDefaultValue(0)
                        .setMin(0)
                        .setMax(1000)
                        //? if !gte_1_16 {
                        /*.setTooltip(raw("reflex.config.customFpsLimit.tooltip"))
                        *///?} else {
                        .setTooltip(text(raw("reflex.config.customFpsLimit.tooltip")))
                        //?}
                        .setSaveConsumer(ModConfig.INSTANCE::setCustomFpsLimit)
                        .build());

        // ---- 显示与调试 ----
        displayDebugCategory.addEntry(
                entryBuilder.startBooleanToggle(
                                label("reflex.config.showLatencyMetrics"),
                                ModConfig.INSTANCE.isShowLatencyMetrics())
                        .setDefaultValue(true)
                        //? if !gte_1_16 {
                        /*.setTooltip(raw("reflex.config.showLatencyMetrics.tooltip"))
                        *///?} else {
                        .setTooltip(text(raw("reflex.config.showLatencyMetrics.tooltip")))
                        //?}
                        .setSaveConsumer(ModConfig.INSTANCE::setShowLatencyMetrics)
                        .build());

        displayDebugCategory.addEntry(
                entryBuilder.startBooleanToggle(
                                label("reflex.config.timelineDiagram"),
                                ModConfig.INSTANCE.isTimelineDiagram())
                        .setDefaultValue(true)
                        //? if !gte_1_16 {
                        /*.setTooltip(raw("reflex.config.timelineDiagram.tooltip"))
                        *///?} else {
                        .setTooltip(text(raw("reflex.config.timelineDiagram.tooltip")))
                        //?}
                        .setSaveConsumer(ModConfig.INSTANCE::setTimelineDiagram)
                        .build());

        displayDebugCategory.addEntry(
                entryBuilder.startBooleanToggle(
                                label("reflex.config.enableDiagnosticLogging"),
                                ModConfig.INSTANCE.isEnableDiagnosticLogging())
                        .setDefaultValue(ModConfig.isDevEnvironment())
                        //? if !gte_1_16 {
                        /*.setTooltip(raw("reflex.config.enableDiagnosticLogging.tooltip"))
                        *///?} else {
                        .setTooltip(text(raw("reflex.config.enableDiagnosticLogging.tooltip")))
                        //?}
                        .setSaveConsumer(ModConfig.INSTANCE::setEnableDiagnosticLogging)
                        .build());

        displayDebugCategory.addEntry(
                entryBuilder.startDoubleField(
                                label("reflex.config.manualSleepOffsetMs"),
                                ModConfig.INSTANCE.getManualSleepOffsetMs())
                        .setDefaultValue(0.0d)
                        //? if !gte_1_16 {
                        /*.setTooltip(raw("reflex.config.manualSleepOffsetMs.tooltip"))
                        *///?} else {
                        .setTooltip(text(raw("reflex.config.manualSleepOffsetMs.tooltip")))
                        //?}
                        .setSaveConsumer(ModConfig.INSTANCE::setManualSleepOffsetMs)
                        .build());

        return builder.build();
    }
}
