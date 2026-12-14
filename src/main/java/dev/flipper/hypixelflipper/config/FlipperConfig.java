package dev.flipper.hypixelflipper.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.flipper.hypixelflipper.util.ModStoragePaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public class FlipperConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("HypixelFlipper-Config");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public boolean hudEnabled = true;
    public int hudX = 10;
    public int hudY = 10;
    public float hudScale = 1.0f;
    public float hudBackgroundAlpha = 0.55f;

    public boolean chatNotificationsEnabled = true;
    public double minProfitCoins = 250_000.0;
    public double auctionTaxRate = 0.02;
    public int cacheTtlSeconds = 60;

    public static FlipperConfig load() {
        Path configPath = ModStoragePaths.getModConfigFile();
        if (Files.exists(configPath)) {
            try (Reader reader = Files.newBufferedReader(configPath, StandardCharsets.UTF_8)) {
                FlipperConfig loaded = GSON.fromJson(reader, FlipperConfig.class);
                if (loaded != null) {
                    // Neue Standardwerte ergänzen, falls nach einem Mod-Update neue Felder dazugekommen sind
                    loaded.save();
                    return loaded;
                }
            } catch (Exception e) {
                LOGGER.warn("Konnte Konfiguration unter {} nicht lesen, nutze Standardwerte: {}", configPath, e.getMessage());
            }
        }

        FlipperConfig defaults = new FlipperConfig();
        defaults.save();
        return defaults;
    }

    public void save() {
        Path configPath = ModStoragePaths.getModConfigFile();
        try {
            Files.createDirectories(configPath.getParent());
            Path tempFile = configPath.resolveSibling(configPath.getFileName() + ".tmp");
            try (Writer writer = Files.newBufferedWriter(tempFile, StandardCharsets.UTF_8)) {
                GSON.toJson(this, writer);
            }
            Files.move(tempFile, configPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            LOGGER.warn("Konnte Konfiguration nicht unter {} speichern: {}", configPath, e.getMessage());
        }
    }
}
