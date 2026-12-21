package paisamatch;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;
import paisamatch.Engine.Kind;
import paisamatch.Rows.*;

/**
 * Synthetic data: three CSV files made from a seed, plus the list of faults deliberately injected, each with the
 * difference it should account for in the three comparisons. Ordinary refunds are background, not faults.
 * Every fault goes on its own payment or settlement, so the engine should report exactly this list.
 */
public final class Generator {
    public record Fault(Kind kind, long amount, List<String> rows, long paymentsDiff, long bankDiff, long feeDiff) {
        public Fault(Kind kind, long amount, long paymentsDiff, long bankDiff, long feeDiff, String... rows) {
            this(kind, amount, Arrays.stream(rows).sorted().toList(), paymentsDiff, bankDiff, feeDiff);
        }
    }

    public record Files(String orders, String gateway, String bank, List<Fault> faults) {}

    /** The sample shown in the screen: a seed that exercises every kind of fault. */
    public static final long SAMPLE_SEED = 100;

    private record Batch(List<GatewayRow> rows, long unpaidRepeats, boolean repeated) {}

    private final Random random;
    private final Rates rates;
    private final List<Fault> faults = new ArrayList<>();

    private Generator(long seed, Rates rates) {
        this.random = new Random(seed);
        this.rates = rates;
    }

    public static Files generate(long seed, Rates rates) {
        return new Generator(seed, rates).build();
    }

    private Files build() {
        int count = 30 + random.nextInt(90);
        Iterator<Integer> picks = shuffled(count).iterator();
        Set<Integer> repeat = take(picks, 5), noOrder = take(picks, 3), wrongFee = take(picks, 3),
                bigRefund = take(picks, 3), smallRefund = take(picks, 9);
        repeat.stream().filter(p -> random.nextInt(3) == 0).forEach(wrongFee::add); // a repeated line can carry a wrong fee too

        List<Order> orders = new ArrayList<>();
        List<Batch> settlements = new ArrayList<>();
        int payment = 0;
        for (int s = 0, left = count; left > 0; s++) {
            int size = left < 16 ? left : 8 + random.nextInt(8);
            left -= size;
            String settlementId = "setl_%03d".formatted(s), utr = "UTR%08d".formatted(10_000_000 + s);
            LocalDate settledAt = LocalDate.of(2026, 1, 1).plusDays(s);
            List<GatewayRow> rows = new ArrayList<>();
            long unpaid = 0;
            boolean repeated = false, bankPaidRepeats = random.nextBoolean(); // a bank either pays all the repeats in a settlement or none
            for (int k = 0; k < size; k++, payment++) {
                String id = "pay_%04d".formatted(payment);
                long amount = 100 + random.nextInt(2_000_000);
                long fee = rates.fee(amount), expectedCharge = fee + rates.gst(fee);
                if (wrongFee.contains(payment)) {
                    long change = 1 + random.nextInt(30);
                    fee += random.nextBoolean() ? change : -Math.min(change, fee);
                }
                long tax = rates.gst(fee);
                GatewayRow row = new GatewayRow(id, GatewayType.PAYMENT, 0, amount - fee - tax, amount, fee, tax, settlementId, utr, settledAt, id);
                rows.add(row);
                if (!noOrder.contains(payment)) orders.add(new Order("order_%04d".formatted(payment), id, amount));
                else faults.add(new Fault(Kind.MISSING_ORDER, amount, -amount, 0, 0, row.ref()));
                if (wrongFee.contains(payment)) {
                    faults.add(new Fault(Kind.WRONG_FEE, Math.abs(fee + tax - expectedCharge), 0, 0, fee + tax - expectedCharge, row.ref()));
                }
                if (repeat.contains(payment)) {
                    rows.add(row);
                    repeated = true;
                    if (!bankPaidRepeats) unpaid += row.money();
                    faults.add(new Fault(Kind.DUPLICATE_GATEWAY_ROW, amount, -amount, bankPaidRepeats ? 0 : row.money(), fee + tax - expectedCharge, row.ref()));
                }
                if (smallRefund.contains(payment) || bigRefund.contains(payment)) {
                    long back = bigRefund.contains(payment) ? amount + 1 + random.nextInt(1000) : 1 + random.nextInt((int) amount);
                    GatewayRow refund = new GatewayRow("rfnd_%04d".formatted(payment), GatewayType.REFUND, back, 0, back, 0, 0, settlementId, utr, settledAt, id);
                    rows.add(refund);
                    if (bigRefund.contains(payment)) faults.add(new Fault(Kind.REFUND_ABOVE_PAYMENT, back - amount, 0, 0, 0, refund.ref(), row.ref()));
                }
            }
            settlements.add(new Batch(rows, unpaid, repeated));
        }
        return finish(orders, settlements);
    }

