package dev.flipper.hypixelflipper.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.ItemRecord;
import dev.flipper.hypixelflipper.util.ModStoragePaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class CoflnetTrainingService {
    private static final Logger LOGGER = LoggerFactory.getLogger("HypixelFlipper-CoflTrainer");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static final String HYPIXEL_ITEMS_URL = "https://api.hypixel.net/v2/resources/skyblock/items";
    private static final String MOULBERRY_LBIN_URL = "https://moulberry.codes/lowestbin.json";
    private static final String MOULBERRY_3DAY_URL = "https://moulberry.codes/auction_averages/3day.json";
    private static final String SKYAH_PRICES_URL = "https://api.skyah.net/v1/prices.json";
    private static final String SKYCOFL_ANALYSIS_URL = "https://sky.coflnet.com/api/item/price/%s/analysis?days=7";
    private static final String SKYCOFL_BIN_URL = "https://sky.coflnet.com/api/item/price/%s/bin";

    private static final Path TRAINING_STATE_FILE = ModStoragePaths.getConfigDir().resolve("hypixelflipper_training_state.json");

    private final ItemIntelligenceDatabase database;
    private final HttpClient httpClient;
    private final ExecutorService workerExecutor;

    private final Map<String, CatalogItem> fullItemCatalog = new ConcurrentHashMap<>();
    private final Map<String, Long> itemLastTrainedMs = new ConcurrentHashMap<>();

    private final AtomicBoolean trainingRunning = new AtomicBoolean(false);
    private final AtomicBoolean stopRequested = new AtomicBoolean(false);
    private final AtomicInteger sessionTrainedCount = new AtomicInteger(0);
    private final AtomicInteger totalCompletedPasses = new AtomicInteger(0);
    private final AtomicLong totalHistoricalObservations = new AtomicLong(0L);

    private volatile HypixelPriceService linkedPriceService = null;
    private volatile String currentItemName = "Initialisiere Katalog...";
    private volatile String statusMessage = "Bereit";
    private volatile long lastCatalogRefreshMs = 0L;

    public CoflnetTrainingService(ItemIntelligenceDatabase database) {
        this.database = database;
        this.workerExecutor = Executors.newFixedThreadPool(3, r -> {
            Thread t = new Thread(r, "HypixelFlipper-CoflTrainer");
            t.setDaemon(true);
            return t;
        });
        this.httpClient = HttpClient.newBuilder()
                .executor(this.workerExecutor)
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        loadTrainingState();
        // Startet automatisch im Hintergrund, ohne künstliches 120-Item-Limit
        startTrainingAsync();
    }

    public void attachPriceService(HypixelPriceService priceService) {
        this.linkedPriceService = priceService;
    }

    public void startTrainingAsync() {
        if (!trainingRunning.compareAndSet(false, true)) {
            return;
        }
        stopRequested.set(false);
        workerExecutor.submit(this::runContinuousTrainingLoop);
    }

    // Überladungen, falls GUI oder Commands ein Limit (z. B. 120) übergeben – wird ignoriert, damit alle Items gelernt werden
    public void startTrainingAsync(int ignoredMaxItems) {
        startTrainingAsync();
    }

    public void startTraining() {
        startTrainingAsync();
    }

    public void startBackgroundTraining() {
        startTrainingAsync();
    }

    public void trainAllAsync() {
        startTrainingAsync();
    }

    public void runTrainingAsync() {
        startTrainingAsync();
    }

    public void stopTraining() {
        stopRequested.set(true);
        statusMessage = "Stopp angefordert...";
    }

    public void cancelTraining() {
        stopTraining();
    }

    private void runContinuousTrainingLoop() {
        long rateLimitBackoffMs = 15_000L;
        int itemsSinceLastSave = 0;

        try {
            while (!stopRequested.get() && !Thread.currentThread().isInterrupted()) {
                // 1. Gesamten SkyBlock-Item-Katalog laden / alle 45 Minuten aktualisieren
                if (fullItemCatalog.isEmpty() || (System.currentTimeMillis() - lastCatalogRefreshMs) > 45L * 60_000L) {
                    statusMessage = "Lade gesamten SkyBlock-Item-Katalog...";
                    refreshFullItemCatalog();
                }

                if (fullItemCatalog.isEmpty()) {
                    statusMessage = "Warte auf Katalog-Quellen (Retry in 15s)...";
                    sleepQuietly(15_000L);
                    continue;
                }

                // 2. Alle Items nach Trainingsalter sortieren (untrainierte zuerst, danach älteste) + Handelsvolumen
                List<CatalogItem> orderedQueue = buildOrderedTrainingQueue();
                if (orderedQueue.isEmpty()) {
                    sleepQuietly(5_000L);
                    continue;
                }

                LOGGER.info("Starte KI-Trainingsdurchlauf #{} über {} SkyBlock-Items.",
                        totalCompletedPasses.get() + 1, orderedQueue.size());

                for (CatalogItem item : orderedQueue) {
                    if (stopRequested.get() || Thread.currentThread().isInterrupted()) {
                        break;
                    }

                    // Falls der Katalog älter als 45 Min ist, zwischendurch neue Items/Volumina nachladen
                    if ((System.currentTimeMillis() - lastCatalogRefreshMs) > 45L * 60_000L) {
                        refreshFullItemCatalog();
                    }

                    this.currentItemName = item.displayName;
                    this.statusMessage = String.format(Locale.US,
                            "Trainiere %s (%d/%d | Runde #%d)",
                            item.displayName,
                            getTrainedCount(),
                            fullItemCatalog.size(),
                            totalCompletedPasses.get() + 1);

                    FetchOutcome outcome = trainSingleItemFromCoflnet(item);

                    if (outcome == FetchOutcome.RATE_LIMITED) {
                        this.statusMessage = String.format(Locale.US,
                                "Coflnet Rate-Limit – warte %ds und setze fort...",
                                rateLimitBackoffMs / 1000L);
                        LOGGER.info("SkyCoflnet Rate-Limit (HTTP 429) erreicht. Pausiere {}s und fahre danach fort.",
                                rateLimitBackoffMs / 1000L);
                        sleepQuietly(rateLimitBackoffMs);
                        rateLimitBackoffMs = Math.min(120_000L, rateLimitBackoffMs * 2L);

                        // Dasselbe Item nach dem Backoff erneut versuchen, nicht überspringen!
                        outcome = trainSingleItemFromCoflnet(item);
                    }

                    if (outcome == FetchOutcome.SUCCESS) {
                        rateLimitBackoffMs = 15_000L;
                        itemLastTrainedMs.put(item.skyblockId, System.currentTimeMillis());
                        sessionTrainedCount.incrementAndGet();
                        itemsSinceLastSave++;
                        // Moderater Takt (~45 Items/Min = ~2.700 Items/Std), um Rate-Limits zu vermeiden
                        sleepQuietly(1_250L);
                    } else if (outcome == FetchOutcome.NO_DATA) {
                        // Item existiert nicht im AH (z. B. reines Bazaar-Item) -> als geprüft markieren, nicht abbrechen!
                        itemLastTrainedMs.put(item.skyblockId, System.currentTimeMillis());
                        sessionTrainedCount.incrementAndGet();
                        itemsSinceLastSave++;
                        sleepQuietly(450L);
                    } else {
                        // Temporärer Netzwerkfehler -> kurz warten und mit dem nächsten Item weitermachen
                        sleepQuietly(2_500L);
                    }

                    if (itemsSinceLastSave >= 35) {
                        itemsSinceLastSave = 0;
                        persistProgress();
                    }
                }

                if (!stopRequested.get()) {
                    int pass = totalCompletedPasses.incrementAndGet();
                    persistProgress();
                    LOGGER.info("Trainingsrunde #{} über {} Items abgeschlossen. Starte nächste Runde...",
                            pass, fullItemCatalog.size());
                    sleepQuietly(3_000L);
                }
            }
        } finally {
            persistProgress();
            trainingRunning.set(false);
            statusMessage = stopRequested.get() ? "Training pausiert" : "Bereit";
        }
    }

    private List<CatalogItem> buildOrderedTrainingQueue() {
        List<CatalogItem> list = new ArrayList<>(fullItemCatalog.values());
        list.sort(Comparator
                .comparingLong((CatalogItem c) -> itemLastTrainedMs.getOrDefault(c.skyblockId, 0L))
                .thenComparing(Comparator.comparingDouble((CatalogItem c) -> c.dailyVolume).reversed()));
        return list;
    }

    private void refreshFullItemCatalog() {
        CompletableFuture<JsonObject> hypixelItemsFut = fetchJsonAsync(HYPIXEL_ITEMS_URL);
        CompletableFuture<JsonObject> moulberryLbinFut = fetchJsonAsync(MOULBERRY_LBIN_URL);
        CompletableFuture<JsonObject> moulberry3dFut = fetchJsonAsync(MOULBERRY_3DAY_URL);
        CompletableFuture<JsonObject> skyAhFut = fetchJsonAsync(SKYAH_PRICES_URL);

        CompletableFuture.allOf(hypixelItemsFut, moulberryLbinFut, moulberry3dFut, skyAhFut).join();

        Map<String, String> idToName = new HashMap<>();
        Map<String, Double> idToVolume = new HashMap<>();

        // 1. Offizielle Hypixel SkyBlock Items API (~4.000+ Items)
        JsonObject hypixelRoot = hypixelItemsFut.join();
        if (hypixelRoot != null && hypixelRoot.has("items") && hypixelRoot.get("items").isJsonArray()) {
            JsonArray arr = hypixelRoot.getAsJsonArray("items");
            for (JsonElement el : arr) {
                if (!el.isJsonObject()) continue;
                JsonObject obj = el.getAsJsonObject();
                if (!obj.has("id")) continue;
                if (obj.has("untradeable") && obj.get("untradeable").getAsBoolean()) continue;

                String id = obj.get("id").getAsString().toUpperCase(Locale.ROOT).trim();
                if (id.isEmpty()) continue;

                String name = obj.has("name")
                        ? obj.get("name").getAsString().replaceAll("§[0-9a-fk-orA-FK-OR]", "").trim()
                        : formatIdToName(id);
                idToName.put(id, name.isEmpty() ? formatIdToName(id) : name);
            }
        }

        // 2. Moulberry LowestBIN (enthält auch Pets, Enchanted Books, Runen etc.)
        JsonObject lbinRoot = moulberryLbinFut.join();
        if (lbinRoot != null) {
            for (Map.Entry<String, JsonElement> kv : lbinRoot.entrySet()) {
                String cleanId = normalizeId(kv.getKey());
                if (!cleanId.isEmpty()) {
                    idToName.putIfAbsent(cleanId, formatIdToName(cleanId));
                }
            }
        }

        // 3. Moulberry 3-Day Averages (liefert echtes Handelsvolumen)
        JsonObject avg3dRoot = moulberry3dFut.join();
        if (avg3dRoot != null) {
            for (Map.Entry<String, JsonElement> kv : avg3dRoot.entrySet()) {
                if (!kv.getValue().isJsonObject()) continue;
                String cleanId = normalizeId(kv.getKey());
                if (cleanId.isEmpty()) continue;
                idToName.putIfAbsent(cleanId, formatIdToName(cleanId));

                JsonObject obj = kv.getValue().getAsJsonObject();
                double sales3d = extractPositiveDouble(obj, "clean_sales", "sales");
                if (sales3d > 0) {
                    idToVolume.merge(cleanId, sales3d / 3.0, Math::max);
                }
            }
        }

        // 4. SkyAH Katalog
        JsonObject skyAhRoot = skyAhFut.join();
        if (skyAhRoot != null) {
            JsonObject itemsNode = skyAhRoot.has("items") && skyAhRoot.get("items").isJsonObject()
                    ? skyAhRoot.getAsJsonObject("items")
                    : (skyAhRoot.has("prices") && skyAhRoot.get("prices").isJsonObject()
                        ? skyAhRoot.getAsJsonObject("prices")
                        : skyAhRoot);
            for (Map.Entry<String, JsonElement> kv : itemsNode.entrySet()) {
                if (!kv.getValue().isJsonObject()) continue;
                String cleanId = normalizeId(kv.getKey());
                if (cleanId.isEmpty()) continue;
                idToName.putIfAbsent(cleanId, formatIdToName(cleanId));

                JsonObject obj = kv.getValue().getAsJsonObject();
                if (obj.has("24h") && obj.get("24h").isJsonObject()) {
                    double s24 = extractPositiveDouble(obj.getAsJsonObject("24h"), "sales", "count");
                    if (s24 > 0) {
                        idToVolume.merge(cleanId, s24, Math::max);
                    }
                }
            }
        }

        for (Map.Entry<String, String> entry : idToName.entrySet()) {
            String id = entry.getKey();
            double vol = idToVolume.getOrDefault(id, 0.0);
            fullItemCatalog.put(id, new CatalogItem(id, entry.getValue(), vol));
        }

        lastCatalogRefreshMs = System.currentTimeMillis();
        LOGGER.info("KI-Trainingskatalog aktualisiert: {} handelbare SkyBlock-Items bereit.", fullItemCatalog.size());
    }

    private FetchOutcome trainSingleItemFromCoflnet(CatalogItem item) {
        String encoded = URLEncoder.encode(item.skyblockId, StandardCharsets.UTF_8);
        String analysisUrl = String.format(Locale.ROOT, SKYCOFL_ANALYSIS_URL, encoded);
        String binUrl = String.format(Locale.ROOT, SKYCOFL_BIN_URL, encoded);

        CompletableFuture<HttpResult> analysisFut = sendGetRequestAsync(analysisUrl);
        CompletableFuture<HttpResult> binFut = sendGetRequestAsync(binUrl);

        HttpResult analysisRes = analysisFut.join();
        HttpResult binRes = binFut.join();

        if (analysisRes.statusCode == 429 || binRes.statusCode == 429) {
            return FetchOutcome.RATE_LIMITED;
        }

        JsonObject analysis = analysisRes.jsonObject;
        JsonObject bin = binRes.jsonObject;

        double median7d = extractPositiveDouble(analysis, "median", "medianPrice", "average", "mean");
        double salesPerDay = extractPositiveDouble(analysis, "salesPerDay", "dailyVolume");
        double totalSales = extractPositiveDouble(analysis, "totalSales", "salesCount", "volume");
        double coeffVar = extractPositiveDouble(analysis, "priceCoeffVariation", "coeffVariation");
        double lowestBin = extractPositiveDouble(bin, "lowest", "lowestBin", "min");

        double effectiveDailySales = salesPerDay > 0 ? salesPerDay : (totalSales > 0 ? totalSales / 7.0 : item.dailyVolume);
        double referencePrice = median7d > 0 ? median7d : lowestBin;

        if (referencePrice <= 0) {
            if (analysisRes.statusCode == 404 || analysisRes.statusCode == 204 || analysisRes.statusCode == 200) {
                return FetchOutcome.NO_DATA;
            }
            return FetchOutcome.NETWORK_ERROR;
        }

        // 1. In HypixelPriceService einspeisen
        HypixelPriceService priceSvc = this.linkedPriceService;
        if (priceSvc != null) {
            priceSvc.ingestCoflnetData(
                    item.skyblockId,
                    median7d,
                    lowestBin,
                    effectiveDailySales,
                    coeffVar
            );
        }

        // 2. In ItemIntelligenceDatabase einspeisen
        ingestIntoDatabase(item, referencePrice, lowestBin, effectiveDailySales, (int) Math.max(1, Math.round(totalSales)));

        totalHistoricalObservations.addAndGet(Math.max(1L, Math.round(totalSales > 0 ? totalSales : 1)));
        return FetchOutcome.SUCCESS;
    }

    private void ingestIntoDatabase(
            CatalogItem item,
            double medianPrice,
            double lowestBin,
            double dailySales,
            int sampleCount
    ) {
        if (database == null || medianPrice <= 0) {
            return;
        }
        String comparableKey = item.skyblockId + "|NONE";

        try {
            // Versuche zuerst vorhandene Methoden auf ItemIntelligenceDatabase aufzurufen
            for (Method m : database.getClass().getMethods()) {
                String name = m.getName();
                Class<?>[] p = m.getParameterTypes();
                if ((name.equals("recordMarketObservation") || name.equals("recordExternalMarketData") || name.equals("recordHistoricalPrice"))
                        && p.length == 4 && p[0] == String.class && p[1] == String.class && p[2] == double.class && p[3] == double.class) {
                    m.invoke(database, item.displayName, comparableKey, medianPrice, dailySales);
                    return;
                }
                if ((name.equals("recordMarketObservation") || name.equals("recordExternalMarketData"))
                        && p.length == 5 && p[0] == String.class && p[1] == String.class && p[2] == double.class && p[3] == double.class && p[4] == int.class) {
                    m.invoke(database, item.displayName, comparableKey, medianPrice, dailySales, sampleCount);
                    return;
                }
                if (name.equals("recordVerifiedSale")
                        && p.length == 3 && p[0] == String.class && p[1] == String.class && p[2] == double.class) {
                    m.invoke(database, item.displayName, comparableKey, medianPrice);
                    break;
                }
            }

            // Zusätzlich direkt auf dem ItemRecord aktualisieren, falls vorhanden
            Optional<ItemRecord> recOpt = database.getRecord(comparableKey);
            if (recOpt.isPresent()) {
                ItemRecord rec = recOpt.get();
                if (rec.emaMarketMedian <= 0) {
                    rec.emaMarketMedian = medianPrice;
                } else {
                    rec.emaMarketMedian = (0.30 * medianPrice) + (0.70 * rec.emaMarketMedian);
                }
                if (rec.emaVerifiedSalePrice <= 0) {
                    rec.emaVerifiedSalePrice = medianPrice;
                }
                trySetDoubleField(rec, "estimatedDailyVolume", dailySales);
                trySetDoubleField(rec, "lowestBin", lowestBin > 0 ? lowestBin : medianPrice);
            }
        } catch (Exception e) {
            LOGGER.debug("Konnte Trainingsdaten für {} nicht in DB schreiben: {}", item.skyblockId, e.getMessage());
        }
    }

    private static void trySetDoubleField(Object target, String fieldName, double value) {
        if (value <= 0) return;
        try {
            Field f = target.getClass().getField(fieldName);
            if (f.getType() == double.class) {
                f.setDouble(target, value);
            }
        } catch (Exception ignored) {
        }
    }

    private CompletableFuture<HttpResult> sendGetRequestAsync(String url) {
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
                        int code = resp.statusCode();
                        if (code != 200 || resp.body() == null || resp.body().isEmpty()) {
                            return new HttpResult(code, null);
                        }
                        try {
                            JsonElement el = JsonParser.parseString(resp.body());
                            return new HttpResult(code, el.isJsonObject() ? el.getAsJsonObject() : null);
                        } catch (Exception e) {
                            return new HttpResult(code, null);
                        }
                    }, workerExecutor)
                    .exceptionally(ex -> new HttpResult(-1, null));
        } catch (Exception e) {
            return CompletableFuture.completedFuture(new HttpResult(-1, null));
        }
    }

    private CompletableFuture<JsonObject> fetchJsonAsync(String url) {
        return sendGetRequestAsync(url).thenApply(res -> res.jsonObject);
    }

    public void persistProgress() {
        try {
            if (database != null) {
                database.saveNow();
            }
            Files.createDirectories(TRAINING_STATE_FILE.getParent());
            TrainingStateSnapshot snap = new TrainingStateSnapshot();
            snap.savedAtEpochMs = System.currentTimeMillis();
            snap.totalCompletedPasses = totalCompletedPasses.get();
            snap.totalHistoricalObservations = totalHistoricalObservations.get();
            snap.itemLastTrainedMs = new HashMap<>(itemLastTrainedMs);

            Path tmp = TRAINING_STATE_FILE.resolveSibling(TRAINING_STATE_FILE.getFileName() + ".tmp");
            try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                GSON.toJson(snap, w);
            }
            Files.move(tmp, TRAINING_STATE_FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            LOGGER.debug("Konnte Trainings-Fortschritt nicht speichern: {}", e.getMessage());
        }
    }

    private void loadTrainingState() {
        if (!Files.exists(TRAINING_STATE_FILE)) {
            return;
        }
        try (Reader r = Files.newBufferedReader(TRAINING_STATE_FILE, StandardCharsets.UTF_8)) {
            TrainingStateSnapshot snap = GSON.fromJson(r, TrainingStateSnapshot.class);
            if (snap != null) {
                this.totalCompletedPasses.set(snap.totalCompletedPasses);
                this.totalHistoricalObservations.set(snap.totalHistoricalObservations);
                if (snap.itemLastTrainedMs != null) {
                    this.itemLastTrainedMs.putAll(snap.itemLastTrainedMs);
                }
                LOGGER.info("KI-Trainingsstand geladen: {} Items bereits historisch erfasst (Runden: {}).",
                        itemLastTrainedMs.size(), totalCompletedPasses.get());
            }
        } catch (Exception e) {
            LOGGER.debug("Konnte Trainings-Fortschritt nicht lesen: {}", e.getMessage());
        }
    }

    private static String normalizeId(String raw) {
        if (raw == null) return "";
        String upper = raw.toUpperCase(Locale.ROOT).trim();
        int semi = upper.indexOf(';');
        return semi > 0 ? upper.substring(0, semi) : upper;
    }

    private static String formatIdToName(String skyblockId) {
        String[] parts = skyblockId.toLowerCase(Locale.ROOT).split("_");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1));
        }
        return sb.toString();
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

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // Getter für GUI & Chat-Commands
    public boolean isTraining() {
        return trainingRunning.get();
    }

    public boolean isRunning() {
        return trainingRunning.get();
    }

    public int getTrainedCount() {
        return itemLastTrainedMs.size();
    }

    public int getTrainedItemsCount() {
        return itemLastTrainedMs.size();
    }

    public int getProcessedCount() {
        return sessionTrainedCount.get();
    }

    public int getTotalCount() {
        return Math.max(fullItemCatalog.size(), itemLastTrainedMs.size());
    }

    public int getTotalTargetCount() {
        return getTotalCount();
    }

    public int getQueueSize() {
        return Math.max(0, fullItemCatalog.size() - itemLastTrainedMs.size());
    }

    public double getProgress() {
        int total = getTotalCount();
        if (total <= 0) return 0.0;
        return Math.min(1.0, (double) itemLastTrainedMs.size() / total);
    }

    public double getProgressPercent() {
        return getProgress() * 100.0;
    }

    public String getCurrentItemName() {
        return currentItemName;
    }

    public String getLastTrainedItem() {
        return currentItemName;
    }

    public String getStatusMessage() {
        return statusMessage;
    }

    public String getStatusSummary() {
        return statusMessage;
    }

    public int getCompletedPasses() {
        return totalCompletedPasses.get();
    }

    private enum FetchOutcome {
        SUCCESS,
        NO_DATA,
        RATE_LIMITED,
        NETWORK_ERROR
    }

    private record CatalogItem(String skyblockId, String displayName, double dailyVolume) {}

    private record HttpResult(int statusCode, JsonObject jsonObject) {}

    private static class TrainingStateSnapshot {
        public long savedAtEpochMs;
        public int totalCompletedPasses;
        public long totalHistoricalObservations;
        public Map<String, Long> itemLastTrainedMs;
    }
}
