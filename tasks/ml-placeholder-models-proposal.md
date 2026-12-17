# ML models with placeholder logic: proposal

Status: **decided, not started** (2026-12-17). Nothing in this note is built. The phase plan is in
`tasks/todo.md` under "Planned: AI/ML features".

## Decisions (interview, 2026-12-17)

| # | Question | Decision |
|---|---|---|
| D1 | Sanctions screening | **Integrate with LSEG World-Check One**, replacing the ML-only idea. It is a real control, not a placeholder model. |
| D2 | When to screen | **At onboarding and before every payment.** A party is screened when created and when its name or country changes. The beneficiary is re-screened before each payment runs; a CLEAR result is reused for 24 hours. |
| D3 | Possible match | **The payment is blocked outright** and rejected with "blocked: sanctions review". It is not held. |
| D4 | Who clears a match | **Nobody in Aperture.** Matches are resolved in World-Check itself, and Aperture picks up the resolution the next time it screens. Aperture has no button to clear a match. |
| D5 | Until credentials exist | **A real World-Check One client pointed at a WireMock stub** of the API. Going live means changing the URL and keys only. |
| D6 | Payment risk score HIGH | **The approver must enter a note.** The approval process doesn't change. |
| D7 | Document extraction | **Real, with Claude, from the start**, not a placeholder. |
| D8 | vam-five visibility | **On by default.** Every AI or ML feature carries a new, bright **AI mark** (a magic wand), on the new features and the existing ones: Copilot, uc05 route options and the file-ingest agent. |
| D10 | What the mark says | **One mark, one icon, the word "AI".** No model names and no kinds (Simulated, ML or Claude) anywhere in the UI; the Treasury Copilot is marked AI too. Simulated logic stays internal: the version `simulated-0` is recorded in `model_prediction` but not shown. |
| D9 | Build order | Shared parts and the AI mark, then **sanctions with the payment risk score**, then the rest. |

Defaults I chose myself, which the user can overrule:
- **Screening fails closed.** If World-Check is configured but unreachable or returns an error, the
  payment is blocked as "screening unavailable". If screening is not configured at all, the party
  shows "Not screened" and payments run as they do today.
- ~~The label is "Simulated"~~: superseded by D10, so every AI feature is labelled just "AI".
- **No ongoing-screening poll yet.** The re-screen before each payment already picks up a
  resolution made in World-Check. Add the poll when a party's status has to update without a
  payment.
- **The WireMock stub runs inside the backend**, behind `vam.sanctions.world-check.stub: true` (on by
  default). Local development runs without Docker, and the repo has no WireMock container, despite
  CLAUDE.md describing one for BaNCS. The stub uses the same mapping files a standalone WireMock would use.
- **World-Check contract (17 Dec):** the field-level schema is behind LSEG's sign-in, so the user chose
  to build to the best-known shapes: API v3 with OAuth 2.0. The facts from the public quick start are
  treated as verified; every other name is marked UNVERIFIED in `WorldCheckClient` and the stub
  mappings, to check before going live.

## Why

Kyriba sells three ML features inside its modules: Fraud Detection AI in Payments, Invoice AI in
Receivables Finance and Cash AI in Liquidity Planning. Aperture has an ML model for payment routing
(uc05) and none of the others.

This proposal puts each model in the place where it would run for real: on the same screens, with
the same data and the same audit trail. Each one starts with **placeholder logic**, so it can be
demonstrated now. A trained model can replace the placeholder later without changing the screens.

## Rules that apply to every placeholder

The codebase already sets the standard. `PartyService.runScreening` throws "no screening provider is
connected, so X cannot be marked clear" rather than fake a result. These placeholders follow the
same standard:

1. **Labelled as placeholders.** Every score carries `model: "<name>"` and
   `version: "placeholder-0"`. The UI shows a small "Placeholder model" tag next to it. A demo
   should never pass one off as a trained model.
2. **They only add caution.** A placeholder can flag, rank, warn or pre-fill a field. It can never
   clear, approve, skip a control or release a payment. A low score means "nothing to add", never
   "safe".
3. **Repeatable, not truly random.** The "random" part is a hash of the subject's id. The same
   payment gets the same score on every view and in every test, and demos don't change between
   rehearsal and the live run.
4. **True reasons.** Each score is built from real facts about the payment, such as "first payment to this
   beneficiary" or "amount 4.2× this vendor's median", and the hash adds noise on top. Every
   reason shown is true even when the score is invented.
