package paisamatch;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import paisamatch.Engine.*;
import paisamatch.Generator.Fault;
import paisamatch.Rows.*;

class GeneratorSeedsTest {
    static final Rates RATES = new Rates(200, 18);

    record Parsed(List<Order> orders, List<GatewayRow> gateway, List<BankCredit> bank) {
        static Parsed of(Generator.Files f) {
            return new Parsed(CsvFiles.orders(f.orders().getBytes(StandardCharsets.UTF_8)),
                    CsvFiles.gateway(f.gateway().getBytes(StandardCharsets.UTF_8)), CsvFiles.bank(f.bank().getBytes(StandardCharsets.UTF_8)));
        }
        Result reconcile() { return Engine.reconcile(orders, gateway, bank, RATES); }
    }

    private static Map<String, Long> counted(Collection<Fault> faults) {
        return faults.stream().collect(Collectors.groupingBy(f -> f.kind() + " " + f.amount() + " " + f.rows() + " " + f.paymentsDiff() + "/" + f.bankDiff() + "/" + f.feeDiff(),
                TreeMap::new, Collectors.counting()));
    }

    @Test
    void engineReportsExactlyTheInjectedFaultsAcrossManySeeds() {
        Set<Kind> seen = EnumSet.noneOf(Kind.class);
        for (long seed = 0; seed < 3000; seed++) {
            Generator.Files files = Generator.generate(seed, RATES);
            Result result = Parsed.of(files).reconcile();
            List<Fault> reported = result.exceptions().stream().map(e -> new Fault(e.kind(), e.amount(), e.rows(), e.paymentsDiff(), e.bankDiff(), e.feeDiff())).toList();
            assertEquals(counted(files.faults()), counted(reported), "seed " + seed);
            files.faults().forEach(f -> seen.add(f.kind()));
        }
        assertEquals(EnumSet.of(Kind.DUPLICATE_GATEWAY_ROW, Kind.MISSING_ORDER, Kind.WRONG_FEE, Kind.REFUND_ABOVE_PAYMENT, Kind.SHORT_SETTLEMENT,
                Kind.LATE_UTR, Kind.UNEXPLAINED_CREDIT), seen, "the generator should exercise every injected kind");
    }

    @Test
    void duplicatesAreGeneratedBothPaidAndNotPaidByTheBank() {
        Set<Long> bankDiffs = new HashSet<>();
        for (long seed = 0; seed < 300; seed++) {
            Generator.generate(seed, RATES).faults().stream().filter(f -> f.kind() == Kind.DUPLICATE_GATEWAY_ROW).forEach(f -> bankDiffs.add((long) Long.signum(f.bankDiff())));
        }
        assertEquals(Set.of(0L, 1L), bankDiffs);
    }

    @Test
    void aMerchantWithNothingWrongSeesThreeZeroDifferences() {
        var gateway = List.of(EngineTest.pay("p1", 100_000, "s1", "U1"), EngineTest.pay("p2", 50_000, "s1", "U1"));
        var refund = new GatewayRow("r1", GatewayType.REFUND, 10_000, 0, 10_000, 0, 0, "s1", "U1", EngineTest.DAY, "p1");
        Result r = Engine.reconcile(List.of(EngineTest.order("p1", 100_000), EngineTest.order("p2", 50_000)), List.of(gateway.get(0), gateway.get(1), refund),
                List.of(new BankCredit(EngineTest.DAY, "U1", 97_640 + 48_820 - 10_000)), RATES);
        assertEquals(List.of(), r.exceptions());
        r.comparisons().forEach(c -> assertEquals(0, c.difference()));
    }

    @Test
    void rowOrderChangesNothing() {
        for (long seed = 0; seed < 200; seed++) {
            Parsed p = Parsed.of(Generator.generate(seed, RATES));
            Random random = new Random(seed);
            List<Order> o = new ArrayList<>(p.orders());
            List<GatewayRow> g = new ArrayList<>(p.gateway());
            List<BankCredit> b = new ArrayList<>(p.bank());
            Collections.shuffle(o, random);
            Collections.shuffle(g, random);
            Collections.shuffle(b, random);
            assertEquals(p.reconcile(), Engine.reconcile(o, g, b, RATES), "seed " + seed);
            assertEquals(Engine.fingerprint(p.orders(), p.gateway(), p.bank(), RATES), Engine.fingerprint(o, g, b, RATES));
        }
    }

    @Test
    void changingAnyAmountChangesTheFingerprint() {
        Parsed p = Parsed.of(Generator.generate(1, RATES));
        List<BankCredit> changed = new ArrayList<>(p.bank());
        changed.set(0, new BankCredit(changed.get(0).date(), changed.get(0).utr(), changed.get(0).credit() + 1));
        assertNotEquals(Engine.fingerprint(p.orders(), p.gateway(), p.bank(), RATES), Engine.fingerprint(p.orders(), p.gateway(), changed, RATES));
    }
}
