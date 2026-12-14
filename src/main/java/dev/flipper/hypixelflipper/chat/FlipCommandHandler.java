package dev.flipper.hypixelflipper.chat;

import com.mojang.brigadier.CommandDispatcher;
import dev.flipper.hypixelflipper.config.FlipperConfig;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.AiModelState;
import dev.flipper.hypixelflipper.gui.FlipperGuiScreen.ViewTab;
import dev.flipper.hypixelflipper.model.ActiveFlip;
import dev.flipper.hypixelflipper.service.AuctionFlipScanner;
import dev.flipper.hypixelflipper.service.HypixelPriceService;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;

import java.nio.file.Path;
import java.util.Locale;
import java.util.function.Consumer;

public class FlipCommandHandler {

    private static final Style GOLD_BOLD = Style.EMPTY.withColor(0xFFAA00).withBold(true);
    private static final Style GRAY = Style.EMPTY.withColor(0xAAAAAA);
    private static final Style DARK_GRAY = Style.EMPTY.withColor(0x555555);
    private static final Style AQUA = Style.EMPTY.withColor(0x55FFFF);
    private static final Style GREEN = Style.EMPTY.withColor(0x55FF55);
    private static final Style YELLOW = Style.EMPTY.withColor(0xFFFF55);
    private static final Style RED = Style.EMPTY.withColor(0xFF5555);

    public static void register(
            CommandDispatcher<FabricClientCommandSource> dispatcher,
            FlipperConfig config,
            HypixelChatListener chatListener,
            HypixelPriceService priceService,
            AuctionFlipScanner flipScanner,
            ItemIntelligenceDatabase database,
            Consumer<ViewTab> requestOpenGui
    ) {
        dispatcher.register(ClientCommands.literal("flip")
                .executes(ctx -> {
                    printStatus(config, chatListener, flipScanner, database);
                    return 1;
                })
                .then(ClientCommands.literal("gui").executes(ctx -> {
                    requestOpenGui.accept(ViewTab.LIVE_DEALS);
                    return 1;
                }))
                .then(ClientCommands.literal("db").executes(ctx -> {
                    requestOpenGui.accept(ViewTab.DATABASE);
                    return 1;
                }))
                .then(ClientCommands.literal("ai").executes(ctx -> {
                    printAiStats(database);
                    return 1;
                }))
                .then(ClientCommands.literal("status").executes(ctx -> {
                    printStatus(config, chatListener, flipScanner, database);
                    return 1;
                }))
                .then(ClientCommands.literal("scan").executes(ctx -> {
                    flipScanner.triggerScanAsync(true);
                    return 1;
                }))
                .then(ClientCommands.literal("scanner").executes(ctx -> {
                    boolean nextState = !flipScanner.isAutoScanEnabled();
                    flipScanner.setAutoScanEnabled(nextState);
                    HypixelChatListener.sendClientMessage(
                            Component.literal("[Flipper] ").withStyle(GOLD_BOLD)
                                    .append(Component.literal(nextState
                                                    ? "Auto-Flip-Scanner aktiviert."
                                                    : "Auto-Flip-Scanner pausiert.")
                                            .withStyle(nextState ? GREEN : YELLOW))
                    );
                    return 1;
                }))
                .then(ClientCommands.literal("reset").executes(ctx -> {
                    chatListener.resetSession();
                    HypixelChatListener.sendClientMessage(
                            Component.literal("[Flipper] ").withStyle(GOLD_BOLD)
                                    .append(Component.literal("Session-Statistiken und aktive Flips wurden zurückgesetzt.")
                                            .withStyle(YELLOW))
                    );
                    return 1;
                }))
                .then(ClientCommands.literal("export").executes(ctx -> {
                    try {
                        Path exported = chatListener.exportToCsv();
                        HypixelChatListener.sendClientMessage(
                                Component.literal("[Flipper] ").withStyle(GOLD_BOLD)
                                        .append(Component.literal("Export gespeichert unter: " + exported.getFileName())
                                                .withStyle(GREEN))
                        );
                    } catch (Exception e) {
                        HypixelChatListener.sendClientMessage(
                                Component.literal("[Flipper] Fehler beim Export: " + e.getMessage())
                                        .withStyle(RED)
                        );
                    }
                    return 1;
                }))
                .then(ClientCommands.literal("reload").executes(ctx -> {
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
                    flipScanner.triggerScanAsync(false);
                    database.saveNow();
                    HypixelChatListener.sendClientMessage(
                            Component.literal("[Flipper] ").withStyle(GOLD_BOLD)
                                    .append(Component.literal("Konfiguration neu geladen & KI-Datenbank gespeichert.")
                                            .withStyle(GREEN))
                    );
                    return 1;
                }))
        );
    }

