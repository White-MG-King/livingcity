package com.livingcity.warehouse;
public final class WarehouseScreens {
    public static final net.minecraft.screen.ScreenHandlerType<WarehouseScreenHandler> TYPE = new net.minecraft.screen.ScreenHandlerType<>(
            WarehouseScreenHandler::new,net.minecraft.resource.featuretoggle.FeatureFlags.VANILLA_FEATURES);
    public static void register(){net.minecraft.registry.Registry.register(net.minecraft.registry.Registries.SCREEN_HANDLER,
            new net.minecraft.util.Identifier("livingcity","warehouse"),TYPE);}
    private WarehouseScreens(){}
}
