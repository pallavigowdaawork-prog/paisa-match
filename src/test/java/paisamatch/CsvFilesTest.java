package paisamatch;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class CsvFilesTest {
    static final String GATEWAY = "entity_id,type,debit,credit,amount,fee,tax,settlement_id,settlement_utr,settled_at,payment_id\n";

    static byte[] b(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    static String message(Runnable load) { return assertThrows(CsvFiles.BadFile.class, load::run).getMessage(); }

    @Test
    void acceptsBomCrlfQuotesAndBlankLinesAndExtraColumns() {
        var rows = CsvFiles.orders(b("﻿order_id,extra,payment_id,amount\r\n\r\n\"o1\",x,\"p1\",\"100\"\r\no2,y,p2,200"));
        assertEquals(2, rows.size());
        assertEquals(200, rows.get(1).amount());
    }

    @Test
    void rejectsNegativeDecimalExponentAndHugeAmountsWithTheLineNumber() {
        for (String bad : new String[] {"-5", "1.5", "1e3", "12,5", "0x10", "", "0", "100000000001", "99999999999999999999"}) {
            String msg = message(() -> CsvFiles.orders(b("order_id,payment_id,amount\no1,p1,100\no2,p2,\"" + bad + "\"\n")));
            assertTrue(msg.startsWith("orders.csv line 3: amount"), bad + " -> " + msg);
        }
    }

    @Test
    void rejectsWrongColumnCountMissingColumnBadDateBadIdAndEmptyFile() {
        assertTrue(message(() -> CsvFiles.orders(b("order_id,payment_id,amount\no1,p1\n"))).contains("line 2: expected 3 columns"));
        assertTrue(message(() -> CsvFiles.orders(b("order_id,amount\no1,5\n"))).contains("missing column 'payment_id'"));
        assertTrue(message(() -> CsvFiles.bank(b("txn_date,utr,credit\n2026-02-30,U1,5\n"))).contains("line 2: txn_date"));
        assertTrue(message(() -> CsvFiles.bank(b("txn_date,utr,credit\n2026-02-01,U 1,5\n"))).contains("line 2: utr"));
        assertTrue(message(() -> CsvFiles.bank(b(""))).contains("empty"));
        assertTrue(message(() -> CsvFiles.orders(b("order_id,order_id,payment_id,amount\n"))).contains("duplicate column"));
    }

    @Test
    void lineNumbersCountNewlinesInsideQuotes() {
        String msg = message(() -> CsvFiles.orders(b("order_id,note,payment_id,amount\no1,\"a\nb\",p1,5\no2,n,p2,x\n")));
        assertTrue(msg.contains("line 4"), msg);
    }

    @Test
    void rejectsUnterminatedQuoteStrayQuoteControlCharsAndBadUtf8() {
        assertTrue(message(() -> CsvFiles.orders(b("order_id,payment_id,amount\n\"o1,p1,5\n"))).contains("line 2"));
        assertTrue(message(() -> CsvFiles.orders(b("order_id,payment_id,amount\no\"1,p1,5\n"))).contains("quote"));
        assertTrue(message(() -> CsvFiles.orders(b("order_id,payment_id,amount\no1,p1,5\u0000\n"))).contains("control character"));
        assertTrue(message(() -> CsvFiles.orders(new byte[] {'a', (byte) 0xC3, 0x28})).contains("UTF-8"));
    }

    @Test
    void headerOnlyFileIsValidAndEmpty() {
        assertEquals(0, CsvFiles.orders(b("order_id,payment_id,amount\n")).size());
    }

    @Test
    void gatewayRowsMustAddUp() {
        assertTrue(message(() -> CsvFiles.gateway(b(GATEWAY + "p1,payment,0,950,1000,50,50,s1,U1,2026-03-01,\n"))).contains("line 2: a payment must"));
        assertTrue(message(() -> CsvFiles.gateway(b(GATEWAY + "r1,refund,100,0,100,0,0,s1,U1,2026-03-01,\n"))).contains("must name its payment"));
        assertTrue(message(() -> CsvFiles.gateway(b(GATEWAY + "r1,transfer,100,0,100,0,0,s1,U1,2026-03-01,p1\n"))).contains("type must be"));
        assertTrue(message(() -> CsvFiles.gateway(b(GATEWAY + "p1,payment,0,900,1000,50,50,s1,U1,2026-03-01,\np2,payment,0,900,1000,50,50,s1,U2,2026-03-01,\n")))
                .contains("line 3: settlement s1 already has UTR U1"));
    }

    @Test
    void settledAtMayBeUnixSecondsLikeRazorpaySends() {
        var rows = CsvFiles.gateway(b(GATEWAY + "p1,payment,0,900,1000,50,50,s1,,1772303400,\n"));
        assertEquals(java.time.LocalDate.of(2026, 3, 1), rows.get(0).settledAt());  // 2026-02-28T18:30Z is 2026-03-01 in India
    }

    @Test
    void validGatewayFileParses() {
        var rows = CsvFiles.gateway(b(GATEWAY + "p1,payment,0,900,1000,50,50,s1,,2026-03-01,\nr1,REFUND,100,0,100,0,0,s1,,2026-03-01,p1\n"));
        assertEquals(2, rows.size());
        assertEquals(800, rows.get(0).money() + rows.get(1).money());
    }
}
