# paisa-match

A merchant who sells online has three records of the same money: their own orders, the payment gateway's settlement report and the bank statement. The three totals rarely agree, and finding out why means going through them line by line. paisa-match does that: it matches the three files, explains every difference down to the paisa, and lets you rule each one off once you have checked it. Java 21, Spring Boot 4.2, Postgres 16, Flyway, Angular 22 (one page).

![An open account book with two statements, orders to gateway and gateway to bank, where each kind of difference is one line with a bar drawn to scale and its amount in a red-ruled money column](docs/book-with-differences.png)

When the three agree, both pages close with a double rule ([a healthy week](docs/healthy-week.png)). The pictures show invented data.

## Run it

Needs Docker, and for the tests only Java 21. From this folder:

```
sh mvnw test                 # engine, CSV and fuzz tests; needs no database (the first run downloads Maven and dependencies)
docker compose up --build    # Postgres on 127.0.0.1:5435, app and screen on http://127.0.0.1:8105
docker compose down -v       # stop it and delete the database volume (needed after upgrading from an earlier version of this schema)
```

Open http://127.0.0.1:8105: the synthetic sample opens by itself, and "Bring in another period" takes your own three files. The sample files can be downloaded from `/api/sample/orders.csv`, `gateway.csv` and `bank.csv`. API: `POST /api/runs` (multipart `orders`, `gateway`, `bank`), `POST /api/runs/sample`, `GET /api/runs`, `GET /api/runs/{id}`, `POST /api/exceptions/{id}/resolve` with `{"by","note"}`, `POST /api/exceptions/{id}/reopen` with `{"by"}` (undo; both are kept in the `resolution_log` table, to be read `order by id`).

## Input

Whole paise, digits only, one header line, any extra columns ignored.

- `orders.csv`: `order_id, payment_id, amount` (captured orders and the payment that paid them).
- `gateway.csv`: `entity_id, type, debit, credit, amount, fee, tax, settlement_id, settlement_utr, settled_at, payment_id`. These are field names of Razorpay's settlement reconciliation API (https://razorpay.com/docs/payments/settlements/reconciliation). A payment row must have `credit = amount - fee - tax`; a refund row has `debit = amount` and names its payment in `payment_id`. `settled_at` is `YYYY-MM-DD` or Unix seconds (read as India time).
- `bank.csv`: `txn_date, utr, credit`. These two files' column names are my own, not a bank's or Razorpay's format.

A malformed row rejects its whole file with the file name and line number; nothing is stored.

## How matching works

All of it is in `Engine.java` (plain Java, no Spring) and reads in the order it runs.

1. Orders to gateway payments by payment ID: missing on either side, amount differs, repeated lines (of several copies the original is the one whose amount agrees with the other file), one order paid by two payments. Refunds are their own rows and are normal; only refunds that add up to more than their payment are reported.
2. Fee and GST on every payment against `paisa.fee-basis-points` (200) and `paisa.gst-percent` (18), rounded half up, compared to the paisa.
3. Gateway rows grouped by `settlement_id`; the net (payments minus refunds) against one bank credit. By UTR (trimmed, case ignored; of several credits with one UTR the exact amount first). If either side has no UTR: the one unclaimed credit of exactly that amount dated 0 to 3 days after the settlement, and only if no other settlement could claim it as well. If the report repeats a line, the credit is compared with the net both with and without the repeats and the nearer is used, so a repeat the bank did not pay is one duplicate, not also a short settlement. A settlement netting to zero needs no credit; below zero it is carried forward.

Exception types: MISSING_ORDER, MISSING_PAYMENT, AMOUNT_MISMATCH, DUPLICATE_ORDER, PAID_TWICE, DUPLICATE_GATEWAY_ROW, REFUND_ABOVE_PAYMENT, WRONG_FEE, SHORT_SETTLEMENT (the bank paid a different amount, short or over), LATE_UTR (matched by amount, UTR to be confirmed), SETTLEMENT_NOT_IN_BANK, CARRIED_FORWARD, UNEXPLAINED_CREDIT. Each has an amount, the rows involved, one sentence, and the signed difference it accounts for in each comparison.

Three comparisons are computed straight from the files, independently of the matching: orders total against gateway payments total; gateway net (credit minus debit) against bank credits total; fees and GST charged against fees and GST expected. A healthy merchant sees three zero differences and no exceptions. In every run the difference in each comparison must equal the sum of what the exceptions account for, or the run fails with a 500 and a message saying which comparison and by how much; the database checks it too. A wrong fee on a repeated line is reported on the original line, and the repeat's share of it is carried by its duplicate exception. Rows are sorted before matching and runs are keyed by a hash of the sorted rows, so row order changes nothing and loading the same three files again returns the same run (200 instead of 201), keeping its resolutions.

The screen is two facing statements (orders to gateway with the fee check at its foot, gateway to bank); every step is drawn from the exceptions' own differences, so the steps always add up to the gap. Ruling an entry off needs a name (up to 100 characters) and a note (up to 1,000) and stores them with the time; undoing keeps the earlier ruling in the log. The name is typed text: there is no login.

## Tests

`GeneratorSeedsTest` makes files from 3000 seeds with injected faults (late UTR, short settlement, duplicate both paid and not paid by the bank, missing order, wrong fee, refund above the payment, unexplained credit, with ordinary refunds as background) and requires the engine's exceptions to equal the injected list exactly: kind, amount, rows and the three differences. `EngineTest` holds hand-worked cases with the expected exceptions and sentences written out. `MutationFuzzTest` damages generated files at random and requires either a rejection with a line number or a result whose comparisons are explained. All data is synthetic; none is a real bank's or Razorpay's.

## Known limits

- Only `payment` and `refund` rows; Razorpay's `transfer` and `adjustment` rows are rejected. Rows without a `settlement_id` (not yet settled) are rejected.
- Bank debits are not modelled. Currency is not modelled (one currency assumed).
- One fee rate for everything; real fees vary by payment method.
- Duplicates are recognised by entity ID alone, so a duplicate exception names the same row ID as the original.
- Up to 50,000 rows per file and 1,000,000,000 rupees per row, so every total stays exact in the browser.
- Storage keeps results, not the uploaded rows. The tests need no database. Loading the same files twice, resolving, undoing and undoing again are checked by the CI smoke job against the compose stack; nothing automated checks the `resolution_log` rows or that a resolution survives a restart.
- Fees are checked to the paisa, so a gateway that rounds differently from half-up on the configured rates would raise many WRONG_FEE exceptions.
- A negative balance carried forward and taken from the next settlement is reported as a shortfall there, as well as being reported on its own.
- A refund whose payment is not in the files is not reported, since the payment may have settled earlier.
- A changed file makes a new run; resolutions do not carry over to it.
- If a settlement has repeated lines and a second bank-side fault, the bank's amount may be read against the wrong baseline; the generator never combines them.
- Fee check, UTR rule and the sentences are not validated against a real Razorpay export.
