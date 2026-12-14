package dev.flipper.hypixelflipper.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.flipper.hypixelflipper.chat.HypixelChatListener;
import dev.flipper.hypixelflipper.config.FlipperConfig;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.FlipperLeaderboardEntry;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.ItemRecord;
import dev.flipper.hypixelflipper.model.AuctionFeatureVector;
import dev.flipper.hypixelflipper.model.AuctionFeatureVector.FeeBreakdown;
import dev.flipper.hypixelflipper.service.HypixelPriceService.ExternalMarketConsensus;
import dev.flipper.hypixelflipper.service.HypixelPriceService.TrendAnalysis;
import dev.flipper.hypixelflipper.service.HypixelPriceService.TrendRegime;
import dev.flipper.hypixelflipper.service.MarketCycleAndRiskAnalyzer.CycleRiskAssessment;
import dev.flipper.hypixelflipper.util.SkyBlockItemNbtParser;
import dev.flipper.hypixelflipper.util.SkyBlockItemNbtParser.ModifierProfile;
import dev.flipper.hypixelflipper.util.SkyBlockItemNbtParser.ParsedSkyBlockItem;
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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

public class AuctionFlipScanner {
    private static final Logger LOGGER = LoggerFactory.getLogger("HypixelFlipper-Scanner");
    private static final String AUCTIONS_API_URL = "https://api.hypixel.net/v2/skyblock/auctions?page=";
    private static final String ENDED_AUCTIONS_API_URL = "https://api.hypixel.net/v2/skyblock/auctions_ended";
    private static final String MOJANG_PROFILE_URL = "https://sessionserver.mojang.com/session/minecraft/profile/";

    private static final long POLL_INTERVAL_MS = 2_500L;
    private static final int MAX_PAGES_TO_SCAN = 65;

    private static final int MIN_ACTIVE_LISTINGS = 6;
    private static final int MIN_UNIQUE_SELLERS = 4;
    private static final double MIN_CONSERVATIVE_ROI = 10.0;
    private static final double MAX_REALISTIC_ROI = 95.0;
    private static final double UNDERCUT_TARGET_FACTOR = 0.97;
    private static final int MAX_GUI_DEALS = 40;
    private static final int MAX_CHAT_PROPOSALS_PER_SCAN = 3;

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
            "cake soul", "new year cake", "training dummy", "beastmaster crest",
            "skin", "dye", "furniture", "abiphone case", "barn skin"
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
    private final HypixelPriceService priceService;
    private final ItemIntelligenceDatabase database;
    private final HttpClient httpClient;
    private final ExecutorService executor;

    private final Map<String, String> uuidToNameCache = new ConcurrentHashMap<>();
    private final Set<String> announcedAuctionUuids = ConcurrentHashMap.newKeySet();
    private final List<FlipOpportunity> latestVerifiedDeals = new CopyOnWriteArrayList<>();
    private final AtomicBoolean scanInProgress = new AtomicBoolean(false);

    private volatile boolean autoScanEnabled = true;
    private volatile long lastPollEpochMs = 0L;
    private volatile long lastCompletedScanMs = 0L;
    private volatile long lastSeenApiTimestamp = 0L;
    private volatile long lastSeenEndedApiTimestamp = 0L;
    private volatile int totalFlipsFound = 0;

