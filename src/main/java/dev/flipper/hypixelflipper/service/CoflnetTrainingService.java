package dev.flipper.hypixelflipper.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.flipper.hypixelflipper.chat.HypixelChatListener;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase;
import dev.flipper.hypixelflipper.db.ItemIntelligenceDatabase.ItemRecord;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class CoflnetTrainingService {
    private static final Logger LOGGER = LoggerFactory.getLogger("HypixelFlipper-Coflnet");
    private static final String COFLNET_ANALYSIS_URL = "https://sky.coflnet.com/api/item/price/%s/analysis?days=7";
    private static final String COFLNET_BIN_URL = "https://sky.coflnet.com/api/item/price/%s/bin";

    private static final Style GOLD_BOLD = Style.EMPTY.withColor(0xFFAA00).withBold(true);
    private static final Style GRAY = Style.EMPTY.withColor(0xAAAAAA);
    private static final Style AQUA = Style.EMPTY.withColor(0x55FFFF);
    private static final Style GREEN_BOLD = Style.EMPTY.withColor(0x55FF55).withBold(true);
    private static final Style YELLOW = Style.EMPTY.withColor(0xFFFF55);

    private static final Map<String, String> CORE_TRAINING_ITEMS = new LinkedHashMap<>();

    static {
        CORE_TRAINING_ITEMS.put("HYPERION", "Hyperion");
        CORE_TRAINING_ITEMS.put("VALKYRIE", "Valkyrie");
        CORE_TRAINING_ITEMS.put("ASTRAEA", "Astraea");
        CORE_TRAINING_ITEMS.put("SCYLLA", "Scylla");
        CORE_TRAINING_ITEMS.put("GIANTS_SWORD", "Giant's Sword");
        CORE_TRAINING_ITEMS.put("TERMINATOR", "Terminator");
        CORE_TRAINING_ITEMS.put("JUJU_SHORTBOW", "Juju Shortbow");
        CORE_TRAINING_ITEMS.put("DARK_CLAYMORE", "Dark Claymore");
        CORE_TRAINING_ITEMS.put("SHADOW_FURY", "Shadow Fury");
        CORE_TRAINING_ITEMS.put("LIVID_DAGGER", "Livid Dagger");
        CORE_TRAINING_ITEMS.put("BOUQUET_OF_LIES", "Bouquet of Lies");
        CORE_TRAINING_ITEMS.put("FELTHORN_REAPER", "Felthorn Reaper");
        CORE_TRAINING_ITEMS.put("SPIRIT_SCEPTRE", "Spirit Sceptre");
        CORE_TRAINING_ITEMS.put("GLACIAL_SCYTHE", "Glacial Scythe");
        CORE_TRAINING_ITEMS.put("YETI_SWORD", "Yeti Sword");
        CORE_TRAINING_ITEMS.put("MIDAS_STAFF", "Midas Staff");
        CORE_TRAINING_ITEMS.put("ICE_SPRAY_WAND", "Ice Spray Wand");
        CORE_TRAINING_ITEMS.put("DAEDALUS_AXE", "Daedalus Axe");
        CORE_TRAINING_ITEMS.put("ASPECT_OF_THE_VOID", "Aspect of the Void");
        CORE_TRAINING_ITEMS.put("FLORID_ZOMBIE_SWORD", "Florid Zombie Sword");
        CORE_TRAINING_ITEMS.put("VOODOO_DOLL", "Voodoo Doll");
        CORE_TRAINING_ITEMS.put("JINXED_VOODOO_DOLL", "Jinxed Voodoo Doll");
        CORE_TRAINING_ITEMS.put("GYROKINETIC_WAND", "Gyrokinetic Wand");
        CORE_TRAINING_ITEMS.put("RAGNAROCK_AXE", "Ragnarock Axe");
        CORE_TRAINING_ITEMS.put("ATOMSPLIT_KATANA", "Atomsplit Katana");
        CORE_TRAINING_ITEMS.put("VORPAL_KATANA", "Vorpal Katana");

        CORE_TRAINING_ITEMS.put("POWER_WITHER_HELMET", "Necron's Helmet");
        CORE_TRAINING_ITEMS.put("POWER_WITHER_CHESTPLATE", "Necron's Chestplate");
        CORE_TRAINING_ITEMS.put("POWER_WITHER_LEGGINGS", "Necron's Leggings");
        CORE_TRAINING_ITEMS.put("POWER_WITHER_BOOTS", "Necron's Boots");
        CORE_TRAINING_ITEMS.put("WISE_WITHER_HELMET", "Storm's Helmet");
        CORE_TRAINING_ITEMS.put("WISE_WITHER_CHESTPLATE", "Storm's Chestplate");
        CORE_TRAINING_ITEMS.put("WISE_WITHER_LEGGINGS", "Storm's Leggings");
        CORE_TRAINING_ITEMS.put("WISE_WITHER_BOOTS", "Storm's Boots");
        CORE_TRAINING_ITEMS.put("TANK_WITHER_HELMET", "Goldor's Helmet");
        CORE_TRAINING_ITEMS.put("TANK_WITHER_CHESTPLATE", "Goldor's Chestplate");
        CORE_TRAINING_ITEMS.put("TANK_WITHER_LEGGINGS", "Goldor's Leggings");
        CORE_TRAINING_ITEMS.put("TANK_WITHER_BOOTS", "Goldor's Boots");
        CORE_TRAINING_ITEMS.put("SPEED_WITHER_HELMET", "Maxor's Helmet");
        CORE_TRAINING_ITEMS.put("SPEED_WITHER_CHESTPLATE", "Maxor's Chestplate");
        CORE_TRAINING_ITEMS.put("SPEED_WITHER_LEGGINGS", "Maxor's Leggings");
        CORE_TRAINING_ITEMS.put("SPEED_WITHER_BOOTS", "Maxor's Boots");
        CORE_TRAINING_ITEMS.put("WARDEN_HELMET", "Warden Helmet");
        CORE_TRAINING_ITEMS.put("SHADOW_ASSASSIN_HELMET", "Shadow Assassin Helmet");
        CORE_TRAINING_ITEMS.put("SHADOW_ASSASSIN_CHESTPLATE", "Shadow Assassin Chestplate");
        CORE_TRAINING_ITEMS.put("SHADOW_ASSASSIN_LEGGINGS", "Shadow Assassin Leggings");
        CORE_TRAINING_ITEMS.put("SHADOW_ASSASSIN_BOOTS", "Shadow Assassin Boots");
        CORE_TRAINING_ITEMS.put("SUPERIOR_DRAGON_HELMET", "Superior Dragon Helmet");
        CORE_TRAINING_ITEMS.put("SUPERIOR_DRAGON_CHESTPLATE", "Superior Dragon Chestplate");
        CORE_TRAINING_ITEMS.put("SUPERIOR_DRAGON_LEGGINGS", "Superior Dragon Leggings");
        CORE_TRAINING_ITEMS.put("SUPERIOR_DRAGON_BOOTS", "Superior Dragon Boots");
        CORE_TRAINING_ITEMS.put("FINAL_DESTINATION_HELMET", "Final Destination Helmet");
        CORE_TRAINING_ITEMS.put("FINAL_DESTINATION_CHESTPLATE", "Final Destination Chestplate");
        CORE_TRAINING_ITEMS.put("FINAL_DESTINATION_LEGGINGS", "Final Destination Leggings");
        CORE_TRAINING_ITEMS.put("FINAL_DESTINATION_BOOTS", "Final Destination Boots");

        CORE_TRAINING_ITEMS.put("DIVAN_HELMET", "Helmet of Divan");
        CORE_TRAINING_ITEMS.put("DIVAN_CHESTPLATE", "Chestplate of Divan");
        CORE_TRAINING_ITEMS.put("DIVAN_LEGGINGS", "Leggings of Divan");
        CORE_TRAINING_ITEMS.put("DIVAN_BOOTS", "Boots of Divan");
        CORE_TRAINING_ITEMS.put("GEMSTONE_GAUNTLET", "Gemstone Gauntlet");
        CORE_TRAINING_ITEMS.put("TITANIUM_DRILL_4", "Titanium Drill DR-X655");
        CORE_TRAINING_ITEMS.put("TITANIUM_DRILL_3", "Titanium Drill DR-X555");
        CORE_TRAINING_ITEMS.put("DIVAN_DRILL", "Divan's Drill");
        CORE_TRAINING_ITEMS.put("FERMENTO_HELMET", "Fermento Helmet");
        CORE_TRAINING_ITEMS.put("FERMENTO_CHESTPLATE", "Fermento Chestplate");
        CORE_TRAINING_ITEMS.put("FERMENTO_LEGGINGS", "Fermento Leggings");
        CORE_TRAINING_ITEMS.put("FERMENTO_BOOTS", "Fermento Boots");

        CORE_TRAINING_ITEMS.put("OVERFLUX_POWER_ORB", "Overflux Power Orb");
        CORE_TRAINING_ITEMS.put("PLASMAFLUX_POWER_ORB", "Plasmaflux Power Orb");
        CORE_TRAINING_ITEMS.put("AUTO_RECOMBOBULATOR", "Auto Recombobulator");
        CORE_TRAINING_ITEMS.put("POCKET_SACK_IN_A_SACK", "Pocket Sack-in-a-Sack");
        CORE_TRAINING_ITEMS.put("ETHERWARP_CONDUIT", "Etherwarp Conduit");
        CORE_TRAINING_ITEMS.put("WITHER_ARTIFACT", "Wither Artifact");
        CORE_TRAINING_ITEMS.put("ENDER_ARTIFACT", "Ender Artifact");
        CORE_TRAINING_ITEMS.put("NETHER_ARTIFACT", "Nether Artifact");
        CORE_TRAINING_ITEMS.put("RED_CLAW_ARTIFACT", "Red Claw Artifact");
        CORE_TRAINING_ITEMS.put("TREASURE_ARTIFACT", "Treasure Artifact");
        CORE_TRAINING_ITEMS.put("MASTER_SKULL_TIER_5", "Master Skull - Tier 5");
    }

    private final ItemIntelligenceDatabase database;
    private final HttpClient httpClient;
    private final ExecutorService executor;
    private final AtomicBoolean trainingInProgress = new AtomicBoolean(false);
    private volatile long lastTrainingEpochMs = 0L;

    public CoflnetTrainingService(ItemIntelligenceDatabase database) {
        this.database = database;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(6))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.executor = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "HypixelFlipper-CoflnetTrainer");
            t.setDaemon(true);
            return t;
        });
    }

    public void trainFromCoflnetAsync(boolean announceInChat) {
        if (!trainingInProgress.compareAndSet(false, true)) {
            if (announceInChat) {
                sendChat(Component.literal("[Flipper KI] ").withStyle(GOLD_BOLD)
                        .append(Component.literal("Coflnet-Training läuft bereits im Hintergrund...").withStyle(YELLOW)));
            }
            return;
        }

        if (announceInChat) {
            sendChat(Component.literal("[Flipper KI] ").withStyle(GOLD_BOLD)
                    .append(Component.literal("Lade Marktdaten von sky.coflnet.com als Trainingsmaterial...").withStyle(GRAY)));
        }

        CompletableFuture.runAsync(() -> runTrainingBatch(announceInChat), executor)
                .whenComplete((v, ex) -> {
                    trainingInProgress.set(false);
                    if (ex != null) {
                        LOGGER.warn("Coflnet-Training fehlgeschlagen: {}", ex.getMessage());
                    }
                });
    }

    private void runTrainingBatch(boolean announceInChat) {
        Map<String, String> targets = new LinkedHashMap<>(CORE_TRAINING_ITEMS);

        List<ItemRecord> existing = database.getAllRecordsSnapshot();
        int extraAdded = 0;
        for (ItemRecord rec : existing) {
            if (extraAdded >= 45) break;
            if (rec.baseItemId != null && !rec.baseItemId.isEmpty() && !targets.containsKey(rec.baseItemId)) {
                String cleanLabel = rec.displayName != null
                        ? rec.displayName.replaceAll("\\s*\\[.*?\\]$", "").trim()
                        : rec.baseItemId;
                targets.put(rec.baseItemId, cleanLabel);
                extraAdded++;
            }
        }

        int trainedCount = 0;
        for (Map.Entry<String, String> entry : targets.entrySet()) {
            String itemTag = entry.getKey();
            String displayName = entry.getValue();
            if (fetchAndTrainSingleItem(itemTag, displayName)) {
                trainedCount++;
            }
            try {
                Thread.sleep(90L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        lastTrainingEpochMs = System.currentTimeMillis();
        database.saveNow();

        if (announceInChat || trainedCount > 0) {
            double maturityPct = database.getModelMaturityFactor() * 100.0;
            sendChat(Component.literal("[Flipper KI] ").withStyle(GOLD_BOLD)
                    .append(Component.literal("SkyCofl-Training abgeschlossen: ").withStyle(GREEN_BOLD))
                    .append(Component.literal(trainedCount + " Items trainiert | KI-Reife: "
                            + String.format(Locale.US, "%.0f%%", maturityPct)
                            + " (Daten: sky.coflnet.com)").withStyle(AQUA)));
        }
    }

    private boolean fetchAndTrainSingleItem(String itemTag, String displayName) {
        try {
            String encodedTag = URLEncoder.encode(itemTag, StandardCharsets.UTF_8);
            JsonObject analysis = fetchJson(String.format(Locale.ROOT, COFLNET_ANALYSIS_URL, encodedTag));
            JsonObject binInfo = fetchJson(String.format(Locale.ROOT, COFLNET_BIN_URL, encodedTag));

            double medianPrice = extractPositiveDouble(analysis, "median", "medianPrice", "average", "mean");
            double averagePrice = extractPositiveDouble(analysis, "average", "mean", "median");
            double lowestBin = extractPositiveDouble(binInfo, "lowest", "lowestBin", "min");
            double secondBin = extractPositiveDouble(binInfo, "secondLowest", "secondLowestBin");
            double priceStdDev = extractPositiveDouble(analysis, "priceStdDev", "stdDev");
            double coeffVar = extractPositiveDouble(analysis, "priceCoeffVariation", "coeffVariation");
            double medianSellTimeSec = extractPositiveDouble(analysis, "medianSellTime", "averageSellTime");
            int totalSales = (int) Math.round(extractPositiveDouble(analysis, "totalSales", "salesCount", "volume"));
            double salesPerDay = extractPositiveDouble(analysis, "salesPerDay", "dailyVolume");

            if (medianPrice <= 0 && lowestBin > 0) {
                medianPrice = lowestBin;
            }
            if (medianPrice <= 0) {
                return false;
            }
            if (lowestBin <= 0) {
                lowestBin = medianPrice * 0.96;
            }
            if (secondBin <= 0) {
                secondBin = medianPrice;
            }

            double volatility = coeffVar > 0
                    ? coeffVar
                    : (priceStdDev > 0 ? (priceStdDev / medianPrice) : Math.abs(medianPrice - lowestBin) / medianPrice);

            String comparableKey = itemTag.toUpperCase(Locale.ROOT) + "|NONE";
            database.ingestCoflnetTrainingData(
                    comparableKey,
                    itemTag.toUpperCase(Locale.ROOT),
                    "NONE",
                    displayName,
                    lowestBin,
                    secondBin,
                    medianPrice,
                    averagePrice > 0 ? averagePrice : medianPrice,
                    volatility,
                    totalSales,
                    salesPerDay,
                    medianSellTimeSec
            );
            return true;
        } catch (Exception e) {
            LOGGER.debug("Konnte Coflnet-Daten für {} nicht laden: {}", itemTag, e.getMessage());
            return false;
        }
    }

    private JsonObject fetchJson(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(6))
                    .header("User-Agent", "HypixelFlipperMod/1.0 (https://sky.coflnet.com)")
                    .header("Accept", "application/json")
                    .GET()
                    .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().isEmpty()) {
                return null;
            }
            return JsonParser.parseString(resp.body()).getAsJsonObject();
        } catch (Exception e) {
            return null;
        }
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

    private static void sendChat(Component msg) {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null) {
            mc.execute(() -> HypixelChatListener.sendClientMessage(msg));
        }
    }

    public boolean isTrainingInProgress() {
        return trainingInProgress.get();
    }

    public long getLastTrainingEpochMs() {
        return lastTrainingEpochMs;
    }
}
