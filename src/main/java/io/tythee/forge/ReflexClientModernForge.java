package io.tythee.forge;

//? if forge && gte_1_16 {
/*import io.tythee.ReflexClient;
import io.tythee.config.ConfigScreen;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;

@Mod(ReflexClient.MOD_ID)
public final class ReflexClientModernForge {
    public ReflexClientModernForge() {
        registerDisplayTest();
        if (FMLEnvironment.dist == Dist.CLIENT) {
            ClientOnly.init();
        }
    }
*///?}
//? if forge && gte_1_18 {
/*    private static void registerDisplayTest() {
        ModLoadingContext.get().registerExtensionPoint(
                net.minecraftforge.fml.IExtensionPoint.DisplayTest.class,
                () -> new net.minecraftforge.fml.IExtensionPoint.DisplayTest(
                        () -> net.minecraftforge.network.NetworkConstants.IGNORESERVERONLY,
                        (remote, isServer) -> true));
    }
*///?} elif forge && gte_1_17 {
/*    private static void registerDisplayTest() {
        ModLoadingContext.get().registerExtensionPoint(
                net.minecraftforge.fml.IExtensionPoint.DisplayTest.class,
                () -> new net.minecraftforge.fml.IExtensionPoint.DisplayTest(
                        () -> net.minecraftforge.fmllegacy.network.FMLNetworkConstants.IGNORESERVERONLY,
                        (remote, isServer) -> true));
    }
*///?} elif forge && gte_1_16 {
/*    private static void registerDisplayTest() {
        ModLoadingContext.get().registerExtensionPoint(
                net.minecraftforge.fml.ExtensionPoint.DISPLAYTEST,
                () -> org.apache.commons.lang3.tuple.Pair.of(
                        () -> net.minecraftforge.fml.network.FMLNetworkConstants.IGNORESERVERONLY,
                        (remote, isServer) -> true));
    }
*///?}
//? if forge && gte_1_16 {
/*    private static final class ClientOnly {
        private static void init() {
            ReflexClient.init();
            registerConfigScreen();
        }
*///?}
//? if forge && gte_1_19 {
/*        private static void registerConfigScreen() {
            ModLoadingContext.get().registerExtensionPoint(
                    net.minecraftforge.client.ConfigScreenHandler.ConfigScreenFactory.class,
                    () -> new net.minecraftforge.client.ConfigScreenHandler.ConfigScreenFactory(
                            (mc, parent) -> ConfigScreen.create(parent)));
        }
*///?} elif forge && gte_1_18 {
/*        private static void registerConfigScreen() {
            ModLoadingContext.get().registerExtensionPoint(
                    net.minecraftforge.client.ConfigGuiHandler.ConfigGuiFactory.class,
                    () -> new net.minecraftforge.client.ConfigGuiHandler.ConfigGuiFactory(
                            (mc, parent) -> ConfigScreen.create(parent)));
        }
*///?} elif forge && gte_1_17 {
/*        private static void registerConfigScreen() {
            ModLoadingContext.get().registerExtensionPoint(
                    net.minecraftforge.fmlclient.ConfigGuiHandler.ConfigGuiFactory.class,
                    () -> new net.minecraftforge.fmlclient.ConfigGuiHandler.ConfigGuiFactory(
                            (mc, parent) -> ConfigScreen.create(parent)));
        }
*///?} elif forge && gte_1_16 {
/*        private static void registerConfigScreen() {
            ModLoadingContext.get().registerExtensionPoint(
                    net.minecraftforge.fml.ExtensionPoint.CONFIGGUIFACTORY,
                    () -> (mc, parent) -> ConfigScreen.create(parent));
        }
*///?}
//? if forge && gte_1_16 {
/*    }
}
*///?}