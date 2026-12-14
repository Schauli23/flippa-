package dev.flipper.hypixelflipper;

import com.mojang.blaze3d.platform.InputConstants;
import dev.flipper.hypixelflipper.chat.FlipCommandHandler;
import dev.flipper.hypixelflipper.chat.HypixelChatListener;
import dev.flipper.hypixelflipper.config.FlipperConfig;
import dev.flipper.hypixelflipper.gui.FlipperGuiScreen;
import dev.flipper.hypixelflipper.hud.FlipHudRenderer;
import dev.flipper.hypixelflipper.service.AuctionFlipScanner;
import dev.flipper.hypixelflipper.service.HypixelPriceService;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.KeyMapping;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;

public class HypixelFlipperClient implements ClientModInitializer {
    public static final String MOD_ID = "hypixelflipper";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static final Style GOLD_BOLD = Style.EMPTY.withColor(0xFFAA00).withBold(true);
    private static final Style GREEN = Style.EMPTY.withColor(0x55FF55);
    private static final Style GRAY = Style.EMPTY.withColor(0xAAAAAA);

    private static final KeyMapping.Category KEY_CATEGORY =
            KeyMapping.Category.register(Identifier.fromNamespaceAndPath(MOD_ID, "main"));

    @Override
    public void onInitializeClient() {
        FlipperConfig config = FlipperConfig.load();
        HypixelPriceService priceService = new HypixelPriceService(config);
        HypixelChatListener chatListener = new HypixelChatListener(config, priceService);
        FlipHudRenderer hudRenderer = new FlipHudRenderer(config, chatListener, priceService);
        AuctionFlipScanner flipScanner = new AuctionFlipScanner(config, priceService);
        AtomicBoolean pendingOpenGui = new AtomicBoolean(false);

        priceService.forceRefreshAsync();

        KeyMapping toggleHudKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.hypixelflipper.toggle_hud",
                InputConstants.Type.KEYSYM,
                InputConstants.KEY_H,
                KEY_CATEGORY
        ));

        KeyMapping openGuiKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.hypixelflipper.open_gui",
                InputConstants.Type.KEYSYM,
                InputConstants.KEY_G,
                KEY_CATEGORY
        ));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (toggleHudKey.consumeClick()) {
                config.hudEnabled = !config.hudEnabled;
                config.save();
                HypixelChatListener.sendClientMessage(
                        Component.literal("[Flipper] ").withStyle(GOLD_BOLD)
                                .append(Component.literal(config.hudEnabled ? "HUD eingeblendet." : "HUD ausgeblendet.")
                                        .withStyle(config.hudEnabled ? GREEN : GRAY))
                );
            }

            while (openGuiKey.consumeClick()) {
                if (client.gui.screen() instanceof FlipperGuiScreen) {
                    client.gui.setScreen(null);
                } else {
                    client.gui.setScreen(new FlipperGuiScreen(flipScanner, chatListener));
                }
            }

            if (pendingOpenGui.compareAndSet(true, false)) {
                client.gui.setScreen(new FlipperGuiScreen(flipScanner, chatListener));
            }

            flipScanner.onClientTick();
        });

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
                        () -> pendingOpenGui.set(true)
                )
        );

        HudElementRegistry.attachElementAfter(
                VanillaHudElements.MISC_OVERLAYS,
                Identifier.fromNamespaceAndPath(MOD_ID, "hud"),
                hudRenderer::renderHud
        );
        ItemTooltipCallback.EVENT.register(hudRenderer::appendItemTooltip);

        LOGGER.info("HypixelFlipper für Minecraft 26.2 erfolgreich geladen.");
    }
}