    private Files finish(List<Order> orders, List<Batch> settlements) {
        List<BankCredit> bank = new ArrayList<>();
        List<GatewayRow> gateway = new ArrayList<>();
        Iterator<Integer> picks = shuffled(settlements.size()).iterator();
        Set<Integer> shortOnes = take(picks, 3), lateOnes = take(picks, 3);
        List<Long> blindAmounts = new ArrayList<>();
        for (int u = random.nextInt(4); u > 0; u--) {
            BankCredit stray = new BankCredit(LocalDate.of(2026, 1, 1).plusDays(random.nextInt(10)), "UTR%08d".formatted(90_000_000 + u), 1_000 + random.nextInt(500_000));
            bank.add(stray);
            blindAmounts.add(stray.credit());
            faults.add(new Fault(Kind.UNEXPLAINED_CREDIT, stray.credit(), 0, -stray.credit(), 0, stray.ref()));
        }
        for (int s = 0; s < settlements.size(); s++) {
            Batch batch = settlements.get(s);
            List<GatewayRow> rows = batch.rows();
            GatewayRow first = rows.get(0);
            long paid = rows.stream().mapToLong(GatewayRow::money).sum() - batch.unpaidRepeats();
            BankCredit credit = new BankCredit(first.settledAt().plusDays(random.nextInt(3)), first.utr(), paid);
            String settlement = "settlement:" + first.settlementId();
            boolean plain = !batch.repeated(); // repeats make the bank baseline ambiguous for a second fault
            if (plain && shortOnes.contains(s)) {
                long delta = 1 + random.nextInt((int) Math.max(1, paid / 20));
                boolean over = random.nextBoolean();
                credit = new BankCredit(credit.date(), credit.utr(), over ? paid + delta : paid - delta);
                faults.add(new Fault(Kind.SHORT_SETTLEMENT, delta, 0, over ? -delta : delta, 0, settlement, credit.ref()));
            } else if (plain && lateOnes.contains(s) && !blindAmounts.contains(paid)) {
                blindAmounts.add(paid);
                rows = rows.stream().map(r -> new GatewayRow(r.entityId(), r.type(), r.debit(), r.credit(), r.amount(), r.fee(), r.tax(),
                        r.settlementId(), "", r.settledAt(), r.paymentId())).toList();
                faults.add(new Fault(Kind.LATE_UTR, paid, 0, 0, 0, settlement, credit.ref()));
            }
            bank.add(credit);
            gateway.addAll(rows);
        }
        return new Files(csv("order_id,payment_id,amount", orders.stream().map(o -> List.of(o.orderId(), o.paymentId(), "" + o.amount())).toList()),
                csv("entity_id,type,debit,credit,amount,fee,tax,settlement_id,settlement_utr,settled_at,payment_id", gateway.stream().map(g -> List.of(
                        g.entityId(), g.type().name().toLowerCase(), "" + g.debit(), "" + g.credit(), "" + g.amount(), "" + g.fee(), "" + g.tax(),
                        g.settlementId(), g.utr(), g.settledAt().toString(), g.type() == GatewayType.PAYMENT ? "" : g.paymentId())).toList()),
                csv("txn_date,utr,credit", bank.stream().map(b -> List.of(b.date().toString(), b.utr(), "" + b.credit())).toList()), faults);
    }

    private String csv(String header, List<List<String>> rows) {
        List<String> lines = rows.stream().map(r -> String.join(",", r)).collect(Collectors.toCollection(ArrayList::new));
        Collections.shuffle(lines, random);
        return header + "\n" + String.join("\n", lines) + "\n";
    }

    private List<Integer> shuffled(int n) {
        List<Integer> all = new ArrayList<>(n);
        for (int i = 0; i < n; i++) all.add(i);
        Collections.shuffle(all, random);
        return all;
    }

    private Set<Integer> take(Iterator<Integer> picks, int most) {
        Set<Integer> chosen = new HashSet<>();
        for (int k = random.nextInt(most + 1); k > 0 && picks.hasNext(); k--) chosen.add(picks.next());
        return chosen;
    }
}
