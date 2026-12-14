package dev.flipper.hypixelflipper.config;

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

public class FlipperConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("HypixelFlipper-Config");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance()
            .getConfigDir()
            .resolve("hypixelflipper.json");

    public boolean hudEnabled = true;
    public int hudX = 12;
    public int hudY = 12;
    public float hudScale = 1.0f;
    public int hudBackgroundAlpha = 165;
    public boolean showItemTooltips = true;

    public boolean chatNotificationsEnabled = true;
    public double minProfitCoins = 50_000.0;
    public double auctionTaxRate = 0.01;

    public int cacheTtlSeconds = 60;
    public int maxAuctionPagesToFetch = 15;
    public long pageRequestDelayMs = 150L;

    public static FlipperConfig load() {
        if (Files.exists(CONFIG_PATH)) {
            try (Reader reader = Files.newBufferedReader(CONFIG_PATH)) {
                FlipperConfig loaded = GSON.fromJson(reader, FlipperConfig.class);
                if (loaded != null) {
                    loaded.validate();
                    return loaded;
                }
            } catch (Exception e) {
                LOGGER.error("Fehler beim Laden der Config, verwende Standardwerte.", e);
            }
        }
        FlipperConfig defaults = new FlipperConfig();
        defaults.save();
        return defaults;
    }

    public void save() {
        validate();
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            try (Writer writer = Files.newBufferedWriter(CONFIG_PATH)) {
                GSON.toJson(this, writer);
            }
        } catch (IOException e) {
            LOGGER.error("Konnte Config nicht speichern: {}", CONFIG_PATH, e);
        }
    }

    private void validate() {
        this.hudScale = Math.max(0.5f, Math.min(3.0f, this.hudScale));
        this.hudBackgroundAlpha = Math.max(0, Math.min(255, this.hudBackgroundAlpha));
        this.cacheTtlSeconds = Math.max(15, this.cacheTtlSeconds);
        this.maxAuctionPagesToFetch = Math.max(1, Math.min(60, this.maxAuctionPagesToFetch));
        this.pageRequestDelayMs = Math.max(50L, this.pageRequestDelayMs);
        this.auctionTaxRate = Math.max(0.0, Math.min(0.10, this.auctionTaxRate));
    }
}