package dev.flipper.hypixelflipper.hud;

import dev.flipper.hypixelflipper.chat.HypixelChatListener;
import dev.flipper.hypixelflipper.config.FlipperConfig;
import dev.flipper.hypixelflipper.model.ActiveFlip;
import dev.flipper.hypixelflipper.model.PriceStats;
import dev.flipper.hypixelflipper.service.HypixelPriceService;
import net.minecraft.ChatFormatting;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

public class FlipHudRenderer {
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
        if (!config.hudEnabled || mc.player == null || mc.options.hideGui) {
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

        ChatFormatting profitColor = sessionProfit >= 0 ? ChatFormatting.GREEN : ChatFormatting.RED;

        lines.add(Component.literal("Hypixel Flipper")
                .withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD));

        lines.add(Component.literal("Session-Profit: ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal(HypixelChatListener.formatSignedCoins(sessionProfit))
                        .withStyle(profitColor, ChatFormatting.BOLD)));

        lines.add(Component.literal("Flips: ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal(String.valueOf(completedCount)).withStyle(ChatFormatting.WHITE))
                .append(Component.literal(" | Quote: ").withStyle(ChatFormatting.GRAY))
                .append(Component.literal(String.format(Locale.US, "%.1f%%", winRate)).withStyle(ChatFormatting.AQUA)));

        Optional<ActiveFlip> flipOpt = chatListener.getCurrentFlip();
        if (flipOpt.isPresent()) {
            ActiveFlip flip = flipOpt.get();
            double netProfit = flip.status == ActiveFlip.Status.SOLD
                    ? flip.netProfit
                    : flip.getEstimatedNetProfit(config.auctionTaxRate);
            ChatFormatting estColor = netProfit >= 0 ? ChatFormatting.GREEN : ChatFormatting.RED;

            lines.add(Component.literal("Aktuell: ").withStyle(ChatFormatting.GRAY)
                    .append(Component.literal(truncate(flip.itemName, 22)).withStyle(ChatFormatting.YELLOW)));

            lines.add(Component.literal("Kauf: ").withStyle(ChatFormatting.GRAY)
                    .append(Component.literal(HypixelChatListener.formatCoins(flip.buyPrice)).withStyle(ChatFormatting.WHITE))
                    .append(Component.literal(" -> Ziel: ").withStyle(ChatFormatting.GRAY))
                    .append(Component.literal(flip.expectedSellPrice > 0
                            ? HypixelChatListener.formatCoins(flip.expectedSellPrice)
                            : "n/a").withStyle(ChatFormatting.WHITE)));

            String profitLabel = flip.status == ActiveFlip.Status.SOLD ? "Realisiert: " : "Est. Profit (-1%): ";
            lines.add(Component.literal(profitLabel).withStyle(ChatFormatting.GRAY)
                    .append(Component.literal(HypixelChatListener.formatSignedCoins(netProfit)).withStyle(estColor)));
        } else {
            lines.add(Component.literal("Warte auf /ah Transaktion...")
                    .withStyle(ChatFormatting.DARK_GRAY, ChatFormatting.ITALIC));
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
                .withStyle(ChatFormatting.GOLD)
                .append(Component.literal(HypixelChatListener.formatCoins(stats.medianPrice()))
                        .withStyle(ChatFormatting.YELLOW)));
        tooltipLines.add(Component.literal("  Netto nach 1% Steuer: ")
                .withStyle(ChatFormatting.GRAY)
                .append(Component.literal(HypixelChatListener.formatCoins(afterTaxValue))
                        .withStyle(ChatFormatting.GREEN)));
    }

    private static String truncate(String text, int maxLen) {
        if (text.length() <= maxLen) return text;
        return text.substring(0, maxLen - 1) + "…";
    }
}