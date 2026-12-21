package paisamatch;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import paisamatch.Engine.*;
import paisamatch.Rows.*;

/**
 * Hand-worked cases. A payment of INR 1000.00 is charged fee 20.00 and GST 3.60 and nets 976.40; one of 500.00 nets 488.20.
 * Expected exceptions, their sentences and their differences are written out by hand.
 */
class EngineTest {
    static final Rates RATES = new Rates(200, 18);
    static final LocalDate DAY = LocalDate.of(2026, 3, 1);

    static GatewayRow pay(String id, long amount, String settlement, String utr) {
        long fee = RATES.fee(amount), tax = RATES.gst(fee);
        return payCharged(id, amount, fee, tax, settlement, utr);
    }

    static GatewayRow payCharged(String id, long amount, long fee, long tax, String settlement, String utr) {
        return new GatewayRow(id, GatewayType.PAYMENT, 0, amount - fee - tax, amount, fee, tax, settlement, utr, DAY, id);
    }

    static GatewayRow refund(String id, long amount, String settlement, String payment, String utr) {
        return new GatewayRow(id, GatewayType.REFUND, amount, 0, amount, 0, 0, settlement, utr, DAY, payment);
    }

    static Order order(String payment, long amount) { return new Order("o_" + payment, payment, amount); }

    static BankCredit credit(String utr, long amount) { return new BankCredit(DAY, utr, amount); }

    static Result run(List<Order> o, List<GatewayRow> g, List<BankCredit> b) { return Engine.reconcile(o, g, b, RATES); }

    static Exc ex(Kind kind, long amount, long paymentsDiff, long bankDiff, long feeDiff, String why, String... rows) {
        return new Exc(kind, amount, Arrays.stream(rows).sorted().toList(), why, paymentsDiff, bankDiff, feeDiff);
    }

    static final List<Order> TWO_ORDERS_OF_1000 = List.of(order("p1", 100_000), order("p2", 100_000));

    @SafeVarargs
    static <T> List<T> l(T... items) { return List.of(items); }

    @Test
    void cleanFilesWithAnOrdinaryRefundHaveNothingToReport() {
        Result r = run(l(order("p1", 100_000), order("p2", 50_000)), l(pay("p1", 100_000, "s1", "U1"), pay("p2", 50_000, "s1", "U1"), refund("r1", 10_000, "s1", "p1", "U1")),
                l(credit("U1", 97_640 + 48_820 - 10_000)));
        assertEquals(l(), r.exceptions());
        assertEquals(l(150_000L, 136_460L, 3_540L), r.comparisons().stream().map(Comparison::left).toList());
        assertEquals(l(150_000L, 136_460L, 3_540L), r.comparisons().stream().map(Comparison::right).toList());
        r.comparisons().forEach(c -> assertEquals(0, c.difference()));
    }

    @Test
    void feesAndGstRoundHalfUpToThePaisa() {
        assertEquals(2, RATES.fee(75));  // 1.5
        assertEquals(1, RATES.fee(74));  // 1.48
        assertEquals(1, RATES.gst(5));   // 0.9
        assertEquals(0, RATES.gst(2));   // 0.36
    }

    @Test
    void rightFeeWithWrongGstIsReported() {
        Result r = run(l(order("p1", 100_000)), l(payCharged("p1", 100_000, 2_000, 500, "s1", "U1")), l(credit("U1", 97_500)));
        assertEquals(l(ex(Kind.WRONG_FEE, 140, 0, 0, 140,
                "Payment p1 was charged fee 20.00 and GST 5.00 but the configured rates give fee 20.00 and GST 3.60.", "gateway:p1")), r.exceptions());
    }

    @Test
    void undercharedFeeIsReportedWithANegativeDifference() {
        Result r = run(l(order("p1", 100_000)), l(payCharged("p1", 100_000, 1_000, 180, "s1", "U1")), l(credit("U1", 98_820)));
        assertEquals(l(ex(Kind.WRONG_FEE, 1_180, 0, 0, -1_180,
                "Payment p1 was charged fee 10.00 and GST 1.80 but the configured rates give fee 20.00 and GST 3.60.", "gateway:p1")), r.exceptions());
    }

