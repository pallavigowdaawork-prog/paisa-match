package paisamatch;

import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import paisamatch.Engine.*;
import paisamatch.Rows.*;

/** Loads a set of three files as one run and keeps its result. The same three files (in any row order) are the same run. */
@Service
@Transactional
public class Runs {
    public record ExceptionView(long id, Kind kind, long amount, List<String> rows, String explanation,
                                long paymentsDiff, long bankDiff, long feeDiff, String resolvedBy, Instant resolvedAt, String note) {}

    public record RunView(long id, String label, Instant createdAt, List<Comparison> comparisons, List<ExceptionView> exceptions) {}

    public record Loaded(RunView run, boolean created) {}

    public record RunSummary(long id, String label, Instant createdAt, int exceptions, int open) {}

    private final JdbcClient db;
    private final Rates rates;

    Runs(JdbcClient db, Rates rates) {
        this.db = db;
        this.rates = rates;
    }

    public Loaded load(byte[] ordersCsv, byte[] gatewayCsv, byte[] bankCsv, String label) {
        List<Order> orders = CsvFiles.orders(ordersCsv);
        List<GatewayRow> gateway = CsvFiles.gateway(gatewayCsv);
        List<BankCredit> bank = CsvFiles.bank(bankCsv);
        String fingerprint = Engine.fingerprint(orders, gateway, bank, rates);
        Long existing = find(fingerprint);
        if (existing != null) return new Loaded(get(existing), false);

        Result result = Engine.reconcile(orders, gateway, bank, rates);
        Long id = db.sql("insert into run (fingerprint, label) values (?, ?) on conflict (fingerprint) do nothing returning id")
                .params(fingerprint, label).query(Long.class).optional().orElse(null);
        if (id == null) return new Loaded(get(find(fingerprint)), false);
        int position = 0;
        for (Comparison c : result.comparisons()) {
            db.sql("insert into comparison (run_id, position, name, left_total, right_total, difference, explained) values (?, ?, ?, ?, ?, ?, ?)")
                    .params(id, position++, c.name(), c.left(), c.right(), c.difference(), c.explained()).update();
        }
        for (Exc e : result.exceptions()) {
            db.sql("insert into exception_item (run_id, kind, amount, refs, explanation, payments_diff, bank_diff, fee_diff) values (?, ?, ?, ?, ?, ?, ?, ?)")
                    .params(id, e.kind().name(), e.amount(), e.rows().toArray(String[]::new), e.explanation(), e.paymentsDiff(), e.bankDiff(), e.feeDiff()).update();
        }
        return new Loaded(get(id), true);
    }

    public Loaded loadSample() {
        Generator.Files sample = Generator.generate(Generator.SAMPLE_SEED, rates);
        return load(bytes(sample.orders()), bytes(sample.gateway()), bytes(sample.bank()), "Sample data (synthetic)");
    }

    public RunView get(long id) {
        var run = db.sql("select label, created_at from run where id = ?").param(id)
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getTimestamp(2).toInstant())).optional()
                .orElseThrow(() -> new NoSuchElementException("no run " + id));
        List<Comparison> comparisons = db.sql("select name, left_total, right_total, difference, explained from comparison where run_id = ? order by position")
                .param(id).query((rs, n) -> new Comparison(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5))).list();
        List<ExceptionView> exceptions = db.sql(EXCEPTION_SQL + " where run_id = ? order by id").param(id).query(Runs::exception).list();
        return new RunView(id, run.getKey(), run.getValue(), comparisons, exceptions);
    }

    public List<RunSummary> list() {
        return db.sql("""
                select r.id, r.label, r.created_at, count(e.id), count(e.id) filter (where e.resolved_at is null)
                from run r left join exception_item e on e.run_id = r.id group by r.id order by r.id desc""")
                .query((rs, n) -> new RunSummary(rs.getLong(1), rs.getString(2), rs.getTimestamp(3).toInstant(), rs.getInt(4), rs.getInt(5))).list();
    }

    public ExceptionView resolve(long id, String by, String note) {
        if (by == null || by.isBlank() || note == null || note.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "resolving needs your name and a note saying why");
        }
        if (by.length() > 100 || note.length() > 1000 || by.indexOf('\0') >= 0 || note.indexOf('\0') >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "the name may be 100 characters and the note 1,000, with no NUL characters");
        }
        int changed = db.sql("update exception_item set resolved_by = ?, resolved_at = now(), resolution_note = ? where id = ? and resolved_at is null")
                .params(by.trim(), note.trim(), id).update();
        ExceptionView view = db.sql(EXCEPTION_SQL + " where id = ?").param(id).query(Runs::exception).optional()
                .orElseThrow(() -> new NoSuchElementException("no exception " + id));
        if (changed == 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "already resolved by " + view.resolvedBy());
        log(id, "resolved", by.trim(), note.trim());
        return view;
    }

    /** Undo a resolution. The log keeps both events, so who resolved and who undid it is never lost. */
    public ExceptionView reopen(long id, String by) {
        if (by == null || by.isBlank() || by.length() > 100 || by.indexOf('\0') >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "undoing needs your name (up to 100 characters)");
        }
        int changed = db.sql("update exception_item set resolved_by = null, resolved_at = null, resolution_note = null where id = ? and resolved_at is not null")
                .param(id).update();
        ExceptionView view = db.sql(EXCEPTION_SQL + " where id = ?").param(id).query(Runs::exception).optional()
                .orElseThrow(() -> new NoSuchElementException("no exception " + id));
        if (changed == 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "it is not resolved");
        log(id, "reopened", by.trim(), null);
        return view;
    }

    private void log(long id, String action, String by, String note) {
        db.sql("insert into resolution_log (exception_id, action, by_name, note) values (?, ?, ?, ?)").params(id, action, by, note).update();
    }

    private Long find(String fingerprint) {
        return db.sql("select id from run where fingerprint = ?").param(fingerprint).query(Long.class).optional().orElse(null);
    }

    private static final String EXCEPTION_SQL =
            "select id, kind, amount, refs, explanation, payments_diff, bank_diff, fee_diff, resolved_by, resolved_at, resolution_note from exception_item";

    private static ExceptionView exception(java.sql.ResultSet rs, int n) throws SQLException {
        Array refs = rs.getArray(4);
        var resolvedAt = rs.getTimestamp(10);
        return new ExceptionView(rs.getLong(1), Kind.valueOf(rs.getString(2)), rs.getLong(3), List.of((String[]) refs.getArray()),
                rs.getString(5), rs.getLong(6), rs.getLong(7), rs.getLong(8), rs.getString(9), resolvedAt == null ? null : resolvedAt.toInstant(), rs.getString(11));
    }

    static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
