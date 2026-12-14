package dev.flipper.hypixelflipper.db;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.flipper.hypixelflipper.util.ModStoragePaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public class ItemIntelligenceDatabase {
    private static final Logger LOGGER = LoggerFactory.getLogger("HypixelFlipper-AIDB");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Gson COMPACT_GSON = new Gson();

    public static final int CURRENT_SCHEMA_VERSION = 2;
    public static final String PASTE_PREFIX = "FLIPDB1:";

    private static final Path CONFIG_DIR = ModStoragePaths.getConfigDir();
    private static final Path DB_PATH = ModStoragePaths.getAiDatabaseFile();
    private static final Path PORTABLE_EXPORT_PATH = ModStoragePaths.getPortableExportFile();
    private static final Path DROP_IMPORT_PATH = ModStoragePaths.getDropImportFile();
    private static final Path BACKUP_PATH = ModStoragePaths.getAiDatabaseBackupFile();

    private static final int MAX_RECENT_SNAPSHOTS = 24;
    private static final int MAX_RECENT_RELISTS = 80;
    private static final int MAX_OWNERSHIP_ENTRIES = 12_000;
    private static final long OWNERSHIP_TTL_MS = 12L * 60L * 60_000L;

    private final Map<String, ItemRecord> records = new ConcurrentHashMap<>();
    private final Map<String, ItemOwnershipState> ownershipByUuid = new ConcurrentHashMap<>();
    private final Map<String, ItemOwnershipState> ownershipByBuyerFallback = new ConcurrentHashMap<>();
    private final Map<String, FlipperLeaderboardEntry> leaderboard = new ConcurrentHashMap<>();
    private final List<RelistEvent> recentRelists = new ArrayList<>();
    private final Set<String> processedEndedAuctionIds = ConcurrentHashMap.newKeySet();

    private final AiModelState modelState = new AiModelState();
    private final AtomicBoolean dirty = new AtomicBoolean(false);
    private final AtomicLong totalMarketObservations = new AtomicLong(0L);
    private final ScheduledExecutorService saverExecutor;

    public ItemIntelligenceDatabase() {
        loadFromDisk();
        autoImportDropFileOnStartup();
        this.saverExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "HypixelFlipper-AIDB-Saver");
            t.setDaemon(true);
            return t;
        });
        this.saverExecutor.scheduleAtFixedRate(this::flushIfDirty, 15, 15, TimeUnit.SECONDS);
    }

    public void recordScanCycleCompleted(long cycleDurationSeconds) {
        synchronized (modelState) {
            modelState.totalScanCycles++;
            modelState.cumulativeRuntimeSeconds += Math.max(1L, cycleDurationSeconds);
        }
        cleanupStaleOwnership();
        dirty.set(true);
    }

    public void ingestCoflnetTrainingData(
            String comparableKey,
            String baseItemId,
            String ultimateEnchant,
            String displayName,
            double lowestBin,
            double secondBin,
            double median7d,
            double average7d,
            double volatility,
            int totalSales7d,
            double salesPerDay,
            double medianSellTimeSec
    ) {
        if (comparableKey == null || comparableKey.isEmpty() || median7d <= 0) {
            return;
        }

        long now = System.currentTimeMillis();
        ItemRecord rec = getOrCreateRecord(comparableKey, baseItemId, ultimateEnchant, displayName, "EPIC", now);

        synchronized (rec) {
            if (displayName != null && !displayName.isEmpty()) {
                rec.displayName = displayName;
            }
            rec.lastSeenEpochMs = now;
            rec.coflnetTrained = true;
            rec.coflnet7dMedian = median7d;
            rec.coflnetDailySales = salesPerDay;

            int syntheticObs = Math.max(8, Math.min(40, totalSales7d / 5));
            rec.observationCount = Math.max(rec.observationCount + 4, syntheticObs);
            rec.observedSalesCount = Math.max(rec.observedSalesCount, Math.max(5, totalSales7d));

            if (rec.emaMarketMedian <= 0) {
                rec.emaMarketMedian = median7d;
                rec.emaLowestBin = lowestBin;
                rec.emaSecondBin = secondBin;
            } else {
                rec.emaMarketMedian = (rec.emaMarketMedian * 0.55) + (median7d * 0.45);
                rec.emaLowestBin = (rec.emaLowestBin * 0.60) + (lowestBin * 0.40);
                rec.emaSecondBin = (rec.emaSecondBin * 0.60) + (secondBin * 0.40);
            }

            if (rec.emaVerifiedSalePrice <= 0) {
                rec.emaVerifiedSalePrice = median7d;
            } else {
                rec.emaVerifiedSalePrice = (rec.emaVerifiedSalePrice * 0.50) + (median7d * 0.50);
            }

            double clampedVol = clamp(volatility, 0.02, 0.45);
            rec.emaVolatility = rec.emaVolatility <= 0
                    ? clampedVol
                    : (rec.emaVolatility * 0.50) + (clampedVol * 0.50);
            rec.emaPriceVariance = Math.pow(rec.emaMarketMedian * rec.emaVolatility, 2);

            if (salesPerDay > 0) {
                rec.emaActiveListings = Math.max(rec.emaActiveListings, Math.min(40.0, salesPerDay * 1.5));
                rec.emaUniqueSellers = Math.max(rec.emaUniqueSellers, Math.min(25.0, salesPerDay));
            }

            if (medianSellTimeSec > 0) {
                long sellMs = (long) (medianSellTimeSec * 1000.0);
                rec.avgFlipCycleMs = rec.avgFlipCycleMs <= 0
                        ? sellMs
                        : (long) ((rec.avgFlipCycleMs * 0.5) + (sellMs * 0.5));
            }

            if (rec.allTimeMinPrice <= 0) {
                rec.allTimeMinPrice = lowestBin;
            } else {
                rec.allTimeMinPrice = Math.min(rec.allTimeMinPrice, lowestBin);
            }
            rec.allTimeMaxPrice = Math.max(rec.allTimeMaxPrice, Math.max(median7d, average7d));

            double speedBonus = (medianSellTimeSec > 0 && medianSellTimeSec <= 3600.0) ? 0.08 : 0.03;
            double liquidityBonus = salesPerDay >= 10.0 ? 0.07 : (salesPerDay >= 3.0 ? 0.04 : 0.0);
            double stabilityPenalty = clampedVol > 0.25 ? -0.08 : 0.0;
            rec.aiWeight = clamp(rec.aiWeight + speedBonus + liquidityBonus + stabilityPenalty, 0.20, 2.00);

            if (rec.recentMedians == null) {
                rec.recentMedians = new ArrayList<>();
            }
            rec.recentMedians.add(median7d);
            while (rec.recentMedians.size() > MAX_RECENT_SNAPSHOTS) {
                rec.recentMedians.removeFirst();
            }
            rec.trend = computeTrend(rec.recentMedians);
        }

        synchronized (modelState) {
            modelState.coflnetTrainedItemsCount++;
            modelState.totalLearningEpisodes++;
        }

        totalMarketObservations.addAndGet(5L);
        dirty.set(true);
    }

    public void ingestMarketSnapshot(
            String comparableKey,
            String baseItemId,
            String ultimateEnchant,
            String displayName,
            String tier,
            double lowestBin,
            double secondLowestBin,
            double activeMedian,
            int activeListings,
            int uniqueSellers
    ) {
        if (comparableKey == null || comparableKey.isEmpty() || lowestBin <= 0 || activeMedian <= 0) {
            return;
        }

        long now = System.currentTimeMillis();
        ItemRecord rec = getOrCreateRecord(comparableKey, baseItemId, ultimateEnchant, displayName, tier, now);

        synchronized (rec) {
            if (displayName != null && !displayName.isEmpty()) {
                rec.displayName = displayName;
            }
            rec.lastSeenEpochMs = now;
            rec.observationCount++;

            if (rec.observationCount == 1) {
                rec.emaLowestBin = lowestBin;
                rec.emaSecondBin = secondLowestBin > 0 ? secondLowestBin : lowestBin;
                rec.emaMarketMedian = activeMedian;
                rec.emaPriceVariance = Math.pow(activeMedian * 0.06, 2);
                rec.emaActiveListings = activeListings;
                rec.emaUniqueSellers = uniqueSellers;
                rec.emaVolatility = Math.abs(activeMedian - lowestBin) / Math.max(1.0, activeMedian);
                rec.allTimeMinPrice = lowestBin;
                rec.allTimeMaxPrice = activeMedian;
            } else {
                double alpha = rec.observationCount < 15 ? 0.22 : (rec.observationCount < 80 ? 0.10 : 0.05);
                double diff = activeMedian - rec.emaMarketMedian;
                rec.emaMarketMedian = rec.emaMarketMedian + (alpha * diff);
                rec.emaPriceVariance = ((1.0 - alpha) * rec.emaPriceVariance) + (alpha * diff * diff);

                rec.emaLowestBin = (rec.emaLowestBin * (1.0 - alpha)) + (lowestBin * alpha);
                if (secondLowestBin > 0) {
                    rec.emaSecondBin = (rec.emaSecondBin * (1.0 - alpha)) + (secondLowestBin * alpha);
                }
                rec.emaActiveListings = (rec.emaActiveListings * 0.85) + (activeListings * 0.15);
                rec.emaUniqueSellers = (rec.emaUniqueSellers * 0.85) + (uniqueSellers * 0.15);

                double instantSpread = Math.abs(activeMedian - lowestBin) / Math.max(1.0, activeMedian);
                rec.emaVolatility = (rec.emaVolatility * 0.88) + (instantSpread * 0.12);

                rec.allTimeMinPrice = rec.allTimeMinPrice <= 0 ? lowestBin : Math.min(rec.allTimeMinPrice, lowestBin);
                rec.allTimeMaxPrice = Math.max(rec.allTimeMaxPrice, activeMedian);
            }

            if (rec.recentMedians == null) {
                rec.recentMedians = new ArrayList<>();
            }
            rec.recentMedians.add(activeMedian);
            while (rec.recentMedians.size() > MAX_RECENT_SNAPSHOTS) {
                rec.recentMedians.removeFirst();
            }
            rec.trend = computeTrend(rec.recentMedians);
        }

        totalMarketObservations.incrementAndGet();
        dirty.set(true);
    }

    public void processEndedAuctionSale(
            String auctionId,
            String sellerUuid,
            String buyerUuid,
            double salePrice,
            long saleTimestampMs,
            boolean isBin,
            String itemUuid,
            String comparableKey,
            String baseItemId,
            String ultimateEnchant,
            String displayName,
            String tier
    ) {
        if (auctionId == null || auctionId.isEmpty() || salePrice <= 0) {
            return;
        }
        if (!processedEndedAuctionIds.add(auctionId)) {
            return;
        }
        if (processedEndedAuctionIds.size() > 25_000) {
            processedEndedAuctionIds.clear();
        }

        synchronized (modelState) {
            modelState.totalEndedAuctionsProcessed++;
        }

        long now = saleTimestampMs > 0 ? saleTimestampMs : System.currentTimeMillis();
        ItemRecord rec = getOrCreateRecord(comparableKey, baseItemId, ultimateEnchant, displayName, tier, now);

        synchronized (rec) {
            rec.observedSalesCount++;
            if (rec.emaVerifiedSalePrice <= 0) {
                rec.emaVerifiedSalePrice = salePrice;
            } else {
                double alpha = rec.observedSalesCount < 10 ? 0.25 : 0.12;
                rec.emaVerifiedSalePrice = (rec.emaVerifiedSalePrice * (1.0 - alpha)) + (salePrice * alpha);
            }
            if (rec.emaMarketMedian <= 0) {
                rec.emaMarketMedian = salePrice;
            }
        }

        String cleanSeller = normalizeUuid(sellerUuid);
        String cleanBuyer = normalizeUuid(buyerUuid);
        String cleanItemUuid = itemUuid != null ? itemUuid.trim() : "";

        ItemOwnershipState previousState = !cleanItemUuid.isEmpty()
                ? ownershipByUuid.get(cleanItemUuid)
                : ownershipByBuyerFallback.get(cleanSeller + "|" + comparableKey);

        if (previousState != null
                && !cleanSeller.isEmpty()
                && cleanSeller.equals(previousState.ownerUuid)
                && !cleanSeller.equals(cleanBuyer)
                && previousState.buyPrice > 0) {

            double fee = estimateHypixelFee(salePrice);
            double realizedFlipProfit = (salePrice * (1.0 - fee)) - previousState.buyPrice;
            double roiPercent = (realizedFlipProfit / previousState.buyPrice) * 100.0;
            long cycleDurationMs = Math.max(0L, now - previousState.buyTimestampMs);

            FlipperLeaderboardEntry flipper = leaderboard.computeIfAbsent(cleanSeller, FlipperLeaderboardEntry::new);
            synchronized (flipper) {
                flipper.completedFlips++;
                flipper.verifiedRealizedProfit += realizedFlipProfit;
                flipper.lastActiveEpochMs = now;
                if (flipper.completedFlips == 1) {
                    flipper.avgRoiPercent = roiPercent;
                } else {
                    flipper.avgRoiPercent = (flipper.avgRoiPercent * 0.80) + (roiPercent * 0.20);
                }
                if (flipper.recentFlipSummaries == null) {
                    flipper.recentFlipSummaries = new ArrayList<>();
                }
                flipper.recentFlipSummaries.addFirst(String.format(Locale.US,
                        "%s: %.2fM -> %.2fM (%+.2fM)",
                        displayName,
                        previousState.buyPrice / 1_000_000.0,
                        salePrice / 1_000_000.0,
                        realizedFlipProfit / 1_000_000.0));
                while (flipper.recentFlipSummaries.size() > 6) {
                    flipper.recentFlipSummaries.removeLast();
                }
            }

            synchronized (rec) {
                if (realizedFlipProfit > 0) {
                    rec.verifiedMarketFlips++;
                    if (cycleDurationMs > 0) {
                        rec.avgFlipCycleMs = rec.avgFlipCycleMs <= 0
                                ? cycleDurationMs
                                : (long) ((rec.avgFlipCycleMs * 0.75) + (cycleDurationMs * 0.25));
                    }
                    rec.aiWeight = clamp(rec.aiWeight + 0.025, 0.15, 2.00);
                } else {
                    rec.aiWeight = clamp(rec.aiWeight - 0.04, 0.15, 2.00);
                }
            }

            synchronized (modelState) {
                if (realizedFlipProfit > 0) {
                    modelState.totalVerifiedMarketFlips++;
                }
                modelState.totalLearningEpisodes++;
            }
        }

        if (!cleanBuyer.isEmpty()) {
            FlipperLeaderboardEntry buyerEntry = leaderboard.computeIfAbsent(cleanBuyer, FlipperLeaderboardEntry::new);
            synchronized (buyerEntry) {
                buyerEntry.itemsBought++;
                buyerEntry.totalInvestedCoins += salePrice;
                buyerEntry.lastActiveEpochMs = now;
            }

            ItemOwnershipState newOwnership = new ItemOwnershipState();
            newOwnership.itemUuid = cleanItemUuid;
            newOwnership.comparableKey = comparableKey;
            newOwnership.displayName = displayName;
            newOwnership.ownerUuid = cleanBuyer;
            newOwnership.buyPrice = salePrice;
            newOwnership.buyTimestampMs = now;
            newOwnership.relisted = false;

            if (!cleanItemUuid.isEmpty()) {
                ownershipByUuid.put(cleanItemUuid, newOwnership);
            } else {
                ownershipByBuyerFallback.put(cleanBuyer + "|" + comparableKey, newOwnership);
            }
        }

        dirty.set(true);
    }

    public void observeActiveBinListing(
            String auctionUuid,
            String sellerUuid,
            String itemUuid,
            String comparableKey,
            String displayName,
            double listPrice,
            long listStartMs
    ) {
        String cleanSeller = normalizeUuid(sellerUuid);
        if (cleanSeller.isEmpty() || listPrice <= 0) {
            return;
        }
        String cleanItemUuid = itemUuid != null ? itemUuid.trim() : "";

        ItemOwnershipState state = !cleanItemUuid.isEmpty()
                ? ownershipByUuid.get(cleanItemUuid)
                : ownershipByBuyerFallback.get(cleanSeller + "|" + comparableKey);

        if (state == null || !cleanSeller.equals(state.ownerUuid)) {
            return;
        }
        if (state.relisted && auctionUuid.equals(state.relistAuctionUuid)) {
            return;
        }
        if (listStartMs > 0 && state.buyTimestampMs > 0 && listStartMs + 5_000L < state.buyTimestampMs) {
            return;
        }

        state.relisted = true;
        state.relistAuctionUuid = auctionUuid;
        state.relistPrice = listPrice;
        state.relistTimestampMs = listStartMs > 0 ? listStartMs : System.currentTimeMillis();

        double projectedFee = estimateHypixelFee(listPrice);
        double projectedNetProfit = (listPrice * (1.0 - projectedFee)) - state.buyPrice;

        FlipperLeaderboardEntry flipper = leaderboard.computeIfAbsent(cleanSeller, FlipperLeaderboardEntry::new);
        synchronized (flipper) {
            flipper.itemsRelisted++;
            flipper.totalRelistValueCoins += listPrice;
            if (projectedNetProfit > 0) {
                flipper.activeRelistPotentialProfit += projectedNetProfit;
            }
            flipper.lastActiveEpochMs = state.relistTimestampMs;
        }

        synchronized (recentRelists) {
            recentRelists.addFirst(new RelistEvent(
                    cleanSeller,
                    flipper.playerName != null ? flipper.playerName : shortUuid(cleanSeller),
                    cleanItemUuid,
                    displayName,
                    state.buyPrice,
                    listPrice,
                    projectedNetProfit,
                    state.relistTimestampMs
            ));
            while (recentRelists.size() > MAX_RECENT_RELISTS) {
                recentRelists.removeLast();
            }
        }

        synchronized (modelState) {
            modelState.totalUuidRelistsTracked++;
        }
        dirty.set(true);
    }

    public void updatePlayerNameForLeaderboard(String playerUuid, String playerName) {
        String clean = normalizeUuid(playerUuid);
        FlipperLeaderboardEntry entry = leaderboard.get(clean);
        if (entry != null && playerName != null && !playerName.isEmpty()) {
            entry.playerName = playerName;
            dirty.set(true);
        }
    }

    public void recordProposal(String comparableKey) {
        ItemRecord rec = records.get(comparableKey);
        if (rec != null) {
            synchronized (rec) {
                rec.timesProposed++;
            }
            dirty.set(true);
        }
    }

    public void recordUserPurchase(String itemName, String comparableKey, double buyPrice, double expectedSellPrice) {
        ItemRecord rec = findBestMatchingRecord(comparableKey, itemName);
        long now = System.currentTimeMillis();
        synchronized (rec) {
            rec.timesBought++;
            rec.totalInvestedCoins += buyPrice;
            rec.lastTradeEpochMs = now;
            if (rec.emaMarketMedian <= 0 && expectedSellPrice > 0) {
                rec.emaMarketMedian = expectedSellPrice;
            }
            rec.aiWeight = clamp(rec.aiWeight + 0.04, 0.15, 2.00);
        }
        dirty.set(true);
    }

    public void recordUserSale(
            String itemName,
            String comparableKey,
            double buyPrice,
            double expectedSellPrice,
            double actualSellPrice,
            double actualNetProfit,
            long holdDurationMs
    ) {
        ItemRecord rec = findBestMatchingRecord(comparableKey, itemName);
        long now = System.currentTimeMillis();

        double predictedNetProfit = expectedSellPrice > 0
                ? (expectedSellPrice * 0.985) - buyPrice
                : actualNetProfit;

        synchronized (rec) {
            rec.timesSold++;
            rec.totalRealizedProfitCoins += actualNetProfit;
            rec.lastTradeEpochMs = now;

            if (actualNetProfit > 0) {
                rec.wins++;
            } else {
                rec.losses++;
            }

            if (holdDurationMs > 0) {
                rec.avgHoldTimeMs = rec.avgHoldTimeMs <= 0
                        ? holdDurationMs
                        : (long) ((rec.avgHoldTimeMs * 0.75) + (holdDurationMs * 0.25));
            }

            if (expectedSellPrice > 0 && actualSellPrice > 0) {
                double sellRatio = clamp(actualSellPrice / expectedSellPrice, 0.55, 1.25);
                rec.realizationFactor = clamp((rec.realizationFactor * 0.75) + (sellRatio * 0.25), 0.60, 1.20);
            }

            if (actualNetProfit > 0) {
                boolean fastFlip = holdDurationMs > 0 && holdDurationMs <= 30L * 60_000L;
                double reward = fastFlip ? 0.16 : 0.10;
                rec.aiWeight = clamp(rec.aiWeight + reward, 0.15, 2.00);
            } else {
                rec.aiWeight = clamp(rec.aiWeight - 0.25, 0.15, 2.00);
            }
        }

        synchronized (modelState) {
            modelState.totalLearningEpisodes++;
            modelState.totalTradesEvaluated++;
            modelState.cumulativePredictionError += Math.abs(actualNetProfit - predictedNetProfit);

            if (predictedNetProfit > 0) {
                double ratio = clamp(actualNetProfit / predictedNetProfit, 0.20, 1.25);
                modelState.globalProfitCalibration = clamp(
                        (modelState.globalProfitCalibration * 0.88) + (ratio * 0.12),
                        0.60,
                        1.15
                );
            }

            double lr = 0.015;
            if (actualNetProfit > 0) {
                modelState.weightPersonalTrack += lr;
                modelState.weightVerifiedMarketFlips += lr * 0.5;
                if (rec.emaUniqueSellers >= 8) modelState.weightSellerDiversity += lr * 0.5;
            } else {
                modelState.weightStability += lr;
                modelState.weightSellerDiversity += lr;
                modelState.weightDiscount = Math.max(0.08, modelState.weightDiscount - lr);
            }
            normalizeModelWeights();
        }

        saveNow();
    }

    public int computeAiDealScore(
            ItemRecord rec,
            double buyPrice,
            double secondLowestPrice,
            double activeMedian,
            int activeListings,
            int uniqueSellers
    ) {
        return computeAiDealScore(rec, buyPrice, secondLowestPrice, activeMedian, activeListings, uniqueSellers, 0.0);
    }

    public int computeAiDealScore(
            ItemRecord rec,
            double buyPrice,
            double secondLowestPrice,
            double activeMedian,
            int activeListings,
            int uniqueSellers,
            double modifierAdvantageRatio
    ) {
        double maturity = getModelMaturityFactor();

        double discountRatio = clamp((activeMedian - buyPrice) / Math.max(1.0, activeMedian), 0.0, 0.55) / 0.42;
        double liquidityRatio = clamp((activeListings - 6.0) / 24.0, 0.0, 1.0);
        double sellerRatio = clamp((uniqueSellers - 4.0) / 16.0, 0.0, 1.0);

        double volatility = rec != null ? rec.emaVolatility : 0.18;
        double stabilityRatio = clamp(1.0 - (volatility * 2.4), 0.0, 1.0);

        double marketProvenRatio = 0.35;
        double personalRatio = 0.50;
        double observationConfidence = 0.30;

        if (rec != null) {
            observationConfidence = clamp(rec.observationCount / 60.0, 0.15, 1.0);
            double coflBonus = rec.coflnetTrained ? 0.25 : 0.0;
            marketProvenRatio = clamp((rec.verifiedMarketFlips / 12.0) + coflBonus, 0.0, 1.0);

            double weightFactor = clamp((rec.aiWeight - 0.15) / 1.85, 0.0, 1.0);
            int trades = rec.wins + rec.losses;
            double winRateFactor = trades > 0 ? (rec.wins / (double) trades) : 0.55;
            personalRatio = (weightFactor * 0.65) + (winRateFactor * 0.35);
        }

        double weightedSum;
        synchronized (modelState) {
            weightedSum = (discountRatio * modelState.weightDiscount)
                    + (liquidityRatio * modelState.weightLiquidity)
                    + (sellerRatio * modelState.weightSellerDiversity)
                    + (stabilityRatio * modelState.weightStability)
                    + (personalRatio * modelState.weightPersonalTrack)
                    + (marketProvenRatio * modelState.weightVerifiedMarketFlips);
        }

        double trendMultiplier = 1.0;
        if (rec != null && rec.trend != null) {
            trendMultiplier = switch (rec.trend) {
                case RISING -> 1.06;
                case STABLE -> 1.00;
                case FALLING -> 0.85;
                case CRASHING -> 0.65;
            };
        }

        double modifierScoreDelta = clamp(modifierAdvantageRatio, -1.0, 1.0) * 6.0;
        double maturityScale = 0.86 + (0.10 * maturity) + (0.08 * observationConfidence);
        int score = (int) Math.round((weightedSum * 105.0 * trendMultiplier * maturityScale) + modifierScoreDelta);
        return (int) clamp(score, 0, 100);
    }

    public double getModelMaturityFactor() {
        synchronized (modelState) {
            double scanScore = clamp(modelState.totalScanCycles / 800.0, 0.0, 1.0);
            double flipScore = clamp(modelState.totalVerifiedMarketFlips / 200.0, 0.0, 1.0);
            double coflScore = clamp(modelState.coflnetTrainedItemsCount / 80.0, 0.0, 1.0);
            double timeScore = clamp(modelState.cumulativeRuntimeSeconds / 10_800.0, 0.0, 1.0);
            double userScore = clamp(modelState.totalLearningEpisodes / 60.0, 0.0, 1.0);
            return clamp(
                    (scanScore * 0.25)
                            + (flipScore * 0.25)
                            + (coflScore * 0.25)
                            + (timeScore * 0.15)
                            + (userScore * 0.10),
                    0.0,
                    1.0
            );
        }
    }

    public synchronized PortableExportResult exportPortableBundle() throws IOException {
        Files.createDirectories(CONFIG_DIR);
        DatabaseSnapshot snapshot = createSnapshot();

        String prettyJson = GSON.toJson(snapshot);
        Files.writeString(PORTABLE_EXPORT_PATH, prettyJson, StandardCharsets.UTF_8);

        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        Path archiveDir = ModStoragePaths.getExportArchiveDir();
        Files.createDirectories(archiveDir);
        Path timestampedPath = archiveDir.resolve("hypixelflipper_db_" + stamp + ".json");
        Files.writeString(timestampedPath, prettyJson, StandardCharsets.UTF_8);

        String compactJson = COMPACT_GSON.toJson(snapshot);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
            gzip.write(compactJson.getBytes(StandardCharsets.UTF_8));
        }
        String pasteCode = PASTE_PREFIX + Base64.getEncoder().encodeToString(baos.toByteArray());

        return new PortableExportResult(
                PORTABLE_EXPORT_PATH,
                timestampedPath,
                pasteCode,
                records.size(),
                leaderboard.size()
        );
    }

    public synchronized PortableImportResult importPortableData(String rawInput) {
        try {
            String candidate = rawInput != null ? rawInput.trim() : "";

            if (candidate.isEmpty() && Files.exists(DROP_IMPORT_PATH)) {
                candidate = Files.readString(DROP_IMPORT_PATH, StandardCharsets.UTF_8).trim();
            }

            if (candidate.isEmpty()) {
                return new PortableImportResult(
                        false,
                        "Weder Zwischenablage noch config/hypixelflipper_db_import.json enthält Datenbank-Daten.",
                        0,
                        0
                );
            }

            String jsonPayload;
            if (candidate.startsWith(PASTE_PREFIX)) {
                String b64 = candidate.substring(PASTE_PREFIX.length()).replaceAll("\\s+", "");
                byte[] compressed = Base64.getDecoder().decode(b64);
                try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
                    jsonPayload = new String(gis.readAllBytes(), StandardCharsets.UTF_8);
                }
            } else if (candidate.startsWith("{")) {
                jsonPayload = candidate;
            } else {
                return new PortableImportResult(
                        false,
                        "Ungültiges Format. Kopiere entweder den FLIPDB1:-Code oder den JSON-Inhalt in die Zwischenablage.",
                        0,
                        0
                );
            }

            DatabaseSnapshot incoming = GSON.fromJson(jsonPayload, DatabaseSnapshot.class);
            if (incoming == null || (incoming.records == null && incoming.modelState == null && incoming.leaderboard == null)) {
                return new PortableImportResult(false, "Die eingefügten Daten enthalten keine gültigen KI-Einträge.", 0, 0);
            }

            if (Files.exists(DB_PATH)) {
                Files.copy(DB_PATH, BACKUP_PATH, StandardCopyOption.REPLACE_EXISTING);
            }

            MergeCounts counts = mergeSnapshotIntoCurrent(incoming);
            saveNow();

            return new PortableImportResult(
                    true,
                    String.format(Locale.US,
                            "Import erfolgreich (Schema v%d -> v%d): %d Items & %d Flipper übernommen!",
                            incoming.schemaVersion > 0 ? incoming.schemaVersion : 1,
                            CURRENT_SCHEMA_VERSION,
                            counts.itemsMerged,
                            counts.leaderboardMerged),
                    counts.itemsMerged,
                    counts.leaderboardMerged
            );
        } catch (Exception e) {
            LOGGER.warn("Fehler beim Importieren der KI-Datenbank: {}", e.getMessage());
            return new PortableImportResult(false, "Import-Fehler: " + e.getMessage(), 0, 0);
        }
    }

    private void autoImportDropFileOnStartup() {
        if (!Files.exists(DROP_IMPORT_PATH)) {
            return;
        }
        try {
            String content = Files.readString(DROP_IMPORT_PATH, StandardCharsets.UTF_8);
            PortableImportResult res = importPortableData(content);
            if (res.success()) {
                Path archived = CONFIG_DIR.resolve("hypixelflipper_db_import.imported.json");
                Files.move(DROP_IMPORT_PATH, archived, StandardCopyOption.REPLACE_EXISTING);
                LOGGER.info("Automatischer Startup-Import abgeschlossen: {}", res.message());
            }
        } catch (Exception e) {
            LOGGER.warn("Automatischer Startup-Import fehlgeschlagen: {}", e.getMessage());
        }
    }

    private MergeCounts mergeSnapshotIntoCurrent(DatabaseSnapshot incoming) {
        this.totalMarketObservations.set(Math.max(this.totalMarketObservations.get(), incoming.totalMarketObservations));

        if (incoming.modelState != null) {
            synchronized (modelState) {
                AiModelState in = incoming.modelState;
                if (in.totalLearningEpisodes >= modelState.totalLearningEpisodes) {
                    modelState.weightDiscount = in.weightDiscount > 0 ? in.weightDiscount : modelState.weightDiscount;
                    modelState.weightLiquidity = in.weightLiquidity > 0 ? in.weightLiquidity : modelState.weightLiquidity;
                    modelState.weightSellerDiversity = in.weightSellerDiversity > 0 ? in.weightSellerDiversity : modelState.weightSellerDiversity;
                    modelState.weightStability = in.weightStability > 0 ? in.weightStability : modelState.weightStability;
                    modelState.weightPersonalTrack = in.weightPersonalTrack > 0 ? in.weightPersonalTrack : modelState.weightPersonalTrack;
                    modelState.weightVerifiedMarketFlips = in.weightVerifiedMarketFlips > 0
                            ? in.weightVerifiedMarketFlips : modelState.weightVerifiedMarketFlips;
                    modelState.globalProfitCalibration = in.globalProfitCalibration > 0
                            ? in.globalProfitCalibration : modelState.globalProfitCalibration;
                }
                modelState.totalLearningEpisodes = Math.max(modelState.totalLearningEpisodes, in.totalLearningEpisodes);
                modelState.totalTradesEvaluated = Math.max(modelState.totalTradesEvaluated, in.totalTradesEvaluated);
                modelState.cumulativePredictionError = Math.max(modelState.cumulativePredictionError, in.cumulativePredictionError);
                modelState.totalScanCycles = Math.max(modelState.totalScanCycles, in.totalScanCycles);
                modelState.totalEndedAuctionsProcessed = Math.max(modelState.totalEndedAuctionsProcessed, in.totalEndedAuctionsProcessed);
                modelState.totalUuidRelistsTracked = Math.max(modelState.totalUuidRelistsTracked, in.totalUuidRelistsTracked);
                modelState.totalVerifiedMarketFlips = Math.max(modelState.totalVerifiedMarketFlips, in.totalVerifiedMarketFlips);
                modelState.coflnetTrainedItemsCount = Math.max(modelState.coflnetTrainedItemsCount, in.coflnetTrainedItemsCount);
                modelState.cumulativeRuntimeSeconds = Math.max(modelState.cumulativeRuntimeSeconds, in.cumulativeRuntimeSeconds);
                normalizeModelWeights();
            }
        }

        int itemsMerged = 0;
        if (incoming.records != null) {
            for (ItemRecord inRec : incoming.records) {
                if (inRec == null || inRec.recordId == null) continue;
                if (inRec.recentMedians == null) inRec.recentMedians = new ArrayList<>();
                if (inRec.trend == null) inRec.trend = PriceTrend.STABLE;
                if (inRec.aiWeight <= 0) inRec.aiWeight = 1.0;
                if (inRec.realizationFactor <= 0) inRec.realizationFactor = 0.98;

                ItemRecord existing = records.get(inRec.recordId);
                if (existing == null || inRec.observationCount >= existing.observationCount) {
                    records.put(inRec.recordId, inRec);
                } else {
                    synchronized (existing) {
                        existing.aiWeight = clamp((existing.aiWeight + inRec.aiWeight) / 2.0, 0.15, 2.00);
                        existing.verifiedMarketFlips = Math.max(existing.verifiedMarketFlips, inRec.verifiedMarketFlips);
                        existing.observedSalesCount = Math.max(existing.observedSalesCount, inRec.observedSalesCount);
                        if (inRec.coflnetTrained) {
                            existing.coflnetTrained = true;
                            existing.coflnet7dMedian = inRec.coflnet7dMedian;
                            existing.coflnetDailySales = inRec.coflnetDailySales;
                        }
                    }
                }
                itemsMerged++;
            }
        }

        int lbMerged = 0;
        if (incoming.leaderboard != null) {
            for (FlipperLeaderboardEntry inLb : incoming.leaderboard) {
                if (inLb == null || inLb.playerUuid == null) continue;
                if (inLb.recentFlipSummaries == null) inLb.recentFlipSummaries = new ArrayList<>();
                FlipperLeaderboardEntry existing = leaderboard.get(inLb.playerUuid);
                if (existing == null || inLb.completedFlips >= existing.completedFlips) {
                    leaderboard.put(inLb.playerUuid, inLb);
                }
                lbMerged++;
            }
        }

        if (incoming.recentRelists != null && !incoming.recentRelists.isEmpty()) {
            synchronized (recentRelists) {
                if (recentRelists.isEmpty()) {
                    recentRelists.addAll(incoming.recentRelists);
                }
            }
        }

        return new MergeCounts(itemsMerged, lbMerged);
    }

    public void adjustItemWeightManually(String recordId, double delta) {
        ItemRecord rec = records.get(recordId);
        if (rec != null) {
            synchronized (rec) {
                rec.aiWeight = clamp(rec.aiWeight + delta, 0.15, 2.00);
            }
            synchronized (modelState) {
                modelState.totalLearningEpisodes++;
            }
            dirty.set(true);
        }
    }

    public void toggleBlacklist(String recordId) {
        ItemRecord rec = records.get(recordId);
        if (rec != null) {
            synchronized (rec) {
                rec.blacklisted = !rec.blacklisted;
            }
            dirty.set(true);
        }
    }

    public boolean isBlacklisted(String comparableKey) {
        ItemRecord rec = records.get(comparableKey);
        return rec != null && rec.blacklisted;
    }

    public Optional<ItemRecord> getRecord(String comparableKey) {
        return Optional.ofNullable(records.get(comparableKey));
    }

    public List<ItemRecord> getAllRecordsSnapshot() {
        return new ArrayList<>(records.values());
    }

    public List<FlipperLeaderboardEntry> getLeaderboardSnapshot() {
        List<FlipperLeaderboardEntry> list = new ArrayList<>();
        for (FlipperLeaderboardEntry entry : leaderboard.values()) {
            if (entry.itemsRelisted > 0 || entry.completedFlips > 0) {
                list.add(entry);
            }
        }
        list.sort(Comparator
                .comparingDouble((FlipperLeaderboardEntry e) -> e.verifiedRealizedProfit).reversed()
                .thenComparing(Comparator.comparingDouble((FlipperLeaderboardEntry e) -> e.activeRelistPotentialProfit).reversed()));
        return list;
    }

    public List<RelistEvent> getRecentRelistsSnapshot() {
        synchronized (recentRelists) {
            return new ArrayList<>(recentRelists);
        }
    }

    public int getTotalTrackedItems() {
        return records.size();
    }

    public int getTrackedUuidCount() {
        return ownershipByUuid.size();
    }

    public long getTotalMarketObservations() {
        return totalMarketObservations.get();
    }

    public AiModelState getModelStateSnapshot() {
        synchronized (modelState) {
            AiModelState copy = new AiModelState();
            copy.weightDiscount = modelState.weightDiscount;
            copy.weightLiquidity = modelState.weightLiquidity;
            copy.weightSellerDiversity = modelState.weightSellerDiversity;
            copy.weightStability = modelState.weightStability;
            copy.weightPersonalTrack = modelState.weightPersonalTrack;
            copy.weightVerifiedMarketFlips = modelState.weightVerifiedMarketFlips;
            copy.globalProfitCalibration = modelState.globalProfitCalibration;
            copy.totalLearningEpisodes = modelState.totalLearningEpisodes;
            copy.totalTradesEvaluated = modelState.totalTradesEvaluated;
            copy.cumulativePredictionError = modelState.cumulativePredictionError;
            copy.totalScanCycles = modelState.totalScanCycles;
            copy.totalEndedAuctionsProcessed = modelState.totalEndedAuctionsProcessed;
            copy.totalUuidRelistsTracked = modelState.totalUuidRelistsTracked;
            copy.totalVerifiedMarketFlips = modelState.totalVerifiedMarketFlips;
            copy.coflnetTrainedItemsCount = modelState.coflnetTrainedItemsCount;
            copy.cumulativeRuntimeSeconds = modelState.cumulativeRuntimeSeconds;
            return copy;
        }
    }

    public void flushIfDirty() {
        if (dirty.compareAndSet(true, false)) {
            saveNow();
        }
    }

    private DatabaseSnapshot createSnapshot() {
        DatabaseSnapshot snapshot = new DatabaseSnapshot();
        snapshot.schemaVersion = CURRENT_SCHEMA_VERSION;
        snapshot.exportedAtEpochMs = System.currentTimeMillis();
        snapshot.totalMarketObservations = totalMarketObservations.get();
        snapshot.modelState = getModelStateSnapshot();
        snapshot.records = new ArrayList<>(records.values());
        snapshot.leaderboard = new ArrayList<>(leaderboard.values());
        synchronized (recentRelists) {
            snapshot.recentRelists = new ArrayList<>(recentRelists);
        }
        return snapshot;
    }

    public synchronized void saveNow() {
        try {
            Files.createDirectories(DB_PATH.getParent());
            if (Files.exists(DB_PATH) && Files.size(DB_PATH) > 10L) {
                Files.copy(DB_PATH, BACKUP_PATH, StandardCopyOption.REPLACE_EXISTING);
            }

            DatabaseSnapshot snapshot = createSnapshot();
            Path tempFile = DB_PATH.resolveSibling(DB_PATH.getFileName() + ".tmp");
            try (Writer writer = Files.newBufferedWriter(tempFile, StandardCharsets.UTF_8)) {
                GSON.toJson(snapshot, writer);
            }
            Files.move(tempFile, DB_PATH, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            LOGGER.warn("Konnte KI-Datenbank nicht unter {} speichern: {}", DB_PATH, e.getMessage());
        }
    }

    private void loadFromDisk() {
        Path sourceToLoad = Files.exists(DB_PATH) ? DB_PATH : (Files.exists(BACKUP_PATH) ? BACKUP_PATH : null);
        if (sourceToLoad == null) {
            return;
        }
        try (Reader reader = Files.newBufferedReader(sourceToLoad, StandardCharsets.UTF_8)) {
            DatabaseSnapshot snapshot = GSON.fromJson(reader, DatabaseSnapshot.class);
            if (snapshot != null) {
                mergeSnapshotIntoCurrent(snapshot);
            }
            LOGGER.info("KI-Datenbank aus {} geladen: {} Vergleichs-Items, {} Flipper im Leaderboard.",
                    sourceToLoad, records.size(), leaderboard.size());
        } catch (Exception e) {
            LOGGER.warn("Haupt-Datenbank konnte nicht gelesen werden ({}), versuche Backup...", e.getMessage());
            if (!sourceToLoad.equals(BACKUP_PATH) && Files.exists(BACKUP_PATH)) {
                try (Reader backupReader = Files.newBufferedReader(BACKUP_PATH, StandardCharsets.UTF_8)) {
                    DatabaseSnapshot backupSnapshot = GSON.fromJson(backupReader, DatabaseSnapshot.class);
                    if (backupSnapshot != null) {
                        mergeSnapshotIntoCurrent(backupSnapshot);
                        saveNow();
                        LOGGER.info("KI-Datenbank erfolgreich aus Backup wiederhergestellt!");
                    }
                } catch (Exception backupEx) {
                    LOGGER.warn("Backup-Wiederherstellung fehlgeschlagen: {}", backupEx.getMessage());
                }
            }
        }
    }

    private ItemRecord getOrCreateRecord(
            String comparableKey,
            String baseItemId,
            String ultimateEnchant,
            String displayName,
            String tier,
            long now
    ) {
        return records.computeIfAbsent(comparableKey, id -> {
            ItemRecord created = new ItemRecord();
            created.recordId = id;
            created.comparableKey = comparableKey;
            created.baseItemId = baseItemId;
            created.ultimateEnchant = ultimateEnchant != null ? ultimateEnchant : "NONE";
            created.displayName = displayName;
            created.tier = tier != null ? tier : "COMMON";
            created.category = inferCategory(comparableKey);
            created.firstSeenEpochMs = now;
            created.lastSeenEpochMs = now;
            return created;
        });
    }

    private ItemRecord findBestMatchingRecord(String comparableKey, String rawDisplayName) {
        ItemRecord direct = records.get(comparableKey);
        if (direct != null) {
            return direct;
        }
        String lower = comparableKey.toLowerCase(Locale.ROOT);
        for (ItemRecord candidate : records.values()) {
            if (candidate.displayName != null && candidate.displayName.toLowerCase(Locale.ROOT).contains(lower)) {
                return candidate;
            }
        }
        return getOrCreateRecord(comparableKey, comparableKey, "NONE", rawDisplayName, "UNKNOWN", System.currentTimeMillis());
    }

    private void cleanupStaleOwnership() {
        if (ownershipByUuid.size() <= MAX_OWNERSHIP_ENTRIES) {
            return;
        }
        long cutoff = System.currentTimeMillis() - OWNERSHIP_TTL_MS;
        ownershipByUuid.entrySet().removeIf(e -> e.getValue().buyTimestampMs < cutoff);
        ownershipByBuyerFallback.entrySet().removeIf(e -> e.getValue().buyTimestampMs < cutoff);
    }

    private void normalizeModelWeights() {
        double sum = modelState.weightDiscount
                + modelState.weightLiquidity
                + modelState.weightSellerDiversity
                + modelState.weightStability
                + modelState.weightPersonalTrack
                + modelState.weightVerifiedMarketFlips;
        if (sum <= 0) {
            modelState.weightDiscount = 0.25;
            modelState.weightLiquidity = 0.18;
            modelState.weightSellerDiversity = 0.18;
            modelState.weightStability = 0.14;
            modelState.weightPersonalTrack = 0.10;
            modelState.weightVerifiedMarketFlips = 0.15;
            return;
        }
        modelState.weightDiscount /= sum;
        modelState.weightLiquidity /= sum;
        modelState.weightSellerDiversity /= sum;
        modelState.weightStability /= sum;
        modelState.weightPersonalTrack /= sum;
        modelState.weightVerifiedMarketFlips /= sum;
    }

    private static PriceTrend computeTrend(List<Double> history) {
        if (history == null || history.size() < 4) {
            return PriceTrend.STABLE;
        }
        int half = history.size() / 2;
        double olderSum = 0.0;
        for (int i = 0; i < half; i++) {
            olderSum += history.get(i);
        }
        double recentSum = 0.0;
        for (int i = half; i < history.size(); i++) {
            recentSum += history.get(i);
        }
        double olderAvg = olderSum / half;
        double recentAvg = recentSum / (history.size() - half);
        if (olderAvg <= 0) return PriceTrend.STABLE;

        double change = (recentAvg - olderAvg) / olderAvg;
        if (change <= -0.14) return PriceTrend.CRASHING;
        if (change <= -0.04) return PriceTrend.FALLING;
        if (change >= 0.05) return PriceTrend.RISING;
        return PriceTrend.STABLE;
    }

    private static double estimateHypixelFee(double sellPrice) {
        double listing = sellPrice < 10_000_000.0 ? 0.01 : (sellPrice < 100_000_000.0 ? 0.02 : 0.025);
        double claim = sellPrice >= 1_000_000.0 ? 0.01 : 0.0;
        return listing + claim;
    }

    private static String normalizeUuid(String raw) {
        return raw == null ? "" : raw.replace("-", "").toLowerCase(Locale.ROOT).trim();
    }

    private static String shortUuid(String uuid) {
        return uuid.length() >= 8 ? uuid.substring(0, 8) : uuid;
    }

    private static String inferCategory(String key) {
        String k = key.toLowerCase(Locale.ROOT);
        if (k.contains("sword") || k.contains("bow") || k.contains("wand")
                || k.contains("scythe") || k.contains("claymore") || k.contains("hyperion")
                || k.contains("valkyrie") || k.contains("astraea") || k.contains("scylla")
                || k.contains("katana") || k.contains("reaper") || k.contains("dagger") || k.contains("staff")) {
            return "WAFFE";
        }
        if (k.contains("helmet") || k.contains("chestplate") || k.contains("leggings")
                || k.contains("boots") || k.contains("crown") || k.contains("mask")) {
            return "RÜSTUNG";
        }
        if (k.contains("talisman") || k.contains("ring") || k.contains("artifact")
                || k.contains("relic") || k.contains("skull")) {
            return "ACCESSORY";
        }
        if (k.contains("pickaxe") || k.contains("drill") || k.contains("axe")
                || k.contains("hoe") || k.contains("rod") || k.contains("gauntlet")) {
            return "WERKZEUG";
        }
        return "ITEM";
    }

    private static double clamp(double val, double min, double max) {
        return Math.max(min, Math.min(max, val));
    }

    public record PortableExportResult(
            Path primaryExportFile,
            Path timestampedBackupFile,
            String pasteCode,
            int itemCount,
            int leaderboardCount
    ) {}

    public record PortableImportResult(
            boolean success,
            String message,
            int itemsImported,
            int leaderboardImported
    ) {}

    private record MergeCounts(int itemsMerged, int leaderboardMerged) {}

    public enum PriceTrend {
        RISING("STEIGEND"),
        STABLE("STABIL"),
        FALLING("FALLEND"),
        CRASHING("CRASH");

        private final String label;

        PriceTrend(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public static class ItemRecord {
        public String recordId;
        public String comparableKey;
        public String baseItemId;
        public String ultimateEnchant = "NONE";
        public String displayName;
        public String tier = "COMMON";
        public String category = "ITEM";

        public long firstSeenEpochMs = 0L;
        public long lastSeenEpochMs = 0L;
        public long lastTradeEpochMs = 0L;
        public int observationCount = 0;

        public double emaLowestBin = 0.0;
        public double emaSecondBin = 0.0;
        public double emaMarketMedian = 0.0;
        public double emaVerifiedSalePrice = 0.0;
        public double emaPriceVariance = 0.0;
        public double emaActiveListings = 0.0;
        public double emaUniqueSellers = 0.0;
        public double emaVolatility = 0.0;
        public double allTimeMinPrice = 0.0;
        public double allTimeMaxPrice = 0.0;

        public boolean coflnetTrained = false;
        public double coflnet7dMedian = 0.0;
        public double coflnetDailySales = 0.0;

        public int observedSalesCount = 0;
        public int verifiedMarketFlips = 0;
        public long avgFlipCycleMs = 0L;

        public PriceTrend trend = PriceTrend.STABLE;
        public List<Double> recentMedians = new ArrayList<>();

        public int timesProposed = 0;
        public int timesBought = 0;
        public int timesSold = 0;
        public int wins = 0;
        public int losses = 0;
        public double totalInvestedCoins = 0.0;
        public double totalRealizedProfitCoins = 0.0;
        public long avgHoldTimeMs = 0L;

        public double aiWeight = 1.00;
        public double realizationFactor = 0.98;
        public boolean blacklisted = false;
    }

    public static class ItemOwnershipState {
        public String itemUuid;
        public String comparableKey;
        public String displayName;
        public String ownerUuid;
        public double buyPrice;
        public long buyTimestampMs;
        public boolean relisted;
        public String relistAuctionUuid;
        public double relistPrice;
        public long relistTimestampMs;
    }

    public static class FlipperLeaderboardEntry {
        public String playerUuid;
        public String playerName;
        public int itemsBought = 0;
        public int itemsRelisted = 0;
        public int completedFlips = 0;
        public double totalInvestedCoins = 0.0;
        public double totalRelistValueCoins = 0.0;
        public double activeRelistPotentialProfit = 0.0;
        public double verifiedRealizedProfit = 0.0;
        public double avgRoiPercent = 0.0;
        public long lastActiveEpochMs = 0L;
        public List<String> recentFlipSummaries = new ArrayList<>();

        public FlipperLeaderboardEntry() {}

        public FlipperLeaderboardEntry(String playerUuid) {
            this.playerUuid = playerUuid;
        }
    }

    public record RelistEvent(
            String flipperUuid,
            String flipperName,
            String itemUuid,
            String itemName,
            double buyPrice,
            double relistPrice,
            double projectedNetProfit,
            long timestampMs
    ) {}

    public static class AiModelState {
        public double weightDiscount = 0.25;
        public double weightLiquidity = 0.18;
        public double weightSellerDiversity = 0.18;
        public double weightStability = 0.14;
        public double weightPersonalTrack = 0.10;
        public double weightVerifiedMarketFlips = 0.15;
        public double globalProfitCalibration = 0.95;
        public int totalLearningEpisodes = 0;
        public int totalTradesEvaluated = 0;
        public double cumulativePredictionError = 0.0;
        public int totalScanCycles = 0;
        public long totalEndedAuctionsProcessed = 0L;
        public long totalUuidRelistsTracked = 0L;
        public int totalVerifiedMarketFlips = 0;
        public int coflnetTrainedItemsCount = 0;
        public long cumulativeRuntimeSeconds = 0L;
    }

    private static class DatabaseSnapshot {
        public int schemaVersion = CURRENT_SCHEMA_VERSION;
        public long exportedAtEpochMs = System.currentTimeMillis();
        public long totalMarketObservations;
        public AiModelState modelState;
        public List<ItemRecord> records;
        public List<FlipperLeaderboardEntry> leaderboard;
        public List<RelistEvent> recentRelists;
    }
}
