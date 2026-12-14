package dev.flipper.hypixelflipper.gui;

import dev.flipper.hypixelflipper.chat.HypixelChatListener;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.AiModelState;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.ItemRecord;
import dev.flipper.hypixelflipper.service.AuctionFlipScanner;
import dev.flipper.hypixelflipper.service.AuctionFlipScanner.FlipOpportunity;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

public class FlipperGuiScreen extends Screen {
    private static final int ROWS_PER_PAGE = 6;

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
        DATABASE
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
        REALIZED_PROFIT("Mein Profit ↓"),
        MARKET_MEDIAN("Markt-Median ↓"),
        OBSERVATIONS("Beobachtungen ↓");

        private final String label;

        DbSortMode(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    private final AuctionFlipScanner flipScanner;
    private final HypixelChatListener chatListener;
    private final ItemIntelligenceDatabase database;

    private ViewTab activeTab;
    private DealSortMode dealSortMode = DealSortMode.AI_SCORE;
    private DbSortMode dbSortMode = DbSortMode.AI_WEIGHT;
    private ItemRecord inspectedItem = null;
    private String searchQuery = "";
    private EditBox searchBox;
    private int currentPage = 0;
    private long lastObservedScanMs = -1L;

    public FlipperGuiScreen(
            AuctionFlipScanner flipScanner,
            HypixelChatListener chatListener,
            ItemIntelligenceDatabase database,
            ViewTab initialTab
    ) {
        super(Component.literal("Hypixel Flipper — KI & Datenbank"));
        this.flipScanner = flipScanner;
        this.chatListener = chatListener;
        this.database = database;
        this.activeTab = initialTab;
    }

    @Override
    protected void init() {
        this.clearWidgets();

        int panelWidth = Math.min(560, this.width - 20);
        int panelLeft = (this.width - panelWidth) / 2;

        // Obere Tabs: Live KI-Deals vs. KI-Datenbank
        int tabGap = 6;
        int tabW = (panelWidth - tabGap) / 2;
        int tabY = 36;

        Component dealsTabLabel = activeTab == ViewTab.LIVE_DEALS
                ? Component.literal("▶ Live KI-Deals (" + flipScanner.getLatestVerifiedDeals().size() + ")").withStyle(GOLD_BOLD)
                : Component.literal("Live KI-Deals (" + flipScanner.getLatestVerifiedDeals().size() + ")").withStyle(GRAY);

        this.addRenderableWidget(Button.builder(dealsTabLabel, btn -> {
                    this.activeTab = ViewTab.LIVE_DEALS;
                    this.inspectedItem = null;
                    this.currentPage = 0;
                    this.init();
                })
                .bounds(panelLeft, tabY, tabW, 20)
                .build());

        Component dbTabLabel = activeTab == ViewTab.DATABASE
                ? Component.literal("▶ KI-Datenbank (" + database.getTotalTrackedItems() + " Items)").withStyle(AQUA_BOLD)
                : Component.literal("KI-Datenbank (" + database.getTotalTrackedItems() + " Items)").withStyle(GRAY);

        this.addRenderableWidget(Button.builder(dbTabLabel, btn -> {
                    this.activeTab = ViewTab.DATABASE;
                    this.inspectedItem = null;
                    this.currentPage = 0;
                    this.init();
                })
                .bounds(panelLeft + tabW + tabGap, tabY, tabW, 20)
                .build());

        // Wenn ein einzelnes Item in der Datenbank inspiziert wird
        if (activeTab == ViewTab.DATABASE && inspectedItem != null) {
            buildInspectorWidgets(panelLeft, panelWidth);
            buildFooterWidgets(panelLeft, panelWidth, 1);
            return;
        }

        // Suchleiste + 4 Sortier-Buttons
        int filterY = 60;
        int searchW = 148;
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
            int totalPages = buildLiveDealRows(panelLeft, panelWidth);
            buildFooterWidgets(panelLeft, panelWidth, totalPages);
        } else {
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
            int totalPages = buildDatabaseRows(panelLeft, panelWidth);
            buildFooterWidgets(panelLeft, panelWidth, totalPages);
        }
    }

