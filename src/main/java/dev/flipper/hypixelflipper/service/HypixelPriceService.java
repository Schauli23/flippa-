package dev.flipper.hypixelflipper.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.flipper.hypixelflipper.config.FlipperConfig;
import dev.flipper.hypixelflipper.model.PriceStats;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public class HypixelPriceService {
    private static final Logger LOGGER = LoggerFactory.getLogger("HypixelFlipper-API");
    private static final String AUCTIONS_URL = "https://api.hypixel.net/v2/skyblock/auctions?page=";
    private static final String BAZAAR_URL = "https://api.hypixel.net/v2/skyblock/bazaar";

    private final FlipperConfig config;
    private final HttpClient httpClient;
    private final Map<String, PriceStats> priceCache = new ConcurrentHashMap<>();
    private final AtomicBoolean refreshInProgress = new AtomicBoolean(false);

    private volatile long lastSuccessfulRefreshMs = 0L;
    private volatile long rateLimitBackoffUntilMs = 0L;

    public HypixelPriceService(FlipperConfig config) {
        this.config = config;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .build();
    }

    public Optional<PriceStats> getPriceStats(String rawItemName) {
        triggerRefreshIfStale();
        String key = normalizeItemName(rawItemName);
        if (key.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(priceCache.get(key));
    }

    public void triggerRefreshIfStale() {
        long now = System.currentTimeMillis();
        if (now < rateLimitBackoffUntilMs) {
            return;
        }
        long ttlMs = config.cacheTtlSeconds * 1000L;
        if (now - lastSuccessfulRefreshMs < ttlMs) {
            return;
        }
        forceRefreshAsync();
    }

    public void forceRefreshAsync() {
        if (!refreshInProgress.compareAndSet(false, true)) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                Map<String, List<Double>> binPricesByItem = fetchAuctionBinPrices();
                Map<String, PriceStats> updated = new HashMap<>();
                long now = System.currentTimeMillis();

                for (Map.Entry<String, List<Double>> entry : binPricesByItem.entrySet()) {
                    List<Double> prices = entry.getValue();
                    if (prices.isEmpty()) continue;
                    Collections.sort(prices);
                    double median = computeMedian(prices);
                    double lowest = prices.getFirst();
                    updated.put(entry.getKey(), new PriceStats(
                            entry.getKey(), median, lowest, prices.size(), "AH_BIN", now
                    ));
                }

                fetchBazaarPrices(updated, now);

                if (!updated.isEmpty()) {
                    priceCache.clear();
                    priceCache.putAll(updated);
                    lastSuccessfulRefreshMs = now;
                    LOGGER.info("Hypixel-Preisdaten aktualisiert ({} Items im Cache).", updated.size());
                }
            } catch (Exception e) {
                LOGGER.warn("Fehler beim Aktualisieren der Hypixel-API: {}", e.getMessage());
            } finally {
                refreshInProgress.set(false);
            }
        });
    }

    private Map<String, List<Double>> fetchAuctionBinPrices() throws Exception {
        Map<String, List<Double>> collected = new HashMap<>();
        JsonObject firstPage = fetchJson(AUCTIONS_URL + 0);
        if (firstPage == null || !firstPage.get("success").getAsBoolean()) {
            return collected;
        }

        int totalPages = firstPage.has("totalPages") ? firstPage.get("totalPages").getAsInt() : 1;
        int pagesToRead = Math.min(totalPages, config.maxAuctionPagesToFetch);
        parseAuctionPage(firstPage, collected);

        for (int page = 1; page < pagesToRead; page++) {
            if (System.currentTimeMillis() < rateLimitBackoffUntilMs) {
                break;
            }
            Thread.sleep(config.pageRequestDelayMs);
            JsonObject pageJson = fetchJson(AUCTIONS_URL + page);
            if (pageJson != null && pageJson.has("success") && pageJson.get("success").getAsBoolean()) {
                parseAuctionPage(pageJson, collected);
            }
        }
        return collected;
    }

    private void parseAuctionPage(JsonObject pageJson, Map<String, List<Double>> target) {
        if (!pageJson.has("auctions")) return;
        JsonArray auctions = pageJson.getAsJsonArray("auctions");
        for (JsonElement element : auctions) {
            JsonObject auction = element.getAsJsonObject();
            if (!auction.has("bin") || !auction.get("bin").getAsBoolean()) {
                continue;
            }
            String rawName = auction.get("item_name").getAsString();
            double price = auction.get("starting_bid").getAsDouble();
            if (price <= 0) continue;

            String normalized = normalizeItemName(rawName);
            if (!normalized.isEmpty()) {
                target.computeIfAbsent(normalized, k -> new ArrayList<>()).add(price);
            }
        }
    }

    private void fetchBazaarPrices(Map<String, PriceStats> target, long now) {
        try {
            JsonObject root = fetchJson(BAZAAR_URL);
            if (root == null || !root.has("products")) return;
            JsonObject products = root.getAsJsonObject("products");

            for (Map.Entry<String, JsonElement> entry : products.entrySet()) {
                String productId = entry.getKey();
                JsonObject quickStatus = entry.getValue().getAsJsonObject().getAsJsonObject("quick_status");
                if (quickStatus == null) continue;

                double buyPrice = quickStatus.get("buyPrice").getAsDouble();
                double sellPrice = quickStatus.get("sellPrice").getAsDouble();
                if (buyPrice <= 0 && sellPrice <= 0) continue;

                double midPrice = (buyPrice > 0 && sellPrice > 0)
                        ? (buyPrice + sellPrice) / 2.0
                        : Math.max(buyPrice, sellPrice);

                String readableName = normalizeItemName(productId.replace('_', ' '));
                target.putIfAbsent(readableName, new PriceStats(
                        readableName, midPrice, sellPrice, 1, "BAZAAR", now
                ));
            }
        } catch (Exception e) {
            LOGGER.debug("Bazaar-Abruf übersprungen: {}", e.getMessage());
        }
    }

    private JsonObject fetchJson(String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("Accept", "application/json")
                .header("User-Agent", "HypixelFlipper-FabricMod/1.0")
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        int status = response.statusCode();

        if (status == 429) {
            long retrySeconds = response.headers()
                    .firstValueAsLong("Retry-After")
                    .orElse(30L);
            rateLimitBackoffUntilMs = System.currentTimeMillis() + (retrySeconds * 1000L);
            LOGGER.warn("Hypixel API Rate-Limit (429). Pausiere Abrufe für {} Sekunden.", retrySeconds);
            return null;
        }
        if (status != 200) {
            return null;
        }
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    public static double computeMedian(List<Double> sortedPrices) {
        int size = sortedPrices.size();
        if (size == 0) return 0.0;
        if (size % 2 == 1) {
            return sortedPrices.get(size / 2);
        }
        return (sortedPrices.get(size / 2 - 1) + sortedPrices.get(size / 2)) / 2.0;
    }

    public static String normalizeItemName(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("§[0-9a-fk-orA-FK-OR]", "")
                .replaceAll("[✪✦◆⚚]", "")
                .replaceAll("\\s+", " ")
                .trim()
                .toLowerCase(Locale.ROOT);
    }

    public int getCachedItemCount() {
        return priceCache.size();
    }
}