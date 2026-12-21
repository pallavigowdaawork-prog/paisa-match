package paisamatch;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import paisamatch.Engine.Result;

/** Damages generated files at random. Each result must be a clear rejection with a line number, or a balanced result. */
class MutationFuzzTest {
    static final String[] GARBAGE = {"", "-1", "0", "1.5", "x", "99999999999999999999", "2026-13-40", "refund", "payment", "pay_0001"};

    static String mutate(String csv, Random random) {
        List<String> lines = new ArrayList<>(List.of(csv.split("\n")));
        for (int times = 1 + random.nextInt(4); times > 0 && lines.size() > 2; times--) {
            int at = 1 + random.nextInt(lines.size() - 1);
            String[] cells = lines.get(at).split(",", -1);
            switch (random.nextInt(6)) {
                case 0 -> lines.remove(at);
                case 1 -> lines.add(at, lines.get(at));
                case 2 -> { int c = random.nextInt(cells.length); cells[c] = GARBAGE[random.nextInt(GARBAGE.length)]; lines.set(at, String.join(",", cells)); }
                case 3 -> { int c = random.nextInt(cells.length); cells[c] = cells[c].matches("[0-9]{1,12}") ? "" + (Long.parseLong(cells[c]) + random.nextInt(3) - 1) : cells[c]; lines.set(at, String.join(",", cells)); }
                case 4 -> { String other = lines.get(1 + random.nextInt(lines.size() - 1)); lines.set(at, other.split(",", -1).length == cells.length ? other : lines.get(at)); }
                default -> lines.add(at, "rfnd_x" + at + ",refund,500,0,500,0,0,setl_" + random.nextInt(40) + ",,2026-01-01,pay_0001");
            }
        }
        return String.join("\n", lines) + "\n";
    }

    static <T> List<T> parse(Function<byte[], List<T>> parser, String csv, List<String> rejections) {
        try {
            return parser.apply(csv.getBytes(StandardCharsets.UTF_8));
        } catch (CsvFiles.BadFile e) {
            assertTrue(e.getMessage().matches(".*\\.csv line \\d+: .*|.*\\.csv has more than.*"), e.getMessage());
            rejections.add(e.getMessage());
            return List.of();
        }
    }

    @Test
    void damagedFilesAreRejectedWithALineOrStillBalance() {
        int accepted = 0, rejected = 0;
        for (long seed = 0; seed < 2500; seed++) {
            long at = seed;
            Random random = new Random(seed);
            Generator.Files f = Generator.generate(seed % 300, GeneratorSeedsTest.RATES);
            List<String> rejections = new ArrayList<>();
            var orders = parse(CsvFiles::orders, random.nextBoolean() ? mutate(f.orders(), random) : f.orders(), rejections);
            var gateway = parse(CsvFiles::gateway, random.nextBoolean() ? mutate(f.gateway(), random) : f.gateway(), rejections);
            var bank = parse(CsvFiles::bank, random.nextBoolean() ? mutate(f.bank(), random) : f.bank(), rejections);
            if (!rejections.isEmpty()) { rejected++; continue; }
            accepted++;
            Result result = Engine.reconcile(orders, gateway, bank, GeneratorSeedsTest.RATES);
            assertTrue(result.exceptions().stream().allMatch(e -> e.amount() >= 0 && !e.rows().isEmpty() && !e.explanation().isBlank()), "seed " + at);
            result.comparisons().forEach(c -> assertEquals(c.difference(), c.explained(), "seed " + at));
        }
        assertTrue(accepted > 300 && rejected > 300, accepted + " accepted, " + rejected + " rejected: the mutations should hit both paths");
    }
}
