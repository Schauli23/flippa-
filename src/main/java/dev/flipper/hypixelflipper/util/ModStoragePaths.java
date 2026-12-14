package dev.flipper.hypixelflipper.util;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModOrigin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Optional;

public final class ModStoragePaths {
    private static final Logger LOGGER = LoggerFactory.getLogger("HypixelFlipper-Paths");
    private static final String MOD_ID = "hypixelflipper";

    private static volatile Path cachedConfigDir;
    private static volatile boolean migrationChecked = false;

    private ModStoragePaths() {}

    /**
     * Ermittelt den 'config'-Ordner im Ober-Ordner der aktuellen Mod-JAR
     * (z.B. <Ober-Ordner>/mods/hypixelflipper.jar -> <Ober-Ordner>/config).
     */
    public static Path getConfigDir() {
        Path dir = cachedConfigDir;
        if (dir == null) {
            synchronized (ModStoragePaths.class) {
                dir = cachedConfigDir;
                if (dir == null) {
                    dir = resolveParentFolderConfigDir();
                    cachedConfigDir = dir;
                }
            }
        }
        ensureDirectoryAndMigrateOnce(dir);
        return dir;
    }

    public static Path getModConfigFile() {
        return getConfigDir().resolve("hypixelflipper.json");
    }

    public static Path getAiDatabaseFile() {
        return getConfigDir().resolve("hypixelflipper_ai_database.json");
    }

    public static Path getAiDatabaseBackupFile() {
        return getConfigDir().resolve("hypixelflipper_ai_database.backup.json");
    }

    public static Path getPortableExportFile() {
        return getConfigDir().resolve("hypixelflipper_db_export.json");
    }

    public static Path getDropImportFile() {
        return getConfigDir().resolve("hypixelflipper_db_import.json");
    }

    public static Path getExportArchiveDir() {
        return getConfigDir().resolve("flipper_db_exports");
    }

    public static Path getCsvExportDir() {
        return getConfigDir();
    }

    public static String getShortDisplayPath() {
        Path dir = getConfigDir();
        Path parent = dir.getParent();
        if (parent != null && parent.getFileName() != null) {
            return parent.getFileName() + "/config";
        }
        return dir.toString();
    }

    private static Path resolveParentFolderConfigDir() {
        try {
            Optional<ModContainer> containerOpt = FabricLoader.getInstance().getModContainer(MOD_ID);
            if (containerOpt.isPresent()) {
                ModOrigin origin = containerOpt.get().getOrigin();
                if (origin.getKind() == ModOrigin.Kind.PATH && !origin.getPaths().isEmpty()) {
                    Path modLocation = origin.getPaths().get(0).toAbsolutePath().normalize();

                    // Nur im echten Mod-Betrieb (.jar Datei), nicht bei IDE-Klassenordnern
                    if (Files.isRegularFile(modLocation)) {
                        Path directFolder = modLocation.getParent();
                        if (directFolder != null) {
                            // Falls die Mod in .../mods/ oder .../mods/<version>/ liegt -> Ober-Ordner von 'mods' nehmen
                            Path cursor = directFolder;
                            for (int depth = 0; depth < 3 && cursor != null; depth++) {
                                Path folderName = cursor.getFileName();
                                if (folderName != null && "mods".equalsIgnoreCase(folderName.toString())) {
                                    Path upperFolder = cursor.getParent();
                                    if (upperFolder != null) {
                                        Path targetConfig = upperFolder.resolve("config").toAbsolutePath().normalize();
                                        LOGGER.info("Mod-Pfad erkannt ({}) -> Nutze Config-Ordner im Ober-Ordner: {}",
                                                modLocation.getFileName(), targetConfig);
                                        return targetConfig;
                                    }
                                }
                                cursor = cursor.getParent();
                            }

                            // Falls die Mod in einem eigenen Unterordner liegt -> dessen Ober-Ordner + /config
                            Path upperFolder = directFolder.getParent();
                            if (upperFolder != null) {
                                Path targetConfig = upperFolder.resolve("config").toAbsolutePath().normalize();
                                LOGGER.info("Nutze Config-Ordner im Ober-Ordner: {}", targetConfig);
                                return targetConfig;
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Konnte Ober-Ordner der Mod nicht ermitteln, nutze Standard-Config: {}", e.getMessage());
        }

        return FabricLoader.getInstance().getConfigDir().toAbsolutePath().normalize();
    }

    private static void ensureDirectoryAndMigrateOnce(Path targetConfigDir) {
        try {
            Files.createDirectories(targetConfigDir);
        } catch (IOException e) {
            LOGGER.warn("Konnte Config-Ordner {} nicht erstellen: {}", targetConfigDir, e.getMessage());
            return;
        }

        if (migrationChecked) {
            return;
        }
        synchronized (ModStoragePaths.class) {
            if (migrationChecked) {
                return;
            }
            migrationChecked = true;

            try {
                Path defaultFabricConfig = FabricLoader.getInstance().getConfigDir().toAbsolutePath().normalize();
                if (!defaultFabricConfig.equals(targetConfigDir) && Files.isDirectory(defaultFabricConfig)) {
                    List<String> filesToMigrate = List.of(
                            "hypixelflipper.json",
                            "hypixelflipper_ai_database.json",
                            "hypixelflipper_ai_database.backup.json",
                            "hypixelflipper_db_export.json"
                    );
                    for (String fileName : filesToMigrate) {
                        Path legacyFile = defaultFabricConfig.resolve(fileName);
                        Path newFile = targetConfigDir.resolve(fileName);
                        if (Files.exists(legacyFile) && !Files.exists(newFile)) {
                            Files.copy(legacyFile, newFile, StandardCopyOption.COPY_ATTRIBUTES);
                            LOGGER.info("Bestehende Datei nach {} migriert: {}", targetConfigDir, fileName);
                        }
                    }
                }
            } catch (Exception e) {
                LOGGER.debug("Migration aus Standard-Config übersprungen: {}", e.getMessage());
            }
        }
    }
}
