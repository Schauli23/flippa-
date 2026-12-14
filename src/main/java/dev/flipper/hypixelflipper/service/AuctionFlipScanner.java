package dev.flipper.hypixelflipper.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.flipper.hypixelflipper.chat.HypixelChatListener;
import dev.flipper.hypixelflipper.config.FlipperConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

public class AuctionFlipScanner {
    private static final Logger LOGGER = LoggerFactory.getLogger("HypixelFlipper-Scanner");
    private static final String AUCTIONS_API_URL = "https://api.hypixel.net/v2/skyblock/auctions?page=";
    private static final String MOJANG_PROFILE_URL = "https://sessionserver.mojang.com/session/minecraft/profile/";

    // Prüft alle 2,5 Sekunden Seite 0 auf ein neues Hypixel-API-Update (lastUpdated)
    private static final long POLL_INTERVAL_MS = 2_500L;
    private static final int MAX_PAGES_TO_SCAN = 65;
    private static final int MIN_ACTIVE_LISTINGS = 4;
    private static final double MIN_ROI_PERCENT = 8.0;
    private static final int MAX_PROPOSALS_PER_SCAN = 5;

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

    private static final List<String> EXCLUDED_KEYWORDS = List.of(
            "enchanted book", "minion", "attribute shard", "potion", "rune",
            "crimson", "terror", "aurora", "fervor", "hollow", "kuudra",
            "cake soul", "new year cake", "training dummy", "beastmaster crest"
    );

    private static final Pattern PET_LEVEL_PATTERN = Pattern.compile("^\\[lvl \\d+\\].*", Pattern.CASE_INSENSITIVE);

    private static final Style GOLD_BOLD = Style.EMPTY.withColor(0xFFAA00).withBold(true);
    private static final Style GRAY = Style.EMPTY.withColor(0xAAAAAA);
    private static final Style DARK_GRAY = Style.EMPTY.withColor(0x555555);
    private static final Style AQUA = Style.EMPTY.withColor(0x55FFFF);
    private static final Style WHITE = Style.EMPTY.withColor(0xFFFFFF);
    private static final Style YELLOW = Style.EMPTY.withColor(0xFFFF55);
    private static final Style GREEN_BOLD = Style.EMPTY.withColor(0x55FF55).withBold(true);

    private final FlipperConfig config;
    private final HttpClient httpClient;
    private final ExecutorService executor;

    private final Map<String, String> uuidToNameCache = new ConcurrentHashMap<>();
    private final Set<String> announcedAuctionUuids = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean scanInProgress = new AtomicBoolean(false);

    private volatile boolean autoScanEnabled = true;
    private volatile long lastPollEpochMs = 0L;
    private volatile long lastSeenApiTimestamp = 0L;
    private volatile int totalFlipsFound = 0;

