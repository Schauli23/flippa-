package dev.flipper.hypixelflipper;

import com.mojang.blaze3d.platform.InputConstants;
import dev.flipper.hypixelflipper.chat.FlipCommandHandler;
import dev.flipper.hypixelflipper.chat.HypixelChatListener;
import dev.flipper.hypixelflipper.config.FlipperConfig;
import dev.flipper.hypixelflipper.hud.FlipHudRenderer;
import dev.flipper.hypixelflipper.service.HypixelPriceService;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class HypixelFlipperClient implements ClientModInitializer {
    public static final String MOD_ID = "hypixelflipper";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static final KeyMapping.Category KEY_CATEGORY =
            KeyMapping.Category.register(Identifier.fromNamespaceAndPath(MOD_ID, "main"));

    @Override
    public void onInitializeClient() {
        FlipperConfig config = FlipperConfig.load();
        HypixelPriceService priceService = new HypixelPriceService(config);
        HypixelChatListener chatListener = new HypixelChatListener(config, priceService);
        FlipHudRenderer hudRenderer = new FlipHudRenderer(config, chatListener, priceService);

        priceService.forceRefreshAsync();

        KeyMapping toggleHudKey = KeyMappingHelper.registerKeyBinding(new KeyMapping(
                "key.hypixelflipper.toggle_hud",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_H,
                KEY_CATEGORY
        ));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (toggleHudKey.consumeClick()) {
                config.hudEnabled = !config.hudEnabled;
                config.save();
                HypixelChatListener.sendClientMessage(
                        Component.literal("[Flipper] ").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
                                .append(Component.literal(config.hudEnabled ? "HUD eingeblendet." : "HUD ausgeblendet.")
                                        .withStyle(config.hudEnabled ? ChatFormatting.GREEN : ChatFormatting.GRAY))
                );
            }
        });

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!overlay) {
                chatListener.onChatMessage(message);
            }
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                FlipCommandHandler.register(dispatcher, config, chatListener, priceService)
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