    @Test
    void orderAmountDifferencesGoBothWays() {
        GatewayRow p = pay("p1", 100_000, "s1", "U1");
        Result larger = run(l(order("p1", 110_000)), l(p), l(credit("U1", 97_640)));
        assertEquals(l(ex(Kind.AMOUNT_MISMATCH, 10_000, 10_000, 0, 0, "Order o_p1 is INR 1100.00 but payment p1 is INR 1000.00.", "gateway:p1", "order:o_p1")), larger.exceptions());
        Result smaller = run(l(order("p1", 90_000)), l(p), l(credit("U1", 97_640)));
        assertEquals(l(ex(Kind.AMOUNT_MISMATCH, 10_000, -10_000, 0, 0, "Order o_p1 is INR 900.00 but payment p1 is INR 1000.00.", "gateway:p1", "order:o_p1")), smaller.exceptions());
    }

    @Test
    void missingOnEitherSide() {
        Result r = run(l(order("p1", 100_000)), l(pay("p2", 50_000, "s1", "U1")), l(credit("U1", 48_820)));
        assertEquals(l(
                ex(Kind.MISSING_ORDER, 50_000, -50_000, 0, 0, "The gateway settled payment p2 (INR 500.00) but no order names it.", "gateway:p2"),
                ex(Kind.MISSING_PAYMENT, 100_000, 100_000, 0, 0, "Order o_p1 (INR 1000.00) names payment p1, which is not in the gateway report.", "order:o_p1")), r.exceptions());
    }

    @Test
    void shortAndOverSettlement() {
        GatewayRow p = pay("p1", 100_000, "s1", "U1");
        Result shortBy = run(l(order("p1", 100_000)), l(p), l(credit("U1", 90_000)));
        assertEquals(l(ex(Kind.SHORT_SETTLEMENT, 7_640, 0, 7_640, 0,
                "Settlement s1 nets INR 976.40 but the bank credited INR 900.00, which is INR 76.40 short.", "bank:U1", "settlement:s1")), shortBy.exceptions());
        assertEquals(7_640, shortBy.comparisons().get(1).difference());
        Result over = run(l(order("p1", 100_000)), l(p), l(credit("U1", 97_650)));
        assertEquals(l(ex(Kind.SHORT_SETTLEMENT, 10, 0, -10, 0,
                "Settlement s1 nets INR 976.40 but the bank credited INR 976.50, which is INR 0.10 more than the gateway reports.", "bank:U1", "settlement:s1")), over.exceptions());
    }

    // A line repeated in the gateway report: did the bank pay it too?

    static final List<Order> TWO_ORDERS = l(order("p1", 100_000), order("p2", 50_000));

    @Test
    void repeatedLineThatTheBankPaidTwiceAndWasFiveHundredShort() {
        Result r = run(TWO_ORDERS, l(pay("p1", 100_000, "s1", "U1"), pay("p1", 100_000, "s1", "U1"), pay("p2", 50_000, "s1", "U1")), l(credit("U1", 244_100 - 5_000)));
        assertEquals(l(
                ex(Kind.DUPLICATE_GATEWAY_ROW, 100_000, -100_000, 0, 0, "Gateway line p1 (INR 1000.00) is repeated in the report, in settlement s1; the bank's credit includes the repeat.", "gateway:p1"),
                ex(Kind.SHORT_SETTLEMENT, 5_000, 0, 5_000, 0, "Settlement s1 nets INR 2441.00 but the bank credited INR 2391.00, which is INR 50.00 short.", "bank:U1", "settlement:s1")), r.exceptions());
    }

    @Test
    void repeatedLineThatIsOnlyOnTheReportAndBankPaidRightAmountOnce() {
        Result r = run(TWO_ORDERS, l(pay("p1", 100_000, "s1", "U1"), pay("p1", 100_000, "s1", "U1"), pay("p2", 50_000, "s1", "U1")), l(credit("U1", 146_460)));
        assertEquals(l(ex(Kind.DUPLICATE_GATEWAY_ROW, 100_000, -100_000, 97_640, 0,
                "Gateway line p1 (INR 1000.00) is repeated in the report, in settlement s1; the bank paid it once, so the repeat is only on the report.", "gateway:p1")), r.exceptions());
    }