5. **Every prediction is recorded with what actually happened.** That record is the training data
   for a real model.

## Shared parts (built once)

- **`ModelVerdict` record.** Fields: `model`, `version`, `score` (0 to 1), `band`
  (LOW/MEDIUM/HIGH), `reasons` (a list of factor and value pairs) and `at`. It mirrors uc05's
  route quote, which already returns an estimate with its top factors.
- **`model_prediction` table.** It is mapped as an `@Entity`, so `ddl-auto` creates it and no
  migration is needed. Columns:
  - `model`, `version`, `subject_type`, `subject_id`;
  - `score`, `band`, `reasons` (jsonb) and `features` (jsonb);
  - `created_at`;
  - `outcome` and `outcome_at`, filled in later from what actually happened: the invoice was paid
    on date X, or the payment was returned or confirmed as fraud.

  The outcome columns are the reason the table exists.
- **Config.** Each model gets `vam.ml.<model>.enabled` and `vam.ml.<model>.base-url`, following
  the uc05 routing pattern (`vam.routing.base-url`):
  - empty `base-url`: the placeholder runs;
  - `base-url` set: a real model service is called, behind a circuit breaker, falling back to the
    placeholder.

  There is no model registry, feature store or MLOps layer. Add those when a second real model
  exists.

## The models

### 1. Payment risk score ("payment screening")

- **What it is:** a fraud and anomaly score on each outgoing payment before it executes. Kyriba's
  equivalent is Fraud Detection AI.
- **Hooks:** the three ways a payment executes:
  - `TransactionService.makePayment` (around line 818);
  - `makePoboPayment` (line 1021) and `makeIhb6LegPoboPayment` (line 1260);
  - `PayablesService.executePayment` (line 377).

  One `PaymentRiskService.score(intent)` is called from a single shared pre-execution step. It is
  not copied into each path.
- **Placeholder features:** all are true facts read from existing tables.
  - first payment to this beneficiary, or the beneficiary's bank account added or changed
    recently, which is the classic sign of vendor-impersonation fraud;
  - amount compared with this beneficiary's or vendor's median, and how round the amount is;
  - beneficiary country not among this corporate's usual countries;
  - number of payments to the same beneficiary in the last 24 hours;
  - payment created outside business hours or at a weekend.

  The score is a weighted sum of these features plus hash noise.
- **What the user sees:**
  - LOW: nothing;
  - MEDIUM: a tag with its reasons in the Execute Payment modal and on the Payables row;
  - HIGH: the same, plus the approver must enter a note. It also creates a `PAYMENT_RISK` item in
    the Dashboard attention feed, which follows the same pattern as `HEDGE_RELEASED`.
- **Out of scope: sanctions screening.** Matching names against sanctions lists is a provider
  integration, not ML. A fake "clear" there is a compliance failure. It stays as the honest "not
  available" it is today.
- **Real model later:** gradient-boosted trees on `model_prediction` features, with labels from
  returns and confirmed-fraud flags. The bank can also plug in a vendor score through the same
  `base-url`.

### 2. Invoice AI: predicted payment date

- **What it is:** for each open receivable, the predicted date it gets paid, the probability it is
  paid by its due date, and the reasons. Kyriba's equivalent is Invoice AI.
- **Hook:** the receivables DTO gains `predictedPaidDate`, `onTimeProbability` and `reasons`, filled
  in by `InvoicePaymentModel`.
- **Placeholder features:**
  - this payer's real history from `ReceivablePayment`: average days late and how much it varies;
  - invoice size compared with the payer's usual invoice;
  - days already past due;
  - whether a dunning reminder was sent.

  With no history, the prediction is the due date plus hash noise of ±0 to 10 days, and the reason
  says "no payment history for this customer".
- **What the user sees:**
  - a "Likely paid" column on Receivables, sortable, with a probability tag;
  - receivables likely to be late in the attention feed ("likely late, consider a reminder");
  - in the Collections run, likely-late invoices listed first.
- **Effect on the cash forecast, an important choice.** Predicted dates must **not** be added to the
  forecast next to the aging engine's lines, because that would count each receivable twice. This
  is the same trap as the FX exposure double count fixed earlier. They appear instead as a
  comparison series ("Model view") on the forecast chart. See #4.
- **Real model later:** survival or regression model on days late, trained on
  `ReceivablePayment` history plus `model_prediction` outcomes.

