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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class HypixelFlipperClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("HypixelFlipper-Client");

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

        // Live-Verkäufe aus Hypixel auctions_ended direkt in die KI-Datenbank einspeisen
        priceService.registerEndedSaleListener((skyblockId, displayName, salePrice, timestampMs) ->
                feedVerifiedSaleToDatabase(database, skyblockId, displayName, salePrice)
        );

        // 24/7 Über-Nacht-Koordinator: Stößt Coflnet-Training & Auto-Save dauerhaft im Hintergrund an
        ScheduledExecutorService overnightCoordinator = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "HypixelFlipper-OvernightTrainer");
            t.setDaemon(true);
            return t;
        });

        // Alle 8 Minuten Coflnet-Historientraining anstoßen (läuft parallel zu SkyAH, Moulberry & auctions_ended)
        overnightCoordinator.scheduleAtFixedRate(() -> {
            if (priceService.isOvernightAutoLearningActive()) {
                triggerCoflnetTrainingSafely(coflnetTrainer);
            }
        }, 15L, 480L, TimeUnit.SECONDS);

        // Alle 5 Minuten gesamten KI-Lernstand automatisch auf die Festplatte sichern
        overnightCoordinator.scheduleAtFixedRate(() -> {
            try {
                database.saveNow();
                priceService.saveDiskCacheAsync();
            } catch (Exception e) {
                LOGGER.debug("Fehler beim Über-Nacht-AutoSave: {}", e.getMessage());
            }
        }, 180L, 300L, TimeUnit.SECONDS);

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

        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            overnightCoordinator.shutdownNow();
            database.saveNow();
            priceService.saveDiskCacheAsync();
        });
    }

    private static void triggerCoflnetTrainingSafely(CoflnetTrainingService trainer) {
        if (trainer == null) return;
        try {
            for (Method m : trainer.getClass().getMethods()) {
                if (m.getName().equals("isTraining") && m.getParameterCount() == 0 && m.getReturnType() == boolean.class) {
                    boolean running = (boolean) m.invoke(trainer);
                    if (running) {
                        return;
                    }
                }
            }
            String[] candidateMethods = {"startTrainingAsync", "runTrainingAsync", "trainAllAsync", "startBackgroundTraining"};
            for (String name : candidateMethods) {
                for (Method m : trainer.getClass().getMethods()) {
                    if (m.getName().equals(name) && m.getParameterCount() == 0) {
                        m.invoke(trainer);
                        LOGGER.info("Über-Nacht-Training via CoflnetTrainingService.{}() gestartet.", name);
                        return;
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.debug("Konnte CoflnetTrainingService nicht automatisch anstoßen: {}", e.getMessage());
        }
    }

    private static void feedVerifiedSaleToDatabase(
            ItemIntelligenceDatabase database,
            String skyblockId,
            String displayName,
            double salePrice
    ) {
        if (database == null || skyblockId == null || salePrice <= 0) return;
        try {
            String key = skyblockId + "|NONE";
            for (Method m : database.getClass().getMethods()) {
                if (m.getName().equals("recordVerifiedSale") && m.getParameterCount() == 3) {
                    Class<?>[] p = m.getParameterTypes();
                    if (p[0] == String.class && p[1] == String.class && p[2] == double.class) {
                        m.invoke(database, displayName, key, salePrice);
                        return;
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }
}