    @Test
    void repeatedLineOnTheReportAndTheBankAlsoFiveHundredShort() {
        Result r = run(TWO_ORDERS, l(pay("p1", 100_000, "s1", "U1"), pay("p1", 100_000, "s1", "U1"), pay("p2", 50_000, "s1", "U1")), l(credit("U1", 146_460 - 5_000)));
        assertEquals(l(
                ex(Kind.DUPLICATE_GATEWAY_ROW, 100_000, -100_000, 97_640, 0, "Gateway line p1 (INR 1000.00) is repeated in the report, in settlement s1; the bank paid it once, so the repeat is only on the report.", "gateway:p1"),
                ex(Kind.SHORT_SETTLEMENT, 5_000, 0, 5_000, 0, "Settlement s1 nets INR 1464.60 without its repeated lines but the bank credited INR 1414.60, which is INR 50.00 short.", "bank:U1", "settlement:s1")), r.exceptions());
    }

    // Several credits with one UTR

    @Test
    void theCreditWithTheExactAmountIsTakenBeforeTheOtherOne() {
        Result r = run(l(order("p1", 100_000)), l(pay("p1", 100_000, "s1", "U1")), l(credit("U1", 90_000), credit("U1", 97_640)));
        assertEquals(l(ex(Kind.UNEXPLAINED_CREDIT, 90_000, 0, -90_000, 0, "Bank credit of INR 900.00 on 2026-03-01 (UTR U1) is not explained by any gateway settlement.", "bank:U1")), r.exceptions());
    }

    @Test
    void twoSettlementsSharingAUtrAndTwoExactCreditsAreBothMatched() {
        Result r = run(TWO_ORDERS, l(pay("p1", 100_000, "s1", "U1"), pay("p2", 50_000, "s2", "U1")), l(credit("U1", 48_820), credit("U1", 97_640)));
        assertEquals(l(), r.exceptions());
    }

    @Test
    void withNoExactCreditTheFirstOneWithThatUtrIsTheShortfall() {
        Result r = run(l(order("p1", 100_000)), l(pay("p1", 100_000, "s1", "U1")), l(credit("U1", 90_000)));
        assertEquals(Kind.SHORT_SETTLEMENT, r.exceptions().get(0).kind());
    }

    // Which copy is the original

    @Test
    void theGatewayCopyThatAgreesWithTheOrderIsTheOriginal() {
        Result r = run(l(order("p1", 100_000)), l(pay("p1", 100_000, "s1", "U1"), pay("p1", 200_000, "s1", "U1")), l(credit("U1", 97_640)));
        assertEquals(l(ex(Kind.DUPLICATE_GATEWAY_ROW, 200_000, -200_000, 195_280, 0,
                "Gateway line p1 (INR 2000.00) is repeated in the report, in settlement s1; the bank paid it once, so the repeat is only on the report.", "gateway:p1")), r.exceptions());
    }

    @Test
    void theOrderThatAgreesWithThePaymentIsTheOriginal() {
        Result r = run(l(new Order("o1", "p1", 100_000), new Order("o2", "p1", 50_000)), l(pay("p1", 50_000, "s1", "U1")), l(credit("U1", 48_820)));
        assertEquals(l(ex(Kind.DUPLICATE_ORDER, 100_000, 100_000, 0, 0,
                "Order o1 also names payment p1, which order o2 already names; its INR 1000.00 is counted twice.", "order:o1")), r.exceptions());
    }

    @Test
    void theSameOrderListedTwice() {
        Result r = run(l(new Order("o1", "p1", 100_000), new Order("o1", "p1", 100_000)), l(pay("p1", 100_000, "s1", "U1")), l(credit("U1", 97_640)));
        assertEquals(l(ex(Kind.DUPLICATE_ORDER, 100_000, 100_000, 0, 0,
                "Order o1 is listed more than once; the extra line of INR 1000.00 is counted twice.", "order:o1")), r.exceptions());
    }

    // Settlements that net to nothing

    @Test
    void settlementNettingToZeroNeedsNoBankCredit() {
        Result r = run(l(order("p1", 100_000)), l(pay("p1", 100_000, "s1", "U1"), refund("r1", 97_640, "s1", "p1", "U1")), l());
        assertEquals(l(), r.exceptions());
    }

    @Test
    void settlementNettingBelowZeroIsCarriedForward() {
        Result r = run(l(), l(refund("r1", 400, "s9", "pay_elsewhere", "U9")), l());
        assertEquals(l(ex(Kind.CARRIED_FORWARD, 400, 0, -400, 0,
                "Settlement s9 nets INR -4.00 (refunds exceed payments), so no bank credit is expected; the balance is carried forward.", "settlement:s9")), r.exceptions());
    }

    // Refunds

