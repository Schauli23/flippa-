package dev.flipper.hypixelflipper.model;

public class ActiveFlip {
    public enum Status {
        BID_PLACED,
        OWNED,
        SOLD
    }

    public String itemName;
    public String normalizedKey;
    public double buyPrice;
    public double expectedSellPrice;
    public double actualSellPrice;
    public double taxPaid;
    public double netProfit;
    public long boughtAtEpochMs;
    public long soldAtEpochMs;
    public Status status;

    public ActiveFlip() {
    }

    public ActiveFlip(String itemName, String normalizedKey, double buyPrice, double expectedSellPrice, Status status) {
        this.itemName = itemName;
        this.normalizedKey = normalizedKey;
        this.buyPrice = buyPrice;
        this.expectedSellPrice = expectedSellPrice;
        this.boughtAtEpochMs = System.currentTimeMillis();
        this.status = status;
    }

    public double getEstimatedNetProfit(double taxRate) {
        if (expectedSellPrice <= 0) {
            return 0.0;
        }
        double netRevenue = expectedSellPrice * (1.0 - taxRate);
        return netRevenue - buyPrice;
    }

    public void completeSale(double sellPrice, double taxRate) {
        this.actualSellPrice = sellPrice;
        this.taxPaid = sellPrice * taxRate;
        this.netProfit = (sellPrice - this.taxPaid) - this.buyPrice;
        this.soldAtEpochMs = System.currentTimeMillis();
        this.status = Status.SOLD;
    }
}