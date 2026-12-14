package dev.flipper.hypixelflipper.chat;

import dev.flipper.hypixelflipper.config.FlipperConfig;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.ItemRecord;
import dev.flipper.hypixelflipper.model.ActiveFlip;
import dev.flipper.hypixelflipper.model.PriceStats;
import dev.flipper.hypixelflipper.service.HypixelPriceService;
import dev.flipper.hypixelflipper.util.ModStoragePaths;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class HypixelChatListener {
    private static final Logger LOGGER = LoggerFactory.getLogger("HypixelFlipper-Chat");

    private static final Pattern PURCHASE_PATTERN = Pattern.compile(
            "^You purchased (.+?) for ([0-9,]+(?:\\.[0-9]+)?) coins!$",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern CLAIM_WON_PATTERN = Pattern.compile(
            "^You claimed (.+?) from .+?'s auction!$",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern COLLECT_SOLD_PATTERN = Pattern.compile(
            "^You collected ([0-9,]+(?:\\.[0-9]+)?) coins from selling (.+?) to .+? in an auction!$",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern BIN_STARTED_PATTERN = Pattern.compile(
            "^(?:BIN )?Auction started for (.+?)!$",
            Pattern.CASE_INSENSITIVE
    );

    private static final Set<String> REFORGE_PREFIXES = Set.of(
            "ancient", "necrotic", "giant", "withered", "fabled", "spiritual", "precise",
            "loving", "renowned", "submerged", "suspicious", "heroic", "legendary", "mythic",
            "pure", "fierce", "sharp", "rapid", "unreal", "godly", "strong", "superior",
            "wise", "heavy", "light", "titanic", "smart", "clean", "gentle", "odd", "fast",
            "fair", "epic", "rich", "spicy", "hasty", "neat", "awkward", "deadly", "fine",
            "grand", "bizarre", "itchy", "ominous", "pleasant", "pretty", "shiny", "simple",
            "strange", "vivid", "zealous", "candied", "salty", "treacherous", "lucky", "stiff",
            "dirty", "moil", "toil", "blessed", "bountiful", "magnetic", "fruitful", "fleet",
            "stellar", "mithraic", "auspicious", "heated", "ambered", "jaded", "glistening",
            "strengthened", "waxed", "fortified", "blooded", "bustling", "mossy", "festive"
    );

    private static final Style GOLD_BOLD = Style.EMPTY.withColor(0xFFAA00).withBold(true);
    private static final Style GRAY = Style.EMPTY.withColor(0xAAAAAA);
    private static final Style AQUA = Style.EMPTY.withColor(0x55FFFF);
    private static final Style WHITE = Style.EMPTY.withColor(0xFFFFFF);
    private static final Style YELLOW = Style.EMPTY.withColor(0xFFFF55);
    private static final Style GREEN_BOLD = Style.EMPTY.withColor(0x55FF55).withBold(true);
    private static final Style RED_BOLD = Style.EMPTY.withColor(0xFF5555).withBold(true);

    private final FlipperConfig config;
    private final HypixelPriceService priceService;
    private final ItemIntelligenceDatabase database;

    private final List<TrackedFlipEntry> activeFlips = Collections.synchronizedList(new ArrayList<>());
    private final List<TrackedFlipEntry> flipHistory = Collections.synchronizedList(new ArrayList<>());

    private volatile double sessionProfit = 0.0;
    private volatile int completedFlipCount = 0;
    private volatile int winningFlipCount = 0;
    private volatile TrackedFlipEntry lastKnownFlip = null;

    public HypixelChatListener(
            FlipperConfig config,
            HypixelPriceService priceService,
            ItemIntelligenceDatabase database
    ) {
        this.config = config;
        this.priceService = priceService;
        this.database = database;
    }

    public void onChatMessage(Component message) {
        if (message == null) {
            return;
        }
        String rawText = message.getString();
        if (rawText == null || rawText.isEmpty()) {
            return;
        }

        String cleanLine = stripFormatting(rawText).trim();
        if (cleanLine.isEmpty()) {
            return;
        }

        Matcher purchaseMatcher = PURCHASE_PATTERN.matcher(cleanLine);
        if (purchaseMatcher.matches()) {
            String itemName = purchaseMatcher.group(1).trim();
            double buyPrice = parseCoinString(purchaseMatcher.group(2));
            if (buyPrice > 0) {
                handleItemBought(itemName, buyPrice);
            }
            return;
        }

        Matcher soldMatcher = COLLECT_SOLD_PATTERN.matcher(cleanLine);
        if (soldMatcher.matches()) {
            double collectedCoins = parseCoinString(soldMatcher.group(1));
            String itemName = soldMatcher.group(2).trim();
            if (collectedCoins > 0) {
                handleItemSold(itemName, collectedCoins);
            }
            return;
        }

        Matcher startedMatcher = BIN_STARTED_PATTERN.matcher(cleanLine);
        if (startedMatcher.matches()) {
            String itemName = startedMatcher.group(1).trim();
            handleAuctionStarted(itemName);
            return;
        }

        Matcher claimMatcher = CLAIM_WON_PATTERN.matcher(cleanLine);
        if (claimMatcher.matches()) {
            String itemName = claimMatcher.group(1).trim();
            LOGGER.debug("Gewonnene Auktion geclaimt: {}", itemName);
        }
    }

    private void handleItemBought(String rawItemName, double buyPrice) {
        String cleanDisplay = cleanItemDisplayName(rawItemName);
        String comparableKey = resolveComparableKey(cleanDisplay);
        double expectedSellPrice = estimateExpectedSellPrice(cleanDisplay, comparableKey, buyPrice);

        TrackedFlipEntry flip = new TrackedFlipEntry(cleanDisplay, buyPrice, expectedSellPrice);
        activeFlips.add(flip);
        flipHistory.add(flip);
        lastKnownFlip = flip;

        database.recordUserPurchase(cleanDisplay, comparableKey, buyPrice, expectedSellPrice);

        if (config.chatNotificationsEnabled) {
            double estNet = flip.getEstimatedNetProfit(config.auctionTaxRate);
            sendClientMessage(
                    Component.literal("[Flipper Kauf] ").withStyle(GOLD_BOLD)
                            .append(Component.literal(cleanDisplay).withStyle(WHITE))
                            .append(Component.literal(" | Kauf: ").withStyle(GRAY))
                            .append(Component.literal(formatCoins(buyPrice)).withStyle(YELLOW))
                            .append(Component.literal(" | KI-Ziel: ").withStyle(GRAY))
                            .append(Component.literal(formatCoins(expectedSellPrice)).withStyle(AQUA))
                            .append(Component.literal(" (").withStyle(GRAY))
                            .append(Component.literal(formatSignedCoins(estNet)).withStyle(estNet >= 0 ? GREEN_BOLD : RED_BOLD))
                            .append(Component.literal(")").withStyle(GRAY))
            );
        }
    }

    private void handleAuctionStarted(String rawItemName) {
        String cleanDisplay = cleanItemDisplayName(rawItemName);
        TrackedFlipEntry matching = findMatchingActiveFlip(cleanDisplay);
        if (matching != null && config.chatNotificationsEnabled) {
            sendClientMessage(
                    Component.literal("[Flipper Relist] ").withStyle(GOLD_BOLD)
                            .append(Component.literal(cleanDisplay).withStyle(AQUA))
                            .append(Component.literal(" gelistet (Kaufpreis war " + formatCoins(matching.buyPrice) + ").")
                                    .withStyle(GRAY))
            );
        }
    }

    private void handleItemSold(String rawItemName, double collectedCoins) {
        String cleanDisplay = cleanItemDisplayName(rawItemName);
        String comparableKey = resolveComparableKey(cleanDisplay);
        long now = System.currentTimeMillis();

        TrackedFlipEntry matchedFlip = removeMatchingActiveFlip(cleanDisplay);
        double buyPrice;
        double expectedSellPrice;
        long holdDurationMs;

        if (matchedFlip != null) {
            buyPrice = matchedFlip.buyPrice;
            expectedSellPrice = matchedFlip.expectedSellPrice;
            holdDurationMs = Math.max(0L, now - matchedFlip.buyTimestampMs);
            matchedFlip.markSold(collectedCoins);
            lastKnownFlip = matchedFlip;
        } else {
            Optional<ItemRecord> dbRec = database.getRecord(comparableKey);
            double refVal = dbRec.map(r -> r.emaMarketMedian > 0 ? r.emaMarketMedian : collectedCoins).orElse(collectedCoins);
            buyPrice = refVal;
            expectedSellPrice = collectedCoins;
            holdDurationMs = 0L;

            TrackedFlipEntry synthetic = new TrackedFlipEntry(cleanDisplay, buyPrice, expectedSellPrice);
            synthetic.markSold(collectedCoins);
            flipHistory.add(synthetic);
            lastKnownFlip = synthetic;
        }

        double netProfit = collectedCoins - buyPrice;
        sessionProfit += netProfit;
        completedFlipCount++;
        if (netProfit > 0) {
            winningFlipCount++;
        }

        database.recordUserSale(
                cleanDisplay,
                comparableKey,
                buyPrice,
                expectedSellPrice,
                collectedCoins,
                netProfit,
                holdDurationMs
        );

        if (config.chatNotificationsEnabled) {
            double roiPercent = buyPrice > 0 ? (netProfit / buyPrice) * 100.0 : 0.0;
            sendClientMessage(
                    Component.literal("[Flipper Verkauf] ").withStyle(GOLD_BOLD)
                            .append(Component.literal(cleanDisplay).withStyle(WHITE))
                            .append(Component.literal(" | Erlös: ").withStyle(GRAY))
                            .append(Component.literal(formatCoins(collectedCoins)).withStyle(YELLOW))
                            .append(Component.literal(" | Netto: ").withStyle(GRAY))
                            .append(Component.literal(formatSignedCoins(netProfit)
                                            + String.format(Locale.US, " (%.1f%%)", roiPercent))
                                    .withStyle(netProfit >= 0 ? GREEN_BOLD : RED_BOLD))
            );
        }
    }

    private double estimateExpectedSellPrice(String cleanDisplay, String comparableKey, double buyPrice) {
        Optional<ItemRecord> dbOpt = database.getRecord(comparableKey);
        if (dbOpt.isPresent()) {
            ItemRecord rec = dbOpt.get();
            double ref = rec.emaVerifiedSalePrice > 0 ? rec.emaVerifiedSalePrice : rec.emaMarketMedian;
            if (ref > buyPrice) {
                return Math.floor(ref * 0.97 * rec.realizationFactor);
            }
        }

        Optional<PriceStats> statsOpt = priceService.getPriceStats(cleanDisplay);
        if (statsOpt.isPresent() && statsOpt.get().medianPrice() > buyPrice) {
            return Math.floor(statsOpt.get().medianPrice() * 0.97);
        }

        return Math.floor(buyPrice * 1.12);
    }

    private String resolveComparableKey(String cleanDisplay) {
        String baseName = stripReforgePrefix(cleanDisplay);
        String upperBase = baseName.toUpperCase(Locale.ROOT);
        String candidateKey = upperBase + "|NONE";
        if (database.getRecord(candidateKey).isPresent()) {
            return candidateKey;
        }
        return baseName;
    }

    private TrackedFlipEntry findMatchingActiveFlip(String cleanDisplay) {
        String targetBase = stripReforgePrefix(cleanDisplay).toLowerCase(Locale.ROOT);
        synchronized (activeFlips) {
            for (TrackedFlipEntry flip : activeFlips) {
                String flipBase = stripReforgePrefix(flip.itemName).toLowerCase(Locale.ROOT);
                if (flipBase.equals(targetBase) || flipBase.contains(targetBase) || targetBase.contains(flipBase)) {
                    return flip;
                }
            }
        }
        return null;
    }

    private TrackedFlipEntry removeMatchingActiveFlip(String cleanDisplay) {
        String targetBase = stripReforgePrefix(cleanDisplay).toLowerCase(Locale.ROOT);
        synchronized (activeFlips) {
            for (int i = 0; i < activeFlips.size(); i++) {
                TrackedFlipEntry flip = activeFlips.get(i);
                String flipBase = stripReforgePrefix(flip.itemName).toLowerCase(Locale.ROOT);
                if (flipBase.equals(targetBase) || flipBase.contains(targetBase) || targetBase.contains(flipBase)) {
                    return activeFlips.remove(i);
                }
            }
        }
        return null;
    }

    public Path exportToCsv() throws IOException {
        Path exportDir = ModStoragePaths.getCsvExportDir();
        Files.createDirectories(exportDir);

        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        Path csvPath = exportDir.resolve("hypixelflipper_flips_" + stamp + ".csv");

        DateTimeFormatter timeFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                .withZone(ZoneId.systemDefault());

        List<TrackedFlipEntry> snapshot;
        synchronized (flipHistory) {
            snapshot = new ArrayList<>(flipHistory);
        }

        try (BufferedWriter writer = Files.newBufferedWriter(csvPath, StandardCharsets.UTF_8)) {
            writer.write("Zeitpunkt,Item,Status,Kaufpreis,Zielpreis,Verkaufspreis,NettoProfit");
            writer.newLine();

            for (TrackedFlipEntry flip : snapshot) {
                String timeStr = timeFmt.format(Instant.ofEpochMilli(flip.buyTimestampMs));
                String escapedName = "\"" + flip.itemName.replace("\"", "\"\"") + "\"";
                double net = flip.sold
                        ? flip.netProfit
                        : flip.getEstimatedNetProfit(config.auctionTaxRate);

                writer.write(String.format(Locale.US,
                        "%s,%s,%s,%.2f,%.2f,%.2f,%.2f",
                        timeStr,
                        escapedName,
                        flip.sold ? "SOLD" : "ACTIVE",
                        flip.buyPrice,
                        flip.expectedSellPrice,
                        flip.actualSellPrice,
                        net));
                writer.newLine();
            }
        }

        return csvPath;
    }

    public void resetSession() {
        activeFlips.clear();
        flipHistory.clear();
        sessionProfit = 0.0;
        completedFlipCount = 0;
        winningFlipCount = 0;
        lastKnownFlip = null;
    }

    public double getSessionProfit() {
        return sessionProfit;
    }

    public int getCompletedFlipCount() {
        return completedFlipCount;
    }

    public int getActiveFlipCount() {
        return activeFlips.size();
    }

    public double getWinRatePercent() {
        if (completedFlipCount <= 0) {
            return 0.0;
        }
        return (winningFlipCount * 100.0) / completedFlipCount;
    }

    public Optional<ActiveFlip> getCurrentFlip() {
        TrackedFlipEntry target = null;
        if (!activeFlips.isEmpty()) {
            synchronized (activeFlips) {
                if (!activeFlips.isEmpty()) {
                    target = activeFlips.getLast();
                }
            }
        }
        if (target == null) {
            target = lastKnownFlip;
        }
        if (target == null) {
            return Optional.empty();
        }
        return Optional.of(target.toActiveFlipModel());
    }

    public static void sendClientMessage(Component message) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || message == null) {
            return;
        }
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.sendSystemMessage(message);
            }
        });
    }

    public static String formatCoins(double coins) {
        double abs = Math.abs(coins);
        if (abs >= 1_000_000_000.0) {
            return String.format(Locale.US, "%.2fB", coins / 1_000_000_000.0);
        }
        if (abs >= 1_000_000.0) {
            return String.format(Locale.US, "%.2fM", coins / 1_000_000.0);
        }
        if (abs >= 1_000.0) {
            return String.format(Locale.US, "%.1fK", coins / 1_000.0);
        }
        return String.format(Locale.US, "%.0f", coins);
    }

    public static String formatSignedCoins(double coins) {
        String formatted = formatCoins(Math.abs(coins));
        if (coins > 0.0001) {
            return "+" + formatted;
        }
        if (coins < -0.0001) {
            return "-" + formatted;
        }
        return "0";
    }

    private static double parseCoinString(String rawCoins) {
        if (rawCoins == null || rawCoins.isEmpty()) {
            return 0.0;
        }
        try {
            return Double.parseDouble(rawCoins.replace(",", "").trim());
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private static String cleanItemDisplayName(String rawName) {
        return stripFormatting(rawName)
                .replaceAll("[✪➊➋➌➍➎✦⚚◆◇❖]", "")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static String stripReforgePrefix(String cleanName) {
        String[] words = cleanName.split("\\s+");
        if (words.length > 1 && REFORGE_PREFIXES.contains(words[0].toLowerCase(Locale.ROOT))) {
            return cleanName.substring(words[0].length()).trim();
        }
        return cleanName;
    }

    private static String stripFormatting(String s) {
        return s == null ? "" : s.replaceAll("§[0-9a-fk-orA-FK-OR]", "");
    }

    private static final class TrackedFlipEntry {
        final String id;
        final String itemName;
        final double buyPrice;
        final double expectedSellPrice;
        final long buyTimestampMs;
        boolean sold = false;
        double actualSellPrice = 0.0;
        double netProfit = 0.0;

        TrackedFlipEntry(String itemName, double buyPrice, double expectedSellPrice) {
            this.id = UUID.randomUUID().toString();
            this.itemName = itemName;
            this.buyPrice = buyPrice;
            this.expectedSellPrice = expectedSellPrice;
            this.buyTimestampMs = System.currentTimeMillis();
        }

        void markSold(double collectedCoins) {
            this.sold = true;
            this.actualSellPrice = collectedCoins;
            this.netProfit = collectedCoins - this.buyPrice;
        }

        double getEstimatedNetProfit(double taxRate) {
            return (expectedSellPrice * (1.0 - Math.max(0.0, taxRate))) - buyPrice;
        }

        ActiveFlip toActiveFlipModel() {
            ActiveFlip.Status initialStatus = ActiveFlip.Status.values()[0];
            ActiveFlip af = new ActiveFlip(
                    id,
                    itemName,
                    buyPrice,
                    expectedSellPrice,
                    sold ? ActiveFlip.Status.SOLD : initialStatus
            );
            if (sold) {
                af.actualSellPrice = actualSellPrice;
                af.netProfit = netProfit;
            }
            return af;
        }
    }
}
