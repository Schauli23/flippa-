package dev.flipper.hypixelflipper.db;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public class ItemIntelligenceDatabase {
    private static final Logger LOGGER = LoggerFactory.getLogger("HypixelFlipper-AIDB");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path DB_PATH = FabricLoader.getInstance()
            .getConfigDir()
            .resolve("hypixelflipper_ai_database.json");

    private static final int MAX_RECENT_SNAPSHOTS = 20;

    private final Map<String, ItemRecord> records = new ConcurrentHashMap<>();
    private final AiModelState modelState = new AiModelState();
    private final AtomicBoolean dirty = new AtomicBoolean(false);
    private final AtomicLong totalMarketObservations = new AtomicLong(0L);
    private final ScheduledExecutorService saverExecutor;

    public ItemIntelligenceDatabase() {
        loadFromDisk();
        this.saverExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "HypixelFlipper-AIDB-Saver");
            t.setDaemon(true);
            return t;
        });
        this.saverExecutor.scheduleAtFixedRate(this::flushIfDirty, 15, 15, TimeUnit.SECONDS);
    }

    public void ingestMarketSnapshot(
            String normalizedKey,
            String displayName,
            String tier,
            double lowestBin,
            double secondLowestBin,
            double activeMedian,
            int activeListings,
            int uniqueSellers
    ) {
        if (normalizedKey == null || normalizedKey.isEmpty() || lowestBin <= 0 || activeMedian <= 0) {
            return;
        }

        String recordId = buildRecordId(normalizedKey, tier);
        long now = System.currentTimeMillis();
        ItemRecord rec = records.computeIfAbsent(recordId, id -> {
            ItemRecord created = new ItemRecord();
            created.recordId = id;
            created.normalizedKey = normalizedKey;
            created.displayName = displayName;
            created.tier = tier;
            created.category = inferCategory(normalizedKey);
            created.firstSeenEpochMs = now;
            return created;
        });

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
                rec.emaActiveListings = activeListings;
                rec.emaUniqueSellers = uniqueSellers;
                rec.emaVolatility = Math.abs(activeMedian - lowestBin) / Math.max(1.0, activeMedian);
                rec.allTimeMinPrice = lowestBin;
                rec.allTimeMaxPrice = activeMedian;
            } else {
                // Langsameres Alpha bei vielen Beobachtungen verhindert plötzliche Manipulation
                double alpha = rec.observationCount < 10 ? 0.25 : 0.10;
                rec.emaLowestBin = (rec.emaLowestBin * (1.0 - alpha)) + (lowestBin * alpha);
                if (secondLowestBin > 0) {
                    rec.emaSecondBin = (rec.emaSecondBin * (1.0 - alpha)) + (secondLowestBin * alpha);
                }
                rec.emaMarketMedian = (rec.emaMarketMedian * (1.0 - alpha)) + (activeMedian * alpha);
                rec.emaActiveListings = (rec.emaActiveListings * 0.85) + (activeListings * 0.15);
                rec.emaUniqueSellers = (rec.emaUniqueSellers * 0.85) + (uniqueSellers * 0.15);

                double instantSpread = Math.abs(activeMedian - lowestBin) / Math.max(1.0, activeMedian);
                rec.emaVolatility = (rec.emaVolatility * 0.85) + (instantSpread * 0.15);

                rec.allTimeMinPrice = Math.min(rec.allTimeMinPrice, lowestBin);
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

    public void recordProposal(String normalizedKey, String tier) {
        ItemRecord rec = records.get(buildRecordId(normalizedKey, tier));
        if (rec != null) {
            synchronized (rec) {
                rec.timesProposed++;
            }
            dirty.set(true);
        }
    }

    public void recordUserPurchase(String itemName, String normalizedKey, double buyPrice, double expectedSellPrice) {
        ItemRecord rec = findBestMatchingRecord(normalizedKey, itemName);
        long now = System.currentTimeMillis();
        synchronized (rec) {
            rec.timesBought++;
            rec.totalInvestedCoins += buyPrice;
            rec.lastTradeEpochMs = now;
            if (rec.emaMarketMedian <= 0 && expectedSellPrice > 0) {
                rec.emaMarketMedian = expectedSellPrice;
            }
            // Leichtes positives Signal, da der Spieler dieses Item aktiv handelt
            rec.aiWeight = clamp(rec.aiWeight + 0.03, 0.15, 2.00);
        }
        dirty.set(true);
    }

    public void recordUserSale(
            String itemName,
            String normalizedKey,
            double buyPrice,
            double expectedSellPrice,
            double actualSellPrice,
            double actualNetProfit,
            long holdDurationMs
    ) {
        ItemRecord rec = findBestMatchingRecord(normalizedKey, itemName);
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
                if (rec.avgHoldTimeMs <= 0) {
                    rec.avgHoldTimeMs = holdDurationMs;
                } else {
                    rec.avgHoldTimeMs = (long) ((rec.avgHoldTimeMs * 0.75) + (holdDurationMs * 0.25));
                }
            }

            // Personalisierten Realisierungsfaktor lernen
            if (expectedSellPrice > 0 && actualSellPrice > 0) {
                double sellRatio = clamp(actualSellPrice / expectedSellPrice, 0.55, 1.25);
                rec.realizationFactor = clamp((rec.realizationFactor * 0.78) + (sellRatio * 0.22), 0.60, 1.20);
            }

            // Reinforcement-Reward auf Item-Ebene
            if (actualNetProfit > 0) {
                boolean fastFlip = holdDurationMs > 0 && holdDurationMs <= 30L * 60_000L;
                double reward = fastFlip ? 0.14 : 0.08;
                rec.aiWeight = clamp(rec.aiWeight + reward, 0.15, 2.00);
            } else {
                rec.aiWeight = clamp(rec.aiWeight - 0.22, 0.15, 2.00);
            }
        }

        // Globales KI-Modell aktualisieren (Kalibrierung & Merkmals-Gewichte)
        synchronized (modelState) {
            modelState.totalLearningEpisodes++;
            modelState.totalTradesEvaluated++;

            double error = actualNetProfit - predictedNetProfit;
            modelState.cumulativePredictionError += Math.abs(error);

            if (predictedNetProfit > 0) {
                double ratio = clamp(actualNetProfit / predictedNetProfit, 0.20, 1.25);
                modelState.globalProfitCalibration = clamp(
                        (modelState.globalProfitCalibration * 0.90) + (ratio * 0.10),
                        0.60,
                        1.15
                );
            }

            // Perceptron-artige Anpassung der Bewertungsgewichte
            double lr = 0.015;
            if (actualNetProfit > 0) {
                modelState.weightPersonalTrack += lr;
                if (rec.emaUniqueSellers >= 8) modelState.weightSellerDiversity += lr * 0.5;
                if (rec.emaVolatility <= 0.12) modelState.weightStability += lr * 0.5;
            } else {
                modelState.weightStability += lr;
                modelState.weightSellerDiversity += lr;
                modelState.weightDiscount = Math.max(0.10, modelState.weightDiscount - lr);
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
        double discountRatio = clamp((activeMedian - buyPrice) / Math.max(1.0, activeMedian), 0.0, 0.60) / 0.45;
        double liquidityRatio = clamp((activeListings - 5.0) / 25.0, 0.0, 1.0);
        double sellerRatio = clamp((uniqueSellers - 4.0) / 16.0, 0.0, 1.0);

        double volatility = rec != null ? rec.emaVolatility : 0.15;
        double stabilityRatio = clamp(1.0 - (volatility * 2.2), 0.0, 1.0);

        double personalRatio = 0.5;
        if (rec != null) {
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
                    + (personalRatio * modelState.weightPersonalTrack);
        }

        double trendMultiplier = 1.0;
        if (rec != null && rec.trend != null) {
            trendMultiplier = switch (rec.trend) {
                case RISING -> 1.06;
                case STABLE -> 1.00;
                case FALLING -> 0.88;
                case CRASHING -> 0.72;
            };
        }

        int score = (int) Math.round(weightedSum * 105.0 * trendMultiplier);
        return (int) clamp(score, 0, 100);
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

    public boolean isBlacklisted(String normalizedKey, String tier) {
        ItemRecord rec = records.get(buildRecordId(normalizedKey, tier));
        return rec != null && rec.blacklisted;
    }

    public Optional<ItemRecord> getRecord(String normalizedKey, String tier) {
        return Optional.ofNullable(records.get(buildRecordId(normalizedKey, tier)));
    }

    public List<ItemRecord> getAllRecordsSnapshot() {
        return new ArrayList<>(records.values());
    }

    public int getTotalTrackedItems() {
        return records.size();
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
            copy.globalProfitCalibration = modelState.globalProfitCalibration;
            copy.totalLearningEpisodes = modelState.totalLearningEpisodes;
            copy.totalTradesEvaluated = modelState.totalTradesEvaluated;
            copy.cumulativePredictionError = modelState.cumulativePredictionError;
            return copy;
        }
    }

    public void flushIfDirty() {
        if (dirty.compareAndSet(true, false)) {
            saveNow();
        }
    }

    public synchronized void saveNow() {
        try {
            Files.createDirectories(DB_PATH.getParent());
            DatabaseSnapshot snapshot = new DatabaseSnapshot();
            snapshot.totalMarketObservations = totalMarketObservations.get();
            snapshot.modelState = getModelStateSnapshot();
            snapshot.records = new ArrayList<>(records.values());

            try (Writer writer = Files.newBufferedWriter(DB_PATH)) {
                GSON.toJson(snapshot, writer);
            }
        } catch (IOException e) {
            LOGGER.warn("Konnte KI-Datenbank nicht speichern: {}", e.getMessage());
        }
    }

    private void loadFromDisk() {
        if (!Files.exists(DB_PATH)) {
            return;
        }
        try (Reader reader = Files.newBufferedReader(DB_PATH)) {
            DatabaseSnapshot snapshot = GSON.fromJson(reader, DatabaseSnapshot.class);
            if (snapshot != null) {
                this.totalMarketObservations.set(snapshot.totalMarketObservations);
                if (snapshot.modelState != null) {
                    synchronized (modelState) {
                        modelState.weightDiscount = snapshot.modelState.weightDiscount;
                        modelState.weightLiquidity = snapshot.modelState.weightLiquidity;
                        modelState.weightSellerDiversity = snapshot.modelState.weightSellerDiversity;
                        modelState.weightStability = snapshot.modelState.weightStability;
                        modelState.weightPersonalTrack = snapshot.modelState.weightPersonalTrack;
                        modelState.globalProfitCalibration = snapshot.modelState.globalProfitCalibration;
                        modelState.totalLearningEpisodes = snapshot.modelState.totalLearningEpisodes;
                        modelState.totalTradesEvaluated = snapshot.modelState.totalTradesEvaluated;
                        modelState.cumulativePredictionError = snapshot.modelState.cumulativePredictionError;
                        normalizeModelWeights();
                    }
                }
                if (snapshot.records != null) {
                    for (ItemRecord rec : snapshot.records) {
                        if (rec != null && rec.recordId != null) {
                            if (rec.recentMedians == null) {
                                rec.recentMedians = new ArrayList<>();
                            }
                            if (rec.trend == null) {
                                rec.trend = PriceTrend.STABLE;
                            }
                            records.put(rec.recordId, rec);
                        }
                    }
                }
            }
            LOGGER.info("KI-Datenbank geladen: {} Items, {} Marktbeobachtungen.",
                    records.size(), totalMarketObservations.get());
        } catch (Exception e) {
            LOGGER.warn("Konnte KI-Datenbank nicht laden: {}", e.getMessage());
        }
    }

    private ItemRecord findBestMatchingRecord(String normalizedKey, String rawDisplayName) {
        String cleanKey = normalizedKey.toLowerCase(Locale.ROOT).trim();
        ItemRecord best = null;
        for (ItemRecord candidate : records.values()) {
            if (candidate.normalizedKey != null && candidate.normalizedKey.equals(cleanKey)) {
                if (best == null || candidate.observationCount > best.observationCount) {
                    best = candidate;
                }
            }
        }
        if (best != null) {
            return best;
        }

        String fallbackId = buildRecordId(cleanKey, "UNKNOWN");
        long now = System.currentTimeMillis();
        return records.computeIfAbsent(fallbackId, id -> {
            ItemRecord created = new ItemRecord();
            created.recordId = id;
            created.normalizedKey = cleanKey;
            created.displayName = rawDisplayName;
            created.tier = "UNKNOWN";
            created.category = inferCategory(cleanKey);
            created.firstSeenEpochMs = now;
            created.lastSeenEpochMs = now;
            return created;
        });
    }

    private void normalizeModelWeights() {
        double sum = modelState.weightDiscount
                + modelState.weightLiquidity
                + modelState.weightSellerDiversity
                + modelState.weightStability
                + modelState.weightPersonalTrack;
        if (sum <= 0) {
            modelState.weightDiscount = 0.30;
            modelState.weightLiquidity = 0.20;
            modelState.weightSellerDiversity = 0.20;
            modelState.weightStability = 0.15;
            modelState.weightPersonalTrack = 0.15;
            return;
        }
        modelState.weightDiscount /= sum;
        modelState.weightLiquidity /= sum;
        modelState.weightSellerDiversity /= sum;
        modelState.weightStability /= sum;
        modelState.weightPersonalTrack /= sum;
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

    public static String buildRecordId(String normalizedKey, String tier) {
        return normalizedKey.toLowerCase(Locale.ROOT).trim() + "|" + tier.toUpperCase(Locale.ROOT).trim();
    }

    private static String inferCategory(String key) {
        if (key.contains("sword") || key.contains("bow") || key.contains("wand")
                || key.contains("scythe") || key.contains("claymore") || key.contains("hyperion")
                || key.contains("valkyrie") || key.contains("astraea") || key.contains("scylla")) {
            return "WAFFE";
        }
        if (key.contains("helmet") || key.contains("chestplate") || key.contains("leggings")
                || key.contains("boots") || key.contains("crown") || key.contains("mask")) {
            return "RÜSTUNG";
        }
        if (key.contains("talisman") || key.contains("ring") || key.contains("artifact")
                || key.contains("relic")) {
            return "ACCESSORY";
        }
        if (key.contains("pickaxe") || key.contains("drill") || key.contains("axe")
                || key.contains("hoe") || key.contains("rod")) {
            return "WERKZEUG";
        }
        return "ITEM";
    }

    private static double clamp(double val, double min, double max) {
        return Math.max(min, Math.min(max, val));
    }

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
        public String normalizedKey;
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
        public double emaActiveListings = 0.0;
        public double emaUniqueSellers = 0.0;
        public double emaVolatility = 0.0;
        public double allTimeMinPrice = 0.0;
        public double allTimeMaxPrice = 0.0;

        public PriceTrend trend = PriceTrend.STABLE;
        public List<Double> recentMedians = new ArrayList<>();

        // Persönliche Handels- & KI-Lernwerte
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

    public static class AiModelState {
        public double weightDiscount = 0.30;
        public double weightLiquidity = 0.20;
        public double weightSellerDiversity = 0.20;
        public double weightStability = 0.15;
        public double weightPersonalTrack = 0.15;
        public double globalProfitCalibration = 0.95;
        public int totalLearningEpisodes = 0;
        public int totalTradesEvaluated = 0;
        public double cumulativePredictionError = 0.0;
    }

    private static class DatabaseSnapshot {
        public long totalMarketObservations;
        public AiModelState modelState;
        public List<ItemRecord> records;
    }
}
