package dev.flipper.hypixelflipper.util;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

public final class SkyBlockItemNbtParser {

    private static final Set<String> ULTIMATE_ENCHANTS = Set.of(
            "ultimate_legion", "ultimate_wisdom", "ultimate_last_stand",
            "ultimate_soul_eater", "ultimate_chimera", "ultimate_fatal_tempo",
            "ultimate_duplex", "ultimate_inferno", "ultimate_swarm",
            "ultimate_rend", "ultimate_habanero_tactics", "ultimate_refrigerate",
            "ultimate_bobbin_time", "ultimate_flash", "ultimate_wise",
            "ultimate_no_pain_no_gain", "ultimate_jerry", "ultimate_bank",
            "ultimate_combo", "ultimate_one_for_all"
    );

    private static final Set<String> HIGH_VALUE_REFORGES = Set.of(
            "ancient", "withered", "fabled", "necrotic", "loving", "renowned",
            "submerged", "spiritual", "precise", "giant", "jaded", "auspicious",
            "bountiful", "strengthened", "waxed", "fortified", "blooded",
            "glistening", "festive", "mossy", "suspicious", "toil", "moil", "blessed"
    );

    private static final Set<String> SPECIAL_LEVEL5_ENCHANTS = Set.of(
            "pristine", "overload", "vicious", "first_strike", "triple_strike",
            "lethality", "syphon", "life_steal", "prosecute", "execute",
            "titan_killer", "giant_killer", "thunderlord", "venomous"
    );