    @Test
    void refundsThatTogetherExceedTheirPaymentAreOneException() {
        Result r = run(l(order("p1", 100_000), order("p2", 300_000)),
                l(pay("p1", 100_000, "s1", "U1"), pay("p2", 300_000, "s1", "U1"), refund("r1", 60_000, "s1", "p1", "U1"), refund("r2", 50_000, "s1", "p1", "U1")),
                l(credit("U1", 97_640 + 292_920 - 110_000)));
        assertEquals(l(ex(Kind.REFUND_ABOVE_PAYMENT, 10_000, 0, 0, 0, "Payment p1 was INR 1000.00 but INR 1100.00 was refunded against it.",
                "gateway:p1", "gateway:r1", "gateway:r2")), r.exceptions());
    }

    @Test
    void anOrderPaidByTwoPayments() {
        Result r = run(l(new Order("o1", "p1", 100_000), new Order("o1", "p2", 100_000)), l(pay("p1", 100_000, "s1", "U1"), pay("p2", 100_000, "s1", "U1")), l(credit("U1", 195_280)));
        assertEquals(l(ex(Kind.PAID_TWICE, 100_000, 0, 0, 0, "Order o1 was paid by 2 different payments (p1, p2), so the customer may have paid twice.",
                "gateway:p1", "gateway:p2", "order:o1")), r.exceptions());
    }

    // UTRs and dates

    @Test
    void utrsAreComparedTrimmedAndIgnoringCase() {
        Result r = run(l(order("p1", 100_000)), l(pay("p1", 100_000, "s1", " utrAB12 ")), l(credit("UTRab12", 97_640)));
        assertEquals(l(), r.exceptions());
    }

    @Test
    void aBankCreditWithoutUtrIsMatchedByAmountAndDateEvenWhenTheGatewayHasOne() {
        Result r = run(l(order("p1", 100_000)), l(pay("p1", 100_000, "s1", "U1")), l(new BankCredit(DAY.plusDays(1), "", 97_640)));
        assertEquals(l(ex(Kind.LATE_UTR, 97_640, 0, 0, 0,
                "Settlement s1 was matched to a bank credit of INR 976.40 by amount and date, not UTR (gateway: UTR U1, bank: no UTR). Confirm the UTR.",
                "bank:2026-03-02/97640", "settlement:s1")), r.exceptions());
    }

    @Test
    void theDateWindowIsThreeDaysAfterTheSettlementAndNeverBefore() {
        GatewayRow p = pay("p1", 100_000, "s1", "");
        List<Order> o = l(order("p1", 100_000));
        assertEquals(l(Kind.LATE_UTR), run(o, l(p), l(new BankCredit(DAY.plusDays(3), "B", 97_640))).exceptions().stream().map(Exc::kind).toList());
        assertEquals(l(Kind.SETTLEMENT_NOT_IN_BANK, Kind.UNEXPLAINED_CREDIT), run(o, l(p), l(new BankCredit(DAY.plusDays(4), "B", 97_640))).exceptions().stream().map(Exc::kind).toList());
        assertEquals(l(Kind.SETTLEMENT_NOT_IN_BANK, Kind.UNEXPLAINED_CREDIT), run(o, l(p), l(new BankCredit(DAY.minusDays(1), "B", 97_640))).exceptions().stream().map(Exc::kind).toList());
    }

    // The sentences that used to be wrong

    @Test
    void twoSettlementsThatCouldClaimOneCreditSaySo() {
        Result r = run(l(order("p1", 100_000), order("p2", 100_000)), l(pay("p1", 100_000, "s1", ""), pay("p2", 100_000, "s2", "")), l(credit("", 97_640)));
        assertEquals(l(
                ex(Kind.SETTLEMENT_NOT_IN_BANK, 97_640, 0, 97_640, 0, "Settlement s1 (net INR 976.40) has no bank credit: it has no UTR, and the one credit that fits it also fits another settlement.", "settlement:s1"),
                ex(Kind.SETTLEMENT_NOT_IN_BANK, 97_640, 0, 97_640, 0, "Settlement s2 (net INR 976.40) has no bank credit: it has no UTR, and the one credit that fits it also fits another settlement.", "settlement:s2"),
                ex(Kind.UNEXPLAINED_CREDIT, 97_640, 0, -97_640, 0, "Bank credit of INR 976.40 on 2026-03-01 (no UTR) is not explained by any gateway settlement.", "bank:2026-03-01/97640")), r.exceptions());
    }

