package dev.flipper.hypixelflipper;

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
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class HypixelFlipperClient implements ClientModInitializer {
    public static final String MOD_ID = "hypixelflipper";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static KeyMapping openGuiKeyMapping;
    private static volatile ViewTab pendingGuiTab = null;

    @Override
    public void onInitializeClient() {
        FlipperConfig config = FlipperConfig.load();
        ItemIntelligenceDatabase database = new ItemIntelligenceDatabase();
        HypixelPriceService priceService = new HypixelPriceService(config);
        HypixelChatListener chatListener = new HypixelChatListener(config, priceService, database);
        FlipHudRenderer hudRenderer = new FlipHudRenderer(config, chatListener);
        AuctionFlipScanner flipScanner = new AuctionFlipScanner(config, priceService, database);
        CoflnetTrainingService coflnetTrainer = new CoflnetTrainingService(database);

        openGuiKeyMapping = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.hypixelflipper.open_gui",
                GLFW.GLFW_KEY_G,
                "category.hypixelflipper"
        ));

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!overlay) {
                chatListener.onChatMessage(message);
            }
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                FlipCommandHandler.register(
                        dispatcher,
                        config,
                        chatListener,
                        priceService,
                        flipScanner,
                        database,
                        coflnetTrainer,
                        tab -> pendingGuiTab = tab
                )
        );

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            flipScanner.onClientTick();

            while (openGuiKeyMapping.consumeClick()) {
                openFlipperGui(client, flipScanner, chatListener, database, coflnetTrainer, ViewTab.LIVE_DEALS);
            }

            ViewTab requested = pendingGuiTab;
            if (requested != null && client.player != null) {
                pendingGuiTab = null;
                openFlipperGui(client, flipScanner, chatListener, database, coflnetTrainer, requested);
            }
        });

        HudRenderCallback.EVENT.register(hudRenderer::render);

        priceService.forceRefreshAsync();
        coflnetTrainer.trainFromCoflnetAsync(false);
        LOGGER.info("Hypixel Flipper Mod initialisiert (SkyCofl-Training, Anteilige Modifikatoren & Portabler DB-Export aktiv).");
    }

    private static void openFlipperGui(
            Minecraft client,
            AuctionFlipScanner flipScanner,
            HypixelChatListener chatListener,
            ItemIntelligenceDatabase database,
            CoflnetTrainingService coflnetTrainer,
            ViewTab tab
    ) {
        if (client.screen instanceof FlipperGuiScreen) {
            client.gui.setScreen(null);
        } else {
            client.gui.setScreen(new FlipperGuiScreen(
                    flipScanner,
                    chatListener,
                    database,
                    coflnetTrainer,
                    tab
            ));
        }
    }
}
