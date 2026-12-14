package dev.flipper.hypixelflipper.hud;

import dev.flipper.hypixelflipper.chat.HypixelChatListener;
import dev.flipper.hypixelflipper.config.FlipperConfig;
import dev.flipper.hypixelflipper.model.ActiveFlip;
import dev.flipper.hypixelflipper.model.PriceStats;
import dev.flipper.hypixelflipper.service.HypixelPriceService;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

public class FlipHudRenderer {

    private static final Style GOLD = Style.EMPTY.withColor(0xFFAA00);
    private static final Style GOLD_BOLD = Style.EMPTY.withColor(0xFFAA00).withBold(true);
    private static final Style GRAY = Style.EMPTY.withColor(0xAAAAAA);
    private static final Style AQUA = Style.EMPTY.withColor(0x55FFFF);
    private static final Style WHITE = Style.EMPTY.withColor(0xFFFFFF);
    private static final Style YELLOW = Style.EMPTY.withColor(0xFFFF55);
    private static final Style GREEN = Style.EMPTY.withColor(0x55FF55);
    private static final Style GREEN_BOLD = Style.EMPTY.withColor(0x55FF55).withBold(true);
    private static final Style RED_BOLD = Style.EMPTY.withColor(0xFF5555).withBold(true);

    private final FlipperConfig config;
    private final HypixelChatListener chatListener;
    private final HypixelPriceService priceService;

    public FlipHudRenderer(
            FlipperConfig config,
            HypixelChatListener chatListener,
            HypixelPriceService priceService
    ) {
        this.config = config;
        this.chatListener = chatListener;
        this.priceService = priceService;
    }

    public void extract(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
        if (!config.hudEnabled) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return;
        }

        int x = Math.max(2, config.hudX);
        int y = Math.max(2, config.hudY);
        int boxWidth = 216;
        int lineHeight = 11;

        double profit = chatListener.getSessionProfit();
        int completed = chatListener.getCompletedFlipCount();
        int active = chatListener.getActiveFlipCount();
        double winRate = chatListener.getWinRatePercent();
        Optional<ActiveFlip> currentFlipOpt = chatListener.getCurrentFlip();

        int lines = currentFlipOpt.isPresent() ? 4 : 3;
        int boxHeight = 8 + (lines * lineHeight);

        int alpha = Math.max(0, Math.min(255, (int) Math.round(config.hudBackgroundAlpha * 255.0)));
        int bgColor = (alpha << 24) | 0x10131A;

        graphics.fill(x, y, x + boxWidth, y + boxHeight, bgColor);
        graphics.fill(x, y, x + boxWidth, y + 1, 0xFFFFAA00);

        String mayor = priceService.getCurrentMayorName();
        String mayorTag = (mayor != null && !mayor.isEmpty()) ? (" [" + mayor + "]") : "";

        Component titleLine = Component.literal("Hypixel Flipper").withStyle(GOLD_BOLD)
                .append(Component.literal(mayorTag).withStyle(AQUA));
        graphics.text(mc.font, titleLine, x + 5, y + 4, 0xFFFFFFFF, true);

        Component profitLine = Component.literal("Profit: ").withStyle(GRAY)
                .append(Component.literal(HypixelChatListener.formatSignedCoins(profit))
                        .withStyle(profit >= 0 ? GREEN_BOLD : RED_BOLD))
                .append(Component.literal(String.format(Locale.US, " | %d Flips (%.0f%%)", completed, winRate))
                        .withStyle(GRAY));
        graphics.text(mc.font, profitLine, x + 5, y + 4 + lineHeight, 0xFFFFFFFF, true);

        Component cacheLine = Component.literal("Aktiv: " + active
                        + " | Items: " + priceService.getCachedItemCount()
                        + " | KI-Sales: " + priceService.getLearnedEndedSalesCount())
                .withStyle(GRAY);
        graphics.text(mc.font, cacheLine, x + 5, y + 4 + (lineHeight * 2), 0xFFFFFFFF, true);

        if (currentFlipOpt.isPresent()) {
            ActiveFlip flip = currentFlipOpt.get();
            String shortName = truncate(flip.itemName, 24);
            Component activeLine = Component.literal("▶ " + shortName + " ").withStyle(WHITE)
                    .append(Component.literal("(" + HypixelChatListener.formatCoins(flip.buyPrice) + ")").withStyle(YELLOW));
            graphics.text(mc.font, activeLine, x + 5, y + 4 + (lineHeight * 3), 0xFFFFFFFF, true);
        }
    }

    public void render(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
        extract(graphics, deltaTracker);
    }

    public void appendItemTooltip(
            ItemStack stack,
            Item.TooltipContext context,
            TooltipFlag flag,
            List<Component> tooltipLines
    ) {
        if (stack == null || stack.isEmpty()) {
            return;
        }
        String rawName = stack.getHoverName().getString();
        String cleanName = rawName.replaceAll("§[0-9a-fk-orA-FK-OR]", "").trim();
        Optional<PriceStats> statsOpt = priceService.getPriceStats(cleanName);
        if (statsOpt.isEmpty()) {
            return;
        }

        PriceStats stats = statsOpt.get();
        double effectiveTax = priceService.isDerpyMayorActive()
                ? Math.min(0.15, config.auctionTaxRate * 4.0)
                : config.auctionTaxRate;
        double afterTaxValue = stats.medianPrice() * (1.0 - effectiveTax);

        tooltipLines.add(Component.empty());
        tooltipLines.add(Component.literal("◆ Flipper Median (" + stats.source() + "): ")
                .withStyle(GOLD)
                .append(Component.literal(HypixelChatListener.formatCoins(stats.medianPrice()))
                        .withStyle(YELLOW)));
        tooltipLines.add(Component.literal(String.format(Locale.US, "  Netto nach %.0f%% Steuer: ", effectiveTax * 100.0))
                .withStyle(GRAY)
                .append(Component.literal(HypixelChatListener.formatCoins(afterTaxValue))
                        .withStyle(GREEN)));
    }

    private static String truncate(String text, int maxLen) {
        if (text == null) return "";
        if (text.length() <= maxLen) return text;
        return text.substring(0, maxLen - 1) + "…";
    }
}
