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

    // Externe Marktdaten-Quellen
    private static final String SKYAH_PRICES_URL = "https://api.skyah.net/v1/prices.json";
    private static final String MOULBERRY_LBIN_URL = "https://moulberry.codes/lowestbin.json";
    private static final String MOULBERRY_3DAY_AVG_URL = "https://moulberry.codes/auction_averages/3day.json";
    private static final String MOULBERRY_3DAY_LBIN_URL = "https://moulberry.codes/auction_averages_lbin/3day.json";
    private static final String SKYCOFL_ANALYSIS_URL = "https://sky.coflnet.com/api/item/price/%s/analysis?days=7";
    private static final String SKYCOFL_BIN_URL = "https://sky.coflnet.com/api/item/price/%s/bin";

    private static final Path EXTERNAL_CACHE_FILE = ModStoragePaths.getConfigDir().resolve("hypixelflipper_external_market_cache.json");

    private final FlipperConfig config;
    private final HttpClient httpClient;
    private final ScheduledExecutorService backgroundScheduler;

    private final Map<String, ExternalItemCacheEntry> externalMarketCache = new ConcurrentHashMap<>();
    private final Map<String, Long> skyCoflLastQueriedMs = new ConcurrentHashMap<>();
    private final AtomicBoolean refreshRunning = new AtomicBoolean(false);
    private volatile long lastBulkRefreshEpochMs = 0L;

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
                5L,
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

        CompletableFuture.allOf(skyAhFuture, moulberryLbinFuture, moulberry3DayFuture, moulberry3DayLbinFuture)
                .whenComplete((v, ex) -> {
                    lastBulkRefreshEpochMs = System.currentTimeMillis();
                    refreshRunning.set(false);
                    saveDiskCacheAsync();
                    if (ex != null) {
                        LOGGER.debug("Teilfehler beim Hintergrund-Abruf externer Marktdaten: {}", ex.getMessage());
                    } else {
                        LOGGER.info("Externe Marktdaten aktualisiert & zwischengespeichert ({} Items von SkyAH/Moulberry/SkyCofl).",
                                externalMarketCache.size());
                    }
                });
    }

    /**
     * Ruft für ein stark nachgefragtes Item non-blocking SkyCofl-7d-Daten im Hintergrund ab,
     * falls diese älter als 15 Minuten sind.
     */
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
     * Liefert den kombinierten Marktwert-Konsens aus SkyAH, Moulberry und SkyCofl für eine SkyBlock-ID.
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

        synchronized (entry) {
            List<Double> values = new ArrayList<>(4);
            List<Double> weights = new ArrayList<>(4);
            int sourcesCount = 0;

            // 1. SkyAH (sehr präzise für saubere Basispreise via clean_p50 / p50)
            double skyAhRef = entry.skyAhCleanMedian > 0 ? entry.skyAhCleanMedian : entry.skyAhMedian;
            if (skyAhRef > 0) {
                values.add(skyAhRef);
                weights.add(0.40);
                sourcesCount++;
            }

            // 2. Moulberry NEU (3-Tage-Durchschnitt / Clean-Preis)
            double moulberryRef = entry.moulberry3DayCleanPrice > 0
                    ? entry.moulberry3DayCleanPrice
                    : (entry.moulberry3DayAvgPrice > 0 ? entry.moulberry3DayAvgPrice : entry.moulberry3DayLbin);
            if (moulberryRef > 0) {
                values.add(moulberryRef);
                weights.add(0.30);
                sourcesCount++;
            }

            // 3. SkyCofl (7-Tage-Median)
            if (entry.skyCofl7dMedian > 0) {
                values.add(entry.skyCofl7dMedian);
                weights.add(0.30);
                sourcesCount++;
            }

            if (values.isEmpty()) {
                return Optional.empty();
            }

            double weightedSum = 0.0;
            double weightSum = 0.0;
            double minRef = Double.MAX_VALUE;
            double maxRef = 0.0;
            for (int i = 0; i < values.size(); i++) {
                double v = values.get(i);
                double w = weights.get(i);
                weightedSum += v * w;
                weightSum += w;
                minRef = Math.min(minRef, v);
                maxRef = Math.max(maxRef, v);
            }

            double consensusBasePrice = weightedSum / weightSum;
            double dailyVolume = Math.max(entry.skyAhDailySales,
                    Math.max(entry.moulberryDailySales, entry.skyCoflDailySales));

            // Übereinstimmungs-Faktor der externen Quellen [0.0 .. 1.0]
            double spreadRatio = consensusBasePrice > 0 ? (maxRef - minRef) / consensusBasePrice : 0.5;
            double agreementScore = Math.max(0.15, Math.min(1.0, (sourcesCount / 3.0) * (1.0 - Math.min(0.65, spreadRatio))));

            return Optional.of(new ExternalMarketConsensus(
                    entry.skyblockId,
                    consensusBasePrice,
                    entry.skyAhCleanMedian,
                    entry.moulberry3DayCleanPrice > 0 ? entry.moulberry3DayCleanPrice : entry.moulberry3DayAvgPrice,
                    entry.skyCofl7dMedian,
                    dailyVolume,
                    entry.skyCoflVolatility > 0 ? entry.skyCoflVolatility : 0.14,
                    sourcesCount,
                    agreementScore
            ));
        }
    }

    /**
     * Kompatibilitäts-Methode für ChatListener & bestehende Abfragen.
     */
    public Optional<PriceStats> getPriceStats(String itemName) {
        return getMarketConsensus(itemName, itemName)
                .map(c -> new PriceStats(
                        c.consensusBasePrice(),
                        c.consensusBasePrice(),
                        (int) Math.max(1, Math.round(c.estimatedDailyVolume() * 3.0))
                ));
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
                    .header("User-Agent", "HypixelFlipperMod/1.0 (https://skyah.net; https://sky.coflnet.com)")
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
                if (wrapper != null && wrapper.entries != null) {
                    for (ExternalItemCacheEntry entry : wrapper.entries) {
                        if (entry != null && entry.skyblockId != null && !entry.skyblockId.isEmpty()) {
                            externalMarketCache.put(entry.skyblockId, entry);
                        }
                    }
                    LOGGER.info("Externer Preis-Cache geladen: {} Items aus SkyAH/Moulberry/SkyCofl.", externalMarketCache.size());
                }
            } catch (Exception e) {
                LOGGER.debug("Konnte externen Preis-Cache nicht lesen: {}", e.getMessage());
            }
        }, backgroundScheduler);
    }

    private static String normalizeMoulberryKey(String rawKey) {
        String upper = rawKey.toUpperCase(Locale.ROOT).trim();
        int semi = upper.indexOf(';');
        return semi > 0 ? upper.substring(0, semi) : upper;
    }

    private static double extractNestedPrice(JsonObject obj, String... keys) {
        double direct = extractPositiveDouble(obj, keys);
        if (direct > 0) return direct;
        for (String window : new String[]{"7d", "3d", "30d", "24h", "day", "week"}) {
            if (obj.has(window) && obj.get(window).isJsonObject()) {
                double nested = extractPositiveDouble(obj.getAsJsonObject(window), keys);
                if (nested > 0) return nested;
            }
        }
        return 0.0;
    }

    private static double extractNestedSales(JsonObject obj) {
        double s7 = 0.0;
        if (obj.has("7d") && obj.get("7d").isJsonObject()) {
            s7 = extractPositiveDouble(obj.getAsJsonObject("7d"), "sales", "count");
            if (s7 > 0) return s7 / 7.0;
        }
        if (obj.has("24h") && obj.get("24h").isJsonObject()) {
            double s24 = extractPositiveDouble(obj.getAsJsonObject("24h"), "sales", "count");
            if (s24 > 0) return s24;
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

    public int getCachedItemCount() {
        return externalMarketCache.size();
    }

    public long getLastBulkRefreshEpochMs() {
        return lastBulkRefreshEpochMs;
    }

    public record ExternalMarketConsensus(
            String skyblockId,
            double consensusBasePrice,
            double skyAhCleanMedian,
            double moulberry3DayPrice,
            double skyCofl7dMedian,
            double estimatedDailyVolume,
            double volatility,
            int sourcesCount,
            double agreementScore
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
        public List<ExternalItemCacheEntry> entries;
    }
}
