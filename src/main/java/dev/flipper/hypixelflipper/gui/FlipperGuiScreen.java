package dev.flipper.hypixelflipper.gui;

import dev.flipper.hypixelflipper.chat.HypixelChatListener;
import dev.flipper.hypixelflipper.service.AuctionFlipScanner;
import dev.flipper.hypixelflipper.service.AuctionFlipScanner.FlipOpportunity;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;

public class FlipperGuiScreen extends Screen {
    private static final int ROWS_PER_PAGE = 7;

    private static final Style GOLD_BOLD = Style.EMPTY.withColor(0xFFAA00).withBold(true);
    private static final Style GRAY = Style.EMPTY.withColor(0xAAAAAA);
    private static final Style AQUA = Style.EMPTY.withColor(0x55FFFF);
    private static final Style WHITE = Style.EMPTY.withColor(0xFFFFFF);
    private static final Style YELLOW = Style.EMPTY.withColor(0xFFFF55);
    private static final Style GREEN_BOLD = Style.EMPTY.withColor(0x55FF55).withBold(true);

    public enum SortMode {
        NET_PROFIT("Profit ↓"),
        ROI_PERCENT("ROI % ↓"),
        SAFETY_SCORE("Sicherheit ↓"),
        BUY_PRICE_ASC("Kaufpreis ↑");

        private final String label;

