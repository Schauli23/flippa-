package dev.flipper.hypixelflipper.gui;

import dev.flipper.hypixelflipper.chat.HypixelChatListener;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.AiModelState;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.FlipperLeaderboardEntry;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.ItemRecord;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.PortableExportResult;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.PortableImportResult;
import dev.flipper.hypixelflipper.service.AuctionFlipScanner;
import dev.flipper.hypixelflipper.service.AuctionFlipScanner.FlipOpportunity;
import dev.flipper.hypixelflipper.service.CoflnetTrainingService;
import dev.flipper.hypixelflipper.util.ModStoragePaths;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

public class FlipperGuiScreen extends Screen {
    private static final int ROWS_PER_PAGE = 5;

    private static final Style GOLD_BOLD = Style.EMPTY.withColor(0xFFAA00).withBold(true);
    private static final Style GRAY = Style.EMPTY.withColor(0xAAAAAA);
    private static final Style AQUA = Style.EMPTY.withColor(0x55FFFF);
    private static final Style AQUA_BOLD = Style.EMPTY.withColor(0x55FFFF).withBold(true);
    private static final Style WHITE = Style.EMPTY.withColor(0xFFFFFF);
    private static final Style YELLOW = Style.EMPTY.withColor(0xFFFF55);
    private static final Style GREEN_BOLD = Style.EMPTY.withColor(0x55FF55).withBold(true);
    private static final Style RED_BOLD = Style.EMPTY.withColor(0xFF5555).withBold(true);

    public enum ViewTab {
        LIVE_DEALS,
        DATABASE,
        LEADERBOARD
    }

    public enum DealSortMode {
        AI_SCORE("KI-Score ↓"),
        NET_PROFIT("Profit ↓"),
        ROI_PERCENT("ROI % ↓"),
        BUY_PRICE_ASC("Kaufpreis ↑");

        private final String label;