    @Test
    void severalCreditsThatFitAreNotChosenBetween() {
        Result r = run(l(order("p1", 100_000)), l(pay("p1", 100_000, "s1", "")), l(credit("A", 97_640), credit("B", 97_640)));
        assertEquals("Settlement s1 (net INR 976.40) has no bank credit: it has no UTR, and 2 unclaimed credits fit its amount and dates, so none can be chosen.",
                r.exceptions().get(0).explanation());
    }

    @Test
    void aSettlementWithNothingThatFitsSaysWhichUtrAndDatesWereTried() {
        Result r = run(l(order("p1", 100_000)), l(pay("p1", 100_000, "s1", "U1")), l(credit("U2", 90_000)));
        assertEquals(l(
                ex(Kind.SETTLEMENT_NOT_IN_BANK, 97_640, 0, 97_640, 0, "Settlement s1 (net INR 976.40) has no bank credit: no unclaimed credit carries its UTR U1, and no unclaimed credit of INR 976.40 is dated 2026-03-01 to 2026-03-04.", "settlement:s1"),
                ex(Kind.UNEXPLAINED_CREDIT, 90_000, 0, -90_000, 0, "Bank credit of INR 900.00 on 2026-03-01 (UTR U2) is not explained by any gateway settlement.", "bank:U2")), r.exceptions());
    }

    @Test
    void aCreditOfTheRightAmountAndDateWithAnotherUtrIsNamed() {
        Result r = run(l(order("p1", 100_000)), l(pay("p1", 100_000, "s1", "ZZ1")), l(credit("QQ9", 97_640)));
        assertEquals(l(
                ex(Kind.SETTLEMENT_NOT_IN_BANK, 97_640, 0, 97_640, 0, "Settlement s1 (net INR 976.40) has no bank credit: no unclaimed credit carries its UTR ZZ1, though an unclaimed credit of INR 976.40 on 2026-03-01 carries a different UTR, QQ9.", "settlement:s1"),
                ex(Kind.UNEXPLAINED_CREDIT, 97_640, 0, -97_640, 0, "Bank credit of INR 976.40 on 2026-03-01 (UTR QQ9) is not explained by any gateway settlement.", "bank:QQ9")), r.exceptions());
    }

    @Test
    void aCreditWithAnotherUtrThatASecondSettlementTookIsNotCalledUnclaimed() {
        Result r = run(TWO_ORDERS_OF_1000, l(pay("p1", 100_000, "s1", "ZZ1"), pay("p2", 100_000, "s2", "")), l(credit("QQ9", 97_640)));
        assertEquals("Settlement s1 (net INR 976.40) has no bank credit: no unclaimed credit carries its UTR ZZ1, and no unclaimed credit of INR 976.40 is dated 2026-03-01 to 2026-03-04.",
                r.exceptions().stream().filter(e -> e.kind() == Kind.SETTLEMENT_NOT_IN_BANK).findFirst().orElseThrow().explanation());
    }

    @Test
    void aRefundExactlyEqualToItsPaymentIsNotReported() {
        Result r = run(l(order("p1", 100_000), order("p2", 300_000)),
                l(pay("p1", 100_000, "s1", "U1"), pay("p2", 300_000, "s1", "U1"), refund("r1", 100_000, "s1", "p1", "U1")),
                l(credit("U1", 97_640 + 292_920 - 100_000)));
        assertEquals(l(), r.exceptions());
    }

    // Rounds of re-testing: each of these once gave a wrong or untrue result.

    @Test
    void theSamePaymentSettledTwiceAndPaidByTheBankTwice() {
        Result r = run(l(order("p1", 100_000)), l(pay("p1", 100_000, "s1", "U1"), pay("p1", 100_000, "s2", "U2")), l(credit("U1", 97_640), credit("U2", 97_640)));
        assertEquals(l(ex(Kind.DUPLICATE_GATEWAY_ROW, 100_000, -100_000, 0, 0,
                "Gateway line p1 (INR 1000.00) is repeated in the report, in settlement s2; the bank's credit includes the repeat.", "gateway:p1")), r.exceptions());
    }

    @Test
    void aRepeatedLineInASettlementTheBankNeverPaid() {
        Result r = run(TWO_ORDERS, l(pay("p1", 100_000, "s1", "U1"), pay("p1", 100_000, "s1", "U1"), pay("p2", 50_000, "s1", "U1")), l());
        assertEquals(l(
                ex(Kind.DUPLICATE_GATEWAY_ROW, 100_000, -100_000, 0, 0, "Gateway line p1 (INR 1000.00) is repeated in the report, in settlement s1; the settlement has no bank credit.", "gateway:p1"),
                ex(Kind.SETTLEMENT_NOT_IN_BANK, 244_100, 0, 244_100, 0, "Settlement s1 (net INR 2441.00) has no bank credit: no unclaimed credit carries its UTR U1, and no unclaimed credit of INR 2441.00 is dated 2026-03-01 to 2026-03-04.", "settlement:s1")),
                r.exceptions());
    }

