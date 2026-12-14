package dev.flipper.hypixelflipper.chat;

import com.mojang.brigadier.CommandDispatcher;
import dev.flipper.hypixelflipper.config.FlipperConfig;
import dev.flipper.hypixelflipper.model.ActiveFlip;
import dev.flipper.hypixelflipper.service.HypixelPriceService;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;

import java.nio.file.Path;
import java.util.Locale;

public class FlipCommandHandler {

    public static void register(
            CommandDispatcher<FabricClientCommandSource> dispatcher,
            FlipperConfig config,
            HypixelChatListener chatListener,
            HypixelPriceService priceService
    ) {
        dispatcher.register(ClientCommandManager.literal("flip")
                .executes(ctx -> {
                    printStatus(config, chatListener, priceService);
                    return 1;
                })
                .then(ClientCommandManager.literal("status").executes(ctx -> {
                    printStatus(config, chatListener, priceService);
                    return 1;
                }))
                .then(ClientCommandManager.literal("reset").executes(ctx -> {
                    chatListener.resetSession();
                    HypixelChatListener.sendClientMessage(
                            Component.literal("[Flipper] ").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
                                    .append(Component.literal("Session-Statistiken und aktive Flips wurden zurückgesetzt.")
                                            .withStyle(ChatFormatting.YELLOW))
                    );
                    return 1;
                }))
                .then(ClientCommandManager.literal("export").executes(ctx -> {
                    try {
                        Path exported = chatListener.exportToCsv();
                        HypixelChatListener.sendClientMessage(
                                Component.literal("[Flipper] ").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
                                        .append(Component.literal("Export gespeichert unter: " + exported.getFileName())
                                                .withStyle(ChatFormatting.GREEN))
                        );
                    } catch (Exception e) {
                        HypixelChatListener.sendClientMessage(
                                Component.literal("[Flipper] Fehler beim Export: " + e.getMessage())
                                        .withStyle(ChatFormatting.RED)
                        );
                    }
                    return 1;
                }))
                .then(ClientCommandManager.literal("reload").executes(ctx -> {
                    FlipperConfig reloaded = FlipperConfig.load();
                    config.hudEnabled = reloaded.hudEnabled;
                    config.hudX = reloaded.hudX;
                    config.hudY = reloaded.hudY;
                    config.hudScale = reloaded.hudScale;
                    config.hudBackgroundAlpha = reloaded.hudBackgroundAlpha;
                    config.chatNotificationsEnabled = reloaded.chatNotificationsEnabled;
                    config.minProfitCoins = reloaded.minProfitCoins;
                    config.auctionTaxRate = reloaded.auctionTaxRate;
                    config.cacheTtlSeconds = reloaded.cacheTtlSeconds;

                    priceService.forceRefreshAsync();
                    HypixelChatListener.sendClientMessage(
                            Component.literal("[Flipper] ").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
                                    .append(Component.literal("Konfiguration neu geladen & API-Cache wird aktualisiert.")
                                            .withStyle(ChatFormatting.GREEN))
                    );
                    return 1;
                }))
        );
    }

    private static void printStatus(
            FlipperConfig config,
            HypixelChatListener chatListener,
            HypixelPriceService priceService
    ) {
        double profit = chatListener.getSessionProfit();
        int completed = chatListener.getCompletedFlipCount();
        int active = chatListener.getActiveFlipCount();
        double winRate = chatListener.getWinRatePercent();

        ChatFormatting profitColor = profit >= 0 ? ChatFormatting.GREEN : ChatFormatting.RED;

        HypixelChatListener.sendClientMessage(
                Component.literal("[Flipper Status] ").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
                        .append(Component.literal("Profit: ").withStyle(ChatFormatting.GRAY))
                        .append(Component.literal(HypixelChatListener.formatSignedCoins(profit)).withStyle(profitColor))
                        .append(Component.literal(String.format(Locale.US, " | Abgeschlossen: %d (Win-Rate: %.1f%%) | Aktiv: %d | Cache: %d Items",
                                completed, winRate, active, priceService.getCachedItemCount())).withStyle(ChatFormatting.GRAY))
        );

        chatListener.getCurrentFlip().ifPresent(flip -> {
            double est = flip.status == ActiveFlip.Status.SOLD
                    ? flip.netProfit
                    : flip.getEstimatedNetProfit(config.auctionTaxRate);
            HypixelChatListener.sendClientMessage(
                    Component.literal("  ↳ Letzter Flip: ").withStyle(ChatFormatting.DARK_GRAY)
                            .append(Component.literal(flip.itemName).withStyle(ChatFormatting.AQUA))
                            .append(Component.literal(" | Kauf: " + HypixelChatListener.formatCoins(flip.buyPrice)
                                    + " | Ziel: " + HypixelChatListener.formatCoins(flip.expectedSellPrice)
                                    + " | Netto: " + HypixelChatListener.formatSignedCoins(est))
                                    .withStyle(ChatFormatting.GRAY))
            );
        });
    }
}