### 3. Document extraction: invoice into a draft payable

- **What it is:** upload a supplier invoice (PDF or image) and get a pre-filled payable draft.
  Each field carries a confidence level. It extends what file-ingest does for structured files to
  single documents.
- **Hook:**
  - a new "Start from an invoice" action on CreatePayablePage;
  - backend `POST /payables/extract`, which returns fields with confidence and the evidence for each:
    supplier name, invoice number, issue and due dates, currency, net, tax and gross amounts, and
    supplier IBAN or account;
  - the form is pre-filled and each field shows its confidence: green, amber or red;
  - nothing is saved until the user submits the form as they do today.
- **Placeholder:**
  - the PDF text layer is read with regular expressions for invoice numbers, dates, ISO currency
    plus amount, and IBANs;
  - the supplier is matched to existing parties by name;
  - confidence is a fixed table per extraction method (regex match 0.7, party match 0.8), plus
    hash noise;
  - fields not found stay **blank**, never invented, because these feed a payment;
  - scanned images get "no text layer, enter manually".
  - This adds one dependency, Apache PDFBox; the backend has no PDF library today.
- **Guardrail:** if the extracted IBAN differs from the supplier's account on file, the field turns
  red and links to #1's "bank details changed" reason. This is the strongest demo moment.
- **Real model later:** Claude vision reading the PDF, returning structured fields. The Anthropic
  Java SDK is already used in `file-ingest-agent-service`, so this is the cheapest of the five to
  make real. It could skip the placeholder entirely if an API key is available on OCI.

### 4. Cash forecast: ML benchmark series

- **What it is:** a model-generated forecast shown next to the treasurer's forecast, to compare.
  Kyriba's equivalent is Cash AI.
- **Hook:** the `ForecastEngine` interface already exists, and `ForecastSource.ML` is already
  reserved ("Machine-learning model output"). A new `MlBenchmarkEngine` implements it. Its lines are
  stored but **excluded from the totals**, and drawn as a dashed "Model view" line with a band
  around it.
- **Placeholder:** the pattern engine's output multiplied by a hash-based drift of ±3 to 8%, with
  a band whose width grows with the horizon. Receivable inflows move to #2's predicted dates.
- **Shown on screen:** the gap between the treasurer's forecast and the model's ("model expects
  AED 1.2M less in week 3, mostly late receivables from X").
- **Real model later:** a gradient-boosting or Prophet-style model on daily flows per account. It
  is scored against actual flows through the forecast-versus-actual data that already exists.

### 5. Reconciliation match scorer (smallest)

- **What it is:** a learned confidence score for automatically matching incoming payments to
  invoices.
- **Hook:** `ReconciliationService` already scores matches against thresholds of 90, 70 and 50.
  The rule-based score becomes one input, and the placeholder adds name-similarity and
  amount-closeness features. The output keeps the same 0 to 100 scale and thresholds, so nothing
  downstream changes.
- **Worth it?** Low demo value: matching already looks intelligent. Build it last, or only when a
  labelled set of matches exists, since the user's manual matches are the labels.

## Not proposed

- **Sanctions or adverse-media screening as ML**: see #1.
- **A generic "AI insights" panel:** each score belongs on the screen where its decision is made.
- **Model training infrastructure:** nothing to train yet. Recording outcomes in
  `model_prediction` is the only preparation needed.

## Suggested order and size

| # | Model | Demo value | Size | Depends on |
|---|---|---|---|---|
| 0 | Shared parts: `ModelVerdict`, `model_prediction`, config | none on its own | S | none |
| 1 | Payment risk score | high, matches Kyriba | M | 0 |
| 3 | Document extraction | high, visible | M (+PDFBox) | 0; works best with 1 |
| 2 | Invoice AI | high, matches Kyriba | M | 0 |
| 4 | Forecast benchmark | medium | S | 2 |
| 5 | Reconciliation scorer | low | S | 0 |

S is about a day and M is about two to three days, each including tests and a live check.

## Open questions

1. Placeholder only, or make #3 real with Claude now? The SDK and key handling already exist in
   `file-ingest-agent-service`.
2. For a HIGH payment-risk score, is an approver note enough, or should it require a second
   approver? A second approver changes the approval flow and is more than a placeholder.
3. Should vam-five show these by default, or keep them behind `vam.ml.*.enabled` for demos only?