    private static final Pattern LORE_ULTIMATE_PATTERN = Pattern.compile(
            "(Legion|Wisdom|Last Stand|Soul Eater|Chimera|Fatal Tempo|Duplex|Inferno|Swarm|Rend|Habanero Tactics|Refrigerate|Bobbin' Time|Flash|Ultimate Wise|No Pain No Gain|Ultimate Jerry|Bank|Combo|One For All)\\s+(I|II|III|IV|V|1|2|3|4|5)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private SkyBlockItemNbtParser() {}

    public static Optional<ParsedSkyBlockItem> parse(String base64ItemBytes) {
        if (base64ItemBytes == null || base64ItemBytes.isEmpty()) {
            return Optional.empty();
        }
        try {
            byte[] compressed = Base64.getDecoder().decode(base64ItemBytes);
            try (DataInputStream in = new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(compressed)))) {
                byte rootType = in.readByte();
                if (rootType != 10) {
                    return Optional.empty();
                }
                in.readUTF();
                ExtractionContext ctx = new ExtractionContext();
                readCompound(in, "", ctx);

                if (ctx.skyblockId.isEmpty() && ctx.displayName.isEmpty()) {
                    return Optional.empty();
                }

                String ultKey = "NONE";
                String ultLabel = "";
                if (!ctx.ultimateEnchantKey.isEmpty() && ctx.ultimateEnchantLevel > 0) {
                    ultKey = ctx.ultimateEnchantKey.toUpperCase(Locale.ROOT) + "_" + ctx.ultimateEnchantLevel;
                    ultLabel = formatUltimateLabel(ctx.ultimateEnchantKey, ctx.ultimateEnchantLevel);
                }

                int totalStars = Math.max(ctx.upgradeLevel, ctx.dungeonItemLevel);
                if (totalStars <= 0 && !ctx.displayName.isEmpty()) {
                    totalStars = countStarsFromDisplayName(ctx.displayName);
                }

                ModifierProfile modifiers = new ModifierProfile(
                        ctx.reforge.toLowerCase(Locale.ROOT).trim(),
                        ctx.rarityUpgrades > 0,
                        Math.min(10, Math.max(0, totalStars)),
                        Math.min(15, Math.max(0, ctx.hotPotatoCount)),
                        Math.min(8, ctx.highTierNormalEnchants),
                        ctx.artOfWarCount > 0,
                        ctx.ethermerge > 0,
                        Math.min(5, ctx.gemstoneCount),
                        Math.min(20, ctx.attributeLevelSum)
                );

                return Optional.of(new ParsedSkyBlockItem(
                        ctx.skyblockId.toUpperCase(Locale.ROOT),
                        ctx.itemUuid,
                        ultKey,
                        ultLabel,
                        stripFormatting(ctx.displayName),
                        modifiers
                ));
            }
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public static ModifierProfile parseModifiersFromNameAndLoreFallback(
            String rawName,
            String rawLore,
            String detectedReforge
    ) {
        String cleanName = stripFormatting(rawName);
        String cleanLore = stripFormatting(rawLore).toLowerCase(Locale.ROOT);

        int stars = countStarsFromDisplayName(cleanName);
        boolean recomb = cleanLore.contains("rarity upgraded") || cleanLore.contains("recombobulated");
        int hpb = cleanLore.contains("hot potato") ? 10 : 0;
        int highEnch = (cleanLore.contains(" vi") || cleanLore.contains(" vii")) ? 1 : 0;
        boolean artOfWar = cleanLore.contains("art of war");
        boolean etherwarp = cleanLore.contains("ether transmission") || cleanLore.contains("etherwarp");

        return new ModifierProfile(
                detectedReforge != null ? detectedReforge.toLowerCase(Locale.ROOT) : "",
                recomb,
                stars,
                hpb,
                highEnch,
                artOfWar,
                etherwarp,
                0,
                0
        );
    }

    public static String extractUltimateFromLore(String rawLore) {
        if (rawLore == null || rawLore.isEmpty()) {
            return "NONE";
        }
        String cleanLore = stripFormatting(rawLore);
        Matcher m = LORE_ULTIMATE_PATTERN.matcher(cleanLore);
        if (m.find()) {
            String rawName = m.group(1).toLowerCase(Locale.ROOT).trim();
            int level = parseRomanOrInt(m.group(2));
            String key = switch (rawName) {
                case "ultimate wise" -> "ULTIMATE_WISE";
                case "ultimate jerry" -> "ULTIMATE_JERRY";
                case "no pain no gain" -> "ULTIMATE_NO_PAIN_NO_GAIN";
                case "one for all" -> "ULTIMATE_ONE_FOR_ALL";
                case "bobbin' time" -> "ULTIMATE_BOBBIN_TIME";
                default -> "ULTIMATE_" + rawName.replace(' ', '_').toUpperCase(Locale.ROOT);
            };
            return key + "_" + level;
        }
        return "NONE";
    }

    public static String formatUltimateKeyToLabel(String ultKey) {
        if (ultKey == null || ultKey.isEmpty() || "NONE".equals(ultKey)) {
            return "";
        }
        int lastUnderscore = ultKey.lastIndexOf('_');
        if (lastUnderscore <= 0) {
            return ultKey;
        }
        String base = ultKey.substring(0, lastUnderscore).toLowerCase(Locale.ROOT);
        int level = 1;
        try {
            level = Integer.parseInt(ultKey.substring(lastUnderscore + 1));
        } catch (NumberFormatException ignored) {}
        return formatUltimateLabel(base, level);
    }

    private static int countStarsFromDisplayName(String name) {
        if (name == null || name.isEmpty()) return 0;
        int normalStars = 0;
        int masterStars = 0;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '✪') normalStars++;
            else if (c == '➊') masterStars = Math.max(masterStars, 1);
            else if (c == '➋') masterStars = Math.max(masterStars, 2);
            else if (c == '➌') masterStars = Math.max(masterStars, 3);
            else if (c == '➍') masterStars = Math.max(masterStars, 4);
            else if (c == '➎') masterStars = Math.max(masterStars, 5);
        }
        return Math.min(10, normalStars + masterStars);
    }

    private static void readCompound(DataInputStream in, String path, ExtractionContext ctx) throws IOException {
        while (true) {
            byte tagType;
            try {
                tagType = in.readByte();
            } catch (EOFException eof) {
                break;
            }
            if (tagType == 0) {
                break;
            }
            String name = in.readUTF();
            String childPath = path.isEmpty() ? name : (path + "." + name);
            readPayload(in, tagType, name, childPath, ctx);
        }
    }

    private static void readPayload(
            DataInputStream in,
            byte tagType,
            String tagName,
            String path,
            ExtractionContext ctx
    ) throws IOException {
        switch (tagType) {
            case 1 -> {
                byte val = in.readByte();
                if (path.endsWith("ExtraAttributes.ethermerge")) {
                    ctx.ethermerge = val;
                }
            }
            case 2 -> in.readShort();
            case 3 -> {
                int val = in.readInt();
                if (path.endsWith("ExtraAttributes.enchantments." + tagName)) {
                    String lower = tagName.toLowerCase(Locale.ROOT);
                    if (ULTIMATE_ENCHANTS.contains(lower)) {
                        ctx.ultimateEnchantKey = lower;
                        ctx.ultimateEnchantLevel = val;
                    } else if (val >= 6 || (val == 5 && SPECIAL_LEVEL5_ENCHANTS.contains(lower))) {
                        ctx.highTierNormalEnchants++;
                    }
                } else if (path.endsWith("ExtraAttributes.attributes." + tagName)) {
                    ctx.attributeLevelSum += Math.max(0, val);
                } else if (path.endsWith("ExtraAttributes.rarity_upgrades")) {
                    ctx.rarityUpgrades = val;
                } else if (path.endsWith("ExtraAttributes.upgrade_level")) {
                    ctx.upgradeLevel = val;
                } else if (path.endsWith("ExtraAttributes.dungeon_item_level")) {
                    ctx.dungeonItemLevel = val;
                } else if (path.endsWith("ExtraAttributes.hot_potato_count")) {
                    ctx.hotPotatoCount = val;
                } else if (path.endsWith("ExtraAttributes.art_of_war_count")) {
                    ctx.artOfWarCount = val;
                } else if (path.endsWith("ExtraAttributes.ethermerge")) {
                    ctx.ethermerge = val;
                }
            }
            case 4 -> in.readLong();
            case 5 -> in.readFloat();
            case 6 -> in.readDouble();
            case 7 -> {
                int len = in.readInt();
                skipFully(in, len);
            }
            case 8 -> {
                String val = in.readUTF();
                if (path.endsWith("ExtraAttributes.id")) {
                    ctx.skyblockId = val;
                } else if (path.endsWith("ExtraAttributes.uuid")) {
                    ctx.itemUuid = val;
                } else if (path.endsWith("ExtraAttributes.modifier")) {
                    ctx.reforge = val;
                } else if (path.contains("ExtraAttributes.gems.") && !tagName.equals("unlocked_slots")) {
                    if (!val.isEmpty() && !"NONE".equalsIgnoreCase(val)) {
                        ctx.gemstoneCount++;
                    }
                } else if (path.endsWith("tag.display.Name") && ctx.displayName.isEmpty()) {
                    ctx.displayName = val;
                }
            }
            case 9 -> {
                byte elemType = in.readByte();
                int len = in.readInt();
                for (int i = 0; i < len; i++) {
                    readPayload(in, elemType, String.valueOf(i), path + "[" + i + "]", ctx);
                }
            }
            case 10 -> readCompound(in, path, ctx);
            case 11 -> {
                int len = in.readInt();
                skipFully(in, len * 4L);
            }
            case 12 -> {
                int len = in.readInt();
                skipFully(in, len * 8L);
            }
            default -> throw new IOException("Unbekannter NBT-Tag-Typ: " + tagType);
        }
    }

    private static void skipFully(DataInputStream in, long bytesToSkip) throws IOException {
        long remaining = bytesToSkip;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() == -1) {
                    throw new EOFException("Unerwartetes Ende im NBT-Stream");
                }
                remaining--;
            } else {
                remaining -= skipped;
            }
        }
    }

    private static String formatUltimateLabel(String rawKey, int level) {
        String clean = rawKey.toLowerCase(Locale.ROOT);
        if (!clean.equals("ultimate_wise") && !clean.equals("ultimate_jerry") && clean.startsWith("ultimate_")) {
            clean = clean.substring("ultimate_".length());
        }
        String[] parts = clean.split("_");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        sb.append(' ').append(toRoman(level));
        return sb.toString();
    }

    private static String toRoman(int level) {
        return switch (level) {
            case 1 -> "I";
            case 2 -> "II";
            case 3 -> "III";
            case 4 -> "IV";
            case 5 -> "V";
            default -> String.valueOf(level);
        };
    }

    private static int parseRomanOrInt(String token) {
        return switch (token.toUpperCase(Locale.ROOT)) {
            case "I", "1" -> 1;
            case "II", "2" -> 2;
            case "III", "3" -> 3;
            case "IV", "4" -> 4;
            case "V", "5" -> 5;
            default -> 1;
        };
    }

    private static String stripFormatting(String s) {
        return s == null ? "" : s.replaceAll("§[0-9a-fk-orA-FK-OR]", "").trim();
    }

    private static class ExtractionContext {
        String skyblockId = "";
        String itemUuid = "";
        String reforge = "";
        int rarityUpgrades = 0;
        int upgradeLevel = 0;
        int dungeonItemLevel = 0;
        int hotPotatoCount = 0;
        int highTierNormalEnchants = 0;
        int artOfWarCount = 0;
        int ethermerge = 0;
        int gemstoneCount = 0;
        int attributeLevelSum = 0;
        String ultimateEnchantKey = "";
        int ultimateEnchantLevel = 0;
        String displayName = "";
    }

    public record ModifierProfile(
            String reforge,
            boolean recombobulated,
            int stars,
            int hotPotatoCount,
            int highTierNormalEnchants,
            boolean artOfWar,
            boolean etherwarp,
            int gemstoneCount,
            int attributeLevelSum
    ) {
        public static ModifierProfile empty() {
            return new ModifierProfile("", false, 0, 0, 0, false, false, 0, 0);
        }

        public double computeSoftCoinValue(double referenceBasePrice) {
            if (referenceBasePrice <= 0) {
                return 0.0;
            }
            double tierScale = Math.min(1.0, Math.max(0.20, referenceBasePrice / 10_000_000.0));
            double rawSoftValue = 0.0;

            if (recombobulated) {
                rawSoftValue += 1_850_000.0 * tierScale;
            }
            if (stars > 0) {
                int normalStars = Math.min(5, stars);
                int masterStars = Math.max(0, stars - 5);
                rawSoftValue += (normalStars * 220_000.0 * tierScale) + (masterStars * 1_450_000.0);
            }
            if (hotPotatoCount > 0) {
                int normalHpb = Math.min(10, hotPotatoCount);
                int fumingHpb = Math.max(0, hotPotatoCount - 10);
                rawSoftValue += (normalHpb * 40_000.0 * tierScale) + (fumingHpb * 220_000.0 * tierScale);
            }
            if (reforge != null && !reforge.isEmpty()) {
                if (HIGH_VALUE_REFORGES.contains(reforge)) {
                    rawSoftValue += 450_000.0 * tierScale;
                } else {
                    rawSoftValue += 120_000.0 * tierScale;
                }
            }
            if (highTierNormalEnchants > 0) {
                rawSoftValue += Math.min(5, highTierNormalEnchants) * 260_000.0 * tierScale;
            }
            if (artOfWar) {
                rawSoftValue += 900_000.0 * tierScale;
            }
            if (etherwarp) {
                rawSoftValue += 2_200_000.0 * tierScale;
            }
            if (gemstoneCount > 0) {
                rawSoftValue += Math.min(4, gemstoneCount) * 350_000.0 * tierScale;
            }
            if (attributeLevelSum > 0) {
                rawSoftValue += Math.min(14, attributeLevelSum) * 250_000.0 * tierScale;
            }

            double maxAllowedPremium = referenceBasePrice * 0.30;
            return Math.min(rawSoftValue, maxAllowedPremium);
        }

        public String toCompactSummary() {
            List<String> parts = new ArrayList<>();
            if (recombobulated) parts.add("Recomb");
            if (stars > 0) parts.add(stars + "✪");
            if (reforge != null && !reforge.isEmpty()) {
                parts.add(Character.toUpperCase(reforge.charAt(0)) + reforge.substring(1));
            }
            if (hotPotatoCount > 0) parts.add(hotPotatoCount + " HPB");
            if (highTierNormalEnchants > 0) parts.add(highTierNormalEnchants + "x T6+");
            if (artOfWar) parts.add("AoW");
            if (etherwarp) parts.add("Etherwarp");
            if (gemstoneCount > 0) parts.add(gemstoneCount + " Gems");
            if (attributeLevelSum > 0) parts.add("Attr Lv." + attributeLevelSum);
            return parts.isEmpty() ? "Clean (Keine Upgrades)" : String.join(", ", parts);
        }
    }

    public record ParsedSkyBlockItem(
            String skyblockId,
            String itemUuid,
            String ultimateEnchantKey,
            String ultimateEnchantLabel,
            String displayName,
            ModifierProfile modifiers
    ) {}
}
