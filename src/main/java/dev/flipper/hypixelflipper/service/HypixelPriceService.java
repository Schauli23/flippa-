package dev.flipper.hypixelflipper.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.flipper.hypixelflipper.config.FlipperConfig;
import dev.flipper.hypixelflipper.model.PriceStats;
import dev.flipper.hypixelflipper.util.ModStoragePaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;

public class HypixelPriceService {
    private static final Logger LOGGER = LoggerFactory.getLogger("HypixelFlipper-PriceCache");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static final String SKYAH_PRICES_URL = "https://api.skyah.net/v1/prices.json";
    private static final String MOULBERRY_LBIN_URL = "https://moulberry.codes/lowestbin.json";
    private static final String MOULBERRY_3DAY_AVG_URL = "https://moulberry.codes/auction_averages/3day.json";
    private static final String MOULBERRY_3DAY_LBIN_URL = "https://moulberry.codes/auction_averages_lbin/3day.json";
    private static final String SKYCOFL_ANALYSIS_URL = "https://sky.coflnet.com/api/item/price/%s/analysis?days=7";
    private static final String SKYCOFL_BIN_URL = "https://sky.coflnet.com/api/item/price/%s/bin";
    private static final String HYPIXEL_ELECTION_URL = "https://api.hypixel.net/v2/resources/skyblock/election";
    private static final String HYPIXEL_AUCTIONS_ENDED_URL = "https://api.hypixel.net/v2/skyblock/auctions_ended";

    private static final Path EXTERNAL_CACHE_FILE = ModStoragePaths.getConfigDir().resolve("hypixelflipper_external_market_cache.json");

    @FunctionalInterface
    public interface EndedSaleListener {
        void onEndedAuctionLearned(String skyblockId, String displayName, double salePrice, long timestampMs);
    }

    private final FlipperConfig config;
    private final HttpClient httpClient;
    private final ExecutorService parallelFetchPool;
    private final ScheduledExecutorService backgroundScheduler;

    private final Map<String, ExternalItemCacheEntry> externalMarketCache = new ConcurrentHashMap<>();
    private final Map<String, Long> skyCoflLastQueriedMs = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> prioritySkyCoflQueue = new ConcurrentLinkedQueue<>();
    private final List<EndedSaleListener> endedSaleListeners = new CopyOnWriteArrayList<>();

    private final AtomicBoolean refreshRunning = new AtomicBoolean(false);
    private final AtomicBoolean endedSyncRunning = new AtomicBoolean(false);
    private final AtomicBoolean overnightAutoLearning = new AtomicBoolean(true);
    private final AtomicLong learnedEndedSalesCount = new AtomicLong(0L);

    private volatile long lastBulkRefreshEpochMs = 0L;
    private volatile long lastProcessedEndedAuctionMs = 0L;
    private volatile String currentMayorName = "";

