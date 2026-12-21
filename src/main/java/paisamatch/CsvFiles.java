package paisamatch;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;
import paisamatch.Rows.*;

/**
 * Reads the three CSV files. Any malformed row rejects the whole file with its line number, so nothing is half
 * loaded. Money is digits only (whole paise). Column names follow Razorpay's settlement reconciliation report.
 */
public final class CsvFiles {
    public static final long MAX_PAISE = 100_000_000_000L;
    public static final int MAX_ROWS = 50_000;
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final Pattern PAISE = Pattern.compile("[0-9]{1,12}");

    public static class BadFile extends RuntimeException {
        BadFile(String message) { super(message); }
    }

    /** One data line, with its physical line number for error messages. */
    private record Line(String file, int number, Map<String, String> cells) {
        BadFile bad(String message) { return new BadFile(file + ".csv line " + number + ": " + message); }

        String text(String column) { return cells.get(column); }

        String id(String column) {
            String value = text(column);
            if (!ID.matcher(value).matches()) throw bad(column + " must be 1-64 letters, digits, '_', '.' or '-', found '" + value + "'");
            return value;
        }

        String optionalId(String column) { return text(column).isEmpty() ? "" : id(column); }

        long paise(String column, long min) {
            String value = text(column);
            if (!PAISE.matcher(value).matches()) throw bad(column + " must be whole paise (digits only), found '" + value + "'");
            long paise = Long.parseLong(value);
            if (paise < min || paise > MAX_PAISE) throw bad(column + " must be between " + min + " and " + MAX_PAISE + " paise, found " + paise);
            return paise;
        }

        LocalDate date(String column) {
            try {
                if (text(column).matches("[0-9]{9,11}")) return Instant.ofEpochSecond(Long.parseLong(text(column))).atZone(INDIA).toLocalDate();
                return LocalDate.parse(text(column));
            } catch (DateTimeParseException e) {
                throw bad(column + " must be a date like 2026-03-31 or Unix seconds, found '" + text(column) + "'");
            }
        }
    }

    public static List<Order> orders(byte[] bytes) {
        return read("orders", bytes, "order_id", "payment_id", "amount").stream()
                .map(l -> new Order(l.id("order_id"), l.id("payment_id"), l.paise("amount", 1))).toList();
    }

    public static List<BankCredit> bank(byte[] bytes) {
        return read("bank", bytes, "txn_date", "utr", "credit").stream()
                .map(l -> new BankCredit(l.date("txn_date"), l.optionalId("utr"), l.paise("credit", 1))).toList();
    }

    public static List<GatewayRow> gateway(byte[] bytes) {
        Map<String, String> utrBySettlement = new HashMap<>();
        return read("gateway", bytes, "entity_id", "type", "debit", "credit", "amount", "fee", "tax",
                "settlement_id", "settlement_utr", "settled_at", "payment_id").stream().map(l -> {
            GatewayRow row = gatewayRow(l);
            String known = utrBySettlement.get(row.settlementId());
            if (!row.utr().isEmpty() && known != null && !known.equalsIgnoreCase(row.utr())) {
                throw l.bad("settlement " + row.settlementId() + " already has UTR " + known + ", found " + row.utr());
            }
            if (!row.utr().isEmpty()) utrBySettlement.put(row.settlementId(), row.utr());
            return row;
        }).toList();
    }

