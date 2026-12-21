package paisamatch;

import java.time.LocalDate;

/** The three kinds of rows the engine reconciles. Money is whole paise. */
public final class Rows {
    private Rows() {}

    public enum GatewayType { PAYMENT, REFUND }

    /** The merchant's own record of a captured order and the payment that paid it. */
    public record Order(String orderId, String paymentId, long amount) {
        public String ref() { return "order:" + orderId; }
    }

    /**
     * One line of the gateway settlement report. A payment credits amount - fee - tax; a refund debits its amount
     * and names the original payment in paymentId. Payments are identified by entityId alone.
     */
    public record GatewayRow(String entityId, GatewayType type, long debit, long credit, long amount, long fee, long tax,
                             String settlementId, String utr, LocalDate settledAt, String paymentId) {
        public String ref() { return "gateway:" + entityId; }
        public long money() { return credit - debit; }
    }

    /** A credit on the bank statement. The UTR may be blank. */
    public record BankCredit(LocalDate date, String utr, long credit) {
        public String ref() { return "bank:" + (utr.isEmpty() ? date + "/" + credit : utr); }
    }

    /** Fee and GST on the fee, as configured. Both round half up to the paisa. */
    public record Rates(int feeBasisPoints, int gstPercent) {
        public long fee(long amount) { return Math.floorDiv(Math.multiplyExact(amount, (long) feeBasisPoints) + 5_000, 10_000L); }
        public long gst(long fee) { return Math.floorDiv(Math.multiplyExact(fee, (long) gstPercent) + 50, 100L); }
    }
}