        SortMode(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    private final AuctionFlipScanner flipScanner;
    private final HypixelChatListener chatListener;

    private SortMode currentSortMode = SortMode.NET_PROFIT;
    private int currentPage = 0;
    private long lastObservedScanMs = -1L;

    public FlipperGuiScreen(AuctionFlipScanner flipScanner, HypixelChatListener chatListener) {
        super(Component.literal("Hypixel Flipper — Geprüfte Deals"));
        this.flipScanner = flipScanner;
        this.chatListener = chatListener;
    }

    @Override
    protected void init() {
        this.clearWidgets();

        int panelWidth = Math.min(540, this.width - 24);
        int panelLeft = (this.width - panelWidth) / 2;

        // Zeile 1: 4 Sortier-Buttons
        int sortGap = 4;
        int sortBtnWidth = (panelWidth - (sortGap * 3)) / 4;
        int sortY = 38;
        SortMode[] modes = SortMode.values();

        for (int i = 0; i < modes.length; i++) {
            final SortMode mode = modes[i];
            boolean active = (mode == currentSortMode);
            Component btnText = active
                    ? Component.literal("▶ " + mode.label()).withStyle(GOLD_BOLD)
                    : Component.literal(mode.label()).withStyle(GRAY);

            this.addRenderableWidget(Button.builder(btnText, btn -> {
                        this.currentSortMode = mode;
                        this.currentPage = 0;
                        this.init();
                    })
                    .bounds(panelLeft + i * (sortBtnWidth + sortGap), sortY, sortBtnWidth, 20)
                    .build());
        }

        // Deal-Liste laden & nach gewählter Sortierart sortieren
        List<FlipOpportunity> deals = flipScanner.getLatestVerifiedDeals();
        deals.sort(getComparator(currentSortMode));
        this.lastObservedScanMs = flipScanner.getLastCompletedScanMs();

        int totalPages = Math.max(1, (int) Math.ceil(deals.size() / (double) ROWS_PER_PAGE));
        if (currentPage >= totalPages) {
            currentPage = totalPages - 1;
        }

        int startIndex = currentPage * ROWS_PER_PAGE;
        int endIndex = Math.min(deals.size(), startIndex + ROWS_PER_PAGE);
        int listStartY = 66;
        int rowStride = 23;

        for (int idx = startIndex; idx < endIndex; idx++) {
            final FlipOpportunity opp = deals.get(idx);
            int rowY = listStartY + (idx - startIndex) * rowStride;

            Component rowLabel = Component.literal(opp.freshlyListed() ? "[SNIPE] " : "[DEAL] ")
                    .withStyle(opp.freshlyListed() ? GREEN_BOLD : GOLD_BOLD)
                    .append(Component.literal(truncate(opp.itemName(), 22)).withStyle(WHITE))
                    .append(Component.literal(" | Kauf: " + HypixelChatListener.formatCoins(opp.buyPrice)).withStyle(YELLOW))
                    .append(Component.literal(" -> " + HypixelChatListener.formatCoins(opp.targetSellPrice)).withStyle(GRAY))
                    .append(Component.literal(" | " + HypixelChatListener.formatSignedCoins(opp.netProfit)
                            + String.format(Locale.US, " (%.0f%%)", opp.roiPercent())).withStyle(GREEN_BOLD))
                    .append(Component.literal(" | Safe " + opp.safetyScore() + "%").withStyle(AQUA));

            Component tooltipText = Component.literal(opp.itemName()).withStyle(GOLD_BOLD)
                    .append(Component.literal("\nVerkäufer: " + opp.sellerName()).withStyle(WHITE))
                    .append(Component.literal("\nBIN-Kaufpreis: " + HypixelChatListener.formatCoins(opp.buyPrice)).withStyle(YELLOW))
                    .append(Component.literal("\n2. Günstigster BIN: " + HypixelChatListener.formatCoins(opp.secondLowestPrice)).withStyle(GRAY))
                    .append(Component.literal("\nAktiver Markt-Median: " + HypixelChatListener.formatCoins(opp.marketMedian)).withStyle(GRAY))
                    .append(Component.literal("\nKonservatives Ziel (-3%): " + HypixelChatListener.formatCoins(opp.targetSellPrice)).withStyle(WHITE))
                    .append(Component.literal("\nKonservativer Netto-Profit: "
                            + HypixelChatListener.formatSignedCoins(opp.netProfit)).withStyle(GREEN_BOLD))
                    .append(Component.literal("\nMarkttiefe: " + opp.activeListings() + " BINs von "
                            + opp.uniqueSellers() + " Spielern (Safety: " + opp.safetyScore() + "%)").withStyle(AQUA))
                    .append(Component.literal("\n\n▶ Klicke, um /ah " + opp.sellerName() + " zu öffnen!").withStyle(YELLOW));

            this.addRenderableWidget(Button.builder(rowLabel, btn -> executeAhCommand(opp))
                    .bounds(panelLeft, rowY, panelWidth, 20)
                    .tooltip(Tooltip.create(tooltipText))
                    .build());
        }

        // Untere Steuerleiste
        int footerY = listStartY + (ROWS_PER_PAGE * rowStride) + 6;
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
        prevBtn.active = currentPage > 0;
        this.addRenderableWidget(prevBtn);

        Button nextBtn = Button.builder(Component.literal("Weiter ▶"), btn -> {
                    if (currentPage + 1 < totalPages) {
                        currentPage++;
                        this.init();
                    }
                })
                .bounds(panelLeft + (footerBtnW + footerGap), footerY, footerBtnW, 20)
                .build();
        nextBtn.active = (currentPage + 1) < totalPages;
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
        if (flipScanner.getLastCompletedScanMs() != lastObservedScanMs) {
            this.init();
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        int panelWidth = Math.min(540, this.width - 24);
        int panelLeft = (this.width - panelWidth) / 2;
        int panelTop = 8;
        int panelBottom = 66 + (ROWS_PER_PAGE * 23) + 34;

        graphics.fill(panelLeft - 6, panelTop, panelLeft + panelWidth + 6, panelBottom, 0xCC10131A);
        graphics.fill(panelLeft - 6, panelTop, panelLeft + panelWidth + 6, panelTop + 2, 0xFFFFAA00);

        super.extractRenderState(graphics, mouseX, mouseY, delta);

        int centerX = this.width / 2;
        Component header = Component.literal("Hypixel Flipper — Geprüfte BIN-Deals")
                .withStyle(GOLD_BOLD);
        graphics.text(this.font, header, centerX - (this.font.width(header) / 2), 14, 0xFFFFFFFF, true);

        List<FlipOpportunity> deals = flipScanner.getLatestVerifiedDeals();
        int totalPages = Math.max(1, (int) Math.ceil(deals.size() / (double) ROWS_PER_PAGE));
        String scanStatus = flipScanner.isScanInProgress()
                ? "Scan läuft..."
                : (deals.size() + " Deals | Seite " + (currentPage + 1) + "/" + totalPages);

        Component subHeader = Component.literal("Sortierung: " + currentSortMode.label()
                        + " | " + scanStatus
                        + " | Session: " + HypixelChatListener.formatSignedCoins(chatListener.getSessionProfit()))
                .withStyle(GRAY);
        graphics.text(this.font, subHeader, centerX - (this.font.width(subHeader) / 2), 26, 0xFFFFFFFF, true);

        if (deals.isEmpty()) {
            Component emptyText = Component.literal(flipScanner.isScanInProgress()
                            ? "Durchsuche Hypixel Auktionshaus nach sicheren Flips..."
                            : "Aktuell keine manipulationssicheren Flips im Cache. Klicke auf 'Jetzt Scannen'.")
                    .withStyle(YELLOW);
            graphics.text(this.font, emptyText, centerX - (this.font.width(emptyText) / 2), 120, 0xFFFFFFFF, true);
        }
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

    private static Comparator<FlipOpportunity> getComparator(SortMode mode) {
        return switch (mode) {
            case NET_PROFIT -> Comparator.comparingDouble(FlipOpportunity::netProfit).reversed();
            case ROI_PERCENT -> Comparator.comparingDouble(FlipOpportunity::roiPercent).reversed();
            case SAFETY_SCORE -> Comparator.comparingInt(FlipOpportunity::safetyScore).reversed()
                    .thenComparing(Comparator.comparingDouble(FlipOpportunity::netProfit).reversed());
            case BUY_PRICE_ASC -> Comparator.comparingDouble(FlipOpportunity::buyPrice);
        };
    }

    private static String truncate(String text, int maxLen) {
        if (text.length() <= maxLen) return text;
        return text.substring(0, maxLen - 1) + "…";
    }
}