    public AuctionFlipScanner(
            FlipperConfig config,
            HypixelPriceService priceService,
            ItemIntelligenceDatabase database
    ) {
        this.config = config;
        this.priceService = priceService;
        this.database = database;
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
                                .append(Component.literal("Ein AH-Scan läuft bereits im Hintergrund...").withStyle(YELLOW))
                );
            }
            return;
        }

        lastPollEpochMs = System.currentTimeMillis();
        if (manualTrigger) {
            HypixelChatListener.sendClientMessage(
                    Component.literal("[Flipper] ").withStyle(GOLD_BOLD)
                            .append(Component.literal("Analysiere Live-AH, Trends & Zyklus-/Event-Risiken...").withStyle(GRAY))
            );
        }

        CompletableFuture.runAsync(() -> runScan(manualTrigger), executor)
                .whenComplete((v, ex) -> {
                    scanInProgress.set(false);
                    if (ex != null) {
                        LOGGER.warn("Fehler beim AH-Flip-Scan: {}", ex.getMessage());
                    }
                });
    }

    private void runScan(boolean manualTrigger) {
        long cycleStartMs = System.currentTimeMillis();
        try {
            CompletableFuture<JsonObject> firstPageFuture =
                    CompletableFuture.supplyAsync(() -> fetchJsonObject(AUCTIONS_API_URL + 0), executor);
            CompletableFuture<JsonObject> endedFuture =
                    CompletableFuture.supplyAsync(() -> fetchJsonObject(ENDED_AUCTIONS_API_URL), executor);

            JsonObject endedJson = endedFuture.join();
            if (endedJson != null && endedJson.has("success") && endedJson.get("success").getAsBoolean()) {
                processEndedAuctionsBatch(endedJson);
            }

            JsonObject firstPage = firstPageFuture.join();
            if (firstPage == null || !firstPage.has("success") || !firstPage.get("success").getAsBoolean()) {
                return;
            }

            long apiLastUpdated = firstPage.has("lastUpdated") ? firstPage.get("lastUpdated").getAsLong() : 0L;
            if (!manualTrigger && apiLastUpdated > 0L && apiLastUpdated <= lastSeenApiTimestamp) {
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
                    futures.add(CompletableFuture.supplyAsync(() -> fetchJsonObject(AUCTIONS_API_URL + p), executor));
                }
                for (CompletableFuture<JsonObject> future : futures) {
                    JsonObject pageObj = future.join();
                    if (pageObj != null && pageObj.has("success") && pageObj.get("success").getAsBoolean()) {
                        allPages.add(pageObj);
                    }
                }
            }

            long now = System.currentTimeMillis();
            Map<String, List<BinListing>> groupedComparableListings = new HashMap<>();

            for (JsonObject page : allPages) {
                JsonArray auctions = page.getAsJsonArray("auctions");
                if (auctions == null) continue;

                for (JsonElement elem : auctions) {
                    JsonObject auc = elem.getAsJsonObject();
                    if (!auc.has("bin") || !auc.get("bin").getAsBoolean()) continue;
                    if (auc.has("claimed") && auc.get("claimed").getAsBoolean()) continue;

                    long end = auc.has("end") ? auc.get("end").getAsLong() : 0L;
                    if (end <= now + 15_000L) continue;

                    double price = auc.has("starting_bid") ? auc.get("starting_bid").getAsDouble() : 0.0;
                    if (price <= 0) continue;

                    long start = auc.has("start") ? auc.get("start").getAsLong() : 0L;
                    String rawName = auc.has("item_name") ? auc.get("item_name").getAsString() : "";
                    String rawLore = auc.has("item_lore") ? auc.get("item_lore").getAsString() : "";
                    String tier = auc.has("tier") ? auc.get("tier").getAsString() : "COMMON";
                    String auctionUuid = auc.has("uuid") ? auc.get("uuid").getAsString() : "";
                    String auctioneerUuid = auc.has("auctioneer") ? auc.get("auctioneer").getAsString() : "";
                    String itemBytes = auc.has("item_bytes") ? auc.get("item_bytes").getAsString() : "";

                    if (rawName.isEmpty() || auctionUuid.isEmpty() || auctioneerUuid.isEmpty()) continue;
                    if (isExcludedItem(rawName)) continue;

                    ComparableDescriptor desc = buildComparableDescriptor(rawName, rawLore, itemBytes);
                    if (desc.comparableKey().isEmpty()) continue;

                    database.observeActiveBinListing(
                            auctionUuid,
                            auctioneerUuid,
                            desc.itemUuid(),
                            desc.comparableKey(),
                            desc.comparableDisplayName(),
                            price,
                            start
                    );

                    groupedComparableListings.computeIfAbsent(desc.comparableKey(), k -> new ArrayList<>())
                            .add(new BinListing(
                                    auctionUuid,
                                    auctioneerUuid,
                                    desc.itemUuid(),
                                    rawName,
                                    desc.comparableDisplayName(),
                                    desc.comparableKey(),
                                    desc.baseItemId(),
                                    desc.ultimateEnchantKey(),
                                    tier,
                                    price,
                                    start,
                                    desc.modifiers()
                            ));
                }
            }

            double minRequiredProfit = Math.max(config.minProfitCoins, 150_000.0);
            double globalCalibration = database.getModelStateSnapshot().globalProfitCalibration;
            double maturityFactor = database.getModelMaturityFactor();
            String activeMayor = priceService.getCurrentMayorName();
            boolean derpyActive = priceService.isDerpyMayorActive();

            List<RawCandidate> rawCandidates = new ArrayList<>();

            for (List<BinListing> listings : groupedComparableListings.values()) {
                listings.sort(Comparator.comparingDouble(BinListing::price));
                BinListing lowest = listings.get(0);
                double secondPrice = listings.size() > 1 ? listings.get(1).price() : lowest.price();
                double rawActiveMedian = calculateMedianPrice(listings);

                List<Double> cleanPrices = new ArrayList<>(listings.size());
                double sumSoftModValues = 0.0;
                for (BinListing l : listings) {
                    double modVal = l.modifiers().computeSoftCoinValue(rawActiveMedian);
                    sumSoftModValues += modVal;
                    cleanPrices.add(Math.max(1.0, l.price() - modVal));
                }
                cleanPrices.sort(Double::compareTo);
                double cleanPoolMedian = calculateMedianDouble(cleanPrices);
                double avgPoolSoftModValue = sumSoftModValues / listings.size();

                double lowestSoftModValue = lowest.modifiers().computeSoftCoinValue(rawActiveMedian);
                double secondSoftModValue = listings.size() > 1
                        ? listings.get(1).modifiers().computeSoftCoinValue(rawActiveMedian)
                        : lowestSoftModValue;

                Set<String> allSellers = new HashSet<>();
                for (BinListing l : listings) {
                    allSellers.add(l.auctioneerUuid());
                }

                database.ingestMarketSnapshot(
                        lowest.comparableKey(),
                        lowest.baseItemId(),
                        lowest.ultimateEnchantKey(),
                        lowest.comparableDisplayName(),
                        lowest.tier(),
                        lowest.price(),
                        secondPrice,
                        rawActiveMedian,
                        listings.size(),
                        allSellers.size()
                );

                Optional<ExternalMarketConsensus> extOpt =
                        priceService.getMarketConsensus(lowest.baseItemId(), lowest.comparableDisplayName());

                int effectiveListingsCount = listings.size();
                if (extOpt.isPresent() && extOpt.get().estimatedDailyVolume() >= 4.0) {
                    effectiveListingsCount = Math.max(effectiveListingsCount,
                            (int) Math.round(extOpt.get().estimatedDailyVolume()));
                }

                if (effectiveListingsCount < MIN_ACTIVE_LISTINGS) continue;
                if (allSellers.size() < MIN_UNIQUE_SELLERS) continue;
                if (database.isBlacklisted(lowest.comparableKey())) continue;

                if (listings.size() >= 4) {
                    BinListing second = listings.get(1);
                    BinListing third = listings.get(2);
                    BinListing fourth = listings.get(3);

                    if (second.auctioneerUuid().equals(third.auctioneerUuid())
                            || second.auctioneerUuid().equals(fourth.auctioneerUuid())
                            || third.auctioneerUuid().equals(fourth.auctioneerUuid())) {
                        continue;
                    }
                    if (second.price() > third.price() * 1.22) continue;
                    if (third.price() > fourth.price() * 1.28) continue;
                }

                Optional<ItemRecord> dbRecordOpt = database.getRecord(lowest.comparableKey());
                ItemRecord dbRecord = dbRecordOpt.orElse(null);

                // 1. Aktueller Live-Ankerwert hat höchste Priorität
                double cleanSecondRef = Math.max(1.0, secondPrice - secondSoftModValue);
                double liveBaseAnchor = Math.min(cleanSecondRef, cleanPoolMedian);
                double predictedBaseValue = liveBaseAnchor;

                double recentVerifiedClean = 0.0;
                if (dbRecord != null && dbRecord.observedSalesCount >= 2 && dbRecord.emaVerifiedSalePrice > 0) {
                    recentVerifiedClean = Math.max(1.0, dbRecord.emaVerifiedSalePrice - avgPoolSoftModValue);
                    // Aktuelle verifizierte Verkäufe stärker gewichten als alte historische Daten
                    double recentWeight = Math.min(0.45, 0.18 + (dbRecord.observedSalesCount / 25.0) * 0.27);
                    predictedBaseValue = (predictedBaseValue * (1.0 - recentWeight)) + (recentVerifiedClean * recentWeight);
                }

                // 2. Externe historische Datenbanken konservativer einrechnen (Recency-Gewichtung + Abwärts-Asymmetrie)
                int externalSourcesUsed = 0;
                double externalAgreementScore = 0.35;
                double recencyConfidence = 0.50;
                double historicalDailyVol = effectiveListingsCount;
                double volatility = dbRecord != null ? dbRecord.emaVolatility : 0.14;

                if (extOpt.isPresent()) {
                    ExternalMarketConsensus ext = extOpt.get();
                    externalSourcesUsed = ext.sourcesCount();
                    externalAgreementScore = ext.agreementScore();
                    recencyConfidence = ext.recencyConfidence();
                    if (ext.estimatedDailyVolume() > 0) {
                        historicalDailyVol = ext.estimatedDailyVolume();
                    }
                    volatility = Math.max(volatility, ext.volatility());

                    double conservativeHistBase = ext.consensusBasePrice();
                    if (conservativeHistBase > 0) {
                        // Historische Daten max. 35% Gewichtung (Live bleibt dominant mit >=65%)
                        double baseHistWeight = Math.min(0.35, (0.12 + externalSourcesUsed * 0.06) * recencyConfidence);
                        // Falls der aktuelle Markt unter dem historischen Schnitt liegt, Historie noch vorsichtiger gewichten
                        if (conservativeHistBase > predictedBaseValue) {
                            baseHistWeight *= 0.65;
                        }
                        predictedBaseValue = (predictedBaseValue * (1.0 - baseHistWeight))
                                + (conservativeHistBase * baseHistWeight);
                        predictedBaseValue = Math.min(predictedBaseValue, conservativeHistBase * 1.08);
                    }
                }

                // 3. Multi-Horizont-Trendanalyse (Live vs. kurzfristige Sales vs. 3d vs. 7d)
                TrendAnalysis trendAnalysis = priceService.analyzeTrend(
                        liveBaseAnchor,
                        recentVerifiedClean,
                        extOpt.orElse(null)
                );
                if (trendAnalysis.hardReject()
                        || (dbRecord != null && dbRecord.observationCount >= 4 && dbRecord.trend == ItemIntelligenceDatabase.PriceTrend.CRASHING)) {
                    continue;
                }

                // 4. Tag-Nacht-Zyklus, Ingame-Events & Mayor-Risiko berechnen
                String category = dbRecord != null && dbRecord.category != null ? dbRecord.category : "ITEM";
                CycleRiskAssessment cycleRisk = MarketCycleAndRiskAnalyzer.analyzeCycleAndEventRisk(
                        lowest.baseItemId(),
                        lowest.comparableDisplayName(),
                        category,
                        activeMayor,
                        listings.size(),
                        historicalDailyVol,
                        volatility
                );

                // Hohes Event-/Zyklus-Risiko erfordert größeren Sicherheitsabstand
                if (cycleRisk.totalCycleRisk() > 0.78) {
                    continue;
                }

                // 5. Dekodierte NBT-Upgrades zum Basiswert addieren
                double predictedModValue = lowest.modifiers().computeSoftCoinValue(predictedBaseValue);
                double predictedTotalMarketValue = predictedBaseValue + predictedModValue;

                if (lowest.price() < predictedTotalMarketValue * 0.38) continue;
                if (lowest.price() >= predictedTotalMarketValue * 0.94) continue;

                // 6. Risiko- und Trend-bereinigten Zielverkaufspreis berechnen
                double itemRealization = dbRecord != null ? dbRecord.realizationFactor : 0.98;
                double riskAndTrendFactor = trendAnalysis.targetSellMultiplier() * (1.0 - cycleRisk.recommendedTargetHaircut());
                double targetSellPrice = Math.floor(
                        predictedTotalMarketValue * UNDERCUT_TARGET_FACTOR * itemRealization * riskAndTrendFactor
                );
                if (targetSellPrice <= lowest.price()) continue;

                FeeBreakdown fees = AuctionFeatureVector.calculateHypixelAhFees(
                        lowest.price(),
                        targetSellPrice,
                        config.auctionTaxRate,
                        derpyActive
                );

                double calibratedNetProfit = fees.netProfitCoins() * globalCalibration;
                double calibratedRoiPercent = (calibratedNetProfit / lowest.price()) * 100.0;

                // Bei erhöhtem Zyklus-/Event-Risiko steigt die Mindest-ROI-Anforderung dynamisch
                double dynamicMinRoi = MIN_CONSERVATIVE_ROI + (cycleRisk.totalCycleRisk() * 6.0);
                if (calibratedNetProfit < minRequiredProfit
                        || calibratedRoiPercent < dynamicMinRoi
                        || calibratedRoiPercent > MAX_REALISTIC_ROI) {
                    continue;
                }

                // 7. Feature-Vektor für das KI-Modell erstellen
                AuctionFeatureVector featureVector = buildFeatureVector(
                        lowest,
                        dbRecord,
                        effectiveListingsCount,
                        allSellers.size(),
                        volatility,
                        recencyConfidence,
                        trendAnalysis,
                        cycleRisk,
                        predictedBaseValue,
                        predictedModValue,
                        predictedTotalMarketValue,
                        avgPoolSoftModValue,
                        externalSourcesUsed,
                        externalAgreementScore,
                        targetSellPrice,
                        fees,
                        calibratedNetProfit,
                        calibratedRoiPercent
                );

                double modAdvantageRatio = predictedBaseValue > 0
                        ? clamp((predictedModValue - avgPoolSoftModValue) / (predictedBaseValue * 0.14), -1.0, 1.0)
                        : 0.0;

                int aiScore = database.computeAiDealScore(
                        dbRecord,
                        lowest.price(),
                        secondPrice,
                        predictedTotalMarketValue,
                        effectiveListingsCount,
                        allSellers.size(),
                        modAdvantageRatio
                );

                // KI-Score um Trend-Momentum & Zyklus-/Event-Risiko anpassen
                int trendBonus = (int) Math.round(trendAnalysis.momentumScore() * 6.0);
                int cycleRiskPenalty = (int) Math.round(cycleRisk.totalCycleRisk() * 14.0);
                int consensusBonus = (externalSourcesUsed >= 2 && externalAgreementScore >= 0.65 && recencyConfidence >= 0.55) ? 3 : 0;
                aiScore = (int) clamp(aiScore + trendBonus + consensusBonus - cycleRiskPenalty, 1, 100);

                int minRequiredAiScore = (int) Math.round(65 - (maturityFactor * 10.0));
                if (aiScore < minRequiredAiScore) continue;

                priceService.prefetchSkyCoflItemAsync(lowest.baseItemId());

                boolean freshlyListed = (now - lowest.startTimeMs()) <= 120_000L;
                double itemAiWeight = dbRecord != null ? dbRecord.aiWeight : 1.0;

                rawCandidates.add(new RawCandidate(
                        lowest,
                        secondPrice,
                        predictedTotalMarketValue,
                        targetSellPrice,
                        calibratedNetProfit,
                        calibratedRoiPercent,
                        effectiveListingsCount,
                        allSellers.size(),
                        aiScore,
                        itemAiWeight,
                        freshlyListed,
                        predictedModValue,
                        lowest.modifiers().toCompactSummary(),
                        featureVector
                ));
            }

            rawCandidates.sort(Comparator
                    .comparingInt(RawCandidate::aiScore).reversed()
                    .thenComparing(Comparator.comparingDouble(RawCandidate::netProfit).reversed()));

            int limit = Math.min(rawCandidates.size(), MAX_GUI_DEALS);
            List<CompletableFuture<FlipOpportunity>> resolveFutures = new ArrayList<>(limit);

            for (int i = 0; i < limit; i++) {
                final RawCandidate rc = rawCandidates.get(i);
                resolveFutures.add(CompletableFuture.supplyAsync(() -> {
                    Optional<String> sellerOpt = resolvePlayerName(rc.lowest().auctioneerUuid());
                    return sellerOpt.map(seller -> new FlipOpportunity(
                            rc.lowest().auctionUuid(),
                            rc.lowest().auctioneerUuid(),
                            seller,
                            rc.lowest().comparableDisplayName(),
                            rc.lowest().comparableKey(),
                            rc.lowest().tier(),
                            rc.lowest().price(),
                            rc.secondLowestPrice(),
                            rc.marketMedian(),
                            rc.targetSellPrice(),
                            rc.netProfit(),
                            rc.roiPercent(),
                            rc.activeListings(),
                            rc.uniqueSellers(),
                            rc.aiScore(),
                            rc.aiWeight(),
                            rc.freshlyListed(),
                            rc.softModifierValue(),
                            rc.modifierSummary(),
                            rc.featureVector()
                    )).orElse(null);
                }, executor));
            }

            List<FlipOpportunity> resolvedDeals = new ArrayList<>();
            for (CompletableFuture<FlipOpportunity> f : resolveFutures) {
                FlipOpportunity opp = f.join();
                if (opp != null) {
                    resolvedDeals.add(opp);
                }
            }

            latestVerifiedDeals.clear();
            latestVerifiedDeals.addAll(resolvedDeals);
            lastCompletedScanMs = System.currentTimeMillis();

            resolveTopLeaderboardNamesAsync();

            long elapsedSec = Math.max(1L, (System.currentTimeMillis() - cycleStartMs) / 1000L);
            database.recordScanCycleCompleted(elapsedSec);

            if (resolvedDeals.isEmpty()) {
                if (manualTrigger) {
                    HypixelChatListener.sendClientMessage(
                            Component.literal("[Flipper] ").withStyle(GOLD_BOLD)
                                    .append(Component.literal("Keine KI-geprüften Flips über "
                                                    + HypixelChatListener.formatCoins(minRequiredProfit) + " gefunden.")
                                            .withStyle(GRAY))
                    );
                }
                return;
            }

            List<FlipOpportunity> chatSorted = new ArrayList<>(resolvedDeals);
            chatSorted.sort(Comparator
                    .comparing(FlipOpportunity::freshlyListed).reversed()
                    .thenComparingInt(FlipOpportunity::aiScore).reversed()
                    .thenComparing(Comparator.comparingDouble(FlipOpportunity::netProfit).reversed()));

            int sentToChat = 0;
            for (FlipOpportunity opp : chatSorted) {
                if (sentToChat >= MAX_CHAT_PROPOSALS_PER_SCAN) break;
                if (announcedAuctionUuids.add(opp.auctionUuid())) {
                    totalFlipsFound++;
                    sentToChat++;
                    database.recordProposal(opp.comparableKey());
                    sendFlipProposalToChat(opp);
                }
            }

            if (announcedAuctionUuids.size() > 2_500) {
                announcedAuctionUuids.clear();
            }

        } catch (Exception e) {
            LOGGER.warn("Fehler bei der Flip-Analyse: {}", e.getMessage());
        }
    }

    private AuctionFeatureVector buildFeatureVector(
            BinListing listing,
            ItemRecord dbRecord,
            int activeListings,
            int uniqueSellers,
            double volatility,
            double recencyConfidence,
            TrendAnalysis trendAnalysis,
            CycleRiskAssessment cycleRisk,
            double predictedBaseValue,
            double predictedModValue,
            double predictedTotalMarketValue,
            double avgPoolSoftModValue,
            int externalSourcesUsed,
            double externalAgreementScore,
            double targetSellPrice,
            FeeBreakdown fees,
            double calibratedNetProfit,
            double calibratedRoiPercent
    ) {
        double discountFeature = clamp(
                (predictedTotalMarketValue - listing.price()) / Math.max(1.0, predictedTotalMarketValue),
                0.0,
                1.0
        );
        double liquidityFeature = clamp((activeListings - 4.0) / 26.0, 0.0, 1.0);
        double sellerDiversityFeature = clamp((uniqueSellers - 3.0) / 17.0, 0.0, 1.0);
        double stabilityFeature = clamp(1.0 - (volatility * 2.2), 0.0, 1.0);

        double modPremiumFeature = predictedBaseValue > 0
                ? clamp((predictedModValue - avgPoolSoftModValue) / (predictedBaseValue * 0.25), -1.0, 1.0)
                : 0.0;

        double personalWeightFeature = dbRecord != null
                ? clamp((dbRecord.aiWeight - 0.15) / 1.85, 0.0, 1.0)
                : 0.50;

        String category = dbRecord != null && dbRecord.category != null ? dbRecord.category : "ITEM";

        return new AuctionFeatureVector(
                listing.auctionUuid(),
                listing.baseItemId(),
                listing.comparableKey(),
                listing.comparableDisplayName(),
                listing.tier(),
                category,
                listing.ultimateEnchantKey(),
                listing.modifiers(),
                discountFeature,
                liquidityFeature,
                sellerDiversityFeature,
                stabilityFeature,
                modPremiumFeature,
                externalAgreementScore,
                recencyConfidence,
                trendAnalysis.momentumScore(),
                cycleRisk.totalCycleRisk(),
                personalWeightFeature,
                trendAnalysis.summaryLabel(),
                cycleRisk,
                predictedBaseValue,
                predictedModValue,
                predictedTotalMarketValue,
                externalSourcesUsed,
                listing.price(),
                targetSellPrice,
                fees,
                calibratedNetProfit,
                calibratedRoiPercent
        );
    }

    private void processEndedAuctionsBatch(JsonObject endedJson) {
        long endedLastUpdated = endedJson.has("lastUpdated") ? endedJson.get("lastUpdated").getAsLong() : 0L;
        if (endedLastUpdated > 0L && endedLastUpdated <= lastSeenEndedApiTimestamp) {
            return;
        }
        if (endedLastUpdated > 0L) {
            lastSeenEndedApiTimestamp = endedLastUpdated;
        }

        JsonArray endedAuctions = endedJson.getAsJsonArray("auctions");
        if (endedAuctions == null) return;

        for (JsonElement elem : endedAuctions) {
            JsonObject auc = elem.getAsJsonObject();
            String auctionId = auc.has("auction_id") ? auc.get("auction_id").getAsString() : "";
            String seller = auc.has("seller") ? auc.get("seller").getAsString() : "";
            String buyer = auc.has("buyer") ? auc.get("buyer").getAsString() : "";
            double price = auc.has("price") ? auc.get("price").getAsDouble() : 0.0;
            long timestamp = auc.has("timestamp") ? auc.get("timestamp").getAsLong() : System.currentTimeMillis();
            boolean isBin = auc.has("bin") && auc.get("bin").getAsBoolean();
            String itemBytes = auc.has("item_bytes") ? auc.get("item_bytes").getAsString() : "";

            if (auctionId.isEmpty() || price <= 0 || itemBytes.isEmpty()) continue;

            Optional<ParsedSkyBlockItem> parsedOpt = SkyBlockItemNbtParser.parse(itemBytes);
            if (parsedOpt.isEmpty()) continue;

            ParsedSkyBlockItem parsed = parsedOpt.get();
            String rawName = !parsed.displayName().isEmpty() ? parsed.displayName() : parsed.skyblockId();
            if (isExcludedItem(rawName)) continue;

            ComparableDescriptor desc = buildComparableDescriptorFromParsed(rawName, parsed);
            if (desc.comparableKey().isEmpty()) continue;

            database.processEndedAuctionSale(
                    auctionId,
                    seller,
                    buyer,
                    price,
                    timestamp,
                    isBin,
                    parsed.itemUuid(),
                    desc.comparableKey(),
                    desc.baseItemId(),
                    desc.ultimateEnchantKey(),
                    desc.comparableDisplayName(),
                    "COMMON"
            );
        }
    }

    private void resolveTopLeaderboardNamesAsync() {
        List<FlipperLeaderboardEntry> top = database.getLeaderboardSnapshot();
        int maxResolve = Math.min(top.size(), 15);
        for (int i = 0; i < maxResolve; i++) {
            FlipperLeaderboardEntry entry = top.get(i);
            if (entry.playerName == null || entry.playerName.isEmpty()) {
                CompletableFuture.runAsync(() ->
                                resolvePlayerName(entry.playerUuid)
                                        .ifPresent(name -> database.updatePlayerNameForLeaderboard(entry.playerUuid, name)),
                        executor
                );
            }
        }
    }

    private ComparableDescriptor buildComparableDescriptor(String rawName, String rawLore, String itemBytes) {
        Optional<ParsedSkyBlockItem> parsedOpt = SkyBlockItemNbtParser.parse(itemBytes);
        if (parsedOpt.isPresent()) {
            return buildComparableDescriptorFromParsed(rawName, parsedOpt.get());
        }

        String cleanName = stripFormattingAndSymbols(rawName);
        String detectedReforge = extractReforgePrefix(cleanName);
        String baseName = stripReforgePrefix(cleanName).toLowerCase(Locale.ROOT);
        String ultKey = SkyBlockItemNbtParser.extractUltimateFromLore(rawLore);
        String ultLabel = SkyBlockItemNbtParser.formatUltimateKeyToLabel(ultKey);
        String comparableKey = baseName.toUpperCase(Locale.ROOT) + "|" + ultKey;
        String displayName = ultLabel.isEmpty()
                ? stripReforgePrefix(cleanName)
                : (stripReforgePrefix(cleanName) + " [" + ultLabel + "]");

        ModifierProfile fallbackMods = SkyBlockItemNbtParser.parseModifiersFromNameAndLoreFallback(
                rawName, rawLore, detectedReforge
        );

        return new ComparableDescriptor(
                comparableKey,
                baseName.toUpperCase(Locale.ROOT),
                ultKey,
                "",
                displayName,
                fallbackMods
        );
    }

    private ComparableDescriptor buildComparableDescriptorFromParsed(String rawName, ParsedSkyBlockItem parsed) {
        String cleanDisplay = stripFormattingAndSymbols(!parsed.displayName().isEmpty() ? parsed.displayName() : rawName);
        String baseDisplay = stripReforgePrefix(cleanDisplay);
        String baseId = !parsed.skyblockId().isEmpty()
                ? parsed.skyblockId()
                : baseDisplay.toUpperCase(Locale.ROOT);

        String ultKey = parsed.ultimateEnchantKey();
        String comparableKey = baseId + "|" + ultKey;
        String finalDisplay = parsed.ultimateEnchantLabel().isEmpty()
                ? baseDisplay
                : (baseDisplay + " [" + parsed.ultimateEnchantLabel() + "]");

        return new ComparableDescriptor(
                comparableKey,
                baseId,
                ultKey,
                parsed.itemUuid(),
                finalDisplay,
                parsed.modifiers()
        );
    }

    private void sendFlipProposalToChat(FlipOpportunity opp) {
        String command = "/ah " + opp.sellerName();
        AuctionFeatureVector fv = opp.featureVector();
        FeeBreakdown fees = fv.feeBreakdown();
        CycleRiskAssessment risk = fv.cycleRisk();

        MutableComponent hoverText = Component.literal("KI-Markt- & Risiko-Analyse: ").withStyle(GOLD_BOLD)
                .append(Component.literal(opp.itemName()).withStyle(AQUA))
                .append(Component.literal("\nNBT-Upgrades: ").withStyle(GRAY))
                .append(Component.literal(opp.modifierSummary()
                        + (opp.softModifierValue() > 0
                        ? " (+" + HypixelChatListener.formatCoins(opp.softModifierValue()) + ")"
                        : "")).withStyle(WHITE))
                .append(Component.literal("\nMarkttrend: ").withStyle(GRAY))
                .append(Component.literal(fv.trendLabel()).withStyle(
                        fv.priceTrendFeature() >= 0 ? GREEN_BOLD : YELLOW))
                .append(Component.literal("\nZyklus/Event-Risiko: ").withStyle(GRAY))
                .append(Component.literal(String.format(Locale.US, "%.0f%% (Ø Hold ~%.1fh) — %s",
                        risk.totalCycleRisk() * 100.0,
                        risk.expectedHoldHours(),
                        risk.riskSummary())).withStyle(AQUA))
                .append(Component.literal("\nBIN-Kaufpreis: ").withStyle(GRAY))
                .append(Component.literal(HypixelChatListener.formatCoins(opp.buyPrice())).withStyle(WHITE))
                .append(Component.literal("\nKI-Zielverkauf (risikobereinigt): ").withStyle(GRAY))
                .append(Component.literal(HypixelChatListener.formatCoins(opp.targetSellPrice())).withStyle(WHITE))
                .append(Component.literal("\nAH-Gebühren gesamt: ").withStyle(GRAY))
                .append(Component.literal("-" + HypixelChatListener.formatCoins(fees.totalFeesCoins())
                        + String.format(Locale.US, " (%.1f%%)", fees.effectiveFeeRatePercent())).withStyle(YELLOW))
                .append(Component.literal("\nReingewinn nach Gebühren: ").withStyle(GRAY))
                .append(Component.literal(HypixelChatListener.formatSignedCoins(opp.netProfit())
                        + String.format(Locale.US, " (%.1f%% ROI)", opp.roiPercent())).withStyle(GREEN_BOLD))
                .append(Component.literal(String.format(Locale.US,
                        "\nKI-Score: %d%% | Verkäufer: %s (%d Angebote / %d Verkäufer)",
                        opp.aiScore(), opp.sellerName(), opp.activeListings(), opp.uniqueSellers())).withStyle(AQUA))
                .append(Component.literal("\n\n▶ Klicke, um " + command + " auszuführen!").withStyle(YELLOW));

        Style clickableAhStyle = Style.EMPTY
                .withColor(0x55FFFF)
                .withBold(true)
                .withUnderlined(true)
                .withClickEvent(new ClickEvent.RunCommand(command))
                .withHoverEvent(new HoverEvent.ShowText(hoverText));

        MutableComponent prefix = opp.freshlyListed()
                ? Component.literal("[KI-SNIPE] ").withStyle(GREEN_BOLD)
                : Component.literal("[KI-Flip] ").withStyle(GOLD_BOLD);

        MutableComponent message = prefix
                .append(Component.literal(opp.itemName()).withStyle(WHITE))
                .append(Component.literal(" | Kauf: ").withStyle(GRAY))
                .append(Component.literal(HypixelChatListener.formatCoins(opp.buyPrice())).withStyle(YELLOW))
                .append(Component.literal(" -> ").withStyle(DARK_GRAY))
                .append(Component.literal(HypixelChatListener.formatCoins(opp.targetSellPrice())).withStyle(WHITE))
                .append(Component.literal(" (Netto: ").withStyle(GRAY))
                .append(Component.literal(HypixelChatListener.formatSignedCoins(opp.netProfit())).withStyle(GREEN_BOLD))
                .append(Component.literal(" | KI " + opp.aiScore() + "%) ").withStyle(GRAY))
                .append(Component.literal("[" + command + "]").withStyle(clickableAhStyle));

        Minecraft.getInstance().execute(() -> HypixelChatListener.sendClientMessage(message));
    }

    private static double calculateMedianPrice(List<BinListing> sortedListings) {
        int n = sortedListings.size();
        if (n == 0) return 0.0;
        if (n % 2 == 1) {
            return sortedListings.get(n / 2).price();
        }
        return (sortedListings.get((n / 2) - 1).price() + sortedListings.get(n / 2).price()) / 2.0;
    }

    private static double calculateMedianDouble(List<Double> sortedValues) {
        int n = sortedValues.size();
        if (n == 0) return 0.0;
        if (n % 2 == 1) {
            return sortedValues.get(n / 2);
        }
        return (sortedValues.get((n / 2) - 1) + sortedValues.get(n / 2)) / 2.0;
    }

    private JsonObject fetchJsonObject(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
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

    private static String stripFormattingAndSymbols(String rawName) {
        return rawName
                .replaceAll("§[0-9a-fk-orA-FK-OR]", "")
                .replaceAll("[✪➊➋➌➍➎✦⚚◆◇❖]", "")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static String extractReforgePrefix(String cleanName) {
        String[] words = cleanName.split("\\s+");
        if (words.length > 1 && REFORGE_PREFIXES.contains(words[0].toLowerCase(Locale.ROOT))) {
            return words[0].toLowerCase(Locale.ROOT);
        }
        return "";
    }

    private static String stripReforgePrefix(String cleanName) {
        String[] words = cleanName.split("\\s+");
        if (words.length > 1 && REFORGE_PREFIXES.contains(words[0].toLowerCase(Locale.ROOT))) {
            return cleanName.substring(words[0].length()).trim();
        }
        return cleanName;
    }

    private static double clamp(double val, double min, double max) {
        return Math.max(min, Math.min(max, val));
    }

    public List<FlipOpportunity> getLatestVerifiedDeals() {
        return new ArrayList<>(latestVerifiedDeals);
    }

    public long getLastCompletedScanMs() {
        return lastCompletedScanMs;
    }

    public boolean isScanInProgress() {
        return scanInProgress.get();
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

    private record ComparableDescriptor(
            String comparableKey,
            String baseItemId,
            String ultimateEnchantKey,
            String itemUuid,
            String comparableDisplayName,
            ModifierProfile modifiers
    ) {}

    private record BinListing(
            String auctionUuid,
            String auctioneerUuid,
            String itemUuid,
            String rawName,
            String comparableDisplayName,
            String comparableKey,
            String baseItemId,
            String ultimateEnchantKey,
            String tier,
            double price,
            long startTimeMs,
            ModifierProfile modifiers
    ) {}

    private record RawCandidate(
            BinListing lowest,
            double secondLowestPrice,
            double marketMedian,
            double targetSellPrice,
            double netProfit,
            double roiPercent,
            int activeListings,
            int uniqueSellers,
            int aiScore,
            double aiWeight,
            boolean freshlyListed,
            double softModifierValue,
            String modifierSummary,
            AuctionFeatureVector featureVector
    ) {}

    public record FlipOpportunity(
            String auctionUuid,
            String auctioneerUuid,
            String sellerName,
            String itemName,
            String comparableKey,
            String tier,
            double buyPrice,
            double secondLowestPrice,
            double marketMedian,
            double targetSellPrice,
            double netProfit,
            double roiPercent,
            int activeListings,
            int uniqueSellers,
            int aiScore,
            double aiWeight,
            boolean freshlyListed,
            double softModifierValue,
            String modifierSummary,
            AuctionFeatureVector featureVector
    ) {}
}
