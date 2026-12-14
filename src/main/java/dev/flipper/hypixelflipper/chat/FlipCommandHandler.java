package dev.flipper.hypixelflipper.chat;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.flipper.hypixelflipper.config.FlipperConfig;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.AiModelState;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.PortableExportResult;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.PortableImportResult;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.RelistEvent;
import dev.flipper.hypixelflipper.gui.FlipperGuiScreen.ViewTab;
import dev.flipper.hypixelflipper.model.ActiveFlip;
import dev.flipper.hypixelflipper.service.AuctionFlipScanner;
import dev.flipper.hypixelflipper.service.CoflnetTrainingService;
import dev.flipper.hypixelflipper.service.HypixelPriceService;
import dev.flipper.hypixelflipper.util.ModStoragePaths;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

public class FlipCommandHandler {

    private static final Style GOLD_BOLD = Style.EMPTY.withColor(0xFFAA00).withBold(true);
    private static final Style GRAY = Style.EMPTY.withColor(0xAAAAAA);
    private static final Style DARK_GRAY = Style.EMPTY.withColor(0x555555);
    private static final Style AQUA = Style.EMPTY.withColor(0x55FFFF);
    private static final Style WHITE = Style.EMPTY.withColor(0xFFFFFF);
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
            CoflnetTrainingService coflnetTrainer,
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
                .then(ClientCommands.literal("db")
                        .executes(ctx -> {
                            requestOpenGui.accept(ViewTab.DATABASE);
                            return 1;
                        })
                        .then(ClientCommands.literal("export").executes(ctx -> {
                            handleDbExport(database);
                            return 1;
                        }))
                        .then(ClientCommands.literal("import").executes(ctx -> {
                            Minecraft mc = Minecraft.getInstance();
                            String clip = (mc != null && mc.keyboardHandler != null)
                                    ? mc.keyboardHandler.getClipboard()
                                    : "";
                            handleDbImport(database, clip);
                            return 1;
                        }))
                        .then(ClientCommands.literal("paste")
                                .then(ClientCommands.argument("payload", StringArgumentType.greedyString())
                                        .executes(ctx -> {
                                            String payload = StringArgumentType.getString(ctx, "payload");
                                            handleDbImport(database, payload);
                                            return 1;
                                        })))
                )
                .then(ClientCommands.literal("train").executes(ctx -> {
                    coflnetTrainer.trainFromCoflnetAsync(true);
                    return 1;
                }))
                .then(ClientCommands.literal("top").executes(ctx -> {
                    requestOpenGui.accept(ViewTab.LEADERBOARD);
                    return 1;
                }))
                .then(ClientCommands.literal("leaderboard").executes(ctx -> {
                    requestOpenGui.accept(ViewTab.LEADERBOARD);
                    return 1;
                }))
                .then(ClientCommands.literal("relists").executes(ctx -> {
                    printRecentRelists(database);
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
                                        .append(Component.literal("CSV-Export gespeichert unter: " + exported)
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

    private static void handleDbExport(ItemIntelligenceDatabase database) {
        try {
            PortableExportResult res = database.exportPortableBundle();
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.keyboardHandler != null) {
                mc.keyboardHandler.setClipboard(res.pasteCode());
            }
            HypixelChatListener.sendClientMessage(
                    Component.literal("[Flipper DB] ").withStyle(GOLD_BOLD)
                            .append(Component.literal("Exportiert (" + res.itemCount() + " Items, " + res.leaderboardCount() + " Flipper) & FLIPDB1-Code in Zwischenablage kopiert!")
                                    .withStyle(GREEN))
            );
            HypixelChatListener.sendClientMessage(
                    Component.literal("  ↳ Speicherort: ").withStyle(DARK_GRAY)
                            .append(Component.literal(res.primaryExportFile().toString()).withStyle(AQUA))
            );
        } catch (Exception e) {
            HypixelChatListener.sendClientMessage(
                    Component.literal("[Flipper DB] Fehler beim Export: " + e.getMessage()).withStyle(RED)
            );
        }
    }

    private static void handleDbImport(ItemIntelligenceDatabase database, String payload) {
        PortableImportResult res = database.importPortableData(payload);
        HypixelChatListener.sendClientMessage(
                Component.literal("[Flipper DB] ").withStyle(GOLD_BOLD)
                        .append(Component.literal(res.message()).withStyle(res.success() ? GREEN : RED))
        );
    }

    private static void printRecentRelists(ItemIntelligenceDatabase database) {
        List<RelistEvent> relists = database.getRecentRelistsSnapshot();
        if (relists.isEmpty()) {
            HypixelChatListener.sendClientMessage(
                    Component.literal("[Flipper UUID-Tracker] ").withStyle(GOLD_BOLD)
                            .append(Component.literal("Noch keine UUID-Relists erfasst. Läuft im Hintergrund mit.").withStyle(GRAY))
            );
            return;
        }

        HypixelChatListener.sendClientMessage(
                Component.literal("[Flipper UUID-Tracker] ").withStyle(GOLD_BOLD)
                        .append(Component.literal("Letzte erkannte Käufer-Relists:").withStyle(AQUA))
        );
        int max = Math.min(5, relists.size());
        for (int i = 0; i < max; i++) {
            RelistEvent ev = relists.get(i);
            HypixelChatListener.sendClientMessage(
                    Component.literal("  ↳ ").withStyle(DARK_GRAY)
                            .append(Component.literal(ev.flipperName()).withStyle(WHITE))
                            .append(Component.literal(" | " + ev.itemName() + ": ").withStyle(GRAY))
                            .append(Component.literal(HypixelChatListener.formatCoins(ev.buyPrice())
                                    + " -> " + HypixelChatListener.formatCoins(ev.relistPrice())).withStyle(YELLOW))
                            .append(Component.literal(" (" + HypixelChatListener.formatSignedCoins(ev.projectedNetProfit()) + ")")
                                    .withStyle(ev.projectedNetProfit() >= 0 ? GREEN : RED))
            );
        }
    }

    private static void printAiStats(ItemIntelligenceDatabase database) {
        AiModelState ai = database.getModelStateSnapshot();
        Style lbBtnStyle = Style.EMPTY
                .withColor(0x55FF55)
                .withBold(true)
                .withUnderlined(true)
                .withClickEvent(new ClickEvent.RunCommand("/flip top"));

        HypixelChatListener.sendClientMessage(
                Component.literal("[Flipper KI] ").withStyle(GOLD_BOLD)
                        .append(Component.literal(String.format(Locale.US,
                                "Reifegrad: %.0f%% | SkyCofl-Items: %d | UUID-Relists: %d | Markt-Flips: %d ",
                                database.getModelMaturityFactor() * 100.0,
                                ai.coflnetTrainedItemsCount,
                                ai.totalUuidRelistsTracked,
                                ai.totalVerifiedMarketFlips)).withStyle(GRAY))
                        .append(Component.literal("[Leaderboard]").withStyle(lbBtnStyle))
        );
        HypixelChatListener.sendClientMessage(
                Component.literal("  ↳ KI-Gewichte: ").withStyle(DARK_GRAY)
                        .append(Component.literal(String.format(Locale.US,
                                "Rabatt %.0f%% | Liquidität %.0f%% | Verkäufer %.0f%% | Stabilität %.0f%% | Markt-Flips %.0f%% | Eigene %.0f%%",
                                ai.weightDiscount * 100.0,
                                ai.weightLiquidity * 100.0,
                                ai.weightSellerDiversity * 100.0,
                                ai.weightStability * 100.0,
                                ai.weightVerifiedMarketFlips * 100.0,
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
                                " | Flips: %d (%.1f%%) | Aktiv: %d | KI-Reife: %.0f%% | Scanner: %s | Config: %s ",
                                completed, winRate, active,
                                database.getModelMaturityFactor() * 100.0,
                                flipScanner.isAutoScanEnabled() ? "AN" : "AUS",
                                ModStoragePaths.getShortDisplayPath())).withStyle(GRAY))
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