    private int buildLiveDealRows(int panelLeft, int panelWidth) {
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
        int listStartY = 86;
        int rowStride = 22;

        for (int idx = startIdx; idx < endIdx; idx++) {
            final FlipOpportunity opp = deals.get(idx);
            int rowY = listStartY + (idx - startIdx) * rowStride;

            Component rowLabel = Component.literal(opp.freshlyListed() ? "[SNIPE] " : "[DEAL] ")
                    .withStyle(opp.freshlyListed() ? GREEN_BOLD : GOLD_BOLD)
                    .append(Component.literal(truncate(opp.itemName(), 21)).withStyle(WHITE))
                    .append(Component.literal(" | " + HypixelChatListener.formatCoins(opp.buyPrice())).withStyle(YELLOW))
                    .append(Component.literal(" -> " + HypixelChatListener.formatCoins(opp.targetSellPrice())).withStyle(GRAY))
                    .append(Component.literal(" | " + HypixelChatListener.formatSignedCoins(opp.netProfit())
                            + String.format(Locale.US, " (%.0f%%)", opp.roiPercent())).withStyle(GREEN_BOLD))
                    .append(Component.literal(" | KI " + opp.aiScore() + "%").withStyle(AQUA));

            Component tooltipText = Component.literal(opp.itemName()).withStyle(GOLD_BOLD)
                    .append(Component.literal("\nVerkäufer: " + opp.sellerName()).withStyle(WHITE))
                    .append(Component.literal("\nBIN-Kaufpreis: " + HypixelChatListener.formatCoins(opp.buyPrice())).withStyle(YELLOW))
                    .append(Component.literal("\nAktiver Markt-Median: " + HypixelChatListener.formatCoins(opp.marketMedian())).withStyle(GRAY))
                    .append(Component.literal("\nKI-Zielpreis: " + HypixelChatListener.formatCoins(opp.targetSellPrice())).withStyle(WHITE))
                    .append(Component.literal("\nKalibrierter Profit: "
                            + HypixelChatListener.formatSignedCoins(opp.netProfit())).withStyle(GREEN_BOLD))
                    .append(Component.literal(String.format(Locale.US,
                            "\nKI-Score: %d%% | Item-Gewicht: %.2fx (%d BINs / %d Verkäufer)",
                            opp.aiScore(), opp.aiWeight(), opp.activeListings(), opp.uniqueSellers())).withStyle(AQUA))
                    .append(Component.literal("\n\n▶ Klicke, um /ah " + opp.sellerName() + " auszuführen!").withStyle(YELLOW));

            this.addRenderableWidget(Button.builder(rowLabel, btn -> executeAhCommand(opp))
                    .bounds(panelLeft, rowY, panelWidth, 20)
                    .tooltip(Tooltip.create(tooltipText))
                    .build());
        }

        return totalPages;
    }