    public AuctionFlipScanner(FlipperConfig config) {
        this.config = config;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(6))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.executor = Executors.newFixedThreadPool(12, r -> {
            Thread t = new Thread(r, "HypixelFlipper-Scanner");
            t.setDaemon(true);
            return t;
        });
    }

    public void onClientTick() {
        if (!autoScanEnabled || scanInProgress.get()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastPollEpochMs >= POLL_INTERVAL_MS) {
            triggerScanAsync(false);
        }
    }

    public void triggerScanAsync(boolean manualTrigger) {
        if (!scanInProgress.compareAndSet(false, true)) {
            if (manualTrigger) {
                HypixelChatListener.sendClientMessage(
                        Component.literal("[Flipper] ").withStyle(GOLD_BOLD)
                                .append(Component.literal("Ein AH-Scan läuft bereits...").withStyle(YELLOW))
                );
            }
            return;
        }

        lastPollEpochMs = System.currentTimeMillis();
        if (manualTrigger) {
            HypixelChatListener.sendClientMessage(
                    Component.literal("[Flipper] ").withStyle(GOLD_BOLD)
                            .append(Component.literal("Durchsuche Hypixel Auktionshaus sofort nach BIN-Flips...").withStyle(GRAY))
            );
        }

        CompletableFuture.runAsync(() -> runScan(manualTrigger), executor)
                .whenComplete((v, ex) -> {
                    scanInProgress.set(false);
                    if (ex != null) {
                        LOGGER.warn("Fehler beim AH-Flip-Scan: {}", ex.getMessage());
                        if (manualTrigger) {
                            HypixelChatListener.sendClientMessage(
                                    Component.literal("[Flipper] ").withStyle(GOLD_BOLD)
                                            .append(Component.literal("AH-Scan fehlgeschlagen: " + ex.getMessage())
                                                    .withStyle(Style.EMPTY.withColor(0xFF5555)))
                            );
                        }
                    }
                });
    }

    private void runScan(boolean manualTrigger) {
        try {
            JsonObject firstPage = fetchAuctionPage(0);
            if (firstPage == null || !firstPage.has("success") || !firstPage.get("success").getAsBoolean()) {
                return;
            }

            long apiLastUpdated = firstPage.has("lastUpdated") ? firstPage.get("lastUpdated").getAsLong() : 0L;
            if (!manualTrigger && apiLastUpdated > 0L && apiLastUpdated <= lastSeenApiTimestamp) {
                // Hypixel hat noch keinen neuen Snapshot veröffentlicht -> kein unnötiger Full-Scan
                return;
            }
            if (apiLastUpdated > 0L) {
                lastSeenApiTimestamp = apiLastUpdated;
            }

            int totalPages = Math.min(firstPage.get("totalPages").getAsInt(), MAX_PAGES_TO_SCAN);
            List<JsonObject> allPages = new ArrayList<>(totalPages);
            allPages.add(firstPage);

            if (totalPages > 1) {
                List<CompletableFuture<JsonObject>> futures = new ArrayList<>(totalPages - 1);
                for (int page = 1; page < totalPages; page++) {
                    final int p = page;
                    futures.add(CompletableFuture.supplyAsync(() -> fetchAuctionPage(p), executor));
                }
                for (CompletableFuture<JsonObject> future : futures) {
                    JsonObject pageObj = future.join();
                    if (pageObj != null && pageObj.has("success") && pageObj.get("success").getAsBoolean()) {
                        allPages.add(pageObj);
                    }
                }
            }

            long now = System.currentTimeMillis();
            Map<String, List<BinListing>> groupedListings = new HashMap<>();

            for (JsonObject page : allPages) {
                JsonArray auctions = page.getAsJsonArray("auctions");
                if (auctions == null) continue;

                for (JsonElement elem : auctions) {
                    JsonObject auc = elem.getAsJsonObject();
                    if (!auc.has("bin") || !auc.get("bin").getAsBoolean()) continue;
                    if (auc.has("claimed") && auc.get("claimed").getAsBoolean()) continue;

                    long end = auc.has("end") ? auc.get("end").getAsLong() : 0L;
                    if (end <= now + 10_000L) continue;

                    double price = auc.has("starting_bid") ? auc.get("starting_bid").getAsDouble() : 0.0;
                    if (price <= 0) continue;

                    long start = auc.has("start") ? auc.get("start").getAsLong() : 0L;
                    String rawName = auc.has("item_name") ? auc.get("item_name").getAsString() : "";
                    String tier = auc.has("tier") ? auc.get("tier").getAsString() : "COMMON";
                    String auctionUuid = auc.has("uuid") ? auc.get("uuid").getAsString() : "";
                    String auctioneerUuid = auc.has("auctioneer") ? auc.get("auctioneer").getAsString() : "";

                    if (rawName.isEmpty() || auctionUuid.isEmpty() || auctioneerUuid.isEmpty()) continue;
                    if (isExcludedItem(rawName)) continue;

                    String normalized = normalizeAuctionItemName(rawName);
                    if (normalized.isEmpty()) continue;

                    String groupKey = normalized + "|" + tier;
                    groupedListings.computeIfAbsent(groupKey, k -> new ArrayList<>())
                            .add(new BinListing(auctionUuid, auctioneerUuid, rawName, tier, price, start));
                }
            }

            double minRequiredProfit = Math.max(config.minProfitCoins, 100_000.0);
            List<FlipOpportunity> candidates = new ArrayList<>();

            for (List<BinListing> listings : groupedListings.values()) {
                if (listings.size() < MIN_ACTIVE_LISTINGS) continue;

                listings.sort(Comparator.comparingDouble(BinListing::price));
                BinListing lowest = listings.get(0);
                BinListing second = listings.get(1);
                BinListing third = listings.get(2);

                if (announcedAuctionUuids.contains(lowest.auctionUuid())) continue;

                // Anti-Manipulation: 2. Preis darf nicht extrem über dem 3. Preis liegen
                if (second.price() > third.price() * 1.35) continue;

                double targetSellPrice = Math.floor(second.price() * 0.99);
                if (targetSellPrice <= lowest.price()) continue;

                double effectiveTax = calculateHypixelTaxRate(targetSellPrice);
                double netProfit = (targetSellPrice * (1.0 - effectiveTax)) - lowest.price();
                double roiPercent = (netProfit / lowest.price()) * 100.0;

                if (netProfit >= minRequiredProfit && roiPercent >= MIN_ROI_PERCENT) {
                    boolean freshlyListed = (now - lowest.startTimeMs()) <= 120_000L;
                    candidates.add(new FlipOpportunity(
                            lowest.auctionUuid(),
                            lowest.auctioneerUuid(),
                            lowest.rawName(),
                            lowest.price(),
                            second.price(),
                            targetSellPrice,
                            netProfit,
                            roiPercent,
                            listings.size(),
                            freshlyListed
                    ));
                }
            }

            // Frische Snipes (< 2 Min. alt) + höchster Netto-Profit zuerst
            candidates.sort(Comparator
                    .comparing(FlipOpportunity::freshlyListed).reversed()
                    .thenComparing(Comparator.comparingDouble(FlipOpportunity::netProfit).reversed()));

            if (candidates.isEmpty()) {
                if (manualTrigger) {
                    HypixelChatListener.sendClientMessage(
                            Component.literal("[Flipper] ").withStyle(GOLD_BOLD)
                                    .append(Component.literal("Aktuell keine neuen BIN-Flips über "
                                                    + HypixelChatListener.formatCoins(minRequiredProfit) + " Profit gefunden.")
                                            .withStyle(GRAY))
                    );
                }
                return;
            }

            int limit = Math.min(candidates.size(), MAX_PROPOSALS_PER_SCAN);
            List<CompletableFuture<Void>> lookupFutures = new ArrayList<>(limit);

            for (int i = 0; i < limit; i++) {
                final FlipOpportunity opp = candidates.get(i);
                lookupFutures.add(CompletableFuture.runAsync(() -> {
                    Optional<String> sellerNameOpt = resolvePlayerName(opp.auctioneerUuid());
                    if (sellerNameOpt.isEmpty()) return;

                    if (announcedAuctionUuids.add(opp.auctionUuid())) {
                        totalFlipsFound++;
                        sendFlipProposalToChat(opp, sellerNameOpt.get());
                    }
                }, executor));
            }

            CompletableFuture.allOf(lookupFutures.toArray(new CompletableFuture[0])).join();

            if (announcedAuctionUuids.size() > 2_500) {
                announcedAuctionUuids.clear();
            }

        } catch (Exception e) {
            LOGGER.warn("Fehler bei der Flip-Analyse: {}", e.getMessage());
        }
    }

    private void sendFlipProposalToChat(FlipOpportunity opp, String sellerName) {
        String command = "/ah " + sellerName;

        MutableComponent hoverText = Component.literal("Flip-Details für ").withStyle(GOLD_BOLD)
                .append(Component.literal(opp.itemName).withStyle(AQUA))
                .append(Component.literal("\nVerkäufer: ").withStyle(GRAY))
                .append(Component.literal(sellerName).withStyle(WHITE))
                .append(Component.literal("\nBIN-Kaufpreis: ").withStyle(GRAY))
                .append(Component.literal(HypixelChatListener.formatCoins(opp.buyPrice)).withStyle(WHITE))
                .append(Component.literal("\n2. Günstigster BIN: ").withStyle(GRAY))
                .append(Component.literal(HypixelChatListener.formatCoins(opp.secondLowestPrice)).withStyle(YELLOW))
                .append(Component.literal("\nNetto-Profit (nach Steuer): ").withStyle(GRAY))
                .append(Component.literal(HypixelChatListener.formatSignedCoins(opp.netProfit)
                        + String.format(Locale.US, " (%.1f%% ROI)", opp.roiPercent)).withStyle(GREEN_BOLD))
                .append(Component.literal("\nAktive BIN-Angebote: " + opp.activeListings).withStyle(GRAY))
                .append(Component.literal("\n\n▶ Klicke, um " + command + " auszuführen!").withStyle(YELLOW));

        Style clickableAhStyle = Style.EMPTY
                .withColor(0x55FFFF)
                .withBold(true)
                .withUnderlined(true)
                .withClickEvent(new ClickEvent.RunCommand(command))
                .withHoverEvent(new HoverEvent.ShowText(hoverText));

        MutableComponent prefix = opp.freshlyListed
                ? Component.literal("[SNIPE] ").withStyle(GREEN_BOLD)
                : Component.literal("[Flip-Fund] ").withStyle(GOLD_BOLD);

        MutableComponent message = prefix
                .append(Component.literal(opp.itemName).withStyle(WHITE))
                .append(Component.literal(" | Kauf: ").withStyle(GRAY))
                .append(Component.literal(HypixelChatListener.formatCoins(opp.buyPrice)).withStyle(YELLOW))
                .append(Component.literal(" -> ").withStyle(DARK_GRAY))
                .append(Component.literal(HypixelChatListener.formatCoins(opp.targetSellPrice)).withStyle(WHITE))
                .append(Component.literal(" (").withStyle(GRAY))
                .append(Component.literal(HypixelChatListener.formatSignedCoins(opp.netProfit)).withStyle(GREEN_BOLD))
                .append(Component.literal(") ").withStyle(GRAY))
                .append(Component.literal("[" + command + "]").withStyle(clickableAhStyle));

        Minecraft.getInstance().execute(() -> HypixelChatListener.sendClientMessage(message));
    }

    private JsonObject fetchAuctionPage(int page) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(AUCTIONS_API_URL + page))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", "HypixelFlipperMod/1.0")
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return null;
            }
            return JsonParser.parseString(response.body()).getAsJsonObject();
        } catch (Exception e) {
            return null;
        }
    }

    private Optional<String> resolvePlayerName(String rawUuid) {
        String cleanUuid = rawUuid.replace("-", "").toLowerCase(Locale.ROOT);
        String cached = uuidToNameCache.get(cleanUuid);
        if (cached != null) {
            return Optional.of(cached);
        }

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(MOJANG_PROFILE_URL + cleanUuid))
                    .timeout(Duration.ofSeconds(5))
                    .header("User-Agent", "HypixelFlipperMod/1.0")
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
                if (json.has("name")) {
                    String name = json.get("name").getAsString();
                    uuidToNameCache.put(cleanUuid, name);
                    return Optional.of(name);
                }
            }
        } catch (Exception e) {
            LOGGER.debug("Konnte Spielernamen für UUID {} nicht auflösen: {}", cleanUuid, e.getMessage());
        }
        return Optional.empty();
    }

    private double calculateHypixelTaxRate(double sellPrice) {
        double listingFeeRate;
        if (sellPrice < 10_000_000.0) {
            listingFeeRate = 0.01;
        } else if (sellPrice < 100_000_000.0) {
            listingFeeRate = 0.02;
        } else {
            listingFeeRate = 0.025;
        }
        double claimTaxRate = sellPrice >= 1_000_000.0 ? 0.01 : 0.0;
        return Math.max(config.auctionTaxRate, listingFeeRate + claimTaxRate);
    }

    private static boolean isExcludedItem(String rawName) {
        String clean = rawName.replaceAll("§[0-9a-fk-orA-FK-OR]", "").trim().toLowerCase(Locale.ROOT);
        if (PET_LEVEL_PATTERN.matcher(clean).matches()) {
            return true;
        }
        for (String keyword : EXCLUDED_KEYWORDS) {
            if (clean.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeAuctionItemName(String rawName) {
        String clean = rawName
                .replaceAll("§[0-9a-fk-orA-FK-OR]", "")
                .replaceAll("[✪➊➋➌➍➎✦⚚]", "")
                .trim();

        String[] words = clean.split("\\s+");
        if (words.length > 1 && REFORGE_PREFIXES.contains(words[0].toLowerCase(Locale.ROOT))) {
            clean = clean.substring(words[0].length()).trim();
        }
        return clean.toLowerCase(Locale.ROOT);
    }

    public boolean isAutoScanEnabled() {
        return autoScanEnabled;
    }

    public void setAutoScanEnabled(boolean enabled) {
        this.autoScanEnabled = enabled;
    }

    public int getTotalFlipsFound() {
        return totalFlipsFound;
    }

    private record BinListing(
            String auctionUuid,
            String auctioneerUuid,
            String rawName,
            String tier,
            double price,
            long startTimeMs
    ) {}

    private record FlipOpportunity(
            String auctionUuid,
            String auctioneerUuid,
            String itemName,
            double buyPrice,
            double secondLowestPrice,
            double targetSellPrice,
            double netProfit,
            double roiPercent,
            int activeListings,
            boolean freshlyListed
    ) {}
}
