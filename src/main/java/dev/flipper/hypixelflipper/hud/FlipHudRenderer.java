package dev.flipper.hypixelflipper.hud;

import dev.flipper.hypixelflipper.chat.HypixelChatListener;
import dev.flipper.hypixelflipper.config.FlipperConfig;
import dev.flipper.hypixelflipper.model.ActiveFlip;
import dev.flipper.hypixelflipper.model.PriceStats;
import dev.flipper.hypixelflipper.service.HypixelPriceService;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

public class FlipHudRenderer {
    private static final Style GOLD = Style.EMPTY.withColor(0xFFAA00);
    private static final Style GOLD_BOLD = Style.EMPTY.withColor(0xFFAA00).withBold(true);
    private static final Style GRAY = Style.EMPTY.withColor(0xAAAAAA);
    private static final Style DARK_GRAY_ITALIC = Style.EMPTY.withColor(0x555555).withItalic(true);
    private static final Style WHITE = Style.EMPTY.withColor(0xFFFFFF);
    private static final Style AQUA = Style.EMPTY.withColor(0x55FFFF);
    private static final Style YELLOW = Style.EMPTY.withColor(0xFFFF55);
    private static final Style GREEN = Style.EMPTY.withColor(0x55FF55);
    private static final Style GREEN_BOLD = Style.EMPTY.withColor(0x55FF55).withBold(true);
    private static final Style RED = Style.EMPTY.withColor(0xFF5555);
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

    public void renderHud(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
        Minecraft mc = Minecraft.getInstance();
        if (!config.hudEnabled || mc.player == null || (mc.gui != null && mc.gui.hud != null && mc.gui.hud.isHidden())) {
            return;
        }

        Font font = mc.font;
        List<Component> lines = buildHudLines();

        int padding = 6;
        int lineHeight = font.lineHeight + 2;
        int maxTextWidth = 0;
        for (Component line : lines) {
            maxTextWidth = Math.max(maxTextWidth, font.width(line));
        }

        int boxWidth = maxTextWidth + padding * 2;
        int boxHeight = (lines.size() * lineHeight) + padding * 2 - 2;

        int screenW = graphics.guiWidth();
        int screenH = graphics.guiHeight();
        int clampedX = Math.max(0, Math.min(config.hudX, Math.max(0, screenW - (int) (boxWidth * config.hudScale))));
        int clampedY = Math.max(0, Math.min(config.hudY, Math.max(0, screenH - (int) (boxHeight * config.hudScale))));

        graphics.pose().pushMatrix();
        graphics.pose().translate(clampedX, clampedY);
        graphics.pose().scale(config.hudScale, config.hudScale);

        int bgColor = (config.hudBackgroundAlpha << 24) | 0x12141A;
        int accentBorderColor = 0xFFFFAA00;

        graphics.fill(0, 0, boxWidth, boxHeight, bgColor);
        graphics.fill(0, 0, 2, boxHeight, accentBorderColor);

        int currentY = padding;
        for (Component line : lines) {
            graphics.text(font, line, padding + 2, currentY, 0xFFFFFFFF, true);
            currentY += lineHeight;
        }

        graphics.pose().popMatrix();
    }

    private List<Component> buildHudLines() {
        List<Component> lines = new ArrayList<>();

        double sessionProfit = chatListener.getSessionProfit();
        int completedCount = chatListener.getCompletedFlipCount();
        double winRate = chatListener.getWinRatePercent();

        Style profitStyle = sessionProfit >= 0 ? GREEN_BOLD : RED_BOLD;

        lines.add(Component.literal("Hypixel Flipper").withStyle(GOLD_BOLD));

        lines.add(Component.literal("Session-Profit: ").withStyle(GRAY)
                .append(Component.literal(HypixelChatListener.formatSignedCoins(sessionProfit))
                        .withStyle(profitStyle)));

        lines.add(Component.literal("Flips: ").withStyle(GRAY)
                .append(Component.literal(String.valueOf(completedCount)).withStyle(WHITE))
                .append(Component.literal(" | Quote: ").withStyle(GRAY))
                .append(Component.literal(String.format(Locale.US, "%.1f%%", winRate)).withStyle(AQUA)));

        Optional<ActiveFlip> flipOpt = chatListener.getCurrentFlip();
        if (flipOpt.isPresent()) {
            ActiveFlip flip = flipOpt.get();
            double netProfit = flip.status == ActiveFlip.Status.SOLD
                    ? flip.netProfit
                    : flip.getEstimatedNetProfit(config.auctionTaxRate);
            Style estStyle = netProfit >= 0 ? GREEN : RED;

            lines.add(Component.literal("Aktuell: ").withStyle(GRAY)
                    .append(Component.literal(truncate(flip.itemName, 22)).withStyle(YELLOW)));

            lines.add(Component.literal("Kauf: ").withStyle(GRAY)
                    .append(Component.literal(HypixelChatListener.formatCoins(flip.buyPrice)).withStyle(WHITE))
                    .append(Component.literal(" -> Ziel: ").withStyle(GRAY))
                    .append(Component.literal(flip.expectedSellPrice > 0
                            ? HypixelChatListener.formatCoins(flip.expectedSellPrice)
                            : "n/a").withStyle(WHITE)));

            String profitLabel = flip.status == ActiveFlip.Status.SOLD ? "Realisiert: " : "Est. Profit (-1%): ";
            lines.add(Component.literal(profitLabel).withStyle(GRAY)
                    .append(Component.literal(HypixelChatListener.formatSignedCoins(netProfit)).withStyle(estStyle)));
        } else {
            lines.add(Component.literal("Warte auf /ah Transaktion...").withStyle(DARK_GRAY_ITALIC));
        }

        return lines;
    }

    public void appendItemTooltip(
            ItemStack stack,
            Item.TooltipContext context,
            TooltipFlag flag,
            List<Component> tooltipLines
    ) {
        if (!config.showItemTooltips || stack.isEmpty()) {
            return;
        }
        String itemName = stack.getHoverName().getString();
        Optional<PriceStats> statsOpt = priceService.getPriceStats(itemName);
        if (statsOpt.isEmpty()) {
            return;
        }

        PriceStats stats = statsOpt.get();
        double afterTaxValue = stats.medianPrice() * (1.0 - config.auctionTaxRate);

        tooltipLines.add(Component.empty());
        tooltipLines.add(Component.literal("◆ Flipper Median (" + stats.source() + "): ")
                .withStyle(GOLD)
                .append(Component.literal(HypixelChatListener.formatCoins(stats.medianPrice()))
                        .withStyle(YELLOW)));
        tooltipLines.add(Component.literal("  Netto nach 1% Steuer: ")
                .withStyle(GRAY)
                .append(Component.literal(HypixelChatListener.formatCoins(afterTaxValue))
                        .withStyle(GREEN)));
    }

    private static String truncate(String text, int maxLen) {
        if (text.length() <= maxLen) return text;
        return text.substring(0, maxLen - 1) + "…";
    }
}