    private int buildDatabaseRows(int panelLeft, int panelWidth) {
        String filter = searchQuery.trim().toLowerCase(Locale.ROOT);
        List<ItemRecord> records = database.getAllRecordsSnapshot().stream()
                .filter(r -> filter.isEmpty()
                        || (r.displayName != null && r.displayName.toLowerCase(Locale.ROOT).contains(filter))
                        || (r.category != null && r.category.toLowerCase(Locale.ROOT).contains(filter))
                        || (r.tier != null && r.tier.toLowerCase(Locale.ROOT).contains(filter)))
                .sorted(getDbComparator(dbSortMode))
                .collect(Collectors.toList());

        int totalPages = Math.max(1, (int) Math.ceil(records.size() / (double) ROWS_PER_PAGE));
        if (currentPage >= totalPages) {
            currentPage = totalPages - 1;
        }

        int startIdx = currentPage * ROWS_PER_PAGE;
        int endIdx = Math.min(records.size(), startIdx + ROWS_PER_PAGE);
        int listStartY = 86;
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

            Component rowLabel = Component.literal(statusTag).withStyle(weightStyle)
                    .append(Component.literal(truncate(rec.displayName != null ? rec.displayName : rec.normalizedKey, 22)).withStyle(WHITE))
                    .append(Component.literal(" | Med: " + HypixelChatListener.formatCoins(rec.emaMarketMedian)).withStyle(YELLOW))
                    .append(Component.literal(" | " + rec.trend.label()).withStyle(GRAY))
                    .append(Component.literal(" | Profit: " + HypixelChatListener.formatSignedCoins(rec.totalRealizedProfitCoins))
                            .withStyle(rec.totalRealizedProfitCoins >= 0 ? GREEN_BOLD : RED_BOLD));

            Component tooltip = Component.literal((rec.displayName != null ? rec.displayName : rec.normalizedKey)).withStyle(GOLD_BOLD)
                    .append(Component.literal("\nKategorie: " + rec.category + " | Tier: " + rec.tier).withStyle(GRAY))
                    .append(Component.literal("\nEMA Markt-Median: " + HypixelChatListener.formatCoins(rec.emaMarketMedian)).withStyle(YELLOW))
                    .append(Component.literal("\nBeobachtungen: " + rec.observationCount
                            + String.format(Locale.US, " | Ø BINs: %.1f | Ø Verkäufer: %.1f", rec.emaActiveListings, rec.emaUniqueSellers)).withStyle(GRAY))
                    .append(Component.literal("\nDeine Trades: " + rec.timesBought + " Käufe / " + rec.timesSold + " Verkäufe ("
                            + rec.wins + "W / " + rec.losses + "L)").withStyle(WHITE))
                    .append(Component.literal("\n\n▶ Klicke für vollständige KI- & Item-Statistiken!").withStyle(AQUA));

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

    private void buildInspectorWidgets(int panelLeft, int panelWidth) {
        int btnY = 192;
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
        int footerY = 222;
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
        int panelWidth = Math.min(560, this.width - 20);
        int panelLeft = (this.width - panelWidth) / 2;
        int panelTop = 6;
        int panelBottom = 250;

        graphics.fill(panelLeft - 6, panelTop, panelLeft + panelWidth + 6, panelBottom, 0xD410131A);
        graphics.fill(panelLeft - 6, panelTop, panelLeft + panelWidth + 6, panelTop + 2, 0xFFFFAA00);

        super.extractRenderState(graphics, mouseX, mouseY, delta);

        int centerX = this.width / 2;
        AiModelState ai = database.getModelStateSnapshot();

        Component header = Component.literal("Hypixel Flipper — KI-Marktdatenbank & Deal-Finder")
                .withStyle(GOLD_BOLD);
        graphics.text(this.font, header, centerX - (this.font.width(header) / 2), 11, 0xFFFFFFFF, true);

        Component aiStatusLine = Component.literal(String.format(Locale.US,
                        "DB: %d Items (%d Scans) | KI-Kalibrierung: %.0f%% | Lern-Episoden: %d | Session: %s",
                        database.getTotalTrackedItems(),
                        database.getTotalMarketObservations(),
                        ai.globalProfitCalibration * 100.0,
                        ai.totalLearningEpisodes,
                        HypixelChatListener.formatSignedCoins(chatListener.getSessionProfit())))
                .withStyle(GRAY);
        graphics.text(this.font, aiStatusLine, centerX - (this.font.width(aiStatusLine) / 2), 23, 0xFFFFFFFF, true);

        if (activeTab == ViewTab.DATABASE && inspectedItem != null) {
            renderInspectorDetails(graphics, panelLeft + 8, 66);
            return;
        }

        if (activeTab == ViewTab.LIVE_DEALS && flipScanner.getLatestVerifiedDeals().isEmpty()) {
            Component emptyText = Component.literal(flipScanner.isScanInProgress()
                            ? "KI analysiert Hypixel Auktionshaus..."
                            : "Keine KI-geprüften Deals im Cache. Klicke auf 'Jetzt Scannen'.")
                    .withStyle(YELLOW);
            graphics.text(this.font, emptyText, centerX - (this.font.width(emptyText) / 2), 130, 0xFFFFFFFF, true);
        } else if (activeTab == ViewTab.DATABASE && database.getTotalTrackedItems() == 0) {
            Component emptyDb = Component.literal("Datenbank ist noch leer — starte einen Scan, um Item-Daten zu sammeln.")
                    .withStyle(YELLOW);
            graphics.text(this.font, emptyDb, centerX - (this.font.width(emptyDb) / 2), 130, 0xFFFFFFFF, true);
        }
    }

    private void renderInspectorDetails(GuiGraphicsExtractor graphics, int leftX, int topY) {
        ItemRecord r = inspectedItem;
        int y = topY;
        int step = 14;

        graphics.text(this.font,
                Component.literal("Item-Inspektor: " + (r.displayName != null ? r.displayName : r.normalizedKey))
                        .withStyle(GOLD_BOLD)
                        .append(Component.literal(" [" + r.tier + " | " + r.category + "]").withStyle(AQUA)),
                leftX, y, 0xFFFFFFFF, true);
        y += step + 2;

        graphics.text(this.font,
                Component.literal("EMA Markt-Median: ").withStyle(GRAY)
                        .append(Component.literal(HypixelChatListener.formatCoins(r.emaMarketMedian)).withStyle(YELLOW))
                        .append(Component.literal(" | EMA LBIN: ").withStyle(GRAY))
                        .append(Component.literal(HypixelChatListener.formatCoins(r.emaLowestBin)).withStyle(WHITE))
                        .append(Component.literal(" | Trend: ").withStyle(GRAY))
                        .append(Component.literal(r.trend.label()).withStyle(AQUA)),
                leftX, y, 0xFFFFFFFF, true);
        y += step;

        graphics.text(this.font,
                Component.literal("Allzeit Min / Max: ").withStyle(GRAY)
                        .append(Component.literal(HypixelChatListener.formatCoins(r.allTimeMinPrice)
                                + " / " + HypixelChatListener.formatCoins(r.allTimeMaxPrice)).withStyle(WHITE))
                        .append(Component.literal(String.format(Locale.US, " | Volatilität: %.1f%%", r.emaVolatility * 100.0))
                                .withStyle(GRAY)),
                leftX, y, 0xFFFFFFFF, true);
        y += step;

        graphics.text(this.font,
                Component.literal(String.format(Locale.US,
                                "Markttiefe: %d Beobachtungen | Ø %.1f aktive BINs | Ø %.1f Verkäufer",
                                r.observationCount, r.emaActiveListings, r.emaUniqueSellers))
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

    private void executeAhCommand(FlipOpportunity opp) {
        Minecraft mc = Minecraft.getInstance();
        mc.gui.setScreen(null);
        if (mc.player != null && mc.player.connection != null) {
            mc.player.connection.sendCommand("ah " + opp.sellerName());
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
                    .thenComparingInt((ItemRecord r) -> r.observationCount).reversed();
            case REALIZED_PROFIT -> Comparator.comparingDouble((ItemRecord r) -> r.totalRealizedProfitCoins).reversed();
            case MARKET_MEDIAN -> Comparator.comparingDouble((ItemRecord r) -> r.emaMarketMedian).reversed();
            case OBSERVATIONS -> Comparator.comparingInt((ItemRecord r) -> r.observationCount).reversed();
        };
    }

    private static String truncate(String text, int maxLen) {
        if (text.length() <= maxLen) return text;
        return text.substring(0, maxLen - 1) + "…";
    }
}
