package paisamatch;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import paisamatch.Rows.*;

/**
 * The reconciliation rules, in the order they run:
 * 1. Orders against gateway payments by payment ID: missing on either side, amount, repeats, paid twice. Refunds
 *    are their own rows and are only reported when they add up to more than their payment.
 * 2. Fee and GST on every payment against the configured rates.
 * 3. Gateway rows grouped by settlement; the net against one bank credit, by UTR, or by exact amount and date
 *    when either side has no UTR, and only if exactly one credit qualifies.
 *
 * Three comparisons are computed straight from the files (orders against gateway payments, gateway net against
 * bank credits, fees charged against fees expected). Each exception says how much of each difference it accounts
 * for, and the run fails unless the exceptions explain every difference to the paisa.
 * No Spring and no database here, and rows are sorted first so input order cannot change the result.
 */
public final class Engine {
    public static final int WINDOW_DAYS = 3;

    public enum Kind {
        MISSING_ORDER, MISSING_PAYMENT, AMOUNT_MISMATCH, DUPLICATE_ORDER, PAID_TWICE, DUPLICATE_GATEWAY_ROW,
        REFUND_ABOVE_PAYMENT, WRONG_FEE, SHORT_SETTLEMENT, LATE_UTR, SETTLEMENT_NOT_IN_BANK, CARRIED_FORWARD, UNEXPLAINED_CREDIT
    }

    /**
     * rows are refs like "gateway:pay_1", "order:o_1", "bank:UTR1", "settlement:setl_1", sorted. The three diffs are
     * what this exception accounts for in each comparison (first total minus second), zero if it only needs a look.
     */
    public record Exc(Kind kind, long amount, List<String> rows, String explanation, long paymentsDiff, long bankDiff, long feeDiff) {}

    public record Comparison(String name, long left, long right, long difference, long explained) {
        /** Fails loudly unless the exceptions explain the whole difference. */
        static Comparison of(String name, long left, long right, long explained) {
            long difference = Math.subtractExact(left, right);
            if (difference != explained) {
                throw new IllegalStateException(name + ": the totals differ by INR " + inr(difference) + " but the exceptions explain INR " + inr(explained));
            }
            return new Comparison(name, left, right, difference, explained);
        }
    }

    public record Result(List<Exc> exceptions, List<Comparison> comparisons) {}

    /** net counts every line; netWithoutRepeats leaves out lines repeated in the report (see repeats). */
    private record Settlement(String id, List<GatewayRow> rows, long net, long netWithoutRepeats, String utr, LocalDate date) {
        String ref() { return "settlement:" + id; }
    }

    public static Result reconcile(List<Order> orders, List<GatewayRow> gateway, List<BankCredit> bank, Rates rates) {
        return new Engine(canonical(orders), canonical(gateway), canonical(bank), rates).run();
    }