        DealSortMode(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public enum DbSortMode {
        AI_WEIGHT("KI-Gewicht ↓"),
        VERIFIED_FLIPS("Markt-Flips ↓"),
        MARKET_MEDIAN("Markt-Median ↓"),
        OBSERVATIONS("Scans ↓");

        private final String label;

        DbSortMode(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public enum LeaderboardSortMode {
        VERIFIED_PROFIT("Profit ↓"),
        RELIST_POTENTIAL("Relist-Wert ↓"),
        COMPLETED_FLIPS("Flips ↓"),
        AVG_ROI("Ø ROI % ↓");

        private final String label;

        LeaderboardSortMode(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    private final AuctionFlipScanner flipScanner;
    private final HypixelChatListener chatListener;
    private final ItemIntelligenceDatabase database;
    private final CoflnetTrainingService coflnetTrainer;

    private ViewTab activeTab;
    private DealSortMode dealSortMode = DealSortMode.AI_SCORE;
    private DbSortMode dbSortMode = DbSortMode.AI_WEIGHT;
    private LeaderboardSortMode leaderboardSortMode = LeaderboardSortMode.VERIFIED_PROFIT;

    private ItemRecord inspectedItem = null;
    private String searchQuery = "";
    private String statusBanner = "";
    private boolean statusBannerError = false;
    private EditBox searchBox;
    private int currentPage = 0;
    private long lastObservedScanMs = -1L;

    public FlipperGuiScreen(
            AuctionFlipScanner flipScanner,
            HypixelChatListener chatListener,
            ItemIntelligenceDatabase database,
            CoflnetTrainingService coflnetTrainer,
            ViewTab initialTab
    ) {
        super(Component.literal("Hypixel Flipper — KI, Datenbank & Leaderboard"));
        this.flipScanner = flipScanner;
        this.chatListener = chatListener;
        this.database = database;
        this.coflnetTrainer = coflnetTrainer;
        this.activeTab = initialTab;
    }

    @Override
    protected void init() {
        this.clearWidgets();

        int panelWidth = Math.min(575, this.width - 18);
        int panelLeft = (this.width - panelWidth) / 2;

        int tabGap = 4;
        int tabW = (panelWidth - (tabGap * 2)) / 3;
        int tabY = 36;

        Component dealsTabLabel = activeTab == ViewTab.LIVE_DEALS
                ? Component.literal("▶ KI-Deals (" + flipScanner.getLatestVerifiedDeals().size() + ")").withStyle(GOLD_BOLD)
                : Component.literal("KI-Deals (" + flipScanner.getLatestVerifiedDeals().size() + ")").withStyle(GRAY);

        this.addRenderableWidget(Button.builder(dealsTabLabel, btn -> {
                    this.activeTab = ViewTab.LIVE_DEALS;
                    this.inspectedItem = null;
                    this.currentPage = 0;
                    this.init();
                })
                .bounds(panelLeft, tabY, tabW, 20)
                .build());

        Component dbTabLabel = activeTab == ViewTab.DATABASE
                ? Component.literal("▶ Datenbank (" + database.getTotalTrackedItems() + ")").withStyle(AQUA_BOLD)
                : Component.literal("Datenbank (" + database.getTotalTrackedItems() + ")").withStyle(GRAY);

        this.addRenderableWidget(Button.builder(dbTabLabel, btn -> {
                    this.activeTab = ViewTab.DATABASE;
                    this.inspectedItem = null;
                    this.currentPage = 0;
                    this.init();
                })
                .bounds(panelLeft + tabW + tabGap, tabY, tabW, 20)
                .build());

        Component lbTabLabel = activeTab == ViewTab.LEADERBOARD
                ? Component.literal("▶ Leaderboard (" + database.getLeaderboardSnapshot().size() + ")").withStyle(GREEN_BOLD)
                : Component.literal("Leaderboard (" + database.getLeaderboardSnapshot().size() + ")").withStyle(GRAY);

        this.addRenderableWidget(Button.builder(lbTabLabel, btn -> {
                    this.activeTab = ViewTab.LEADERBOARD;
                    this.inspectedItem = null;
                    this.currentPage = 0;
                    this.init();
                })
                .bounds(panelLeft + 2 * (tabW + tabGap), tabY, tabW, 20)
                .build());

        if (activeTab == ViewTab.DATABASE && inspectedItem != null) {
            buildInspectorWidgets(panelLeft, panelWidth);
            buildFooterWidgets(panelLeft, panelWidth, 1);
            return;
        }

        int filterY = 60;
        int searchW = 146;
        this.searchBox = new EditBox(this.font, panelLeft, filterY, searchW, 20, Component.literal("Suche..."));
        this.searchBox.setMaxLength(50);
        this.searchBox.setValue(this.searchQuery);
        this.searchBox.setResponder(text -> {
            if (!text.equals(this.searchQuery)) {
                this.searchQuery = text;
                this.currentPage = 0;
                this.init();
                if (this.searchBox != null) {
                    this.setFocused(this.searchBox);
                }
            }
        });
        this.addRenderableWidget(this.searchBox);

        int sortAreaLeft = panelLeft + searchW + 6;
        int sortAreaW = panelWidth - searchW - 6;
        int sortGap = 3;
        int sortBtnW = (sortAreaW - (sortGap * 3)) / 4;

        if (activeTab == ViewTab.LIVE_DEALS) {
            DealSortMode[] modes = DealSortMode.values();
            for (int i = 0; i < modes.length; i++) {
                final DealSortMode mode = modes[i];
                Component lbl = (mode == dealSortMode)
                        ? Component.literal("• " + mode.label()).withStyle(GOLD_BOLD)
                        : Component.literal(mode.label()).withStyle(GRAY);
                this.addRenderableWidget(Button.builder(lbl, btn -> {
                            this.dealSortMode = mode;
                            this.currentPage = 0;
                            this.init();
                        })
                        .bounds(sortAreaLeft + i * (sortBtnW + sortGap), filterY, sortBtnW, 20)
                        .build());
            }
            int totalPages = buildLiveDealRows(panelLeft, panelWidth, 86);
            buildFooterWidgets(panelLeft, panelWidth, totalPages);
        } else if (activeTab == ViewTab.DATABASE) {
            DbSortMode[] modes = DbSortMode.values();
            for (int i = 0; i < modes.length; i++) {
                final DbSortMode mode = modes[i];
                Component lbl = (mode == dbSortMode)
                        ? Component.literal("• " + mode.label()).withStyle(AQUA_BOLD)
                        : Component.literal(mode.label()).withStyle(GRAY);
                this.addRenderableWidget(Button.builder(lbl, btn -> {
                            this.dbSortMode = mode;
                            this.currentPage = 0;
                            this.init();
                        })
                        .bounds(sortAreaLeft + i * (sortBtnW + sortGap), filterY, sortBtnW, 20)
                        .build());
            }

            buildDatabaseToolsRow(panelLeft, panelWidth, 84);
            int totalPages = buildDatabaseRows(panelLeft, panelWidth, 108);
            buildFooterWidgets(panelLeft, panelWidth, totalPages);
        } else {
            LeaderboardSortMode[] modes = LeaderboardSortMode.values();
            for (int i = 0; i < modes.length; i++) {
                final LeaderboardSortMode mode = modes[i];
                Component lbl = (mode == leaderboardSortMode)
                        ? Component.literal("• " + mode.label()).withStyle(GREEN_BOLD)
                        : Component.literal(mode.label()).withStyle(GRAY);
                this.addRenderableWidget(Button.builder(lbl, btn -> {
                            this.leaderboardSortMode = mode;
                            this.currentPage = 0;
                            this.init();
                        })
                        .bounds(sortAreaLeft + i * (sortBtnW + sortGap), filterY, sortBtnW, 20)
                        .build());
            }
            int totalPages = buildLeaderboardRows(panelLeft, panelWidth, 86);
            buildFooterWidgets(panelLeft, panelWidth, totalPages);
        }
    }

    private void buildDatabaseToolsRow(int panelLeft, int panelWidth, int y) {
        int gap = 4;
        int btnW = (panelWidth - (gap * 2)) / 3;

        Component trainLbl = coflnetTrainer.isTrainingInProgress()
                ? Component.literal("SkyCofl lädt...").withStyle(YELLOW)
                : Component.literal("SkyCofl Trainieren").withStyle(AQUA_BOLD);

        this.addRenderableWidget(Button.builder(trainLbl, btn -> {
                    coflnetTrainer.trainFromCoflnetAsync(true);
                    this.statusBanner = "Coflnet-Training (sky.coflnet.com) gestartet...";
                    this.statusBannerError = false;
                })
                .bounds(panelLeft, y, btnW, 20)
                .tooltip(Tooltip.create(Component.literal("Lädt 7-Tage-Marktdaten & Verkaufszeiten von sky.coflnet.com in die KI.")))
                .build());

        this.addRenderableWidget(Button.builder(
                        Component.literal("DB Export (Copy)").withStyle(GOLD_BOLD),
                        btn -> performClipboardExport())
                .bounds(panelLeft + btnW + gap, y, btnW, 20)
                .tooltip(Tooltip.create(Component.literal("Exportiert die KI-DB als JSON-Datei UND kopiert den FLIPDB1-Code in deine Zwischenablage.")))
                .build());

        this.addRenderableWidget(Button.builder(
                        Component.literal("DB Import (Paste)").withStyle(GREEN_BOLD),
                        btn -> performClipboardImport())
                .bounds(panelLeft + 2 * (btnW + gap), y, btnW, 20)
                .tooltip(Tooltip.create(Component.literal("Fügt einen kopierten FLIPDB1-Code oder JSON-Text aus der Zwischenablage ein (auch aus älteren Mod-Versionen).")))
                .build());
    }

    private void performClipboardExport() {
        try {
            PortableExportResult res = database.exportPortableBundle();
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.keyboardHandler != null) {
                mc.keyboardHandler.setClipboard(res.pasteCode());
            }
            this.statusBanner = "Exportiert (" + res.itemCount() + " Items) & Paste-Code in Zwischenablage kopiert!";
            this.statusBannerError = false;
            HypixelChatListener.sendClientMessage(
                    Component.literal("[Flipper DB] ").withStyle(GOLD_BOLD)
                            .append(Component.literal("Datenbank exportiert (" + res.itemCount() + " Items) & Paste-Code (FLIPDB1) in Zwischenablage kopiert! Datei: "
                                    + res.primaryExportFile()).withStyle(GREEN_BOLD))
            );
        } catch (Exception e) {
            this.statusBanner = "Export-Fehler: " + e.getMessage();
            this.statusBannerError = true;
        }
    }

    private void performClipboardImport() {
        Minecraft mc = Minecraft.getInstance();
        String clip = (mc != null && mc.keyboardHandler != null) ? mc.keyboardHandler.getClipboard() : "";
        PortableImportResult res = database.importPortableData(clip);
        this.statusBanner = res.message();
        this.statusBannerError = !res.success();
        HypixelChatListener.sendClientMessage(
                Component.literal("[Flipper DB] ").withStyle(GOLD_BOLD)
                        .append(Component.literal(res.message()).withStyle(res.success() ? GREEN_BOLD : RED_BOLD))
        );
        if (res.success()) {
            this.currentPage = 0;
            this.init();
        }
    }

    private int buildLiveDealRows(int panelLeft, int panelWidth, int listStartY) {
        String filter = searchQuery.trim().toLowerCase(Locale.ROOT);
        List<FlipOpportunity> deals = flipScanner.getLatestVerifiedDeals().stream()
                .filter(d -> filter.isEmpty()
                        || d.itemName().toLowerCase(Locale.ROOT).contains(filter)
                        || d.sellerName().toLowerCase(Locale.ROOT).contains(filter))
                .sorted(getDealComparator(dealSortMode))
                .collect(Collectors.toList());

        this.lastObservedScanMs = flipScanner.getLastCompletedScanMs();

        int totalPages = Math.max(1, (int) Math.ceil(deals.size() / (double) ROWS_PER_PAGE));
        if (currentPage >= totalPages) {
            currentPage = totalPages - 1;
        }

        int startIdx = currentPage * ROWS_PER_PAGE;
        int endIdx = Math.min(deals.size(), startIdx + ROWS_PER_PAGE);
        int rowStride = 22;

        for (int idx = startIdx; idx < endIdx; idx++) {
            final FlipOpportunity opp = deals.get(idx);
            int rowY = listStartY + (idx - startIdx) * rowStride;

            Component rowLabel = Component.literal(opp.freshlyListed() ? "[SNIPE] " : "[DEAL] ")
                    .withStyle(opp.freshlyListed() ? GREEN_BOLD : GOLD_BOLD)
                    .append(Component.literal(truncate(opp.itemName(), 22)).withStyle(WHITE))
                    .append(Component.literal(" | " + HypixelChatListener.formatCoins(opp.buyPrice())).withStyle(YELLOW))
                    .append(Component.literal(" -> " + HypixelChatListener.formatCoins(opp.targetSellPrice())).withStyle(GRAY))
                    .append(Component.literal(" | " + HypixelChatListener.formatSignedCoins(opp.netProfit())
                            + String.format(Locale.US, " (%.0f%%)", opp.roiPercent())).withStyle(GREEN_BOLD))
                    .append(Component.literal(" | KI " + opp.aiScore() + "%").withStyle(AQUA));

            Component tooltipText = Component.literal(opp.itemName()).withStyle(GOLD_BOLD)
                    .append(Component.literal("\nModifikatoren: " + opp.modifierSummary()
                            + (opp.softModifierValue() > 0
                            ? " (+" + HypixelChatListener.formatCoins(opp.softModifierValue()) + " Teilwert)"
                            : "")).withStyle(AQUA))
                    .append(Component.literal("\nVerkäufer: " + opp.sellerName()).withStyle(WHITE))
                    .append(Component.literal("\nBIN-Kaufpreis: " + HypixelChatListener.formatCoins(opp.buyPrice())).withStyle(YELLOW))
                    .append(Component.literal("\nVergleichs-Median: " + HypixelChatListener.formatCoins(opp.marketMedian())).withStyle(GRAY))
                    .append(Component.literal("\nKI-Zielpreis: " + HypixelChatListener.formatCoins(opp.targetSellPrice())).withStyle(WHITE))
                    .append(Component.literal("\nKalibrierter Profit: "
                            + HypixelChatListener.formatSignedCoins(opp.netProfit())).withStyle(GREEN_BOLD))
                    .append(Component.literal(String.format(Locale.US,
                            "\nKI-Score: %d%% | Item-Gewicht: %.2fx (%d Vergleichs-BINs / %d Verkäufer)",
                            opp.aiScore(), opp.aiWeight(), opp.activeListings(), opp.uniqueSellers())).withStyle(AQUA))
                    .append(Component.literal("\n\n▶ Klicke, um /ah " + opp.sellerName() + " auszuführen!").withStyle(YELLOW));

            this.addRenderableWidget(Button.builder(rowLabel, btn -> executeAhCommand(opp.sellerName()))
                    .bounds(panelLeft, rowY, panelWidth, 20)
                    .tooltip(Tooltip.create(tooltipText))
                    .build());
        }

        return totalPages;
    }

    private int buildDatabaseRows(int panelLeft, int panelWidth, int listStartY) {
        String filter = searchQuery.trim().toLowerCase(Locale.ROOT);
        List<ItemRecord> records = database.getAllRecordsSnapshot().stream()
                .filter(r -> filter.isEmpty()
                        || (r.displayName != null && r.displayName.toLowerCase(Locale.ROOT).contains(filter))
                        || (r.category != null && r.category.toLowerCase(Locale.ROOT).contains(filter))
                        || (r.ultimateEnchant != null && r.ultimateEnchant.toLowerCase(Locale.ROOT).contains(filter)))
                .sorted(getDbComparator(dbSortMode))
                .collect(Collectors.toList());

        int totalPages = Math.max(1, (int) Math.ceil(records.size() / (double) ROWS_PER_PAGE));
        if (currentPage >= totalPages) {
            currentPage = totalPages - 1;
        }

        int startIdx = currentPage * ROWS_PER_PAGE;
        int endIdx = Math.min(records.size(), startIdx + ROWS_PER_PAGE);
        int rowStride = 22;

        for (int idx = startIdx; idx < endIdx; idx++) {
            final ItemRecord rec = records.get(idx);
            int rowY = listStartY + (idx - startIdx) * rowStride;

            Style weightStyle = rec.blacklisted
                    ? RED_BOLD
                    : (rec.aiWeight >= 1.05 ? GREEN_BOLD : (rec.aiWeight < 0.85 ? YELLOW : AQUA));

            String statusTag = rec.blacklisted
                    ? "[GESPERRT] "
                    : String.format(Locale.US, "[KI %.2fx] ", rec.aiWeight);

            double refPrice = rec.emaVerifiedSalePrice > 0 ? rec.emaVerifiedSalePrice : rec.emaMarketMedian;
            String sourceTag = rec.coflnetTrained ? " [Cofl]" : "";

            Component rowLabel = Component.literal(statusTag).withStyle(weightStyle)
                    .append(Component.literal(truncate(rec.displayName != null ? rec.displayName : rec.comparableKey, 21)).withStyle(WHITE))
                    .append(Component.literal(" | Wert: " + HypixelChatListener.formatCoins(refPrice)).withStyle(YELLOW))
                    .append(Component.literal(" | Flips: " + rec.verifiedMarketFlips + sourceTag).withStyle(AQUA))
                    .append(Component.literal(" | " + rec.trend.label()).withStyle(GRAY));

            Component tooltip = Component.literal((rec.displayName != null ? rec.displayName : rec.comparableKey)).withStyle(GOLD_BOLD)
                    .append(Component.literal("\nVergleichsgruppe: " + rec.comparableKey).withStyle(GRAY))
                    .append(Component.literal("\nEMA Markt-Median: " + HypixelChatListener.formatCoins(rec.emaMarketMedian)).withStyle(YELLOW))
                    .append(Component.literal("\nEMA Echte Verkäufe: " + HypixelChatListener.formatCoins(rec.emaVerifiedSalePrice)
                            + " (" + rec.observedSalesCount + " Verkäufe)").withStyle(GREEN_BOLD))
                    .append(Component.literal(rec.coflnetTrained
                            ? String.format(Locale.US, "\nSkyCofl 7d-Median: %s (%.1f Sales/Tag)",
                            HypixelChatListener.formatCoins(rec.coflnet7dMedian), rec.coflnetDailySales)
                            : "\nSkyCofl: Noch nicht synchronisiert").withStyle(AQUA))
                    .append(Component.literal("\n\n▶ Klicke für vollständige KI- & Item-Statistiken!").withStyle(YELLOW));

            this.addRenderableWidget(Button.builder(rowLabel, btn -> {
                        this.inspectedItem = rec;
                        this.init();
                    })
                    .bounds(panelLeft, rowY, panelWidth, 20)
                    .tooltip(Tooltip.create(tooltip))
                    .build());
        }

        return totalPages;
    }

    private int buildLeaderboardRows(int panelLeft, int panelWidth, int listStartY) {
        String filter = searchQuery.trim().toLowerCase(Locale.ROOT);
        List<FlipperLeaderboardEntry> entries = database.getLeaderboardSnapshot().stream()
                .filter(e -> filter.isEmpty()
                        || (e.playerName != null && e.playerName.toLowerCase(Locale.ROOT).contains(filter))
                        || (e.playerUuid != null && e.playerUuid.toLowerCase(Locale.ROOT).contains(filter)))
                .sorted(getLeaderboardComparator(leaderboardSortMode))
                .collect(Collectors.toList());

        int totalPages = Math.max(1, (int) Math.ceil(entries.size() / (double) ROWS_PER_PAGE));
        if (currentPage >= totalPages) {
            currentPage = totalPages - 1;
        }

        int startIdx = currentPage * ROWS_PER_PAGE;
        int endIdx = Math.min(entries.size(), startIdx + ROWS_PER_PAGE);
        int rowStride = 22;

        for (int idx = startIdx; idx < endIdx; idx++) {
            final FlipperLeaderboardEntry entry = entries.get(idx);
            int rank = idx + 1;
            int rowY = listStartY + (idx - startIdx) * rowStride;

            String displayName = (entry.playerName != null && !entry.playerName.isEmpty())
                    ? entry.playerName
                    : ("UUID:" + entry.playerUuid.substring(0, Math.min(8, entry.playerUuid.length())));

            Style rankStyle = rank == 1 ? GOLD_BOLD : (rank <= 3 ? AQUA_BOLD : GRAY);

            Component rowLabel = Component.literal("#" + rank + " ").withStyle(rankStyle)
                    .append(Component.literal(truncate(displayName, 16)).withStyle(WHITE))
                    .append(Component.literal(" | Profit: " + HypixelChatListener.formatSignedCoins(entry.verifiedRealizedProfit))
                            .withStyle(entry.verifiedRealizedProfit >= 0 ? GREEN_BOLD : RED_BOLD))
                    .append(Component.literal(" | Relists: " + entry.itemsRelisted + " (" + entry.completedFlips + " sold)").withStyle(AQUA))
                    .append(Component.literal(String.format(Locale.US, " | %.0f%% ROI", entry.avgRoiPercent)).withStyle(YELLOW));

            MutableComponent tooltip = Component.literal("#" + rank + " Flipper: " + displayName).withStyle(GOLD_BOLD)
                    .append(Component.literal("\nVerifizierter Profit (verkauft): "
                            + HypixelChatListener.formatSignedCoins(entry.verifiedRealizedProfit)).withStyle(GREEN_BOLD))
                    .append(Component.literal("\nAktives Relist-Potenzial: "
                            + HypixelChatListener.formatSignedCoins(entry.activeRelistPotentialProfit)).withStyle(YELLOW))
                    .append(Component.literal("\nKäufe: " + entry.itemsBought
                            + " | UUID-Relists: " + entry.itemsRelisted
                            + " | Abgeschlossene Flips: " + entry.completedFlips).withStyle(WHITE));

            if (entry.recentFlipSummaries != null && !entry.recentFlipSummaries.isEmpty()) {
                tooltip.append(Component.literal("\n\nLetzte verfolgte Flips:").withStyle(AQUA_BOLD));
                for (String summary : entry.recentFlipSummaries) {
                    tooltip.append(Component.literal("\n • " + summary).withStyle(GRAY));
                }
            }

            if (entry.playerName != null && !entry.playerName.isEmpty()) {
                tooltip.append(Component.literal("\n\n▶ Klicke, um /ah " + entry.playerName + " zu öffnen!").withStyle(YELLOW));
            }

            this.addRenderableWidget(Button.builder(rowLabel, btn -> {
                        if (entry.playerName != null && !entry.playerName.isEmpty()) {
                            executeAhCommand(entry.playerName);
                        }
                    })
                    .bounds(panelLeft, rowY, panelWidth, 20)
                    .tooltip(Tooltip.create(tooltip))
                    .build());
        }

        return totalPages;
    }

    private void buildInspectorWidgets(int panelLeft, int panelWidth) {
        int btnY = 196;
        int gap = 6;
        int btnW = (panelWidth - (gap * 2)) / 3;

        this.addRenderableWidget(Button.builder(
                        Component.literal("KI-Gewicht +0.15").withStyle(GREEN_BOLD),
                        btn -> {
                            database.adjustItemWeightManually(inspectedItem.recordId, 0.15);
                            this.init();
                        })
                .bounds(panelLeft, btnY, btnW, 20)
                .build());

        Component blockLabel = inspectedItem.blacklisted
                ? Component.literal("Item Entsperren").withStyle(YELLOW)
                : Component.literal("Item Sperren").withStyle(RED_BOLD);
        this.addRenderableWidget(Button.builder(blockLabel, btn -> {
                    database.toggleBlacklist(inspectedItem.recordId);
                    this.init();
                })
                .bounds(panelLeft + btnW + gap, btnY, btnW, 20)
                .build());

        this.addRenderableWidget(Button.builder(
                        Component.literal("◀ Zurück zur Liste").withStyle(WHITE),
                        btn -> {
                            this.inspectedItem = null;
                            this.init();
                        })
                .bounds(panelLeft + 2 * (btnW + gap), btnY, btnW, 20)
                .build());
    }

    private void buildFooterWidgets(int panelLeft, int panelWidth, int totalPages) {
        int footerY = 234;
        int footerGap = 4;
        int footerBtnW = (panelWidth - (footerGap * 4)) / 5;

        Button prevBtn = Button.builder(Component.literal("◀ Zurück"), btn -> {
                    if (currentPage > 0) {
                        currentPage--;
                        this.init();
                    }
                })
                .bounds(panelLeft, footerY, footerBtnW, 20)
                .build();
        prevBtn.active = (inspectedItem == null && currentPage > 0);
        this.addRenderableWidget(prevBtn);

        Button nextBtn = Button.builder(Component.literal("Weiter ▶"), btn -> {
                    if (currentPage + 1 < totalPages) {
                        currentPage++;
                        this.init();
                    }
                })
                .bounds(panelLeft + (footerBtnW + footerGap), footerY, footerBtnW, 20)
                .build();
        nextBtn.active = (inspectedItem == null && (currentPage + 1) < totalPages);
        this.addRenderableWidget(nextBtn);

        this.addRenderableWidget(Button.builder(Component.literal("Jetzt Scannen"), btn -> {
                    flipScanner.triggerScanAsync(true);
                })
                .bounds(panelLeft + 2 * (footerBtnW + footerGap), footerY, footerBtnW, 20)
                .build());

        Component autoLabel = Component.literal("Auto: " + (flipScanner.isAutoScanEnabled() ? "AN" : "AUS"))
                .withStyle(flipScanner.isAutoScanEnabled() ? GREEN_BOLD : GRAY);
        this.addRenderableWidget(Button.builder(autoLabel, btn -> {
                    flipScanner.setAutoScanEnabled(!flipScanner.isAutoScanEnabled());
                    this.init();
                })
                .bounds(panelLeft + 3 * (footerBtnW + footerGap), footerY, footerBtnW, 20)
                .build());

        this.addRenderableWidget(Button.builder(Component.literal("Schließen"), btn -> {
                    Minecraft.getInstance().gui.setScreen(null);
                })
                .bounds(panelLeft + 4 * (footerBtnW + footerGap), footerY, footerBtnW, 20)
                .build());
    }

    @Override
    public void tick() {
        super.tick();
        if (activeTab == ViewTab.LIVE_DEALS
                && inspectedItem == null
                && flipScanner.getLastCompletedScanMs() != lastObservedScanMs) {
            this.init();
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        int panelWidth = Math.min(575, this.width - 18);
        int panelLeft = (this.width - panelWidth) / 2;
        int panelTop = 6;
        int panelBottom = 262;

        graphics.fill(panelLeft - 6, panelTop, panelLeft + panelWidth + 6, panelBottom, 0xD410131A);
        graphics.fill(panelLeft - 6, panelTop, panelLeft + panelWidth + 6, panelTop + 2, 0xFFFFAA00);

        super.extractRenderState(graphics, mouseX, mouseY, delta);

        int centerX = this.width / 2;
        AiModelState ai = database.getModelStateSnapshot();
        double maturityPct = database.getModelMaturityFactor() * 100.0;

        Component header = Component.literal("Hypixel Flipper — KI, SkyCofl-Training & Leaderboard")
                .withStyle(GOLD_BOLD);
        graphics.text(this.font, header, centerX - (this.font.width(header) / 2), 11, 0xFFFFFFFF, true);

        Component aiStatusLine = Component.literal(String.format(Locale.US,
                        "KI-Reife: %.0f%% | SkyCofl-Items: %d | UUID-Relists: %d | Markt-Flips: %d | Session: %s",
                        maturityPct,
                        ai.coflnetTrainedItemsCount,
                        ai.totalUuidRelistsTracked,
                        ai.totalVerifiedMarketFlips,
                        HypixelChatListener.formatSignedCoins(chatListener.getSessionProfit())))
                .withStyle(GRAY);
        graphics.text(this.font, aiStatusLine, centerX - (this.font.width(aiStatusLine) / 2), 23, 0xFFFFFFFF, true);

        if (activeTab == ViewTab.DATABASE && inspectedItem != null) {
            renderInspectorDetails(graphics, panelLeft + 8, 66);
            return;
        }

        if (activeTab == ViewTab.DATABASE) {
            String banner = !statusBanner.isEmpty()
                    ? statusBanner
                    : "Speicherort: " + ModStoragePaths.getShortDisplayPath() + "/hypixelflipper_ai_database.json";
            Component bannerComp = Component.literal(banner)
                    .withStyle(statusBannerError ? RED_BOLD : AQUA);
            graphics.text(this.font, bannerComp, centerX - (this.font.width(bannerComp) / 2), 221, 0xFFFFFFFF, true);
        }

        if (activeTab == ViewTab.LIVE_DEALS && flipScanner.getLatestVerifiedDeals().isEmpty()) {
            Component emptyText = Component.literal(flipScanner.isScanInProgress()
                            ? "KI analysiert Vergleichs-Items im Auktionshaus..."
                            : "Keine KI-geprüften Deals im Cache. Klicke auf 'Jetzt Scannen'.")
                    .withStyle(YELLOW);
            graphics.text(this.font, emptyText, centerX - (this.font.width(emptyText) / 2), 138, 0xFFFFFFFF, true);
        } else if (activeTab == ViewTab.DATABASE && database.getTotalTrackedItems() == 0) {
            Component emptyDb = Component.literal("Datenbank leer — klicke oben auf 'SkyCofl Trainieren' oder 'DB Import (Paste)'.")
                    .withStyle(YELLOW);
            graphics.text(this.font, emptyDb, centerX - (this.font.width(emptyDb) / 2), 146, 0xFFFFFFFF, true);
        } else if (activeTab == ViewTab.LEADERBOARD && database.getLeaderboardSnapshot().isEmpty()) {
            Component emptyLb = Component.literal("Noch keine UUID-Relists erfasst — läuft automatisch im Hintergrund mit.")
                    .withStyle(YELLOW);
            graphics.text(this.font, emptyLb, centerX - (this.font.width(emptyLb) / 2), 138, 0xFFFFFFFF, true);
        }
    }

    private void renderInspectorDetails(GuiGraphicsExtractor graphics, int leftX, int topY) {
        ItemRecord r = inspectedItem;
        int y = topY;
        int step = 14;

        graphics.text(this.font,
                Component.literal("Item-Inspektor: " + (r.displayName != null ? r.displayName : r.comparableKey))
                        .withStyle(GOLD_BOLD)
                        .append(Component.literal(" [" + r.category + " | Ult: " + r.ultimateEnchant + "]").withStyle(AQUA)),
                leftX, y, 0xFFFFFFFF, true);
        y += step + 2;

        graphics.text(this.font,
                Component.literal("EMA Markt-Median: ").withStyle(GRAY)
                        .append(Component.literal(HypixelChatListener.formatCoins(r.emaMarketMedian)).withStyle(YELLOW))
                        .append(Component.literal(" | SkyCofl 7d: ").withStyle(GRAY))
                        .append(Component.literal(r.coflnetTrained
                                ? HypixelChatListener.formatCoins(r.coflnet7dMedian)
                                : "n/a").withStyle(AQUA))
                        .append(Component.literal(" | Trend: ").withStyle(GRAY))
                        .append(Component.literal(r.trend.label()).withStyle(GREEN_BOLD)),
                leftX, y, 0xFFFFFFFF, true);
        y += step;

        double stdDev = Math.sqrt(Math.max(0.0, r.emaPriceVariance));
        graphics.text(this.font,
                Component.literal("Allzeit Min / Max: ").withStyle(GRAY)
                        .append(Component.literal(HypixelChatListener.formatCoins(r.allTimeMinPrice)
                                + " / " + HypixelChatListener.formatCoins(r.allTimeMaxPrice)).withStyle(WHITE))
                        .append(Component.literal(" | Preis-Streuung (±σ): " + HypixelChatListener.formatCoins(stdDev))
                                .withStyle(GRAY)),
                leftX, y, 0xFFFFFFFF, true);
        y += step;

        graphics.text(this.font,
                Component.literal(String.format(Locale.US,
                                "Markt-Flips: %d verifiziert (%d Verkäufe) | Ø %.1f BINs | Ø %.1f Verkäufer",
                                r.verifiedMarketFlips, r.observedSalesCount, r.emaActiveListings, r.emaUniqueSellers))
                        .withStyle(GRAY),
                leftX, y, 0xFFFFFFFF, true);
        y += step + 4;

        String avgHoldStr = r.avgHoldTimeMs > 0 ? ((r.avgHoldTimeMs / 60_000L) + " Min.") : "n/a";
        graphics.text(this.font,
                Component.literal("Deine Handels-Bilanz: ").withStyle(AQUA_BOLD)
                        .append(Component.literal(r.timesBought + " Käufe, " + r.timesSold + " Verkäufe ("
                                + r.wins + "W / " + r.losses + "L) | Ø Dauer: " + avgHoldStr).withStyle(WHITE)),
                leftX, y, 0xFFFFFFFF, true);
        y += step;

        graphics.text(this.font,
                Component.literal("Realisierter Gesamt-Profit: ").withStyle(GRAY)
                        .append(Component.literal(HypixelChatListener.formatSignedCoins(r.totalRealizedProfitCoins))
                                .withStyle(r.totalRealizedProfitCoins >= 0 ? GREEN_BOLD : RED_BOLD)),
                leftX, y, 0xFFFFFFFF, true);
        y += step;

        graphics.text(this.font,
                Component.literal(String.format(Locale.US,
                                "KI-Parameter: Gewicht %.2fx | Realisierungsfaktor %.0f%% | Status: %s",
                                r.aiWeight,
                                r.realizationFactor * 100.0,
                                r.blacklisted ? "GESPERRT" : "AKTIV"))
                        .withStyle(r.blacklisted ? RED_BOLD : GREEN_BOLD),
                leftX, y, 0xFFFFFFFF, true);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private void executeAhCommand(String playerName) {
        Minecraft mc = Minecraft.getInstance();
        mc.gui.setScreen(null);
        if (mc.player != null && mc.player.connection != null) {
            mc.player.connection.sendCommand("ah " + playerName);
        }
    }

    private static Comparator<FlipOpportunity> getDealComparator(DealSortMode mode) {
        return switch (mode) {
            case AI_SCORE -> Comparator.comparingInt(FlipOpportunity::aiScore).reversed()
                    .thenComparing(Comparator.comparingDouble(FlipOpportunity::netProfit).reversed());
            case NET_PROFIT -> Comparator.comparingDouble(FlipOpportunity::netProfit).reversed();
            case ROI_PERCENT -> Comparator.comparingDouble(FlipOpportunity::roiPercent).reversed();
            case BUY_PRICE_ASC -> Comparator.comparingDouble(FlipOpportunity::buyPrice);
        };
    }

    private static Comparator<ItemRecord> getDbComparator(DbSortMode mode) {
        return switch (mode) {
            case AI_WEIGHT -> Comparator.comparingDouble((ItemRecord r) -> r.aiWeight).reversed()
                    .thenComparingInt((ItemRecord r) -> r.verifiedMarketFlips).reversed();
            case VERIFIED_FLIPS -> Comparator.comparingInt((ItemRecord r) -> r.verifiedMarketFlips).reversed()
                    .thenComparingInt((ItemRecord r) -> r.observedSalesCount).reversed();
            case MARKET_MEDIAN -> Comparator.comparingDouble((ItemRecord r) -> r.emaMarketMedian).reversed();
            case OBSERVATIONS -> Comparator.comparingInt((ItemRecord r) -> r.observationCount).reversed();
        };
    }

    private static Comparator<FlipperLeaderboardEntry> getLeaderboardComparator(LeaderboardSortMode mode) {
        return switch (mode) {
            case VERIFIED_PROFIT -> Comparator.comparingDouble((FlipperLeaderboardEntry e) -> e.verifiedRealizedProfit).reversed()
                    .thenComparing(Comparator.comparingDouble((FlipperLeaderboardEntry e) -> e.activeRelistPotentialProfit).reversed());
            case RELIST_POTENTIAL -> Comparator.comparingDouble((FlipperLeaderboardEntry e) -> e.activeRelistPotentialProfit).reversed();
            case COMPLETED_FLIPS -> Comparator.comparingInt((FlipperLeaderboardEntry e) -> e.completedFlips).reversed()
                    .thenComparingInt((FlipperLeaderboardEntry e) -> e.itemsRelisted).reversed();
            case AVG_ROI -> Comparator.comparingDouble((FlipperLeaderboardEntry e) -> e.avgRoiPercent).reversed();
        };
    }

    private static String truncate(String text, int maxLen) {
        if (text.length() <= maxLen) return text;
        return text.substring(0, maxLen - 1) + "…";
    }
}