    @Test
    void aWrongFeeOnARepeatedLineIsCountedOnceOnTheOriginalAndOnceOnTheRepeat() {
        GatewayRow line = payCharged("p1", 100_000, 2_500, 450, "s1", "U1");
        Result r = run(l(order("p1", 100_000)), l(line, payCharged("p1", 100_000, 2_500, 450, "s1", "U1")), l(credit("U1", 97_050)));
        assertEquals(l(
                ex(Kind.DUPLICATE_GATEWAY_ROW, 100_000, -100_000, 97_050, 590, "Gateway line p1 (INR 1000.00) is repeated in the report, in settlement s1; the bank paid it once, so the repeat is only on the report.", "gateway:p1"),
                ex(Kind.WRONG_FEE, 590, 0, 0, 590, "Payment p1 was charged fee 25.00 and GST 4.50 but the configured rates give fee 20.00 and GST 3.60.", "gateway:p1")), r.exceptions());
        assertEquals(1_180, r.comparisons().get(2).difference());
    }

    @Test
    void anOrderNamingAPaymentTheGatewayNeverHadIsNotPaidTwice() {
        Result r = run(l(new Order("o1", "p1", 100_000), new Order("o1", "p2", 100_000)), l(pay("p1", 100_000, "s1", "U1")), l(credit("U1", 97_640)));
        assertEquals(l(ex(Kind.MISSING_PAYMENT, 100_000, 100_000, 0, 0, "Order o1 (INR 1000.00) names payment p2, which is not in the gateway report.", "order:o1")), r.exceptions());
    }

    @Test
    void twoAmountMismatchesThatCancelAreStillBothReported() {
        Result r = run(l(new Order("o1", "p1", 100_000), new Order("o2", "p2", 50_000)), l(pay("p1", 50_000, "s1", "U1"), pay("p2", 100_000, "s1", "U1")), l(credit("U1", 146_460)));
        assertEquals(l(
                ex(Kind.AMOUNT_MISMATCH, 50_000, 50_000, 0, 0, "Order o1 is INR 1000.00 but payment p1 is INR 500.00.", "gateway:p1", "order:o1"),
                ex(Kind.AMOUNT_MISMATCH, 50_000, -50_000, 0, 0, "Order o2 is INR 500.00 but payment p2 is INR 1000.00.", "gateway:p2", "order:o2")), r.exceptions());
        assertEquals(0, r.comparisons().get(0).difference());
    }

    @Test
    void oneCreditCannotPayTwoSettlementsThatShareItsUtr() {
        Result r = run(TWO_ORDERS, l(pay("p1", 100_000, "s1", "U1"), pay("p2", 50_000, "s2", "U1")), l(credit("U1", 146_460)));
        Exc over = ex(Kind.SHORT_SETTLEMENT, 48_820, 0, -48_820, 0,
                "Settlement s1 nets INR 976.40 but the bank credited INR 1464.60, which is INR 488.20 more than the gateway reports.", "bank:U1", "settlement:s1");
        Exc none = ex(Kind.SETTLEMENT_NOT_IN_BANK, 48_820, 0, 48_820, 0,
                "Settlement s2 (net INR 488.20) has no bank credit: no unclaimed credit carries its UTR U1, and no unclaimed credit of INR 488.20 is dated 2026-03-01 to 2026-03-04.", "settlement:s2");
        assertEquals(l(over, none), r.exceptions());
    }

    @Test
    void theBalanceCheckRefusesADifferenceTheExceptionsDoNotExplain() {
        assertEquals("x: the totals differ by INR 0.05 but the exceptions explain INR 0.04",
                assertThrows(IllegalStateException.class, () -> Comparison.of("x", 105, 100, 4)).getMessage());
        assertEquals(5, Comparison.of("x", 105, 100, 5).difference());
    }

    @Test
    void emptyInputsBalanceAtZero() {
        Result r = run(l(), l(), l());
        assertEquals(l(), r.exceptions());
        assertEquals(3, r.comparisons().size());
    }
}
