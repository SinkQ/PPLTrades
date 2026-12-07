# Observation delivery and offer continuity

## Upload protocol

Upgrade the backend before the mod. The mod uses authenticated `GET /v2/observation-window` and `POST /v2/reports` or `POST /v2/sign-scans`. It never falls back to the legacy upload routes. Against an older backend, uploads stop with backoff and the bounded outbox retains pending records. On a rolling deployment, all upload routes for an origin must share the same database and signing secret. Do not downgrade a migrated database in place: restore a pre-upgrade backup if a rollback is necessary.

A capture gets a random nonce immediately. Before the first upload, the outbox binds it to a server-issued, account-scoped window and persists the resulting `v3-` observation ID. It never renews or regenerates that ID, including after a lost response or restart. The server verifies the immutable window in the ID. Receipts for new IDs can be pruned after seven days from the window's issuance; refreshing the submitted age cannot extend admission. The persisted pruning horizon also prevents replay after a server clock rollback. Changing the signing secret or sending a bound record to a different backend can yield a retry, not permission to rebind an old ID. Keep the signing secret stable across backend restarts and upgrades.

Capture ordering is separate: `captureClock` identifies one client process, `captureMs` is its monotonic capture time, and `ageMs` is elapsed capture age at dispatch. Live age does not use a client wall clock; after a client restart, stored local capture time is used only to estimate relative age. The server compares captures from the same reporter and clock directly. For unrelated clocks and untimed legacy captures, it compares server-side capture estimates, breaking ties by ingestion order. Unrelated observations cannot establish more exact ordering than their relative age estimates permit.

A successful versioned HTTP response has `ackVersion: 1` and an `outcomes` array with exactly one entry per distinct submitted `observationId`. Each entry has one of these `outcome` values:

| Outcome | Meaning / client action |
| --- | --- |
| `processed` | The observation was evaluated, and its receipt and any effects committed together. Includes stock-only updates, suppressed price samples, and valid but superseded captures. Remove it from the outbox. |
| `duplicate` | The same reporter, stream and ID already have a receipt. Remove it from the outbox without reapplying it. |
| `rejected` | A permanent refusal for this ID. Move it to bounded diagnostics with the machine-readable `reason`. |
| `retry` | Delivery was not confirmed. Retain the same ID; `reason` describes the condition. |

Counters such as `accepted` are not acknowledgement fields. A malformed, missing, unexpected-version, or incomplete outcome envelope settles nothing. A valid mixed envelope settles known terminal outcomes while keeping retryable entries in order. Oversize and explicit record-validation responses keep the existing prefix splitting behavior; envelope-wide failures and network errors do not acknowledge data.

## Compatibility and migration

- `/v1/reports` and `/v1/sign-scans` continue to accept existing clients and use the same new public ordering. Requests lacking IDs still have the original best-effort legacy semantics. Already queued opaque or `v2-` IDs can be sent unchanged on the new routes, retaining their original receipt namespace. Old `v2-` IDs still have their original timestamp-based expiry and clock checks for admission without a prior receipt; they cannot be given a new window without making pruned IDs replayable. If a legacy delivery cannot be admitted, the old route returns a non-success status and rolls back that batch rather than implying delivery.
- Opaque legacy IDs have no safe expiry. Existing exact receipts are preserved. Legacy clients with opaque IDs are supported up to the existing one-million-entry ledger; new opaque IDs at capacity require a client upgrade (HTTP 426 on the old routes, a diagnosed rejection for already queued opaque IDs on the new routes). Known IDs still get duplicate outcomes. New captures from upgraded clients always use the expiring format and do not consume this budget. Do not drop opaque receipts to reset the budget; that would make old deliveries new again.
- Startup imports old `shop_ingestions` ID receipts **before** backfilling expiry, recomputes the legacy count, applies the pruning horizon, and consumes the import source. A transaction covers the data, schema additions, and migration marker, so failures cannot leave half a backfill or reimport a pruned ID.

## Public offers

Both upload paths advance a public position head and comparable capture watermark in the same transaction as the receipt. This also happens when an observation creates no new price sample. The public head does not derive its authority from seller ownership. An older observation can be processed and acknowledged without changing what the market knows.

An observed break in terms or a withdrawal starts a new offer generation. Sign observations can establish terms and record a break, but cannot carry stock or be a price witness. After a break, an identical sign restoration is sign-only until newer relevant inventory is observed. Stock-only closes can update the inventory state without becoming price samples. Duplicate checks and price/reporting witnesses cannot reach back across generations.

Pre-upgrade inventory generations are reconstructed from retained report history. A surviving sign scan newer than the last inventory report is treated conservatively as a separate generation: the old database cannot prove it did not overwrite a withdrawal. Opening the barrel again refreshes stock; already overwritten sign transitions cannot be reconstructed.
