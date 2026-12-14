package dev.flipper.hypixelflipper.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.flipper.hypixelflipper.config.FlipperConfig;
import dev.flipper.hypixelflipper.model.PriceStats;
import dev.flipper.hypixelflipper.util.ModStoragePaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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

    private static final Path EXTERNAL_CACHE_FILE = ModStoragePaths.getConfigDir().resolve("hypixelflipper_external_market_cache.json");

    private final FlipperConfig config;
    private final HttpClient httpClient;
    private final ScheduledExecutorService backgroundScheduler;

    private final Map<String, ExternalItemCacheEntry> externalMarketCache = new ConcurrentHashMap<>();
    private final Map<String, Long> skyCoflLastQueriedMs = new ConcurrentHashMap<>();
    private final AtomicBoolean refreshRunning = new AtomicBoolean(false);

    private volatile long lastBulkRefreshEpochMs = 0L;
    private volatile String currentMayorName = "";

    public HypixelPriceService(FlipperConfig config) {
        this.config = config;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.backgroundScheduler = Executors.newScheduledThreadPool(4, r -> {
            Thread t = new Thread(r, "HypixelFlipper-MarketCache");
            t.setDaemon(true);
            return t;
        });

        loadDiskCacheAsync();

        long intervalSec = Math.max(120L, config.cacheTtlSeconds * 3L);
        this.backgroundScheduler.scheduleAtFixedRate(
                this::refreshExternalDatabasesAsync,
                4L,
                intervalSec,
                TimeUnit.SECONDS
        );
    }

    public void forceRefreshAsync() {
        refreshExternalDatabasesAsync();
    }

    public void refreshExternalDatabasesAsync() {
        if (!refreshRunning.compareAndSet(false, true)) {
            return;
        }

        CompletableFuture<Void> skyAhFuture = fetchJsonAsync(SKYAH_PRICES_URL)
                .thenAccept(this::ingestSkyAhPricesPayload);

        CompletableFuture<Void> moulberryLbinFuture = fetchJsonAsync(MOULBERRY_LBIN_URL)
                .thenAccept(this::ingestMoulberryLowestBinPayload);

        CompletableFuture<Void> moulberry3DayFuture = fetchJsonAsync(MOULBERRY_3DAY_AVG_URL)
                .thenAccept(this::ingestMoulberry3DayAvgPayload);

        CompletableFuture<Void> moulberry3DayLbinFuture = fetchJsonAsync(MOULBERRY_3DAY_LBIN_URL)
                .thenAccept(this::ingestMoulberry3DayLbinPayload);

        CompletableFuture<Void> mayorFuture = fetchJsonAsync(HYPIXEL_ELECTION_URL)
                .thenAccept(this::ingestElectionMayorPayload);

        CompletableFuture.allOf(skyAhFuture, moulberryLbinFuture, moulberry3DayFuture, moulberry3DayLbinFuture, mayorFuture)
                .whenComplete((v, ex) -> {
                    lastBulkRefreshEpochMs = System.currentTimeMillis();
                    refreshRunning.set(false);
                    saveDiskCacheAsync();
                    if (ex != null) {
                        LOGGER.debug("Teilfehler beim Hintergrund-Abruf externer Marktdaten: {}", ex.getMessage());
                    } else {
                        LOGGER.info("Externe Marktdaten aktualisiert ({} Items | Mayor: {}).",
                                externalMarketCache.size(),
                                currentMayorName.isEmpty() ? "Unbekannt" : currentMayorName);
                    }
                });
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
        skyCoflLastQueriedMs.put(normId, now);

        String encoded = URLEncoder.encode(normId, StandardCharsets.UTF_8);
        CompletableFuture<JsonObject> analysisFut = fetchJsonAsync(String.format(Locale.ROOT, SKYCOFL_ANALYSIS_URL, encoded));
        CompletableFuture<JsonObject> binFut = fetchJsonAsync(String.format(Locale.ROOT, SKYCOFL_BIN_URL, encoded));

        analysisFut.thenCombine(binFut, (analysis, bin) -> {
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
        });
    }

    /**
     * Bewertet historische Werte konservativer als aktuellere Daten:
     * - Jede ältere Quelle erhält zeitlichen Verfall (Recency Decay) + konservativen Sicherheitsabschlag.
     * - Kurzfristige Werte (SkyAH / Moulberry LBIN) werden stärker gewichtet als 3d/7d-Historie.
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

            // 1. SkyAH (aktuellerer 24h/Clean-Schnitt -> niedrigster historischer Abschlag: 2.5%)
            double skyAhRef = entry.skyAhCleanMedian > 0 ? entry.skyAhCleanMedian : entry.skyAhMedian;
            if (skyAhRef > 0) {
                double ageHours = computeAgeHours(now, entry.skyAhUpdatedMs);
                double freshness = computeRecencyDecay(ageHours);
                double conservativeHaircut = 0.025 + Math.min(0.035, ageHours * 0.0012);
                double conservativeVal = skyAhRef * (1.0 - conservativeHaircut);

                double w = 0.44 * freshness;
                conservativeValues.add(conservativeVal);
                recencyWeights.add(w);
                weightedFreshnessSum += freshness * w;
                totalWeightSum += w;
                sourcesCount++;
            }

            // 2. Moulberry NEU (3-Tage-Schnitt -> konservativerer Abschlag: 4.5% + Altersabschlag)
            double moulberryRef = entry.moulberry3DayCleanPrice > 0
                    ? entry.moulberry3DayCleanPrice
                    : (entry.moulberry3DayAvgPrice > 0 ? entry.moulberry3DayAvgPrice : entry.moulberry3DayLbin);
            if (moulberryRef > 0) {
                double ageHours = computeAgeHours(now, entry.moulberryUpdatedMs);
                double freshness = computeRecencyDecay(ageHours);
                double conservativeHaircut = 0.045 + Math.min(0.040, ageHours * 0.0015);
                double conservativeVal = moulberryRef * (1.0 - conservativeHaircut);

                double w = 0.30 * freshness;
                conservativeValues.add(conservativeVal);
                recencyWeights.add(w);
                weightedFreshnessSum += freshness * w;
                totalWeightSum += w;
                sourcesCount++;
            }

            // 3. SkyCofl (7-Tage-Historie -> konservativster Abschlag: 6.0% + Altersabschlag)
            if (entry.skyCofl7dMedian > 0) {
                double ageHours = computeAgeHours(now, entry.skyCoflUpdatedMs);
                double freshness = computeRecencyDecay(ageHours);
                double conservativeHaircut = 0.060 + Math.min(0.045, ageHours * 0.0015);
                double conservativeVal = entry.skyCofl7dMedian * (1.0 - conservativeHaircut);

                double w = 0.26 * freshness;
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
                    Math.max(entry.moulberryDailySales, entry.skyCoflDailySales));

            double spreadRatio = conservativeConsensusBase > 0
                    ? (maxRef - minRef) / conservativeConsensusBase
                    : 0.5;
            double agreementScore = clamp((sourcesCount / 3.0) * (1.0 - Math.min(0.65, spreadRatio)), 0.15, 1.0);

            return Optional.of(new ExternalMarketConsensus(
                    entry.skyblockId,
                    conservativeConsensusBase,
                    skyAhRef,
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

    /**
     * Multi-Horizont-Trendanalyse aus Live-Markt, kurzfristigen Verkäufen und 3d/7d-Historie.
     */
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

        // Kurzfristige Bewegung zählt doppelt so stark wie 7d-Historie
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
            // Konservativer Abschlag auf den Zielverkaufspreis im Abwärtstrend (-3% bis -7%)
            targetSellMultiplier = clamp(1.0 + (momentum * 0.11), 0.92, 0.97);
        } else if (shortDeltaPct <= -0.04 && longDeltaPct >= 0.03) {
            // Kurzfristiger Rücksetzer in einem insgesamt steigenden Markt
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
                        c.consensusBasePrice(),
                        c.consensusBasePrice(),
                        (int) Math.max(1, Math.round(c.estimatedDailyVolume() * 3.0)),
                        "KI-Konsens (" + c.sourcesCount() + " Quellen)"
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
                    .thenApply(resp -> {
                        if (resp.statusCode() != 200 || resp.body() == null || resp.body().isEmpty()) {
                            return null;
                        }
                        JsonElement parsed = JsonParser.parseString(resp.body());
                        return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
                    })
                    .exceptionally(ex -> null);
        } catch (Exception e) {
            return CompletableFuture.completedFuture(null);
        }
    }

    private void saveDiskCacheAsync() {
        CompletableFuture.runAsync(() -> {
            try {
                Files.createDirectories(EXTERNAL_CACHE_FILE.getParent());
                DiskCacheWrapper wrapper = new DiskCacheWrapper();
                wrapper.savedAtEpochMs = System.currentTimeMillis();
                wrapper.currentMayorName = this.currentMayorName;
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
                    if (wrapper.entries != null) {
                        for (ExternalItemCacheEntry entry : wrapper.entries) {
                            if (entry != null && entry.skyblockId != null && !entry.skyblockId.isEmpty()) {
                                externalMarketCache.put(entry.skyblockId, entry);
                            }
                        }
                    }
                    LOGGER.info("Externer Preis-Cache geladen: {} Items (Mayor: {}).",
                            externalMarketCache.size(),
                            currentMayorName.isEmpty() ? "n/a" : currentMayorName);
                }
            } catch (Exception e) {
                LOGGER.debug("Konnte externen Preis-Cache nicht lesen: {}", e.getMessage());
            }
        }, backgroundScheduler);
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

    public long getLastBulkRefreshEpochMs() {
        return lastBulkRefreshEpochMs;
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

        public ExternalItemCacheEntry() {}

        public ExternalItemCacheEntry(String skyblockId) {
            this.skyblockId = skyblockId;
        }
    }

    private static class DiskCacheWrapper {
        public long savedAtEpochMs;
        public String currentMayorName;
        public List<ExternalItemCacheEntry> entries;
    }
}
