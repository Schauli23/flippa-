package dev.flipper.hypixelflipper.service;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Berechnet erwartbare Marktschwankungen und Liquiditätsrisiken anhand von:
 * 1. Realem Tag-Nacht-Zyklus (Prime-Time vs. Nacht-Liquidität & Wochenende)
 * 2. Exaktem Hypixel-SkyBlock-Kalender (Dark Auction, Jacob's Contest, Spooky, Jerry, Zoo)
 * 3. Aktivem SkyBlock-Mayor (Diana, Paul, Aatrox, Cole, Marina, Derpy, Jerry, Scorpius)
 * 4. Ungewöhnlichen Angebots-/Volumen-Schocks (z. B. nach Updates oder Fire Sales)
 */
public final class MarketCycleAndRiskAnalyzer {

    // Offizieller Startzeitpunkt von Hypixel SkyBlock (11. Juni 2019, 17:55:00 UTC)
    private static final long SKYBLOCK_EPOCH_MS = 1_560_275_700_000L;
    private static final long SB_DAY_MS = 1_200_000L;          // 20 Real-Minuten
    private static final long SB_MONTH_MS = SB_DAY_MS * 31L;   // 10h 20m
    private static final long SB_YEAR_MS = SB_MONTH_MS * 12L;  // 124 Stunden

    private MarketCycleAndRiskAnalyzer() {}

    public static CycleRiskAssessment analyzeCycleAndEventRisk(
            String skyblockId,
            String displayName,
            String category,
            String activeMayor,
            int activeListings,
            double historicalDailyVolume,
            double priceVolatility
    ) {
        long nowMs = System.currentTimeMillis();
        ZonedDateTime utcNow = Instant.ofEpochMilli(nowMs).atZone(ZoneOffset.UTC);

        String idUpper = skyblockId != null ? skyblockId.toUpperCase(Locale.ROOT) : "";
        String nameUpper = displayName != null ? displayName.toUpperCase(Locale.ROOT) : "";
        String combined = idUpper + " " + nameUpper;

        List<String> riskFactors = new ArrayList<>();

        // 1. Realer Tag-Nacht-Zyklus (Liquiditäts- & Über-Nacht-Risiko)
        int utcHour = utcNow.getHour();
        DayOfWeek dayOfWeek = utcNow.getDayOfWeek();
        boolean isWeekend = (dayOfWeek == DayOfWeek.FRIDAY && utcHour >= 17)
                || dayOfWeek == DayOfWeek.SATURDAY
                || (dayOfWeek == DayOfWeek.SUNDAY && utcHour <= 22);

        double diurnalRisk;
        double expectedHoldHours;
        if (utcHour >= 14 && utcHour <= 22) {
            // EU + NA Prime Time: höchste Spielerzahl, schneller Abverkauf
            diurnalRisk = 0.08;
            expectedHoldHours = 1.5;
        } else if ((utcHour >= 10 && utcHour < 14) || utcHour == 23 || utcHour == 0) {
            // Übergangszeit
            diurnalRisk = 0.22;
            expectedHoldHours = 3.0;
        } else {
            // Tiefe Nacht (01:00–09:59 UTC): weniger Käufer online, höheres Undercut-Risiko bis zum Morgen
            diurnalRisk = 0.45;
            expectedHoldHours = 6.5;
            riskFactors.add("Nacht-Zyklus (geringere Käufer-Liquidität)");
        }

        if (isWeekend && isFarmableSupplyItem(combined, category)) {
            diurnalRisk = Math.min(1.0, diurnalRisk + 0.12);
            riskFactors.add("Wochenend-Angebotsdruck");
        }

        // 2. Hypixel-SkyBlock-Kalender & Wiederkehrende Ingame-Events
        long sbElapsed = Math.max(0L, nowMs - SKYBLOCK_EPOCH_MS);
        long sbTimeInYear = sbElapsed % SB_YEAR_MS;
        int sbMonth = (int) (sbTimeInYear / SB_MONTH_MS) + 1; // 1..12
        long sbTimeInMonth = sbTimeInYear % SB_MONTH_MS;
        int sbDay = (int) (sbTimeInMonth / SB_DAY_MS) + 1;     // 1..31

        double eventRisk = 0.0;

        // Stündliche Dark Auction (immer zur Minute :55 realer Zeit; Fenster :42 bis :08)
        int realMinute = utcNow.getMinute();
        boolean nearDarkAuction = (realMinute >= 42 || realMinute <= 8);
        if (nearDarkAuction && isDarkAuctionItem(combined)) {
            eventRisk = Math.max(eventRisk, 0.55);
            riskFactors.add("Dark Auction Zeitfenster (:55)");
        }

        // Jacob's Farming Contest (alle 3 SkyBlock-Tage = 60 Real-Minuten; aktiv für 20 Real-Minuten)
        long sbTotalDays = sbElapsed / SB_DAY_MS;
        long mod3Days = sbTotalDays % 3L;
        if ((mod3Days == 0L || mod3Days == 2L) && isFarmingItem(combined)) {
            eventRisk = Math.max(eventRisk, mod3Days == 0L ? 0.38 : 0.24);
            riskFactors.add("Jacob's Farming Contest");
        }

        // Spooky Festival (Autumn: Monat 8, Tage 26–31 inkl. Vorlauf)
        if (sbMonth == 8 && sbDay >= 25 && isSpookyItem(combined)) {
            eventRisk = Math.max(eventRisk, 0.50);
            riskFactors.add("Spooky Festival");
        }

        // Season of Jerry & New Year Cake (Late Winter: Monat 12, Tage 22–31)
        if (sbMonth == 12 && sbDay >= 22 && isWinterEventItem(combined)) {
            eventRisk = Math.max(eventRisk, 0.45);
            riskFactors.add("Season of Jerry / Neujahr");
        }

        // Traveling Zoo (Monat 4 & Monat 10, Tage 1–3)
        if ((sbMonth == 4 || sbMonth == 10) && sbDay <= 3 && isPetRelatedItem(combined)) {
            eventRisk = Math.max(eventRisk, 0.35);
            riskFactors.add("Traveling Zoo (Oringo)");
        }

        // 3. Aktiver Hypixel-Mayor
        double mayorRisk = 0.0;
        String mayorNorm = activeMayor != null ? activeMayor.toUpperCase(Locale.ROOT).trim() : "";
        if (!mayorNorm.isEmpty()) {
            switch (mayorNorm) {
                case "DIANA" -> {
                    if (isDianaMythologicalItem(combined)) {
                        mayorRisk = 0.55;
                        riskFactors.add("Mayor Diana (Mythological-Schwankung)");
                    }
                }
                case "PAUL" -> {
                    if (isDungeonItem(combined, category)) {
                        mayorRisk = 0.36;
                        riskFactors.add("Mayor Paul (höheres Dungeon-Angebot)");
                    }
                }
                case "AATROX" -> {
                    if (isSlayerItem(combined)) {
                        mayorRisk = 0.36;
                        riskFactors.add("Mayor Aatrox (höheres Slayer-Angebot)");
                    }
                }
                case "COLE" -> {
                    if (isMiningItem(combined)) {
                        mayorRisk = 0.35;
                        riskFactors.add("Mayor Cole (Mining-Fiesta-Schwankung)");
                    }
                }
                case "MARINA" -> {
                    if (isFishingItem(combined)) {
                        mayorRisk = 0.35;
                        riskFactors.add("Mayor Marina (Fishing-Festival-Schwankung)");
                    }
                }
                case "SCORPIUS" -> {
                    if (isDarkAuctionItem(combined)) {
                        mayorRisk = 0.50;
                        riskFactors.add("Mayor Scorpius (Darker Auctions)");
                    }
                }
                case "DERPY" -> {
                    mayorRisk = 0.42;
                    riskFactors.add("Mayor Derpy (4x AH-Steuern & langsamer Markt)");
                    expectedHoldHours *= 1.45;
                }
                case "JERRY" -> {
                    mayorRisk = 0.25;
                    riskFactors.add("Mayor Jerry (Perkpocalypse-Volatilität)");
                }
                default -> {}
            }
        }

        // 4. Ungewöhnlicher Angebots-/Volumen-Schock (z. B. Patch-Notes / Fire Sale)
        double shockRisk = 0.0;
        if (historicalDailyVolume > 0.5) {
            double supplySurgeRatio = activeListings / Math.max(2.0, historicalDailyVolume);
            if (supplySurgeRatio > 2.4) {
                shockRisk = Math.min(0.65, (supplySurgeRatio - 2.4) * 0.22);
                riskFactors.add(String.format(Locale.US, "Angebots-Schock (%.1fx Normalvolumen)", supplySurgeRatio));
            }
        }
        if (priceVolatility > 0.24) {
            shockRisk = Math.max(shockRisk, Math.min(0.55, (priceVolatility - 0.24) * 1.6));
        }

        // Gesamtrisiko gewichtet kombinieren [0.0 .. 1.0]
        double combinedRisk = clamp(
                (diurnalRisk * 0.28)
                        + (eventRisk * 0.30)
                        + (mayorRisk * 0.25)
                        + (shockRisk * 0.17),
                0.0,
                1.0
        );

        // Zusätzlicher Sicherheits-Puffer auf den Verkaufspreis [0.0% .. 6.5%]
        double recommendedTargetHaircut = clamp(combinedRisk * 0.065, 0.0, 0.065);

        String summary = riskFactors.isEmpty()
                ? "Normaler Marktzyklus (Geringes Event-Risiko)"
                : String.join(", ", riskFactors);

        return new CycleRiskAssessment(
                diurnalRisk,
                eventRisk,
                mayorRisk,
                shockRisk,
                combinedRisk,
                recommendedTargetHaircut,
                expectedHoldHours,
                summary
        );
    }

    private static boolean isFarmableSupplyItem(String s, String category) {
        return "DUNGEON".equals(category)
                || isDungeonItem(s, category)
                || isSlayerItem(s)
                || isMiningItem(s);
    }

    private static boolean isDarkAuctionItem(String s) {
        return s.contains("MIDAS") || s.contains("SPIRIT_MASK") || s.contains("ENDER_ARTIFACT")
                || s.contains("WITHER_ARTIFACT") || s.contains("FLOWER_MINION") || s.contains("HEGEMONY")
                || s.contains("PLASMA_NUCLEUS") || s.contains("SHARPNESS_7") || s.contains("PROTECTION_7")
                || s.contains("GROWTH_7") || s.contains("POWER_7") || s.contains("NETHER_ARTIFACT");
    }

    private static boolean isFarmingItem(String s) {
        return s.contains("FERMENTO") || s.contains("SQUASH") || s.contains("CROPIE")
                || s.contains("MELON_") || s.contains("THEORETICAL_HOE") || s.contains("COCO_CHOPPER")
                || s.contains("PUMPKIN_DICER") || s.contains("MELON_DICER") || s.contains("FUNGI_CUTTER")
                || s.contains("CACTUS_KNIFE") || s.contains("RANCHER") || s.contains("LOTUS_");
    }

    private static boolean isSpookyItem(String s) {
        return s.contains("BAT_PERSON") || s.contains("SPOOKY") || s.contains("CANDY")
                || s.contains("WEREWOLF") || s.contains("SOUL_WHIP") || s.contains("PHANTOM_ROD");
    }

    private static boolean isWinterEventItem(String s) {
        return s.contains("GLACIAL") || s.contains("YETI") || s.contains("FROZEN_BLAZE")
                || s.contains("SNOW_SUIT") || s.contains("KRAMPUS") || s.contains("NUTCRACKER");
    }

    private static boolean isPetRelatedItem(String s) {
        return s.contains("PET_ITEM") || s.contains("KAT_") || s.contains("TIER_BOOST")
                || s.contains("QUICK_CLAW") || s.contains("MINOS_RELIC") || s.contains("LUCKY_CLOVER");
    }

    private static boolean isDianaMythologicalItem(String s) {
        return s.contains("DAEDALUS") || s.contains("GRIFFIN") || s.contains("CROWN_OF_GREED")
                || s.contains("MINOS") || s.contains("CHIMERA") || s.contains("BEASTMASTER")
                || s.contains("ANTIQUE_REMEDIES") || s.contains("WASHED_UP_SOUVENIR");
    }

    private static boolean isDungeonItem(String s, String category) {
        return "DUNGEON".equals(category)
                || s.contains("NECRON") || s.contains("STORM") || s.contains("GOLDOR")
                || s.contains("MAXOR") || s.contains("SHADOW_ASSASSIN") || s.contains("GIANTS_SWORD")
                || s.contains("HYPERION") || s.contains("VALKYRIE") || s.contains("ASTRAEA")
                || s.contains("SCYLLA") || s.contains("WITHER_") || s.contains("RECOMBOBULATOR")
                || s.contains("LIVID") || s.contains("SPIRIT_SCEPTRE") || s.contains("BONZO");
    }

    private static boolean isSlayerItem(String s) {
        return s.contains("WARDEN") || s.contains("OVERFLUX") || s.contains("PLASMAFLUX")
                || s.contains("JUDGEMENT_CORE") || s.contains("TERMINATOR") || s.contains("JUJU")
                || s.contains("REAPER") || s.contains("ATOMSPLIT") || s.contains("VORPAL")
                || s.contains("GYROKINETIC") || s.contains("RAGNAROCK");
    }

    private static boolean isMiningItem(String s) {
        return s.contains("DIVAN") || s.contains("SORROW") || s.contains("DRILL")
                || s.contains("GAUNTLET") || s.contains("GLOSSY") || s.contains("JADED")
                || s.contains("AUSPICIOUS") || s.contains("TITANIUM_");
    }

    private static boolean isFishingItem(String s) {
        return s.contains("SHARK") || s.contains("ROD_OF_THE_SEA") || s.contains("HELLFIRE_ROD")
                || s.contains("MAGMA_LORD") || s.contains("THUNDER_") || s.contains("SULPHUR_SKITTER");
    }

    private static double clamp(double val, double min, double max) {
        return Math.max(min, Math.min(max, val));
    }

    public record CycleRiskAssessment(
            double diurnalRisk,
            double eventRisk,
            double mayorRisk,
            double shockRisk,
            double totalCycleRisk,
            double recommendedTargetHaircut,
            double expectedHoldHours,
            String riskSummary
    ) {}
}