    private static void printAiStats(ItemIntelligenceDatabase database) {
        AiModelState ai = database.getModelStateSnapshot();
        Style dbBtnStyle = Style.EMPTY
                .withColor(0x55FFFF)
                .withBold(true)
                .withUnderlined(true)
                .withClickEvent(new ClickEvent.RunCommand("/flip db"));

        HypixelChatListener.sendClientMessage(
                Component.literal("[Flipper KI] ").withStyle(GOLD_BOLD)
                        .append(Component.literal(String.format(Locale.US,
                                "Datenbank: %d Items (%d Markt-Scans) | Kalibrierung: %.0f%% | Episoden: %d ",
                                database.getTotalTrackedItems(),
                                database.getTotalMarketObservations(),
                                ai.globalProfitCalibration * 100.0,
                                ai.totalLearningEpisodes)).withStyle(GRAY))
                        .append(Component.literal("[Datenbank öffnen]").withStyle(dbBtnStyle))
        );
        HypixelChatListener.sendClientMessage(
                Component.literal("  ↳ KI-Gewichte: ").withStyle(DARK_GRAY)
                        .append(Component.literal(String.format(Locale.US,
                                "Rabatt %.0f%% | Liquidität %.0f%% | Verkäufer %.0f%% | Stabilität %.0f%% | Erfahrung %.0f%%",
                                ai.weightDiscount * 100.0,
                                ai.weightLiquidity * 100.0,
                                ai.weightSellerDiversity * 100.0,
                                ai.weightStability * 100.0,
                                ai.weightPersonalTrack * 100.0)).withStyle(AQUA))
        );
    }

    private static void printStatus(
            FlipperConfig config,
            HypixelChatListener chatListener,
            AuctionFlipScanner flipScanner,
            ItemIntelligenceDatabase database
    ) {
        double profit = chatListener.getSessionProfit();
        int completed = chatListener.getCompletedFlipCount();
        int active = chatListener.getActiveFlipCount();
        double winRate = chatListener.getWinRatePercent();

        Style profitStyle = profit >= 0 ? GREEN : RED;
        Style guiBtnStyle = Style.EMPTY
                .withColor(0x55FFFF)
                .withBold(true)
                .withUnderlined(true)
                .withClickEvent(new ClickEvent.RunCommand("/flip gui"));

        HypixelChatListener.sendClientMessage(
                Component.literal("[Flipper Status] ").withStyle(GOLD_BOLD)
                        .append(Component.literal("Profit: ").withStyle(GRAY))
                        .append(Component.literal(HypixelChatListener.formatSignedCoins(profit)).withStyle(profitStyle))
                        .append(Component.literal(String.format(Locale.US,
                                " | Flips: %d (%.1f%%) | Aktiv: %d | DB: %d Items | Scanner: %s ",
                                completed, winRate, active,
                                database.getTotalTrackedItems(),
                                flipScanner.isAutoScanEnabled() ? "AN" : "AUS")).withStyle(GRAY))
                        .append(Component.literal("[GUI öffnen]").withStyle(guiBtnStyle))
        );

        chatListener.getCurrentFlip().ifPresent(flip -> {
            double est = flip.status == ActiveFlip.Status.SOLD
                    ? flip.netProfit
                    : flip.getEstimatedNetProfit(config.auctionTaxRate);
            HypixelChatListener.sendClientMessage(
                    Component.literal("  ↳ Letzter Flip: ").withStyle(DARK_GRAY)
                            .append(Component.literal(flip.itemName).withStyle(AQUA))
                            .append(Component.literal(" | Kauf: " + HypixelChatListener.formatCoins(flip.buyPrice)
                                    + " | Ziel: " + HypixelChatListener.formatCoins(flip.expectedSellPrice)
                                    + " | Netto: " + HypixelChatListener.formatSignedCoins(est))
                                    .withStyle(GRAY))
            );
        });
    }
}
