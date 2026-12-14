package dev.flipper.hypixelflipper.model;

public record PriceStats(
        String normalizedName,
        double medianPrice,
        double lowestBinPrice,
        int sampleCount,
        String source,
        long updatedAtMs
) {
}