    public HypixelPriceService(FlipperConfig config) {
        this.config = config;
        this.parallelFetchPool = Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "HypixelFlipper-ParallelDB");
            t.setDaemon(true);
            return t;
        });
        this.httpClient = HttpClient.newBuilder()
                .executor(this.parallelFetchPool)
                .connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.backgroundScheduler = Executors.newScheduledThreadPool(4, r -> {
            Thread t = new Thread(r, "HypixelFlipper-OvernightScheduler");
            t.setDaemon(true);
            return t;
        });

        loadDiskCacheAsync();

        // 1. Alle 5 Bulk-Datenbanken sofort & regelmäßig zeitgleich abrufen
        long bulkIntervalSec = Math.max(120L, config.cacheTtlSeconds * 3L);
        this.backgroundScheduler.scheduleAtFixedRate(
                this::refreshExternalDatabasesAsync,
                2L,
                bulkIntervalSec,
                TimeUnit.SECONDS
        );

        // 2. Hypixel abgeschlossene Live-Auktionen (auctions_ended) alle 60s parallel abrufen
        this.backgroundScheduler.scheduleAtFixedRate(
                this::pollHypixelEndedAuctionsAsync,
                5L,
                60L,
                TimeUnit.SECONDS
        );

        // 3. Über-Nacht-Crawler: Lädt kontinuierlich 4 SkyCoflnet-Items gleichzeitig (7d-Analyse + BIN)
        this.backgroundScheduler.scheduleAtFixedRate(
                this::runOvernightSkyCoflBatchAsync,
                12L,
                10L,
                TimeUnit.SECONDS
        );
    }

    public void registerEndedSaleListener(EndedSaleListener listener) {
        if (listener != null) {
            endedSaleListeners.add(listener);
        }
    }

    public void forceRefreshAsync() {
        refreshExternalDatabasesAsync();
        pollHypixelEndedAuctionsAsync();
    }

    public void refreshExternalDatabasesAsync() {
        if (!refreshRunning.compareAndSet(false, true)) {
            return;
        }

        // Alle 5 externen Datenbanken zeitgleich (parallel) anstoßen
        CompletableFuture<Void> skyAhFuture = fetchJsonAsync(SKYAH_PRICES_URL)
                .thenAcceptAsync(this::ingestSkyAhPricesPayload, parallelFetchPool);

        CompletableFuture<Void> moulberryLbinFuture = fetchJsonAsync(MOULBERRY_LBIN_URL)
                .thenAcceptAsync(this::ingestMoulberryLowestBinPayload, parallelFetchPool);

        CompletableFuture<Void> moulberry3DayFuture = fetchJsonAsync(MOULBERRY_3DAY_AVG_URL)
                .thenAcceptAsync(this::ingestMoulberry3DayAvgPayload, parallelFetchPool);

        CompletableFuture<Void> moulberry3DayLbinFuture = fetchJsonAsync(MOULBERRY_3DAY_LBIN_URL)
                .thenAcceptAsync(this::ingestMoulberry3DayLbinPayload, parallelFetchPool);

        CompletableFuture<Void> mayorFuture = fetchJsonAsync(HYPIXEL_ELECTION_URL)
                .thenAcceptAsync(this::ingestElectionMayorPayload, parallelFetchPool);

        CompletableFuture.allOf(skyAhFuture, moulberryLbinFuture, moulberry3DayFuture, moulberry3DayLbinFuture, mayorFuture)
                .whenComplete((v, ex) -> {
                    lastBulkRefreshEpochMs = System.currentTimeMillis();
                    refreshRunning.set(false);
                    saveDiskCacheAsync();
                    if (ex != null) {
                        LOGGER.debug("Teilfehler beim parallelen Datenbank-Abruf: {}", ex.getMessage());
                    } else {
                        LOGGER.info("Alle externen Marktdatenbanken parallel aktualisiert ({} Items | Mayor: {}).",
                                externalMarketCache.size(),
                                currentMayorName.isEmpty() ? "Unbekannt" : currentMayorName);
                    }
                });
    }

    /**
     * Ruft die offiziellen abgeschlossenen Hypixel-Auktionen (auctions_ended) ab,
     * dekodiert die NBT-Item-IDs und trainiert die KI kontinuierlich mit echten Verkäufen.
     */
    public void pollHypixelEndedAuctionsAsync() {
        if (!overnightAutoLearning.get()) {
            return;
        }
        if (!endedSyncRunning.compareAndSet(false, true)) {
            return;
        }

        fetchJsonAsync(HYPIXEL_AUCTIONS_ENDED_URL)
                .thenAcceptAsync(this::ingestHypixelEndedAuctionsPayload, parallelFetchPool)
                .whenComplete((v, ex) -> endedSyncRunning.set(false));
    }

    private void ingestHypixelEndedAuctionsPayload(JsonObject root) {
        if (root == null || !root.has("auctions") || !root.get("auctions").isJsonArray()) {
            return;
        }
        JsonArray auctions = root.getAsJsonArray("auctions");
        long maxTsSeen = lastProcessedEndedAuctionMs;
        int newlyLearned = 0;

        for (JsonElement el : auctions) {
            if (!el.isJsonObject()) continue;
            JsonObject auc = el.getAsJsonObject();

            boolean isBin = auc.has("bin") && auc.get("bin").getAsBoolean();
            if (!isBin) continue;

            double price = extractPositiveDouble(auc, "price");
            long ts = auc.has("timestamp") && auc.get("timestamp").isJsonPrimitive()
                    ? auc.get("timestamp").getAsLong()
                    : 0L;

            if (price <= 0 || ts <= lastProcessedEndedAuctionMs) {
                continue;
            }
            if (ts > maxTsSeen) {
                maxTsSeen = ts;
            }

            String itemBytes = auc.has("item_bytes") && auc.get("item_bytes").isJsonPrimitive()
                    ? auc.get("item_bytes").getAsString()
                    : "";
            DecodedItemMeta meta = decodeNbtItemMeta(itemBytes);
            if (meta.skyblockId.isEmpty()) {
                continue;
            }

            String normId = meta.skyblockId.toUpperCase(Locale.ROOT).trim();
            ExternalItemCacheEntry entry = externalMarketCache.computeIfAbsent(normId, ExternalItemCacheEntry::new);
            synchronized (entry) {
                if (entry.liveEndedSaleEma <= 0) {
                    entry.liveEndedSaleEma = price;
                } else {
                    // Glättung gegen Ausreißer, reagiert aber schnell auf echte Preisbewegungen
                    double ratio = price / entry.liveEndedSaleEma;
                    if (ratio >= 0.35 && ratio <= 2.85) {
                        entry.liveEndedSaleEma = (0.25 * price) + (0.75 * entry.liveEndedSaleEma);
                    }
                }
                entry.liveEndedSalesCount++;
                entry.liveEndedUpdatedMs = ts;
            }

            if (prioritySkyCoflQueue.size() < 400 && !prioritySkyCoflQueue.contains(normId)) {
                prioritySkyCoflQueue.offer(normId);
            }

            for (EndedSaleListener listener : endedSaleListeners) {
                try {
                    listener.onEndedAuctionLearned(normId, meta.displayName, price, ts);
                } catch (Exception ignored) {
                }
            }

            newlyLearned++;
            learnedEndedSalesCount.incrementAndGet();
        }

        if (maxTsSeen > lastProcessedEndedAuctionMs) {
            lastProcessedEndedAuctionMs = maxTsSeen;
        }
        if (newlyLearned > 0) {
            LOGGER.debug("Über-Nacht-KI: {} neue abgeschlossene Hypixel-BIN-Verkäufe gelernt (Gesamt: {}).",
                    newlyLearned, learnedEndedSalesCount.get());
        }
    }

    /**
     * Lädt über Nacht kontinuierlich 4 Items gleichzeitig von SkyCoflnet (Analysis + BIN parallel),
     * priorisiert nach Live-Aktivität, Handelsvolumen und Alter der Daten.
     */
    private void runOvernightSkyCoflBatchAsync() {
        if (!overnightAutoLearning.get() || externalMarketCache.isEmpty()) {
            return;
        }

        List<String> batch = selectNextSkyCoflBatch(4);
        if (batch.isEmpty()) {
            return;
        }

        List<CompletableFuture<Void>> futures = new ArrayList<>(batch.size());
        for (String id : batch) {
            futures.add(fetchSkyCoflItemConcurrent(id));
        }

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
    }

    private List<String> selectNextSkyCoflBatch(int batchSize) {
        List<String> selected = new ArrayList<>(batchSize);
        long now = System.currentTimeMillis();
        long minCooldownMs = 20L * 60_000L;

        // 1. Zuerst frisch gehandelte Items aus auctions_ended priorisieren
        while (selected.size() < batchSize && !prioritySkyCoflQueue.isEmpty()) {
            String candidate = prioritySkyCoflQueue.poll();
            if (candidate == null) break;
            Long lastQ = skyCoflLastQueriedMs.get(candidate);
            if (lastQ == null || (now - lastQ) >= minCooldownMs) {
                selected.add(candidate);
            }
        }

        if (selected.size() >= batchSize) {
            return selected;
        }

        // 2. Danach Items mit hohem Tagesvolumen, die noch keine oder alte 7d-Daten haben
        List<ExternalItemCacheEntry> candidates = new ArrayList<>(externalMarketCache.values());
        candidates.sort(Comparator
                .comparingLong((ExternalItemCacheEntry e) -> e.skyCoflUpdatedMs == 0L ? 0L : e.skyCoflUpdatedMs)
                .thenComparing(Comparator.comparingDouble((ExternalItemCacheEntry e) ->
                        Math.max(e.skyAhDailySales, e.moulberryDailySales)).reversed()));

        for (ExternalItemCacheEntry entry : candidates) {
            if (selected.size() >= batchSize) break;
            if (entry == null || entry.skyblockId == null || entry.skyblockId.isEmpty()) continue;
            if (selected.contains(entry.skyblockId)) continue;

            Long lastQ = skyCoflLastQueriedMs.get(entry.skyblockId);
            if (lastQ == null || (now - lastQ) >= minCooldownMs) {
                selected.add(entry.skyblockId);
            }
        }

        return selected;
    }

    public void prefetchSkyCoflItemAsync(String skyblockId) {
        if (skyblockId == null || skyblockId.isEmpty()) {
            return;
        }
        String normId = skyblockId.toUpperCase(Locale.ROOT).trim();
        long now = System.currentTimeMillis();
        Long last = skyCoflLastQueriedMs.get(normId);
        if (last != null && (now - last) < 15L * 60_000L) {
            return;
        }
        fetchSkyCoflItemConcurrent(normId);
    }

    private CompletableFuture<Void> fetchSkyCoflItemConcurrent(String normId) {
        skyCoflLastQueriedMs.put(normId, System.currentTimeMillis());

        String encoded = URLEncoder.encode(normId, StandardCharsets.UTF_8);
        CompletableFuture<JsonObject> analysisFut = fetchJsonAsync(String.format(Locale.ROOT, SKYCOFL_ANALYSIS_URL, encoded));
        CompletableFuture<JsonObject> binFut = fetchJsonAsync(String.format(Locale.ROOT, SKYCOFL_BIN_URL, encoded));

        return analysisFut.thenCombineAsync(binFut, (analysis, bin) -> {
            if (analysis == null && bin == null) {
                return null;
            }
            double median7d = extractPositiveDouble(analysis, "median", "medianPrice", "average", "mean");
            double salesPerDay = extractPositiveDouble(analysis, "salesPerDay", "dailyVolume");
            double totalSales = extractPositiveDouble(analysis, "totalSales", "salesCount", "volume");
            double coeffVar = extractPositiveDouble(analysis, "priceCoeffVariation", "coeffVariation");
            double lowestBin = extractPositiveDouble(bin, "lowest", "lowestBin", "min");

            if (median7d > 0 || lowestBin > 0) {
                ExternalItemCacheEntry entry = externalMarketCache.computeIfAbsent(normId, ExternalItemCacheEntry::new);
                synchronized (entry) {
                    if (median7d > 0) entry.skyCofl7dMedian = median7d;
                    if (lowestBin > 0) entry.skyCoflLowestBin = lowestBin;
                    if (salesPerDay > 0) entry.skyCoflDailySales = salesPerDay;
                    else if (totalSales > 0) entry.skyCoflDailySales = totalSales / 7.0;
                    if (coeffVar > 0) entry.skyCoflVolatility = coeffVar;
                    entry.skyCoflUpdatedMs = System.currentTimeMillis();
                }
            }
            return null;
        }, parallelFetchPool);
    }

    /**
     * Bewertet historische Werte konservativer als aktuellere Daten:
     * - Echtzeit-Verkäufe (auctions_ended EMA) und SkyAH haben höchste Gewichtung.
     * - Ältere 3d/7d-Daten erhalten Recency-Decay und Sicherheitsabschläge.
     */
    public Optional<ExternalMarketConsensus> getMarketConsensus(String skyblockId, String fallbackDisplayName) {
        ExternalItemCacheEntry entry = null;
        if (skyblockId != null && !skyblockId.isEmpty()) {
            entry = externalMarketCache.get(skyblockId.toUpperCase(Locale.ROOT).trim());
        }
        if (entry == null && fallbackDisplayName != null && !fallbackDisplayName.isEmpty()) {
            String normalizedKey = fallbackDisplayName.toUpperCase(Locale.ROOT)
                    .replaceAll("[^A-Z0-9]+", "_")
                    .replaceAll("^_+|_+$", "");
            entry = externalMarketCache.get(normalizedKey);
        }
        if (entry == null) {
            return Optional.empty();
        }

        long now = System.currentTimeMillis();
        synchronized (entry) {
            List<Double> conservativeValues = new ArrayList<>(4);
            List<Double> recencyWeights = new ArrayList<>(4);
            int sourcesCount = 0;
            double weightedFreshnessSum = 0.0;
            double totalWeightSum = 0.0;

            // 0. Echtzeit Hypixel auctions_ended EMA (höchste Aktualität -> nur 1.5% Abschlag)
            if (entry.liveEndedSaleEma > 0) {
                double ageHours = computeAgeHours(now, entry.liveEndedUpdatedMs);
                double freshness = computeRecencyDecay(ageHours);
                double conservativeVal = entry.liveEndedSaleEma * (1.0 - (0.015 + Math.min(0.03, ageHours * 0.001)));

                double w = 0.36 * freshness;
                conservativeValues.add(conservativeVal);
                recencyWeights.add(w);
                weightedFreshnessSum += freshness * w;
                totalWeightSum += w;
                sourcesCount++;
            }

            // 1. SkyAH (aktueller 24h/Clean-Schnitt -> 2.5% Sicherheitsabschlag)
            double skyAhRef = entry.skyAhCleanMedian > 0 ? entry.skyAhCleanMedian : entry.skyAhMedian;
            if (skyAhRef > 0) {
                double ageHours = computeAgeHours(now, entry.skyAhUpdatedMs);
                double freshness = computeRecencyDecay(ageHours);
                double conservativeHaircut = 0.025 + Math.min(0.035, ageHours * 0.0012);
                double conservativeVal = skyAhRef * (1.0 - conservativeHaircut);

                double w = 0.34 * freshness;
                conservativeValues.add(conservativeVal);
                recencyWeights.add(w);
                weightedFreshnessSum += freshness * w;
                totalWeightSum += w;
                sourcesCount++;
            }

            // 2. Moulberry NEU (3-Tage-Schnitt -> 4.5% Sicherheitsabschlag)
            double moulberryRef = entry.moulberry3DayCleanPrice > 0
                    ? entry.moulberry3DayCleanPrice
                    : (entry.moulberry3DayAvgPrice > 0 ? entry.moulberry3DayAvgPrice : entry.moulberry3DayLbin);
            if (moulberryRef > 0) {
                double ageHours = computeAgeHours(now, entry.moulberryUpdatedMs);
                double freshness = computeRecencyDecay(ageHours);
                double conservativeHaircut = 0.045 + Math.min(0.040, ageHours * 0.0015);
                double conservativeVal = moulberryRef * (1.0 - conservativeHaircut);

                double w = 0.18 * freshness;
                conservativeValues.add(conservativeVal);
                recencyWeights.add(w);
                weightedFreshnessSum += freshness * w;
                totalWeightSum += w;
                sourcesCount++;
            }

            // 3. SkyCofl (7-Tage-Historie -> 6.0% Sicherheitsabschlag)
            if (entry.skyCofl7dMedian > 0) {
                double ageHours = computeAgeHours(now, entry.skyCoflUpdatedMs);
                double freshness = computeRecencyDecay(ageHours);
                double conservativeHaircut = 0.060 + Math.min(0.045, ageHours * 0.0015);
                double conservativeVal = entry.skyCofl7dMedian * (1.0 - conservativeHaircut);

                double w = 0.12 * freshness;
                conservativeValues.add(conservativeVal);
                recencyWeights.add(w);
                weightedFreshnessSum += freshness * w;
                totalWeightSum += w;
                sourcesCount++;
            }

            if (conservativeValues.isEmpty() || totalWeightSum <= 0) {
                return Optional.empty();
            }

            double weightedSum = 0.0;
            double minRef = Double.MAX_VALUE;
            double maxRef = 0.0;
            for (int i = 0; i < conservativeValues.size(); i++) {
                double v = conservativeValues.get(i);
                double w = recencyWeights.get(i);
                weightedSum += v * w;
                minRef = Math.min(minRef, v);
                maxRef = Math.max(maxRef, v);
            }

            double conservativeConsensusBase = weightedSum / totalWeightSum;
            double avgRecencyConfidence = clamp(weightedFreshnessSum / totalWeightSum, 0.15, 1.0);
            double dailyVolume = Math.max(entry.skyAhDailySales,
                    Math.max(entry.moulberryDailySales, Math.max(entry.skyCoflDailySales, entry.liveEndedSalesCount)));

            double spreadRatio = conservativeConsensusBase > 0
                    ? (maxRef - minRef) / conservativeConsensusBase
                    : 0.5;
            double agreementScore = clamp((sourcesCount / 3.0) * (1.0 - Math.min(0.65, spreadRatio)), 0.15, 1.0);

            return Optional.of(new ExternalMarketConsensus(
                    entry.skyblockId,
                    conservativeConsensusBase,
                    entry.liveEndedSaleEma > 0 ? entry.liveEndedSaleEma : skyAhRef,
                    moulberryRef,
                    entry.skyCofl7dMedian,
                    dailyVolume,
                    entry.skyCoflVolatility > 0 ? entry.skyCoflVolatility : 0.14,
                    sourcesCount,
                    agreementScore,
                    avgRecencyConfidence
            ));
        }
    }

    public TrendAnalysis analyzeTrend(
            double liveCleanRefPrice,
            double recentVerifiedSalesEma,
            ExternalMarketConsensus extConsensus
    ) {
        if (liveCleanRefPrice <= 0) {
            return new TrendAnalysis(TrendRegime.SIDEWAYS_STABLE, 0.0, 0.0, 1.0, false, "Neutral");
        }

        double shortRef = recentVerifiedSalesEma > 0
                ? recentVerifiedSalesEma
                : (extConsensus != null && extConsensus.rawSkyAhPrice() > 0 ? extConsensus.rawSkyAhPrice() : liveCleanRefPrice);

        double midRef = (extConsensus != null && extConsensus.rawMoulberry3dPrice() > 0)
                ? extConsensus.rawMoulberry3dPrice()
                : shortRef;

        double longRef = (extConsensus != null && extConsensus.rawSkyCofl7dPrice() > 0)
                ? extConsensus.rawSkyCofl7dPrice()
                : midRef;

        double shortDeltaPct = (liveCleanRefPrice - shortRef) / Math.max(1.0, shortRef);
        double midDeltaPct = (liveCleanRefPrice - midRef) / Math.max(1.0, midRef);
        double longDeltaPct = (liveCleanRefPrice - longRef) / Math.max(1.0, longRef);

        double momentum = clamp(
                (0.52 * clamp(shortDeltaPct / 0.14, -1.0, 1.0))
                        + (0.30 * clamp(midDeltaPct / 0.20, -1.0, 1.0))
                        + (0.18 * clamp(longDeltaPct / 0.26, -1.0, 1.0)),
                -1.0,
                1.0
        );

        TrendRegime regime;
        double targetSellMultiplier;
        boolean hardReject = false;

        if (shortDeltaPct <= -0.22 || momentum <= -0.45) {
            regime = TrendRegime.CRASHING;
            targetSellMultiplier = 0.88;
            hardReject = true;
        } else if (momentum <= -0.14 || (shortDeltaPct <= -0.07 && midDeltaPct <= -0.06)) {
            regime = TrendRegime.DOWNTREND;
            targetSellMultiplier = clamp(1.0 + (momentum * 0.11), 0.92, 0.97);
        } else if (shortDeltaPct <= -0.04 && longDeltaPct >= 0.03) {
            regime = TrendRegime.DIP_IN_UPTREND;
            targetSellMultiplier = 0.99;
        } else if (momentum >= 0.34 && shortDeltaPct > 0.03) {
            regime = TrendRegime.STRONG_UPTREND;
            targetSellMultiplier = 1.015;
        } else if (momentum >= 0.12) {
            regime = TrendRegime.MODERATE_UPTREND;
            targetSellMultiplier = 1.005;
        } else {
            regime = TrendRegime.SIDEWAYS_STABLE;
            targetSellMultiplier = 1.0;
        }

        String label = String.format(Locale.US, "%s (%+.1f%% vs 3d)", regime.displayLabel(), midDeltaPct * 100.0);
        return new TrendAnalysis(regime, momentum, midDeltaPct, targetSellMultiplier, hardReject, label);
    }

    public Optional<PriceStats> getPriceStats(String itemName) {
        return getMarketConsensus(itemName, itemName)
                .map(c -> new PriceStats(
                        itemName,
                        c.consensusBasePrice(),
                        c.consensusBasePrice(),
                        (int) Math.max(1, Math.round(c.estimatedDailyVolume() * 3.0)),
                        "KI-Konsens (" + c.sourcesCount() + " Quellen)",
                        System.currentTimeMillis()
                ));
    }

    private void ingestElectionMayorPayload(JsonObject root) {
        if (root == null) return;
        if (root.has("mayor") && root.get("mayor").isJsonObject()) {
            JsonObject mayor = root.getAsJsonObject("mayor");
            if (mayor.has("name")) {
                this.currentMayorName = mayor.get("name").getAsString().trim();
            }
        }
    }

    private void ingestSkyAhPricesPayload(JsonObject root) {
        if (root == null) return;
        JsonObject itemsNode = root.has("items") && root.get("items").isJsonObject()
                ? root.getAsJsonObject("items")
                : (root.has("prices") && root.get("prices").isJsonObject() ? root.getAsJsonObject("prices") : root);

        long now = System.currentTimeMillis();
        for (Map.Entry<String, JsonElement> kv : itemsNode.entrySet()) {
            if (!kv.getValue().isJsonObject()) continue;
            String id = kv.getKey().toUpperCase(Locale.ROOT).trim();
            JsonObject obj = kv.getValue().getAsJsonObject();

            double p50 = extractNestedPrice(obj, "p50", "median");
            double cleanP50 = extractNestedPrice(obj, "clean_p50", "clean_median");
            double lowestBin = extractPositiveDouble(obj, "lowest_bin", "clean_lowest_bin");
            double sales = extractNestedSales(obj);

            if (p50 <= 0 && cleanP50 <= 0 && lowestBin <= 0) continue;

            ExternalItemCacheEntry entry = externalMarketCache.computeIfAbsent(id, ExternalItemCacheEntry::new);
            synchronized (entry) {
                if (p50 > 0) entry.skyAhMedian = p50;
                if (cleanP50 > 0) entry.skyAhCleanMedian = cleanP50;
                if (lowestBin > 0) entry.skyAhLowestBin = lowestBin;
                if (sales > 0) entry.skyAhDailySales = sales;
                entry.skyAhUpdatedMs = now;
            }
        }
    }

    private void ingestMoulberryLowestBinPayload(JsonObject root) {
        if (root == null) return;
        long now = System.currentTimeMillis();
        for (Map.Entry<String, JsonElement> kv : root.entrySet()) {
            if (!kv.getValue().isJsonPrimitive() || !kv.getValue().getAsJsonPrimitive().isNumber()) continue;
            double val = kv.getValue().getAsDouble();
            if (val <= 0) continue;

            String id = normalizeMoulberryKey(kv.getKey());
            ExternalItemCacheEntry entry = externalMarketCache.computeIfAbsent(id, ExternalItemCacheEntry::new);
            synchronized (entry) {
                entry.moulberryLowestBin = val;
                entry.moulberryUpdatedMs = now;
            }
        }
    }

    private void ingestMoulberry3DayLbinPayload(JsonObject root) {
        if (root == null) return;
        long now = System.currentTimeMillis();
        for (Map.Entry<String, JsonElement> kv : root.entrySet()) {
            if (!kv.getValue().isJsonPrimitive() || !kv.getValue().getAsJsonPrimitive().isNumber()) continue;
            double val = kv.getValue().getAsDouble();
            if (val <= 0) continue;

            String id = normalizeMoulberryKey(kv.getKey());
            ExternalItemCacheEntry entry = externalMarketCache.computeIfAbsent(id, ExternalItemCacheEntry::new);
            synchronized (entry) {
                entry.moulberry3DayLbin = val;
                entry.moulberryUpdatedMs = now;
            }
        }
    }

    private void ingestMoulberry3DayAvgPayload(JsonObject root) {
        if (root == null) return;
        long now = System.currentTimeMillis();
        for (Map.Entry<String, JsonElement> kv : root.entrySet()) {
            if (!kv.getValue().isJsonObject()) continue;
            JsonObject obj = kv.getValue().getAsJsonObject();

            double price = extractPositiveDouble(obj, "price");
            double cleanPrice = extractPositiveDouble(obj, "clean_price");
            double sales3d = extractPositiveDouble(obj, "clean_sales", "sales");

            if (price <= 0 && cleanPrice <= 0) continue;

            String id = normalizeMoulberryKey(kv.getKey());
            ExternalItemCacheEntry entry = externalMarketCache.computeIfAbsent(id, ExternalItemCacheEntry::new);
            synchronized (entry) {
                if (price > 0) entry.moulberry3DayAvgPrice = price;
                if (cleanPrice > 0) entry.moulberry3DayCleanPrice = cleanPrice;
                if (sales3d > 0) entry.moulberryDailySales = sales3d / 3.0;
                entry.moulberryUpdatedMs = now;
            }
        }
    }

    private CompletableFuture<JsonObject> fetchJsonAsync(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("User-Agent", "HypixelFlipperMod/1.0")
                    .header("Accept", "application/json")
                    .GET()
                    .build();

            return httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                    .thenApplyAsync(resp -> {
                        if (resp.statusCode() != 200 || resp.body() == null || resp.body().isEmpty()) {
                            return null;
                        }
                        JsonElement parsed = JsonParser.parseString(resp.body());
                        return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
                    }, parallelFetchPool)
                    .exceptionally(ex -> null);
        } catch (Exception e) {
            return CompletableFuture.completedFuture(null);
        }
    }

    public void saveDiskCacheAsync() {
        CompletableFuture.runAsync(() -> {
            try {
                Files.createDirectories(EXTERNAL_CACHE_FILE.getParent());
                DiskCacheWrapper wrapper = new DiskCacheWrapper();
                wrapper.savedAtEpochMs = System.currentTimeMillis();
                wrapper.currentMayorName = this.currentMayorName;
                wrapper.learnedEndedSalesCount = this.learnedEndedSalesCount.get();
                wrapper.entries = new ArrayList<>(externalMarketCache.values());

                Path temp = EXTERNAL_CACHE_FILE.resolveSibling(EXTERNAL_CACHE_FILE.getFileName() + ".tmp");
                try (Writer writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
                    GSON.toJson(wrapper, writer);
                }
                Files.move(temp, EXTERNAL_CACHE_FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                LOGGER.debug("Konnte externen Preis-Cache nicht speichern: {}", e.getMessage());
            }
        }, backgroundScheduler);
    }

    private void loadDiskCacheAsync() {
        CompletableFuture.runAsync(() -> {
            if (!Files.exists(EXTERNAL_CACHE_FILE)) {
                return;
            }
            try (Reader reader = Files.newBufferedReader(EXTERNAL_CACHE_FILE, StandardCharsets.UTF_8)) {
                DiskCacheWrapper wrapper = GSON.fromJson(reader, DiskCacheWrapper.class);
                if (wrapper != null) {
                    if (wrapper.currentMayorName != null) {
                        this.currentMayorName = wrapper.currentMayorName;
                    }
                    if (wrapper.learnedEndedSalesCount > 0) {
                        this.learnedEndedSalesCount.set(wrapper.learnedEndedSalesCount);
                    }
                    if (wrapper.entries != null) {
                        for (ExternalItemCacheEntry entry : wrapper.entries) {
                            if (entry != null && entry.skyblockId != null && !entry.skyblockId.isEmpty()) {
                                externalMarketCache.put(entry.skyblockId, entry);
                            }
                        }
                    }
                    LOGGER.info("Externer Preis-Cache geladen: {} Items (Mayor: {} | Gelernte Verkäufe: {}).",
                            externalMarketCache.size(),
                            currentMayorName.isEmpty() ? "n/a" : currentMayorName,
                            learnedEndedSalesCount.get());
                }
            } catch (Exception e) {
                LOGGER.debug("Konnte externen Preis-Cache nicht lesen: {}", e.getMessage());
            }
        }, backgroundScheduler);
    }

    /**
     * Leichtgewichtiger NBT-Parser für Hypixel Base64+GZIP item_bytes,
     * extrahiert ExtraAttributes.id und display.Name ohne externe Abhängigkeiten.
     */
    private static DecodedItemMeta decodeNbtItemMeta(String base64Gzip) {
        if (base64Gzip == null || base64Gzip.isEmpty()) {
            return DecodedItemMeta.EMPTY;
        }
        try {
            byte[] compressed = Base64.getDecoder().decode(base64Gzip);
            try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed));
                 DataInputStream in = new DataInputStream(gzip)) {
                int rootType = in.readUnsignedByte();
                if (rootType != 10) {
                    return DecodedItemMeta.EMPTY;
                }
                readNbtString(in); // root tag name
                NbtScanState state = new NbtScanState();
                skipOrScanCompound(in, "", state);
                String cleanDisplay = state.displayName.replaceAll("§[0-9a-fk-orA-FK-OR]", "").trim();
                return new DecodedItemMeta(state.skyblockId, cleanDisplay.isEmpty() ? state.skyblockId : cleanDisplay);
            }
        } catch (Exception e) {
            return DecodedItemMeta.EMPTY;
        }
    }

    private static void skipOrScanCompound(DataInputStream in, String parentTag, NbtScanState state) throws IOException {
        while (true) {
            int type = in.readUnsignedByte();
            if (type == 0) {
                return;
            }
            String name = readNbtString(in);
            skipOrScanPayload(in, type, name, parentTag, state);
        }
    }

    private static void skipOrScanPayload(
            DataInputStream in,
            int type,
            String tagName,
            String parentTag,
            NbtScanState state
    ) throws IOException {
        switch (type) {
            case 1 -> in.skipBytes(1);
            case 2 -> in.skipBytes(2);
            case 3 -> in.skipBytes(4);
            case 4 -> in.skipBytes(8);
            case 5 -> in.skipBytes(4);
            case 6 -> in.skipBytes(8);
            case 7 -> {
                int len = in.readInt();
                if (len > 0) in.skipBytes(len);
            }
            case 8 -> {
                String val = readNbtString(in);
                if ("ExtraAttributes".equals(parentTag) && "id".equals(tagName) && state.skyblockId.isEmpty()) {
                    state.skyblockId = val.trim();
                } else if ("display".equals(parentTag) && "Name".equals(tagName) && state.displayName.isEmpty()) {
                    state.displayName = val.trim();
                }
            }
            case 9 -> {
                int elemType = in.readUnsignedByte();
                int count = in.readInt();
                for (int i = 0; i < count; i++) {
                    skipOrScanPayload(in, elemType, "", tagName, state);
                }
            }
            case 10 -> skipOrScanCompound(in, tagName, state);
            case 11 -> {
                int len = in.readInt();
                if (len > 0) in.skipBytes(len * 4);
            }
            case 12 -> {
                int len = in.readInt();
                if (len > 0) in.skipBytes(len * 8);
            }
            default -> throw new IOException("Unbekannter NBT-Tag: " + type);
        }
    }

    private static String readNbtString(DataInputStream in) throws IOException {
        int len = in.readUnsignedShort();
        if (len == 0) return "";
        byte[] buf = new byte[len];
        in.readFully(buf);
        return new String(buf, StandardCharsets.UTF_8);
    }

    private static double computeAgeHours(long nowMs, long updatedMs) {
        if (updatedMs <= 0L || updatedMs > nowMs) {
            return 12.0;
        }
        return (nowMs - updatedMs) / 3_600_000.0;
    }

    private static double computeRecencyDecay(double ageHours) {
        return clamp(Math.exp(-0.08 * Math.min(48.0, Math.max(0.0, ageHours))), 0.15, 1.0);
    }

    private static String normalizeMoulberryKey(String rawKey) {
        String upper = rawKey.toUpperCase(Locale.ROOT).trim();
        int semi = upper.indexOf(';');
        return semi > 0 ? upper.substring(0, semi) : upper;
    }

    private static double extractNestedPrice(JsonObject obj, String... keys) {
        double direct = extractPositiveDouble(obj, keys);
        if (direct > 0) return direct;
        for (String window : new String[]{"24h", "3d", "7d", "30d", "day", "week"}) {
            if (obj.has(window) && obj.get(window).isJsonObject()) {
                double nested = extractPositiveDouble(obj.getAsJsonObject(window), keys);
                if (nested > 0) return nested;
            }
        }
        return 0.0;
    }

    private static double extractNestedSales(JsonObject obj) {
        if (obj.has("24h") && obj.get("24h").isJsonObject()) {
            double s24 = extractPositiveDouble(obj.getAsJsonObject("24h"), "sales", "count");
            if (s24 > 0) return s24;
        }
        if (obj.has("7d") && obj.get("7d").isJsonObject()) {
            double s7 = extractPositiveDouble(obj.getAsJsonObject("7d"), "sales", "count");
            if (s7 > 0) return s7 / 7.0;
        }
        double direct = extractPositiveDouble(obj, "sales", "daily_sales");
        return direct > 0 ? direct / 7.0 : 0.0;
    }

    private static double extractPositiveDouble(JsonObject obj, String... keys) {
        if (obj == null) return 0.0;
        for (String key : keys) {
            if (obj.has(key) && obj.get(key).isJsonPrimitive() && obj.get(key).getAsJsonPrimitive().isNumber()) {
                double val = obj.get(key).getAsDouble();
                if (val > 0 && !Double.isNaN(val) && !Double.isInfinite(val)) {
                    return val;
                }
            }
        }
        return 0.0;
    }

    private static double clamp(double val, double min, double max) {
        return Math.max(min, Math.min(max, val));
    }

    public String getCurrentMayorName() {
        return currentMayorName;
    }

    public boolean isDerpyMayorActive() {
        return "DERPY".equalsIgnoreCase(currentMayorName);
    }

    public int getCachedItemCount() {
        return externalMarketCache.size();
    }

    public long getLearnedEndedSalesCount() {
        return learnedEndedSalesCount.get();
    }

    public boolean isOvernightAutoLearningActive() {
        return overnightAutoLearning.get();
    }

    public void setOvernightAutoLearningActive(boolean active) {
        overnightAutoLearning.set(active);
    }

    public long getLastBulkRefreshEpochMs() {
        return lastBulkRefreshEpochMs;
    }

    private static final class NbtScanState {
        String skyblockId = "";
        String displayName = "";
    }

    private record DecodedItemMeta(String skyblockId, String displayName) {
        static final DecodedItemMeta EMPTY = new DecodedItemMeta("", "");
    }

    public enum TrendRegime {
        STRONG_UPTREND("Starker Aufwärtstrend"),
        MODERATE_UPTREND("Leichter Aufwärtstrend"),
        DIP_IN_UPTREND("Rücksetzer im Aufwärtstrend"),
        SIDEWAYS_STABLE("Stabil / Seitwärts"),
        DOWNTREND("Abwärtstrend"),
        CRASHING("Preis-Crash");

        private final String displayLabel;

        TrendRegime(String displayLabel) {
            this.displayLabel = displayLabel;
        }

        public String displayLabel() {
            return displayLabel;
        }
    }

    public record TrendAnalysis(
            TrendRegime regime,
            double momentumScore,
            double midTermChangePct,
            double targetSellMultiplier,
            boolean hardReject,
            String summaryLabel
    ) {}

    public record ExternalMarketConsensus(
            String skyblockId,
            double consensusBasePrice,
            double rawSkyAhPrice,
            double rawMoulberry3dPrice,
            double rawSkyCofl7dPrice,
            double estimatedDailyVolume,
            double volatility,
            int sourcesCount,
            double agreementScore,
            double recencyConfidence
    ) {}

    public static class ExternalItemCacheEntry {
        public String skyblockId;
        public double skyAhMedian = 0.0;
        public double skyAhCleanMedian = 0.0;
        public double skyAhLowestBin = 0.0;
        public double skyAhDailySales = 0.0;
        public long skyAhUpdatedMs = 0L;

        public double moulberryLowestBin = 0.0;
        public double moulberry3DayLbin = 0.0;
        public double moulberry3DayAvgPrice = 0.0;
        public double moulberry3DayCleanPrice = 0.0;
        public double moulberryDailySales = 0.0;
        public long moulberryUpdatedMs = 0L;

        public double skyCofl7dMedian = 0.0;
        public double skyCoflLowestBin = 0.0;
        public double skyCoflDailySales = 0.0;
        public double skyCoflVolatility = 0.0;
        public long skyCoflUpdatedMs = 0L;

        public double liveEndedSaleEma = 0.0;
        public long liveEndedSalesCount = 0L;
        public long liveEndedUpdatedMs = 0L;

        public ExternalItemCacheEntry() {}

        public ExternalItemCacheEntry(String skyblockId) {
            this.skyblockId = skyblockId;
        }
    }

    private static class DiskCacheWrapper {
        public long savedAtEpochMs;
        public String currentMayorName;
        public long learnedEndedSalesCount;
        public List<ExternalItemCacheEntry> entries;
    }
}
