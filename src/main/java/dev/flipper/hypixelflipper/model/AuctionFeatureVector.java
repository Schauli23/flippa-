package dev.flipper.hypixelflipper.model;

import dev.flipper.hypixelflipper.service.MarketCycleAndRiskAnalyzer.CycleRiskAssessment;
import dev.flipper.hypixelflipper.util.SkyBlockItemNbtParser.ModifierProfile;

import java.util.Locale;

public record AuctionFeatureVector(
        String auctionUuid,
        String skyblockId,
        String comparableKey,
        String displayName,
        String tier,
        String category,
        String ultimateEnchantKey,
        ModifierProfile modifiers,

        // Normierte Eingabe-Features für das KI-Modell
        double discountRatioFeature,
        double liquidityFeature,
        double sellerDiversityFeature,
        double priceStabilityFeature,
        double modifierPremiumFeature,
        double externalConsensusFeature,
        double recencyConfidenceFeature,
        double priceTrendFeature,
        double cycleAndEventRiskFeature,
        double personalWeightFeature,

        // Trend- & Risiko-Metadaten
        String trendLabel,
        CycleRiskAssessment cycleRisk,

        // Marktwert-Prognose (Basiswert + NBT-Upgrade-Wert)
        double predictedBaseMarketValue,
        double predictedModifierValue,
        double predictedTotalMarketValue,
        int externalSourcesUsed,

        // Kaufpreis, Zielverkaufspreis & exakte Hypixel-AH-Gebühren
        double buyPrice,
        double targetSellPrice,
        FeeBreakdown feeBreakdown,
        double expectedNetProfit,
        double netRoiPercent
) {
    /**
     * Liefert den numerischen 10-dimensionalen Feature-Vektor für das KI-Scoring / Modell-Training.
     */
    public double[] toNumericFeatures() {
        return new double[]{
                discountRatioFeature,
                liquidityFeature,
                sellerDiversityFeature,
                priceStabilityFeature,
                modifierPremiumFeature,
                externalConsensusFeature,
                recencyConfidenceFeature,
                priceTrendFeature,
                cycleAndEventRiskFeature,
                personalWeightFeature
        };
    }

    public static FeeBreakdown calculateHypixelAhFees(double buyPrice, double sellPrice, double configuredMinTaxRate) {
        return calculateHypixelAhFees(buyPrice, sellPrice, configuredMinTaxRate, false);
    }

    /**
     * Berechnet den möglichen Reingewinn inkl. sämtlicher Hypixel-SkyBlock-Auktionshausgebühren:
     * - BIN-Einstellgebühr: 1.0% (<10M), 2.0% (10M–100M), 2.5% (>=100M) (4x unter Mayor Derpy)
     * - Laufzeitgebühr (Standard 12h BIN): 100 bis 1.200 Coins je nach Preisstufe
     * - Abholsteuer (Collection Tax): 1.0% bei Verkaufspreis >= 1.000.000 Coins (4x unter Mayor Derpy)
     */
    public static FeeBreakdown calculateHypixelAhFees(
            double buyPrice,
            double sellPrice,
            double configuredMinTaxRate,
            boolean derpyTaxMultiplierActive
    ) {
        if (sellPrice <= 0) {
            return new FeeBreakdown(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, -buyPrice, -100.0);
        }

        double taxMultiplier = derpyTaxMultiplierActive ? 4.0 : 1.0;

        double listingFeeRate;
        if (sellPrice < 10_000_000.0) {
            listingFeeRate = 0.01;
        } else if (sellPrice < 100_000_000.0) {
            listingFeeRate = 0.02;
        } else {
            listingFeeRate = 0.025;
        }
        double listingFeeCoins = sellPrice * listingFeeRate * taxMultiplier;

        double durationFeeCoins;
        if (sellPrice < 1_000_000.0) {
            durationFeeCoins = 100.0;
        } else if (sellPrice < 10_000_000.0) {
            durationFeeCoins = 300.0;
        } else if (sellPrice < 100_000_000.0) {
            durationFeeCoins = 600.0;
        } else {
            durationFeeCoins = 1_200.0;
        }

        double claimTaxRate = sellPrice >= 1_000_000.0 ? 0.01 : 0.0;
        double claimTaxCoins = sellPrice * claimTaxRate * taxMultiplier;

        double calculatedTotalFees = listingFeeCoins + durationFeeCoins + claimTaxCoins;
        double configuredFloorFees = sellPrice * Math.max(0.0, configuredMinTaxRate);
        double totalFees = Math.max(calculatedTotalFees, configuredFloorFees);

        double netPayoutAfterFees = sellPrice - totalFees;
        double netProfit = netPayoutAfterFees - buyPrice;
        double roiPercent = buyPrice > 0 ? (netProfit / buyPrice) * 100.0 : 0.0;

        return new FeeBreakdown(
                listingFeeCoins,
                durationFeeCoins,
                claimTaxCoins,
                totalFees,
                (totalFees / sellPrice) * 100.0,
                netPayoutAfterFees,
                netProfit,
                roiPercent
        );
    }

    public String toCompactFeatureSummary() {
        return String.format(
                Locale.US,
                "Base: %.2fM | NBT: +%.2fM | Trend: %s | Risiko: %.0f%% | Gebühren: -%.2fM | Netto: %+.2fM",
                predictedBaseMarketValue / 1_000_000.0,
                predictedModifierValue / 1_000_000.0,
                trendLabel,
                cycleAndEventRiskFeature * 100.0,
                feeBreakdown.totalFeesCoins() / 1_000_000.0,
                expectedNetProfit / 1_000_000.0
        );
    }

    public record FeeBreakdown(
            double listingFeeCoins,
            double durationFeeCoins,
            double claimTaxCoins,
            double totalFeesCoins,
            double effectiveFeeRatePercent,
            double netPayoutAfterFees,
            double netProfitCoins,
            double netRoiPercent
    ) {}
}