    /** Same three files in any row order, with the same rates, give the same fingerprint. */
    public static String fingerprint(List<Order> orders, List<GatewayRow> gateway, List<BankCredit> bank, Rates rates) {
        String text = rates + "\n" + canonical(orders) + "\n" + canonical(gateway) + "\n" + canonical(bank);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> List<T> canonical(List<T> rows) {
        return rows.stream().sorted(Comparator.comparing(Object::toString)).toList();
    }

    private final List<Order> orders;
    private final List<GatewayRow> gateway;
    private final List<BankCredit> bank;
    private final Rates rates;
    private final List<Exc> found = new ArrayList<>();
    /** Gateway lines that repeat an earlier line with the same entity ID. They are reported with their settlement. */
    private final Set<GatewayRow> repeats = Collections.newSetFromMap(new IdentityHashMap<>());

    private Engine(List<Order> orders, List<GatewayRow> gateway, List<BankCredit> bank, Rates rates) {
        this.orders = orders;
        this.gateway = gateway;
        this.bank = bank;
        this.rates = rates;
    }

    private Result run() {
        List<GatewayRow> payments = gateway.stream().filter(g -> g.type() == GatewayType.PAYMENT).toList();
        matchPayments(payments);
        payments.stream().filter(p -> !repeats.contains(p)).forEach(this::checkFee);
        matchSettlements();
        found.sort(Comparator.comparing(Exc::kind).thenComparing(e -> e.rows().toString()).thenComparing(Exc::amount));

        long charged = payments.stream().mapToLong(p -> p.fee() + p.tax()).reduce(0, Math::addExact);
        long expected = payments.stream().mapToLong(p -> rates.fee(p.amount()) + rates.gst(rates.fee(p.amount()))).reduce(0, Math::addExact);
        return new Result(found, List.of(
                Comparison.of("orders against gateway payments", sum(orders.stream().mapToLong(Order::amount)),
                        sum(payments.stream().mapToLong(GatewayRow::amount)), sumOf(Exc::paymentsDiff)),
                Comparison.of("gateway net against bank credits", sum(gateway.stream().mapToLong(GatewayRow::money)),
                        sum(bank.stream().mapToLong(BankCredit::credit)), sumOf(Exc::bankDiff)),
                Comparison.of("fees and GST charged against expected", charged, expected, sumOf(Exc::feeDiff))));
    }

    private long sumOf(ToLongFunction<Exc> diff) {
        return sum(found.stream().mapToLong(diff));
    }

    private static long sum(LongStream values) {
        return values.reduce(0, Math::addExact);
    }

    // 1. Orders and payments

    private void matchPayments(List<GatewayRow> payments) {
        Map<String, List<Order>> ordersByPayment = orders.stream().collect(Collectors.groupingBy(Order::paymentId, TreeMap::new, Collectors.toList()));
        Map<String, List<GatewayRow>> paymentsById = payments.stream().collect(Collectors.groupingBy(GatewayRow::entityId, TreeMap::new, Collectors.toList()));
        Map<String, GatewayRow> original = new HashMap<>();
        List<Order> paid = new ArrayList<>();
        for (String id : new TreeSet<>(union(ordersByPayment.keySet(), paymentsById.keySet()))) {
            List<Order> os = ordersByPayment.getOrDefault(id, List.of());
            List<GatewayRow> gs = paymentsById.getOrDefault(id, List.of());
            // Of several copies the original is the one whose amount agrees with the other file.
            int o = pick(os, Order::amount, gs.stream().map(GatewayRow::amount).toList());
            int g = pick(gs, GatewayRow::amount, o < 0 ? List.of() : List.of(os.get(o).amount()));
            for (int i = 0; i < os.size(); i++) if (i != o) extraOrder(os.get(o), os.get(i));
            for (int i = 0; i < gs.size(); i++) if (i != g) repeats.add(gs.get(i));
            if (g >= 0) original.put(id, gs.get(g));
            if (o >= 0) paid.add(os.get(o));
            pair(id, o < 0 ? null : os.get(o), g < 0 ? null : gs.get(g));
        }
        paidTwice(paid, original);
        refunds(original);
    }

    private static <T> int pick(List<T> rows, ToLongFunction<T> amount, List<Long> agreeing) {
        for (int i = 0; i < rows.size(); i++) if (agreeing.contains(amount.applyAsLong(rows.get(i)))) return i;
        return rows.isEmpty() ? -1 : 0;
    }

    private void pair(String paymentId, Order order, GatewayRow payment) {
        if (payment == null) {
            flag(Kind.MISSING_PAYMENT, order.amount(), List.of(order.ref()),
                    "Order " + order.orderId() + " (INR " + inr(order.amount()) + ") names payment " + paymentId + ", which is not in the gateway report.",
                    order.amount(), 0, 0);
        } else if (order == null) {
            flag(Kind.MISSING_ORDER, payment.amount(), List.of(payment.ref()),
                    "The gateway settled payment " + paymentId + " (INR " + inr(payment.amount()) + ") but no order names it.", -payment.amount(), 0, 0);
        } else if (order.amount() != payment.amount()) {
            flag(Kind.AMOUNT_MISMATCH, Math.abs(order.amount() - payment.amount()), List.of(order.ref(), payment.ref()),
                    "Order " + order.orderId() + " is INR " + inr(order.amount()) + " but payment " + paymentId + " is INR " + inr(payment.amount()) + ".",
                    order.amount() - payment.amount(), 0, 0);
        }
    }

    private void extraOrder(Order original, Order extra) {
        String why = extra.orderId().equals(original.orderId())
                ? "Order " + extra.orderId() + " is listed more than once; the extra line of INR " + inr(extra.amount()) + " is counted twice."
                : "Order " + extra.orderId() + " also names payment " + extra.paymentId() + ", which order " + original.orderId()
                        + " already names; its INR " + inr(extra.amount()) + " is counted twice.";
        flag(Kind.DUPLICATE_ORDER, extra.amount(), List.of(extra.ref()), why, extra.amount(), 0, 0);
    }

    /** One order paid by two different payments the gateway really has: the customer may have been charged twice. */
    private void paidTwice(List<Order> paid, Map<String, GatewayRow> original) {
        paid.stream().filter(o -> original.containsKey(o.paymentId())).collect(Collectors.groupingBy(Order::orderId, TreeMap::new, Collectors.toList())).forEach((orderId, os) -> {
            if (os.size() < 2) return;
            List<String> refs = new ArrayList<>(List.of(os.get(0).ref()));
            os.forEach(o -> refs.add(original.get(o.paymentId()).ref()));
            flag(Kind.PAID_TWICE, os.stream().skip(1).mapToLong(Order::amount).sum(), refs,
                    "Order " + orderId + " was paid by " + os.size() + " different payments ("
                            + os.stream().map(Order::paymentId).collect(Collectors.joining(", ")) + "), so the customer may have paid twice.", 0, 0, 0);
        });
    }

    /** A refund is normal. Only refunds that together exceed the payment they name are reported. */
    private void refunds(Map<String, GatewayRow> original) {
        Set<String> seen = new HashSet<>();
        Map<String, List<GatewayRow>> byPayment = new TreeMap<>();
        for (GatewayRow row : gateway) {
            if (row.type() != GatewayType.REFUND) continue;
            if (seen.add(row.entityId())) byPayment.computeIfAbsent(row.paymentId(), k -> new ArrayList<>()).add(row);
            else repeats.add(row);
        }
        byPayment.forEach((paymentId, refunds) -> {
            GatewayRow payment = original.get(paymentId);
            long refunded = sum(refunds.stream().mapToLong(GatewayRow::amount));
            if (payment == null || refunded <= payment.amount()) return;
            List<String> refs = new ArrayList<>(refunds.stream().map(GatewayRow::ref).toList());
            refs.add(payment.ref());
            flag(Kind.REFUND_ABOVE_PAYMENT, refunded - payment.amount(), refs,
                    "Payment " + paymentId + " was INR " + inr(payment.amount()) + " but INR " + inr(refunded) + " was refunded against it.", 0, 0, 0);
        });
    }

    // 2. Fees

    private void checkFee(GatewayRow payment) {
        long fee = rates.fee(payment.amount());
        long tax = rates.gst(fee);
        if (payment.fee() == fee && payment.tax() == tax) return;
        flag(Kind.WRONG_FEE, Math.abs(payment.fee() - fee) + Math.abs(payment.tax() - tax), List.of(payment.ref()),
                "Payment " + payment.entityId() + " was charged fee " + inr(payment.fee()) + " and GST " + inr(payment.tax())
                        + " but the configured rates give fee " + inr(fee) + " and GST " + inr(tax) + ".",
                0, 0, payment.fee() + payment.tax() - fee - tax);
    }

    // 3. Settlements and the bank

    private void matchSettlements() {
        List<Settlement> settlements = gateway.stream().collect(Collectors.groupingBy(GatewayRow::settlementId, TreeMap::new, Collectors.toList()))
                .entrySet().stream().map(e -> settlement(e.getKey(), e.getValue())).toList();
        List<Settlement> payable = settlements.stream().filter(s -> s.net() > 0).toList();
        Map<String, List<BankCredit>> byUtr = bank.stream().filter(b -> !b.utr().isBlank()).collect(Collectors.groupingBy(b -> key(b.utr())));
        Map<Settlement, BankCredit> matched = new HashMap<>();
        Set<BankCredit> claimed = Collections.newSetFromMap(new IdentityHashMap<>());
        for (boolean exactOnly : new boolean[] {true, false}) {
            for (Settlement s : payable) {
                if (matched.containsKey(s) || s.utr().isEmpty()) continue;
                byUtr.getOrDefault(key(s.utr()), List.of()).stream().filter(b -> !claimed.contains(b) && (!exactOnly || amountFits(s, b))).findFirst()
                        .ifPresent(b -> { matched.put(s, b); claimed.add(b); });
            }
        }
        Set<Settlement> late = new HashSet<>();
        Map<Settlement, String> unmatched = new HashMap<>();
        matchByAmount(payable.stream().filter(s -> !matched.containsKey(s)).toList(), claimed, matched, late, unmatched);

        for (Settlement s : settlements) {
            BankCredit credit = matched.get(s);
            long base = credit == null ? s.net() : Math.abs(credit.credit() - s.netWithoutRepeats()) < Math.abs(credit.credit() - s.net()) ? s.netWithoutRepeats() : s.net();
            reportRepeats(s, base == s.net(), credit != null);
            if (credit != null) {
                if (late.contains(s)) lateUtr(s, credit);
                if (credit.credit() != base) shortSettlement(s, credit, base);
            } else if (s.net() < 0) {
                flag(Kind.CARRIED_FORWARD, -s.net(), List.of(s.ref()), "Settlement " + s.id() + " nets INR " + inr(s.net())
                        + " (refunds exceed payments), so no bank credit is expected; the balance is carried forward.", 0, s.net(), 0);
            } else if (s.net() > 0) {
                flag(Kind.SETTLEMENT_NOT_IN_BANK, s.net(), List.of(s.ref()), "Settlement " + s.id() + " (net INR " + inr(s.net())
                        + ") has no bank credit: " + unmatched.get(s) + ".", 0, s.net(), 0);
            }
        }
        bank.stream().filter(b -> !claimed.contains(b)).forEach(b -> flag(Kind.UNEXPLAINED_CREDIT, b.credit(), List.of(b.ref()),
                "Bank credit of INR " + inr(b.credit()) + " on " + b.date() + " (" + utrText(b.utr()) + ") is not explained by any gateway settlement.", 0, -b.credit(), 0));
    }

    private Settlement settlement(String id, List<GatewayRow> rows) {
        long net = sum(rows.stream().mapToLong(GatewayRow::money));
        long withoutRepeats = sum(rows.stream().filter(r -> !repeats.contains(r)).mapToLong(GatewayRow::money));
        String utr = rows.stream().map(GatewayRow::utr).filter(u -> !u.isBlank()).findFirst().orElse("");
        return new Settlement(id, rows, net, withoutRepeats, utr, rows.stream().map(GatewayRow::settledAt).max(Comparator.naturalOrder()).orElseThrow());
    }

    private static boolean amountFits(Settlement s, BankCredit b) {
        return b.credit() == s.net() || b.credit() == s.netWithoutRepeats();
    }

    /** No UTR on one side: the one unclaimed credit of the right amount, dated 0 to WINDOW_DAYS after the settlement, that no other settlement could also take. */
    private void matchByAmount(List<Settlement> open, Set<BankCredit> claimed, Map<Settlement, BankCredit> matched,
                               Set<Settlement> late, Map<Settlement, String> unmatched) {
        Map<Long, List<BankCredit>> byAmount = bank.stream().collect(Collectors.groupingBy(BankCredit::credit));
        Map<Settlement, List<BankCredit>> fits = new HashMap<>();
        Map<BankCredit, Integer> claimants = new IdentityHashMap<>();
        for (Settlement s : open) {
            List<BankCredit> candidates = nearby(s, byAmount, claimed).filter(b -> s.utr().isEmpty() || b.utr().isBlank()).toList();
            fits.put(s, candidates);
            candidates.forEach(b -> claimants.merge(b, 1, Integer::sum));
        }
        for (Settlement s : open) {
            List<BankCredit> candidates = fits.get(s);
            if (candidates.size() == 1 && claimants.get(candidates.get(0)) == 1) {
                matched.put(s, candidates.get(0));
                late.add(s);
            }
        }
        matched.values().forEach(claimed::add);
        // Only now is it known which credits nobody took.
        for (Settlement s : open) if (!matched.containsKey(s)) unmatched.put(s, whyUnmatched(s, fits.get(s), nearby(s, byAmount, claimed).toList()));
    }

    /** Unclaimed credits of the settlement's amount (with or without repeats), dated 0 to WINDOW_DAYS after it, whatever their UTR. */
    private static Stream<BankCredit> nearby(Settlement s, Map<Long, List<BankCredit>> byAmount, Set<BankCredit> claimed) {
        return Stream.of(s.net(), s.netWithoutRepeats()).distinct().flatMap(a -> byAmount.getOrDefault(a, List.of()).stream())
                .filter(b -> !claimed.contains(b) && ChronoUnit.DAYS.between(s.date(), b.date()) >= 0 && ChronoUnit.DAYS.between(s.date(), b.date()) <= WINDOW_DAYS);
    }

    private static String whyUnmatched(Settlement s, List<BankCredit> candidates, List<BankCredit> unclaimedNearby) {
        String utr = s.utr().isEmpty() ? "it has no UTR" : "no unclaimed credit carries its UTR " + s.utr();
        if (candidates.size() > 1) return utr + ", and " + candidates.size() + " unclaimed credits fit its amount and dates, so none can be chosen";
        if (candidates.size() == 1) return utr + ", and the one credit that fits it also fits another settlement";
        if (unclaimedNearby.isEmpty()) {
            return utr + ", and no unclaimed credit of INR " + inr(s.net()) + " is dated " + s.date() + " to " + s.date().plusDays(WINDOW_DAYS);
        }
        // Right amount and date, but the bank gives another UTR, so it is not taken for this settlement.
        return utr + ", though " + unclaimedNearby.stream().map(b -> "an unclaimed credit of INR " + inr(b.credit()) + " on " + b.date() + " carries a different UTR, " + b.utr())
                .collect(Collectors.joining(" and "));
    }

    private void reportRepeats(Settlement s, boolean bankPaidThem, boolean credited) {
        for (GatewayRow row : s.rows()) {
            if (!repeats.contains(row)) continue;
            boolean payment = row.type() == GatewayType.PAYMENT;
            flag(Kind.DUPLICATE_GATEWAY_ROW, row.amount(), List.of(row.ref()),
                    "Gateway line " + row.entityId() + " (INR " + inr(row.amount()) + ") is repeated in the report, in settlement " + s.id() + "; "
                            + (!credited ? "the settlement has no bank credit." : bankPaidThem ? "the bank's credit includes the repeat."
                            : "the bank paid it once, so the repeat is only on the report."),
                    payment ? -row.amount() : 0, bankPaidThem ? 0 : row.money(),
                    payment ? row.fee() + row.tax() - rates.fee(row.amount()) - rates.gst(rates.fee(row.amount())) : 0); // a repeat's fee error is carried here, not checked again
        }
    }

    private void lateUtr(Settlement s, BankCredit credit) {
        flag(Kind.LATE_UTR, s.net(), List.of(s.ref(), credit.ref()), "Settlement " + s.id() + " was matched to a bank credit of INR " + inr(credit.credit())
                + " by amount and date, not UTR (gateway: " + utrText(s.utr()) + ", bank: " + utrText(credit.utr()) + "). Confirm the UTR.", 0, 0, 0);
    }

    private void shortSettlement(Settlement s, BankCredit credit, long base) {
        long diff = base - credit.credit();
        flag(Kind.SHORT_SETTLEMENT, Math.abs(diff), List.of(s.ref(), credit.ref()),
                "Settlement " + s.id() + " nets INR " + inr(base) + (base == s.net() ? "" : " without its repeated lines") + " but the bank credited INR " + inr(credit.credit())
                        + ", which is INR " + inr(Math.abs(diff)) + (diff > 0 ? " short." : " more than the gateway reports."), 0, diff, 0);
    }

    private void flag(Kind kind, long amount, List<String> rows, String why, long paymentsDiff, long bankDiff, long feeDiff) {
        found.add(new Exc(kind, amount, rows.stream().sorted().toList(), why, paymentsDiff, bankDiff, feeDiff));
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> all = new HashSet<>(a);
        all.addAll(b);
        return all;
    }

    /** UTRs are compared trimmed and ignoring case. */
    private static String key(String utr) {
        return utr.trim().toUpperCase(Locale.ROOT);
    }

    private static String utrText(String utr) {
        return utr.isBlank() ? "no UTR" : "UTR " + utr;
    }

    static String inr(long paise) {
        return (paise < 0 ? "-" : "") + Math.abs(paise) / 100 + "." + String.format("%02d", Math.abs(paise) % 100);
    }
}
