package dev.flipper.hypixelflipper;

import com.mojang.blaze3d.platform.InputConstants;
import dev.flipper.hypixelflipper.chat.FlipCommandHandler;
import dev.flipper.hypixelflipper.chat.HypixelChatListener;
import dev.flipper.hypixelflipper.config.FlipperConfig;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase;
import dev.flipper.hypixelflipper.gui.FlipperGuiScreen;
import dev.flipper.hypixelflipper.gui.FlipperGuiScreen.ViewTab;
import dev.flipper.hypixelflipper.hud.FlipHudRenderer;
import dev.flipper.hypixelflipper.service.AuctionFlipScanner;
import dev.flipper.hypixelflipper.service.CoflnetTrainingService;
import dev.flipper.hypixelflipper.service.HypixelPriceService;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;

public class HypixelFlipperClient implements ClientModInitializer {

    private static final KeyMapping.Category FLIPPER_CATEGORY =
            KeyMapping.Category.register(Identifier.fromNamespaceAndPath("hypixelflipper", "main"));

    private KeyMapping openGuiKeyMapping;
    private volatile ViewTab pendingGuiTab = null;

    @Override
    public void onInitializeClient() {
        FlipperConfig config = FlipperConfig.load();
        ItemIntelligenceDatabase database = new ItemIntelligenceDatabase();
        HypixelPriceService priceService = new HypixelPriceService(config);
        CoflnetTrainingService coflnetTrainer = new CoflnetTrainingService(database);
        HypixelChatListener chatListener = new HypixelChatListener(config, priceService, database);
        AuctionFlipScanner flipScanner = new AuctionFlipScanner(config, priceService, database);
        FlipHudRenderer hudRenderer = new FlipHudRenderer(config, chatListener, priceService);

        openGuiKeyMapping = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.hypixelflipper.open_gui",
                InputConstants.Type.KEYSYM,
                InputConstants.KEY_F8,
                FLIPPER_CATEGORY
        ));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                FlipCommandHandler.register(
                        dispatcher,
                        config,
                        chatListener,
                        priceService,
                        flipScanner,
                        database,
                        coflnetTrainer,
                        tab -> this.pendingGuiTab = tab
                )
        );

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!overlay) {
                chatListener.onChatMessage(message);
            }
        });

        HudElementRegistry.attachElementBefore(
                VanillaHudElements.CHAT,
                Identifier.fromNamespaceAndPath("hypixelflipper", "hud"),
                hudRenderer::extract
        );

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openGuiKeyMapping.consumeClick()) {
                if (client.gui.screen() instanceof FlipperGuiScreen) {
                    client.gui.setScreen(null);
                } else {
                    client.gui.setScreen(new FlipperGuiScreen(
                            flipScanner,
                            chatListener,
                            database,
                            coflnetTrainer,
                            ViewTab.LIVE_DEALS
                    ));
                }
            }

            ViewTab requestedTab = this.pendingGuiTab;
            if (requestedTab != null) {
                this.pendingGuiTab = null;
                client.gui.setScreen(new FlipperGuiScreen(
                        flipScanner,
                        chatListener,
                        database,
                        coflnetTrainer,
                        requestedTab
                ));
            }

            flipScanner.onClientTick();
        });

        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> database.saveNow());
    }
}
