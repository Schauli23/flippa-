package dev.flipper.hypixelflipper.chat;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import dev.flipper.hypixelflipper.config.FlipperConfig;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase;
import dev.flipper.hypixelflipper.model.ActiveFlip;
import dev.flipper.hypixelflipper.model.PriceStats;
import dev.flipper.hypixelflipper.service.HypixelPriceService;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.NumberFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class HypixelChatListener {
    private static final Logger LOGGER = LoggerFactory.getLogger("HypixelFlipper-Chat");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path HISTORY_PATH = FabricLoader.getInstance()
            .getConfigDir()
            .resolve("hypixelflipper_history.json");

    private static final Style GOLD_BOLD = Style.EMPTY.withColor(0xFFAA00).withBold(true);
    private static final Style GRAY = Style.EMPTY.withColor(0xAAAAAA);
    private static final Style AQUA = Style.EMPTY.withColor(0x55FFFF);
    private static final Style WHITE = Style.EMPTY.withColor(0xFFFFFF);
    private static final Style GREEN = Style.EMPTY.withColor(0x55FF55);
    private static final Style GREEN_BOLD = Style.EMPTY.withColor(0x55FF55).withBold(true);
    private static final Style YELLOW = Style.EMPTY.withColor(0xFFFF55);
    private static final Style RED = Style.EMPTY.withColor(0xFF5555);
    private static final Style RED_BOLD = Style.EMPTY.withColor(0xFF5555).withBold(true);

    private static final Pattern BIN_BUY_PATTERN = Pattern.compile(
            "^You purchased (.+?) for ([\\d,]+(?:\\.\\d+)?) coins!$"
    );
    private static final Pattern AUCTION_BID_PATTERN = Pattern.compile(
            "^You placed a bid of ([\\d,]+(?:\\.\\d+)?) coins on (.+?)!$"
    );
    private static final Pattern AUCTION_CLAIM_ITEM_PATTERN = Pattern.compile(
            "^You claimed (.+?) from .+?'s auction!$"
    );
    private static final Pattern AUCTION_SOLD_LIVE_PATTERN = Pattern.compile(
            "^(?:\\[Auction\\] )?.+? bought (.+?) for ([\\d,]+(?:\\.\\d+)?) coins(?: CLICK|!)?$"
    );
    private static final Pattern AUCTION_COLLECT_COINS_PATTERN = Pattern.compile(
            "^You collected ([\\d,]+(?:\\.\\d+)?) coins from selling (.+?) to .+? in an auction!$"
    );

    private final FlipperConfig config;
    private final HypixelPriceService priceService;
    private final ItemIntelligenceDatabase database;

    private final Deque<ActiveFlip> activeFlips = new ArrayDeque<>();
    private final List<ActiveFlip> completedFlips = new ArrayList<>();
    private ActiveFlip currentHighlightFlip = null;
    private double sessionProfit = 0.0;

    public HypixelChatListener(
            FlipperConfig config,
            HypixelPriceService priceService,
            ItemIntelligenceDatabase database
    ) {
        this.config = config;
        this.priceService = priceService;
        this.database = database;
        loadHistory();
    }

    public void onChatMessage(Component message) {
        String plain = message.getString().replaceAll("§[0-9a-fk-orA-FK-OR]", "").trim();
        if (plain.isEmpty()) return;

        Matcher binBuy = BIN_BUY_PATTERN.matcher(plain);
        if (binBuy.matches()) {
            String itemName = binBuy.group(1).trim();
            double buyPrice = parseCoins(binBuy.group(2));
            registerPurchase(itemName, buyPrice, ActiveFlip.Status.OWNED);
            return;
        }

        Matcher bid = AUCTION_BID_PATTERN.matcher(plain);
        if (bid.matches()) {
            double bidAmount = parseCoins(bid.group(1));
            String itemName = bid.group(2).trim();
            registerPurchase(itemName, bidAmount, ActiveFlip.Status.BID_PLACED);
            return;
        }

        Matcher claimItem = AUCTION_CLAIM_ITEM_PATTERN.matcher(plain);
        if (claimItem.matches()) {
            String itemName = claimItem.group(1).trim();
            String norm = HypixelPriceService.normalizeItemName(itemName);
            for (ActiveFlip flip : activeFlips) {
                if (flip.status == ActiveFlip.Status.BID_PLACED && flip.normalizedKey.equals(norm)) {
                    flip.status = ActiveFlip.Status.OWNED;
                    currentHighlightFlip = flip;
                    saveHistory();
                    break;
                }
            }
            return;
        }

        Matcher liveSold = AUCTION_SOLD_LIVE_PATTERN.matcher(plain);
        if (liveSold.matches()) {
            String itemName = liveSold.group(1).trim();
            double sellPrice = parseCoins(liveSold.group(2));
            registerSale(itemName, sellPrice);
            return;
        }

        Matcher collectCoins = AUCTION_COLLECT_COINS_PATTERN.matcher(plain);
        if (collectCoins.matches()) {
            double sellPrice = parseCoins(collectCoins.group(1));
            String itemName = collectCoins.group(2).trim();
            registerSale(itemName, sellPrice);
        }
    }

    private void registerPurchase(String itemName, double buyPrice, ActiveFlip.Status initialStatus) {
        String normalized = HypixelPriceService.normalizeItemName(itemName);
        Optional<PriceStats> statsOpt = priceService.getPriceStats(itemName);
        double expectedSell = statsOpt.map(PriceStats::medianPrice).orElse(0.0);

        if (initialStatus == ActiveFlip.Status.BID_PLACED) {
            for (ActiveFlip existing : activeFlips) {
                if (existing.status == ActiveFlip.Status.BID_PLACED && existing.normalizedKey.equals(normalized)) {
                    existing.buyPrice = buyPrice;
                    existing.expectedSellPrice = expectedSell;
                    currentHighlightFlip = existing;
                    saveHistory();
                    return;
                }
            }
        }

        ActiveFlip flip = new ActiveFlip(itemName, normalized, buyPrice, expectedSell, initialStatus);
        activeFlips.addLast(flip);
        currentHighlightFlip = flip;
        saveHistory();

        database.recordUserPurchase(itemName, normalized, buyPrice, expectedSell);

        if (config.chatNotificationsEnabled && expectedSell > 0) {
            double estProfit = flip.getEstimatedNetProfit(config.auctionTaxRate);
            Style profitStyle = estProfit >= config.minProfitCoins
                    ? GREEN
                    : (estProfit >= 0 ? YELLOW : RED);

            MutableComponent line = Component.literal("[Flipper] ").withStyle(GOLD_BOLD)
                    .append(Component.literal("Kauf: ").withStyle(GRAY))
                    .append(Component.literal(itemName).withStyle(AQUA))
                    .append(Component.literal(" (" + formatCoins(buyPrice) + ") | Ziel-Median: ").withStyle(GRAY))
                    .append(Component.literal(formatCoins(expectedSell)).withStyle(WHITE))
                    .append(Component.literal(" | Est. Profit: ").withStyle(GRAY))
                    .append(Component.literal(formatSignedCoins(estProfit)).withStyle(profitStyle));

            sendClientMessage(line);
        }
    }

    private void registerSale(String itemName, double sellPrice) {
        String normalized = HypixelPriceService.normalizeItemName(itemName);
        ActiveFlip matched = null;

        for (ActiveFlip candidate : activeFlips) {
            if (candidate.normalizedKey.equals(normalized)) {
                matched = candidate;
                break;
            }
        }

        if (matched == null) {
            return;
        }

        activeFlips.remove(matched);
        matched.completeSale(sellPrice, config.auctionTaxRate);
        completedFlips.add(matched);
        sessionProfit += matched.netProfit;
        currentHighlightFlip = matched;
        saveHistory();

        long holdDurationMs = Math.max(0L, matched.soldAtEpochMs - matched.boughtAtEpochMs);
        database.recordUserSale(
                matched.itemName,
                matched.normalizedKey,
                matched.buyPrice,
                matched.expectedSellPrice,
                sellPrice,
                matched.netProfit,
                holdDurationMs
        );

        if (config.chatNotificationsEnabled) {
            Style resultStyle = matched.netProfit >= 0 ? GREEN_BOLD : RED_BOLD;
            MutableComponent line = Component.literal("[Flipper] ").withStyle(GOLD_BOLD)
                    .append(Component.literal("Verkauft: ").withStyle(GRAY))
                    .append(Component.literal(matched.itemName).withStyle(AQUA))
                    .append(Component.literal(" für " + formatCoins(sellPrice) + " | Netto: ").withStyle(GRAY))
                    .append(Component.literal(formatSignedCoins(matched.netProfit)).withStyle(resultStyle))
                    .append(Component.literal(" [KI lernt]").withStyle(AQUA));

            sendClientMessage(line);
        }
    }

    public void resetSession() {
        activeFlips.clear();
        completedFlips.clear();
        currentHighlightFlip = null;
        sessionProfit = 0.0;
        saveHistory();
    }

    public Path exportToCsv() throws IOException {
        Path exportFile = FabricLoader.getInstance()
                .getGameDir()
                .resolve("flipper_export_" + System.currentTimeMillis() + ".csv");

        List<String> lines = new ArrayList<>();
        lines.add("Status;Item;Kaufpreis;ErwarteterZielpreis;Verkaufspreis;Steuer;NettoProfit;KaufZeitstempelMs;VerkaufZeitstempelMs");

        for (ActiveFlip f : completedFlips) {
            lines.add(String.format(Locale.US, "%s;\"%s\";%.2f;%.2f;%.2f;%.2f;%.2f;%d;%d",
                    f.status, f.itemName.replace("\"", "'"), f.buyPrice, f.expectedSellPrice,
                    f.actualSellPrice, f.taxPaid, f.netProfit, f.boughtAtEpochMs, f.soldAtEpochMs));
        }
        for (ActiveFlip f : activeFlips) {
            lines.add(String.format(Locale.US, "%s;\"%s\";%.2f;%.2f;0.00;0.00;%.2f;%d;0",
                    f.status, f.itemName.replace("\"", "'"), f.buyPrice, f.expectedSellPrice,
                    f.getEstimatedNetProfit(config.auctionTaxRate), f.boughtAtEpochMs));
        }

        Files.write(exportFile, lines);
        return exportFile;
    }

    private void saveHistory() {
        try {
            Files.createDirectories(HISTORY_PATH.getParent());
            HistorySnapshot snapshot = new HistorySnapshot(
                    sessionProfit,
                    new ArrayList<>(activeFlips),
                    new ArrayList<>(completedFlips)
            );
            try (Writer writer = Files.newBufferedWriter(HISTORY_PATH)) {
                GSON.toJson(snapshot, writer);
            }
        } catch (IOException e) {
            LOGGER.warn("Konnte Flip-Historie nicht speichern: {}", e.getMessage());
        }
    }

    private void loadHistory() {
        if (!Files.exists(HISTORY_PATH)) return;
        try (Reader reader = Files.newBufferedReader(HISTORY_PATH)) {
            Type type = new TypeToken<HistorySnapshot>() {}.getType();
            HistorySnapshot snapshot = GSON.fromJson(reader, type);
            if (snapshot != null) {
                this.sessionProfit = snapshot.sessionProfit;
                if (snapshot.activeFlips != null) {
                    this.activeFlips.addAll(snapshot.activeFlips);
                }
                if (snapshot.completedFlips != null) {
                    this.completedFlips.addAll(snapshot.completedFlips);
                }
                if (!this.activeFlips.isEmpty()) {
                    this.currentHighlightFlip = this.activeFlips.peekLast();
                } else if (!this.completedFlips.isEmpty()) {
                    this.currentHighlightFlip = this.completedFlips.getLast();
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Konnte gespeicherte Flip-Historie nicht laden: {}", e.getMessage());
        }
    }

    public static void sendClientMessage(Component component) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.sendSystemMessage(component);
        }
    }

    public static double parseCoins(String rawNumber) {
        try {
            return Double.parseDouble(rawNumber.replace(",", "").trim());
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    public static String formatCoins(double value) {
        double abs = Math.abs(value);
        String sign = value < 0 ? "-" : "";
        if (abs >= 1_000_000_000.0) {
            return String.format(Locale.US, "%s%.2fB", sign, abs / 1_000_000_000.0);
        } else if (abs >= 1_000_000.0) {
            return String.format(Locale.US, "%s%.2fM", sign, abs / 1_000_000.0);
        } else if (abs >= 1_000.0) {
            return String.format(Locale.US, "%s%.1fk", sign, abs / 1_000.0);
        }
        NumberFormat nf = NumberFormat.getNumberInstance(Locale.US);
        nf.setMaximumFractionDigits(0);
        return sign + nf.format(Math.round(abs));
    }

    public static String formatSignedCoins(double value) {
        String formatted = formatCoins(value);
        return value > 0 ? "+" + formatted : formatted;
    }

    public double getSessionProfit() {
        return sessionProfit;
    }

    public int getCompletedFlipCount() {
        return completedFlips.size();
    }

    public int getActiveFlipCount() {
        return activeFlips.size();
    }

    public double getWinRatePercent() {
        if (completedFlips.isEmpty()) return 0.0;
        long wins = completedFlips.stream().filter(f -> f.netProfit > 0).count();
        return (wins * 100.0) / completedFlips.size();
    }

    public Optional<ActiveFlip> getCurrentFlip() {
        if (!activeFlips.isEmpty()) {
            return Optional.of(activeFlips.peekLast());
        }
        return Optional.ofNullable(currentHighlightFlip);
    }

    private record HistorySnapshot(
            double sessionProfit,
            List<ActiveFlip> activeFlips,
            List<ActiveFlip> completedFlips
    ) {}
}