    private static GatewayRow gatewayRow(Line l) {
        String type = l.text("type").toLowerCase(Locale.ROOT);
        if (!type.equals("payment") && !type.equals("refund")) throw l.bad("type must be payment or refund, found '" + l.text("type") + "'");
        boolean payment = type.equals("payment");
        String entityId = l.id("entity_id");
        long amount = l.paise("amount", 1), debit = l.paise("debit", 0), credit = l.paise("credit", 0);
        long fee = l.paise("fee", 0), tax = l.paise("tax", 0);
        String paymentId = l.optionalId("payment_id");
        if (payment) {
            if (debit != 0 || credit != amount - fee - tax) throw l.bad("a payment must have debit 0 and credit = amount - fee - tax");
            if (!paymentId.isEmpty() && !paymentId.equals(entityId)) throw l.bad("a payment row's payment_id must be blank or equal entity_id");
        } else {
            if (credit != 0 || debit != amount || fee != 0 || tax != 0) throw l.bad("a refund must have credit, fee and tax 0 and debit = amount");
            if (paymentId.isEmpty()) throw l.bad("a refund must name its payment in payment_id");
        }
        return new GatewayRow(entityId, payment ? GatewayType.PAYMENT : GatewayType.REFUND, debit, credit, amount, fee, tax,
                l.id("settlement_id"), l.optionalId("settlement_utr"), l.date("settled_at"), payment ? entityId : paymentId);
    }

    private static List<Line> read(String file, byte[] bytes, String... required) {
        List<Rec> records = records(file, decode(file, bytes));
        if (records.isEmpty()) throw new BadFile(file + ".csv is empty");
        if (records.size() - 1 > MAX_ROWS) throw new BadFile(file + ".csv has more than " + MAX_ROWS + " rows");
        List<String> header = records.get(0).cells().stream().map(h -> h.trim().toLowerCase(Locale.ROOT)).toList();
        if (new HashSet<>(header).size() != header.size()) throw new BadFile(file + ".csv line " + records.get(0).line() + ": duplicate column name");
        for (String column : required) {
            if (!header.contains(column)) throw new BadFile(file + ".csv line " + records.get(0).line() + ": missing column '" + column + "'");
        }
        List<Line> lines = new ArrayList<>();
        for (Rec rec : records.subList(1, records.size())) {
            if (rec.cells().size() != header.size()) throw new BadFile(file + ".csv line " + rec.line() + ": expected " + header.size() + " columns, found " + rec.cells().size());
            Map<String, String> byColumn = new HashMap<>();
            for (int i = 0; i < header.size(); i++) byColumn.put(header.get(i), rec.cells().get(i).trim());
            lines.add(new Line(file, rec.line(), byColumn));
        }
        return lines;
    }

    private static String decode(String file, byte[] bytes) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            return text.startsWith("\uFEFF") ? text.substring(1) : text;
        } catch (CharacterCodingException e) {
            throw new BadFile(file + ".csv is not valid UTF-8");
        }
    }

    private record Rec(int line, List<String> cells) {}

    /** RFC 4180 records (quotes, doubled quotes, newlines inside quotes). Wholly empty lines are skipped. */
    private static List<Rec> records(String file, String text) {
        List<Rec> records = new ArrayList<>();
        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false, cellStart = true;
        int line = 1, startLine = 1;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') throw new BadFile(file + ".csv line " + line + ": control character");
            if (quoted) {
                if (c == '"' && i + 1 < text.length() && text.charAt(i + 1) == '"') { cell.append('"'); i++; }
                else if (c == '"') quoted = false;
                else { if (c == '\n') line++; cell.append(c); }
            } else if (c == '"' && cellStart) {
                quoted = true;
                cellStart = false;
            } else if (c == '"') {
                throw new BadFile(file + ".csv line " + line + ": unexpected quote inside a value");
            } else if (c == ',') {
                cells.add(cell.toString());
                cell.setLength(0);
                cellStart = true;
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                endRecord(records, cells, cell, startLine);
                cellStart = true;
                startLine = ++line;
            } else {
                cell.append(c);
                cellStart = false;
            }
        }
        if (quoted) throw new BadFile(file + ".csv line " + startLine + ": quote opened here is never closed");
        endRecord(records, cells, cell, startLine);
        return records;
    }

    private static void endRecord(List<Rec> records, List<String> cells, StringBuilder cell, int startLine) {
        if (cells.isEmpty() && cell.toString().isBlank()) {
            cell.setLength(0);
            return;
        }
        cells.add(cell.toString());
        records.add(new Rec(startLine, new ArrayList<>(cells)));
        cells.clear();
        cell.setLength(0);
    }
}
