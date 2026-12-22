# AI context — Enrosed ERP backend

Handover document for any AI assistant (or human) continuing this codebase.
Read this first; the git log tells the same story in finer grain.

## Quotation writing and incoming mail (2026-12-21)

- The staff-only quote writer offers short history excerpts at GET /api/quote-send-ai/{id}/context. Earlier documents belong to the same customer. Mail must be in a visible conversation, addressed to or from a uniquely linked contact. The client can select up to eight background keys. Advice and writing resolve the selected keys again for the current staff member. Opening the sheet does not call the model.
- POST /api/quote-send-ai/{id}/advice compares eligible quote points with the selected background. Only valid point keys reach the picker. Advice cannot trigger a login or a send. The optional context on /message carries source keys, the quote stamp, goal and voice. Only current ERP facts count as numeric evidence. The Dutch review and prior messages never become extraMessage.
- POST /api/inbox/ai/fields reads one verified quote or a single linked addressee, without a model call. It exposes a bounded set of labelled values and field types. No draft text is needed. The clients apply the selected values locally.
- GET /api/inbox/push/recent sets a silent server-time baseline on first use. Later reads return identifiers for recent eligible unread mail, scoped to visible mailboxes, assignments and hidden senders. Mail web push can omit the sender and message snippet per device. No schema or key changes.

## What this is

Internal sales & sourcing ERP for **Enrosed BV**, a Belgian wholesaler of
preserved and soap roses (brand: "Enrosed London"). Built for use at trade
fairs (Aalsmeer) on a phone: quotes are drafted at the table while the
customer watches, so screens are mobile-first and purchase figures can be
hidden at a double-tap.

- Company: Enrosed BV · Vekeblok 17, 2400 Mol, Belgium · BE 1034.273.386
- Contact: hello@enrosed.com · public B2B website: https://enrosed.com (EN at `/`, 8 prefixed locales)
- Frontend repo: `enrosed-erp-frontend` (Angular 22, Vercel)
- This repo deploys to Railway via the `Dockerfile` (Java 25 multi-stage)

## Standing conventions (agreed with the owner)

- **Code and code comments in English.** UI texts and user-facing strings
  are Dutch (the owner works in Dutch). Commit messages in English.
- Commits are grouped per topic ("aparte commits" per feature batch).
- **Translations never live in code.** They are CSV resources under
  `src/main/resources/i18n/` (document-text.csv, colour-names.csv,
  payment-terms.csv, unit-names.csv), 9 languages: NL FR EN DE ES PL PT TR
  EL. A parity test
  fails when any language misses a key. The document-text bundle is an API
  contract: the customer portal (frontend) consumes it via
  `PortalResource`, so keys that look unused in this repo are not dead.
- Dictionaries (colours, payment terms) translate known Dutch keys and
  pass unknown input through untouched.

- **Every amount reads two decimals, rounded up at the third (owner, 2026-12-17; replaces the
  three-decimal piece prices of 2026-09-08).** `shared/DocumentFormat.cents` is the rule: the size is
  rounded up with a hair of tolerance (1e-9), so 17.2763 reads 17,28, 3.4205 reads 3,43, 2.5 reads 2,50,
  a stored 2-decimal amount never climbs a cent, and -12.341 reads -12,35. `eur`, `money`, `unit`,
  `moneyUnit`, `DocumentText.money`, `PartnerSaleTexts.euro/unitEuro`, `ClosingNotices.euro`, the
  purchase-payments and stock-closing PDFs, `ProductListPdf`, the catalogue prices and every mail,
  push and activity sentence go through it. Never three or four decimals again, also not in ranges
  (`PdfPurchaseRenderer.rangeText` prints one figure when both ends read the same).
  - Only what is shown changes: stored prices keep their decimals (a container-cost line 0.9564, a
    converted purchase price 0.602753), quantity x price keeps using them, totals, VAT, payments,
    stock values and landed costs are untouched; the Excel files keep exact numbers.
  - On a document for someone outside a stored unit price that is not whole cents gets "≈ "
    (`DocumentFormat.approxUnit` / `approxMoneyUnit`: quote, invoice, credit note lines and free lines,
    the purchase price columns of the purchase PDFs; "ca." lines keep their own word).
  - Prices the ERP works out itself are rounded up to the cent: `Product.costPlusMarkup` (exact
    BigDecimal, no division, so an exact price never gains a cent) feeds `calculateSalesPriceEur` and
    `SalesPricingCalculator.unitPriceFor`; the catalogue's piece price from a display price rounds up.
  - One moment decides both the price of a line without its own price and the look of the PDF:
    `sales.domain.LeftConcept.moment`, the first VERSTUURD or UITGEREIKT event since the document was
    last put back on concept (HEROPEND, VOORSTEL_OVERGENOMEN); without such events sentAt, else the
    moment staff noted an agreement outside the link (GETEKEND), else the document date. Mailing an
    issued invoice later never moves it. A concept has no moment and reads by the rule of now, so
    issuing never changes a figure. Before `DocumentFormat.LEGACY_UNTIL` (the release of this rule): cost +
    markup half up, and the PDF keeps its three-decimal prices and the old "≈ 0,983" piece hint
    (`DocumentFormat.legacyUnit`, `legacyDecimals` in quote.html). Lines are priced live on every
    render, so this keeps old documents as they left.
  - The calculator gets the moment in `SalesPricingCalculator.Context.leftConcept`. `SalesOrderService`
    reads it only for a document that is no concept and has a line that follows cost + markup
    (`SalesPricingCalculator.followsCostPlusMarkup`): one history read per document, one for a whole
    page in `priceAll` (`Events.findByOrders`), none otherwise. The portal's product list reads it once
    (`SalesOrderService.leftConcept`).
  - An invoice made from a quote that left before LEGACY_UNTIL takes over the quoted unit price on its
    cost + markup lines (`SalesOrderService.withQuotedPrices`), so quote and invoice show the same.
  - Purchase order PDFs: line totals and the currency and euro totals are rounded half up to the cent
    (`Money.money`), as the order on screen; only piece prices round up.
  - The batch check (`StockBatchViews`, "rekent nu") compares the batch cost and today's calculation
    as shown (`DocumentFormat.cents`); the largest change is the difference of the two shown prices.
  - The landed cost that "Kostprijzen toepassen" writes stays exact with four decimals.
  - A credit price typed as the invoiced piece price rounded up (3,43 for 3.4205) means that exact
    price (`SalesOrderService.exactCreditPrice`, at creation and on every concept save).

## Structured communications on sales invoices (2026-12-20)

- `SalesOrderService.numberOnLeave` assigns the final number. On that first transition the locked
  `OrderAdapter.save` also assigns `sales_order.structured_reference` to an invoice, including partner,
  advance and final invoices. The migration adds a nullable unique field and leaves numbered documents
  alone. Reopening, resending, instalments and changes to a number prefix keep the original value.
  A quote, unnumbered draft or credit note never gets one. A new copy takes its own reference at issue.
- `PaymentReference.forInvoice` adds 1,000,000,000 to the unique sales order id and appends the two
  Belgian check digits (modulo 97, 0 becomes 97). `SalesOrder.structuredReference` is read-only.
  `paymentReference()` keeps the old normalised invoice number on legacy documents. The customer PDF,
  account copy, invoice email, reminders and Odoo test draft use the same reference. The Odoo marker
  remains in `ref`. The external invoice workflow does not send anything on issue.
- `BankStatementService.suggestions` checks the incoming communication before comparing amounts.
  An ambiguous, invalid, conflicting or unknown OGM stays for review. Existing unlinked receipts
  take precedence. The bank line keeps its own text. Suggestions do not allocate or mark paid.
  Web and native ERP also compute suggestions locally. Keep all three readers in sync.
  Supplier references remain as provided by the supplier.

## Website stock notices (2026-12-18)

The staff-only `PUT /api/product-families/{id}/website-stock` changes the selected
member IDs together under the family and product locks. The whole-series action
sends every current member. A later addition starts on automatic availability.
These notices never change inventory, order eligibility or channel visibility.
In the admin member and public WEBSITE variant projections, `websiteStock` absent
or null follows inventory, an object with no dates means temporarily unavailable,
and `expectedFrom` with optional `expectedUntil` are inclusive calendar dates.
The website shows estimates and requires a staff reset for actual availability.
Every change uses the ordinary catalogue revision and website rebuild queue.

## Architecture

Quarkus 3.38 on Java 25
(`JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home`,
run `mvn quarkus:dev`). There are no automated tests: Emre had them all
removed on 2026-10-28; do not write or run tests, check changes by building
and trying them live. Hexagonal-lite per feature:

```
be.enrosed.catalog | sales | sourcing | shared
   domain/        records, no framework
   application/   services, ports (in/out interfaces)
   adapter/in     REST resources (Basic auth: named staff principals, RolesAllowed)
   adapter/out    Panache entities+mappers, PDF renderers, mail, market
```

**Security rule (since the partner portal, 2026-11-10):** a second kind of login exists, the
partner (role `partner`, never `admin`). Every staff resource stays `@RolesAllowed("admin")`
(`AdminIdentityProvider.ADMIN_ROLE`); never put `@Authenticated`, `@RolesAllowed("**")` or the
`partner` role on a staff resource, and never list a partner username in `ENROSED_ADMIN_ACCOUNTS`.
Only `/api/auth/me`, `POST /api/auth/session` and `/api/partner-portal/*` admit a partner. See
"Partnerportaal (Verhoeven), 2026-11-10" at the end.

Dev DB: H2 file (`./data`, schema update). Prod: Postgres via PG* env vars
(Railway). Domain types are records; construction goes through services;
`withStatus`-style copy helpers keep transitions in one place.

## Domain scenarios (the business rules, as discussed)

### Sales / quotes
- **Shared invoice numbering**: set company `invoiceNumberPrefix=F`,
  `partnerInvoiceNumberPattern=F-{jaar}-{nr}` and clear
  `partnerInvoiceNextNumber` to put ordinary, advance and partner invoices in
  one `F-<year>-0001` series. Use exactly `{nr}` here, without a digit suffix,
  so both paths also continue earlier letter prefixes. Existing document
  numbers and their IDs stay unchanged; quotes and credit notes keep their
  own series. `Orders.lockNumbers()` holds the dedicated PostgreSQL transaction
  advisory lock (H2 transaction-lifetime lock in tests) while selecting the
  next number or checking a manually entered number, until save and commit.
  Deleted and cancelled rows still reserve their numbers. A rolled-back
  creation does not consume a number. No schema migration is required.
- **Container sale margins**: `createFromPurchaseOrder` keeps the configured
  container price (including `extraRevenueEur`) as the sale price, but removes
  each landed-cost line's allocated `extraRevenueEur` from `unitCostEur`.
  The remaining external cost is frozen on the sale and copied to its invoice;
  editing without a replacement cost preserves it. On an ordered container
  this remains a cost estimate, not a reconciliation of actual payments.
- **Final invoice PDFs** label their financial total as total including VAT;
  only the payment panel states the remaining claim, so a paid final invoice
  never labels its original total as money still due.
- Lifecycle: CONCEPT → VERZONDEN (mail with PDF + portal link) → customer
  BEKEKEN → AKKOORD (digital signature, name recorded) or AFGEWEZEN
  (rejected quotes can be reopened).
- **Portal link = a quotation that was sent.** The portal shows prices, a
  priced PDF and the price list, so a token only opens a document staff
  sent (`sentAt` set; `QuoteService.send` stores token and `sentAt` in one
  save, and nothing else may make a token). `QuoteService.cancel` with
  "Klant verwittigen": a sent quote is mailed with its link and the link
  shows it as cancelled; a request that never went out (website request,
  untaken web order) is mailed without a link and gets no token.
  `SalesLifecycle.neverSent` (CONCEPT or GEANNULEERD without `sentAt`)
  makes `QuoteService.byToken` answer the same 404 as an unknown token on
  every `/api/portal/{token}` route; this also kills the tokens the
  cancellation mail used to make for such requests. A reopened sent quote
  keeps the "being updated" refusal. The link belongs to the customer the
  quote was sent to: `send` only keeps a token when `sentAt` is set (a
  first sending always makes its own), `SalesOrderService.update` drops the
  token when the customer changes, and `cancel` never makes one.
- **Cancelled as an unsent draft shows nothing** (2026-10-08). There is no
  stored copy of what was sent, so a sent quote that staff reopened (or an
  adopted proposal: CONCEPT with `sentAt`) and cancelled before sending it
  again holds edits the customer never got. From that cancel every
  `/api/portal/{token}` route (page, products, photo, PDF, accept, reject,
  propose, withdraw) answers 409 "Deze offerte is geannuleerd." plus the
  message staff wrote, never a figure; the cancellation mail goes without
  the portal link, `activePortalUrl` is empty (staff PDF, portal-link).
  Staff keep the document in their own API. Also when nothing was edited:
  the rule is the state at the cancel, not a diff. No column: the signal is
  `QuoteService.cancelledAsUnsentDraft`, read from `quote_event` newest
  first - of VERSTUURD / HEROPEND / VOORSTEL_OVERGENOMEN the latest is not
  VERSTUURD. Rows cancelled earlier are read the same way; a row without
  such a step after its last sending stays visible. Whoever adds another
  way back to CONCEPT for a sent quote must record one of those events (or
  extend `BACK_TO_DRAFT`). A quote cancelled as it was sent is unchanged:
  page, PDF and mail link. Both refusals of a customer's link are a
  `PortalRefusal` (a `BusinessRuleException`, mapped in
  `BusinessRuleMapper`): 409 `{status, code, message, language, timestamp}`
  with `code` `QUOTE_BEING_UPDATED` (reopened or adopted, not sent again;
  also the accept of a website order whose mailed terms changed, there
  without `language`) or `QUOTE_CANCELLED` (cancelled as an unsent draft).
  `message` is the Dutch sentence as before; `QUOTE_CANCELLED` adds
  `cancellationMessage`, what staff wrote exactly as typed, only when
  there is one (the key is absent otherwise, never null); `language` is the
  code on the customer's file (absent when it cannot be read). The ERP
  page `offerte/:token` words both by the code in that language; a 404 has
  no code. Every route answers this as `application/json`: the photo and PDF
  routes catch the refusal of `byToken` themselves (`refusalAsJson`),
  because through the mapper it left as a printed map under
  `application/pdf`. The portal page (frontend) still shows its fixed "link
  no longer valid" text for any failed load, not the message of the
  refusal: showing a 409's message there is a frontend change.
- **The same rule in the customer's account** (`AccountDocuments`, routes
  `/api/v1/public/account/documents`): its own rule is "sent and not a
  concept", which the cancel makes true again. A plain quotation cancelled
  as an unsent draft is in no list, has no detail and no PDF (404), as
  while it was the reopened draft - also for the customer it was relinked
  to. A website order of the customer stays listed as CANCELLED, shown
  `AS_ORDERED` from its snapshot with the staff message, `hasPdf` false and
  no PDF.
- **Customer answers need an open quote**: accept, reject, propose and
  withdraw all pass `requireOpen` (open status, not past `validUntil`).
  Withdraw used to skip it and put a cancelled quote back on BEKEKEN.
  `cancel` closes a proposal that still lies open as AFGEWEZEN with a
  VOORSTEL_AFGEWEZEN event, because `requireReopenable` refuses a reopen
  while one is pending and handling it afterwards would move the status.
  Staff handling a proposal obey the same: `rejectRevision` only puts a
  quote back on VERZONDEN from WIJZIGING_GEVRAAGD, on any other status it
  closes the proposal and leaves the document alone; `approveRevision`
  refuses on GEANNULEERD, GEACCEPTEERD, AFGEWEZEN and BETAALD. That covers
  proposals the cancel of before 2026-10-08 left open and ones the customer
  left open when signing or refusing (accept and reject do not close them).
  `cancellationMessage` reads the newest GEANNULEERD event.
- `quote_event.detail` is varchar(4000): `EventAdapter.add` cuts a longer
  detail instead of failing the action that records it.
- **Revisions**: the customer proposes quantity changes in the portal. We
  answer with Wijzigen (take over, then adjust), Overnemen (take over as
  asked) or Afwijzen. The customer only sees "verwerkt" after we actually
  RE-SEND the quote - never automatically ("honest revision status").
- **The bell** (`NotificationService.feed()`, `GET /api/notifications`) is
  computed from the documents, no table. Its action items are the ERP's one
  set of "customers waiting": WEBSITE_AANVRAAG, LEVERTERMIJN, VRACHT,
  VOORSTEL and, since 2026-10-16, OPNIEUW_VERSTUREN ("Wijziging nog
  versturen": an adopted proposal not sent again, `at` = the latest
  adoption). That last one is the sales list's `awaitingResend`, read
  through the same static `QuoteService.awaitsResendSince`, and it replaces
  the website item of the same document: one item per document. The ERP
  badge, the Verkoop count and the home's "Klanten wachten" all read
  `actionCount`.
- Delivery terms and freight are three-state: TE_BEPALEN / AANGEVULD /
  known. A second send whose news is the filled-in delivery term says so
  in the mail subject instead of looking like a duplicate mail.
- Pricing: markup modes, country discount tiers, optional extra discount
  with a label that prints verbatim, VAT treatment per customer
  (intracommunautair verlegd prints the legal mention), freight per pallet
  by destination country, minimum order value warning. The minimum reads
  the goods plus every free line that adds to the order (a custom line
  sold on its own counts); a negative free line (lump-sum discount, a
  slotfactuur's advance deduction) never lowers it.
- **Btw-regeling per document** (2026-11-26, `SalesVatChoices`, table
  `sales_order_vat_choice`, routes `GET/PUT /api/sales-orders/{id}/vat-choice`).
  The customer record stays the standard (`fiscalRepresentative`); a document
  stores its own route (`SalesVatChoice`) only where it differs:
  FISCAL_REPRESENTATIVE (cleared in NL, art. 12.3 Wet OB), BELGIUM (plain
  Belgian rules: domestic / intra-community from Belgium / export) or SERVICE
  (only without product lines, STANDARD purpose: `VatTreatment`
  DIENST_BINNENLAND / DIENST_VERLEGD / DIENST_BUITEN_EU; no freight, no
  handling, no country minimum, no logistics check at sending). Pricing asks
  `SalesOrderService.vatOf`; a stored route the document no longer fits reads
  as the standard. Derived documents copy the route at creation
  (`copyVatChoice`: invoice from quote, advance, slotfactuur, split part,
  duplicate, credit note). The route changes on a CONCEPT only; credit notes,
  advance/slot invoices and split parts are locked.
  A quote with live advance invoices is locked too (also after a full
  credit: the slotfactuur is held to the regime), may not gain its first or
  lose its last product line (`update`), and an advance only leaves concept
  in its quote's regime (`SalesAdvanceBillingService.requireIssuable`). A
  stored route the source no longer fits is never copied. A quote without
  product lines still cannot be SENT by the customer link
  (`QuoteService.send`): a service is invoiced, or its PDF goes out by hand.
  **Pin**: an invoice or credit note that leaves concept (`issueInvoice`,
  `markInvoiceSent`) keeps the treatment and rate it left with
  (`treatment`, `rate_pct`): the pricing of the CONCEPT, taken before the
  status change (`pinVat(saved, leftWith)`). Never pin `price(issued)`: that
  reads back the regime of an earlier issue, or prices a credit note live; `SalesVatPinJob` (10 min after start, every
  10 min) pins what was issued earlier or left by another path. A pinned
  document no longer follows the customer's tick, VAT number or the country's
  rate. Reopened (CONCEPT again) it stays on the route it was issued on
  (only VERLEGD, INTRACOMMUNAUTAIR and DIENST_* name a route), and
  changing that route needs `confirmed: true` (the screen's warning). A
  concept credit note prices in its invoice's pinned regime. A **split
  delivery** prices in the regime stored with its split (before this, a
  change of the customer's VAT facts made every pricing of it throw 409 and
  with it the whole sales list). Quotes are never pinned (a website request
  must follow a corrected VAT number).
- **PDF without goods** (`PdfQuoteRenderer`, `plainDocument`): a document
  without product lines that is no advance, slotfactuur or partner document
  prints no logistics block, cartons/pallets columns, subtotal/goods rows and
  shows freight/handling only where an amount stands; a service also drops
  the incoterm. The clearance line ("Ingeklaard in Nederland door ...")
  prints only when the priced treatment is VERLEGD_FISCAAL_VERTEGENWOORDIGER.
- Quantities round up to each product's **order step** ("Verkocht per": full
  carton, display or single piece; see "Sales units" below). The editor
  shows the notice at once and prices a typed quantity after a 5-second
  pause or on blur/Enter; the server rounds again on save (shared rule with
  the portal and the website).
- Payment terms: standard translated list (PaymentTermsNames); an order-
  level override wins over the customer default ("Van de klant").
- **Hand-built pallets** (optional, never required): a list of pallets on
  the order - label, type (default "Europallet"), height in cm
  (informational), items as cartons per product. When any pallets exist,
  freight counts THEM instead of the calculated stacking (strict or mixed
  per document, see "Automatische pallettelling" below); unassigned
  cartons are reported, not blocked. Send works fine without pallets.
- **Packing slip** (`/api/sales-orders/{id}/packing-slip`): no prices;
  groups per pallet when pallets exist, otherwise plain lines; signature
  lines for loading/receipt.
- Quote PDF renders in the customer's language (8 languages, DejaVu fonts
  embedded for PL/TR glyphs); a download may pick a different language
  without changing the customer.
- **Credit notes** (2026-09-25): `DocumentType.CREDITNOTA` on `sales_order`
  with positive lines; the sign is carried by the type (`DocumentSign`
  negates at every ledger boundary: payment summary, partner financing,
  accounting). A credit note is made only from an issued, live invoice
  (`SalesOrderService.createCreditNote`, `proposeCreditNote` prefills the
  container receipt shortage) or, for a partner container that arrived
  short, from the over-financed advance (`PartnerFinancingService
  .creditProposal`, reason PARTNER_SHORTFALL, amount only). It links through
  `credited_invoice_id` (never `sourceQuoteId`), copies customer/purpose/
  partner container/declaration row, is priced with `CONTAINER_COST`,
  markup 0 and explicit 4-dp unit prices (no carton rounding, no tiers of
  its own): the invoiced net unit after the line tier AND the order tier
  and extra discount (`netUnit`, which folds in the subtotal-level
  percentages), a PRICE_CORRECTION line carries cost 0. A PUT on a concept
  keeps customer/country/terms from the stored row and takes every line
  cost from the invoice, never from the client. Caps: per product the invoiced
  quantity, in total the invoice incl. VAT + € 0,01 per line, over LIVE
  credit notes, concepts included. One numbering series `CN-{jaar}-{nr}`
  (`CompanyProfile.creditNotePrefix()`, `ReservedNumber.docType` keeps
  CN out of the F and container series). Lifecycle: issue / mark sent /
  mail (`mailSubjectCreditNote`; from concept either one issues it, with
  the UITGEREIKT and GECREDITEERD events) / reopen / cancel without money
  history / trash type CREDIT_NOTE (restore waits while the invoice is a
  concept); an invoice with a live credit note cannot be reopened or
  deleted; `isInvoice()` stays FACTUUR-only, money flows use
  `isClaimDocument()`. Money: the summary reads a negative total, so
  CREDIT / refund / bank OUTGOING allocation work unchanged; receipts are
  refused; "verrekenen" = `IncomingPaymentService.applyCredit` writes an
  atomic offset pair (−X on the credit note, +X on an invoice of the same
  customer, `offset_sales_order_id`/`offset_payment_id` cross-linked,
  ascending-id locks, container first) that counts as history, is never
  bank-linkable and is voided as a pair. Partner ledgers subtract issued
  PARTNER_ADVANCE credit notes (`invoicedAdvanceEur`, settlement
  availability) so the final settlement credits only the net advance; a
  concept partner credit note blocks a settlement; settlement credit notes
  correct money, never quantities. `returnGoods` books
  `StockMovement.Kind.SALE_RETURN` once, explicitly. PDF: label
  Creditnota, reference + reason line, `Totaal creditnota`, KB nr. 4 VAT
  mention for taxed regimes, own Peppol banner, settlement panel; 23
  document-text keys. Migration `docs/migrations/2026-09-25/credit-notes-
  postgresql.sql` (three `sales_order` columns, two `sales_payment`
  columns, `company_profile.credit_note_number_prefix`, doctype and
  deleted_item CHECK widening; `stock_movement.kind` is a plain varchar).
  The dev H2 file holds `docType`, `markupMode` and `deleted_item.type` as
  native ENUM columns; `InvoiceStatusMigration` widens them to varchar at
  start-up (H2 branch), as it did for status and freight strategy.

- **Container name on sales documents** (2026-09-30): one rule names a
  container everywhere in sales, `PurchaseOrder.displayName()` /
  `PurchaseOrderName.display`: the "Herkenbare naam" (`alias`, trimmed),
  else the number, else "Inkoop #id" (a plain method, never in the order
  JSON). `SourcingRepositories.PurchaseOrders.names(ids)` reads id, number
  and alias as a criteria projection (no lines), so `GET /api/sales-orders`
  names every container once; `OrderView` appends `partnerContainerName`
  and `partnerContainerNumber` for `linkedPurchaseOrderId()` (partner and
  regular container sales, live, null without a container).
  `CreditNoteProposal.container.containerName` and
  `PartnerCreditProposal.containerName` carry it too. The partner credit
  note PDF sentence (`partnerCreditNote`, 9 languages) takes a phrase from
  `partnerContainer` ("container %s") unless our name already starts with
  "container", so it never prints "container container/2026/002". New
  documents print the name in the generated "Voorschot · <naam>" line, the
  inspection/other-cost suffix and the settlement note; internal notes,
  events and the link summary keep the PO number for the audit trail as
  "PO-2026-011 (container/2026/002)" (`containerReference`). Stored lines
  of existing documents are never rewritten.
- **Adopting changed purchase costs** (2026-12-20). The staff schedule GET adds an optional
  `costChange` from the saved purchase total including separate costs. Only the explicit
  `POST .../partner-advance-schedule/apply-current-costs` updates the agreement and a single
  chosen open term by the exact rounded contribution difference. It checks the confirmed
  amounts and document again under lock, preserves other terms, outside reservations and
  payments, and revises a linked concept in place. No issuance or mail. Legacy bases and
  settlements are excluded. The ordinary split PUT cannot reprice invoiced plans.
- **Re-splitting a partner advance plan** (2026-09-30, reopened concepts
  2026-10-01): a schedule row is FIXED only when its invoice is not CONCEPT,
  has payment history (`hasHistory`, voided receipts and `paidAt` included)
  or a live credit note (`SalesOrderService.scheduledAdvanceFixed`, the one
  rule for the JSON, `save()` and the revise re-check under the lock). A
  CONCEPT is revisable, also one that was issued and reopened (Verhoeven BV,
  container/2026/009): it keeps its number; deleting it stays refused, for a
  scheduled PARTNER_ADVANCE term in CONCEPT with 409 "Factuur {nr} was al
  uitgereikt; het nummer blijft bestaan. Pas de verdeling aan via Termijnen
  aanpassen op de inkooporder." (an issued term and other documents keep
  their text). The revise drops a leading term sentence that invoices of
  2026-09-08..10 stored in `notes` ("Voorschot · <old label>. ... van het
  afgesproken voorschot. ..."), keeping the buyer's note after it.
  `PartnerAdvanceScheduleService.Row.invoiceFixed` says so in the JSON, and
  `invoiceReopened` marks a concept that was issued or sent before.
  `save()` freezes FIXED rows only; a row linked to a concept
  may change label, amount and due date and the concept follows in place in
  the same transaction (`SalesOrderService.reviseScheduledPartnerAdvance`:
  same number, its one "Voorschot · <label>" line at the new amount, the
  row's due date or the old one, OPGEMAAKT event "Voorschottermijn
  aangepast: € A → € B", a purchase-order diary line). A concept row cannot
  be dropped (409 "Termijn met conceptfactuur {nr} kan niet weg; ..."); new
  rows get no invoice until "Conceptfactuur maken". While any row is fixed,
  a plan that adds or changes rows must cover the whole agreed advance (409
  "Verdeel het resterende voorschot volledig: nog € X te verdelen."); merely
  dropping unused open rows before a settlement may still leave part
  unplanned (`unusedScheduleRemainderCanBeRemovedBeforeSettlement...`). The
  residual cent of an all-percentage plan goes to the last open row, else to
  the last concept row.
- **Partner advance credit proposal** (2026-09-30,
  `PartnerFinancingService.creditProposal`): the percentage is the saved
  agreement's `financingPct` (fallback `partnerCostPctOrDefault()`), and a
  suggestion is made only when the agreement basis is
  PURCHASE_TOTAL_WITH_SEPARATE_COSTS (a legacy EXTERNAL_FORECAST suggests 0).
  Two meanings live side by side on purpose: `overFinancingEur` stays
  issued-only (the partner-payments card relies on it), while
  `wanted = max(0, over - pendingCreditEur)` subtracts live CONCEPT
  PARTNER_ADVANCE credit notes (`pendingCreditNumbers`), so the same
  shortfall is never proposed twice. Each `AdvanceOption` appends
  `vatRatePct`, `maxCreditEur` (room excl. VAT, rounded down),
  `openEur` (still to be paid, incl. VAT like the payment summary) and
  `suggestedCreditEur = min(wanted, room)`.
  The target (`suggestedAdvanceInvoiceId`) is the latest unpaid advance that
  can absorb the credit: advances with room first, then open >= wanted incl.
  that advance's VAT, room >= wanted (both excl.), highest id. `suggestedCreditEur`/`...InclVatEur` is what
  fits on it, `remainingCreditEur` what does not; `shortValueEur` (ordered
  basis minus received basis, `PurchaseOrderService
  .calculateForOrderedQuantities`) is informative only.
- **Voorschotfacturen and slotfactuur on a regular quote** (2026-09-30,
  `SalesAdvanceBillingService`, a whole container sold to e.g. a French
  customer and paid in parts). Side table `sales_advance_billing`
  (`SalesAdvanceBilling`, migration
  `docs/migrations/2026-09-30/sales-advance-billing-postgresql.sql`:
  sales_order_id PK, quote_id, stage varchar ADVANCE|FINAL without a
  CHECK, percentage, amount_excl_eur, deductions_json, vat_treatment,
  vat_rate_pct, created_at); nothing
  on sales_order, purpose stays STANDARD (`!== 'STANDARD'` means partner in
  many places). `POST /api/sales-orders/{quoteId}/advance-invoice`
  `{percentage | amountEur, dueDate?}` makes a CONCEPT F-series FACTUUR
  without product lines, freight FIXED 0, one line "Voorschot 30 % · offerte
  OF-…" (or "Voorschot · offerte OF-…"), the quote's customer, country,
  incoterm, terms and container link, `sourceQuoteId` null (the quote's one
  invoice stays its slotfactuur); base = the quote total excl. VAT, live
  advances (concepts included, each net of its issued credit notes) never
  exceed it; a percentage that overshoots the rest by its rounding only
  (half a cent per live percentage advance, this one included) takes the
  rest, so 50 % + 50 % of € 6.468,01 is 3.234,01 + 3.234,00. Refused for invoices,
  partner/agreement quotes, archived or split quotes, rejected/expired/
  cancelled quotes, a quote with an invoice, freight TE_BEPALEN. The server
  owns an advance's line and freight (update keeps them, freight endpoints
  refuse); no minimum order value on it. While a live advance exists the
  quote cannot be deleted, reopened or cancelled and its customer/country
  are frozen; lines may still change. An issued advance its issued credit
  notes took back in full (no concept credit waiting) no longer counts
  there, as the slotfactuur skips it too. The slotfactuur is the ordinary
  `createInvoiceFrom`: every live advance must be issued, without a concept
  credit note, in the quote's VAT treatment and rate (an issued advance
  stores the regime it was issued in, `SalesAdvanceBillingService
  .afterIssue` on issue and on mark-sent from concept; the slotfactuur is
  refused at creation and at issue when that differs, since both documents
  otherwise re-price live from the same customer); each is deducted on a
  server-owned line "Voorschotfactuur F-… van dd/mm/jjjj" at -(total excl.
  VAT minus issued credit notes), so VAT falls on the balance; the FINAL row
  freezes the deductions and `update()` re-applies them. Issuing refuses a
  negative balance ("maak een creditnota op een voorschotfactuur") and a
  deduction that no longer matches its advance (recreate the concept).
  Deleting a concept slotfactuur deletes its FINAL row; ADVANCE rows stay
  and are read through live documents only. An advance on an issued
  slotfactuur cannot be deleted, reopened or credited: the credit note goes
  on the slotfactuur, whose cap (and `CreditNoteProposal
  .maxCreditInclVatEur`) is its own total plus the deducted advances incl.
  VAT, so a short delivery after a full prepayment is still creditable. A
  slotfactuur of € 0 (the advances covered everything) is BETAALD on issue
  (paidAt = that moment, event "Slotfactuur volledig verrekend met de
  voorschotfacturen"): a receipt on zero is refused and it must never read
  overdue. Turnover: an advance
  recognises its own total and no cost, the slotfactuur its net total with
  the full cost, so all documents together are the sale once (no accounting
  code needed). `OrderView` appends `advanceBilling`, `advanceInvoices`
  (quotes; [] when none; `creditedExclEur` = the issued live credit notes
  on it, excl. VAT) and `advanceDeductions` (slotfactuur, with `paidOn` =
  the day the payments first covered the deducted `inclEur`, i.e. the
  advance net of its issued credit notes, and `receipts`). `receipts` leave
  out offsets from the advance's own credit notes: those are the credit,
  never a payment. PDF: "Voorschot-
  factuur"/"Facture d'acompte" with the line printed as `advanceOnQuote`
  ("Acompte sur le devis OF-… · 30 %") in the document language;
  "Slotfactuur"/"Facture finale" with a "Verrekende voorschotfacturen"
  block (number, date, excl., VAT, incl., "betaald op"/"nog open") and
  totals Totaal, - voorschotten, `advanceBalance`, VAT on the balance,
  `advanceStillToPay`; the deduction lines print once (`documentExtras`).
  Mail subjects `mailSubjectAdvanceInvoice` / `mailSubjectSettlementInvoice`.
  Trash: a slotfactuur of a quote with advances is recreated, not restored;
  an advance is restored only while its quote has no invoice and room left.

### Purchasing / landed cost
- Purchase order = one container from a Chinese supplier. Lines hold an
  EXW price **in the currency it was agreed in** (CNY/USD/EUR) with rates
  frozen on the order (cnyToUsd, usdToEurGoods, usdToEurTransport).
- Landed cost per piece: goods + origin costs (China, inside customs
  value) + sea freight to the destination port + duty per HS code +
  destination→warehouse trucking (outside customs value) + optional
  "extra revenue" the seller wants folded in. Allocation modes decide how
  shared costs spread over lines. Container fill/overflow is computed.
- "Varianten als één product" (`groupVariants`, null = on,
  `LandedCostCalculator.levelVariants`): the variants of one family share
  the container costs (origin, freight, destination, Enrosed kost,
  inspection/other costs) per piece. Since 2026-11-23 the goods are NOT
  levelled: each line keeps its own goods (price + extra per stuk, ×
  quantity) and pays its own duty rate on its own customs value; the
  container's duty total is kept (what shared transport moves between
  two duty rates goes back over the series by pieces). Before, goods and
  duty were averaged too, so Red at $ 1,10 read $ 1,40 / € 1,302 goods
  per piece next to sisters at $ 1,10 + $ 1,00 extra (Emre: "kan toch
  niet"). The year-end lot cost already valued goods at the own price.
- Status: CONCEPT → BESTELD → ONDERWEG → ONTVANGEN; the screens call
  ONDERWEG "Vertrokken" (the enum name stays). Leaving CONCEPT snapshots
  `orderedQuantity` per line so short shipments stay visible; arrival
  books stock. `shippedOn` is server-owned: set to today (Brussels) the
  first time the status says ONDERWEG, then kept; the form value is
  ignored. Only tracking (within three days), a bill of lading taken over
  and the Aankomst sheet (by hand, since 2026-11-16) correct it later; see
  "Aankomst met de hand".
- Step back (2026-10-14), for a status set by mistake: the same
  `PUT /purchase-orders/{id}` with `?stepBack=true` (service
  `update(id, order, true)`) accepts an earlier status
  (`requireAllowedTransition`/`isStepBack`): ONDERWEG → BESTELD,
  ONDERWEG → CONCEPT, BESTELD → CONCEPT. Only the ERP "Status
  terugzetten" sheet sends the flag. Every form save carries the status
  its screen loaded and the PUT has no version check, so the flag and the
  move must agree: an earlier status without it (an outdated tab after a
  departure tapped elsewhere) or a later one with it is refused
  untouched with "Deze container staat intussen op <Vertrokken|...>;
  laad hem opnieuw voor je opslaat." The same status with the flag is a
  plain save. ONTVANGEN never goes back
  ("Een ontvangen container gaat niet terug: de voorraad is geboekt.").
  Back to CONCEPT is refused while money moved - any payment row (any
  payee, offsets included) or a legacy `paidTotalEur` ("Terug naar
  Concept kan niet: er zijn al betalingen geboekt op deze container.
  Besteld is de laagste status die nog kan.") - or a supplier credit
  exists ("... er staat een tegoed van de leverancier op deze
  container. ..."); BESTELD is always reachable from ONDERWEG. Any step
  back clears `shippedOn` (a later real departure sets its own day);
  tracking, B/L, documents, payments and credits stay, paid departure
  terms stay paid (early), to CONCEPT drops the ordered snapshot.
  Activity `STATUS_CHANGED` "Status teruggezet van Vertrokken naar
  Besteld" (labels Concept/Besteld/Vertrokken/Ontvangen) with a
  "Vertrokken op" change (dd/MM/yyyy, also logged on a forward
  departure); no push. `requireForwardTransition` stays forward-only and
  `receive()` keeps using it, so the receipt never steps back and a
  CONCEPT container cannot be received directly.
- What is coming per product (2026-11-10): `GET /purchase-orders/
  expected-stock` (`PurchaseOrderService.expectedStock(boolean)`). The
  five old fields (`productId`, `quantity`, `expectedArrival`,
  `orderNumbers`, `orderIds`) keep their meaning: BESTELD + ONDERWEG
  only. Additive: `orders` (one row per purchase order: `orderId`,
  `orderNumber`, `name` = Herkenbare naam else number, `status`,
  `quantity`, `expectedArrival`, `shippedOn`, `receivedOn`, `partner`)
  and `arrivedQuantity`. Only with `?arrived=true` (the ERP's product
  screens and sales picker) a received container whose stock is not
  booked (ONTVANGEN, `stockBooked` false, **not archived**, received at
  most `ARRIVED_DAYS` = 30 days ago: an older one had its pieces counted
  into stock some other way and only keeps its "nog bij te boeken" on
  the purchase order) counts: its
  usable pieces go into `arrivedQuantity` and an ONTVANGEN row, never
  into `quantity`; a product with nothing else coming then gets an entry
  with quantity 0. Without the parameter the entries are exactly the old
  ones (Analyses and an older frontend). A line without a product or
  with nothing to come is skipped and an order without a number reads
  "Inkoop #id": old data never fails the whole answer (it used to 500).
  Concept and trashed orders never count; archived Besteld/Vertrokken
  orders still do. Partner containers count: `bookStock` books every
  line into the same stock levels (the batch is only marked
  `Owner.PARTNER`). Nothing is stored; the state words (Besteld,
  Onderweg, Binnenkort, Aangekomen) are the frontend's
  (`shared/product-incoming.ts`), because "Binnenkort" depends on today.
- Purchasing **warns and never rounds** quantities (a sample of 3 pieces
  is legitimate; silently inflating an order costs real money).
- "Kostprijzen toepassen" writes landed cost per piece onto the products
  (asks confirmation - every sales margin recalculates from it).
- Purchase PDF has an internal variant (extra revenue as its own line)
  and a customer-safe variant (folded into the piece price).
- **Purchase PDF look (2026-11-18, Emre: "de pakbon bij aankoop is ook lelijk zeker die B x d x h
  enzo in de titel")**: `purchase-portrait.html` (Staande inkooporder and Leveranciersorder) and the
  product cell of `purchase.html` (Interne calculatie / horizontaal) follow the compact catalogue:
  - white paper (the warehouse prints the Dutch copy as its pakbon), one white rounded card per line:
    photo, name, one sentence-case spec line (Maat · Verpakking · Kleur), a figure ribbon on the grid
    of the repeating table head;
  - Jost for every figure, code, product name and the PO number; Cormorant only for wordy titles
    (its old-style figures made "PO-2026-011" and "11x11" ambiguous for a factory);
  - order totals Stuks / Kartons / Volume also in the masthead; a receiving tick box per line in the
    Dutch copy only; no "maten B × D × H" legend (every value carries its unit);
  - Kleur / Colour only when `!line.colourInName` (`PdfPurchaseRenderer.nameCarriesColour`: the
    colour as a whole word in the product name, any case);
  - the supplier copy shows the logo, lets the agreed instructions follow the product table (each
    card prints its first variant once, in its head), keeps short instruction cards whole and starts
    the binding terms on their own page;
  - the renderer renders through `CatalogPdfFonts` (Jost, Cormorant Garamond, DejaVu Sans for every
    glyph they lack). openhtmltopdf: a fixed cell's padding adds to its width; a collapsed-border
    table ignores its own padding; `page-break-before: avoid` on rows stops the thead repeating, so
    the last two cards and the totals are kept together in one unbreakable group instead.
- **Purchase PDF Klassiek / v2 (2026-11-19, Emre: "inkooporder i meant v1/v2")**: the design of
  before 2026-11-18 is kept as a choice. `GET /api/purchase-orders/{id}/pdf?design=v1` renders
  `purchase-v1.html` / `purchase-portrait-v1.html` (the templates of 14d1d59b, unchanged) through
  `PdfFonts` (DejaVu Sans), as they printed then; without `design`, or any other value, it is the
  current design above (`PdfPurchaseRenderer.Design`). It covers all three outputs (Staande
  inkooporder, Leveranciersorder, Interne calculatie), not the inspection file. Both designs read the
  same template data: a renamed or removed data key must be changed in both template pairs.
- **Supplier purchase PDF V2 (2026-12-17)**: the supplier portrait order uses a V1-style header,
  dark order facts, repeating seven-column table and per-line quantity units. Each line with a valid
  outer EAN-13 links to its carton agreement C + line number. One sheet per ordered SKU, even if a
  manual agreement covers a family or there are no manual instructions. Missing or invalid carton
  codes are marked "Label pending" and receive no printable barcode. Never assign one during export.
  The original general packing clauses P1/P2 now refer to the central logo, bottom-right sticker and
  black drawing on both ends. Order-specific markings go beside the reusable label.
  OpenHTML reserves a page per SKU before the terms and signatures. CatalogPdfFonts.renderWithOverlay
  lets PDFBox draw the cached artwork and unscaled 100 × 80 mm vector label in the reserved slot,
  retaining PO-wide numbering, initials and links. V1 and non-supplier outputs keep their own layouts.
- **Sales pakbon v2 (2026-11-19, Emre: "Maak design bij inkoop order de nieuwe als optie v2")**:
  `GET /api/sales-orders/{id}/packing-slip?design=v2` renders `packing-slip-v2.html` through
  `CatalogPdfFonts`; without `design` (or any other value) it is `packing-slip.html`, unchanged
  (`SalesPdfOptions.packingSlipV2`, default false in every older constructor).
  - Per line: the name, one spec line of values without labels (size · colour · Maat · EAN when asked),
    the outer-carton facts under it; no "B × D × H:" title. `PackingItem` carries `name`, `colour`,
    `size`, `variantSize` and `colourInName`; `description` is version 1's one-string Dutch title.
  - The colour always prints under a family name (`colourInName` is true only when a product without
    a family is named by its colour alone). A whole-word check would hide it: "Rose" / "Rosa" is the
    flower in the family name and the pink colour in French, Spanish and Portuguese.
  - v2 leaves out a carton content nobody measured (`OrderSteps.knownPiecesPerCarton` 0: the one-piece
    default) and an outer-carton line without any fact; version 1 still prints "1 stuk per doos".
  - **The v2 name is the product's family name in the slip's language** (`CatalogFamilyReader`, the
    catalogue's language fallback), loaded only for v2. A variant's own translated name is often just
    its colour ("Red", "Rouge", "Kırmızı") and in several products another variant's colour, so it is
    never the v2 title; products without a family fall back to `nameIn(language)`.
  - Turkish and Greek labels keep their own case (the engine uppercases without language rules); the
    Greek slip is set in DejaVu Sans because Jost and Cormorant lack Greek letters.
  - Pagination: lines never split, a section head never stays alone at a page foot, and the last two
    lines, the Totaal card and the signatures form one unbreakable group.
  - The last line's branch is `{#else if (!pallet_hasNext && !slip.loose && !item_hasNext)}`, in
    parentheses (2026-11-27): without them Qute read it as `!slip.loose && !item_hasNext`, so the last
    line of EVERY pallet printed the Totaal card and the signatures, and a pallet before the last with
    two or more products left its row unopened: HTTP 500 (hand layouts without loose omdozen).
  - **Small photo per line (2026-11-30, Emre: "pakbon v2 ... kleine foto product toevoegen")**: an 11 mm
    square between the tick and the name, the product's sales photo (`photoForSalesDocument`, the quote's
    photo, 240 px on white); a product without one gets a soft "EN" tile. `PackingItem.productId` carries
    the product; `PdfQuoteRenderer.packingPhotos` builds the `photos` map for v2 only (version 1 gets an
    empty map and stays pixel-identical). The partner portal's container pakbon already had its 15 mm photo.
- Container payments carry an optional **bank euro amount** (2026-09-25):
  `PaymentRequest.amountEur` on POST/PUT `/purchase-orders/{id}/payments`.
  Absent, the order's frozen rates convert as before (and a PUT that
  leaves amount and currency unchanged keeps the stored euro value);
  given, it is stored as the euro value (`purchase_payment.amount_eur`,
  no schema change) and audited as `payment.amountEur` "In euro". Rules:
  > 0, and equal to the amount for a EUR payment. The reconciliation, the
  payments PDF register, supplier allocation and `attention()` all keep
  reading the stored `amountEur`.
- **Receipt day** (2026-09-29): `receive()` stores the `receivedOn` the
  sheet sends, or today in **Europe/Brussels** (the Railway clock is UTC,
  so `LocalDate.now()` gave yesterday after midnight). A sent day may not
  lie in the future (Brussels) nor before the order date (409 "Ontvangen op
  kan niet in de toekomst liggen" / "... vóór de orderdatum liggen"). A
  plain PUT on an ONTVANGEN order applies a non-null, different
  `receivedOn` as a correction with the same checks; null, or any other
  status, keeps the stored day (payment writes PUT merged payloads). The
  "Ontvangst dd/mm/jjjj" diary line stays as written; the audit diff
  "Ontvangen op" records the correction.
- **Supplier credit, "Tegoed leverancier"** (2026-09-29): money the
  supplier owes after a short delivery, damage or a wrong price. Own table
  `purchase_supplier_credit` (migration
  `docs/migrations/2026-09-29/purchase-supplier-credit-postgresql.sql`),
  domain `PurchaseSupplierCredit` (reason SHORTAGE/DAMAGE/PRICE/OTHER =
  Tekort/Schade/Prijsverschil/Andere; status OPEN/OFFSET/REFUNDED = Tegoed
  open/Verrekend/Terugbetaald), `PurchaseSupplierCreditService`. Never a
  negative payment: every reader of `purchase_payment` counts money out.
  Endpoints POST/PUT/DELETE `/purchase-orders/{id}/supplier-credits[/{creditId}]`
  and POST `.../{creditId}/offset` all answer the updated `PurchaseOrderView`,
  which lists `supplierCredits` (always an array) and, on a container that
  took an offset, `creditOffsets`. Euro at the order rate unless an
  `amountEur` is sent; all credits of an order together stay within the
  supplier Afspraak (checked when a credit is noted or its amount,
  currency or euro changes; a PUT to REFUNDED that keeps amount and
  currency only records the bank euro and is never capped, because the
  rate may have moved). Only an OPEN credit changes or is deleted;
  REFUNDED needs `settledOn` and may carry the bank euro; back to OPEN
  undoes the refund. OFFSET only through `/offset`: an ordinary SUPPLIER payment
  "Verrekend tegoed PO-A" on another, non-concept container of the same
  supplier, in the credit's amount and currency at that container's rate
  (its terms close exactly). Deleting that payment reopens the credit;
  `updatePayment` refuses amount, currency and payee changes on it and a
  new date moves the credit's `settledOn`. Reconciliation: the SUPPLIER
  stream carries `creditEur` (every credit, whatever its status) and
  `forecastEur = paid + open - credit` (paid and open stay bank truth,
  status words unchanged, `finalized` untouched); lines get `creditEur` by
  missing value (SHORTAGE), damaged value (DAMAGE), goods otherwise;
  totals add `supplierCreditEur` and `supplierCreditOpenEur`. Partner
  settlements follow the lower line cost. Diary lines ("Tegoed leverancier
  genoteerd/terugbetaald/verrekend met ...") are rebuilt from the credit so
  a change rewrites its own line. A container with a credit is archived,
  never deleted.
- **CIF per container** (2026-09-29): `PurchaseOrder.freightViaSupplier`
  (column `freight_via_supplier`, migration
  `docs/migrations/2026-09-29/purchase-order-freight-via-supplier-postgresql.sql`,
  which also widens any generated CHECK on `purchase_payment.instalment_due`
  for FREIGHT; dev H2 via `AllocationDevSchemaFix`). Null reads as no and is
  ignored when every line is DDP (`order.cif()`). Chosen on the container,
  never read from the supplier's incoterm (ac669c3 removed exactly that);
  `create()` only presets it once when the client sends nothing and the
  supplier quotes CIF or CFR. `payable()`: CIF moves origin + sea freight
  (`supplierFreightEur`) from Douane & transport to Leverancier; duty and
  arrival costs stay; `freightInSupplierPrice = ddp || cif`; customs value,
  duty and cost prices never move. The payment plan's percentages split
  the goods only; the freight is one extra supplier term
  `PaymentTerms.Moment.FREIGHT` "Zeevracht (CIF)", due like SHIPPED, placed
  before any ARRIVED term (`SupplierPaymentAllocation.calculate(order,
  goods, freight, payments)`). FREIGHT is refused on anything but a
  supplier payment of a CIF container. Turning CIF on or off is refused
  while a Leverancier or Douane & transport payment carries a settle
  marker, and turning it off while payments are tied to FREIGHT.
  Reconciliation weights keep every product at its EXW cost: SUPPLIER =
  goods (+ transport under CIF), LOGISTICS = duty + arrival (+ transport
  otherwise). The landscape PDF says "goederen + zeevracht" with a CIF
  note and lists the freight term; the portrait "Prijsbasis" prints the
  container's own EXW/CIF/DDP. **Revert or image rollback**: code from
  before this change has no `Moment.FREIGHT`, and Hibernate then fails on
  every payment row tagged with it (one such row makes the whole Inkoop
  list answer 500). Before reverting it or rolling Railway back past it,
  run `UPDATE purchase_payment SET instalment_due = NULL WHERE
  instalment_due = 'FREIGHT';` and check those payments by hand: they then
  fill the earliest open supplier term, and a CIF container's freight goes
  back under Douane & transport, so its Leverancier looks overpaid. The
  `freight_via_supplier` column and the widened check can stay; older code
  ignores them.

### Catalog / products
- Product: SKU, name, colour (translated via dictionary), sizes, carton
  (pieces per carton drives shipping, and the rounding of products sold per
  full carton), "Verkocht per" (order step), barcodes (piece EAN-13 + outer
  ITF-14), HS code, EXW price + currency, landed cost + source, markup or
  fixed sales price, stock, photos (stored IN the database as blobs -
  survives Railway redeploys; port `PhotoStorage` allows an S3 later).
- Native Excel master-data and translations exchange in one guided workbook
  (8 languages); the older CSV endpoints remain available for compatibility.
- Catalogue PDF: language choice, chapters per category with
  descriptions, two full photos per product card.
- Brochure family sheets are fixed A4 pages that clip whatever does not
  fit. `PdfCatalogRenderer.render` lays the brochure out first;
  `FamilySheetFit` compares each sheet's content bottom with its footer
  (2 mm clearance, the same line as the tests' 795 pt check), and sheets
  that run into it are laid out again in the compact design; a compact sheet
  that still runs into it gets the tight design (`family-page--tight`: a
  smaller hero and colour strip, every row kept), and a tight sheet that
  still does not fit the bare one (`family-page--bare`: no colour photos,
  gallery or long description), so the variant table with its prices always
  stays whole (2026-11-06: before it a long family could lose its whole
  table off the page). The same passes measure the
  overview pages: they start at 10 rows per page (it was 12; pallet, 20ft and
  40ft take a line more per family) and a layout whose range table runs into
  its footnote is laid out again below its fullest page, down to 6 rows.
  At most five layouts (only the last writes the PDF); whatever still does not
  fit is logged as WARN ("Catalogusfiche … is ook compact … mm te lang",
  "Overzichtspagina N loopt … mm in de voetnoot"), the room left at DEBUG.
  Before any layout, `ensureFamilyPageCapacity` refuses a family whose text
  budget passes 3 400 units (409 "Cataloguspagina voor … bevat te veel
  tekst"; the budget per sheet is logged at DEBUG). Pallet, 20ft and 40ft
  count per variant only when the variant table prints them per variant
  (`capacitiesDiffer`); shared, they are specification rows and count as
  such, never twice. In the overview's narrow price cell a display total
  puts its amount under its words ("Display (12 st.):" / "€ 49,00 - € 54,00",
  split at the last ": "), and every price there wraps at its spaces (a
  range after its dash; an amount never breaks inside), so a long one stays
  inside the cell instead of running over the logistics column.
- **Compact overzicht = one card per product** (Emre, 2026-11-15: "Compact pdf kan iets beter", then
  "die compacte design kan beter aub en mooier"): `catalog.html` prints a family's colours as one white,
  softly rounded card with a fine hairline on a light page tint (the look of the ERP's own phone
  screens). Card: the family's catalogue name (as the brochure; a product's own name only without a
  family, or where the family has no name in that language and the product has), a Maat pill, product
  size and HS code, the price at the right (display total first, piece price under it); then the
  colours as the picture: four or more colours as centred 25 mm photos with swatch, name, SKU and EAN
  under each, two or three with the caption beside the photo, one colour as a compact photo-left card;
  without photos, swatch discs. At the foot one ribbon on five shared columns: Omdoos, Europallet,
  Deense kar, 20ft, 40ft, each with its line icon, a large numeral, the unit word and a detail
  ("(84 omdozen)", the carton size). An unknown figure is a soft icon, a grey label and a dash.
  "Niet op voorraad" is one rust pill in the heading when every colour is out, a rust line under a
  colour otherwise. `compactProducts` still splits a family into one card per set of colours whose
  printed figures are equal (`compactFigures`), so every figure is true for every colour under it.
  The template reads the figures split (`CompactFigure`: number, unit, detail, known), the display
  price split (`displayPriceHead` / `displayPriceAmount`), `priceOnRequest`, `colourCount`,
  `allOutOfStock` and the `icons` map (`catalog-assets/icons/*.png`, gold and `-soft` grey, drawn on a
  64-unit grid; the template fails without the map). The container labels beside their icons are the
  short `catalog.simple.short20ft` / `short40ft` ("20ft GP", "20' GP"): the long ones wrapped in Spanish
  and Greek and cost a page. Greek is set DejaVu-first (no letter of a word from Jost), no forced
  capitals in Greek or Turkish, nothing under 6.8 pt but the footer note. Production data, 80 colours
  in 32 cards: 8 pages in all nine languages (6 without photos), about 3 MB. The design came out of a
  panel of four rendered directions judged on real data; the strict copy check still asks the product
  names in this layout (unchanged, so no export starts failing).
- **Greek in one face** (2026-11-27): the six catalogue fonts (Jost, Cormorant Garamond in
  `fonts/catalog`) have no Greek code points in their cmap any more (`scripts/catalog-fonts-without-greek.py`;
  run it again after replacing a font file). They held Δ Ω μ π as maths symbols and no other Greek, and
  openhtmltopdf takes every character from the first face that maps it, so about 1 800 letters of every
  Greek Handelscatalogus came from Jost (Ω read as a small ω in the capital labels) while the rest of each
  word came from DejaVu Sans. Now DejaVu Sans draws every Greek letter in every PDF set in these fonts
  (catalogues, v2 pakbon, purchase PDFs), also Greek typed into another language's catalogue (a Greek
  recipient on an English cover), and Latin text and figures keep their face. DejaVu's Δ Ω μ π are wider
  than Jost's, so a few Greek lines wrap anew: "ΧΩΡΗΤΙΚΌΤΗΤΑ ΕΥΡΩΠΑΛΈΤΑΣ" takes two lines on 11 family
  sheets (3.0-3.7 mm less room, least room 4.2 mm on the priced sheets, measured without photos; no
  sheet changed layout). Setting the Greek brochure in DejaVu Sans by CSS instead (backup branch
  `pdf-fixes-css-variant`, not used) made every figure wider: a price ran into the next column and
  sheets lost up to 6.2 mm. Check a Greek PDF by font per letter, not by eye: `pdffonts` only lists faces.
- **Pallet, kar, 20ft and 40ft always together** (Emre, 2026-11-06; the Deense kar
  joined both layouts on 2026-11-15, "Ja, ook brochure"), in that order: the compact strip
  (Europallet "864 st." with "(72 omdozen)" under it, Deense kar likewise, 20ft, 40ft HC),
  the brochure range table (`catalog.brochure.range.kar` between pallet and 20ft; the kar
  basis line follows the pallet's in the overview footnote), the family specification list
  (`catalog.spec.kar` / `catalog.spec.capacitykar` after the pallet row) and the variant
  table's per-SKU line (`BrochureVariant.karCapacity`, also in `capacitiesDiffer`). So the
  extra row costs no sheet its photos, compact and tight sheets set their specification
  rows closer (.85 mm / .7 mm padding instead of 1.1 mm): on the local data copy every sheet
  kept the compact/tight level it had before in EN, NL and DE (without that, sheets went
  "bare"). The brochure range table puts the four figures on one line that
  wraps between figures; the family specification list carries them (pallet
  and kar with their omdozen in brackets) when every variant shares all four,
  else one line under each variant row of the variant table carries all four
  (never split between the two). An unknown figure prints "-", 40ft included, which used
  to disappear. Per pallet = whole omdozen of a FULL pallet,
  `PalletCalculator.fullLoad` (since 2026-11-27, see "Full carrier" below; before: the whole
  upright layers of `PalletCalculator.fit`) on
  the export's pallet (the standard `SalesSettings.pallet()` unless the PDF asks its own
  height or spill, next bullet) × pieces per carton, worded like the container
  figures (displays, named units). Catalog reaches it through the out-port
  `CataloguePallet`, implemented in sales by `CataloguePalletFit` (catalog
  never imports sales). One basis line per document ("Per pallet: europallet
  120 × 80 cm, max. 260 cm hoog incl. pallet, max. 700 kg.", 220 from
  2026-11-07 to 2026-11-10, key
  `catalog.common.palletbasis`; with a spill, so on every standard PDF since 2026-11-26,
  `catalog.common.palletbasisspill`: "… europallet 120 × 80 cm, omdozen tot 2 cm over de
  rand, max. 260 cm hoog …") closes the overview footnote and the compact
  footer. A carton without a weight is counted by height only, and there is
  no hand count per product for the pallet. Per Deense kar = the same
  `PalletCalculator.fullLoad` on the export's kar (the standard `SalesSettings.standardKar()`:
  127 × 54,5 cm floor, 16,5 cm base counted as wood, 230 cm loaded from the floor, 450 kg,
  no shelves, every side allowed, the standard spill across its width only: the
  ERP's `karSpec(KAR_MAX_HEIGHT_CM, STANDARD_SPILL_CM)`), through `CataloguePallet.Loads.cartonsPerKar`; its basis
  line (`catalog.common.karbasis`, with a spill `catalog.common.karbasisspill`, label
  `catalog.simple.kar`) follows the pallet's in the compact footer.
- **Full carrier (2026-11-27).** Emre, on 12 Steelrozen - Display (omdoos 68 × 50 × 40 cm): "Op 3d
  kan ik meer steelrozen drukken dan de catalogus op hoogte van europallet 230 ... normaal gaan er 13
  steelrozen op een pallet van 230, en jij geeft op catalogus 10 aan", "die 13 ... heb ik zelf moeten
  kantelen, dit moet automatisch kunnen". The catalogue printed whole upright layers (`fit`: 2 per
  layer × 5 = 10); `PalletCalculator.fullLoad(carton, spec)` is what the packer (`PalletPacker`, every
  side, the steps a PACKED document counts with) loads on EACH carrier from plenty, at least `fit`'s
  count: 14 there at 218,4 cm (two stacks of 4 on the side, two of 3 on the end). A per-carrier figure for
  any number of carriers: a new (PACKED) quote of k times it counts k carriers (proved for k = 1..5 on
  69,023 cases, the packer capped by MIXED as `packedPallets` does). Steps (the ERP's `pallet-full.ts`
  `fullLoad`, identical on 6,696 cases incl. all 29 real omdozen at heights 160-260 and spill 0/2/5, keep the
  two alike): `fit` 0 (nothing fits on any side) returns 0 BEFORE any `PalletPacker.units` call (review of
  2026-11-27: an EAN typed into Breedte overflowed `intValueExact` and failed every catalogue export and the
  partner containers page); bound = min(deck volume ÷ omdoos volume, weight limit ÷ weight) in pack units, at
  most `fit`'s count or above `FULL_LOAD_MAX_SEARCHED` 1500 and the layers stand; the packer's first pallet
  from bound + 1 omdozen; that count must also go on one pallet ALONE (`pack(…, 1)` leaves nothing), else one
  fewer, at most 8 times, never below `fit`; no hole just under it: each of the 8 counts below
  (`FULL_LOAD_HOLE_WINDOW`) must go on one pallet alone too, else the figure drops below the highest hole and must
  again go alone (at most 4 rounds), since from F + m omdozen the first pallet takes F and the rest m needs one more
  (second review of 2026-11-27: 14,22 × 50,15 × 72,67 cm read 42 while a quote of 83 counted 3 = 42 + 40 + 1; none
  of the 29 real omdozen had a hole); `fit`'s count where it is as high. No climb above the plenty
  count: the first version climbed while one more went alone and printed 21 bowls (40 × 30 × 38) per kar where
  the packer loads 20 per kar from plenty, so a quote of 42 counted 3 karren. The packer is untouched (still
  frozen for PACKED documents); this only asks it for one full pallet. `CataloguePalletFit.Fit` (a class now,
  no longer a record) keeps each omdoos's figure per export (`ConcurrentHashMap`), a search being a few packer
  runs of well under a millisecond. Effect on the 29 omdoos sizes of 2026-11-26: 48 of the 87 standard figures
  (europallet 260 and 230, kar 230) went up, none down, e.g. steelrozen 12 → 16 at 260 cm, 10 → 14 at 230,
  kar 5 → 9; DOM-15X30 12 → 22; DOM-7X23 46 → 87 (thin omdozen on their side). The partner portal's pallets
  per product (`PartnerContainerReader.palletsOf`, through the port's `cartonsPerPallet`) follow: fewer pallets
  where more go on one.
- **Loading heights and spill per catalogue PDF (2026-11-26).** Emre: "Catalogus pdf zowel korte en
  lange daar moet ik ook eigenlijk kunnen aanpassen op pallet en deense car de hoogte zodat dan de
  aantallen kunnen veranderen ook dynamisch want sommige klanten hebben andere standaard hoogtes en
  die willen dan een andere overzicht van ons. ... De spill willen wij ook kunnen aanpassen."
  - **Request** (`POST /api/catalog/export` and `/preflight`, same body): `palletHeightCm`,
    `karHeightCm`, `spillCm`, all nullable; null = the standard (260 / 230 / 2:
    `SalesSettings.standardMaxHeightCm()`, `KAR_STANDARD_HEIGHT_CM`, `STANDARD_SPILL_CM`), so an
    older studio keeps working and gets the standard. Since 2026-11-26 that standard includes the
    2 cm spill: against the PDFs of before, more per pallet or per kar for the omdozen the spill
    helps (none fewer) and the spill basis sentences; only `spillCm: 0` gives the old figures.
    Whole centimetres within what a sales document may store,
    so a catalogue never promises a load no quote can be made on: europallet 16..260 (just above its
    wood to `EURO_HEIGHT_LIMIT_CM`), Deense kar 18..300, spill 0..5 (`SPILL_LIMIT_CM`; 0 is a value:
    no spill). Anything else answers 409: "Pallethoogte moet een heel aantal centimeter zijn, van 16
    tot 260", "Hoogte van de Deense kar moet een heel aantal centimeter zijn, van 18 tot 300",
    "Spill moet een heel aantal centimeter zijn, van 0 tot 5" (the sentence a document's spill is
    refused with). 220.0 is 220. Checked in `CatalogExportService.model()` before anything is read,
    so preflight and export refuse alike, in both layouts.
  - **Port**: `CataloguePallet.loads(Choice)` resolves one export's choice once into `Loads`
    (`pallet()` / `kar()` → `Basis`: the NOMINAL floor, the height used, the weight limit and
    `spillCm`; `cartonsPerPallet(carton)` / `cartonsPerKar(carton)`). `CataloguePalletFit` builds
    both specs with `SalesSettings.pallet(profile, height, spill)`, the builder every document uses,
    so the kar takes the spill across its width only (`PalletProfile.spillsAlongLength()`) and the
    counting path is untouched (the floor is an input). The limits and the refusals live there too
    (catalog never imports sales). `basis()` and `cartonsPerPallet(carton)` stay on the port as
    defaults on the standard, for the partner portal (`PartnerContainerReader`), which did not
    change; `karBasis()` and `cartonsPerKar(carton)` had no other reader and are gone.
  - **The choice travels on the model**: `CatalogExportService.Model.loads` (required, resolved in
    `model()`). `PdfCatalogRenderer` no longer holds the port. It is ONE shared bean and two exports
    can render at once: every helper takes the `Loads` as a parameter (`cartonsPerPallet(product,
    loads)`, `palletCapacity`, `palletLabel`, `karCapacity`, `karLabel`, `palletBasis(basis, …)`,
    `karBasis(basis, …)`). Never keep a per-export choice in a field of the renderer.
  - **Both layouts** count every per-pallet and per-kar figure on the export's loads: the compact
    ribbon, the brochure range table, the family specification list and the per-variant line. The
    block splitting follows by itself (`compactFigures` and `capacitiesDiffer` compare the printed
    strings), and the brochure re-measures its sheets and overview pages as always.
  - **Basis sentences**: `{height}` prints the height used. With a spill above 0 the sentence comes
    from two NEW keys, nine languages, placeholders `{size} {spill} {height} {weight}`:
    `catalog.common.palletbasisspill` ("… omdozen tot {spill} cm over de rand …") and
    `catalog.common.karbasisspill` ("… omdozen tot {spill} cm over de lange zijden …"; EN "carton
    overhang up to {spill} cm (on the long sides)", DE "Umkartons bis {spill} cm Überstand (an den
    Längsseiten)"). `{size}` stays the nominal floor: never print 124 × 84. At spill 0 the old keys
    print, word for word. New keys because startup seeding never overwrites a stored value
    (rewording `palletbasis` / `karbasis` in the CSV would never reach production); they print from
    the shipped seed even before the store has them. The translations were written here and not
    read by native speakers, like the older rows.
  - **Compact footer**: the note stands in the bottom page margin, 20 mm = three note lines above the
    brand line, and a page margin does not grow with its text. With the extra clause a price list
    for a named recipient with a validity ran to a fourth line (brand line and page number 1,3 to
    1,7 mm from the paper edge): in Greek with any recipient name and, with a long recipient name,
    in other languages too. Measured with four long names on the note with named units, a validity
    and spill 2: Portuguese from 75-77 characters, Turkish at 79-80 (one of the names); a name in
    capitals from 60 (Portuguese), 64 (Turkish) and 70 (French) characters; NL, EN, DE, ES and PL
    stayed at three lines and nothing reached a fifth. So the second layout (3 mm more bottom
    margin, a few seconds, possibly a page) follows the note's length, not two languages.
    `CompactFooterFit` counts the lines of a
    hidden copy of the note (`.footer-probe` in `catalog.html`: absolute, `visibility: hidden`, the
    width, padding, font size and line height of `.running-footer`; a footer in a margin box is not
    in the document's box tree, an absolute box hangs off the root layer) and `compactPdf` lays the
    document out again with `footerRoomMm` 3 mm deeper per extra line (at most three), photos
    reused. Every other compact PDF is written from its first layout, as before. The note is
    composed once in Java (`compactFooterNote` → `{footerNote}`), so the footer and its probe cannot
    differ; a change to `.running-footer`'s text metrics must be made on `.footer-probe` too (they
    share one rule). The brochure's overview footnote needs nothing: it is measured already.
  - **Preflight** answers `load: {palletHeightCm, karHeightCm, spillCm}`, the resolved numbers
    (260, 230, 2 without a choice). Its presence tells the studio this server honours the fields:
    an older backend drops them silently (Jackson ignores unknown fields) and prints the standard,
    so the studio holds a non-standard export until it sees `load`. That makes the round's release
    order (frontend first) safe for the catalogue too.
  - **Journal**: `catalog_export.pallet_height_cm numeric(6,1)`, `kar_height_cm numeric(6,1)`,
    `spill_cm numeric(4,1)`, nullable: the values the PDF was MADE with, the standard of that day
    included (the standard has moved before), null on a row from before. `Header` and `Detail`
    carry `palletHeightCm`, `karHeightCm`, `spillCm`; the customer's Logboek entry lists
    "Pallethoogte", "Hoogte Deense kar", "Spill" only for what the request chose (no unit in the
    label, as a document's "Maximale pallethoogte" and "Spill": one wording for the load in the
    Logboek; the field names are unchanged and nothing reads the labels).
    `docs/migrations/2026-11-26/catalog-export-load-basis-postgresql.sql` (rerunnable, Dockerfile
    COPY and runner line after the spill's; Hibernate's update adds the same three columns).
    Unchanged: a PDF without prices and without a recipient is not journaled, whatever its heights,
    and the file name does not carry the height (two PDFs for two heights share a name unless made
    for a named recipient).
  - **Rollback**: an older image ignores the request fields and the three columns (its journal rows
    store nulls) and prints the standard of its own build; the two copy keys stay in the store
    unused. Fix forward.
  - **Checked 2026-11-26** on local PostgreSQL copies of production (today's without photos, the one
    of 11-15 with photos), jar on 127.0.0.1 with every outward switch off. Each of the 84 non-demo
    products exported on its own, both layouts, at four loads (standard, 220 / 190, 180 with spill 0,
    spill 5): 1 344 printed figures equal an independent reference of the rule, 0 differences.
    Figures that differ from the standard: at 220 / 190 pallet 78 and kar 73 of 84; at 180 with
    spill 0 pallet 82 and kar 21; at spill 5 pallet 29 and kar 23. 34 × 20 × 35 cm: 84 per
    europallet at spill 0, 98 at 2. Refused: 261, 15, 220.5 (pallet), 301, 17 (kar), 6, 1.5, -1
    (spill), on preflight and on export. The compact footer with an 86-character recipient, prices
    and a validity in nine languages: lowest ink at least 4,2 mm above the paper edge in each (PT and
    EL through the second layout; no other case took one with this name, which prints cut at 76
    characters; a wider name, 79-80 characters or in capitals, takes TR and FR there as well: read
    from the laid-out note in a throwaway driver, not exported). 48 exports eight at a time on three loads,
    both layouts: each printed its own figures and heights. The port's standard answers (pallet and
    kar basis, both figures of 101 omdozen) are identical to the commit before, so the partner
    portal's pallets did not move. 54 PDFs with photos were rendered and looked at (both layouts; NL,
    EN, DE, EL at five loads, the compact price list in all nine): 48 pages per Handelscatalogus, 9
    per Compact overzicht (8 in Greek, 9 for its price list), no overview page ran into its footnote.
    The migration ran twice by hand on a copy without the columns. Not run: the partner portal's own
    endpoints (no partner login locally), H2, an older studio against this backend.
- **Photo export (ZIP)**: `POST /api/products/photo-export` (admin) takes
  `{scope: ACTIVE|WEBSITE|ALL|SELECTED, photos: ALL|WEBSITE|CATALOGUE, language}`.
  SELECTED also takes a nonempty `productIds` array of non-demo SKU IDs. It returns a
  15-minute `downloadUrl`; `GET /api/products/photo-export/{token}` is
  PermitAll (the 256-bit token is the authorization) so the browser
  downloads natively. One folder per SKU (`SKU - name - colour[ - size]`,
  Windows/macOS-safe), `01-hoofdfoto` = `Product.mainPhoto()`,
  then website photos, then the rest. In CATALOGUE mode the folder starts with the
  catalogue lead, then eligible series detail/overview choices and remaining published
  catalogue photos for this SKU or its entire family. Distinct original storage keys
  are preserved even at identical pixel and byte sizes. The ZIP holds the stored original bytes
  (family photos: the `large` object, never `small`), STORED entries, one
  blob in memory at a time. LEESMIJ.txt/README.txt is written last, texts
  from `i18n/photo-export-text.csv`, and carries no prices, costs,
  supplier, stock or HS code. Tickets live in memory
  (`PhotoExportTokenStore`): this assumes one backend instance.
- Product remains the stock-bearing SKU. Optional `familyKey` groups variants;
  unique `publicHandle` is the stable public identity. WEBSITE and ORDER_APP
  each have DRAFT/READY/PUBLISHED state; legacy and new rows default DRAFT.
- `Product.publicationIssues()` is computed and publication is rejected until
  active/content/category/photo/price/carton/handle requirements are complete.
- Public consumers use `GET /api/v1/public/catalog?channel=WEBSITE&language=EN`.
  It is a purpose-built safe DTO: no supplier, cost, margin, HS code, internal
  source or exact stock. Public photo bytes have a separate PermitAll route and
  remain inaccessible unless the SKU is published on at least one channel.

### Photo roles (2026-09-22)
- Photos are keyed `F<familyPhotoId>` (series photo, "reeksfoto") and
  `P<productPhotoId>` (own photo, "losse productfoto"); the signed ids of the
  website/catalogue choices map onto them (positive F, negative P).
- `GET /api/products/{id}/photo-overview` is the one read model for the ERP
  photo section; `PUT /{id}/photo-roles` (MAIN, QUOTE, CATALOGUE_VARIANT,
  CATALOGUE_OVERVIEW, CATALOGUE_DETAIL, DOCUMENTS) and `POST /{id}/photos/promote`
  ("Zet in de reeks") answer with it. Picking an unpublished series photo for
  a role publishes it for that channel first; DOCUMENTS publishes nothing.
- `ProductFamilyEntity.websiteQuotePhotoId` is the quote-page photo
  (`WebsiteQuotePhotoChoice`): a stored choice counts only while it is in the
  WEBSITE gallery, else the first colour's primary. Public `quoteImageId` and
  the revision digest carry the resolved id; the general family PUT never
  writes it.
- Explicit alt texts are optional: `FamilyPhotoAltText` generates
  "family name — colour" in the requested language, so publishing a series
  photo no longer waits for nine hand-written alts. Explicit alts still win.
  Exception: a legacy row with `published_channels_json` null keeps its old
  rule (all channels only with a non-blank explicit alt, else internal), so
  the deploy publishes nothing new; the publication command stores explicit
  channels and then the generated alt applies.
- The overview's `main` (explicit false while automatic) is the colour's main
  photo, `Product.mainPhoto`: the website lead, else the first series
  projection, else the first photo. The photo export and the legacy field
  read it. Quotes and invoices no longer do: see "Quotes and invoices have
  their own photo (2026-12-07)". Series photos carry `publishedChannels`
  (stored choice) next to the effective `visibility`; channel switches start
  from the former.

### Quotes and invoices have their own photo (2026-12-07)
- Owner's ask: "Offertes en facturen foto product manueel kunnen veranderen
  ... mag de catalogusfoto standaard nemen maar wij moeten ook manueel kunnen
  wijzigen". Before, they printed the website choice.
- One rule, `Product.photoForSalesDocument()`: the photo that leads
  `PhotoRole.DOCUMENT` (chosen by hand), else the one that leads `CATALOGUE`
  (the colour's catalogue choice), else the first own photo (what the
  catalogue takes for a colour without a choice), else `mainPhoto()`. It needs
  nothing but the product's own photo rows, so pricing, the pdf and the
  portal pay no extra query. It is the colour's own catalogue photo, not the
  series' "Grote catalogusfoto": in a one-colour series with a series choice
  the two can differ, and the hand choice is there for that.
- Read by: `PdfQuoteRenderer.productImage` (quote and invoice pdf),
  `SalesPricingCalculator` (`PricedOrder.Line.photoUrl`: the ERP's order
  lines and, through `CustomerQuoteMapper`, the customer's quote page) and
  `PortalResource` (the page's product list and its token photo route,
  cached a day). Not read by: the photo export and `main` (`mainPhoto`), the
  partner portal (`SalesPhotoService`), purchase documents, the ERP's other
  thumbnails (frontend `salesPhoto`).
- Stored as the word `DOCUMENT` in `product_photo.lead_roles`, next to
  WEBSITE and CATALOGUE: no schema change. On an own row or on the colour's
  projection of a series photo (this colour's or one of all colours; another
  colour's is refused with 409). `ProductPhotoCommandService.setRole(…,
  DOCUMENTS, key)` goes through `setLead` without `publish`; a null key hands
  it back to the automatic rule. `ProductService.setPhotoLead` logs "Foto op
  offertes en facturen gekozen / losgelaten" and queues no website rebuild
  for it. `promote` carries the lead to the series photo like the other two;
  a projection that disappears (photo deleted or given to another colour)
  takes the choice with it, and the automatic rule answers again. The public
  feeds test for the exact words WEBSITE and CATALOGUE, so the new word
  reaches no channel.
- Overview: `places.documents` now has role `DOCUMENTS`, `chosenKey` = the
  stored choice, state CHOSEN or AUTOMATIC (never CHOSEN_NOT_SHOWN: a document
  prints an unpublished photo too) and for AUTOMATIC the reason of the step
  that decided: `CATALOGUE_CHOICE`, `FIRST_OWN_PHOTO`, `WEBSITE_CHOICE`,
  `FIRST_SERIES_PHOTO`, or `NO_PHOTO`. `Places.documents()` repeats the steps
  of `Product.photoForSalesDocument` on the entity rows: change the two
  together. `photos[].chosenFor` also lists DOCUMENTS; `photos[].roles` and
  the other legacy fields did not change.
- Checked 2026-12-07 on a local copy of production (2026-11-18, 84 products):
  73 products print another photo than before, 11 the same; nothing but the
  documents place differs in any overview; 36 sales pdfs keep their words and
  page counts; the portal view of a sent quote differs in `photoUrl` only.

### What each place really shows (2026-10-12)
- The photo overview (and so the answers of `PUT photo-roles` and
  `POST photos/promote`) also carries `places`: eight places, always present,
  each `{shownKey, chosenKey, state, reason, role, scope, relatedProductId,
  relatedLabel, thisColour}`: `websiteColour`, `websiteOpening` (first photo
  in series order, no role, no Hoofdfoto decides it), `documents`,
  `websiteQuote`, `catalogueColour` (brochure colour strip),
  `catalogueDetail`, `catalogueOverview`, `catalogueCompactRow`. State is
  CHOSEN / AUTOMATIC / CHOSEN_NOT_SHOWN / NONE; `reason` (enum
  `ProductPhotoOverviewDto.PlaceReason`) is null only for CHOSEN. The legacy
  fields (`main`, `quote`, `catalogueVariant`, `catalogueOverview`,
  `catalogueDetail`, `photos[].roles`, `visibility`) keep their old values
  and their null-when-automatic contract; never change them.
- Next to it: `otherPhotos` (another colour's own photo a place names; never
  mixed into `photos`), `photos[].chosenFor` (every colour that stored the
  photo as website or catalogue choice), `seriesLiveOnWebsite` (series
  active + PUBLISHED + a website photo + one colour that is active and not
  demo: "the feed carries it", not "the rebuild succeeded"),
  `colourOnWebsite`, `websitePageUrl` (`enrosed.website.base-url` +
  `/nl/products/<publicHandle>/`, null when not live or no handle) and
  `catalogueAssumption`. Rebuild state is not in the overview: the screen
  reads `GET /api/website-rebuild`.
- The three brochure places describe ONE assumed export
  (`catalogueAssumption`): BROCHURE, photos on, one photo per series, every
  colour of the series that is not demo, inactive ones included, by
  `variantPosition, id`. That is the Catalogusstudio default (the export only
  drops demo products). An inactive colour therefore counts for the colour
  strip and its own photos and catalogue choice count; only its series
  photos fall out (not eligible). The website side uses the stricter "active
  and not demo" list. A real export of a subset, the studio's saved order or
  more photos per series can print otherwise.
- A series with one colour in that selection (or a product without a series)
  prints no colour strip: `catalogueColour` is `SINGLE_COLOUR_SERIES` and the
  colour's catalogue choice arrives as `catalogueDetail` AUTOMATIC /
  `THIS_COLOUR_LEAD`. For an automatic `websiteQuote` with reason
  `FIRST_COLOUR_WEBSITE_PHOTO`, `relatedProductId` is the deciding colour
  (first sold colour with a website photo), also for an all-colours photo.
- The selection rules live once, in the pure class `CataloguePhotoPlan`
  (`family`, `variantCandidates`, `compactRow`; no CDI, entities or I/O).
  `PdfCatalogRenderer` prints from it and `ProductPhotoOverviewService`
  describes from it, so the two cannot drift; the overview reads no blob
  ("usable" = storage key + `sizeBytes > 0`). Guards:
  `PdfCatalogPhotoSelectionGoldenTest` (pins what the PDF prints; do not
  edit it to make a change pass), `CataloguePhotoPlanTest`, and
  `CataloguePhotoOverviewParityPersistenceTest` (renders the assumed export
  and compares every printed picture with the overview's `shownKey`).
  `CatalogExportService.model(Request)` is public for that test.
- `PUT /api/product-families/{id}/catalogue-photos` checks a series choice
  against `CataloguePhotoChoices.available` only when the id differs from
  the stored one, so "Formaat" (or the other choice) can be saved while a
  stored choice is no longer available; that choice stays stored, is not
  printed and shows as CHOSEN_NOT_SHOWN / `CHOICE_NOT_AVAILABLE`.
- The start-up foam backfill is create-only for the seed photo
  (`CatalogFoamPhotoBackfillService.ensurePrimaryPhoto`): an existing
  `catalog-primary-red` series photo is never moved, re-bound or
  re-published, and a missing one is created only for a series without any
  series photo. A seed photo the owner deletes stays deleted. The rest of
  the backfill (key canonicalisation, the "Mixed" bear colour) is unchanged.
- The website revision digest (`WebsiteCatalogRevisionService.category`)
  ends a category block with the term `category-photo` + the first photo's
  id, storage key, width and height, only when the category has a photo
  (pinned digests of photo-less fixtures stay valid). Adding, removing or
  reordering the first category photo now really starts a rebuild; the first
  start after this deploy queues one rebuild on a database with category
  photos.

### The Maat is one language-neutral value (2026-09-28)
- Owner decision after the diamond displays printed 4.5*4.5cm in every
  language while their Maat said 4.8*4.8cm (stale per-language copies left
  by the startup backfill): the Maat (`product.variantSize`) is not
  translated at all. Every output prints the base as typed in every
  language: quote/invoice PDF, PDF catalogue (brochure, compact, simple),
  purchase PDF (supplier-facing too), inspection brief, photo-export folder
  names, `Product.describeIn` and public `VariantDto.size`.
  `textSources.size` is the requested language whenever there is a size
  (exact in every language, like `unit`), so the strict endpoint, the
  strict PDF check and `PublicLocalizationCompletenessService` never miss
  a size and `websiteBuildReady()` never waits for one.
- `ProductText` has no size. `product_text.variantsize` stays in the schema
  (Hibernate validation, H2 dev files, rollback) but is retired: never read,
  and every save through `CatalogMapper` or the translation endpoint writes
  null; a row left with nothing but a size is empty and is dropped.
  `ProductDto.TextDto.variantSize` stays in the JSON for older ERP clients:
  always null in responses, ignored in requests (also not length-checked).
  The translation CSV has no `maat` column any more (`sku;taal;naam;
  beschrijving;kleur`); an older file with a sixth `maat` column, or an
  older workbook with `Variantmaat` on Vertalingen, imports without it.
- The startup backfill seeds colours only. Shared fields and duplicate copy
  names, descriptions and colours; a new Maat on a duplicate is just the
  new base (`VariantSizes`, Small -> Klein, is gone).
  `Product.textsFollowingColourChange` keeps only the colour rule: copies of
  the old base colour follow a new base, real translations stay.
- The website revision hashes `product.variantSize` and no per-language
  size, so a base-size edit changes it and queues a rebuild; a leftover
  per-language value does not. Dropping that term changes the revision once,
  so the first start of this release queues one rebuild.
- The translation endpoint's revision keeps a constant empty placeholder
  where it hashed the per-language size: a row without a size keeps its
  revision over the deploy, so an ERP translation tab or an AI translation
  batch copied before it still saves. Only products whose rows held a size
  (cleared or deleted by the migration below) get a new revision, once.
- `docs/migrations/2026-09-28/product-text-variant-size-neutral-postgresql.sql`
  (marker `product-text-variant-size-neutral-2026-09-28`, advisory lock,
  early return, listed after the 2026-09-27 repair) runs once: a product
  without a base Maat whose translations carried one takes the English (then
  Dutch, then any) value as its base, except when the activity log records a
  Maat edit of that product (an editor emptied it; before 17ff7ff a base edit
  left the copies behind) or an active product of the same family already
  has that colour and size (`FamilyVariantRules`: a duplicate option blocks
  the family's website build and every further edit). Then every
  `product_text.variantsize` is cleared and rows left with no name, public
  name, description or colour are deleted. `before_state` holds
  `promotedBaseSizes`, `clearedSizes` (skipped promotions included) and
  `deletedEmptyRows`. No DROP: the column stays. H2 dev is not migrated;
  its leftover copies are never read and disappear on the next save.
- Before the production deploy, list the candidates read-only and show Emre
  which Maat is promoted and which stays empty:
  `select p.id, p.sku, p.familyid, p.colour, p.active, t.language,
  t.variantsize, exists(select 1 from activity_log a where
  a.entity_type='PRODUCT' and a.entity_id=p.id::text and a.changes_json
  like '%"variantSize"%') as maat_edited from product p join product_text t
  on t.product_id=p.id where nullif(btrim(p.variantsize),'') is null and
  nullif(btrim(t.variantsize),'') is not null order by p.id, t.language;`
- The schema stays compatible, the rendering of an older image does not: an
  image before this release wants an explicit per-language size in its
  strict projection and `PublicLocalizationCompletenessService`, so on the
  cleared data it reports every Maat missing (strict builds refused,
  `websiteBuildReady()` off). A website build that starts between the
  pre-deploy migration and the switch fails; the new release queues a fresh
  one on startup. Do not start or retry a build by hand during the deploy.
  Rollback: before or right after starting the older image, run the two
  restore statements in the migration header (re-insert `deletedEmptyRows`,
  then write `clearedSizes` back by product and language).

### Sales units: what one piece is called (2026-09-22)
- `Packaging.salesUnit` stays the commercial basis (PIECE or DISPLAY);
  `Packaging.unitKey` (`product.packagingunitkey`, nullable = "stuk") names
  the piece: stuk, bowl, stolp, box, roos, hart, beer. Translations and plural
  forms (Polish few/many, the whole "per" phrase) live in
  `i18n/unit-names.csv`, read through `shared/UnitNames`; the "stuk" rows
  reproduce the old wording exactly. Unknown keys are rejected on write and
  read as "stuk".
- A null `packaging.unitKey` on the product PUT keeps the stored unit (also
  when `packaging` is null); PACKAGING shared fields and duplicates copy it;
  the Excel/CSV exchange has it as the last column `eenheid`.
- Documents (owner decision, a65c3f4): a product packed in a display leads
  with the price of one full display, like the website, portal and
  catalogue: "€ 31,60 per display van 8 bowls" (priced per bowl) or
  "€ 60,00 per display" (priced per display), then the piece price
  ("€ 3,95 per bowl" / "≈ € 5,00 per bowl", two decimals rounded up since
  2026-12-18) and the display/loose counts.
  Plain pieces print "per bowl". A display carton reads "5 displays per doos
  (40 bowls)", one carton noun per line. `sales/application/SalesUnitText`
  holds the shared quantity phrases (PDF, packing slip, mail).
- Clients get `UnitDto {key, one, few, many, other, short, per}` in their
  language: portal lines/catalogue, public `VariantDto.unit` (source always
  exact, `textSources.unit`) and `PublicQuoteDtos.ProductPrice.unit` (kept when
  prices are hidden). `GET /api/products/unit-names` is the Dutch ERP pick-list.
- Reworded seed copy never reaches production (the loader only inserts
  missing keys): unit-aware catalogue wording uses new keys
  (`catalog.quantity.displayunits`, `catalog.price.settotalunits`, ...).

### Verkocht per: the order step (2026-10-14)
- Owner decision: per product, sell per **full outer carton** (CARTON, the
  default; every existing product), **per verpakking** (PACKAGE: a display of
  pieces) or **per stuk** in the product's own unit (UNIT: per stolp, per
  hart, per box, or per display on a display basis). One setting governs ERP
  quotes/invoices, the portal, the anonymous website request and website
  ordering. Same unit price whatever the step; tiers unchanged.
- Stored on `Packaging.orderStep` (`product.packagingorderstep`, a plain
  varchar, null = CARTON; it survives packaging NONE like the unit). PACKAGE
  needs a display or gift box (validator). One rule in
  `catalog/domain/OrderSteps`: CARTON = pieces per carton (at least 1),
  PACKAGE = the display's pieces when it is a DISPLAY sold per PIECE with at
  least 2 pieces, else 1 (a gift box holds one piece), UNIT = 1; rounding is
  `ceil(q / step) * step`, 0 stays 0. Quantities stay in sales units.
- Exemptions as before: partner deals, `MarkupMode.CONTAINER_COST` (every
  credit note) and split allocations never round; the save also skips a
  document being tied to a container. Purchasing never rounds.
- Logistics: a part carton ships, weighs and takes pallet room as one full
  carton (`Carton.cartonsFor`), exactly like partner deals; no pro-rata.
- Each sales line remembers the step it was last rounded to
  (`SalesOrderLine.unitsPerOrderStep`, `sales_order_line.unitsperorderstep`,
  null on older lines = the product's step). The calculator uses it, so a
  later step or carton change never re-prices a sent or paid document. The
  server writes it on save (`roundLinesToOrderSteps`), in the preview, when
  a portal proposal is adopted and for a container quote at customer prices;
  it is never read from the client. Such a container quote keeps the
  container's exact pieces until its first save, priced rounded to the step
  meanwhile (as before; not redesigned).
- Wire: `ProductDto.packaging.orderStep` (enum, null on PUT keeps the stored
  value) and `unitsPerOrderStep`; `PricedOrder.Line.orderStep` +
  `unitsPerOrderStep` (the step applied to this line, 1 on exempt documents);
  the same pair on portal lines/catalogue, the split line choice, public
  `VariantDto`, `ProductPrice` and `LineEstimate` (null when a carton step's
  content is unknown). While a quote is open, its portal lines carry the
  step a proposal rounds to (today's, as the portal catalogue), not the
  remembered one. A split refusal names the multiple the line was rounded to.
  The packing slip picks what each line is charged, so it matches the
  invoice; the last carton of a per-stuk line may be part-filled. The Excel/CSV exchange has `verkocht_per` (omdoos,
  verpakking, stuk) as the last column. Only a step other than CARTON enters
  the website revision hash.
- Website: `/configuration` keeps `quantityBasis: FULL_CARTONS` (the live site
  refuses anything else) and adds `quantitySteps: PER_PRODUCT`. An item sends
  `cartons` (old site, carton products) or `quantity` in sales units (rounded
  to the step; a carton product with unknown content refuses it), never both.
  A quantity item is priced without carton content; freight still needs it.
  `WebOrderSnapshot` lines freeze orderStep, unit and basis; account lines,
  mails ("3 stolpen") and the staff summary ("3 → 5 stolpen") word non-carton
  lines in sales units, never "losse dozen" (that means loose cartons).
  Changing a step on an open web order can show a quantity difference.
- Rollout: no production product leaves CARTON until the website that sends
  `quantity` is live.
- Wording (2026-10-15): the ERP calls the step **Klant bestelt per** and the
  basis **Prijs geldt per**. The activity log follows: "Prijs geldt per"
  reads "Display van 12" / "Eén diamant" (logged only when the basis itself
  changes), "Klant bestelt per" reads "Volle omdoos", "Per display"
  (PACKAGE; "Per geschenkverpakking" for a gift box) or "Per diamant". The
  Excel/CSV column stays `verkocht_per` (omdoos, verpakking, stuk), and so
  do the validator's words for it.
- **Per piece on one line (2026-11-10, "Verkoopofferte: aantallen per
  stuk").** `SalesOrderLine.perPiece` (`sales_order_line.perpiece`, nullable
  Boolean; TRUE or null, never FALSE; left out of the JSON while null) says
  staff chose that this line is not rounded to its product's step. Such a
  line behaves as a line of a UNIT product: the quantity stays as typed, the
  stamped `unitsPerOrderStep` is 1, the piece price is the same, and a part
  carton still counts as one full carton for cartons, m³, kg, pallets and
  freight. `SalesPricingCalculator.unitsPerOrderStep` returns 1 for it
  whatever is stamped, and `withOrderSteps` rounds with 1.
  Request rule (`SalesOrderService.withPerPieceChoices`, PUT and preview):
  on a document that rounds, an existing line id (same product) keeps the
  stored choice when the field is absent or null, true or false sets it; a
  new line without the field is not per piece. On a document that keeps
  exact pieces the request's value is not used (stored stays, new line
  none). A document whose lines are fixed by an advance refuses a change of
  the choice (`sameCargoLines`, `sameQuotedLines`). No other endpoint takes
  it; the website never sets it and keeps rounding by the product's step.
  `PricedOrder.Line` adds `perPiece` (the line's choice) and
  `perPieceChoice` (TRUE where a staff screen may offer the switch: the
  document rounds and the product's step of today is above 1), both left
  out unless true; `orderStep` stays the product's setting. Customer-facing
  readers ask `PricedOrder.Line.customerOrderStep()` (UNIT for such a line):
  the quote link line, account documents and the web order snapshot; the
  quote link's product list answers UNIT / 1 for a product whose line on
  that quote is per piece, so a proposal is not snapped
  (`QuoteService.roundToOrderSteps` does not round it either), and the
  team mail words it in pieces. Carried by: invoice from quote, Nieuwe
  kopie, delivery weeks, both parts of a split, proposal approval, and a
  credit note line (from the credited invoice line, also for a line added
  to a concept credit note). Logboek: "Aantal per stuk · Product N" = ja.
  Migration note: `docs/migrations/2026-11-10/sales-line-per-piece-postgresql.sql`.

### Translation system and public website (Codex, 2026-08-21)
- **Content translations**: `ContentTranslationEntity` + texts per language,
  scoped (`ContentScope`: website copy, legal pages, categories, product
  families). Seeds ship as CSV/JSON under `src/main/resources/i18n/`
  (`website-content.csv`, `public-content.csv`, `catalog-family-copy.json`,
  `catalog-content-backfill.json`); `PublicContentSeedLoader` loads them,
  `CatalogContentBackfillService` fills gaps on existing data.
- **Strict localization**: public catalogue endpoints take
  `strictLanguage=true`; `PublicLocalizationCompletenessService` lists
  every missing path and `LocalizationIncompleteException` refuses to
  serve a language with holes. `ProductFamilyWriteGuard` blocks any edit
  that would make a PUBLISHED/READY family incomplete. The general family
  PUT never overwrites atomic translations (owned by the revisioned
  translation endpoints).
- **Category optimistic locking**: `Category.revision` (@Version); every
  save requires the revision the editor observed. Child-only text edits
  dirty the aggregate via `updatedAt` so the version bumps at flush - a
  forced increment would only land at commit, after the API answered.
- **Website rebuild outbox**: mutations enqueue one debounced
  `WebsiteRebuildEntity` row; a scheduler calls the Vercel deploy hook
  outside the business transaction (`VERCEL_WEBSITE_DEPLOY_HOOK_URL`) and
  polls `WEBSITE_PUBLIC_REVISION_URL` (the site's catalog-revision.json)
  until the deployed revision is LIVE. Unset variables = NOT_CONFIGURED.
- **Public API for the site**: `/api/v1/public/catalog/families?channel=
  WEBSITE&language=XX&strictLanguage=true`, product translations and
  content endpoints. Variant `textSources` carry a source language per
  field; `color`/`size` appear only when the variant has a value - the
  website treats them as optional. `size` is the language-neutral Maat, so
  its source is always the requested language.
- **Public colour text** (2026-10-08, `PublicColourText`): a colour text of
  the product's own in the requested language wins; without one a standard
  pick-list colour (`ColourNames.isStandard`, same normalisation as
  `translate`) prints the dictionary word (`ColourNames.standardName`, the
  dictionary's spelling in Dutch too) and is exact in that language, like a
  unit; any other colour borrows from the fallback chain or prints as typed
  and stays a localization hole. The strict family endpoint, the generated
  alt and `PublicLocalizationCompletenessService` (both channels) share the
  rule, so a new product with a pick-list colour never blocks the website
  build. The website revision adds a `dictionaryColour` term only for a
  variant whose colour comes from the dictionary (pinned digest in
  `WebsiteCatalogRevisionServiceTest`; correcting colour-names.csv changes
  it on purpose). Documents and the legacy public catalogue
  (`Product.colourResolved`) print what they always printed - own or
  borrowed product text first, then the dictionary, Dutch as stored - and
  only count a pick-list colour without any product text as exact, so the
  strict PDF check no longer reports it.
- **Website price switch**: `PUT /api/website/quote-settings`
  `{"pricesVisible":bool}` (table `website_quote_settings`, one row; a
  missing row = visible) withholds prices on the whole public website, not
  only the quote flow. While false no amount leaves an anonymous endpoint:
  the quote endpoints redact through `PublicQuotePriceVisibility`, and
  `PublicCatalogPriceVisibility` nulls `variants[].publicPrice` in
  `/api/v1/public/catalog/families` and `products[].salesPriceEur` in the
  legacy `/api/v1/public/catalog`, for every channel. The families payload
  carries top-level `pricesVisible` so the build knows null is on purpose.
  Redaction happens at the HTTP boundary only: ERP calculations, staff
  endpoints and the per-quote portal keep their prices (the portal only
  opens a quotation that was sent, see Sales / quotes). The hidden state
  adds one term to the catalogue revision (the visible digest is unchanged)
  and a changed value queues the website rebuild in the same transaction;
  the static pages follow after the debounce and the Vercel build. Only
  price fields are redacted: `siteCopy` passes through as staff wrote it,
  including policy amounts in running text (the private-label minimum
  order value in `home.faq.*`, the statutory recovery fee in
  `legal.trade.*`). A backend that boots with the row already false has a
  new revision, so `WebsiteRebuildService.onStart` queues one build. The
  entity and its reader `WebsitePriceVisibility` live in catalog; sales
  owns the write side (`WebsiteQuoteSettingsService`).
- **Migration log**: `docs/migrations/2026-08-21/category-revision-
  postgresql.sql` was executed on the Railway Postgres on 2026-08-21 via
  the TCP proxy (3 categories backfilled to revision 0, description
  widened to 4000). Hibernate `update` cannot add NOT NULL columns to
  tables with rows - future primitive columns need the same treatment.
- **Testing lessons**: config fields on an injected bean are written on a
  CDI client proxy - use `ClientProxy.unwrap` in tests; resource classes
  carry `@RolesAllowed`, so direct calls need `@TestSecurity`
  (quarkus-test-security); the rebuild singleton row survives test
  classes (scheduler commits) - clean it in a committed transaction.
  Qute's test-mode `RenderedResults` recorder is switched off in
  `src/test/resources/application.properties`: it kept every rendered
  template for the whole run, and brochure HTML inlines its images (~77
  million characters), which exhausted the heap. `mvn test` needs no
  heap flags.

### Customer logins for the website quote request (2026-10-05)
- **What it is**: a website visitor asks for a login, staff approve it in
  the ERP (Login-aanvragen), the customer gets a one-time link by mail,
  chooses a password and is logged in. A logged-in customer sees the
  prices in the quote request even while the website price switch is off
  (their own agreed prices where they have them, else the public list), and
  the request lands on the existing customer. Package
  `be.enrosed.account`; tables `customer_login_request`,
  `customer_account`, `customer_account_token`, `customer_session`
  (`docs/migrations/2026-10-05/customer-account-postgresql.sql`; no
  foreign keys, status columns are plain strings).
- **Credentials**: the customer session travels as `Authorization: Bearer
  ecs1_...`, never as HTTP Basic (that is staff; a non-staff Basic header
  is refused before a `@PermitAll` resource runs). Tokens are stored as
  SHA-256 only. `CustomerSessionGuard.require` returns a session or throws
  401 `SESSION_INVALID`; it never answers "anonymous". Passwords: bcrypt
  cost 12 behind a semaphore of four; staff never see or set one.
- **Public endpoints** (`/api/v1/public/account`): `requests` (ask for a
  login), `link-requests` (new password link), `session` (POST log in, GET
  restore), `session/logout`, `activation/inspect`, `activation`, the
  priced quote endpoints `quotes/configuration`, `quotes/preview`,
  `quotes/requests` (`CustomerQuoteResource`), and `prices` (the customer's
  own agreed prices, `CustomerPriceListResource`). Form token purpose
  `ACCOUNT`; one solved challenge is good for one call on the three
  account forms together (`ACCOUNT_CHALLENGE` bucket). Request and
  new-link forms always answer 202 with the same shape; login has one 401
  body for every cause.
- **Staff endpoints**: `/api/login-requests` (list, `/summary`, `/{id}`,
  `/{id}/approve`, `/{id}/reject`) and `/api/customer-logins` (list per
  customer, give, `/{id}/invitation`, `/{id}/withdraw`). The service
  method is transactional and never mails; the resource delivers the
  invitation only after the commit, so a rollback cannot leave a live
  link in a mailbox. A failed mail is `sent: false` plus `lastLinkError`.
- **Prices for a logged-in customer**: `CustomerQuoteResource` asks the
  guard first in every method and returns `PublicQuoteService` answers
  unredacted with `pricesVisible: true`. It never touches
  `PublicQuotePriceVisibility`, `WebsiteQuoteSettingsService` or
  `WebsitePriceVisibility`; the anonymous `PublicQuoteResource` never
  reads a credential. Price basis (Emre, 2026-11-06, replacing "the public
  list for everyone, no customer prices"): the customer's own ACTIVE agreed
  price (klantprijs, `CustomerPriceService.activeFor`) wherever they have
  one, else the public list; a partner customer gets no landed cost. It
  applies on the server, on the logged-in paths only:
  `configurationForCustomer` (`products[].priceSource: "CUSTOMER"`), every
  logged-in estimate (`prepare(..., pricesOf)`: a kept price first, then the
  agreed price as the line's manual price, else the list;
  `lines[].priceSource: "CUSTOMER"`), and the stored lines of a logged-in
  request or order (pinned with `priceSource` CUSTOMER: the website path is
  the one place that pins website lines, the staff pinning skips them). Both
  `priceSource` fields are `NON_NULL` and only the account route sets them,
  so every anonymous configuration, estimate and stored idempotency answer
  reads byte for byte as before. The anonymous routes never look a customer
  price up; anonymous submits always create a new customer. Customer prices
  never travel on anything public (families, layout, photos, revision
  digest, rebuild outbox): a saved customer price is live on the website for
  that customer at once, with no publish step and no rebuild.
- **`GET /api/v1/public/account/prices`** (`CustomerPriceListResource`,
  for the product pages): `{currency: EUR, priceBasis: NET_EXCL_VAT,
  prices: [{productId, unitPriceNet, salesUnit, piecesPerDisplay}]}`, only
  `websiteOrderableProducts()` with an active agreed price, never the list
  price; `piecesPerDisplay` as in the configuration. Guard first (401
  `SESSION_INVALID`), `Cache-Control: no-store, private`, its own budget
  `ACCOUNT_PRICE_READ` 600 an hour per account through `checkKey` (no IP
  bucket, no e-mail bucket), not tied to the ordering switch.
- **Logged-in quote** (`PublicQuoteService.submitForCustomer`): company
  name, company country, e-mail and VAT number of the body are ignored;
  no customer is created or changed; the estimate uses the customer
  record's VAT number. The internal note gets `Aangevraagd via klantlogin
  <e-mail>` and, when they differ from the record, `Contact op aanvraag:
  ...` with every `[` and `]` removed (bracket markers in that note are
  read by staff and code). Stored answers live under idempotency purpose
  `ACCOUNT_QUOTE`, apart from the anonymous ones.
- **Tick box in the anonymous quote** (`SubmitRequest.loginRequested`,
  part of the fingerprint): the internal note gets a last line starting
  with `[LOGIN_AANVRAAG]` and `WebsiteQuoteLoginRequested` is fired.
  `LoginRequestService` observes it AFTER_SUCCESS and only enqueues work:
  a login request can never roll back the quote, and a rolled-back quote
  leaves none. The quote's team mail gains the fact `Login gevraagd` only
  when a note LINE starts with the marker; there is no second push or
  mail for that request.
- **One request per e-mail, first wins**: a later request with other
  details is appended to `later_submissions` (at most five, never
  overwritten). Ceilings: 300 open requests per route, 6 notices per hour
  and 20 per day; beyond those a request is stored silently or, for a
  full route, answered as received but not stored.
- **Background work**: `LoginRequestNotifier.runLater` (common pool, no
  outbox, no `@Scheduled` job). Those threads have no request context and
  no transaction, so every database access there opens its own
  (`REQUIRES_NEW` or `QuarkusTransaction.requiringNew()`).
  `AccountHousekeeping.purge()` does the retention after a login, an
  approval, a rejection and a stored request; never inside a transaction.
- **Mail**: one customer mail, the invitation (`account-invite-mail.html`,
  thirteen `mailAccountInvite*` rows), without office blind copy; the link
  is `<WEBSITE_BASE_URL>/[<code>/]account/#activate=<token>` and its
  lifetime is the single key `enrosed.customer-account.invite-ttl-days`.
  Raw tokens, links and passwords are never logged or returned; the
  mailer refuses in mock mode outside dev and test.
- **Customer deletion** removes the customer's logins, sessions, links
  and login requests (`CustomerDeletionListener`).
- **Tests**: set the notifier's executor with `useExecutor` (a field
  written on the CDI proxy does nothing); the notice buckets and rate
  buckets are committed and shared by the whole run, so use unique
  e-mails and clear the notice buckets where a notice is expected.

### Login activity of website customers (2026-11-15)
- **Why**: choosing a password with the one-time link logs the customer in, but
  only a password login wrote `last_login_at`, so an active login read "Nog niet
  ingelogd" in the ERP. `consume()` now writes it too; the migration
  `docs/migrations/2026-11-15/customer-login-activity-postgresql.sql` filled it from
  `password_set_at` where it was empty.
- **Table `customer_login_event`** (`CustomerLoginEventEntity`): one row per moment a
  logged-in customer used the site: ACTIVATION, LOGIN, LOGOUT (written in their own
  transaction) and, through `CustomerSessionGuard.require`, every call of a logged-in
  page (PAGE, PRICES, ORDER_PAGE, ORDER, ORDER_CHANGE, ORDER_CANCEL, ORDERS, PDF; the
  kind comes from the path, `CustomerLoginActivity.kindOf`). Device = MOBILE/TABLET/
  DESKTOP from the User-Agent; no page, product, address or User-Agent is stored. The
  guard's row is written with `QuarkusTransaction.requiringNew()` and a failure is
  logged and swallowed: statistics never fail a customer's call. Kept 731 days
  (`AccountHousekeeping`), deleted with the customer.
- **History rows** (`history = true`, kinds ACTIVATION / LOGIN / SEEN) were made once
  by the migration from the activity log, `last_login_at` and the sessions on record.
  They are moments without a length. The insert only runs while the table is empty.
- **Visits** are worked out at read time (`CustomerLoginActivity.visits`): a login's
  rows with at most 30 minutes between them, a logout ends one, history rows never
  join measured ones. Length = first to last row (the last page's time is not in it).
- **Staff**: `GET /api/customer-logins/activity?days=1|7|30|90|365[&accountId=]`
  (`CustomerLoginReport`, Belgian days, previous period of equal length, web orders
  from `WebOrders.indexStates()`); `AccountView` gained `lastActiveAt` and
  `recentVisits` (30 days).

### Website orders of logged-in customers (2026-10-08)
- **What it is**: a logged-in customer places an ORDER on the website
  quote page; Enrosed confirms it. Anonymous visitors keep the quote
  request. An order is a concept OFFERTE of channel WEBSITE from the
  ordinary quote series PLUS a row in `sales_web_order` (the order state)
  PLUS a row in `sales_order_delivery` (address and contact typed for this
  order), all with the same id
  (`docs/migrations/2026-10-08/sales-web-order-postgresql.sql`). **The
  `sales_web_order` row alone defines a "websitebestelling"**; the note
  marker and the channel are never the key. A website concept without the
  row is a legacy "Websiteaanvraag". No new status, document type or
  number series, and no field on `SalesOrder`.
- **Kill switch**: `enrosed.website.ordering.enabled`
  (`WEBSITE_ORDERING_ENABLED`, default true), read on every call. Off:
  every endpoint under `/api/v1/public/account/documents` and `/orders`
  answers 404 `NOT_FOUND` after the session guard (what an older backend
  answers; the website then offers the quote request) and the old
  logged-in submit drops its minimum rule.
- **Customer endpoints** (`/api/v1/public/account`, bearer session, GET
  and POST only, `Cache-Control: no-store`): `documents/delivery-defaults`
  (prefill and the website's capability probe, own budget), `documents`
  (list `kind=ORDERS|INVOICES`), `documents/{id}`, `documents/{id}/pdf`
  (`CustomerDocumentResource`, `AccountDocuments`); `orders/preview`,
  `orders`, `orders/{id}/changes`, `orders/{id}/cancellation`
  (`CustomerOrderResource`, `WebOrderService`). DTOs are the allow-list
  records of `AccountOrderDtos`. No sentence of the sales core leaves:
  404 `ORDER_NOT_FOUND` (one body for missing, foreign and hidden), 409
  `ORDER_LOCKED`, `ORDER_CHANGED`, `ORDER_CHANGE_LIMIT`,
  `ORDER_REVIEW_REQUIRED`, `DOCUMENT_UNAVAILABLE`.
- **Writes**: guard, switch, replay, budgets, read-only validation, form
  check (the page's QUOTE token), then the idempotency transaction.
  Stored answers live under purpose `ACCOUNT_ORDER` and are the four
  fields of `OrderReceipt` only. Placing uses the budgets of the logged-in
  quote submit; change and cancel have `ACCOUNT_ORDER_WRITE` (20 an hour
  per login). A filled honeypot gets a pretended 201 without id on place
  and 422 on a change.
- **Minimum order value**: an order below the minimum of the delivery
  country is refused with 422 `items: MINIMUM_NOT_MET`, on validation and
  again in the write. Only lines the ERP can price count; a line without a
  price, or a carton line without known carton content, adds nothing. While the switch is
  on, the old logged-in `quotes/requests` holds the same minimum
  (`PublicQuoteService.validateSubmissionForCustomer`); the anonymous
  request never does.
- **Pricing of an order** (`PublicQuoteService.prepareOrder`): the
  customer RECORD delivered at the typed address
  (`Customer.withDeliveryAddress`), VAT from the record, each line at its
  kept price, else the customer's active agreed price, else the list. The
  stored lines pin the estimate's unit price (`orderDocument`), with
  `priceSource` CUSTOMER where it is the agreed price and the kept line's
  own source for a kept price. The sales core prices the stored document the
  same way through `WebOrderDeliveries.pricingCustomer`, so the estimate
  equals the stored order, the snapshot and `ordered_terms`, its invoice, a
  split part and a "Nieuwe kopie". The customer record is never written by a
  customer path.
- **Snapshot**: `sales_web_order.order_snapshot` freezes the ERP's own
  pricing of the saved document at placement and at every customer change
  (`WebOrderSnapshot`); `ordered_terms` is its fingerprint
  (`WebOrderTerms`), null when freight, a price or carton content was
  still open. The customer keeps seeing the snapshot until the order was
  sent, so unsent staff edits never show under "my orders".
- **Customer change**: until staff take the order the customer replaces
  it whole (`SalesOrderService.updateByCustomer`). A product that stays
  keeps its line id, its unit price (and its source) and its cost; a new
  product gets today's price for this customer (agreed price, else the
  list; Emre's Q3); order date and validity stay. `revision` counts the
  customer's versions (cap 20). The Dutch change summary
  (`customer_change_summary`) goes to the team mail, the push, the history
  and the ERP banner and names a kept price that is no longer what a new
  line would cost ("prijs X behouden: € a, klantprijs nu € b", or
  "prijslijst nu € b"; `OrderFacts.listPrices` / `customerPriced`).
- **Locks**: form stripes, then the `sales_order` row, then the
  `sales_web_order` row. Every writer locks first and reads afterwards.
  Customer paths call `lockDocumentForCustomer`, `updateByCustomer` and
  `QuoteService.cancelByCustomer`; they never run the staff gate and
  never infer "customer" from a missing staff identity.
- **Staff gate** (`WebOrders.afterStaffLock`, inside
  `lockDocumentForMutation`): every staff mutation carries
  `?webOrderRevision=<n>` (`WebOrderRevisionFilter`). A stale revision, or
  none for an order the customer ever changed, is refused with 409
  `WEB_ORDER_CHANGED`, also after a colleague took the order. The first
  staff mutation that passes takes the order "in verwerking" (trigger
  `KNOP` for `POST /{id}/take-into-processing`, else `AUTOMATISCH`); the
  marker is never cleared and a rolled-back action leaves it unset. The
  SYSTEM actor never takes an order.
- **D1 guard** (all in `WebOrders`): an invoice is made, and issued, only
  when price, quantity, freight, extra lines and VAT rate equal what the
  customer ordered, or what the customer approved in the version that was
  mailed (`requireInvoiceable`, `requireIssuable`). An approval through
  the quote link counts only for the version sent (`requireAcceptable`).
  No split and no partner deal on a web order before approval; no delete
  unless cancelled or declined; no reopen of a customer-cancelled order.
  There is no override; soften a rule there and nowhere else.
- **"Factuur versturen" on a web order** (`POST /{id}/web-order/invoice`,
  `QuoteService.invoiceWebOrder`, asked by Emre 2026-11-20: "the customer
  already approved it, they should get the invoice"): one transaction makes
  the invoice and mails it. An order equal to what the customer ordered
  needs nothing more. Other figures (ORDER_DIFFERENT, ORDER_UNKNOWN,
  RESEND_REQUIRED, AWAITING_APPROVAL) need `agreedVia` (TELEFOON, EMAIL,
  WHATSAPP, TER_PLAATSE) and go through the same agreement rule as "Factuur
  maken" afterwards: `createInvoiceFrom(id, true, how)` notes "Akkoord van de
  klant telefonisch genoteerd" (GETEKEND, byCustomer=false, no signature,
  `accepted_terms` = the current figures), then `sendInvoiceByMail`. A
  refused invoice (address, VAT number, freight, minimum) or a failed mail
  rolls the whole thing back.
- **Mails**: order received and order in processing
  (`order-mail.html`, `WebOrderMails`, observers after the commit, the
  timestamp claimed with one conditional update, no job and no outbox).
  The approval mail and the staff cancellation mail of a web order get
  order wording. Every customer mail about a web order goes to the login
  that last placed or changed it (`WebOrderRecipients`), the approval and
  cancellation mail with the record's address in copy. A failed mail shows
  on the order with "Opnieuw sturen" (`POST /{id}/web-order/mails`).
- **Customer address for the invoice ("Leveradres overnemen")**: a
  customer made at login approval has no street, postal code or city, and
  `validateInvoiceForSend` refuses an invoice or credit note without them.
  `CustomerInvoiceData` (pure, one place) names what is missing, writes
  the refusal ("De factuur kan niet uitgereikt worden: bij klant X
  ontbreken straat en nummer, postcode en stad. Vul dit in bij de
  klantgegevens.", HTTP 409 without a code, as before; "verstuurd" instead
  of "uitgereikt" when the invoice is already issued and the record was
  emptied afterwards - such a document shows no notice) and decides the
  offer. The staff view of ONE document (never the list) carries
  `invoiceCustomer` {customerId, company, missing[ADDRESS|POSTAL_CODE|CITY],
  takeover{address,postalCode,city,countryCode}|null,
  takeoverBlockedBy PICKUP|NO_DELIVERY|OTHER_COUNTRY|INCOMPLETE|null};
  null when nothing is missing, or the document is archived, cancelled,
  declined, expired, customer-cancelled, or an invoice/credit note past
  concept. The takeover is offered only when the document's delivery row
  (`WebOrderDeliveries.forDocument`, so also the invoice made from the
  order) is a DELIVERY that fills every empty field and agrees with every
  field the record already has, in the record's country. `takeover` reads
  as the record will afterwards: a field the record already has in the
  record's own spelling, `countryCode` the record's own or null.
  `POST /api/sales-orders/{id}/customer-address-from-delivery` with the
  address staff confirmed ({address, postalCode, city}) answers the fresh
  view. `CustomerAddressTakeover.take` locks the document with
  `lockDocumentForCustomer` (**never the staff gate**: no webOrderRevision,
  the order is not taken into processing and nobody is mailed), then the
  customer row, and calls `CustomerService.fillMissingAddress`, which
  writes only empty street, postal code and city, **never the country**
  (the delivery row has none; the document's country is staff's to
  change), name, VAT number or contact data, and logs a CUSTOMER UPDATED activity
  "Adres overgenomen van het leveradres van <number>". A complete record
  answers 200 and writes nothing; a delivery that no longer reads as
  confirmed is 409 "Het leveradres is intussen gewijzigd. Controleer het
  adres opnieuw."; no offer is 409 "Het leveradres kan niet overgenomen
  worden. Vul het adres in bij de klant.". The website and the customer
  session cannot reach any of this (`CustomerAddressTakeoverHttpTest`).
- **Account PDF**: `SalesPdfOptions.accountCopy()` renders an invoice or
  credit note as issued, without receipts or settlement; the customer
  history never shows a payment state.
- **Tests**: `WebOrderStaffGateTest.Shop` builds customers, products,
  logins and orders and removes them; `WebOrderFlowHttpTest` walks four
  orders over real HTTP. In a `@QuarkusTest` a read outside a transaction
  answers from the test's own session and can be stale after another
  transaction wrote: read inside `QuarkusTransaction.requiringNew()`.
  Not verified on PostgreSQL locally (none on the build machine): the
  migration, schema validation and the row locks first meet it on the
  Railway TEST deploy.

### Mail
- Production sends via **Brevo HTTPS API** (`BREVO_API_KEY`); Railway
  blocks outbound SMTP below the Pro plan, so SMTP settings exist only as
  fallback for other hosts. Dev uses the Quarkus mock mailer.
- The Brevo key is injected as `Optional<String>` - an empty env var must
  not fail startup (SmallRye reads "" as null).
- Quote mail is fully translated; the button says "sign the quotation
  digitally" in the customer's language; signature block with the text
  wordmark (image blocking cannot strip it) and T/M/W contact lines.
- Internal notifications (customer responded in the portal) must never
  block the customer's action: failures are logged, not thrown.

### Market data
- `FreightRate` log: forwarder quotes per route entered by hand, plus a
  weekly **Drewry WCI** (Shanghai→Rotterdam, USD/40ft) scraped lazily
  from their public page. Scrapes are fail-soft: one 4-second attempt,
  every failure serves the cache; a changed page must never break the
  dashboard. FX rates come from the ECB via the frontend, not here.

## Deployment (Railway)

Dockerfile: maven:3-eclipse-temurin-25 build → eclipse-temurin:25-jre,
Quarkus fast-jar. The service settings (Dockerfile builder, pre-deploy
migration command, healthcheck `/api/public/terms`, restart policy) are in
`.railway/railway.ts`, which replaced `railway.json`. Railway never reads
that file during a deploy: a setting reaches an environment only through
`railway config apply`, run by hand per environment, and a deploy uses what
was applied last. To change a setting: `railway config plan` and `apply` on
test, push to test, then the same for production. Check `railway status`
first; a checkout can be linked to production. The file declares the service
whole and lists its variables by name (values stay in Railway), so add a new
variable's name there before the next apply, or the plan proposes deleting
it. Setup once: `npm ci` in `.railway/`, with a current Railway CLI (5.44
cannot evaluate the file; checked with 5.63).
Service env: PGHOST/PGPORT/PGUSER/PGPASSWORD/PGDATABASE (from the
Postgres service), `CORS_ORIGINS` + `PORTAL_BASE_URL` =
https://enrosed-erp-frontend.vercel.app, `BREVO_API_KEY`, optional SMTP_*.
Public domain: enrosed-erp-backend-production.up.railway.app.

Memory (2026-12-06): Railway bills the memory the container holds. After the
deploy of 2026-11-28 production went from ~1.2 GB to ~5.2 GB in four working
days and stayed there (CPU near zero), so ~$52 a month at $10 per GB-month.
The heap may shrink (periodic full GC), so the growth sits outside it: glibc
keeps memory that image decoding, fonts and PDF work free in per-thread
arenas. The Dockerfile sets `MALLOC_ARENA_MAX=2` and
`-XX:TrimNativeHeapInterval=60000` against that. `shared/runtime/MemoryWatch`
logs one `Geheugen:` line an hour (container with file cache, Java process,
heap, JVM outside heap, native rest, threads, child processes such as TICA's
Chromium); read it from the deployment logs to see which part grows. At 04:00
Europe/Brussels it asks Railway to restart the deployment (`deploymentRestart`,
same container image, about a minute down) when the container holds more than
`MEMORY_RESTART_ABOVE_GB` (2.5) and has run six hours; that needs a Railway
token in `RAILWAY_RESTART_TOKEN` (project token tried as `Project-Access-Token`,
then as a bearer token). Without a token the night check only logs a warning.
`MEMORY_RESTART_CRON=off` switches it off.

## Gotchas learned the hard way

- `@ConfigProperty String` + `${VAR:}` crashes startup when VAR is unset;
  inject `Optional<String>`.
- Qute templates call record accessors reflectively - grep templates too
  before declaring code dead.
- Qute 3.38 loses the first operand of an `{#else if}` that starts with a negation (`!a`, `! a`,
  `!(a)`) when any operator follows (`&&`, `||`, `and`, `or`, `==`, `!=`, `<`, `>` ...): `{#else if !a && b}`
  reads as `b`, `{#else if !a == b}` as `b` (`IfSectionHelper.parseParams` loses the else block's "if"
  token, and the block then drops the negated group in its place; measured 2026-11-27 over every truth
  value). A plain `{#if !a && b}` and `{#else if b && !a}` are right. Wrap the whole condition:
  `{#else if (!a && b)}` (`{#else if !a && (b)}` is still wrong). The v2 pakbon was the only template
  with the pattern.
- SalesEntities holds several entities in one file; pattern-matching an
  edit can silently hit the wrong entity - target the exact class.
- Tests are green at 19; the DocumentText parity test is the guard rail
  when touching i18n CSVs.
- `java -jar target/quarkus-app/quarkus-run.jar` is built for PostgreSQL:
  `quarkus.datasource.db-kind` is fixed at build time by the prod profile, so
  the packaged app refuses an H2 URL. To try a packaged build on the H2 file,
  build with `mvn package -Dquarkus.profile=dev` and run it with
  `-Dquarkus.profile=dev`; to try the real jar, give it a scratch PostgreSQL
  (PG* variables, plus `SMTP_HOST` and `PUBLIC_FORM_HMAC_SECRET`, which the
  prod profile requires).

## Jaarinventaris (2026-10-09)

The yearly stock count and the year-end closing stock with value for the
accountant, under Belgian rules. Module `be.enrosed.inventory`; the lot
cost lives in `be.enrosed.sourcing` because it reads the reconciliation.
Nothing existing changed behaviour: no existing table, endpoint or
scheduled job was touched, and `StockLedger` only gained two readers.

- **Schema**: fourteen additive tables in
  `docs/migrations/2026-10-09/stock-inventory-postgresql.sql`, registered
  after the web-order file. Entities are plain classes with public fields
  in DDL order, IDENTITY ids, every other column nullable, no relations.
  Money has scale 2, unit values 4, the three rates 8, and the migration
  writes the same `numeric(19,x)` so `validate` and `update` end on one
  column type. The two unique
  indexes exist on PostgreSQL only; H2 builds the tables from the
  entities, so the services enforce both rules under row locks.
- **Lot cost** (`LotCostCalculator`, `LotCostService`): the acquisition
  value per piece of a receipt lot (one product on one container).
  Supplier price net of price credits divided by the billed pieces, plus
  the container costs divided by the received pieces. Never the Enrosed
  kost, a margin, recoverable VAT or anything booked under "Bijkomende
  kosten". A foreign payment up to the day ownership passed keeps its
  bank euro, a later one counts at the container rate and the difference
  is listed outside the value. An unpaid amount is taken at the Afspraak
  and marked as estimated until an accrual decision confirms it. A price
  credit lowers the goods of its lot to nothing at most (blocker
  `TEGOED_MEER_DAN_GOEDEREN` for the rest). Credits kept outside the
  value that are together above the cost of the lost pieces block
  (`TEGOED_MEER_DAN_VERLIES`) until every shortage and damage credit has
  the user's own decision; one decision does not clear it.
- **Count** (`StockCountService`, `/api/stock-counts`): one open session
  per location, two phones under the session row lock, a reason for every
  difference. Booking writes one `STOCKTAKE` row per counted line at
  live level + difference, so a sale during the count survives. Before
  it writes, the booking reads every level again from the database with
  the row locked and refuses `TELLING_GEWIJZIGD` when one moved since the
  check; `StockService.write` itself still takes no lock. A
  difference that an unshipped invoice or an unbooked container explains
  is refused until that document is handled or the user confirms.
  A booked count is never undone; a correction session replaces it per
  product.
  A line whose product was deleted is in no list of the booking check
  and in none of the four figures of the session summary, on the count
  page and on the hub alike. Refusals and notices that print a number
  use the singular for 1 (`ClosingNotices.counted`, `pieces`); a refusal
  ends without a full stop, as everywhere in this backend.
- **Closing** (`StockClosingService`, `/api/stock-closings`): one row per
  year and version, `CONCEPT` or `DEFINITIEF`. User input lives only in
  `stock_closing_decision` and `stock_opening_layer`; every other closing
  table is output that a compute deletes and rebuilds. Every write takes
  the closing row with `requireConcept` first. The quantity is the booked
  count rolled to the closing date (`StockRoll`). A ledger row that was
  listed and has left the stock book since stays listed as removed, counts
  for nothing and keeps its place in the chain, so its pieces never move
  onto the row after it; a correction version reads the rows of the
  version it replaces for this. A row that counts for another number than
  it booked, or that was booked at the very instant of a count before the
  closing date, is flagged for review. The value is FIFO per
  receipt lot (`FifoValuer`), a later year carries the frozen layers of
  the previous final closing and never recomputes them. Blockers and
  warnings are `ClosingNotices`; the fingerprint of everything frozen is
  `ClosingHash` (`data_sha256`).
- **Definitief maken** (`StockClosingFinalizer.makeFinal`): locks the
  row, computes once more, refuses `CIJFERS_GEWIJZIGD` when the hash is
  not the one the screen sent and `GEBLOKKEERD` while a blocker stands,
  then copies the company identity, renders the workbook and the PDF from
  the stored rows, stores both through `PhotoStorage` with key, SHA-256
  and size on the closing, and marks the version that was valid until
  then as replaced. A final closing has no write path and no delete
  path; its downloads are the stored bytes.
- **Correction** (`newVersion`): only of the valid final version and only
  while the year has no concept. The decisions are copied in id order
  with who decided and when; the new concept is rebuilt from the data of
  today and `ClosingVersionDiff` lists every product, lot, movement and
  opening value that differs from the stored rows of the version it
  replaces. A later year that was final on the old version is shown, not
  repaired.
- **Files** (`ClosingReportData`, `PdfStockClosingRenderer`,
  `StockClosingWorkbook`): both are built from stored rows only; the one
  live value is the company head of a concept file. The PDF sections and
  their sheets take their tables from the same `ClosingReportData`
  methods, so add a column there and both follow. The files print a
  notice through `ClosingNotices.reportText`, which drops the advice
  sentences of the screen (the `HINT_*` constants). In the PDF a product
  and its lots are one `tbody` that a page cannot split, and the section
  tables have fixed column widths per column kind. Wording rules that the
  tests guard: "Enrosed kost" only as "buiten waarde", "Bijkomende
  kosten" never alone (it is the legal name of the costs that ARE in the
  value), and the word is "waardevermindering", never "afwaardering".
- **Retention**: nothing removes a closing, its rows, its decisions, a
  booked count or the two stored files. A future cleanup that walks
  `photo_blob` without a reference must learn `pdf_storage_key` and
  `xlsx_storage_key` on `stock_closing`.
- **Tests**: `LotCostCalculatorTest`, `StockRollTest` and `FifoValuerTest`
  hold the worked examples to the cent; `InventoryIndependentFlowTest`
  walks count, closing, final, correction and a deleted ledger row over
  HTTP on its own H2 database with hand-calculated figures;
  `StockClosingServiceTest` and
  `StockClosingFlowTest` empty the book inside one rolled-back
  transaction (`quiet()`), book receipts today and date them afterwards,
  and use years in the past. `StockClosingHttpTest` commits a closing for
  2001 and removes it. Not verified on PostgreSQL locally (none on the
  build machine): the migration, the schema validation of the fourteen
  pairs, the two unique indexes and the row locks first meet it on the
  Railway TEST deploy.

## Uitgaven: Aan wie, beurzen en het bedrag incl. btw (2026-10-12)

- **Aan wie** is a stored list (`cost_party`, `/api/cost-parties`,
  `CostPartyService`): the name (unique on `name_key`, the lower-cased,
  space-collapsed name), the defaults a cost to that party usually takes
  (category, VAT rate, channel or fair) and the IBAN (stored without
  spaces, upper-case, shape-checked); no notes. The bookings teach it:
  creating or updating a company cost or a recurring cost, and recording
  an OUTGOING bank movement, call `learn(name, category, vat, channel)`
  after their own `recordActivity`, which adds an unknown name with that
  booking's defaults and never changes a known one (incoming money comes
  from customers, who are no payees). The channel is taught ONLY when the
  category is BEURS, else null: a rent paid under WEBSITE says nothing
  about the landlord. `learn()` is fail-safe: `REQUIRES_NEW`, returns
  early for a blank name or one over 200 characters, catches the
  unique-violation race of two first bookings of one name, and every hook
  wraps it in try/catch, so the list can never cost the user the booking.
  Renaming a party renames the string on company costs, recurring costs
  and bank lines by the same key the list uses (the distinct stored
  spellings are matched in Java in `PanacheCostParties.renameEverywhere`,
  then updated by id, so 'Immo  Ham' follows 'Immo Ham'); the activity
  reads 'Aan wie hernoemd: X → Y · n kosten · m vaste kosten · k
  bankbewegingen'. Deleting one never touches a booking. The three
  services reach the learner through `Instance<CostPartyService>` behind
  an `isResolvable()` guard, so the Mockito tests that build them by hand
  keep working.
- **Beurzen** (`fair`, `/api/fairs`, `FairService`): a fair is a sales
  channel code the costs share with the sales side, so a cost on it lands
  under "Per kanaal"; the cost keeps it in its existing `salesChannel`.
  The code is derived from the label once (diacritics stripped, upper-case
  ASCII, other runs become `_`, at most 40: "Trends & Trade Ede" becomes
  `TRENDS_TRADE_EDE`), may not be DIRECT, WEBSITE, PARTNER or FAIR, and
  never changes; a fair is switched off rather than deleted while a
  company cost, a recurring cost or a sales document carries its code
  (`countBySalesChannel` on `CompanyCosts`, `RecurringCosts` and
  `SalesRepositories.Orders`, injected into `FairService`). `FairSeed`
  runs at every start-up without effect the second time: it inserts TICA
  and EDE when missing, moves the costs and recurring costs on the retired
  category TICA to BEURS with TICA as their fair (unless they named a
  channel), and backfills `cost_party` from every distinct party of the
  costs and recurring costs and every outgoing bank counterparty, with the
  newest booking's category and VAT and the channel only for a BEURS
  booking. The PostgreSQL migration does the same three things in SQL
  (`on conflict (code) do nothing`, the four `update` statements, and
  `insert into cost_party … select distinct on (name_key) … on conflict
  (name_key) do nothing`), so dev H2 and Railway agree.
- **Bedrag incl. btw**: `CompanyCost.amountInclEur` is the inclusive total
  as it was typed in and null for a cost entered excl.
  (`company_cost.amount_incl_eur`, nullable). `vatEur()` is incl − excl
  when a total is stored, else excl × rate; `totalInclEur()` is the entered
  total or excl + VAT. The record accessor `amountInclEur()` deliberately
  stays the raw value: Jackson serializes a record through its accessors,
  so the JSON tells the screen whether the cost was entered incl. (a
  number) or excl. (null). The service scales the total to cents, refuses
  one below excl., and requires it to match the rate within two cents
  (equal to excl. without VAT). Recurring costs stay excl.-only. Migration
  `docs/migrations/2026-10-12/cost-parties-fairs-and-incl-amount-postgresql.sql`
  is registered in the Dockerfile and the runner.
- **Bankkoppeling**: a bank line carries what it settled through hard links,
  `purchase_payment.bank_statement_line_id` and
  `company_cost.bank_statement_line_id` (nullable, indexed, no foreign key),
  exposed as `bankStatementLineId` on `PurchasePayment`, `PaymentRow` and
  `CompanyCost`. `BankStatementService.ManualRequest` takes the optional
  `purchasePaymentIds` and `companyCostId`; `create()` persists the line and
  then links each payment and the cost in the same transaction, refusing an
  unknown one ("Betaling niet gevonden", "Kost niet gevonden") or one that is
  already on a line ("… is al aan een bankbeweging gekoppeld"), so a refused
  link leaves no line and a payment or a cost is on the bank once; a retried
  `requestId` returns the existing line without linking again. The screen
  creates the line AFTER the payments and the cost, so a failed line never
  leaves an orphan transfer, and one line carries every ledger payment of one
  supplier transfer (goods, CIF freight, inspection). `delete()` clears both
  link columns before the line goes; deleting a payment or a cost leaves the
  line, which is the bank's truth. No service takes the link from a form:
  `CompanyCostService.update()/markPaid()` carry it from the stored cost,
  `PurchaseOrderService.updatePayment()` from the stored payment. The text
  marker (`containerbetaling #id`, `kost #id`) stays in the reference for the
  soft-link display of older lines. Migration
  `docs/migrations/2026-10-12/bank-links-postgresql.sql`, the last script of
  the runner.
- **Bankkoppeling met Claude** (2026-12-08, package
  `be.enrosed.finance.matching`): for an open bank line the rules cannot
  place, Kosten & bank sends the 1 to 25 candidates it built from fresh data
  (`{key, kind, title, party, number, amountEur, date, earlier}`) to
  `POST /api/bank-ai/lines/{lineId}` and Claude (`claude-haiku-5-5`, effort
  low, 2,048 tokens, structured `{candidate, confidence, signal}`, no
  fallbacks, no temperature) names at most one. `BankAiPrompt` builds all
  that leaves: the direction, booking day, counterparty and bank text (IBAN
  and long numbers masked, BIC removed, cut before the card number), and per
  candidate its kind, title, party, number, date, the amount only as the
  word equal/lower/higher (`BankAmountMatch.MAX_DIFFERENCE`) and the count of
  earlier links; never an amount, our account or another line. The answer is
  re-checked (a number outside the list is 0, the key comes from the request,
  only HIGH or MEDIUM picks, a refusal is REFUSED and never asked again) and
  kept in `bank_ai_match`, one row per line (offered keys, pick, confidence,
  signal, outcome, model, tokens, who, "Niet juist"; no bank text, no foreign
  key), valid while the sha-256 of amount|booked_at|account|reference|
  counterparty is unchanged. `GET /api/bank-ai` lists those answers
  (`available: false` without the key or when off); `POST
  /api/bank-ai/lines/{lineId}/dismiss` is "Niet juist". It links nothing:
  the service counts a line's links in JPQL, calls no banking, cost, sourcing
  or sales service and writes only its own table; accepting a pick is the
  transaction's own Koppelen, by a click. Keys `enrosed.finance.ai.*`:
  `api-key` (the mail app's `ANTHROPIC_API_KEY`), `enabled`, `model`,
  `effort`, `base-url` (Anthropic or this machine only), `per-hour` (60) and
  `per-day` (300), counted in memory; one question at a time server-wide.
  Migration `docs/migrations/2026-12-08/bank-ai-match-postgresql.sql`, in the
  Dockerfile and the runner.
- **Factuur lezen met Claude** (2026-12-10, read in full since 2026-12-17,
  package `be.enrosed.finance.reading`): `POST /api/invoice-reading` (admin,
  multipart part `file`) sends one dropped PDF/JPEG/PNG/WEBP/GIF (sniffed via
  `MediaUploadPolicy`, at most 20 MB) to Claude and returns everything printed
  on it. `GET /api/invoice-reading/status` = `{available}`. Nothing is stored,
  linked or booked: matching to Aan wie / Leveranciers / container / bank line
  is in the browser, saving is the popup's own button.
  - Request (`InvoiceReadingClient`, the only Anthropic class):
    `claude-opus-5-5`, effort `medium` (property default and fallback), max
    tokens 16,000, 170 s for the first round in all, no SDK retry (one own
    second try after a failure within 20 s: busy, lost connection), beta `server-side-fallback-2026-07-01` + `fallbacksDefault()`,
    structured output `InvoiceReadingPrompt.Reading`. System = one fixed
    text block with `cache_control` (never changes: no name, date or list in
    it). User message = document/image block, then one text block
    (`InvoiceReadingPrompt.context`): our own name, legal name, VAT number,
    address and IBAN from the company settings, today (Europe/Brussels), his
    lists between `<owner_lists>` tags (suppliers name | country first, then
    Aan wie not merged away name | usual category, 400 names in all; the 11
    fixed categories with their Dutch meaning plus every other code on a
    cost), the task; in a repair round one more text block with the failed
    checks. No IBAN/VAT/address of his parties, no amounts, no mail text.
  - Shape: every property required, every figure and date a string (""
    = not printed), booleans `endOfMonth` and `paid`, lists `references`,
    `vatLines{rate,base,vat}`, `lines{description,quantity,unit,unitPrice,
    total,vatRate}` (<= 60), `doubtful`; 61 properties, 0 optional, 0 union
    (counted on the generated schema; the API caps 24 optional / 16 union).
    Supplier: name, knownAs, vatNumber, companyNumber, iban, bic, street,
    postalCode, city, country, email, phone, website. Further: kind, purpose,
    invoiceNumber, invoiceDate, dueDate, paymentTerm, paymentTermDays,
    deliveryDate, periodFrom/To, customerNumber, orderNumber,
    creditedInvoice, currency, totalExcl, vatAmount, totalIncl, prepaid,
    amountDue, totalEur, exchangeRate, vatRegime(+Reason), costKind,
    expenseType, paymentReference, paymentMethod, paidOn, description,
    category, confidence, notes. Prompt: read all pages and lines; printed
    but unsure = given + named in `doubtful`; not printed = "" (never
    invented); VAT summary per rate always (single rate repeats the totals).
  - `InvoiceReadingService.cleaned`: strings to typed values (amounts 2
    decimals, rates/quantity/unitPrice without trailing zeros, exchangeRate 6
    decimals, "1.874,30" and "€ 244,00" also parse), enums compared without
    case (unknown = null; kind OTHER, confidence LOW), `knownAs` only when it
    is a name of his lists (returned in the list's own spelling), category
    only a known code, `vatPct` = the one rate all rows name (also a row
    without figures), else null; a row's blank VAT follows from rate and base;
    a grand total that is not printed follows from the other two or from the
    rows (`totals`, 5 cents for cash rounding; rows with a gap are not added
    up); his own accounts (company settings, bank accounts) are never the
    supplier's IBAN; due date not printed but a term is: invoiceDate + days (end of
    month when asked), `dueDateComputed: true`.
  - `InvoiceReadingChecks` (pure): excl + vat = incl and the sums of
    vatLines (0.02; 0.05 above 20 lines), base x rate = vat per row (0.05),
    IBAN mod 97 + length, +++ and RF mod 97, VAT number checksum BE / NL
    (mod 11 or mod 97), shape for other European prefixes (others pass), our
    own VAT number or name as supplier (not on SALES), invoice date not after
    tomorrow nor older than 3 years, due date not before it, and for a PDF
    with >= 200 characters of text (`BillText`; skipped when the PDF reaches its 8-page limit) totals
    (non-zero) and invoice number must stand in the text. A failed total,
    own-party or text check, or no total on COST/CONTAINER/RECEIPT, asks for
    ONE repair round (same request + the findings in plain English); the
    answer with fewer failures is kept (a tie keeps the first; a figure the
    second one lost counts as a failure); never a third call; a figure that
    follows from printed ones needs no proof in the text; rows that leave out
    a cash discount or a part without VAT are right when excl + VAT = total;
    the round only comes after a first answer within 45 s and gets 60 s; the caps count the reading once. What still fails is in
    `doubtful` and as a short Dutch sentence in `checks` ("Excl. en btw
    tellen niet op tot het totaal", "IBAN klopt niet", ...).
  - JSON (`InvoiceReadingResource.Result`): the 20 old fields unchanged
    (the phone app reads them) plus purpose, costKind, expenseType,
    paymentTerm, dueDateComputed, deliveryDate, periodFrom, periodTo,
    customerNumber, orderNumber, creditedInvoice, vatLines, lines, prepaid,
    amountDue, totalEur, exchangeRate, paymentMethod, paidOn, doubtful,
    checks; supplier adds knownAs, companyNumber, bic, street, postalCode,
    city, phone, website. Lists are never null. Matches fe
    `core/api/invoice-reading-api.ts`.
  - Errors: 400 bad file, 409 not read (off, refusal after the fallback,
    max_tokens, empty or unreadable answer, API error), 429 above `per-hour`
    (60) / `per-day` (300), in memory apart from the bank AI. Keys
    `enrosed.finance.reading.*` (`api-key` = `ANTHROPIC_API_KEY`, `enabled`,
    `model`, `effort`, `base-url` Anthropic or this machine only). Log line:
    kind, model, ms, tokens, stop, line count, failed checks, repair; never
    content. No migration.
  - Local check: `work/kosten-ai/checks/be-reading/samples.py` and
    `edges.py` against `run/fake-anthropic.mjs` (samples in
    `work/kosten-ai/samples`).
- **Extra AI op Bank en Transacties** (2026-12-10, package
  `be.enrosed.finance.assist`, admin, under `/api/bank-assist`): `GET
  /status` = `{available}`. `POST /proposals` `{lineIds (1-25), parties
  [{name, category, vatRegime}] (<= 400)}`: the service reads the lines
  itself (columns only, short `QuarkusTransaction.requiringNew()`, unknown
  ids skipped) and Claude gets per line the id, direction, booking day and
  counterparty + bank text both through `BankAiPrompt.mask` (counterparty
  cut to 120), plus the Aan wie names with category/regime; never an amount,
  account or card number. Back per line: merchant, party (only a name sent,
  else null), category, description (80), explanation (160, "Wat is dit?"),
  country (ISO), vatRegime, expenseType, bankFee, personal, confidence; an
  enum outside its list is null and makes confidence LOW. `POST /question`
  `{question (<= 300), today, parties [names]}`: only those go out; back a
  filter (direction, from/to, words, parties, categories, min/max, status,
  show, limit 1-50) that the screen runs over its own data; `understood:
  false` carries only a title. `BankAssistClient` is the only Anthropic
  class (`claude-opus-5-5`, effort low, structured output, 30 s + 3 s per
  proposal line up to 2 min, one retry, no fallbacks); refusal or max_tokens
  is the calm 409. Errors 400 / 409 / 429 (`per-hour` 120, `per-day` 600 for
  both endpoints together, in memory). Keys `enrosed.finance.assist.*`
  (`api-key` = `ANTHROPIC_API_KEY`, `enabled`, `model`, `effort`,
  `base-url` Anthropic or this machine only). Nothing stored, linked or
  booked; no migration. Log line `Bank assist: <kind> by <model> in <ms> ms,
  <in> in, <out> out, stop <reason>`, never content.
- **Factuur zoeken in je mail** (2026-12-10; second round 2026-12-17, spec
  `work/kosten-ai/SPEC.md` part B; `be.enrosed.inbox.MailInvoiceSearch` +
  `MailInvoiceResource`, admin). Why the first round missed "Ea Ncode .nl":
  Odoo cuts names at capitals and the search looked for words no mail holds.
  - `MailNames` (pure): raw bank names and references in; out domains
    (`eancode.nl`: pieces of 1-3 letters before a lone `.nl/.be/.com/...` are
    glued on), glued labels (`eancode`, `eancodenl`, `qpark`, `royalfloraholland`,
    `floraholland`, `123inkt`, `q8`), phrases, numbers of the references
    (compact; strong = 6+ chars with 5+ digits or a +++ reference, weak = 4
    digits; years, dates, times, BIC, IBAN, card groups and postcodes dropped),
    valid IBANs (mod 97), `written` (a number as the bank writes it) and `shown`.
    Never a variant: legal forms (Nv, GmbH after "Gmb H" is repaired), bank and
    card words (the name stops at the first one), towns (Geel, Amsterdam),
    processors (`PAYPAL *X` = X, `Stichting Mollie Payments` = no name; a domain
    in its reference counts), `ANTHROPIC* CLAUDE SUB` = anthropic, a word that
    names many firms (Royal, Partners) alone.
  - `MailInvoiceFacts` (pure) + `MailInvoiceFactsPass` (scheduled
    `inbox-invoice-facts`, every 60 s after 120 s, SKIP) + entity
    `InboxInvoiceFactEntity` (table `inbox_invoice_fact`, migration
    `docs/migrations/2026-12-17/inbox-invoice-facts-postgresql.sql`, cascade on
    the attachment): at most 15 PDFs a minute, newest first, one at a time, of
    incoming mail of the last 200 days that MailSort calls a bill or whose
    subject/file name holds an invoice word, <= 8 MB, of CONNECTED mailboxes not
    in sync backoff; Gmail with the sync's patience
    (`GmailProvider.attachmentInBackground`, `Caller.TICK`), the demo provider as
    is. `BillText` text -> `|244.00|51.24|` amounts, numbers (4+ digits, compact
    and digit runs), IBANs, VAT numbers, labelled total. Status READ, EMPTY (no
    text or nothing found), FAILED, GONE; only READ has facts; none is retried.
    Gmail RATE_LIMITED/UNAVAILABLE = nothing stored, that mailbox rests this
    minute. Never the text or file. Off: `enrosed.inbox.invoice-facts.enabled`
    (`INBOX_INVOICE_FACTS_ENABLED`). A body re-applied by ThreadStore replaces
    the attachment rows, so their facts are read again.
  - `MailInvoiceRank` (pure): one mail against one payment. Named SENDER (domain,
    or label = the sender domain's registered label, containment only at 6+),
    NAME (from-name words / start, public-domain local part), SUBJECT; numbers
    (strong anywhere incl. the text; weak only in file/bill_ref/subject and only
    beside a name); IBAN (file facts or text); amount in the file (facts) or in
    the mail (subject, snippet, bill_amount, body; without any name only when it
    is the mail's labelled total or largest amount). Kept: any name/number/IBAN,
    or the amount within 15 days. Newsletters (List-Unsubscribe) without amount,
    number or invoice word never; logos/signature pictures never (offeredType).
    Kind FILE (offered files; also a headers-only mail with attachments whose
    file list is not known yet: files []), LINK (an invoice link in text or
    HTML), TEXT (amount in the mail + invoice word or bill). Score: name 40
    (subject 20), number 60, IBAN 50, amount file 45 / mail 35, conflict -25,
    PDF 10, invoice word 5, day 10/5/2, newsletter -10. `certain` = (name,
    number or IBAN) and amount, and (number or within 60 days). Reasons (<= 3):
    "Factuurnummer staat bij de betaling", "Bedrag staat in de factuur",
    "Bedrag staat in de mail", "Afzender komt overeen", "Naam komt overeen",
    "Naam staat in het onderwerp", "IBAN komt overeen", "Rond dezelfde dag".
  - Review fixes (2026-12-17, `checks/review/findings-mail.md` + `verdicts-mail.md`;
    these override the bullets above where they differ). Order of evidence: (1) a
    long number of the bank text in a file (facts or file name), the subject or
    bill_ref decides; a short one (our customer number at ESTA, "3405") counts
    only when the bank text has no long one; months/quarters ("12/2026") are
    weak numbers; card post codes (US94104) and our own VAT/company number and
    IBAN (company profile) are no numbers. When any mail holds the long number,
    no other mail is certain (also in /match when that file is used up). (2)
    Certain on an amount needs the file's labelled total or largest amount (or
    the text mail's total); an amount only on a line is "Bedrag staat ergens in
    de factuur", never certain. (3) `MailInvoiceRank.settled`: same evidence,
    mail on/before the payment day beats a later day (transfers only; a card
    payment, `Names.cardDay` from "... Mastercard 11-12-2026", keeps the mail
    nearest the card's day); two equal ones on the same
    side, nearest more than 3 days off, are both not certain. (4) bill_reminder
    and a NL/EN/FR/DE word list (herinnering, statement, creditnota, betaling
    ontvangen, offerte, proforma, Mahnung, avoir...) in subject/file name: never
    certain, ranked under invoices. (5) /match: lines whose long number stands
    in a mail first, then the rest, oldest payment first; what is used up is
    the file (name+size) of the mail, so one mail with two invoices serves two
    payments; the hit's first file is the one with the number/total. (6) One
    odd file never stops anything: `safeFactsOf`, per-file catch in the tick,
    a non-mailbox Gmail refusal (403 about one file, 4xx) stores FAILED; a 5xx or
    an exception (STUCK) tries the next file of the mailbox: that one reads =
    the first is FAILED, stuck too = Google is down, rest, nothing stored; the resource answers 502 "De mail kon niet doorzocht
    worden" and logs only the exception class. Also: candidates are sorted on
    name/number/IBAN/amount-in-file before the cut at 80; headers-only mail
    (before the connection) of a named candidate or one Gmail lists gets its
    conversation read (`InboxChats.readConversation`, 3 / deep 6) and is scored
    again, mailAsPdf does the same and reads a Gmail-only mail from Gmail
    (`FoundMail.text`); apple/google are bank words only before "Pay"; a typed
    `words` name that leaves nothing is searched as typed; a typed number with
    no name and no amount counts on its own and goes to Gmail.
  - `GET /api/mail-invoices/status` = `{available}`: a CONNECTED mailbox he
    sees (the example mailbox, or Gmail with Google configured).
  - `GET /search`: old `words` (1-4, they count as names), `day`, `before`
    (0-200, default 120), `after` (0-60, default 45) keep working; new `name`
    (repeat, first 8, 120 chars), `ref` (repeat, first 8), `amount` (euro, dot,
    sign dropped), `deep` (default true). 400 when no name, number or amount.
    Stored pass (always): incoming mail of every visible mailbox (TEAM + own,
    example mailbox too; threads removed as SPAM not) in the window, newest 6,000
    light rows + their files and facts, plus ids whose text/subject/snippet LIKE
    the amount written four ways or a strong number; candidates (<= 80, closest
    first) get their text (20,000 chars) and, without files, HTML (100,000).
    Then PDFs never read are read on the spot (budget 3, deep 6, for the whole
    search): first of the best candidates, then of invoice mails <= 15 days off
    (the amount-only case); a stored file's facts are stored. Gmail pass (deep
    and nothing certain): per CONNECTED Gmail mailbox up to three
    `messages.list` (ids only, 15 each, no `has:attachment`, `-in:chats
    -in:sent`, window as above): strong numbers as written, the name
    `{from:domain "domain" label "phrase"}`, the amount both ways; union, at most
    15 mails read (`GmailProvider.foundMail`, format=full, person patience,
    snippet + List-Unsubscribe), a stored mail with known files is not read; no
    new Gmail call after 15 s. A failing mailbox counts in `skipped`; the search
    itself no longer fails with 429/502. Answer `{available, hits[<= 8],
    skipped, searchedFor, deep}`; certain first, then score, then day; the same
    Message-ID once. Hit = old fields + `kind`, `reasons`, `certain`; FileHit +
    `attachmentId` (stored files). TEXT: one file `partId "mail"`; LINK: files
    []; a legacy call (only `words`) gets no LINK hits. `gmailUrl` only for
    Gmail mailboxes.
  - `POST /match` `{lines:[{id, day, amount, names, refs}]}` (<= 150, else
    400): stored mail only (no Gmail, no file read), window of all lines, newest
    8,000; per line the mails with a name, a strong number or the IBAN (40
    closest), texts of at most 400 mails, only certain hits, greedy best pair
    first so one invoice serves one line -> `{available, matches:[{lineId,
    hit}]}`. Measured locally: 150 lines x 5,100 mails 1.6 s.
  - `GET /file`: old `mailboxId&messageId&partId` (Gmail, CONNECTED, visible);
    `attachmentId=` (stored file through `InboxService.attachment`: visibility
    as the inbox, any provider incl. the example mailbox); `partId=mail` with
    mailboxId + messageId: `MailAsPdf` (PDFBox, DejaVu Sans, A4, Van/Aan/Datum/
    Onderwerp + body text, <= 20 pages, escaped text only). Not visible = 404.
  - Log: counts, ms, mailbox ids, Google status words only (never names,
    amounts, numbers, addresses, subjects, file names). Checked locally with
    `work/kosten-ai/run/fake-google.mjs` (Gmail list/get/attachments + token)
    and the data of `work/kosten-ai/checks/be-mail/seed.mjs`.
- **AI in de ERP** (2026-12-11, package `be.enrosed.assistant`, admin, under
  `/api/erp-ai`; spec `work/invoice-ai/SPEC4-erp-ai.md`): `GET /status` =
  `{available}`. `POST /question` `{question (<= 300), today, customers
  (<= 600), products ("SKU · name", <= 400), families, suppliers (<= 100
  each), costCategories (codes)}`: only those go out; back a query (metric,
  groupBy, from/to, customers, products as SKU, families, channels,
  countries, costCategories, compare, sort, limit 1-50) that the browser
  computes with its own Analyses functions; names only as sent
  (case-insensitive exact), an unknown metric = `understood: false`
  (title only, lists empty, rest null). `POST /explain` `{screen
  OVERVIEW|SALES|RESULT|CASH|CUSTOMER, title (<= 120), period, facts (JSON
  object <= 30 KB, else 413)}`: 1-5 bullets `{tone GOOD|WARN|INFO, text
  <= 160}` + suggestion (<= 200 or null); `ErpAiChecks.Figures` drops a
  bullet or suggestion holding a number that is not in the facts (rounded
  as written, a year, a count <= 12 or <= 31 days/weeks/months allowed);
  none left = 409. `POST /order-lines` multipart `text` (<= 20,000) and/or
  `file` (PDF/JPEG/PNG/WEBP/GIF via `MediaUploadPolicy`, <= 20 MB else
  413): the service reads the active, non-demo catalogue itself (JPQL
  columns only in `QuarkusTransaction.requiringNew()`: id, SKU, name,
  colour, Maat, family name, sales unit + piece word + display pieces,
  known carton content, short other-language names) and Claude answers
  lines `{text, productId, sku, quantity, unit
  PIECE|CARTON|DISPLAY|PACKAGE|UNKNOWN, confidence, note}` (<= 80): a
  product only from that catalogue (SKU is the catalogue's own), quantity
  a whole 1-100,000, else null; no product, a rejected quantity or unit =
  LOW. `ErpAiClient` is the only Anthropic class (`claude-opus-5-5`,
  effort low, structured output, 60 s / order-lines 90 s, one retry, no
  fallbacks); refusal or max_tokens = the calm 409 "De AI kon dit niet
  verwerken.". Errors `{status, message, timestamp}`: 400 / 409 / 413 /
  429 (`per-hour` 120, `per-day` 600 for the three together, in memory).
  Keys `enrosed.ai.*` (`api-key` = `ANTHROPIC_API_KEY`, `enabled`,
  `model`, `effort`, `base-url` Anthropic or this machine only). Nothing
  stored, sent or booked; the quote is the screen's own concept. No
  migration. Log line `ERP AI: <kind> by <model> in <ms> ms, <in> in,
  <out> out, stop <reason>`, never content.

## Bank account registry and Odoo authority (2026-10-13)

- `/api/bank-accounts` lists canonical normalized account keys from bank readings,
  statement rows, active sales receipts and cost payments, plus saved metadata.
  Existing `source=ODOO` statement rows immediately make their account authoritative;
  no reimport or metadata write is required. `source`, `archived`, explicit `aliases`,
  `odooJournalId` and `manualMovementsAllowed` tell the frontend how to group the
  overview. Odoo accounts use imported movements as the official ledger; historical
  manual movements and unlinked receipts remain preserved outside that ledger.
- PUT saves a label and explicit aliases. A canonical key and an alias share one
  primary-key namespace in `bank_account`; aliases group old names without rewriting
  any balance or payment. An imported account cannot be downgraded to manual or
  absorbed as another account's alias. No KBC label is automatically merged.
- DELETE archives locally; POST `/{key}/restore` restores the overview entry. Neither
  action deletes financial history, closes a bank account or stops provider imports.
  Manual movement creation is refused on archived and Odoo accounts, including
  explicit aliases. Sales/cost payment registration and allocation remain separate.
- A new Odoo authority claim requires a journal ID, remotely checked against its
  actual EUR bank account. A verified namespace/company/journal binding is retained
  on label-only edits. Sync checks the binding before reading statement rows and
  fails closed if the provider account or configuration changes. No company IBAN
  or journal ID is hardcoded. Existing provenance permits display/alias edits while
  the optional journal mapping remains unset. An explicit sync registers verified
  EUR journal bindings from actual provider account numbers, preserving existing
  labels, aliases and archive flags. Connection checks remain read-only; synthetic
  account-name fallbacks do not create a verified binding.
- Additive migration `docs/migrations/2026-10-13/bank-account-registry-postgresql.sql`
  is copied into the image and runs after `odoo-bank-source-postgresql.sql`.

## Btw-regeling per kost, btw-aangifte, afschrijvingen en deelbetalingen (2026-10-12)

- **Btw-regeling** (`VatRegime`, `company_cost.vat_regime`, plain text, nullable):
  one regime per cost, nine values. `BE` (Belgian invoice, VAT deductible),
  `EU_GOODS` / `EU_SERVICES` / `NON_EU_SERVICES` (reverse charge: we
  self-assess the VAT in 55/56 and deduct it in 59; `reverseCharge()`),
  `FOREIGN_VAT` (foreign VAT on the invoice, a cost here), `EXEMPT`
  (insurance, post, the forwarder's sea freight: base in 82, no VAT),
  `OUT_OF_SCOPE` (bank charges, fines, taxes, wages: not in the return),
  `NO_INVOICE` (a till receipt: the gross amount is cost, no deduction),
  `IMPORT_VAT_PAID` (VAT paid at customs on the import document: a deduction
  with no base, `amountExclEur` 0 and `amountInclEur` = the VAT). There is no
  `IMPORT_DEFERRED` regime: the ET 14000 licence is a company setting
  (`company_profile.import_vat_deferred`, `CompanyProfile.importVatDeferred()`
  reads null as false) that changes the container path only. A forwarder
  invoice with exempt freight, 21 % fees and advanced import VAT is booked as
  separate costs; no line-level VAT. `vatRegimeConfirmed` (`Boolean`, read
  through `Boolean.TRUE.equals`) is false for a regime the backfill or the
  supplier's country derived; `supplierCountry` is the ISO code; `costKind`
  (`GOODS` → 81, `SERVICES` → 82, `INVESTMENT` → 83; null reads as services,
  goods for MATERIAAL on the frontend); `expenseType` is the deductibility
  preset (`STANDARD` 100/100, `RESTAURANT` 0/69, `RECEPTION` 0/50, `GIFT`
  100/50, `CAR` 50/100, `MIXED` 75/100, `CUSTOM` keeps the typed
  `vatDeductiblePct` / `taxDeductiblePct`, both 0–100, null reads 100);
  `depreciationYears` 1–50 and `depreciationStart` (default the cost date)
  only for an investment, nulled otherwise. The quarter of a cost is the
  quarter of its `date`; a cost created after the quarter's filing date (the
  25th of the month after) is badged 'na indiening' on screen, nothing moves.
- **Money, once in Java and mirrored in `finance-metrics.ts`** (`CompanyCost`,
  cents HALF_UP): `vatEur()` = BE/FOREIGN_VAT/null → incl − excl when a total
  is stored, else excl × rate; reverse charge → excl × rate (the stored incl is
  nulled on save); IMPORT_VAT_PAID → incl; the rest 0. `totalInclEur()` (what
  leaves the bank) = BE/FOREIGN_VAT/null → incl ?? excl + VAT; reverse charge,
  EXEMPT, OUT_OF_SCOPE, NO_INVOICE → excl; IMPORT_VAT_PAID → incl.
  `returnVatEur()` (what the return shows) = BE, reverse charge,
  IMPORT_VAT_PAID → `vatEur()`, else 0. `deductibleVatEur()` (grid 59) =
  return VAT × `vatDeductiblePct` (import VAT always 100 %);
  `nonDeductibleVatEur()` = the rest, which is cost and joins the base in
  81/82/83 (Notice §161). `expenseEur()` (what the result analysis and the
  cost totals count) = BE and reverse charge → excl + non-deductible VAT;
  FOREIGN_VAT → the cash total; EXEMPT, OUT_OF_SCOPE, NO_INVOICE → excl;
  IMPORT_VAT_PAID → 0 (own line 'Btw voorgeschoten op invoer').
  `taxDeductiblePct` is reported and never changes a total. A null regime
  (rows from before, unknown) pays like a Belgian invoice and is 'Nog te
  bepalen' for the return.
- **Validation** (`CompanyCostService.regimeChecked`, shared with the
  recurring definitions): the regime is required on create ('Kies de
  btw-regeling'); on an update a body without one keeps the stored regime
  and its confirmed flag (legacy rows). The country is two letters; BE forces
  'BE'; EU_GOODS/EU_SERVICES need an EU member other than Belgium (XI counts
  for goods only); NON_EU_SERVICES a country outside the EU; FOREIGN_VAT a
  country other than Belgium. Reverse charge needs a rate above zero and
  stores no inclusive total; EXEMPT/OUT_OF_SCOPE/NO_INVOICE refuse a rate or
  a total above excl. ('Deze regeling draagt geen btw') and store null for
  both; IMPORT_VAT_PAID needs excl 0 and a positive total, deductibility
  forced 100/100; BE/FOREIGN_VAT check the total against the rate as in round
  one. A preset other than CUSTOM overwrites the two percentages.
- **Betalingen** (`cost_payment`, `CostPayment`, `CostPayments` port,
  `PanacheCostPayments`; no foreign key, the service deletes the payments
  before the cost): several payments on one cost (a KBC invoice paid by
  several transfers). `paidOn` is derived, never typed: `totalsOf(cost,
  payments)` reads paid = Σ amounts, paid once Σ ≥ cash total − € 0,01 with
  `paidOn` = the last payment date (else null), open = cash total − paid and
  0.00 once paid (a cost settled a cent short never reads 'Deels' next to
  'Betaald'); overpayment is allowed ('Te veel betaald'). A cost from before the
  rows with `paidOn` and no payment rows reads as paid in full on that day
  (the dev H2 database has no migration runner; the PostgreSQL backfill
  writes those rows). `create()` with `paidOn` writes one full payment
  ('Betaald gezet'); `update()` with `paidOn` and no rows writes it (carrying
  the cost's bank link), with exactly one row not on the bank moves that
  row's date (and its amount when it was the full payment and the cash total
  changed), with other rows ignores the form's date; `paidOn` null with rows
  is refused only on a settled cost ('Verwijder eerst de betalingen'): a cost
  the rows do not cover carries no derived date, so the view's null date is
  no change and the rows decide (the KBC invoice stays editable and its
  regime confirmable while the transfers come in). `markPaid` pays the
  remainder ('Deze kost is al volledig betaald' at 0). `addPayment` / `updatePayment` /
  `deletePayment` (`POST/PUT/DELETE /api/costs/{id}/payments[/{paymentId}]`)
  return the `CostView`; an amount above zero in cents, a day not in the
  future, account ≤ 120, note ≤ 300; a payment on the bank keeps its amount
  and date ('Deze betaling staat op de bank; maak de bankbeweging eerst los');
  deleting a banked payment is allowed (the line stays, the link goes; a line
  that carries other payments too must be unlinked first).
  Deleting the last payment reopens the cost (`paidOn` null, `openEur` = the
  cash total; the legacy "paid without rows" reading is for rows that never
  existed, not for rows taken away), and a deleted payment takes
  `company_cost.bank_statement_line_id` with it when that was its line.
  `RecurringCostService.bookDue` writes one payment 'Domiciliëring' (actor
  'systeem') for an `autoPaid` definition.
- **CostView JSON** (every `/api/costs` response): the `CompanyCost` fields at
  the top level (`@JsonUnwrapped`) plus `payments` (each `{id, companyCostId,
  paidOn, amountEur, account, bankStatementLineId, note, recordedAt, actor}`),
  `paidEur`, `openEur`, `cashTotalEur`. `CompanyCost` is
  `@JsonIgnoreProperties(ignoreUnknown = true)`, so a PUT of the view is
  accepted; the service rebuilds the money from the stored cost.
- **Bank**: a payment links to its bank line (`cost_payment.bank_statement_line_id`);
  `BankStatementService.ManualRequest.costPaymentId` names it and `link()`
  sets it (refusing an unknown or already linked payment), also setting
  `company_cost.bank_statement_line_id` when that payment is the cost's only
  one (the link of a one-shot full payment; `companyCostId` is ignored when
  `costPaymentId` is present). A `companyCostId` alone resolves to the cost's
  single unlinked payment, to the cost itself when it has no rows (legacy),
  and refuses several open payments ('Kies de betaling die deze bankbeweging
  dekt'). `delete()` clears the link on the payments too. The frontend marker
  is `kostbetaling #id`.
- **Aan wie** learns `country`, `vatNumber` (upper-case, no spaces or dots,
  `^BE[01]\d{9}$` for Belgian numbers, `^[A-Z]{2}[A-Z0-9]{2,16}$` otherwise,
  'Dit is geen geldig btw-nummer') and `vatRegime`.
  `learn(name, category, vatPct, channel, country, regime)` gets the regime
  only from a confirmed cost; the one exception to never-update: a known
  party without a regime takes the regime (and, when it has none, the
  country) of a confirmed booking, fill-only, nothing else changes.
- **Recurring definitions** carry `vatRegime`, `vatRegimeConfirmed`,
  `supplierCountry`, `costKind`, `expenseType`, `vatDeductiblePct`,
  `taxDeductiblePct` (same rules, no investment); a booked cost inherits them
  with `vatRegimeConfirmed = definition.vatRegime() != null &&
  definition.vatRegimeConfirmed()`: a definition saved through the sheet books
  confirmed costs, a backfilled one (BE, unconfirmed) books costs the
  'Btw-regeling bevestigen' item still catches.
- **Containers**: `purchase_order.clearance` (`Clearance`: `BE_CUSTOMS`,
  `NL_FISCAL_REP_TO_BE`, `NL_FISCAL_REP_SOLD_IN_NL`; nullable = 'te
  bevestigen', form-owned like the tracking reference, PUT
  `/api/purchase-orders/{id}` carries it). `Clearance.suggestedFor(port)`
  gives Antwerp or Zeebrugge → BE_CUSTOMS, else NL_FISCAL_REP_SOLD_IN_NL (owner, 2026-10-13: 24/7 Customs clears in the Netherlands and the goods usually stay there, at the transport partner's, until sold); the suggestion is
  shown, never stored by itself. The goods go to 81 at
  `costing.totals.goodsEur` in the quarter of `receivedOn`; a Belgian
  clearance's import VAT enters through an IMPORT_VAT_PAID cost or is
  self-assessed (87/57/59 on `customsValueEur + dutyEur`) when the ET 14000
  setting is on; a Dutch clearance brought to Belgium is an intra-EU
  acquisition (86/55/59 on the same base).
- **Backfill** (`docs/migrations/2026-10-12/vat-regimes-and-cost-payments-postgresql.sql`,
  the last script of the runner, rerunnable): every nullable column above,
  the `cost_payment` table with its two indexes; `vat_regime = 'BE',
  vat_regime_confirmed = false` for costs and recurring costs with `vat_pct
  > 0` (a Belgian rate means a Belgian invoice; 0 %/null rows stay unknown
  and are listed under 'Nog te bepalen'); one payment row per paid cost
  without rows (`paid_on`, the cash total, the bank link, note 'Overgenomen
  uit Betaald op', actor 'migratie'). Parties, clearances and the setting
  stay null.
- **Out of scope, deliberately**: line-level VAT, foreign VAT refund
  claims, the December advance (abolished), degressive depreciation, manual
  61/62 regularisations, a bank-side 'Aan kost koppelen…' action. A credit
  note received is a cost below zero; the web client puts its base in grid
  84 or 85 and the VAT that had been deducted in 63.

## Received Odoo documents and bank differences (2026-10-13)

- `OdooPurchaseImportService` reads a bank-specific received invoice/credit list, makes an
  immutable refreshed preview, downloads PDF/XML, and delegates all financial writes to
  `OdooCostImportStore`. See `docs/integrations/odoo-test-connector.md` for REST contracts.
- Source identity `(namespace, company, move ID)` and local cost are unique in
  `odoo_cost_import`; failed registration leaves only a retryable empty identity reservation.
  Keep that provenance if a local cost is deleted: automation (Linc sync, TICA) never imports that source again.
  Only the user's own registration releases the binding of a deleted cost and books a new cost on it, in one
  transaction (FIX2, 2026-10-26). No Odoo write occurs during this import.
- Original gross/net/VAT and provider draft/posted state are retained. Supplier credits are
  negative costs/payments. Mixed-tax invoices do not acquire a fictional single tax rate;
  classification/deductibility remain unconfirmed. Original source fields cannot be locally edited.
- `BankAmountMatch` is the shared signed EUR 0.02 tolerance, checked once on the whole
  allocation; never per split. `allocatedAmountEur`/`allocationDifferenceEur` are derived from
  real payment links and preserve both original bank and payment amounts.
- Migration `2026-10-13/odoo-cost-import-postgresql.sql` runs after the bank-account registry.

- Direct local bank-to-cost allocation accepts optional `confirmNewPayment` (default false).
  It refuses bank amounts above signed remaining cost plus EUR 0.02, and asks for reuse
  when an equal existing payment has no official imported bank link. Explicitly confirming
  a genuinely new equal instalment bypasses only that ambiguity, never amount/direction
  checks. Existing imported instalments and same-bank retries remain supported.
- New local expenses from a bank movement use the admin-only atomic
  `POST /api/bank-statements/{id}/cost-registration` (`requestId`, new `cost`). It holds
  the bank lock while validating and creating the cost, payment and link. Never return to
  client-side create-cost-then-link: uncertain responses and concurrent staff can otherwise
  leave duplicate costs. `bank_cost_registration` retains the original request hash and
  cost identity even after local deletion; identical retries return the same IDs, changed
  or competing requests return coded 409. Normal validation is 422 on this endpoint.
  Unlinking the line (`DELETE …/links`) keeps the receipt: its cost stays paid, so another
  request answers 409 `BANK_COST_REGISTRATION_EXISTS` naming that cost ("koppel die opnieuw
  of verwijder die eerst") and a pending retry 409 `…_CHANGED`. Once that cost is deleted, a
  new request registers the line again on the same receipt (its own retries return its IDs;
  the old request's retry still never recreates the deleted cost). Deleting a manual line
  removes its receipt; the cost stays.
  The request ID is transport-only. Attachments are uploaded afterwards to the returned
  cost, preserving its identity on upload retry. See the integration document for details.

## Inkoopfacturen, betaalbewijs en betalingen in delen (2026-10-15)

Emre's round of 2026-10-14 (answers 2026-10-15): one commercial invoice per container that every
payment term points at, the bank transaction as the payment proof, a container paid in several
transfers, the inspection paid to the supplier in the goods' transfer, and per set / per stuk in
the nacalculatie.

- **Invoices** (`purchase_invoice`, `PurchaseInvoiceEntity` in its own file, `PurchaseInvoice`,
  `PurchaseInvoiceService`, `/api/purchase-orders/{id}/invoices` GET/POST/PUT/DELETE): payee
  stream, number, date, amount + currency + `amountEur` (given for a foreign invoice, else
  `LotCostCalculator.atContainerRate` for that payee; a result of zero is refused), optional
  `documentId` (the file is uploaded first through the documents endpoint, kind
  COMMERCIAL_INVOICE for the supplier, `INVOICE` "Factuur" otherwise), notes. Up to twenty per
  container. Writes lock the order and leave an activity record; no diary line. Invoices never
  become a company cost, never go to Odoo, never enter the VAT return or the accountant export.
  A second invoice of a payee is **extra on top** (adds up against the Afspraak); a correction is
  edited on the invoice itself; a supplier credit note stays a supplier credit. An order with
  invoices cannot be deleted (archive it). Deleting the file keeps the invoice data; deleting the
  invoice puts its payments back on automatic and keeps the file.
- **Which invoice a payment belongs to** (`InvoiceAssignment.resolve`, pure): the invoice the
  payment names (`purchase_payment.invoice_id`, explicit; null = automatic) when it is one of the
  order; else the payee's only invoice (two or more: none, the screen asks); else, for a SEPARATE
  payment that is `viaSupplier` (container flag on, and not on the bank yet or on a line that
  also carries a SUPPLIER payment of the order), the supplier's **primary** invoice. The primary
  is the payee's first registered invoice (lowest id): adding or redating a later invoice never
  moves it. Adding the second invoice of a payee **pins** the payments that resolved to the first
  one automatically (`Payments.setInvoice`), so an extra invoice never moves existing payments.
  A named invoice must be of the order and of the payee (a supplier invoice may carry an
  inspection only with the flag on); moving a payment to another payee silently clears a named
  invoice it may no longer carry. `PurchaseOrderView.invoices` carry `primary`,
  `coversInspection`, `paymentIds` and `paidEur`; `invoiceFiles` lists invoice files no invoice
  holds yet (COMMERCIAL_INVOICE, PROFORMA_INVOICE, INVOICE, OTHER labelled Factuur / Factuur
  inspectie / Factuur transport) for "Gegevens invullen"; each carries its `kind`. The list endpoint reads invoices, invoice documents and
  products once for all containers (Kosten & bank reads it).
- **Betaalbewijs**: the bank link is the proof (the ERP decides); `PAYMENT_PROOF` reads
  "Betaalbewijs". COMMERCIAL_INVOICE and INVOICE files are never proof. A credit offset is never
  a bank payment: `BankStatementService.link()` (manual movement) now refuses it like
  `linkExisting`, and `GET /api/purchase-payments` marks it `creditOffset`.
- **Payments in parts**: one `purchase_payment` row stays one transfer on its own bank day (what
  closings read). `group_id` = the id of the payment that was split, on every member (root
  included); null when never split. Invariant: a non-null `group_id` names an existing member
  that carries it. Deleting a member moves its files to the lowest remaining member (or to the
  container), a single remaining member loses its group, deleting the root re-roots the rest on
  the lowest remaining id (`Payments.setGroup`). Every in-place save of a payment carries the
  stored `groupId` and `invoiceId` (the 13-arg constructor is for new rows and read-only copies
  only; `LotCostCalculator.normalised` copies canonically). A PUT on a member of a group of two
  or more that changes payee, term, settles or invoice is refused ("Deze betaling is verdeeld
  over {n} transacties; pas de transacties samen aan") unless `applyToGroup: true`, which applies
  label, payee, settles, term and invoice to every member with that member's own day and money.
- **Split endpoints** (`PurchasePaymentSplitResource`, `/api/purchase-payment-splits/{paymentId}`;
  a prefix of their own so they never shadow the sourcing payment routes): `bank-lines` (C1, a
  payment over 1-10 free outgoing lines that make its amount under `BankAmountMatch`; one line =
  no split), `bank-part` (C2, a whole match, or a smaller line carved out with the rest left open
  in the group), `inspection` (D, the inspection split off a goods payment on the same line, line
  total unchanged, flag on, audit on the line). One transaction each; lock order is the bank
  service's (lines ascending, then the order, then the payment rows); links go through
  `linkExisting`, whose guards run per line unchanged. A part that goes onto a line takes the
  line's local day first (diary line replaced). Identical retries return the same group without
  writing; D needs `expectedAmountEur` for that. `linkExisting` (`/links`) itself is unchanged:
  a payment linked there keeps its date. Foreign parts are pro rata unless every amount is given;
  `normalised` values a foreign group together so a split never moves what is still owed, and
  `LotCostCalculator.calculate` does the same for the parts paid after the purchase (year-end lot cost).
- **Inspection via supplier** (`purchase_order.inspection_via_supplier`, null = no):
  server-owned like the archive. `PUT /api/purchase-orders/{id}/inspection-via-supplier`
  `{value}`; a SEPARATE payment write with `inspectionViaSupplier: true` (also a bank transfer
  part) sets it first. A form save keeps the stored value, a preview shows the stored value, a
  copy starts without. Turning it off is refused while a SEPARATE payment names a supplier
  invoice. The internal purchase PDF lists "Inspectie via leverancier · zelfde transactie".
- **Per set / per stuk** (`ReconciliationUnits`, applied in `PurchaseOrderService.reconciliation`
  with the products; the list endpoint and `LotCostService` pass the map they already hold):
  `Line` gains `salesUnit` (DISPLAY when sold as a display, else PIECE), `piecesPerUnit`,
  `unitKey`/`unitOne`/`unitOther`, `pieceQuantity`, `forecastExternalPieceEur`,
  `forecastPricingPieceEur`; `Totals` gains `setBasis` (PIECE, DISPLAY only when every line is a
  set of one size and piece name, else MIXED), `setPieces`, `setUnitOther`, piece quantities and
  the container average per piece. `unitCostQuantity`, `forecastExternalUnitEur` and the other
  existing quantities keep their **sales-unit** meaning: sales and partner settlements multiply
  them with sales quantities. The payments PDF prints "Aantal" and "per display" + "/stuk"; since
  round 2 it prints no average over different products (see below). Since 2026-10-15 every visible
  word is "display", never "set" (identifiers such as `setBasis` stay): the payments PDF puts
  "displays" under the count and "per display" under the figure, because "/display" does not fit
  its 8 % and 12.5 % columns on one line.
- **Proforma (PI)** (2026-10-19, "Is dit de PI niet?"): kind `PROFORMA_INVOICE` "Proforma (PI)" is an
  invoice file of the SUPPLIER (room for ten like the other invoice kinds). It lists under
  `invoiceFiles` until an invoice holds it ("Gegevens invullen" makes it the supplier's invoice with
  data until the commercial invoice corrects it). Migration `2026-10-19/purchase-document-proforma-kind-postgresql.sql`
  widens the kind check like the INVOICE one and turns `OTHER` files labelled PI / Proforma / Pro forma /
  Pro-forma / Proforma invoice / Pro forma invoice (trimmed, any case) into the kind; registered last.
  **Deploy window, revert or image rollback**: code from before this change has no
  `PROFORMA_INVOICE`, and Hibernate then fails on every such row, so that container's view and its
  documents answer 500. The backfill runs in the pre-deploy step, so this holds while the old image
  still serves during the deploy too. Before or right after starting an older image, run
  `UPDATE purchase_document SET kind = 'OTHER' WHERE kind = 'PROFORMA_INVOICE';`. The label stays, so
  a redeploy turns the labelled files back into the kind; a PI uploaded under another label stays
  `OTHER` and is set again by hand. An invoice that holds such a file keeps it.
- Migrations `2026-10-15/purchase-invoice-postgresql.sql` (table, two payment columns, the order
  flag, indexes; no backfill) and `purchase-document-invoice-kind-postgresql.sql` (the kind check
  learns INVOICE) run after `bank-cost-registration-postgresql.sql`; dev H2 widens
  `purchase_document.kind` in `AllocationDevSchemaFix`. **Rollout: backend first**, wait until
  Railway serves it (a purchase order answer carries `invoices`), then the ERP; the ERP hides
  every new action against a server without this round. Payments that were "bewezen" only by an
  invoice file read "geen betaalbewijs" until their bank transaction is linked.

### Round 2 (Emre's follow-ups of 2026-10-15)

- **A linked payment follows its transaction** (`bank-part`, and `bank-lines` with one line): the
  payment takes the line's day and, for a whole match (± € 0,02), the line's exact amount (a euro
  payment's `amount` = `amountEur` = the line; a USD/CNY payment keeps its foreign `amount`, its
  `amountEur` becomes the line). A line more than € 0,02 above the payment is refused ("Transactie is
  € x hoger dan deze betaling: kies 'Bedrag aanpassen naar € y' …") unless the request carries
  `higher`: `ADJUST` (the payment takes the line's amount) or `INSPECTION` ("Rest als inspectie via
  leverancier": only for a goods payment to the supplier, not the CIF freight term, on a container
  with `inspectionCostEur` > 0; `PurchaseOrderService.addInspectionRest` books a SEPARATE payment of
  the rest on the same line and day, in the goods' currency at their own booked rate, and turns the
  container flag on). A smaller line is still carved out (C2). `withPaymentIds` names other open
  payments of the same container for the same transfer (the inspection paid with the goods): they
  keep their amounts and take the line's day; the addressed payment absorbs every difference, never
  the inspection, so the line total equals the parts. `expectedAmountEur` (optional) refuses a
  payment that changed since the screen read it. Addressed to the root of a payment in parts that is
  on another line, `bank-part` links the group's one open transfer. One transaction:
  `PurchaseOrderService.followBankLine` rewrites the diary line in place and records "Betaling aan
  een banktransactie gekoppeld" with the date / amount / euro before and after; then `linkExisting`
  links. The answer's `notice` says what changed ("Bedrag en datum gevolgd van de transactie:
  € 10.300,00 op 05/01/2026 (was € 10.250,00 op 03/01/2026).", "Deel van deze betaling: … blijft
  open als tweede transactie.", "… Inspectie via leverancier € 300,00 toegevoegd op dezelfde
  transactie."; null on an identical retry). `/links` (several payments, Kosten & bank) is
  unchanged: two-cent rule, no following. The inspection split (D) is refused on a line that already
  carries an inspection payment of the container ("Deze transactie draagt al Inspectie € x (via
  leverancier); een tweede afsplitsing kan niet. Maak de koppeling los om de inspectie te wijzigen.").
- **Transactiekosten on `bank-part`** (2026-10-19, the bank's fee on a Chinese transfer): `higher: FEE`
  ("Rest als transactiekosten", EUR payments) keeps the payment's amount and books the rest as a new
  payment on the same container and line: payee OTHER (Bijkomende kosten: no Afspraak, in the
  nacalculatie, out of the stock value, never a company cost), label "Transactiekosten", EUR,
  `settles` false, no term, the line's day. `feeEur` (nullable, last `PartRequest` component; the 2- and
  5-arg constructors stay) names the fee in the line: it is booked the same way and the addressed
  payment follows line − others − fee by the usual rules (EUR exact or `higher`, smaller carved,
  USD/CNY takes that euro, "Transactie toevoegen" grows by it); with FEE too the rest joins the same
  fee payment. Refused: fee ≤ 0, fee ≥ the line, more than two decimals, FEE on a whole USD/CNY link
  ("geef de transactiekosten op in euro"). Notice "… Transactiekosten € x bij {PO-nummer} op dezelfde
  transactie."; an identical retry returns before any write (the payment is on the line already).
  Unlink keeps the fee payment and only frees it, like the inspection rest; a later fee on `bank-part`
  takes the container's open "Transactiekosten" payment (EUR, no group; one of the same amount first,
  another amount it follows) instead of booking a second, so Bijkomende kosten never carry one bank fee
  twice. `/purchase-payment` (a term
  + an OTHER "Transactiekosten" part) and `/purchase-share` (an open payment + a new OTHER part of the
  same order) already took this; tests pin both.
- **USD/CNY payments on `bank-part` decide in their own currency** (review of round 2): the line holds
  euro only and the payment's euro is a forecast at the order's rate, so a euro gap is the exchange
  rate. Without `amount` (or with the payment's whole amount, or `higher: ADJUST`) the line is the
  whole payment: `amountEur` := the line, `amount` kept, no "hoger" question either way. A smaller
  `amount` in the payment's currency carves that part (at the payment's booked rate, then the part
  takes the line's euro; the rest stays open at the booked rate; notice "Deel van deze betaling:
  US$ 6.000,00 (€ 5.090,00) van US$ 12.000,00; de rest (US$ 6.000,00) blijft open als tweede
  transactie."). A larger `amount` and `higher: INSPECTION` are refused (the inspection is split off
  after the link). The ERP's link plan and Kosten & bank decide the same way.
- **"Rest als inspectie" never books a second inspection**: refused (and left out of the 409 text)
  when `withPaymentIds` names an inspection payment ("Op deze transactie staat al Inspectie € x (via
  leverancier); een tweede inspectie kan niet. Kies 'Bedrag aanpassen naar € y'.") or when the
  container's inspection paid through the supplier (`InvoiceAssignment.viaSupplier`) already reaches
  `inspectionCostEur` ("Inspectie via leverancier staat al geboekt: € x van € y inspectiekost; …").
- **"Transactie toevoegen"**: `bank-part` addressed to a payment whose transfers are all on the bank
  answers 409 "Alle transacties van deze betaling zijn gekoppeld: kies 'Bedrag aanpassen naar
  € 12.500,00' om deze transactie (€ 500,00) toe te voegen."; with `higher: ADJUST`
  `PurchaseOrderService.addTransfer` adds a transfer of the line's euro (USD/CNY: `amount` as named or
  at the group's own rate) on the line's day to the payment's group (one row becomes a group), with
  its payee, term, settlement, description and invoice, and links it in the same transaction
  (activity "Transactie toegevoegd aan de betaling", notice "Transactie van € 500,00 op 24/09/2026
  toegevoegd; de betaling is nu € 12.500,00 (was € 12.000,00)."). The linked transfers never change,
  so the bank lock on a linked payment's amount stays.
- **One invoice for every part-payment**: `POST /api/purchase-orders/{id}/invoices/{invoiceId}/assign-all`
  names the invoice on every payment of its payee (each transfer of a payment in parts and payments
  already on the bank included; column-only, no diary line, one activity record) and answers every
  invoice of the container. A supplier invoice also takes the inspection paid through the supplier
  while no inspection invoice exists; `coversInspection` is true on the supplier invoice that
  inspection resolves to (the primary while none is named). **Invoice file uploads go to the invoice**, never to a payment: a
  multipart `POST /api/purchase-orders/{id}/invoices` (the JSON fields as form fields plus `file` and
  `assignAll`) checks the data before keeping the file, stores it at container level
  (COMMERCIAL_INVOICE for the supplier, INVOICE otherwise) and creates the invoice holding it;
  multipart `POST …/invoices/{invoiceId}/document` (`file`, `assignAll`) gives a file to an invoice
  that has none ("Bij factuur {number} hoort al een bestand (…); verwijder dat eerst" otherwise).
  The list endpoint now also names an invoice's file of another kind.
- **No average over different products**: `Totals.productCount` and `Totals.containerAverage` (true
  only for a container of one product; since the round-2 screen check also false for variants of one
  family, because Emre said an average over several products "klopt niet"). Without it the server
  notes say the cost per stuk or per display is per product (the round-1 note on a container average per
  piece is gone) and the payments PDF reads "verdeeld over n producten (…)", its total row "Totaal"
  with "per product" where an average stood (the PDF also checks the lines, so a report that skipped
  `ReconciliationUnits.apply` never prints one; "/stuk (gem.)" is gone). The piece figures stay in
  the data. The internal calculation PDF (`purchase.html`) uses the same rule
  (`ReconciliationUnits.containerAverage` over the costing lines): one product keeps "Gemiddeld per
  stuk" (a display: "Per display" and "Per stuk · 12 rozen per display", the table's display lines and
  total add "per display" and the cost per stuk); several products show "Per stuk · n producten" with
  the range of their own landed figures ("4,138 – 5,753 EUR", one figure when equal; all displays:
  "Per display" and "Per stuk" ranges; displays next to pieces: per stuk) via
  `ReconciliationUnits.range`, the total row "per
  product". Different duty rates read "5 % – 12 % per product" instead of "x % gemiddeld".
- **Enrosed kost per product in the payments PDF**: columns "Extern / stuk", "Enrosed kost" (the
  line's `internalMarkupEur`, the same split as the screen) and "Incl. Enrosed kost / stuk" (per
  display and per stuk for displays); the total row keeps the total, the box below reads "Enrosed kost" and
  "Totaal incl. Enrosed kost".

## Kasprognose en bank (2026-10-16)

Emre's round of 2026-10-15: Kosten & bank opens on the bank, Analyses gets a Kasprognose (cash forecast) with
choices per container, and a bank transaction can be booked without an invoice. The forecast itself is computed in
the ERP (`cash-forecast.ts`); the backend stores the choices and the facts it needs.

- **Choices per container** (`purchase_order_forecast`, `be.enrosed.finance.forecast`, `/api/purchase-order-forecasts`
  GET, PUT `/{orderId}`, DELETE `/{orderId}`): price mode (MARKUP_PCT, EUR_PER_UNIT, LIST, HISTORIC), markup %, markup
  per unit, cost basis (EXTERNAL, PRICING), sell weeks, payment days, seasonal, included ("Meetellen"), the expected
  ship date of an ordered container and the planned order day of a concept. They live in their own table, not on
  `purchase_order`: the order PUT replaces the whole record and an older ERP build would null a column it does not
  know. Every PUT is the whole set; all null removes the row (the answer then has every field null and no
  `updatedAt`). Refusals in order: unknown or trashed order (404, looked up through `PurchaseOrderService.get`), price
  mode, markup 0–1000 with two decimals, per unit 0–100000 with four, cost basis, weeks 1–104, days 0–365, then the
  order-state rules (partner container: no price or pace; ship date not on a departed order nor before the order date;
  planned order day only on a concept and not before today). Those last rules check only a value that differs from the
  stored row, so a control may repeat a stored value after the order moved on. PUT and DELETE first lock the
  `purchase_order` row (the payment paths' lock): before the first choice there is no forecast row to lock, and two
  PUTs sent together would both insert it. Deleting an order is a soft delete: the
  row stays, GET skips it (`deleted_at is null` written out), PUT answers 404, a restore brings the choices back. No
  diary line, no activity record. The resource has its own prefix: a second class under `/api/purchase-orders` would
  shadow the sourcing routes.
- **Buffer** (`company_profile.cash_buffer_eur`, `/api/cash-forecast/settings` GET/PUT): `{cashBufferEur,
  cashBufferStored}`, EUR 10.000,00 and false while nothing is stored, 0–10.000.000 in cents, null clears. The profile
  PUT never touches the column; a missing profile row is first created by the profile's own save (so it keeps the
  seeded identity). The ERP reads a 404 here as "server without this round" and hides every phase-2 control.
- **Accounts that count** (`bank_account.cash_excluded`, null counts): `BankAccountService.Account.countsInCash`; PUT
  `/api/bank-accounts/{key}/cash {counts}` creates the row like archiving, refuses an alias, audits "Telt (niet) mee
  in de kasprognose". Only the forecast start reads it; the account stays on Bank.
- **Cost due date** (`company_cost.due_date`, `CompanyCost.dueDate`, 25th component, left out of the JSON while null
  so the bank registration hash of an old retry stays the same): POST stores it, the cost PUT keeps the stored value
  (server-owned), PUT `/api/costs/{id}/due-date {dueDate}` sets or clears it; before the cost date is refused (POST and
  that endpoint). There is no 24-argument constructor: every copy names the due date and must carry the stored one
  (update, validated, paymentState for every payment write and markPaid, the imported update, the entity); new costs
  of the recurring job, the Odoo import and the bank registration start without one.
- **Supplier and payment reference on a cost** (2026-12-17, kosten-ai round; migration
  `2026-12-17/cost-supplier-postgresql.sql`): `company_cost.supplier_id` (bigint, FK to `supplier` ON DELETE SET NULL,
  partial index) and `company_cost.payment_reference` (varchar 140), `CompanyCost.supplierId` / `paymentReference`, the
  26th and 27th components, both `@JsonInclude(NON_NULL)` so a cost without them serialises as before (bank registration
  hash: a retry of a request made before this round still answers the same; checked with the old and the new jar). A
  supplier link is for an invoice WITHOUT a container (local goods, packaging, a forwarder's own bill); a container
  invoice stays a `purchase_invoice` and never becomes a cost. POST: `supplierId` 0 or absent = none, `paymentReference`
  stripped, "" = none, over 140 refused ("De betaalreferentie is maximaal 140 tekens"). PUT: absent (old web bundles,
  both phone apps) keeps the stored value, `supplierId: 0` and `paymentReference: ""` take it off. A new supplierId that
  does not exist (or ≤ 0) is refused, "Deze leverancier bestaat niet meer" (create, PUT when it changes, and through
  `costs.create` the bank registration); keeping the stored id is never re-checked. On an Odoo-imported cost both stay
  editable (not source facts). Every copy names both: there are TWELVE `new CompanyCost(` sites (the map said 11; the
  fully qualified one in `BankStatementService` "Verschil boeken" was missed): update, setDueDate, paymentState, validated,
  the imported update (twice), createImported, the entity, `BankCostRegistrationService.unpaid` (carries the request's
  values as sent), `RecurringCostService.costFor`, `TicaSettlementService`, `BankStatementService` difference (null, null).
  `GET /api/costs?supplierId=` lists one supplier's costs (with `from`/`to`); `GET /api/suppliers/{id}/usage` answers
  `{products, costs}`. Deleting a supplier: `SupplierService.delete` first calls `CompanyCostService.unlinkSupplier`
  (the dev H2 database has no foreign key), the costs stay. Category `GOEDEREN` is ordinary free text (ERP AI label added).
- **Rate check on a total entered incl.** (`inclusiveChecked`): VAT may differ from excl. x rate by € 0,02 plus excl. x
  0.00005, the rounding of a rate stored with two decimals. An invoice that mixes 6 % and 21 % is stored with its
  effective rate (also when that happens to round to a whole one). `vatPct` is rounded to two decimals before the check.
- **"Boeken als"** (`BankLineClassificationService`, POST/DELETE `/api/bank-statements/{id}/classification`, six
  nullable plain-text columns on `bank_statement_line`): INTERNAL_TRANSFER (optionally with the other leg: another own
  account by canonical key, the exact opposite amount, within five days, free; the two legs point at each other and
  are booked and undone together), VAT (`vatPeriod` 'YYYY-Qn'), LOAN, CAPITAL, PRIVATE, OTHER (note required). Locks in
  ascending line id; an identical retry answers the lines. `describe` reports a classified line as allocated with its
  Dutch label, the line amount and no difference, so it leaves Te koppelen, an Odoo re-import that changes it is a
  CONFLICT and the split operations refuse it. Every link path calls `BankStatementService.requireUnclassified` first,
  before any retry shortcut ("Deze banktransactie is geboekt als {label}; maak dat eerst ongedaan"): allocate, /links,
  /cost-payment, /purchase-payment, /cost-registration (422 there), the Odoo invoice link (and its preview) and
  deleting a manual line. Unlink and unallocate never touch a classification.
- **`GET /api/bank-statements?from=YYYY-MM-DD`**: lines booked from that day (00:00 Brussels) plus every line still to
  link, whatever its age; filtered in Java after `describe` (the allocation is transient). Without `from` unchanged.
- **Follow the bank** on `/links` (`followBank`): exactly one cost payment (named, or a cost's only one), no purchase
  payments; before the two-cent check the payment takes the line's day, amount and account through
  `CompanyCostService.updatePayment` (refused above the cash total + EUR 0,02), then today's link. On `/allocation`
  (`followBank` with `existingPaymentId`) the receipt takes the line's amount, moment, zone and account through
  `IncomingPaymentService.update` before the match. Purchase payments follow through round 2's bank-part.
- **Keep the payment, book the difference** (`/links` with `keepDifferenceAs` BANKKOSTEN or KOERSVERSCHIL, purchase
  payments only, the bank paid more than EUR 0,02 above them): a confirmed company cost is created **unpaid** (with a
  paidOn `create` would add its own payment), EXEMPT "Bankkosten · {counterparty}" (VERZEKERING) or OUT_OF_SCOPE
  "Koersverschil · {orders}" (ANDERE), then one payment on the line's day and account noted "Verschil bij
  bankkoppeling", then the purchase payments and that payment are linked together. A retry that finds exactly those
  purchase payments plus one such payment of the difference answers the line before creating anything.
- **"Aangepast aan de bank (was ...)"** (`purchase_payment_bank_adjustment`, entity in sourcing persistence, port
  `SourcingRepositories.PaymentBankAdjustments`, optional `Instance` like the payments): every whole follow in
  `PurchasePaymentSplitService` (bank-part whole, ADJUST and INSPECTION, bank-lines with one line, and the payments
  named with it that take the line's day) calls `PurchaseOrderService.recordBankAdjustment(before, lineId)` after its
  own update; a row is written only when the euro amount or the day changed and only when none exists (the first
  adjustment wins). A carved part is a new transfer and writes nothing. The row goes only by the payment sheet's hand
  PUT (`updatePaymentByHand`, which `SourcingResource` now calls; a changed amount or date) and by deleting the
  payment, never inside `updatePayment` itself (a follow path may reuse it). `GET /api/purchase-payments` carries
  `bankAdjustedFromEur` and `bankAdjustedFromOn` (one read for the list).
- **One transfer for several containers** (owner addition): each part of `POST /api/bank-statements/{id}/purchase-payment`
  may name its own `purchaseOrderId` (the request's is the default and may be left out). The line, then every order in
  ascending id, are locked; the parts' total must make the line (two-cent rule); each part is a payment on its order;
  all are linked to the one line, which is the proof for every part. Identical retries answer the same ids.
- **Verdelen over containers** (Emre, 2026-10-16: one transfer paid the instalments of three containers, some already
  noted): `BankPurchaseShareService` + `POST /api/bank-statements/{id}/purchase-share` `{parts:[{paymentId, amountEur,
  expectedAmountEur?} | {purchaseOrderId, amountEur, payee, instalmentDue, label, settles, invoiceId?}]}`, 1-10 parts,
  one `@Transactional`. An open payment part is linked and follows the line's day (`followBankLine` +
  `recordBankAdjustment`: same euro LINKED, more GREW, less CARVED through `splitPayment` with the rest left open in its
  group); USD/CNY is whole (its euro becomes the part, its own amount stays); a container part gets a new EUR payment
  (CREATED, ids ascend in request order). Locks: line, orders ascending, payments ascending; parts make the line within
  EUR 0,02; every check (credit offset, already on the bank, changed `expectedAmountEur`) runs before any write; one
  `bank.linkExisting` with every row, so its guards run unchanged. An identical retry answers the same rows without
  writing; any other request on a line with purchase payments is refused ("Deze banktransactie is al aan een andere
  betaling gekoppeld"). Each order gets one activity line
  (`PurchaseOrderService.recordBankShare`), the line one bank audit ("Verdeeld over 3 containers: …"). No schema change.
  The ERP sends it only when a part is an existing payment; `/purchase-payment` stays as it was.
- **Migrations** `2026-10-16/cash-forecast-postgresql.sql` (the forecast table, the buffer, the due date, the account
  flag) and `bank-classification-postgresql.sql` (the classification columns with an index on the other leg, the
  adjustment table) run after `purchase-document-invoice-kind-postgresql.sql`, in that order. Additive: no update,
  insert, check or foreign key. **Rollout: backend first**; the ERP hides every phase-2 control until
  `/api/cash-forecast/settings` answers.

## Transactie losmaken zonder halve koppeling (2026-11-04)

Emre: "als ik 1 vd 2 transactie verwijder popup doen of ik zeker ben en alles dekoppelen". DELETE
`/api/bank-statements/{id}/links` only cuts the line: a transfer of a payment in parts then stayed on its payment and counted
as paid without a bank line (reproduced: the term read paid and finalized), the Transactiekosten booked on the line stayed as
Bijkomende kosten, and the Bankkosten/Koersverschil cost of `keepDifferenceAs` stayed paid (a new link books it twice).

- `BankLineUnlinkService` (`GET /api/bank-statements/{id}/unlink-plan?keepParts=`, `POST …/unlink {keepParts, expected}`): one
  plan, then the same rules done in one transaction. Per purchase payment on the line: Transactiekosten (OTHER, label
  `FEE_LABEL`, EUR, no group) DELETED; a transfer of a payment in parts MERGED into the payment's open transfer when it has one
  (`PurchaseOrderService.mergeTransfer`: the lower id stays with both amounts on the open one's day, the other row goes, its
  files to the lowest remaining transfer, both bank adjustments forgotten), else REMOVED from its payment
  (`deletePayment` after the unlink), or with `keepParts` STAYS open on it; every other payment STAYS without the line. Per
  cost payment: the difference cost (its only payment noted `DIFFERENCE_NOTE`, description Bankkosten[ · …] or Koersverschil
  · …) DELETED through `CompanyCostService.delete`, others STAY (the cost stays paid). A sales receipt and a classified line
  are refused as before. `expected` is a fingerprint of what the line carries (and the groups of its transfers): a changed
  line answers "Wat aan deze transactie hangt, is intussen gewijzigd; bekijk het opnieuw". The line gets one audit line.
- DELETE `…/links` is unchanged (the ERP's 'Splitsing aanpassen' still uses it: it links the same payments again).
- No schema change.

## ENROSED freight markup by carrier (2026-12-19)

The staff-only `PUT /api/carriers/{id}/markup` updates the schedule under a row lock and checks
`previous` against the stored markup. Ordinary tariff edits leave the schedule alone. Each percentage
applies only to its slice of the shipment's total carrier cost including diesel, percentage and fixed
lane charges. Round the sum once to cents, then add any manual order extra and handling separately.
The customer sees the combined freight. Only the staff detail receives `priced.carrierQuote`.

The additive migration `docs/migrations/2026-12-19/carrier-markup-postgresql.sql` leaves old rows
untouched. A null `freight_markup` means zero automatic markup. Sales documents keep a private copy
of the schedule when made or when switching to a carrier. Preview and save take this from the server.
An invoice from a quote keeps its source schedule. A duplicate starts with today's. This freezes
only the markup rules. The underlying carrier tariff follows the existing live lookup.

## Automatische pallettelling: strikt of gemengd (2026-11-04)

Emre: "Ja, gemengd tellen". Without hand-built pallets the freight (COUNTRY_PALLET, CARRIER), the PDF, the portal and
the website quote count pallets automatically; that count follows a rule stored per document, so a document that left
concept keeps the count and freight it was sent with.

- `PalletCountRule`: STRICT = every product on pallets of its own (every document's count until now); MIXED = products
  share pallets in whole layers of their own (`PalletCalculator.mixedPallets`; `planPallets` in the frontend's
  `pallet-calculator-model.ts` must take the same steps): (1) the placeable lines (cartons, cartonsPerPallet and a
  carton height above 0) tallest carton first, ties in line order; (2) per line a running rest: a layer of
  min(perLayer, rest) goes on the first pallet where one more carton height stays under max − base and the 700 kg
  still take a carton, n = min(layer, what the weight takes), else on a new pallet; that layer is n cartons as high as
  a full one, and the cartons a weight split leaves join the next layer instead of making a short one, so one product
  alone gets exactly its cartonsPerPallet per pallet; (3) a plan longer than the separate count gives way to the
  separate layout (`separatePallets`), so `palletsAutomatic` never exceeds `palletsStrict`. Cases (worked out at the
  260 cm standard; at the 220 cm of 7-10 November 2026 the 60×40 mix below takes 2 pallets, the others are unchanged): 238 × 40×40×50 cm
  at 30.7 kg on Euro 260 cm 11 (= strict), 33 × 58.5×20×50 at 100 kg on a half pallet 5, 23 × 20×40×200 at 100 kg on
  a block pallet at 300 cm 4, 60×40×50 8 kg ×16 + 60×40×40 6 kg ×4 one pallet, the four products 1 at 204.4 cm and
  159 kg (strict 4), four 100 cm singles 2. Checked against those steps written apart on 60,604 orders (no difference,
  none above strict). `palletsOptimised` keeps its old fraction estimate.
- `sales_order.palletcountrule` varchar(16), no CHECK; the entity column is not updatable and the `SalesOrder` record
  does not carry it, so no save, rebuild or with-copy can change it; null or an unknown value reads STRICT.
- Older rows get their rule in two steps. The migration `docs/migrations/2026-11-04/sales-order-pallet-count-rule-postgresql.sql`
  writes, only in the run that creates the column, STRICT on every row except an untouched concept quote (docType
  null/OFFERTE, status CONCEPT, `deleted_at` null, `sentat` null, no `sales_web_order` row, no `sales_advance_billing`
  row with `quote_id` = it, no `sales_order` with `sourcequoteid` = it, no `sales_split_group` with it as
  `root_order_id` or `later_order_id`, no `partner_advance_quote_snapshot` row); those stay null. Then
  `PalletCountRuleBackfill` (a scheduled job, `pallet-count-rule`, first run 10 minutes after the start and then every
  10 minutes: `enrosed.pallet-rule.decide-after` / `decide-every`; the same test word for word in
  `UNTOUCHED_CONCEPT_QUOTE`, plain SQL for PostgreSQL and the dev H2) gives every null row MIXED when it is such a
  quote and STRICT otherwise. Not at start-up: Railway keeps the old deployment serving until the new one passes its
  health check (healthcheckTimeout 300 s), and a deployment that fails that check never runs the job, so a quote the
  old release sends, advances or invoices in that window is decided by what it is once only the new release serves:
  a quote sent with the strict count keeps it (proved with a base-vs-head run on PostgreSQL, overlap and failed deploy
  included). Until decided a null row reads STRICT, as the old release bills it, so concept quotes from before the
  release start counting mixed about 10 minutes after the deploy. New documents always carry their rule, so only
  pre-release rows are ever null, and every run after the first changes nothing. A forgotten listing is harmless too:
  Hibernate adds the column and the job decides every row the same way. On PostgreSQL a run waits at most 15 s for a
  row lock (`lock_timeout`); a failure is logged, rolls the run back and the next run retries.
- Creation: `Orders.save` refuses a new document; `Orders.create(order, rule)` writes the rule with the row. MIXED (since 2026-11-25 PACKED, `PalletCountRule.forNew()`):
  `create` (quote, invoice, website request and order), `createFromPurchaseOrder`, `createAuctionSettlement`,
  `createPartnerSalesInvoice`, `duplicate`, a schedule term without source quote. The source's rule: `createInvoiceFrom` (slotfactuur included),
  `SalesAdvanceBillingService.createAdvanceInvoice`, `createCreditNote`, the later part of `SalesSplits.split`, a
  schedule term made from a quote.
- Pricing: `SalesOrderService.palletRule(order)` reads the rule by id, never from the record: a draft or copy of a
  stored document counts like it (`preview` puts the path id on the draft). A draft without id counts like the invoice
  it credits or the quote it comes from, else `forNew()` (PACKED since 2026-11-25); `priceAll` reads every rule once.
  `PublicQuoteService` estimates a request and a new website order with `forNew()`; a change of a stored website order (`WebOrderService.previewByCustomer` with an
  `orderId`, `validateChange`, and `changeByCustomer` through `orderFacts` and `replaceOrder`) passes that order as
  `changing` and is priced by its rule (`salesOrders.palletRule`) and its kept prices, so the estimate, the stored change
  and its ordered terms agree (a website order from before the release stays strict). `PricedOrder.Totals`:
  `palletRule`, `palletsAutomatic`, `autoPallets` (`items` {productId, cartons, layers}, `heightCm` with the 14.4 cm
  base, `weightKg`, one decimal). Freight bills `palletsManual > 0 ? palletsManual : palletsAutomatic`; the PDF and
  portal line column counts the automatic pallets carrying the product.
- `SalesLineAvailability.reconcilePallets` (save, Overnemen) and `prunePallets` renumber pallets still called
  "Pallet n" after they drop one; own names stay, and a layout nothing was dropped from is never rewritten. Factuur
  maken (`createInvoiceFrom`) does not reconcile: it copies the quote's layout and a layout the lines outgrew (an
  omdoos content changed after acceptance) is refused by name as before ("Er staan meer dozen van X op pallets dan op
  de offerte", "X staat nog op een pallet; …"), so an invoice never bills fewer hand pallets than its quote unannounced.
- The open per-pallet freight names its cause: "Pallets niet te berekenen voor X: vul de omdoosmaten in" while a size
  is missing, else "X past niet binnen het gekozen palletprofiel, de hoogte of het gewicht: kies een ander palletprofiel
  of een hogere maximale pallethoogte". It is raised only on a concept that was never sent (status CONCEPT, `sentAt`
  null); a document that left concept keeps the validation it had, its freight shown and its transport saves accepted.

## PACKED: pallet per pallet zo vol mogelijk (2026-11-25)

Emre on VF-2026-0017: "bij een order van 3 pallets eerst de eerste proberen helemaal te vullen en je mag kantelen",
then "Ja, ook telling en vracht". A third `PalletCountRule`, PACKED, for every document made from nothing
(`PalletCountRule.forNew()`: the former MIXED paths of the section above; a document made from another still takes its
source's rule, so an invoice of a MIXED quote stays MIXED).
- `PalletPacker` (pure, no CDI) = the ERP's `pallet-pack.ts` step for step, in whole hundredths of a cm and a kg
  (`units`: BigDecimal × 100 half up = `Math.round(x * 100)`). Per pallet: free floor rectangles carried in full by the
  deck or flat tops; the lowest gets a block of one kind on one side (rows × rows × layers); up to 8 candidate blocks
  plus each one's lower twin (only as high as the floor's best pattern of rows needs) are each finished the quick way
  (largest block each time); a try that takes everything still to load wins (else 89 cartons went on 2 pallets where 88
  and 90 go on 1), then the fullest end, a carton on a side counting 5 % less (`TIP_COST`), a tie goes to the lowest end;
  the load is centred. A pallet that could take all that is left (volume and weight) but leaves cartons over is tried
  again from every first block of the empty pallet with the full search after it, the first that takes everything
  standing (17 cartons of 81 × 54,5 × 26,5 cm went on 2 pallets where 16 and 18 go on 1); never more pallets, and
  single-product dips fell from 6 to 1 in 1,200 random cartons. Proved identical to the TS on 9,000 random kind lists
  (2.97 million boxes, every box, in order: up to 12 kinds of 400, weight-limited, a kar deck, pallet limits).
- FROZEN since the push of 2026-11-25. Pricing is live on every read and only the rule's name is stored, so any change
  to the counting path re-counts every sent, accepted, invoiced and paid PACKED document (pallets, per-pallet freight,
  PDFs, portal, open amounts, credit caps). The counting path is `PalletPacker` and `pallet-pack.ts`, and also
  `PalletCalculator.packedPallets` (kinds per size, heaviest weight, line order, the MIXED cap and fallback),
  `mixedPallets` and `fit` (which loads are placeable, the MIXED count that caps PACKED), and `units` / `deck`. A change in behaviour gets a new rule value (PACKED_2:
  `forNew()` moves to it, PACKED keeps this code for the documents that have it), with its own copies of both packers;
  3D tuning never touches the counting steps. The count is not monotone either (a few cartons more can take a pallet
  less), so nothing promises "+N past" under PACKED. `PalletCalculator.fullLoad` (2026-11-27, the catalogue's full
  carrier) is NOT on that path: no document counts with it; it only asks the packer for one full pallet.
  `LoadPlacer` (2026-12-07, the website's load plan, "Klantlading" below) replays PACKED outside the path: it packs
  again and keeps the result only where it equals the counted carriers; when the path gets a new rule (PACKED_2),
  LoadPlacer follows or answers UNIT.
- The floor is an INPUT of that path, like the profile and the height, and since 2026-11-26 it may carry a spill
  ("Spill per document" below). `fit` (`PalletCalculator.standing`) and `PalletPacker.deck` read the spec's LOAD floor
  (`PalletSpec.loadLengthCm()` / `loadWidthCm()`: the nominal floor plus the document's own spill at both ends of an
  axis, added in cm before `units`); those two reads are the only lines of the path that changed, no counting step
  did, and there is no PACKED_2. A document that stores no spill (every one made before this release) gets the nominal
  floor itself, so its count is what it was: the base commit and this one give the same text on 1,111 fits and 99,000
  order counts (every real omdoos, 33,000 seeded random orders × STRICT, MIXED, PACKED, on Euro, Blok, Half at
  220/260/300 cm and the kar at 230/260), also with a spill of 0 or 0.00. The packer's boxes are relative to the corner
  of the deck it was given: with a spill the real floor's corner lies at (spill, spill) in it, on a Deense kar at
  (0, spill). PACKED stays capped by MIXED on the same floor, but it is not monotone in the floor either: on 3,000
  random europallet orders at 260 cm a spill of 2 cm counts fewer pallets on 824, the same on 2,152 and MORE on 24
  (23 × one more, 1 × two). Pricing therefore never lets a spill cost a pallet: it chooses between the floor with
  and the floor without the spill OUTSIDE this path (`SalesPricingCalculator.floorFor`, "A spill never costs a pallet"
  under "Spill per document"); no step of the path changed for it.
- `PalletCalculator.packedPallets`: placeable loads merged per product (line order), one kind per carton size (the
  heaviest colour's weight), every side; packed with at most the MIXED count; more pallets, or cartons left, and the
  mixed layout stands, so PACKED never counts more than MIXED. Items in the order their first carton was laid, `layers`
  = the heights an item's cartons start at, `heightCm` = base + top, `weightKg` = the cartons' own weights. `Load`
  gained the carton's `box` sizes. A carton without sizes is not placeable and drops out of every count, as under MIXED;
  the rest is packed.
- The frontend lays the same pallets in 3D (`orderLoad3d` re-packs and matches `autoPallets`), the planner explains
  PACKED (no "+N past" hints under PACKED), a hand pallet copied from PACKED stands as high as its `autoPallets` twin
  (else as the server would load the list, else as part of the pallet it was copied from: pallet-hand-load.ts), and
  Palletberekening keeps its own "Omdozen mogen kantelen" switch (its plan uses the cards' fits).
- Hand pallets remember the copy (2026-11-26): `OrderPallet.source`, column `sales_pallet.copy_source` varchar(4000)
  (Hibernate's update adds it; `docs/migrations/2026-11-25/sales-pallet-copy-source-postgresql.sql` adds the same,
  rerunnable). Zelf indelen on a PACKED document writes on every copied pallet
  `PACKED|<profile>|<loaded height>|<run: productId:cartons,… in line order>|<place in the run>|<its own cartons>`, e.g.
  `PACKED|EURO_120X80|260|12:24,15:8|0|12:20,15:8`; the ERP loads that run again and judges a pallet that holds no more
  than its copy as that part of it, so a pallet that fits never reads "te hoog" after later edits (frontend AI-CONTEXT,
  "The copy remembered"). The server only keeps it: nothing here counts, prices or validates with it, and the counting
  path is untouched. The record's compact constructor drops (null) a source past 4,000 characters or with characters
  outside `[A-Za-z0-9_|:,.-]`; there is no constructor without it, so every path that builds a pallet passes
  `pallet.source()` on (merging another round: keep it on every `new OrderPallet(`). It travels wherever a pallet
  is carried: the mapper both ways, REST in and out (`OrderView.order`), `reconcilePallets`, `prunePallets` and
  `renumbered` (a trimmed pallet keeps it), Factuur maken (`createInvoiceFrom`) and Kopie maken (`duplicate`; the ERP uses
  it only while profile and height still match and, since 2026-11-26, the spill the document counts with is at least
  the copy's: "Hand pallets" under "Spill per document"). A layout change logs "Handmatige palletindeling" as before (the
  source is part of the pallet's value). Either release order is safe: an older backend ignores the field, an older
  ERP keeps it on the pallets it loads and writes none.
- The split preview prices the later part with the source's rule (`priceSplit(order, terms, rule)`), as `split` stores it.
- Cost: PACKED runs the packer on every pricing, 8-80 ms for a container-size document against about 1 ms for MIXED.
  `PartnerFinancingService.get` prices each partner document several times; when container documents pile up there,
  price once and reuse the PricedOrder (or memoize `packedPallets` by its inputs).
- `PalletPackedRollout` (scheduled once, `pallet-count-packed`, 10 minutes after the start, marker row
  `2026-11-25-pallet-count-packed` in `country_policy_version`; lock, re-select, update, one VRACHT_INGEVULD history
  step per document "Pallets zo vol mogelijk geteld …"): MIXED untouched concept quotes only
  (`UNTOUCHED_CONCEPT_QUOTE`: never sent, nothing made from it). Reopened or resent quotes, concept invoices, credit
  notes and split parts (each counts like its source) and everything sent, accepted, invoiced or paid keep MIXED. Its
  count and freight can only go down (ENR-2026-0031 4 → 3 and ENR-2026-0034 3 → 2 on the production read of 2026-11-25).
- Release order: the frontend first, the backend 20-30 minutes later. The live frontend before 2026-11-25 judges hand
  pallets in whole layers and reads almost every Zelf indelen copy of a PACKED pallet as "te hoog" (91 %), and its 3D
  draws 12 % of PACKED documents above the maximum. An open tab takes a new frontend only after it has been live for
  10 minutes (fresh-build.ts BUILD_MIN_AGE_MS) and then on the next screen change or when left alone, so the old tabs
  need that time before PACKED documents exist. The new frontend against the old backend's MIXED and STRICT documents
  is harmless (identical layouts on 8,106 orders). The old release reads PACKED as STRICT (`stored`), so a document
  made in the deploy overlap may show the strict count until the new one serves.
- Never roll the backend back below the commit "Pallets: PACKED, the pallets loaded one after the other, each as full as
  it goes" of 2026-11-25 (3a9cc5c on main; it would count every PACKED document STRICT: more pallets, more per-pallet
  freight, and what it derives in that time is stored STRICT for good): fix forward. If a rollback cannot be avoided,
  first `update sales_order set palletcountrule = 'MIXED' where palletcountrule = 'PACKED'` (MIXED is never below
  PACKED, but sent documents change), only with Emre's go.

## Pallethoogte per document: standaard 260 cm (2026-11-10; 220 van 7 tot 10 november)

Emre, 2026-11-10: "260 cm standaard": a europallet is loaded at most 2,60 m high, the pallet itself included. (On
2026-11-07 he had asked for 220 after comparing the catalogue with Palletberekening; three days later he chose 260
again.) The standard pallet is a europallet 120 × 80 cm, max. 260 cm high with the 14.4 cm wood, 700 kg
(`enrosed.pallet.max-height-cm`, default 260; 220 from 2026-11-07 to 2026-11-10, 260 from 2026-08-20, 180 before; no
Railway variable sets it). The wood is inside the total on every path: `PalletCalculator.fit` and `mixedPallets`
subtract `baseHeightCm` before counting layers, the reported heights add it back, a hand pallet's measured height is
validated against the same total. Every sales figure is priced live on every read (PDFs, portal, website account,
payments and the paid state, Facturen, bank matching, credit caps, advances, Odoo, website order fingerprints), so a
document keeps the height it was made with instead of following the setting:

- `SalesSettings.pallet()` (catalogue per-pallet figure and basis line, every website estimate of a request or a new
  order) is the standard. `pallet(profile, height, spill)` gives a document its own stored height (and spill, see
  "Spill per document" at the end of this section); a null height reads
  `LEGACY_MAX_HEIGHT_CM` = 260: only rows made before 2026-11-07 have none (a Deense kar without one reads its 230:
  "Deense kar op orders (2026-11-25)"). `FORMER_STANDARD_HEIGHT_CM` = 220 is what
  documents made from 2026-11-07 to 2026-11-10 store without anyone having picked it. `EURO_HEIGHT_LIMIT_CM` = 260.
- New documents store the standard: `create` (staff quote and invoice, website request and order),
  `createFromPurchaseOrder`, `createScheduledPartnerAdvance`, `createAuctionSettlement`. Documents made from another
  copy its raw height, null and above 260 included: `createInvoiceFrom` (slotfactuur too), `createCreditNote`, the
  split parts, `createAdvanceInvoice` (no lines; carries its quote's).
- `duplicate` ("Nieuwe kopie") is a new concept (`copyHeight`): the standard, unless the source has a height of its
  own. No height with hand-built pallets: 260 written down. A stored 220 is the standard of its day and gives a copy
  on today's standard, unless it was set by hand (`PalletHeightPicks`). Any other height stays; on a europallet
  without hand pallets at most 260. A copy that keeps a height other than the standard writes it in its own
  DUPLICATED activity row (field `maxPalletHeightCm`, standard → kept), so the pick travels with every further copy.
- `PalletHeightPicks.of(orderId)` (SET_HERE / INHERITED / NOT_PICKED / UNKNOWN; `byHand()` = the first two) tells a
  height set by hand from one a document merely carries. It reads the document's newest `activity_log` row that names
  the field `maxPalletHeightCm` (every save that changes the height writes one, `salesChanges`, with display values
  such as "220"): SET_HERE when that change ends at the stored height, NOT_PICKED when it ends elsewhere (before
  2026-11-07 "Standaard" stored null, and the 220 job then wrote 220 without a row). With no such row the question
  goes up the chain: an invoice asks its quote (`sourcequoteid`), a Nieuwe kopie its source, found by number from its
  history step "Offerte|Factuur gekopieerd vanuit <nummer>" (`COPIED_FROM`: keep that wording); of the source only the
  rows up to the moment the copy was made (that step's `at`, an invoice's first OPGEMAAKT step) count, with the same
  test (INHERITED / NOT_PICKED). An original without a row is NOT_PICKED; a source that is gone or renumbered, or a row
  that cannot be parsed, is UNKNOWN (a copy then takes the standard, the one-time move leaves the quote alone). A
  "Standaard" tap of 7-10 November after another pick is logged as "x → 220" and so counts as picked.
- Saves: a null height keeps the document's own (`update`, so also the website intake and a customer's change,
  `updateShipping`, `preview`). The planner's "Standaard" sends the standard's number; the editor sends a height only
  when it was changed on that screen, with `?heightPicked=true` on `PUT /api/sales-orders/{id}` and `/shipping`.
  `heightAsked`: a staff save without the mark that carries 220 on a document storing another height is the echo of a
  bundle from before 2026-11-10 (it sends the height it holds with every save, and its "Standaard" meant 220), so the
  stored height stays; any other unmarked height is taken as before (such a window cannot set exactly 220 until
  reloaded). The website paths (`updateWebsiteRequest`, `updateByCustomer`) are unaffected. Validation: above the base, at most 300 cm (`validatePalletHeight`, every
  path), and `requireEuroHeightWithinLimit` in `update` and `updateShipping`: a new height above 260 cm on a
  europallet is refused with "Maximale pallethoogte van een europallet kan niet hoger zijn dan 260 cm" (409); the
  value the document already stores on a europallet passes unchanged, blok and half pallets keep 300. Not asked in
  `preview` (saves nothing) nor where a document is made from another.
- `PublicQuoteService`: a change of a stored website order is estimated on that order's height (`OrderPricing.pallet`),
  as it is stored and its ordered terms are recorded; `orderDocument` and `store` write the stored height back.
- `PalletHeightBackfill` (the 220 round's one-time move of null-height concepts) is deleted: with the standard at 260
  it had nothing left to do. An old release that still runs its copy only ever touches rows without a height.
- `PalletHeightReturn` (scheduled `pallet-height-260`: 10 minutes after the start, retried every 10 minutes only
  after a failure; `enrosed.pallet-height.return-after` / `return-every`) puts concept quotes back from 220 on the
  standard, once per database: the row `2026-11-10-pallet-height-260` in `country_policy_version` says it ran, and no
  later start moves anything (a new name for `ROLLOUT` would run it again). A quote moves only when it stores 220, is
  an untouched concept quote (`PalletCountRuleBackfill.UNTOUCHED_CONCEPT_QUOTE`: type null or OFFERTE, CONCEPT, not
  deleted, never sent, no web order, advance, invoice, split or partner snapshot) and `PalletHeightPicks.of`, asked
  per locked quote after the re-read, says NOT_PICKED. Quotes with
  hand-built pallets move too (going up cannot make a measured pallet too tall; freight follows the hand pallets).
  Everything else keeps its 220: whatever was sent, invoiced, advanced, split or ordered, every invoice (a concept
  invoice made directly on those days too), picked heights and copies of them, deleted documents. It locks the
  candidates (`select … for update`), re-reads the test in a new statement, then updates; on PostgreSQL with
  `lock_timeout` 15 s (a held row: nothing moves, no marker, next run). Each moved quote gets one history step
  ("Max. pallethoogte 220 → 260 cm", actor Systeem, type VRACHT_INGEVULD because no rule reads that type; never
  OPGEMAAKT, whose date is a website request's age). The log lines start with "Pallet height:" and name, as
  "id number": the moved quotes, the concepts that keep a 220 set by hand, the ones that inherited it, and every
  other document still on 220 with its type and status. Checked on H2 (local state of 51 documents: 18 moved, 33
  identical to the cent) and its statements on PostgreSQL 17 with a concurrent save and a held lock.
  Read-only pre-check for production: `select id, number, doctype, status, sentat from sales_order where
  maxpalletheightcm = 220 and deleted_at is null order by id`.
- History: the 220 round's `PalletHeightBackfill` ran on production 2026-11-07 ~15:55 (ENR-2026-0016, a website
  request, went from 1 to 2 pallets) and wrote 260 down for untouched concepts with hand-built pallets.

**Spill per document (2026-11-26).** Emre: "Je mag ook standaard maximaal 2cm spill doen. De spill willen wij ook
kunnen aanpassen." His answers: 2 cm per kant (an omdoos may stick out at most 2 cm past every edge of the floor);
overal, nieuwe documenten (existing documents keep their count until he changes the spill on that order himself);
Deense kar alleen lange zijden (across the width, past the open long sides; never along the length, where the posts
stand). Main's calls: a constant in code like 260 / 230 (no Instellingen field, no Railway variable), whole
centimetres 0 to 5, never on the height, no rollout job. It follows the height's route:

- The rule. Nominal floor (shown and printed, never 124 × 84) against LOAD floor (what the counts read), s = spill:
  Europallet 120 × 80 → (120 + 2s) × (80 + 2s); Blokpallet 120 × 100 → (120 + 2s) × (100 + 2s); Halve pallet 80 × 60 →
  (80 + 2s) × (60 + 2s); Deense kar 127 × 54,5 → 127 × (54,5 + 2s). `PalletSpec` keeps `lengthCm` / `widthCm` nominal
  and gained `lengthSpillCm` / `widthSpillCm` (per axis; the six-argument constructor is a spec without spill),
  `loadLengthCm()` / `loadWidthCm()`, `spillCm()` (the width's: every carrier spills there; 0 without one) and
  `withSpill(spill, alongLength)`. `PalletProfile.spillsAlongLength()` is false for the kar only. Base, height and
  weight never take a spill. The frontend must count on the same load floor (same numbers, 2s added in cm first).
- **A spill never costs a pallet (the guard; main's rule of 2026-11-26).** The spill is an allowance: a seller may
  always load inside the floor. But the packer is a search, not an optimum, and an omdoos that had to lie down may stand
  up on a larger floor, so the same load now and then counts MORE pallets with a spill than without (80 omdozen of
  56 × 47 × 10,5 cm + 17 of 58 × 58 × 58 cm on a europallet at 260 cm: 3 pallets without spill, 4 with 2 cm). The rule
  lives in ONE place, `SalesPricingCalculator.floorFor`, called once in `price` (after the split check, before any line
  is priced), the only method that prices a document's load (`SalesOrderService.price` / `priceForStaff` / `priceSplit`
  for every screen, list, PDF, portal, payment and Odoo reader, the planner's preview, and `PublicQuoteService`'s
  website estimate), so everything follows alike. In short: it steps in only when the NOMINAL floor takes every
  product the spill floor takes, never on a document with hand pallets, and the answer says which floor it used
  (totals = effective, order = stored). As built:
  - It acts only when the load goes on pallets or karren, the context's pallet carries a spill above 0 and the
    document has NO hand-built pallets. A hand layout was made on a floor and the ERP judges it on that floor: such a
    document stays on its stored spill (so saving a hand layout on a guarded document moves the answer from the floor
    without spill back to the stored spill, and clearing it moves it back again).
  - It acts only when the floor without spill (the nominal floor: `own.withSpill(null, false)`, the same carrier,
    height, base and weight limit) takes EVERY product the floor with spill takes. An omdoos that stands
    on the pallet or kar only thanks to the spill (58 × 58 × 58 cm across a Deense kar: 6 per kar at 2 cm, none at 0)
    would drop out of the count without it; fewer karren then is not the same load, and the document keeps its spill.
    Judged per line whatever its quantity: one such product on the document, also on a line of 0 omdozen or an
    unavailable one, keeps the whole document on its spill (the simple and safe side). The reverse does not exist: what
    fits without the spill fits with it.
  - It counts the automatic pallets by the document's own rule (STRICT / MIXED / PACKED) with the spill and without.
    Fewer WITHOUT: the whole answer is priced on the floor without spill: every per-line figure (per layer, per
    pallet, pallets, layers, height), `palletsStrict`, `palletsOptimised`, `autoPallets`, the freight. The same or
    more: with the spill, as before. A load of at most one pallet is not counted a second time.
  - `priced.totals.palletSpillCm` is the EFFECTIVE spill, the floor the figures came from: 0 when the guard chose the
    floor without spill. `order.palletSpillCm` stays the stored pick. The ERP draws and judges on the totals' value
    and shows / sends the order's; nothing on the server reads the totals' value back (grep `palletSpillCm()`: every
    read is the order's), and a save without the field keeps the stored one. Never write the effective value into
    `order.palletSpillCm`: the next change of the lines would then be counted without the spill the seller picked.
  - Nothing is stored and no existing document is touched (their spill is null, the guard never runs). Every pricing
    chooses again, so the effective spill of a concept may move between the stored value and 0 as its lines change.
  - The comparison is with the floor without spill only, never with a spill in between: a load may still count more
    pallets at 2 cm than at 1 or 3 cm, never more than the same load at 0. Palletberekening (frontend only, no server
    call) does the same for its own plan (`countedPlan` in the ERP's pallet-packed-plan.ts: the plan without spill
    stands when it carries the very same omdozen on fewer carriers).
  - It is a choice between two INPUTS of the frozen counting classes: `PalletCalculator` and `PalletPacker` have no
    line changed. Lines are priced once (on the chosen floor, `loadOn` builds a line's load for the choice and for the
    lines alike) and the count made for the chosen floor is handed on, so a document with a spill costs one extra
    count. Measured: on the 40 largest proof sets (1,000 to 1,539 omdozen, 35 to 154 europallets, PACKED) one pricing
    takes 2,7 ms on average with the guard against 1,4 ms without (worst 8,7 against 4,3 ms); a document without
    spill is not slower (1,3 ms). Through the API a 1,213-omdozen PACKED quote answers in 126 ms with and 124 ms
    without the second count.
  - The freight checks and sending (`requireOuterCartonsForFreight`, `validateLogisticsReady`) keep asking the STORED
    spec whether a product fits at all; because of the second condition both floors give the same answer there.
  - Checked 2026-11-26 through `price` itself (throwaway driver, the proof round's 3,033 line sets × 4 carriers ×
    heights = 36,807 documents × STRICT, MIXED, PACKED): at spill null, 0 and 0.00 every pallet figure is byte-equal to
    the base commit (110,421 answers); at spill 1 to 5 (552,105 answers) the answer is always the count, layout, line
    figures and freight of the floor its totals name, equal to min(with, without) wherever both floors take the same
    products and never above the count with spill; 0 deviations. At 2 cm the guard chose the floor without spill on
    1,374 PACKED (3,7 %), 105 MIXED and 33 STRICT documents of 36,807; at the standard heights 117 of 3,033 on the
    europallet at 260 cm and 90 on the kar at 230 cm (PACKED). 1,939 documents hold a product that fits only with the
    2 cm and keep their spill. No fit ever exists without the spill and not with it (0 of 552,105).
- `SalesSettings.STANDARD_SPILL_CM` = 2 and `SPILL_LIMIT_CM` = 5. `pallet(profile, height, spill)` is the only spec
  builder (no two-argument form: a caller that forgets the spill does not compile); null or 0 gives exactly the spec
  of before. `pallet()` (the standard europallet) and `standardKar()` (230 cm) count WITH the standard spill: the
  catalogue's per-pallet and per-kar figures (`CataloguePalletFit`; 14 of 101 omdozen gain per pallet, 26 per kar of
  which 6 fit a kar for the first time, none loses; the basis sentences still print the nominal floor), the partner
  portal's "± pallets" and every website estimate of a request or a new order, so an estimate equals the document it
  becomes. `PalletSpec.deenseKar()` itself stays the kar's figures without spill.
- Stored once per document: `sales_order.palletspillcm numeric(5,2)`, nullable, no default (Hibernate's update adds it;
  `docs/migrations/2026-11-26/sales-order-pallet-spill-postgresql.sql` adds the same, rerunnable, with its Dockerfile
  COPY and runner line), `SalesOrder.palletSpillCm`. **Null = 0, never the standard**: every row from before stays
  null and no job moves one. Reading null as 2 would count every sent, invoiced and paid document again.
- `palletSpillCm` is the LAST record component and there is no constructor of the arity before it: positional callers
  of the canonical constructor fail to compile without it. The short constructors leave it null; `carrying(source)`
  restores it (0 is a value and stays). Every `new SalesOrder(` and what keeps the spill there: `SalesMapper.toDomain`
  (the column); `create`, `createFromPurchaseOrder`, `createScheduledPartnerAdvance`, `createAuctionSettlement`,
  `createPartnerSalesInvoice` (`.withPalletSpillCm(settings.standardSpillCm())`, the website's request and order
  through `create`); `createInvoiceFrom`, `createCreditNote`, `SalesSplits.copy` (both parts; the first is saved over
  the source's own row) and `SalesAdvanceBillingService.createAdvanceInvoice` (the source's raw value, null staying
  null); `duplicate` (`copySpill`: the source's STORED spill, as a picked height stays; a source without one takes the
  standard, unless hand-built pallets go along with the copy: those were built on the floor without spill, so the copy
  then stores none either. Stored 0, 3, null, null with hand pallets give 0, 3, 2, null; a guarded source that stores
  2 gives 2, never its effective 0); `update` (settled before anything compares, then `.withPalletSpillCm(palletSpill)` on the
  rebuild, which carries nothing by itself; `asStoredCreditNote` passes `updated`'s on); `updateShipping`
  (`.carrying(current).withPalletSpillCm(...)`); the status and freight rebuilds through `carrying`
  (`withTermDueDateAndNotes`, `withGoodsShipped`, `withStatus`, `withCarrier`, `copyWithTerms`, and `QuoteService`'s
  proposal adoption, `withStatus`, `withValidity`); `PublicQuoteService.orderDocument` and `store` send none and
  `update` keeps the stored one; `PublicQuoteService.draft` is an estimate, never stored. Merging another round: keep
  it on every new `new SalesOrder(`.
- Saves (`spillAfter`): "absent keeps, a number sets". No `palletSpillCm` in the body keeps the document's own, null
  staying null; a number sets it, 0 included (0 is not "absent"). In `update` (so also the website intake and a
  customer's change), `updateShipping` (`ShippingUpdate.palletSpillCm`) and `preview` (the planner tries a spill
  before saving). `spillAsked` refuses anything but a whole number from 0 to 5 with "Spill moet een heel aantal
  centimeter zijn, van 0 tot 5" (409), also in `preview`, and returns the value on the column's scale (2 → 2.00) so
  that re-sending the stored number compares equal and logs nothing; `validateForSave` asks the same of every
  document it stores. A split part keeps its spill (`SalesSplits.requireUpdate`, as its height). The activity log
  shows field `palletSpillCm`, label "Spill", stored values ("2 → 0"; a first spill on an older document: empty → 2).
  A switch between a pallet and the kar keeps the stored number; the spec applies it across the width only.
- API: `order.palletSpillCm` (the stored value, null on older documents; 2 right after creation, 2.00 once read
  back) and `priced.totals.palletSpillCm` (the EFFECTIVE spill the calculation counted with: 0 for none and 0 where the
  guard chose the floor without spill; never null: its presence tells the ERP that this server counts with spill).
  The two may differ (stored 2, effective 0). The order body, the preview body and the transport patch accept
  `palletSpillCm`, always the stored pick.
- One document's spec is asked in one place: `SalesOrderService.palletSpec(order)` (pricing,
  `requireOuterCartonsForFreight`, `validatePalletHeight`, `validateLogisticsReady`), always with the STORED spill;
  only `SalesPricingCalculator.floorFor` may then price without it (the guard above). The website's change of a stored
  order is estimated on that order's own height and spill (`OrderPricing.pallet`), guarded alike (the estimate never
  has hand pallets, also when the stored order does).
- Hand pallets: no server check reads the floor. `OrderPallet.source` (4,000 characters, `[A-Za-z0-9_|:,.-]`) has room
  for the ERP's optional 7th part (the spill of the day of the copy, written only above 0; six parts read as spill 0);
  the server only keeps the string. The rule that reads it is the frontend's: a hand layout's copy keeps counting
  while profile and height are the copy's and the spill the answer counts with is AT LEAST the copy's (a load that
  stands on a floor also stands with a larger allowance; `copiedLoader` in the ERP's pallet-hand-load.ts). That is
  what keeps Zelf indelen on a guarded document whole: the copy is made at effective 0, and with the hand layout
  saved the answer comes at the stored 2 again.
- Quote, invoice and pakbon PDFs print counts only: no template or text changed.
- Release order: the frontend first, the backend 20-30 minutes later, as for PACKED. A frontend from before this round
  against this backend would judge a new document's hand pallets and 3D on the nominal floor ("te hoog", cartons left
  over) while the server counts on the load floor. Its transport patch sends no spill (it lists its own fields). Its
  full save of a concept sends the whole order object back, so it echoes the `palletSpillCm` it last got from this
  server: that keeps what is stored, unless the spill was changed in another window meanwhile. Then the last write
  wins, as for the pallet type and the lines, and the log shows e.g. "Spill 0 → 2". `update` takes no `spillPicked`
  mark, the way `heightPicked` shields an unmarked 220: left unbuilt on purpose (the case needs an old tab that
  survived the fresh-build reload plus a second window, and the mark would make the spill stricter than the height).
  The new editor sends a spill only when it was changed there. The new frontend
  against an older backend sees no `totals.palletSpillCm` and counts 0. A split preview made before the deploy asks to
  be previewed again (its token hashes the document).
- Rollback: an older image reads the nullable column harmlessly and leaves it null on what it makes, but while it
  serves it counts every document that stores a spill without it (more pallets and per-pallet freight on PDFs and the
  portal), and what it derives from one (invoice, credit note, split, copy) stores none for good. Fix forward. The
  documents concerned: `select id, number from sales_order where palletspillcm > 0`.
- Checked 2026-11-26 on a local PostgreSQL copy of production: all 48 readable documents and the list answer
  byte-equal figures to the base commit, apart from the two new fields (null and 0). A new concept quote (BOWL-M-NV
  34 × 20 × 35 cm × 196 omdozen, FH-15-PK 53 × 16,8 × 31,5 cm × 154) stores 2 and counts 98 and 77 per pallet,
  4 pallets, € 247,97 freight; at spill 0: 84 and 63, 5 pallets (6 strict), € 281,84. On a kar at spill 2 the
  58 × 58 × 58 cm omdoos fits across (6 per kar; none at 0) while 43 × 32 × 37 stays 15 per kar and 64 × 48 × 61 stays
  3 (20 and 6 if the length took the spill too).
- The guard and the copy rule, checked the same day on the same copy (the fix's jar): the 48 readable documents and the
  list again differ from the base only by the two new fields. A new quote of 80 omdozen DOM-7X23-PK + 17 BOX16-RD
  stores 2 and answers effective 0, 3 pallets, € 203,25 freight, the same answer as with 0 stored; with the hand
  layout the ERP's Zelf indelen copies (3 pallets) it answers effective 2, 3 hand pallets, the same freight, automatic
  4 beneath; cleared: effective 0 again. Saves and transport updates without the field keep the stored 2 (the activity
  log shows no spill row). Its copy stores 2, its invoice stores 2, both effective 0. The website estimate of the same
  omdozen says 3 pallets. A kar quote with 12 BOX16 keeps effective 2 and 4 karren. BE-1's table above (98 / 77,
  84 / 63, 105 / 77, the refusals, preview) reads the same.
- The catalogue export's own heights and spill per PDF (request fields, basis sentences that name the spill, journal
  columns) are in "Loading heights and spill per catalogue PDF (2026-11-26)" under Catalog / products. Release the two
  together: without it the standard catalogue already counts with 2 cm while its basis sentence does not say so.

## Deense kar op orders (2026-11-25)

Emre, with a screenshot of a quote's Transport & levering sheet (Lading: Euro | Blok | Half): "Daarna moet ik ook hier
deense kar kunnen selecteren. Ook bij 3d weergave kunnen switchen." His answers: freight on a kar is "Vracht met de hand"
(choosing Deense kar puts the freight on Vast bedrag, FIXED, and he types the amount); the 3D switch is "Alleen bekijken"
(a Pallet | Deense kar switch in the order's 3D view that only shows: it opens on the order's own pallet or kar, changes
and stores nothing; frontend only, see `preview` below).
- One value in both repos: `PalletProfile.DEENSE_KAR` (the frontend's `PalletProfile` union in models.ts spells it the
  same). `isKar()`; `SalesOrder.onKar()` = load mode PALLETS and the kar (the documents' test). The enum takes the kar's
  floor from `PalletSpec.deenseKar()` (a second constructor: 54,5 cm is no int).
- The figures exist once: `PalletSpec.deenseKar()`, floor 127 × 54,5 cm, base 16,5 cm, 230 cm with the base, 450 kg,
  equal to the frontend's `karSpec(KAR_MAX_HEIGHT_CM)` / `KAR_*` in pallet-calculator-model.ts (change both or neither;
  the catalogue's per-kar figure uses the same figures with the standard spill, `SalesSettings.standardKar()`, since
  2026-11-26). The kar's height limit is the 300 cm every document has
  (`validatePalletHeight`). `SalesSettings.pallet(DEENSE_KAR, height, spill)` gives those figures at the document's own height;
  a null height on a kar reads 230 (no kar document predates stored heights); `KAR_STANDARD_HEIGHT_CM` (= the spec's
  230) and `standardMaxHeightCm(profile)`. Everything else follows from that spec with no kar code of its own: the
  STRICT, MIXED and PACKED counts, `autoPallets`, the line pallet columns, `Totals.palletBaseHeightCm/palletMaxHeightCm`
  (16,5 / 230 on a kar) and the frontend's 3D. The frozen counting path (PalletPacker, packedPallets, mixedPallets, fit,
  units, deck) did not change a line; an omdoos stands upright for the counts unless it fits no kar upright (`fit`),
  the packer keeps its own sides.
- Who makes a kar: only the seller, by picking it. New documents still start on the europallet; copies carry the
  profile as before (invoice, slotfactuur, credit note, split parts, Nieuwe kopie). Website requests and orders stay
  EURO (customers never choose a kar; a staff save takes a web order into processing, which closes the customer's
  change path). The advance invoice stays EURO with its quote's height (it has no lines).
- Freight by hand (`SalesOrderService.karFreightByHand`): when `update`, `updateShipping` or `updateFreight` would leave a
  kar on COUNTRY_PALLET or CARRIER (also through the legacy fallbacks that turn FIXED without an amount back into
  COUNTRY_PALLET), it stores FIXED with the amount the document already stores, or none; sending refuses FIXED without
  an amount ("Vul het vaste vrachtbedrag in"). PICKUP and PER_CBM stay (they count no pallets). The ERP's switch sends
  palletProfile DEENSE_KAR, maxPalletHeightCm 230 and freightPricingStrategy FIXED in one patch, and Vracht hides
  Landentarief and the staffel on a kar. Pricing, defensive (`SalesPricingCalculator`): a kar on COUNTRY_PALLET or
  CARRIER gets no amount and the issue `KAR_FREIGHT_BY_HAND` "Bij een Deense kar vul je de vracht met de hand in (Vast
  bedrag)"; the staffel's pallet kind comes from an exhaustive switch (`staffelKind`) that has none for the kar, so a kar
  never reaches the EUROPALLET rung (the staffels know Euro, Blok and Half only); `palletFitIssue` never fires on a kar
  (what fits no kar is still in productsWithoutPalletFit and refused at sending); `validateLogisticsReady` refuses to
  send a kar on a per-pallet freight. The country handling fee still adds on a FIXED kar, as on every FIXED order.
- Height on a switch (`unaskedHeight`, in `update`, `updateShipping` and `preview`): a change between a pallet (Euro,
  Blok, Half) and the kar that asks no height takes the target's standard, 230 for the kar and the pallet standard
  (`enrosed.pallet.max-height-cm`, 260) for a pallet; a height sent in the same change wins (heightAsked as before).
  Between pallet types the document keeps its height, as always. On the way back the europallet's 260 applies (a picked
  280 is refused by `requireEuroHeightWithinLimit`). `preview` without a height on a switch counts on the target's
  standard, so the 3D can ask a kar count of a pallet order without sending 230 (it may also re-pack locally:
  pallet-pack.ts = PalletPacker).
- Nieuwe kopie (`copyHeight`): a kar keeps its own height, without one 230; the 220 rule of 7-10 November is a pallet
  rule (a kar on 220 was picked). The DUPLICATED activity row compares with the copy's own standard (230 on a kar), so a
  kar at 230 is no pick.
- Hand units on a kar are karren. `OrderPallet.KAR_TYPE` "Deense kar"; `OrderPallet.typeOn(profile)`: `SalesMapper`
  stores a blank type on a kar as "Deense kar" (a pallet's as before: "Europallet" through `type()`).
  `OrderPallet.AUTOMATIC_LABEL` = `(Pallet|Kar) n`: `SalesLineAvailability.renumbered` renumbers both, each keeping its
  own word, as the frontend's relabelPallets does (keep the two alike, or the backend rewrites labels the seller saw).
  The backend converts no type or label on a switch: the ERP sends them converted ("Pallet n" ↔ "Kar n", the type).
- Words: on a kar order the server's messages say kar/karren ("Maximale karhoogte moet hoger zijn dan de bodem van de kar
  van 16.5 cm", "Maximale karhoogte kan niet hoger zijn dan 300 cm", "X past niet op de Deense kar binnen de hoogte of het
  gewicht", "Verwijder lege karren of zet er minstens één doos op", "Verdeel alle N dozen van X over de karren", "Een kar
  mag niet leeg zijn", "Karhoogte kan niet lager zijn dan de bodem van de kar", "Karhoogte kan niet hoger zijn dan N cm",
  "Elke karregel moet ...", "X staat nog op een kar; ...", "Er staan meer dozen van X op karren dan op de offerte", "Een
  kar of karregel mag niet leeg zijn"); a pallet order's messages are byte for byte what they were. The activity log's
  "Pallettype" shows enum names (EURO_120X80 → DEENSE_KAR); the frontend history may translate them.
- Documents: quote.html (quote, invoice, slotfactuur, credit note; every PDF channel) and both pakbon templates print
  `{loadUnits}` where they printed `{t.pallets}`, the pakbons `{notOnLoad}` where they printed `{t.notOnPallet}`.
  `PdfQuoteRenderer` binds them from document-text: `karren` / `notOnKar` on a kar order (`onKar()`), else `pallets` /
  `notOnPallet`, so a pallet order's documents are unchanged byte for byte (Qute renders strictly: a template variable
  nobody binds fails every PDF). The pakbon of a kar (`QuoteService.packingSlip`): a unit without a label prints "Kar n"
  (Dutch, as "Pallet n" is), a stored "Pallet n" prints "Kar n", an own name stays; every unit's type prints `karType` in
  the slip's language, whatever type is stored. The counts on every document are the kar counts.
- document-text.csv gained four rows, every language column filled (TranslationCsv refuses a row of the wrong width at
  class init, which breaks every PDF, mail and portal call; an empty cell would print empty): `karren` (Karren · Chariots
  CC · CC trolleys · CC-Container · Carros CC · Wózki CC · Carros CC · CC arabası · Καρότσια CC), `karType` (the
  catalogue's catalog.simple.kar words: Deense kar · Chariot danois (CC) · Danish trolley (CC) · CC-Container · ...),
  `notOnKar` (Niet op een kar · Hors chariot · Not on a trolley · Nicht im CC-Container · ...) and `portalKarrenShort`
  (kar(ren) · chariot(s) CC · CC trolley(s) · ...). They are the round's proposals; Emre may still change them. Never
  edit the `pallets` row: every document reads it. Portal: `CustomerQuoteView.palletProfile` (the PalletProfile name,
  after loadMode); the frontend portal says `portalKarrenShort` / `karren` when it is DEENSE_KAR; the keys ship in
  `text` like every other.
- Migration: production's sales_order.palletprofile carries Hibernate's `sales_order_palletprofile_check` (EURO_120X80,
  BLOCK_120X100, HALF_80X60), and schema update never widens a check. `docs/migrations/2026-11-25/sales-order-deense-kar-postgresql.sql`
  (Dockerfile COPY and a `--file` line in scripts/run-postgresql-schema-migrations.sh; rerunnable, rewrites no row)
  extends a single-column check on palletprofile that knows EURO_120X80 but not DEENSE_KAR with `OR palletprofile =
  'DEENSE_KAR'`, keeping its name. Read-only pre-check: `select conname, pg_get_constraintdef(oid) from pg_constraint
  where conrelid = 'sales_order'::regclass and contype = 'c';`. Its first PostgreSQL run is production's pre-deploy (no
  test environment, no local PostgreSQL). The dev H2 file widens its native ENUM column at start-up in
  `InvoiceStatusMigration` (`alter table sales_order alter column palletProfile varchar(24)`); restart the dev backend
  after the enum change (hot reload does not apply entity changes).
- Rollback rule: an image without DEENSE_KAR cannot boot while a row stores it (Hibernate cannot map the value,
  `IncomingPaymentBackfill` reads every order at start-up, and every whole-table read answers 500). Roll back only after
  moving the kar rows onto a europallet: `update sales_order set palletprofile = 'EURO_120X80' where palletprofile =
  'DEENSE_KAR';` and the trash's copies (`deleted_item.order_json`, the statement is in the migration's header). Their
  freight stays FIXED with its amount, their units keep 'Deense kar' as free text, and they then count on a europallet
  at the kar's height; with Emre's go only. The widened check is harmless to an older image. Release order: the backend
  first, then the ERP (an older backend answers 400 to DEENSE_KAR).
- Not changed: the website (Astro) and the iOS shell; `PublicQuoteService` (EURO); `CarrierResource`'s quote (the
  staffel tester in the settings, not an order); `PalletHeightReturn` (ran on production; a kar on 220 is always a pick);
  `PricedOrder.Totals` carries no weight limit (the frontend uses its own KAR_MAX_WEIGHT_KG).
- Checked 2026-11-26 by build and throwaway drivers outside the repository against target/classes (base 133a3bf against
  this round): pallet orders identical in 5,760 count cases (every rule × Euro/Blok/Half × no height, 220, 260, 300), 400
  pricings over every freight basis, 1,500 saves (update, updateShipping, updateFreight, Nieuwe kopie, validateForSend:
  stored fields and refusals), every existing document text and the renumbering; the templates differ only by the load
  word. Kar: the spec reads 127 × 54,5 / 16,5 / 230 / 450 and each figure decides a probe (63,5 × 27,25 cm: 4 per layer,
  2 on 126 × 54,5 or 127 × 54; 71,2 cm high: 2 layers, 3 with a 14,4 base; 45 cm: 12 per kar, 15 at 260; 50 kg: 9, 14 at
  700); 238 omdozen of 40 × 40 × 50 cm at 30,7 kg count 20 karren STRICT and MIXED, 17 PACKED (europallet 11), every
  kar at most 230 cm and 450 kg; the freight and save rules above hold.

## Batches (2026-10-25)

Which container's pieces are still on the shelf and at what cost; the margin of a shipped sale uses the cost of the
batches its pieces left (Emre: "the leaving batch, FIFO"). The catalogue/website price keeps following the product
card, never a batch. Contract: the round's `batches/contract.md`; code in `catalog` (core), `sourcing`/`sales`
(writers) and `inventory` (reads, start, REST).

- **Model**: `stock_batch` = pieces that entered together with one cost. `RECEIPT` (one per booked purchase-order
  line, key `purchase_order_line_id`, carries the line's `product_supplier_id`), `OPENING` ("Beginvoorraad", made only
  by the start) and `COUNT` ("Telling": found pieces, untraceable returns; one per product per day and cost). Owner
  `PARTNER` for a partner container, else `OWN`. Quantities are physical pieces; the cost is per selling unit of the
  batch (`unit_pieces` frozen at birth, same scale as `product.landedCostEur`), incl. the Enrosed kost, with the figure
  without it and the seven parts beside it. States `APPLIED` (Kostprijzen toepassen), `CALCULATED` (the container's
  calculation, refreshed at each shipment), `CARD`, `NONE`. Every change is a signed `stock_batch_move` written in the
  same transaction as its stock movement; `batch_id` null = "zonder batch" (a take no batch could give).
  `link_move_id` means, by shape: a restore of a take, a settle of an unassigned take by a later own receipt, or an
  unassigned take resolved without a batch. `pieces_in`/`pieces_left` are caches of the moves.
- **Invariant per product** (`GET /api/stock-batches/check`): Σ `pieces_left` − open unassigned pieces = Σ over every
  location of `quantity × factor + loose`. Company-wide FIFO: locations and transfers do not matter.
- **FIFO**: own Beginvoorraad first, then own batches by `received_on` (unknown first), id; partner batches only when
  the own ones are empty; the rest unassigned. A known container (damage on a container, a container sale, a partner
  settlement) pins the take to its batch first.
- **Start** ("Batches opbouwen", `POST /api/stock-batches/backfill?dryRun=true|false`, default dry run;
  `StockBatchBackfillService`): nothing writes before the start; every hook is a no-op until a `stock_batch_run` row
  exists. The dry run reads only, no locks. The real run (one transaction, 600 s) locks every product before reading its
  levels; per booked line a batch with the newest `product_cost_history` row of (product, container), kinds
  APPLY/REAPPLY/SEED only (a COPY row carries another product's cost), converted from the row's basis (per display only
  when applied per display) to today's unit, else the calculation of today. The shelf fills from the newest batch down
  (the `FifoValuer` rule): partner pieces first (usable − what its advances/settlements shipped by the run), then own
  newest first; the rest one OPENING batch at the card cost; negative locations one unassigned BACKFILL move. Older
  pieces get one BACKFILL move per batch. Each written product must hold the invariant, else the whole start rolls
  back. A second start is refused ("Batches zijn al gestart op dd/mm/jjjj."). Received-but-not-booked containers are
  listed, never batched. On production: dry run first, report to Emre, start only on his word.
- **Pause** (`POST /pause`, `/resume`, latest run's `paused_at`): every hook stops at once, stock work never fails on a
  batch bug, shipments stamp no stock cost; the drift shows in `/check`. The first response to any batch error.
- **Repair** ("Herstellen", `POST /check/repair {productIds}`, empty = every product in the check; only while active):
  too few batch pieces → found into today's Telling batch at the card cost; too many → a FIFO take of kind `REPAIR`.
- **Reset** (on Emre's word only; no button): `POST /api/stock-batches/reset` with `{"confirm":"RESET"}`, or the same
  by SQL, in this order:

```sql
begin;
delete from stock_batch_move;
delete from stock_batch;
delete from stock_batch_run;
update sales_order_line set stock_cost_eur = null where stock_cost_eur is not null;
commit;
```
  Afterwards the dry run and the start can run again.
- **REST** (`/api/stock-batches`, admin only): `GET /status`, `/products/{id}`, `/{batchId}/moves?limit=1..500`,
  `/purchase-orders/{id}` (rows in line order, live-only `costs`, `stale` = batch cost and today's calculation differ in
  cents), `/sales-orders/{id}` (the takes of the shipment per batch), `/check`; `POST /pause`, `/resume`,
  `/check/repair`, `/backfill`, `/reset`. Business refusals answer 409.

## Enrosed kost in the recognised cost (2026-11-06)

Emre: the Enrosed kost is Enrosed's own revenue, paid to nobody, so Analyses › Resultaat counts the Enrosed kost of
what was sold as revenue (Verkoop's margin, the quote and the sales line keep it as cost). `SalesAccounting
.recognizedEnrosedEur` = the Enrosed kost inside `recognizedCostEur`, signed like it (`PartnerFinancingService
.accounting` → `SalesEnrosedCost`): a line with a stamped stock cost takes the shipment's takes (value with minus without
the Enrosed kost; none on a container sale; pieces without a batch at the expected cost's part, the stamp's own rule); any
other line the part of the newest `product_cost_history` row with parts carrying exactly its cost
(`ProductCostHistoryService.enrosedParts` → `EnrosedParts.enrosedIn`, 4 decimals, the Gelande kost sheet's rule; no row
= 0, e.g. a hand-typed cost or a container sale's own lines frozen without it); a credit note that copied its invoice's
stock cost takes that shipment's part when the cost matches. Partner advances and settlements hold 0 (external cost).
The sales list preloads both reads once per request (`SalesEnrosedCost.preloadForRequest`, request-scoped
`SalesEnrosedCostCache`; `StockBatchService.saleCosts()` = every shipment's takes in one read). TICA:
`GET /api/tica/analytics` days carry `enrosedCostEur`, the same rule on the product's current cost.

## Klantprijzen and the priced catalogue (2026-11-06)

Emre: "prijzen maken per klant ... en dan als je exporteert VOOR een klant, dat dan die prijzen
genomen worden", plus one-off adjustments per PDF and a record of which customer saw which price.

- **Klantprijzen** (`sales/application/CustomerPriceService`): one price per customer and product
  (`customer_product_price`, unique on the pair), EUR excl. VAT on the product's own sales unit
  (per display when sold per display), exactly the basis of the catalogue price. At most 2
  decimals (refused, never rounded), 0 < price < 1 000 000, optional `valid_until` (null: until
  changed; a new end date in the past is refused) and note (300). Each row remembers the basis it
  was set on (`sales_unit`, `pieces_per_unit` only for a display, `unit_key`) and the catalogue
  price of that moment. `catalog/domain/PriceBasis` is the one rule for "still the same basis":
  the sales unit and, per display, its pieces; the unit's name does not count.
- **Status** per row: PRODUCT_GONE (product deleted), BASIS_CHANGED (the amount would mean
  something else now; typing the price again confirms it on the new basis), EXPIRED, ACTIVE.
  Only ACTIVE rows apply; the others are kept.
- **History** (`customer_product_price_history`) is append-only: one row per set, change of
  price, basis or end date, and removal (null price), with the previous price and the source
  CUSTOMER_SCREEN, CATALOG_EXPORT ("Ook bewaren als prijzen van {klant}" in the export popup),
  SALES_DOCUMENT (with the document's number as `reference`, below) or CUSTOMER_DELETED. A note-only edit
  writes no history row. Each save with a change writes one
  Logboek entry on the customer ("Klantprijzen bijgewerkt (n)" / "Klantprijzen bewaard vanuit de
  catalogus (n)", fields "Klantprijs · SKU", "Geldig tot · SKU"; at most 40 shown).
- **From a quote or invoice** (2026-11-25, Emre: "als ik een factuur maak en andere prijzen noteer, ook een
  knop hebben om die dan zijn catalogus prijs van dat te maken zodat ook die inlog prijzen van hun aanpassen
  meteen"): source SALES_DOCUMENT with `salesOrderId` in the PUT body (the ERP's "Als klantprijs bewaren").
  The document must exist (404 "Document n bestaat niet", also once deleted) and be this customer's (409
  "Dit document hoort bij een andere klant ..."); SALES_DOCUMENT without one is refused. Its number goes on
  every history row of the save (`customer_product_price_history.reference`, varchar 80, null for every
  other source; `docs/migrations/2026-11-25/customer-price-history-reference-postgresql.sql`, rerunnable,
  Dockerfile COPY + migration script line), the customer's Logboek reads "Klantprijzen bewaard vanuit
  VF-2026-0031 (n)" and the document gets an entry of its own ("Prijzen van deze factuur bewaard als
  klantprijzen voor {klant} (n)", "offerte" on a quote, same fields: the ERP's Logboek tells an invoice from
  a quote only by "factuur" in the label or summary). The document itself is not touched: a concept's lines move to CUSTOMER in
  the ERP's draft and are stored by the next normal save (settle keeps CUSTOMER, the price being today's
  agreed price). The other sources ignore `salesOrderId`. A saved price is live for the customer's website
  login at once (`activeFor`, see "Customer logins"), checked locally on 2026-11-25 through
  `/api/v1/public/account/prices` and the logged-in quote configuration.
- **REST** (admin): `GET /api/customers/{id}/prices` (the rows with sku, name, catalogue price at
  set and now, status, updatedBy as display name), `PUT /api/customers/{id}/prices`
  `{source, salesOrderId?, changes:[{productId, priceExclVat|null, validUntil?, note?, basis?, piecesPerUnit?}]}`
  (patch: only the listed products change, null removes, a gone product can still be removed;
  answers the full list),
  `GET /api/customers/{id}/prices/history?productId=` (newest first, 200). The save locks the
  customer row. Within a change, `validUntil` and `note` are tri-state: left out of the JSON they
  keep what is stored (a new price starts without them), sent as null they clear, sent with a
  value they replace. Presence is read in `CustomerPriceResource.ChangeLine` (Jackson calls a
  setter only for a property the body names) and reaches the service as `Change.validUntilSent`
  / `noteSent`; the price itself is never optional (null removes). So a client that does not
  know a field (the export popup's "Ook bewaren" knows no note) must leave it out, not send null.
- **Stale unit** (`CustomerPriceBasisChangedException`): a change may name the unit its price was
  typed against, `basis` PIECE|DISPLAY and `piecesPerUnit` (per display; null per piece), as the
  catalogue's one-off prices do. When that no longer matches the product (`PriceBasis`), the whole
  save is refused before anything is written: 409 `{code: CUSTOMER_PRICE_BASIS_CHANGED, message,
  productIds}`, the message naming the SKU and the unit it is sold per now. Without a basis (older
  screens) the price is stored on the product's unit at save time, as before; a removal needs none.
- **Deletion**: `CustomerPriceDeletionListener` removes a deleted customer's rows inside the
  deletion and writes CUSTOMER_DELETED history.
- **Priced catalogue for a recipient** (`CatalogExportService`): the request may name
  `customerId` (a stored customer; unknown: 404 "De gekozen klant bestaat niet meer") or, without
  one, `recipientName` (a fair lead; trimmed, max 120, no stored prices), `pricesValidUntil` and
  `priceOverrides` [{productId, priceEur, onRequest, basis PIECE|DISPLAY, piecesPerUnit}]. All
  optional, so an older studio prints catalogue prices as before. Precedence per product:
  one-off (this PDF only) > the customer's ACTIVE price > the catalogue price
  (`computedSalesPriceEur`) > "Prijs op aanvraag". One validation in `model()` serves preflight
  and export: overrides or a validity without prices, a product not in the selection, a
  duplicate, a price outside 0..1 000 000 or with more than 2 decimals, a price with "op
  aanvraag", or a basis that no longer matches the product refuse with 409
  `{code: CATALOG_PRICES_INVALID, message, priceIssues:[{productId, code, message}]}`. An
  override equal to what the product would print anyway is dropped. Warnings do not refuse
  (`priceWarnings` in the preflight): BELOW_COST (one-off or customer price under
  `landedCostEur`), DISPLAY_WITHOUT_PIECES (a display sold per display without its piece count
  still prints "Prijs op aanvraag" and its row says so; only older data, the product form now
  requires the count), CUSTOMER_PRICE_EXPIRED,
  CUSTOMER_PRICE_BASIS_CHANGED, VALIDITY_PAST, CUSTOMER_PRICE_ENDS_BEFORE_VALIDITY (a printed
  customer price whose end date lies before the PDF's "Geldig tot": the PDF would promise it
  longer than agreed).
- **Preflight** adds `prices` (one row per selected product while prices are on: basis,
  piecesPerUnit, unitKey, catalogueEur, customerEur, printedEur null for "op aanvraag", source
  CATALOGUE|CUSTOMER|ONE_OFF|ON_REQUEST; an empty list with prices off), `priceWarnings` and
  `recipient`. `ready` still means translations only. The studio refuses a recipient or
  one-off prices when `prices` is missing (an older backend would silently drop them), so
  that round (2026-11-06) needed the backend first. Since 2026-11-26 also `load` (the loading
  heights and the spill the PDF would count with; "Loading heights and spill per catalogue PDF"
  under Catalog / products), the same kind of signal for a chosen height or spill, but NOT the
  same release order: the spill round goes FRONTEND first, the backend 20-30 minutes later, never
  the other way (Release order under "Spill per document"); the studio holds a non-standard
  export until it sees `load`, so nothing chosen is dropped in between.
- **Renderer**: every printed amount comes from the model's `PriceBook` (`catalogPrices(product,
  amount)`); the display/piece wording is unchanged. With a recipient and prices: "Prijslijst
  voor {klant}" on the brochure cover (between the rule and the title) and under the compact
  masthead title, the recipient in the compact running header, "Uw prijs" instead of
  "Referentieprijs", the basis "Prijzen voor {klant} in EUR per stuk/per vermelde eenheid,
  exclusief btw en levering." in the overview footnote and on every compact footer, and
  "Geldig tot {datum}" with a validity. Without prices: "Samengesteld voor {klant}". Names are
  printed as typed, cut at a word past 80 characters (48 in the running header). New CATALOG
  keys, 9 languages: `catalog.pricelist.for|yourprice|basis|basisunits|validuntil`,
  `catalog.recipient.for`.
- **File name**: `enrosed-prijslijst-<slug>-<lang>.pdf` with a recipient, else
  `enrosed-brochure-<lang>.pdf` / `enrosed-catalogus-<lang>.pdf` (the studio's names). Slug
  (`Recipient.fileSlug`, the studio builds the same): NFD, marks dropped, lower case, every run
  outside a-z0-9 one dash, at most 60 characters, no dash at the ends, "klant" when empty.
- `/api/catalog/export` also produces JSON, so a refusal (404 unknown customer, a family page
  with too much text) reaches the studio's blob request as a readable body; the PDF itself is
  always sent as application/pdf.
- **Compression** (2026-11-07, Emre: "pdf compresser toggle om pdf rond 10 mb te krijgen zet dit
  standaard aan"): `?compress=` on `/api/catalog/export`, default true; the studio's "PDF verkleinen"
  sends false when it is off. `CatalogExportService.export(request, compress)` runs the out-port
  `CatalogPdfCompression` (`PdfCompressor`, PDFBox) after the render and before the journal, so the
  journal's size and SHA-256 are the PDF that leaves. Every image XObject (pages and the forms they
  draw, each once) becomes at most 1400 px on its longest side, a JPEG of quality 0.80 with its
  alpha kept as a soft mask; one that would not get smaller, a stencil or < 8 bit stays. The PDF
  renderer embeds the transparent catalogue photos losslessly at print size (PdfImageEncoder, up to
  2400 px), which made the whole range 65-70 MB: measured on his brochures of 2026-10-26/30 69.7 to
  10.4 MB (8 s) and 65.7 to 9.9 MB (6 s), no visible difference at 200 dpi. Any failure hands back the
  original PDF (logged).
- **Export journal** (`catalog/application/CatalogExportJournal`, tables `catalog_export` and
  `catalog_export_line`): every export with prices on or a recipient, written after a
  successful render in its own short transaction (a separate bean, because the render can take
  minutes and runs outside one); a failed write fails the export. It keeps who (username and
  display name) and when, the customer id with the name as printed (or only the typed name),
  layout, language, includePrices, the validity, counts (products, customer prices, one-off
  adjustments incl. "op aanvraag", op aanvraag), the file name, size and SHA-256 of the PDF, and
  one line per product in selection order (sku, name in the PDF's language, sales unit,
  printed/catalogue/customer price, source). A stored customer with prices also gets one Logboek
  entry (action `CATALOG_EXPORTED` on CUSTOMER, "Catalogus met prijzen gemaakt · 24 producten,
  3 klantprijzen, 2 eenmalig · Handelscatalogus NL", file name and validity as fields). The ERP
  says "gemaakt": it cannot know whether the PDF was sent. REST (admin):
  `GET /api/customers/{id}/catalog-exports?limit=20` (newest first, max 100) and
  `GET /api/catalog/exports/{id}` (the header fields plus `lines`). A deleted customer's
  exports stay, under the name they were made for. Since 2026-11-26 each row also keeps the
  pallet height, the kar height and the spill its figures were counted with (`pallet_height_cm`,
  `kar_height_cm`, `spill_cm`; null on older rows), in `Header` and `Detail` too.
- **Schema**: `docs/migrations/2026-11-06/customer-prices-and-catalog-exports-postgresql.sql`,
  rerunnable, new tables only, copied in the Dockerfile and listed in the migration script before
  `sales-line-price-source-postgresql.sql` (round 3b below). The three load columns of 2026-11-26:
  `docs/migrations/2026-11-26/catalog-export-load-basis-postgresql.sql`, the last line of the script.

### Klantprijzen on quotes, invoices, the portal and the website (round 3b, 2026-11-06)

Emre: "Klantprijzen moeten ook op offertes en facturen kunnen alsook DEFAULt kunnen nemen. Je moet
ook wel altijd subtiel default prijs tonen langs onze kant" and "Ingelogde klanten met andere prijs
moeten dan andere prijs zien natuurlijk."

- **One lookup, one day**: `CustomerPriceService.activeFor(customerId, products)` gives the ACTIVE
  prices (not expired, still on the product's basis) by product id, on `LocalDate.now(Europe/
  Brussels)` for every caller (Railway runs in UTC). Quotes, invoices, the portal list and the
  website all go through it; the catalogue export reads the stored rows itself (same zone).
- **Pinned, never looked up live**: a customer price becomes a line's `unitPriceEur` when the line
  is added, with `sales_order_line.pricesource` (`SalesOrderLine.priceSource`, plain varchar,
  `docs/migrations/2026-11-06/sales-line-price-source-postgresql.sql`, rerunnable `add column if not
  exists`, Dockerfile COPY and script line after the round-3 file): CUSTOMER (pinned agreed price),
  STANDARD (staff chose the catalogue price; no unit price, follows the catalogue, never pinned) or
  MANUAL (typed); null = every older line and a line on the catalogue by default. Existing lines
  never change by themselves: a sent quote, its invoice and every document past concept keep their
  prices whatever the customer price does later. `SalesPricingCalculator.unitPriceFor` knows
  nothing of customer prices; a pinned price is a manual price, so the LINE/ORDER tiers and the
  extra discount apply on top exactly as on a typed price (Emre told).
- **Where it pins** (`SalesOrderService.pinsCustomerPrices`): a regular quote or invoice with a
  customer, PRODUCT or ORDER markup, a website request or order included once staff save it (a
  product staff add gets the agreed price; the quote link offers it too). Never a credit note, a
  partner deal, CONTAINER_COST, a split part or an advance invoice. The website's own intake of a
  request (`updateWebsiteRequest`) and the customer's `updateByCustomer` never settle: their lines
  keep the prices and sources the website path gave them (below).
- **Rules** (`SalesLinePrices.settle`, on every staff save and preview, never on the customer's
  `updateByCustomer`): a new line (no stored line with its id) without a price and without a source
  gets today's agreed price as CUSTOMER; a client without the field (an older screen) keeps the
  stored source while it keeps the price, and a price it changes becomes MANUAL (or null when
  cleared); STANDARD with a price is MANUAL; MANUAL without one is null; CUSTOMER without a price
  takes today's agreed price ("Klantprijs gebruiken"), else falls back to the catalogue; CUSTOMER
  with a price stays CUSTOMER only when it is today's agreed price or the price already pinned on
  that line, otherwise it was typed over (MANUAL); that check runs on every document, so a website
  line keeps the CUSTOMER the website path gave it. An existing CUSTOMER line that arrives as
  CUSTOMER without a price (an older screen clearing the price field) goes back to the catalogue.
  A concept that changes customer re-pins every CUSTOMER line, on every document, and on a document
  that pins also every line on the catalogue by default (null source, no price), to the new
  customer's agreed price, or back to the catalogue (null, null) when they have none; STANDARD and
  typed lines stay. (The contract named only the CUSTOMER lines; the default lines go along so A ->
  B -> A gives A's prices back.) A credit note never carries a source. An unknown source is refused.
  The Logboek names a change as "Prijsbron · Product n" (klantprijs / standaardprijs / eigen prijs).
- **Also pinned**: lines a container sale at sales prices starts with (`createFromPurchaseOrder`,
  not at cost), and products a customer added through the quote link when staff adopt the proposal
  (Overnemen; kept lines keep price and source).
- **Copies keep it**: invoice from quote and slotfactuur, Overnemen, delivery weeks. A split part
  keeps CUSTOMER only. "Nieuwe kopie" is a new concept: its CUSTOMER lines take today's agreed price,
  or the catalogue once that price ended or its unit changed, and on a copy that pins its catalogue
  lines take the agreed price as a new line would (`withTodaysCustomerPrices`).
- **Staff view** (only `GET /api/sales-orders/{id}` and the single-document answers built by the
  same view, preview included; never the list, a PDF, the portal or the website): each priced line
  carries `priceSource` and two read-only figures, `standardUnitPriceEur` (what the line would cost
  on the catalogue today, `unitPriceFor` without a manual price) and `customerUnitPriceEur` (today's
  agreed price, null without one). They are filled for every line with a source, and on a live
  concept that pins (not archived: a quote is archived once invoiced) also for a line without one
  whose product has an agreed price; all three are `NON_NULL`, so a document without either answers
  byte for byte as before (`priceForStaff`, `SalesPricingCalculator.PriceHints`).
  `order.lines[].priceSource` is `NON_NULL` too.
- **Product side** (admin): `GET /api/products/{id}/customer-prices` ->
  `[{customerId, customerName, priceExclVat, validUntil, status}]` by customer name (404 for a
  gone product), for the "n klantprijzen" chip beside the sales price.
- **Quote link** (Emre's Q4): the portal's add-products list (`PortalResource.catalog`) offers the
  customer's agreed price where the quote pins (`customerPricesFor`), so an adopted line costs what
  the customer saw. The portal page itself shows the quote's own (pinned) prices as always.
- **Website**, see "Customer logins" and "Website orders" above: a logged-in customer sees and
  orders at their agreed price; anonymous visitors and customers without one keep the public list.
- **Checked live** (2026-11-06, dev build on H2 and the packaged jar on PostgreSQL 17): documents
  made before (a sent quote, an issued invoice and credit note, of a customer with agreed prices)
  answer byte for byte in the staff GET and the portal, their PDFs have the same text and pages;
  the anonymous configuration and estimate are byte for byte origin/main's, price switch on and
  off; the migration ran twice and Hibernate changed nothing on start. Not walked live: split
  parts, partner deals and advance invoices (skipped by rule only).

## Klantstatus en contactmomenten (CRM, 2026-11-07)

Emre wants the customer list to work as a small CRM: where a customer stands and what we already
did for them (mailed, called, spoken to, catalogue or sample sent).

- **Status**: `Customer.crmStatus` (`customer.crm_status`, varchar(24), plain code, no enum or
  CHECK constraint) is one of `CustomerCrmStatus` NIEUW / IN_GESPREK / ACTIEF / SLAPEND / VERLOREN.
  `POST /api/customers` takes a known status or none (= NIEUW); `PUT` takes a known status or null
  (= keep the current one); anything else is refused ("Onbekende klantstatus: X"). Existing
  customers stay null on purpose (the frontend shows "Geen status"); nothing is derived from orders.
- **Contact moments**: `Customer.touchpoints` = `[{kind, at, by}]`, one per kind, as rows of
  `customer_touchpoint` (`CustomerTouchpointEntity`, unique on customer and kind, no foreign key).
  Known kinds: GEMAILD, GEBELD, GESPROKEN, CATALOGUS_GESTUURD, STAAL_GESTUURD; any code matching
  `^[A-Z][A-Z_]{1,31}$` is stored, anything else refused ("Onbekend contactmoment: X"). The client
  sends only kinds: a new kind gets `at = now` and `by = CurrentActor.name()` (the canonical staff
  username, "systeem" outside a request), a kind the customer already has keeps its first moment,
  a kind left out loses its row; `touchpoints: null` on PUT keeps everything, `[]` clears them.
  The column keeps the username like every audit column; what a client receives as `by` is the
  display name (`CustomerService.named` via `AdminIdentityProvider.displayNameFor`, "Emre",
  "Systeem"), the same way the klantprijzen history names people.
  `CustomerAdapter.findAll` loads all customers in one query and all touchpoints in a second one
  (grouped by customer), never per customer; `findById` and `save` load the customer's own rows,
  and `save` locks the customer row (`PESSIMISTIC_WRITE`) first so two saves ticking the same
  kind at once cannot both insert it; `deleteById` removes the rows before the customer.
- **Gehanteerde prijzen** (`GET /api/customers/{id}/applied-prices[?productId=]` and `/{productId}`,
  `CustomerAppliedPriceService`): one JPQL projection over the lines (never the eager order graph),
  deleted, cancelled and credit documents left out, a quote that became an invoice counted once as
  the invoice. A line that followed the catalogue stored no price: `lastPriceExclVat` /
  `unitPriceEur` are null then (`followsCatalogue: true` on an entry), the row's "last" line is the
  newest priced line on a document past concept, and min/max skip catalogue lines. Entries carry
  `lineId` so two lines of one product on one document stay apart.
- **Compatibility**: the 20-argument `Customer` constructor stays (null status, null touchpoints =
  unknown) for `SalesMapper`, `PublicQuoteService`, `DemoDataLoader` and `LoginRequestService`;
  `withDeliveryAddress` / `withDelivery` and `fillMissingAddress` carry both fields through.
- **Logboek**: a status change logs as "Status" (Nieuw / In gesprek / Actieve klant / Slapend /
  Verloren), a change in contact moments as "Contactmomenten" with the joined Dutch labels (Gemaild,
  Gebeld, Gesproken, Catalogus gestuurd, Staal gestuurd; an unknown kind by its code), in the fixed
  order of the kinds so a reordered row never logs. The summary stays "Klant bijgewerkt".
- **Migration**: `docs/migrations/2026-11-07/customer-crm-status-touchpoints-postgresql.sql`
  (rerunnable `add column if not exists` + `create table if not exists`, no rows written), with its
  Dockerfile COPY and script line after the 2026-11-06 files. Not yet run against a live database.

## Partnerportaal (Verhoeven), 2026-11-10

Emre's partner Verhoeven (the person is Frans) gets a portal of its own: a login `verhoeven`
with a simple tile screen to report what sold at the auction ("de klok") or directly from his
site and what he bought back on the clock. Staff invoice those meldingen ("Veilingverkopen")
whenever they want. Package `be.enrosed.partnerportal` (domain / application / adapter in+out).
This section grows per build stage; it holds what is built so far.

### Authentication (stage 1)
- **One header for both kinds**: the partner signs in with the same HTTP Basic header as staff,
  first `verhoeven:<password>` on `POST /api/auth/session`, then `verhoeven:epp1_...` on every
  call. The frontend's `Auth.login` therefore works unchanged.
- **`PartnerIdentityProvider`** (`adapter/in/security`) implements
  `IdentityProvider<UsernamePasswordAuthenticationRequest>` with `priority()` 1100. The verified
  default (and the staff provider's) is 1001 = SYSTEM_FIRST+1; Quarkus runs providers by
  descending priority, a null item passes to the next provider and any failure ends the whole
  authentication. Its steps, in this order:
  1. Canonicalise the username (`ActorRef.canonicalUsername`: trimmed, lower case, so iOS's
     "Verhoeven" works). A configured staff name (`AdminIdentityProvider.isStaffUsername`, parsed
     once) returns `Uni.createFrom().nullItem()` synchronously: no worker thread, no database.
     Staff sign-in is byte for byte what it was.
  2. Anything else runs on a worker thread (`context.runBlocking`) in
     `PartnerAuthenticator`, each step in `QuarkusTransaction.requiringNew()`: no `partner_login`
     row returns null, so the staff provider fails as it always did for an unknown name.
  3. An existing login: inactive, customer gone or no longer `partner`, wrong password or key,
     a database error: every problem becomes `AuthenticationFailedException` (401), never a 500.
     A credential starting with `epp1_` is looked up by SHA-256 in
     `partner_session` of that login (not expired; `last_seen_at` written at most every 15
     minutes) and gives `partnerAuth=SESSION`. Otherwise it is a password: first
     `PublicFormRateLimiter.checkKey(PARTNER_LOGIN, "USERNAME_IP", username|network, 20)` (20 per
     15 minutes per network, `ClientIdentityResolver` on the request's RoutingContext, the
     website forms' rule) and `checkKey(PARTNER_LOGIN, "USERNAME", username, 100)` over all
     networks, only on this path and only for an existing partner name, then bcrypt outside any
     transaction; `last_login_at` is written; `partnerAuth=PASSWORD`. Every password attempt
     counts, right or wrong, so a stranger who knows the name only exhausts the bucket of their
     own network (or needs many networks for the shared 100). A password that was not checked
     (limit reached, no bcrypt slot within 2 s) is `PartnerSignInUnavailableException`: 429 or
     503 with Retry-After and a Dutch message through `PartnerSignInUnavailableMapper` (Quarkus
     hands a non-AuthenticationException failure of an identity provider to the REST exception
     mappers), never a 401 that would tell Frans his password is wrong.
- **Identity**: principal = the stored username, role `partner` only, attributes
  `displayName` (the login's name, "Frans"), `partnerCustomerId`, `partnerLoginId`,
  `partnerAuth`, `partnerSessionId` (session path only). Names in `shared.security.PartnerIdentity`.
  `CurrentActor` therefore names Frans in the activity log for free.
- **`AuthResource`**: `/me` and `/session` allow `admin` and `partner`. A staff answer is the old
  code path untouched. A partner answer has the same shape with `roles:["partner"]` and
  `phone:null` and never calls `StaffContactService` (which 404s for non-staff). Partner
  `/session` only on the password path (a session key gets 403 "Meld opnieuw aan met je
  wachtwoord", so a leaked key cannot extend itself); it goes through the `PartnerSessionIssuer`
  port, so `shared.security` does not depend on the portal.
- **Sessions** (`PartnerSessionService`): `epp1_` + 32 random bytes base64url (48 characters),
  only the SHA-256 hex stored, TTL `enrosed.partner.session-ttl-days` (default 90, 1..365, env
  `ENROSED_PARTNER_SESSION_TTL_DAYS`, nothing to set on Railway), at most 5 per login (the oldest
  go). Unlike staff `enr1.` keys each session is revocable. `POST /api/partner-portal/logout`
  deletes the session the key belongs to (204). All sessions of a login go on a new password, a
  changed username, deactivation, and when `CustomerService.update` turns the customer's partner
  flag off (`CustomerPartnerListener`, implemented by `PartnerPortalCustomerPartnerListener`).
  A sign-in that checked a password a reset replaced while it ran gets no session: the password
  identity carries `partnerPasswordStamp` (SHA-256 of the hash it was checked against) and
  `issue` compares it with the login's hash under the partner lock that the login write also
  takes (401 otherwise); a session issued before the reset commits is deleted by it.
  `last_login_at` is written by a one-column UPDATE, so it can never write an old hash back.
- **Passwords** (staff type them in Instellingen › Partnerportaal; the owner's choice, unlike the
  website logins where staff never see one): 10..72 characters, printable ASCII 0x20-0x7E only
  ("Gebruik letters zonder accenten, cijfers en leestekens": the browser builds the Basic header
  with `btoa`), bcrypt cost 12 behind a semaphore of two (`PartnerPasswords`), never returned or
  logged.
- **Deletion**: `PartnerPortalCustomerDeletionListener` refuses "Deze klant heeft veilingverkopen"
  when any melding exists, else deletes the login, its sessions and the settings row.
- **Public resources**: a partner Basic header is now valid, so a `@PermitAll` resource called with
  it runs as that partner; none of them reads `SecurityIdentity`, so it sees what an anonymous
  visitor sees.

### Data model
Migration `docs/migrations/2026-11-10/partner-portal-postgresql.sql` (registered last in the
Dockerfile COPY list and `scripts/run-postgresql-schema-migrations.sh`), six tables, every
column named in its entity, non-id columns nullable, no foreign keys, kinds as plain varchar,
named constraints identical in `@Table` and the migration:
- `partner_login` (unique customer_id, unique lower-case username), `partner_session` (unique
  token_hash, index login_id), `partner_portal_settings` (PK customer_id; null percents read as
  4.50 / 5.50, null location as MAIN; the row is also the partner lock, taken with
  `PartnerPortalRepositories.Settings.lockOrCreate`, which creates it in its own transaction when
  missing and then locks it FOR UPDATE in the caller's).
- `partner_sale_report` (the melding VV-<id>; unique (customer_id, client_ref)),
  `partner_sale_report_line` (one row per part: entry_no, SALE|BUYBACK, purchase_order_id null =
  own stock, money 19,2, unit prices 19,4, mirrors_line_id, stock_movement_id, invoice_id),
  `partner_sale_invoice_part` (append-only: which part went on which document; a document with
  rows here is report-backed).
- **Open-part rule**, written once in `PartnerOpenParts`: a part is open when its melding is not
  voided and it was never invoiced, or its document is gone, trashed, or GEANNULEERD / AFGEWEZEN /
  VERLOPEN (a concept still holds its parts). Everything that asks "open?" uses this class.

### Endpoints so far
- Partner, `@RolesAllowed("partner")` (`PartnerPortalResource`, the customer id only from the
  identity): `GET /api/partner-portal/overview` (partner, costs that apply, the first staff
  contact with a phone, `stock` = active products with quantity > 0 at the settings location in
  sales units, sorted by family then name, `recentSales` = products of this partner's non-voided
  sale parts sold in the last 60 days, `reports` = 10 newest, `serverDate`); `GET /reports?before=&
  limit=` (newest first, limit 1..100, `more`); `GET /products/{id}/photo?size=small|medium&v=`
  (404 unless the product is in this partner's current stock or meldingen, or since round 2 on a
  container he may see); `POST /logout`. Never a price, cost, amount, supplier or free text of
  Enrosed's; since round 2 container identity and logistics are allowed, only in
  `PartnerContainerViews` (see "Containers for the partner (round 2)").
- PartnerReport (`PartnerReportReader`): parts merged back per entry (sale and buyback), totals
  (sale gross, commission, transport, extra, sale net, buyback = terugkoopkost, net = sale net -
  buyback), status OPEN / PARTLY_INVOICED / INVOICED / VOIDED from the open-part rule, `canUndo` =
  OPEN and no buyback of another live melding mirrors one of its sale parts. Rows of another
  line_type are ignored.
- Photos: `catalog.application.SalesPhotoService` ports the frontend's `salesPhoto` rule (website
  lead, else the inherited family photo, else the first). An inherited photo is streamed from the
  family's stored small rendition for `small` (no decode) and rendered from its large file for
  `medium`; an own photo goes through `PhotoDeliveryService.render`. `photoVersion` = 16 hex of a
  SHA-256 over photo id, storage key and size, so another lead or file changes the URL; ETag =
  version + size, `If-None-Match` answers 304 without decoding, `Cache-Control: private,
  max-age=86400`.
- Staff, `@RolesAllowed("admin")` (`PartnerPortalAdminResource`): `GET /api/partner-portal-admin`
  (partner customers plus any customer that still has a login, `partner:false` then; per row the
  login without any secret, the stored settings with the defaults beside them and the applying
  location name, and `unshippedSettlements` = issued partner settlements of this partner (status
  UITGEREIKT / VERZONDEN / BEKEKEN / BETAALD, `goodsShippedAt` null) that are not report-backed);
  `PUT /{customerId}/login` `{username, displayName, password|null, active}` (username
  `[a-z0-9._-]{3,64}` after lower-casing, unique, never a staff name; a first login needs a
  password; a customer that is no partner can only have its login switched off);
  `PUT /{customerId}/settings` `{auctionCommissionPct|null, auctionTransportPct|null,
  locationId|null}` (0..50, null = default; an active existing location). Activity
  `PARTNER_LOGIN` CREATED/UPDATED ("Login aangemaakt · Wachtwoord ingesteld", "Gedeactiveerd",
  never the secret) and `PARTNER_PORTAL_SETTINGS` UPDATED; both, and `PARTNER_SALE_REPORT`, count
  under SALES in `ActivityCategory`.


### Meldingen: money, stock, withdrawal (stage 2)
- **Money** (`PartnerSaleMoney`, the only place it is computed; the frontend's `partner-money.ts`
  does the same in cents): sale gross = the typed total (2 dp), else round2(quantity x average at
  4 dp); stored unit price = total / quantity at 4 dp. Commission and transport = round2(gross x
  pct / 100) per entry with the melding's snapshotted percents (the partner's settings on
  AUCTION, 0 on DIRECT). Extra kost PCT (0..100, 4 dp) per entry the same way; AMOUNT (2 dp, the
  whole melding) spread over the sale entries by gross with `PartnerSettlementLedger.allocate`
  (320 + 61 with 12.50 gives 10.50 / 2.00). net = gross - costs; an entry with net < 0 is
  refused ("De kosten zijn hoger dan de opbrengst"). A buyback has only its gross (terugkoopkost),
  net = -gross. An entry split over sources: quantity split, then gross and each cost allocated by
  quantity (residual on the last part), each part's net = its gross - its costs.
- **Locks**, every create and withdrawal, one transaction, this order: the partner row
  (`Settings.lockOrCreate`), every container of the partner ascending
  (`PurchaseOrderService.lockForPartnerSettlement`), the products ascending
  (`StockService.lockProduct`). Open parts, the ledger and the batches are read after them.
  `client_ref` (unique per customer): the partner lock makes a retry wait and find the melding
  (200, nothing booked twice); a unique violation is answered the same way from a new transaction.
- **Allocation of a sale** (`PartnerSaleReportService.planSale`, `PartnerContainerCapacity`):
  refused beyond the level at the partner's location ("Er liggen nog maar n stuks van X. Bel
  Enrosed (tel) om de voorraad bij te werken."; staff get "... op Magazijn. Werk eerst de voorraad
  bij."). Candidates: this partner's containers with `isStockBooked()`, received at the location
  (receivingLocationId = it, or null when it is MAIN), oldest `receivedOn` first. Capacity(C,P) =
  max(0, min(ledger remaining - historicShipped - openNet, PARTNER batch pieces of C / unit
  pieces)); historicShipped = max(0, shipped historical advance pieces - the quantity of every
  live or shipped non report-backed settlement, concepts and unshipped ones included): the ledger
  remaining already holds those settlements back and they reuse the historical pieces when they
  ship (the shipGoods rule), so counting only shipped ones took the pieces off twice until the
  settlement shipped; openNet = open sale - open buyback quantity of parts on
  (C,P); the batch term only while batches run. The rest is an own part; with batches its size is
  capped at the own batch pieces (plus pieces no batch covers), beyond that "n stuks van X zijn al
  afgerekend maar nog niet afgeboekt; Enrosed boekt die eerst af.".
- **Own cost** of an own part (`unit_cost_eur`, per sales unit, 4 dp) = external cost without the
  Enrosed kost: with batches the value of its takes (`unitCostExclEnrosedEur`; a take from a batch
  that only knows its full cost loses the Enrosed kost `ProductCostHistoryService.enrosedParts`
  explains in it; pieces without a batch cost at the card), without batches the card's
  landedCostEur minus that Enrosed part. Unknown -> 0. Pieces with no known cost beside known ones
  (no batch cost and no card) count at the average of the known ones and the part gets
  `unit_cost_estimated` = true, so the Factureren preview warns "Kostprijs deels geschat voor X";
  an own buyback copies the flag of the part it mirrors. Container parts have no unit cost.
- **Allocation of a buyback**: mirrors sale parts of the product: this melding's (the last-filled
  part first, so 100 sold with 1 back reads as 99 sold), then the partner's other open sale parts
  newest first (sold_on, melding, part), then invoiced ones; each at most its quantity minus what
  live buybacks already mirror. Each piece becomes a BUYBACK part on the mirrored part's source
  with `mirrors_line_id`; an own buyback keeps the mirrored unit cost. Except on a container
  settled through for that product (`PartnerContainerCapacity.settled`: ledger remaining -
  historicShipped <= 0, e.g. after its slotfactuur): no settlement line can come there any more,
  so the buyback goes on own stock (purchaseOrderId null, still mirroring the container part) at
  what the container's settlements charged per sales unit (settled cost / settled quantity), and
  its pieces come in as own stock at the container's cost (`StockBatchContext.partnerTakeOver`:
  an own COUNT batch "Teruggekocht na afrekening PO-..." with the container batch's cost fields,
  never into the container's batch). The own invoice credits it like any own buyback (v = -c +
  (c - k) x share, c the taken-over cost, k the terugkoopkost); a resale of that piece from own
  stock costs the same c, so together they come to (resale net - k) x share, the same money as
  netting both on the container.
  Nothing to mirror: "Meld
  eerst de verkoop op de veiling; een terugkoop hoort bij een gemelde verkoop.". Only on AUCTION.
- **Stock lines**: `StockMovement.Kind.PARTNER_SALE` ("Verkocht via partner", negative) and
  `PARTNER_BUYBACK` ("Teruggekocht door partner", positive), one per part, written by
  `StockService.partnerMove` only: product lock, never below zero at the location, reference
  "Veilingverkoop VV-n" / "Terugkoop VV-n" / "Ingetrokken: VV-n", purchaseOrderId = the part's
  container (null = own), sourceSoldAt = sold_on (StockRoll dates them by it, review when booked
  across the closing like TICA), actor = whoever is signed in. They cannot be deleted
  (`PanacheStockLedger.delete`, movement DTO `deletable` false); a product with them can neither
  be deleted nor change its stock basis. **Fix-forward**: an older build cannot read these kinds
  (`Kind.valueOf`), so once a melding exists the backend is never rolled back.
- **Batches**: a sale take is pinned to its container (own parts plain FIFO). Pieces coming back
  (a buyback, or the withdrawal of a sale) go through `StockBatchService.onPartnerReturn`: into
  the open takes of the mirrored sale part's movement and of the withdrawals of earlier buybacks
  of it (their REVERSAL rows), most recently consumed first, then those movements' unassigned
  takes. A part booked before the batch start has no takes: the start wrote what meldingen took
  out of a container into that container's BACKFILL take, so a container part (the movement's
  purchaseOrderId) re-opens its container's BACKFILL take next and its pieces stay the
  container's. Then the credit-return restore, for an own part only into own batches; never
  `onAdd` (that would make an own Telling batch). The
  batch view counts PARTNER_SALE as sold. `/api/stock-batches/check` stays empty after every
  operation. With batches off every hook is a no-op. The batch start (backfill) counts what
  meldingen took out of a partner container (`StockService.partnerReportedOut`, net of buybacks
  and withdrawals, by movement time) as having left it.
- **Withdrawal** (`withdraw`; partner `DELETE /api/partner-portal/reports/{id}` "Ongedaan maken",
  staff `DELETE /api/partner-sales/reports/{id}?reason=` "Intrekken"): only while every part is
  open; refused while a buyback of another live melding mirrors one of its sales ("Trek eerst de
  terugkoop in (VV-n)"). Checked on the net effect: per product the shelf must hold what the
  buybacks take back beyond the melding's own sales, per container the capacity must hold what its
  buybacks claim beyond its sales ("... zijn al opnieuw als verkocht gemeld; trek eerst die melding
  in"). Buyback parts are reversed first (a take pinned to their container), then sale parts (back
  into their takes); each reversal writes a REVERSAL row (mirrors_line_id = the part, its
  stock_movement_id, no money; never read as a part). A withdrawn melding stays as it is.

### Staff endpoints and the bell (stage 2)
- `PartnerSalesResource` `/api/partner-sales` (admin): `GET ?customerId=&status=OPEN|INVOICED|ALL&
  before=&limit=` (newest first, 1..200, default 100 and ALL; OPEN = OPEN + PARTLY_INVOICED,
  INVOICED = INVOICED + PARTLY_INVOICED) with `totals` {openReports, openSaleQuantity, openNetEur};
  `GET /summary` (no ledger work: the open parts in one query, `PartnerOpenParts.releasing` for the
  invoices they point at); `GET /analytics?from=&to=` (by sold_on, no cap, one row per live
  melding and one per melding x product, `open` = not fully invoiced; additive `openSaleQuantity` /
  `openNetEur` per row = only the parts still open by the open-part rule, the same figure the
  summary, home card and bell count, so a partly invoiced melding is "nog te factureren" for its
  open parts only); `GET /reports/{id}`;
  `POST /reports {customerId, ...}` (a melding staff enter for the partner: login_id null, the
  actor is the staff member); `DELETE /reports/{id}?reason=`. StaffReport = PartnerReport +
  customer, createdBy, voidedAt/By/Reason and `parts` per source (containerName null = Eigen
  voorraad, invoice id/number from the open-part rule's holder).
- `NotificationService.Kind.PARTNER_VERKOOP` from `PartnerSaleNotifications` (behind the
  `sales.application.PartnerSaleNotificationFeed` port, injected as `Instance`, failures never
  break the feed): one item per live melding of the last 14 days, actionNeeded false, **orderId
  null** (older screens would open /sales/<id>), orderNumber VV-n, title "Veiling verkocht" /
  "Direct verkocht" / "Teruggekocht op de klok", detail "100 stuks · gem. € 3,20 · netto € 277,50"
  (several products "n stuks · n producten · netto € y"), url "/veilingverkopen?melding=n",
  notificationId "partner-sale:n", additive `open` (JSON only on this kind).
- Push `PartnerSalePushNotifier` (after commit, REQUIRES_NEW, errors swallowed): kind
  "partner-sale", "Veilingverkoop gemeld", "n stuks · Veiling|Direct|Terugkoop", the url above;
  a staff entry skips that staff member's own phones. Activity `PARTNER_SALE_REPORT` CREATED /
  VOIDED.

### Factureren (stage 3)
- **Endpoints** (`PartnerSalesResource`, admin): `POST /api/partner-sales/invoice-preview
  {customerId, reportIds|null, until|null}` (null reportIds = every melding of the partner with an
  open part, sold on or before `until`) and `POST /api/partner-sales/invoice {customerId,
  reportIds}` (the preview's reportIds; parts of other meldingen are never taken). Preview:
  `groups` [{source CONTAINER|OWN, purchaseOrderId, containerName, lines [{productId, name,
  variant, soldQuantity, buybackQuantity, quantity, saleNetEur, buybackEur, proceedsEur, costEur,
  valueEur}], valueEur, advanceEur, balanceEur, finalSettlement, blocked, warnings}], `skipped`
  [{productId, name, source, purchaseOrderId, reason}], `reportIds`, `profitSharePct` (the
  customer's). Invoice: `{invoices [{id, number, source, purchaseOrderId}], blocked
  [{purchaseOrderId, message}], skipped}`. Code: `PartnerSaleInvoicing`.
- **Per source and product** over the open parts: S sold, N sale net, B bought back, K buyback
  gross; quantity q = S - B, proceeds p = N - K. q > 0: a line at max(p, 0). q = 0 (a buyback and a
  resale cancel out in pieces): its p moves onto the source's largest line (largest proceeds, then
  quantity, then lowest product id; the value is linear in the proceeds); a line with p < 0 lacks
  -p, taken from the largest lines down to 0 each. When the source's total stays below 0 the
  products that pull it down are skipped ("Terugkoopkost groter dan de netto opbrengst"); q < 0 is
  skipped ("Terugkoop groter dan verkoop: wacht op een volgende verkoop"); q = 0 without any line
  in the source is skipped ("Wacht op een volgende verkoop van dit product"). Skipped parts stay
  open. Every part of an included product (lines and absorbed ones) is linked.
- **Container source** = `SalesOrderService.createAuctionSettlementFromReports` (customer = the
  partner, the container, share / cost share / final null so the server derives them, one
  `AuctionLine(productId, q, proceeds)` per line, internal note "Veilingverkopen dd/mm/jjjj -
  dd/mm/jjjj · n meldingen"; round 2: the compact note and the figure snapshot of stage 3). The arithmetic of createAuctionSettlement (cost share of what
  remains, our value, advance credit, final, true-up, snapshot, extra lines) is one method,
  `planAuctionSettlement`, which returns an `AuctionSettlementPlan`; the preview reads the same
  plan through `previewAuctionSettlementFromReports` (no lock, nothing written, in a transaction
  of its own so its refusal becomes `blocked` and touches nothing else). The Factureren entry
  point uses the plain ledger remaining (its own parts are the open ones).
- **Own source** = `SalesOrderService.createPartnerSalesInvoice`: one CONCEPT FACTUUR to the
  partner, purpose STANDARD, channel PARTNER, the normal invoice series, CONTAINER_COST at markup 0
  (exact quantities, no tiers, no customer prices, no stock cost stamp), freight AANGEVULD + FIXED
  0, PALLETS without pallets, the customer's VAT. Per product c = round2(sum of sale unit_cost x
  qty - buyback unit_cost x qty), v = c + round2((p - c) x share / 100) with share =
  `Customer.partnerSharePctOrDefault()`. q > 0 and v / q > 0 at 4 dp: a line at v / q (unit cost
  c / q); otherwise (v <= 0, q = 0) an extra line "<product>: n stuks, onze waarde € v", counted in
  pieces with the product's own noun since round 2 ("36 rozen" for 3 displays; container-cost
  pricing would replace a price of 0 by the card cost). "Afronding veilingverkopen" closes the cent
  gap: the invoice excl. VAT is exactly the sum of v. A sale part with unit cost 0 warns "Geen
  kostprijs bekend voor <product>". Notes in the settlement style (per product n stuks, netto,
  kost, resultaat, onze waarde); round 2: the compact note of stage 3, the per-product detail internal.
- **Transactions**: the invoice run is not transactional. Every source runs in
  `QuarkusTransaction.requiringNew()` with the section 3 locks (partner row, the partner's
  containers ascending, the products ascending), reads its parts again after them (still open,
  not withdrawn, of the chosen meldingen), makes the document and links the parts: `invoice_id`,
  `invoiced_at` and one append-only `partner_sale_invoice_part` row each. A refusal (e.g.
  `requireReadyForSettlement`) blocks that source only; an unexpected error too ("Dit deel kon
  niet gefactureerd worden; probeer opnieuw", logged). The created document's own activity line
  ("Deelfactuur partnercontainer X uit veilingverkopen aangemaakt" / "Factuur uit veilingverkopen
  (eigen voorraad) aangemaakt") is the activity per invoice.
- **Open again**: trashing a concept from Factureren (or a GEANNULEERD / AFGEWEZEN / VERLOPEN
  document) reopens its parts by the open-part rule; the next run links them to a new document.
- **The container's partner is fixed while meldingen are open**: `PurchaseOrderService.setPartner`
  (and so `adoptPartner`) refuses another partner or none while any open part sits on the
  container (`PartnerReportBacking.openReported`): "Er staan nog veilingverkopen op deze
  container; factureer of trek die eerst in". Factureren and its preview refuse a container source
  that is no longer the partner's before anything else (lock, adoption, default share): "Deze
  container hoort niet (meer) bij deze partner; koppel hem opnieuw of trek de meldingen in".

### Report-backed documents (stage 3)
- A document with rows in `partner_sale_invoice_part` is **report-backed**: its pieces left stock
  through the meldingen' own stock lines. Sales reads this through the port
  `sales.application.PartnerReportBacking` (implemented by `PartnerReportBackingService`, injected
  as `Instance`; absent = nothing is report-backed): `reportBacked(ids)`, `bookedQuantities(docs)`
  (per product on the lines: sale minus buyback parts, between 0 and the line quantity; one query
  for a whole list, by id up to 200 documents, else the whole aggregated table), `lastMovementAt`,
  `openReported(container)`.
- **No double stock-out, no nagging**: `issueInvoice` and `markInvoiceSent` stamp `goodsShippedAt`
  in the same transaction when every product line is covered by what its meldingen booked (time =
  the newest stock line of its parts; event and activity "Voorraad al afgeboekt via
  veilingverkopen"); no stock is booked, no stock cost stamped. `shipGoods` refuses such a document
  ("De voorraad van deze factuur is al afgeboekt via veilingverkopen"); a partly covered one (not
  possible while frozen) books only the rest. `shipGoods`' `settledShipments` (the historical
  advance rule) leaves report-backed settlements out.
- **Frozen**: a report-backed concept cannot change its lines, extras, customer, country, extra
  discount, markup mode or freight (`update`, `requireFreightEditable`), cannot become a partner
  document (`setPartnerDeal`), be copied (`duplicate`), split (`SalesSplits`), have goods returned
  on a credit note of it (`returnGoods`), or come back from the trash (`DeletedItemsService`:
  "Dit concept kwam uit Veilingverkopen. Factureer opnieuw via Veilingverkopen."; the rows survive
  the trash, so this holds even after its parts went on a new document). Settlements keep their
  own snapshot freeze and messages.
- **Minimum order value**: never for a report-backed document, in `validateInvoiceForSend` and in
  the calculator (`SalesPricingCalculator.Context.minimumExempt`, filled for an own-stock
  Veilingverkopen invoice only: an invoice, CONTAINER_COST, channel PARTNER, no partner deal, then
  the lookup), so `priced.validation.meetsMinimum` is true and `minOrderValue` 0.
- **OrderView** (single and list `GET /api/sales-orders`): additive `reportBookedQuantities`
  ({productId: qty}, null when not report-backed) and `reportBacked`.
- **Manual settlements cannot double-sell**: `createAuctionSettlement` (the sheet, not Factureren)
  limits each line to remaining - what open meldingen of the container claim ("<product>: n stuks
  staan nog open in Veilingverkopen; factureer die via Veilingverkopen") and refuses a slotfactuur
  while any is open ("Er staan nog n stuks open in Veilingverkopen; maak een deelafrekening en
  factureer de rest via Veilingverkopen (dat wordt de slotfactuur)"): the final test stays "takes
  everything the ledger has left", so the Veilingverkopen invoice of the last pieces becomes the
  slotfactuur by itself and a container never gets two. A manual slotfactuur (asked or derived) is
  also refused while any open part sits on the container, a buyback waiting for a resale included
  ("Er staat nog een terugkoop van deze container open ..."). Factureren likewise never makes a
  slotfactuur that leaves an open part of its container behind (a skipped buyback, or a melding
  outside the chosen ones): that group is blocked "Dit wordt de slotfactuur van deze container,
  maar VV-n heeft er nog een open deel; factureer dat mee of wacht op een volgende verkoop". `GET
  /api/purchase-orders/{id}/partner-settlement-availability` carries per line
  `openReportedQuantity` (sale - buyback, at least 0) and `openReportedNetEur`
  (`partnerSettlementAvailabilityWithReports`); `PartnerFinancingService.Summary` carries
  `openReportedQuantity` (the sum).
- **Year-end and the batch start**: report-backed documents are left out of
  `ClosingSeparations.invoices` (candidates and older) and of `StockCountService.documents`.
  `ClosingSeparations.partnerShipped(container, sales, cutoff, reportBacked, reportedOut)` =
  max(shipped advances, shipped non-report-backed settlements) + the net sales units the
  meldingen' stock lines of the container took out, never below 0. The closing
  (`StockClosingService.partnerLot`) counts such a line by the roll's answer for it
  (`ClosingSeparations.happenedBefore`, the same reading as `alreadyOut`) and a line the roll does
  not list by booking time before the cut-off (`ClosingSeparations.partnerReportedOut`); the batch
  start counts them by booking time before the run (`StockService.partnerReportedOut`).

### Round 2 at a glance (2026-11-12)
Emre's round 2 (`design/BRIEF-R2.md`, contract `CONTRACT-R2.md` with its binding v2 part). Where each
piece lives (details in the stage subsections below):
- **Count units** (stage 1): the partner counts per stuk / display / omdoos (`PartnerCountUnits`, staff
  defaults in `partner_product_unit`, `GET/PUT /api/partner-portal-admin/{customerId}/units`); stock,
  parts and settlements stay in sales units; the price is per piece.
- **Money** (stage 1): up to 5 extra cost lines with a description (`partner_sale_report_cost`); a
  buyback carries the melding's commission and transport (`net = -(gross + commission + transport)`,
  every reader takes `-net` as the terugkoopkost).
- **Bewerken / Bevestigen** (stage 2): one PUT per audience with `expectedToken`, a money-only and a
  rebook path, archive rows for the audit trail; staff confirm in bulk with tokens; every write takes
  the partner lock first.
- **Buyer and partner-made customers** (stage 2): `GET/POST /api/partner-portal/customers`,
  `partner_customer_link`, PARTNER_KLANT, `partnerOrigin` on `/api/customers`, "Nagekeken".
- **Containers for the partner** (containers lane, contract §5 + v2-F): `GET
  /api/partner-portal/containers` lists every purchase order except CONCEPT and trashed ones (archived
  and old received ones too) with identity and logistics only, from allowlist records
  (`PartnerContainerViews`, built by `PartnerContainerReader`; never PurchaseOrder / Product /
  LandedCost serialized): name = the PO number (the alias is free text and never sent), `own`, status
  words Besteld / Onderweg / Binnenkort / Aangekomen, dates, ports, `locationName` only for an own
  container or one unloaded at MAIN, per line quantity / pieces / cartons / m³ / pallets / kg, product
  specs and photos. Never a price, cost, freight, duty, payment, amount, supplier, note or partner
  percent. One predicate (`PartnerContainerReader.VISIBLE`, status != CONCEPT) serves the list and the
  photo guard. Full field list: "Containers for the partner (round 2)".
- **Factureren, figures, notes, breakdown, list filters, summary** (stage 3): confirmed meldingen only;
  one set of figures per document (preview = `partner_sale_invoice_figure` = Documentnotitie = margin
  popup); `GET /api/partner-sales/documents/{salesOrderId}/breakdown`; the staff list by state, channel,
  period and buyer with `filteredTotals`; the summary's confirmed figures.

### Round 2, stage 1 (2026-11-12): schema, count units, money, shapes, flags
Emre's round 2 (`design/BRIEF-R2.md`; contract `CONTRACT-R2.md`, its v2 part binding). This stage
built the backend base; edit/confirm endpoints, the buyer search and creation, the containers view,
the Factureren figures and notes come in later stages on top of it.
- **One migration** `docs/migrations/2026-11-12/partner-portal-r2-postgresql.sql` (registered after
  the round-1 file in the Dockerfile and `scripts/run-postgresql-schema-migrations.sh`), additive
  and nullable, no backfill: `partner_sale_report` + `confirmed_at/by/by_name`, `updated_at/by/
  by_name`, `revision_of` (index `idx_partner_sale_report_revision_of`), `buyer_customer_id` (index
  `idx_partner_sale_report_buyer`); `partner_sale_report_line` + `entered_unit`, `entered_count`,
  `piece_price_eur` (19,4), `entered_pieces_per_unit`; new tables `partner_sale_report_cost`
  (`cost_mode` / `cost_value`: H2 reserves VALUE), `partner_product_unit` (unique
  `uq_partner_product_unit` (customer_id, product_id)), `partner_customer_link` (unique
  `uq_partner_customer_link` (partner_customer_id, customer_id), index on customer_id),
  `partner_sale_invoice_figure` (index on sales_order_id). Entities and repositories exist for all
  (`PartnerPortalRepositories.Costs / ProductUnits / CustomerLinks / InvoiceFigures`). Checked on
  PostgreSQL 17: the prod jar with `DB_SCHEMA_STRATEGY=validate` boots on the migrated schema.
- **Archive rows** (`revision_of` set; an edit that rebooks moves the old lines and cost rows there,
  voided "Gewijzigd"): every list query filters `revisionOf is null` in SQL (partner page,
  overview, staff list, summary, analytics, bell, Factureren selection, line queries joined to the
  report). Staff read one by id (`StaffReport.revisionOf`); the partner gets 404; withdrawing one
  answers "Dit is een oude versie".
- **Count units** (`partnerportal/domain/PartnerCountUnits`, pure; the frontend mirrors it):
  STUK (the piece noun from `UnitNames` via `packaging.unitKey()`, 1 piece), VERPAKKING ("display",
  `unitPieces()`, only for a DISPLAY packaging with >= 2 pieces, either basis), OMDOOS
  (`knownPiecesPerCarton x piecesPerSalesUnit`, only when the carton content is known and > 1);
  smallest first. piecesPerSalesUnit = `unitPieces()` on a DISPLAY basis, else 1. Sales units =
  count x pieces / piecesPerSalesUnit, refused when not whole ("Een display telt 12 rozen: meld 12,
  24, 36 … rozen of tel per display."). Stock, parts, movements and settlements stay in sales units.
  Tiles (`ProductTile`, `StockTile`, `RecentSaleTile`, and every melding `Entry`) carry `salesUnit`,
  `piecesPerSalesUnit`, `pieceOne/pieceOther`, `countUnits [{unit, one, other, pieces}]` and
  `defaultUnit` (the partner's `partner_product_unit` row when the product still offers it, else
  STUK; `PartnerProductTiles.load(customerId)` / `Catalog.tile(productId, customerId)`), and since
  review round 2 `categoryId`, `categoryName`, `categoryOrder` (the product's category and its place
  in Enrosed's own order: position, then name, 0 first; null without one; `PartnerPortalQueries.
  categoryNamesInOrder`), so the portal groups Voorraad and the Melden picker by category without the
  containers answer. `Catalog.order()` sorts category first (none last), then family, name, variant:
  the overview stock and the containers' products; recentSales stays newest first. Staff:
  `GET /api/partner-portal-admin/{customerId}/units` -> the stored rows `[{productId, unit}]`;
  `PUT` `{changes: [{productId, unit|null}]}` partial (null or STUK removes the row; a unit the
  product does not offer is refused, the whole request then changes nothing), under the partner lock.
- **Requests**: a part is round 1 (`quantity` + `unitPriceEur` | `totalEur`) or round 2
  (`enteredUnit`, `enteredCount`, `piecePriceEur`); mixing both in one part is 400. The server
  converts once the product is locked: unit price per sales unit = round4(piece price) x
  piecesPerSalesUnit, gross = round2(quantity x unit price); entered_* are stored per side (sale
  rows and buyback rows each their own) with the unit's pieces as snapshot. The melding takes
  `extraCosts [{description (<= 80, control characters out), mode AMOUNT|PCT, value}]` (0..5;
  `extraCost` beside it is 400; a round-1 `extraCost` is one line without description) and
  `buyerCustomerId` (DIRECT only; after the partner lock: an existing customer, no partner, not
  this partner, else "Onbekende klant"; required only on an `apiVersion` 2 partner request: "Kies de
  klant of voeg er een toe"). `apiVersion` and `expectedToken` (for the edit stage) are read.
  New meldingen no longer write `extra_cost_mode/value` (round-1 rows keep theirs).
- **Money** (`PartnerSaleMoney`, identical to the frontend's to the cent): per sale entry extra =
  the PCT lines each round2(gross x pct / 100) + the entry's share of the AMOUNT lines' sum, that sum
  allocated once by gross (`PartnerSettlementLedger.allocate`). A buyback carries the melding's
  commission and transport: round2(gross x pct / 100) each, net = -(gross + commission +
  transport); `splitBuyback` allocates gross, commission and transport by quantity and derives
  each part's net the same way. **Every reader of a buyback reads its cost as -net**
  (`PartnerSaleMoney.buybackCost`): the report totals, `PartnerSaleInvoicing.ProductSum`, the
  bell, analytics, the activity summary. Round-1 buybacks have no costs, so -net = gross.
- **Views**: `Overview`, `StaffPage` and `Summary` answer `apiVersion: 2`. PartnerReport and
  StaffReport add `editToken` (= coalesce(updated_at, created_at) as ISO instant; new rows are
  written at micro precision so the token reads back equal), `updatedAt`, `updatedByName`,
  `extraCosts [{description, mode, value, amountEur}]`, `buyer {customerId, company, city}` ("Klant
  verwijderd" when gone), `confirmed` (confirmed_at set or a live document holds a part),
  `confirmedAt`, `confirmedByName`, `canEdit`. Per side of an entry `enteredUnit, enteredCount,
  piecePriceEur, enteredPiecesPerUnit, pieces` (round-1 rows, or a count that no longer matches the
  booked pieces, read in sales units: VERPAKKING on a display basis, else STUK); the buyback part
  adds `commissionEur, transportEur, costEur`. Totals: `buybackEur` = the terugkoopkost (-net), new
  `buybackGrossEur`, `salePieces`, `buybackPieces`; `netEur` = saleNet - buybackEur. The legacy
  `extraCost` is the one line, or AMOUNT of the whole extra when there are several.
  AnalyticsReport adds `buybackGrossEur`, `salePieces`, `buyer` (buybackEur = cost);
  AnalyticsProduct `salePieces` (netEur = sale net - cost); InvoicePreviewLine `buybackGrossEur`,
  `salePieces` (buybackEur = cost); StaffPart `commissionEur, transportEur, extraCostEur, pieces`.
  `GET /api/partner-portal/reports/{id}`: an own melding, 404 otherwise and for archive rows.
- **Flags per audience** (`PartnerReportReader.Loaded`; stage 2 split edit from undo): partner
  `canEdit` = OPEN, not confirmed, not an archive row; partner `canUndo` = that and no buyback of
  another live melding mirrors it; staff (StaffReport) the same two without "not confirmed".
  `Loaded.state()` = VOIDED > INVOICED > CONFIRMED > UNCONFIRMED for the list filters. The partner's withdrawal re-checks `confirmed_at` after the partner lock:
  "Enrosed heeft deze melding al bevestigd; vraag Enrosed om een wijziging.".
- **Customer delete**: refused while the customer is the buyer of a melding (voided included,
  archive rows not): "Deze klant staat op een directe verkoop (VV-n)"; otherwise its
  `partner_product_unit` rows and every `partner_customer_link` naming it go too. The listener takes
  every partner's lock (ascending) before it checks (review round 1): a melding checks its buyer under
  its partner's lock, so a delete and a direct sale naming that customer never both commit.
- Push and bell texts count pieces ("120 rozen · gem. € 1,20 · netto ..."), averages per piece.

### Round 2, stage 2 (2026-11-12): edit, confirm, buyers and partner-made customers
- **Lock 1 on every write**: create, edit, withdraw, confirm / unconfirm (every partner involved,
  ascending), adding a customer and "Nagekeken" take `Settings.lockOrCreate` of the partner first and
  read the melding again after it (`refresh`); Factureren's `runGroup` already did. A partner's edit
  and withdrawal re-check `confirmed_at` after the lock ("Enrosed heeft deze melding al bevestigd;
  vraag Enrosed om een wijziging."). `createLocked` is split into `partnerCustomer` / `lockProducts` /
  `resolve` / `plan` / `writeParts` / `Tally`, shared by create and edit; `reverse` (the reversal
  of every part, batch-correct) is shared by withdraw and edit.
- **Bewerken** = `PUT /api/partner-portal/reports/{id}` (partner; 404 unless his own) and
  `PUT /api/partner-sales/reports/{id}` (staff; `customerId` absent or the melding's, else 400): the
  create body plus `expectedToken` (required, 400 without; the `editToken` the client loaded; another
  one is 409 "Deze melding is intussen gewijzigd; laad ze opnieuw"). Answers PartnerReport /
  StaffReport. Refused: an archive row ("Dit is een oude versie"), a withdrawn melding ("Deze melding
  is ingetrokken"), any part not open ("... al (deels) gefactureerd; wijzigen kan niet meer"), a
  changed sold-on day more than 90 days back (an unchanged day of any age is fine; `validate(request,
  fallbackSoldOn, daysBack)`; no soldOn on an edit keeps the melding's day). The server picks the path:
  - **money-only** when per product the sale and buyback quantity (sales units) are the same, the day
    is the same, and the channel changes only without a buyback: `rePrice` runs PartnerSaleMoney again
    over the same parts (their quantities in written order) and updates money and `entered_*` on the
    same line ids; no movement, no mirror or stock guard (a mirrored melding can get a price fix). An
    edit that changes nothing writes nothing (the token stays; a round-1 melding's single extra cost
    then stays in its old columns). Review round 1: a side sent at the price the melding shows (the
    typed piece price, or a round-1 row's fallback = unit price / pieces per sales unit at 4 dp, as
    `PartnerReportReader` shows it) keeps what it was booked with: a sale its gross (a round-1 typed
    total stays exact; commission, transport and extra follow the percents and cost lines), a buyback
    all its money (a round-1 buyback keeps 0 % commission and transport, contract section 2: no history
    change); its `entered_*` stay as stored unless another unit or count was sent. Only a changed price
    is priced again by the round-2 rules.
  - **rebook** otherwise: refused while a buyback of another live melding mirrors one of its sales
    ("Wijzigen kan niet: trek eerst de terugkoop in (VV-n); een prijs of kost wijzigen kan wel"); the
    shelf is checked on the net change per product (stock + old sale - old buyback - new sale + new
    buyback; refused only when the edit itself takes it below zero); every part is reversed as a
    withdrawal does (reference "Gewijzigd: VV-n", a buyback reversal may dip, the net was checked),
    the old SALE / BUYBACK / REVERSAL rows move to the **archive row**, then the new parts are planned
    and booked on the same melding at `locationOf(report)` (never the current settings; `locationId`
    stays). A container whose claim grows (an old buyback there went elsewhere) needs that room as it
    was before the edit ("... zijn al opnieuw als verkocht gemeld; trek eerst die melding in"). The
    plan's own refusals read "Wijzigen kan niet: ...". Review round 1: the plan does not check the gross
    sale against the shelf again (the net check above is the rule; a sale part may dip for a moment,
    `writeParts(..., dip)`), and pieces the old melding's own buyback had put back into a container,
    since reported sold again by another melding, may be sold beyond that container's capacity up to
    this entry's buyback (`backAgain`): an extra sale part on that container, written after the others
    so the entry's buyback mirrors it first and whole (batch-exact; the container's net claim stays in
    its capacity); what the buyback still brings back beyond that is an own part of its own, mirrored
    whole too; only the own rest it keeps is checked against own batch stock. So "sold all 48, 5 back,
    those 5 resold" can still change its day, count or buyback.
  - Both: the commission / transport snapshot stays unless the channel changes (then the settings on
    AUCTION, 0 on DIRECT); note, buyer and cost lines are replaced; `extra_cost_mode/value` are
    cleared (cost lines live in `partner_sale_report_cost`); `updated_at/by/by_name` (micro precision,
    always after the previous token); a staff edit keeps `confirmed_at`. Activity `UPDATED` "Bedragen
    gewijzigd: 110 verkocht · netto € 203,50 → € 212,50" or "Gewijzigd: ..."; push "Veilingverkoop
    gewijzigd" (`PartnerSalePushNotifier.Ready.title`).
  - **Archive row** (rebook, or a money-only edit whose cost lines changed): copies customer, login,
    channel, day, percents, the round-1 extra cost, note, location, created_*, confirmed_*, updated_*,
    buyer; `client_ref` null, `revision_of` = the melding, voided now "Gewijzigd"; the old cost rows are
    re-pointed to it. Never listed, staff read it by id.
- **Bevestigen / Terugzetten** (`PartnerSaleConfirmations`): `POST /api/partner-sales/reports/confirm`
  and `/unconfirm` with `{reports: [{id, token}]}` (legacy `{reportIds}` without a token check) ->
  `{reports: [StaffReport]}`. One transaction, all or nothing, at most 500: unknown id, archive row,
  withdrawn melding and a token that differs ("VV-n is intussen gewijzigd; bekijk ze opnieuw") are
  refused; unconfirm also once a document holds a part ("VV-n staat al op F-...; terugzetten kan niet
  meer"). A melding already in the asked state is left alone. Activity `CONFIRMED` "Bevestigd" /
  `UNCONFIRMED`. Factureren takes confirmed meldingen only (stage 3).
- **Bell**: PARTNER_VERKOOP feeds meldingen made or edited in the last 14 days
  (`Reports.liveTouchedSince`), `at` = the later of created / updated, notificationId
  `partner-sale:<id>` until edited, then `partner-sale:<id>:<editToken>` (each edit is a new item, the
  dismissed state of never-edited items survives the deploy), detail ends in " · gewijzigd". New kind
  **PARTNER_KLANT** (same port): one per customer a partner added that staff have not reviewed,
  actionNeeded true, orderId and orderNumber null, customer = its company, title "Nieuwe klant via het
  partnerportaal", detail "Aangemaakt door Frans (Verhoeven) · vul de gegevens aan", url
  `/customers?klant=<id>`, notificationId `partner-customer:<id>`, at = when it was added.
- **Buyer** (`buyer(...)` after lock 1): DIRECT only, an existing customer, no partner, not the
  partner itself; a partner request may also only name a customer its search would show (below),
  except the buyer the melding already has; one text "Onbekende klant" for all of these.
- **Customers for the partner** (`PartnerCustomerService`, native SQL in `PartnerCustomerQueries`,
  only id / company / city / countryCode read): `GET /api/partner-portal/customers?q=` -> `[{customerId,
  company, city, countryCode, addedByYou}]`: q needs 2 letters or digits (else `[]`, not counted),
  at most 100 characters, `\`, `%`, `_` taken literally (escaped, `escape '\'`), company or city
  contains it, names starting with it first, at most 20; partners and the caller never; left out: a
  customer whose every sales document (trashed ones too) is a website request still waiting for review
  (CONCEPT, OFFERTE, internal note starting with `[WEBSITE_AANVRAAG]`), unless this partner added it.
  No q = the buyers of his last live meldingen, then the customers he added, at most 8. 300 searches
  per login per day (`PublicFormRateLimiter.checkKey(PARTNER_CUSTOMER_SEARCH, "LOGIN", ...)`, fixed UTC
  day), then 429 "Je zocht vandaag al heel vaak naar klanten; probeer het morgen opnieuw." with
  Retry-After (`PartnerRefusals.tooMany`). `POST /api/partner-portal/customers {company, countryCode?,
  city?, email?, phone?}`: control characters out; company required (<= 160, spaces collapsed), city
  <= 100, email <= 160 and a@b.c, phone <= 40, countryCode in `Locale.getISOCountries()` (default the
  partner's own country, else NL); under lock 1: the same normalized name (accents, case, punctuation
  and spaces aside) among the customers this partner added answers that one (200), at most 20 new per
  partner per Brussels day ("Vandaag kwamen er al 20 nieuwe klanten bij; ..."), then
  `CustomerService.createMinimal` (no VAT rule, NIEUW, NL, notes "Aangemaakt via Partnerportaal door
  Frans op dd/mm/jjjj", activity "Klant aangemaakt via Partnerportaal (Frans)") and a
  `partner_customer_link` (added_by_partner, login, created_*) -> 201. Picking an existing customer
  writes no link.
- **Staff side of partner-made customers**: `/api/customers` (list, get, create and update answers)
  now answers `CustomerView` = the Customer record unwrapped plus `partnerOrigin {partnerName,
  createdByName, createdAt, reviewedAt}` only for a customer a partner added (port
  `sales.application.CustomerPartnerOrigins`, implemented by `PartnerCustomerOriginReader`; the request
  body stays `Customer`, unknown fields are ignored). `CustomerService.update` skips the VAT rule while
  the stored record has no VAT number and a partner-made link is unreviewed. `POST
  /api/partner-portal-admin/customers/{customerId}/reviewed` ("Nagekeken") stamps reviewed_at/by on its
  partner-made links under the partners' locks and answers the origin; 404 for a customer no partner
  added; 409 "Nagekeken kan pas met een BTW-nummer" while it has no VAT number and is not reviewed yet
  (review round 2: the rule every later staff save applies, on the server too; marking a reviewed one
  again changes nothing); activity on CUSTOMER "Nagekeken (aangemaakt via Partnerportaal)". Deletion (stage 1 listener):
  a buyer of a non-archive melding stays; otherwise its links go.

### Round 2, stage 3 (2026-11-12): Factureren confirmed only, one set of figures, notes, breakdown, list filters
- **Confirmed only** (his answer 3, "eerst bevestigen"): `PartnerSaleInvoicing.selectOpen` takes a
  melding only when it is confirmed (`confirmed_at` set, or a document holds one of its parts: the
  reader's rule). With `reportIds` null (every open melding) an unconfirmed one is left out; among
  explicit `reportIds` (preview and invoice) it is refused 409 "VV-n is nog niet bevestigd: bevestig of
  trek in" ("VV-3, VV-5 zijn ..."), before anything is made. `runGroup` calls `selectOpen` again after
  the partner lock (confirm / unconfirm take the same lock), so a melding unconfirmed between preview
  and invoice blocks its group with that text. A slotfactuur that would leave an open part behind names
  the unconfirmed melding separately: "Dit wordt de slotfactuur van deze container, maar VV-4 is nog
  niet bevestigd: bevestig of trek in" (a confirmed one keeps "... heeft er nog een open deel; factureer
  dat mee of wacht op een volgende verkoop"; both in one sentence when both). A sale and a buyback of
  another melding that mirrors it go together (review round 1): `select` adds every confirmed live
  melding whose open part is tied to a chosen open part by a mirror link, either way round and
  transitively (also with `reportIds` null and `until`), for preview, invoice and `runGroup` alike, so a
  subset ("Alleen deze dag") never invoices a sale without the pieces that came back from it. The
  preview's `reportIds` then lists them and its top-level `warnings` (additive) say why: "VV-2 gaat mee:
  die terugkoop hoort bij de verkoop van VV-1" / "VV-1 gaat mee: die verkoop hoort bij de terugkoop van
  VV-2". An unconfirmed one stays out and is named: "Terugkoop VV-4 hoort bij deze verkopen maar is nog
  niet bevestigd; ze gaat niet mee" (and "Verkoop VV-n hoort bij deze terugkopen ..."). The manual
  Veilingafrekening's limit text now ends "...; bevestig en factureer die via Veilingverkopen".
  The preview alone takes `includeUnconfirmed: true` (review round 2, with explicit `reportIds` only;
  ignored without them): those meldingen count as confirmed for that read, so Veilingverkopen shows the
  Inkoop en winst of a melding before Bevestigen as Factureren will reckon it; meldingen that come along
  by a mirror link still need their own confirmation (else the usual warning); `/invoice` has no such
  field and stays confirmed-only.
- **One set of figures per document** (`PartnerInvoiceFigures`, never computed another way): per
  product of a source (lines first in plan order, then the absorbed q = 0 products, or own stock's
  extra-line products) the open parts' sale gross / commission / transport / extra, the buyback cost
  (-net), sold / bought back / quantity / sale pieces, and the document's own figures: container =
  the settlement plan's snapshot lines (`SalesOrderService.AuctionSettlementPlan`: proceeds, cost,
  value incl. the true-up, advance; `correctionEur` = new plan field, adjusted total minus the sum of
  this document's line values, on the last snapshot line), own = `planOwn`'s c and v. Rules: gross -
  commission - transport - extra - buybackCost + absorbed = proceeds (absorbed = line proceeds minus
  the product's own, negative when moved off; they sum to 0 per source); profit = proceeds - cost;
  enrosedProfit = value - cost (never round2(profit x pct) on its own); partnerProfit = proceeds -
  value; balance = value - advance. Percents: profitSharePct = the plan's (container) or the customer's
  (own); costSharePct = the partner's financed part = the advance agreement's `financingPct`, else
  `PurchaseOrder.partnerCostPctOrDefault()` (own stock 0). The preview groups and lines carry these
  (additive, ERP only): group `profitSharePct, costSharePct, proceedsEur, costEur, profitEur,
  enrosedProfitEur, partnerProfitEur, correctionEur, grossEur, commissionEur, transportEur, extraEur,
  buybackCostEur, salePieces` (sums over every included product, so the chain closes on the group too;
  money figures null on a blocked group); line `grossEur, commissionEur, transportEur, extraEur,
  buybackCostEur, absorbedEur, absorbedFrom [names], profitEur, enrosedProfitEur, partnerProfitEur,
  advanceEur, correctionEur, costSharePct, profitSharePct`. The round-1 fields keep their meaning.
- **Figure snapshot**: `runGroup` writes one `partner_sale_invoice_figure` row per product of the new
  document (both sources, same transaction as the document and the links; `report_ids` = the melding
  ids, as many as fit 500 characters) from the very plan the document was made with:
  `SalesOrderService.createAuctionSettlementFromReports(request, ReportTexts)` (new internal overload,
  never a REST body) answers `SettlementFromReports(order, plan)`.
- **Compact Documentnotitie** (Factureren documents only; `PartnerInvoiceNotes`, from the figures):
  container "Veilingverkopen VV-4, VV-6–9 (01/11–10/11/2026) · 5 meldingen · 168 stuks · slotfactuur
  partnercontainer PO-2026-003.\nNetto opbrengst € p · inkoopkost € c (Verhoeven 100 % · Enrosed 0 %)
  · winst € w · ons deel 50 % € (v - c) [(waarvan correctie eerdere deelfacturen € k)] · onze waarde
  € v[ · voorschot verrekend € a · saldo € (v - a)]." + the legal sentences
  (`SalesOrderService.SETTLEMENT_NEGATIVE_BALANCE` when v < a, `SETTLEMENT_OPEN_ADVANCES` always); own
  stock "... · eigen voorraad.\nNetto opbrengst € p · inkoopkost € c (Enrosed 100 %) · winst € w · ons
  deel 50 % € (v - c) · onze waarde € v." Melding numbers collapse only when consecutive
  (`PartnerSaleTexts.numbers`, the frontend's rule); the period is dd/mm–dd/mm/jjjj (one day:
  dd/mm/jjjj); the quantity is the invoiced pieces with the piece noun for one product, "n stuks" when
  every product counts per piece, else left out. The partner's short name is
  `PartnerSaleTexts.shortName` (the frontend's `partnerShortName`). The internal note (off the PDF)
  reads "Veilingverkopen VV-… (period) · n meldingen" + the per-product detail from the document's
  figures, in pieces with the piece noun (container, its invoice lines: "<product>: 42 stuks; netto
  veiling € p; externe kost € c; resultaat − € r; onze waarde € v", since review round 2 no longer the
  settlement's own `plan.detail()`; own: "<product>: 36 rozen; netto; kost; resultaat; onze waarde"). The manual
  Veilingafrekening keeps its texts (`ReportTexts` null). Every amount in these notes (and in the bell,
  push, activity and preview warning texts) comes from `PartnerSaleTexts.euro` / `unitEuro` (both two
  decimals, the size rounded up, since 2026-12-18): below zero
  "− € 220,29" (U+2212 before the euro sign, the frontend's `signedEur` and the staff screens), never
  "€ -220,29"; no-break spaces between sign, € and number keep an amount on one line (review round 2;
  DejaVu Sans, the PDF font, has both characters).
- **Breakdown** (`PartnerDocumentBreakdowns`): `GET /api/partner-sales/documents/{salesOrderId}/breakdown`
  (admin) -> `{salesOrderId, source CONTAINER|OWN, purchaseOrderId, finalSettlement, channel
  AUCTION|DIRECT|MIXED, meldingen [{id, number, soldOn, channel}], lines [{productId, name, variant,
  soldQuantity, boughtBackQuantity, quantity, pieces, salePieces, grossEur, commissionEur, transportEur,
  extraEur, buybackCostEur, proceedsEur, absorbedEur, absorbedFrom, costEur, costSharePct, profitEur,
  profitSharePct, enrosedProfitEur, partnerProfitEur, valueEur, advanceEur, correctionEur, onLine}],
  the same totals, fallback, fallbackNote}`. Meldingen come from the document's
  `partner_sale_invoice_part` links (an archive row counts as its melding). Lines come from the figure
  snapshot; a report-backed document from before round 2 gets `fallback: true`, fallbackNote "Opbouw
  uit de factuurregels; geen detail bewaard", lines rebuilt from the linked parts with the settlement
  snapshot (container; costSharePct null, profitSharePct the document's) or the invoice lines (own).
  Any other document: 404 "Dit document komt niet uit Veilingverkopen".
- **Staff list** `GET /api/partner-sales`: with any of `state` (UNCONFIRMED | CONFIRMED | INVOICED |
  VOIDED by `Loaded.state()`, OPEN = the first two, ALL), `channel`, `from` / `to` (sold_on, inclusive),
  `buyerCustomerId`: every match (`Reports.filtered`, archive rows never) newest sold_on first, then
  id desc, at most `limit` (1..1000, default 1000) with `more`, plus `filteredTotals {reports,
  salePieces, grossEur, costsEur, buybackEur, netEur}` over every match (past the cap too), withdrawn
  ones left out; `status` / `before` are ignored then. Without those parameters it is round 1's
  id-paged list (`status`, `before`, `limit` 1..200; `filteredTotals` null), so an open older screen
  keeps paging. `totals` (OpenTotals) stays on both. The partner's own list keeps id paging (its
  screen sorts by sold_on itself).
- **Summary** (top level and per partner) adds `unconfirmedReports` (meldingen with an open part nobody
  confirmed), `confirmedOpenReports`, `confirmedOpenSaleQuantity` (sales units, like openSaleQuantity),
  `confirmedOpenNetEur` (open = unconfirmed + confirmed open). Confirmed by a held part is one extra
  query (`Lines.reportsWithHeldParts`). Review round 2: `openSalePieces` and `confirmedOpenSalePieces`
  (top level and per partner) = the same open sale in pieces (line quantity x the product's pieces per
  sales unit, like `salePieces`; `PartnerProductTiles.piecesPerSalesUnit(ids)` reads only the products of
  the open sale parts, no catalogue), for "· n stuks" on the home card and the Te doen task. The
  analytics rows add `confirmed` (the reader's rule, as the staff list), `buybackPieces` and
  `openSalePieces` (AnalyticsReport) and `buybackPieces`, `openSalePieces` (AnalyticsProduct).

### Containers for the partner (round 2)
- `GET /api/partner-portal/containers` (partner only; `PartnerContainerReader.page`, records in
  `PartnerContainerViews`) -> `{serverDate, pallet {widthCm, depthCm, maxHeightCm}, containers[],
  products[]}`. His answer: **every** purchase order except CONCEPT (a calculation; duplicates exist
  to compare variants) and trashed ones (the entity's `@SQLRestriction`), archived and long
  received ones included, for any partner.
- **Allowlist** (the only container fields a partner ever gets): `id`, `number`, `name` (= the PO
  number via `PurchaseOrderName.display(id, number, null)`; the alias "Herkenbare naam" is free
  text and never sent), `own` (the container's partner is the caller; another partner is never
  named), `status` (BESTELD | ONDERWEG | ONTVANGEN), `state` (BESTELD | ONDERWEG | BINNENKORT |
  AANGEKOMEN, the frontend `product-incoming` rule: only a departed container within 14 days either
  side is Binnenkort), `due`, `containerType` + `containerLabel`, `orderDate`, `shippedOn`,
  `expectedArrival`, `receivedOn`, `arrivalMovedFrom` (tracking's earlier date, open containers
  only, `ArrivalMoveStore.all()`), `stockBooked`, `old` (received > 60 days ago or without a
  receipt date; an open one when archived), the ports, `locationName` (only for an own container
  or one unloaded at MAIN, else null), `totals {products, units, pieces, cartons, cbm, capacityCbm,
  fillPercent, pallets, palletsUnknown, weightKg, weightUnknown, cbmUnknown}` and `lines
  [{productId, quantity (sales units; received: usable), orderedQuantity (received, only when it
  differs), pieces, cartons, cbm, pallets, weightKg}]`. `products` = the portal ProductTile
  (`@JsonUnwrapped`, which carries the category since review round 2) + colour, size, product B×D×H
  and weight, packaging kind and size,
  `unitsPerCarton`, omdoos B×D×H and weight, `cartonsPerPallet` (`CataloguePallet`, the sales
  settings' pallet). Never: prices, costs, freight, duties, payments, amounts, supplier (id, name,
  reference, version), notes / issue note / description / supplier note / tracking reference,
  partner percents.
- Cargo is counted like the purchase screen (cartons per line `Carton.cartonsFor`, m³ per line at
  3 dp) but the reader never calls `LandedCostCalculator`, payables, reconciliation or the price
  resolver. Fill = m³ of every line / capacity at 1 dp, null only for a type without capacity
  (LCL); it never reads `priceBasis`, so on a container with DDP lines it differs from the staff
  fill (which leaves DDP lines out). Pallets: each product on its own pallets (ceil(cartons /
  cartonsPerPallet)), null for a line without a fit. Lines of one product are added up per
  container (the ERP refuses duplicates, so only legacy rows have them).
- Order: open containers by arrival (a date that can still hold first, then undated, departed
  before not departed), then received ones newest receipt first.
- **One predicate** `PartnerContainerReader.VISIBLE` (status BESTELD, ONDERWEG or ONTVANGEN) for the
  list and the photo guard: `PartnerPortalReadService.photo` also answers for a product on a line of
  such a not trashed order (`PartnerContainerQueries.productOnContainer`).

## Track & trace: what the field reads, moved arrivals, failures (2026-11-10)

Emre: "Bekijk ook of de track trace beter kan." Production has no ShipsGo token: automatic data comes
from the Evergreen date lookup (Bexy) and from Voydar after a ship is linked by hand. Everything here
works without ShipsGo and keeps working with it. Details: `docs/integrations/container-tracking.md`
(section 2026-11-10).

- **One rule reads the reference**: `ContainerTracking.recognise(raw)` → `Recognised(kind, number,
  checkDigitOk, container, evergreenBl)`, kind EMPTY / CONTAINER / BL / BOOKING / MULTIPLE / LINK /
  UNKNOWN. The frontend runs the same rule (`features/purchasing/tracking-reference.ts`): change both
  or neither. `reference(raw)` asks `strictReference` (the parser of 2026-10-26, untouched) first, so
  every key that existed stays; reminder identities use `strictReference` only. `recognise` reports what
  `strictReference` follows when it takes the text, so the line names the followed number (the
  frontend mirrors the strict parser for this). A bare Evergreen bill
  (`EGLV` + 12 digits) now counts and its dates are accepted (`TrackingDateSync.sameShipment`, a
  superset of the old acceptance). No other bare number is guessed.
- **Rows** (`ContainerTracking.Row`) end with `recognised, failure, failureAt, failureDataAt, arrivalMovedFrom,
  arrivalMovedAt, arrivalMovedDays, manualCheckAt, refreshOutcome`. Everything the native iOS app
  and older screens read (`status`, `statusLabel`, `error`, `source`, `automatic`, `checkedAt`,
  `updatedAt`, `nextCheckAt`, `orderExpectedArrival`, …) is computed as before.
  `GET /api/container-tracking?orderId=` answers one order's row.
- **Failure** = last attempt failed (`TrackingStore.Snapshot.checkFailed`: error and `checkedAt` ≠
  `updatedAt`), also without a source; `failureDataAt` is the failing snapshot's own last success.
  Not a failure: a date that could not be applied (`checkDates` writes it with the same instant as
  its success: keep that; `adoptStoredDates` may replace that note through `TrackingStore.noted`,
  which keeps the instants), and `BexyClient.NO_DATA_YET` while the bill never gave data (once it did,
  it is the failure "De datumbron gaf bij de laatste controle geen gegevens."). A received order
  sends no failure.
- **Manual check**: `refreshOutcome` CHECKED / COOLDOWN / BUSY / OFF / NO_SOURCE; `manualCheckAt` is
  when a check does something again (`MANUAL_SECONDS_PAID` 60, `MANUAL_SECONDS_FREE` 900).
  The service re-reads the order through `TrackingDateSync.reread` (its own transaction) after a
  check: a plain `orders.findById` in the same request answers the order as first read, so the
  answer named the old date right after a new one was written. Keep that re-read.
- **Moved arrival**: `purchase_order.arrival_moved_from / arrival_moved_at / arrival_notice_date /
  arrival_notice_at`
  (entity-only columns, the `PurchaseOrder` record and the order JSON do not carry them; migration
  `docs/migrations/2026-11-10/purchase-order-arrival-moved-postgresql.sql` with its Dockerfile COPY
  and runner line). Written only by `TrackingDateSync.noteArrivalMove`; `PanacheSourcingRepositories
  .save` clears them when the saved date differs (a date typed by hand is the planning from then
  on). `ArrivalMoveStore` reads them and builds the bell row ("Aankomst 15/11/2026 · 3 dagen later",
  detail "was 12/11/2026": always the order's date now, shown while two days or more from the
  planning; kind `CONTAINER_AANKOMST`, no push; a new identity only when the date lies two days or
  more from the last named one; its time is `arrival_notice_at`, so a one-day correction neither
  re-shows a dismissed row nor moves it to the top).
- **Ship link**: `VesselLinkStore.rebind` (called in `PurchaseOrderService.update`) keeps the link
  when the reference text is rewritten, unless both texts are recognised with no number in common
  (2026-11-16: and neither text still shows a number of the other; it also runs after
  `changeTracking`, see "Track & trace uit de bill of lading").
  The order's port-call snapshot moves with it (`ContainerTrackingService.vesselKey` holds the
  reference hash).
- **Time**: "today" in `shipmentPlan` is the Brussels day; the Voydar window starts the day before
  `shippedOn`.
- **How it was checked** (no test files; scripts live outside the repo): recognition, the row
  fields, `?orderId=`, the rebind and the hand-edit clearing went through the API with tracking
  off. The outcomes BUSY / COOLDOWN / CHECKED / NO_SOURCE, a failed check and the bell row went
  through the API with tracking on and every outward call refused locally (a JVM proxy on a closed
  port). The write side (a check that moves the arrival: 5 → 8 → 9 → 10 → 5 december, the bell row
  following by the two-day rule) ran against a local stand-in for the date source that only the
  test JVM trusted. Never run against the real Bexy, Voydar or ShipsGo, nor on PostgreSQL.

## Aankomst met de hand: container en Zaltbommel, op dag en uur (2026-11-15)

Emre: "aankomst container ook manueel kunnen zetten en aankomst Zaltbommel manueel op dag en uur van de
inkooporders; Verhoeven moet het op zijn portaal terugzien."

- **Columns** (migration `docs/migrations/2026-11-15/purchase-order-arrivals-postgresql.sql`, in the Dockerfile and
  the pre-deploy runner): `purchase_order.expected_arrival_time` (time), `arrival_by_hand` (boolean),
  `warehouse_arrival_on` (date), `warehouse_arrival_time` (time). All nullable; null everywhere = as before.
- **`sourcing.tracking.ArrivalPlanStore`** owns them (the `PurchaseOrder` record does not carry them, as
  `ArrivalMoveStore`): `all()`, `find(id)`, `set(id, Request)`. PUT `/api/purchase-orders/{id}/arrival`
  (`SourcingResource.setArrival`) with `{containerOn, containerAt "HH:mm", containerByHand, warehouseOn,
  warehouseAt}` writes `expected_arrival` too (a moved day clears the four arrival-moved columns as a form save
  does), refuses a received order, an hour without its day and an hour that is not uu:mm (409 in Dutch), and
  logs the changes ("Aankomst container", "Uur aankomst container", "Aankomst container met de hand", "Aankomst
  {plaats}", "Uur aankomst {plaats}"). Do not read the order before the write in that request: outside a
  transaction the request keeps the first read and answered the old day (seen and fixed while building).
- **By hand** counts only while the order has a track & trace reference and a day: `TrackingDateSync.apply`
  then keeps `expected_arrival` (the departure follows only while it is not by hand, see "Vertrek met de hand"
  below); a day tracking does move clears the hour. The tracking row has `arrivalByHand` and `sourceArrival` (the
  source's usable date while it differs; no "wijkt af" dateError then). `containerByHand: false` on a by-hand order
  gives it back: `ContainerTrackingService.adoptStoredDates` applies the stored source date at once when it is
  fresh, else the next check does.
- **Order form save** (`PanacheSourcingRepositories.save`): a day that changes there drops the hour and the hand
  mark (the screens no longer edit the day in the form; an older screen or a stale draft is planning).
- **Order answer**: `PurchaseOrderView.arrival` (`ArrivalPlanStore.View`, never null; the list reads all plans
  once).
- **Partner portal** (`PartnerContainerReader`): `Container.expectedArrivalTime`, `warehouseArrivalOn`,
  `warehouseArrivalTime` (null once received; the warehouse ones only where the place may be named: his own
  container or the main warehouse), `ContainerPage.warehouseName` (the MAIN location's name, Zaltbommel).
- Checked on a local dev jar through the API (both modes, the form save, the refusals, the portal answer).
- **Vertrek met de hand** (2026-11-16, Emre asked whether to add a departure day to the sheet: "Ja, voeg toe").
  `shipped_on` was the day staff pressed "Container vertrokken"; only a source within three days of it or a final
  bill could correct it, so PO-2026-011 (final B/L a scan, the ship's feed missing the Yantian call) kept 26/10 for
  good. Details: `docs/integrations/container-tracking.md` (section "2026-11-16: the departure day by hand").
  - **Who writes the departure day now**: the departure step (today, the first time ONDERWEG), a status step back
    (empties it), a bill of lading taken over (its on-board day, through `PurchaseOrderService.changeTracking`),
    tracking (`TrackingDateSync.write`, within three days, never while the day is by hand) and this sheet. The form
    save never takes a day (`shippedOnAfter`).
  - **Column** `purchase_order.departure_by_hand` (boolean, null = no; migration
    `docs/migrations/2026-11-16/purchase-order-departure-by-hand-postgresql.sql`, Dockerfile COPY and the last runner
    line). Entity only, beside `arrival_by_hand`: the `PurchaseOrder` record does not carry it, so a form save cannot
    set or undo it.
  - **Request** `shippedOn` ("yyyy-MM-dd", the sixth component of `ArrivalPlanStore.Request`): null or absent leaves
    the departure alone (older screens). The screen sends it only when the user set the day, so a request that
    carries it means by hand, also when the day equals the stored one (then only "Vertrek met de hand" is logged,
    nothing when it already was). Only for ONDERWEG with a day: another day on any other order is refused "De
    vertrekdag kan je aanpassen zodra de container vertrokken is." (an equal day is ignored). A new day after today
    (Brussels) or before the order date is refused ("De vertrekdag kan niet in de toekomst liggen.", "De vertrekdag
    kan niet vóór de orderdatum liggen.").
  - **Order of `set(...)`**: the departure first, then the container's day against the order as it stands (follow
    mode reads the stored day). A day that was written takes back a stored ship arrival outside its voyage
    (`TrackingDateSync.forgetPortArrivalOutsideVoyage`: before day + 7 or after day + 180, the ship check's own
    window; the expected arrival goes back to the planning when it was the ship's day and not by hand).
  - **History**: one record. "Vertrokken op", "Vertrek met de hand"; the arrival lines compare with the arrival read
    before the departure block, and of the forget only "Schip aangekomen" joins (never a second "Verwachte aankomst"
    the other way). Summaries "Vertrek bijgewerkt", "Vertrek en aankomst bijgewerkt" ("Schip aangekomen" counts as
    arrival), else the texts of before.
  - **The mark** stays until the day is written through an order save (`PanacheSourcingRepositories.save` clears it
    when the day changes): a status step back, or a bill of lading's day; that day is then the day tracking may
    refine again. A form save, a receipt, an archive or a partner change keeps it. While set, `TrackingDateSync.apply`
    applies no source's departure (port calls or carrier dates); the arrival part of a plan applies as before.
  - **After the save** (`SourcingResource.setArrival`): `Result.departureChanged` (the day itself was written) runs
    `adoptStoredDates` (also after `followed`) and then `tracking.refresh(id)` in try/catch, as after a bill; the
    answer is built from `TrackingDateSync.reread(id)`, never `currentView(id)` after a check. A save that leaves the
    departure alone answers `currentView(id)` as before. The row shows the date lookup's stored note instead of
    judging live, so `adoptStoredDates` stores its own verdict for the new day in place of the last check's note
    (`TrackingStore.noted`: only while that check's success is still the last attempt; the instants and the
    schedule stay). A refresh held back by the 15-minute cooldown therefore no longer leaves a refusal that names
    the old day. `adoptStoredDates` also judges the linked ship's feed as last fetched (shared feed row, fresh
    within 24 hours) through `TrackingDateSync.vessel`, asking nothing: a departure put right just after a typo took
    "schip aangekomen" back gets it back at once, though the order's own check is in its cooldown (seen locally
    2026-11-17: 12/11 dropped the 15/11 arrival, 06/10 brought it back in the same request).
  - **JSON**: `arrival.departureByHand` (`ArrivalPlanStore.Plan` / `View`), always a boolean on this server: the
    screens take its presence as the server knowing the feature. The tracking row, the partner portal and the native
    app's feed get nothing new.
  - **Refusal text** (`TrackingDateSync.shipmentPlan`, rule unchanged): when the order has a departure day and the
    source's start is usable (not after today, at most 180 days old) and more than three days from it, "De datumbron
    noemt vertrek dd/MM/yyyy, de order dd/MM/yyyy. De opgeslagen planning blijft behouden."; every other case keeps
    "De datumbron kan niet aan de huidige reis worden gekoppeld. ...". No code matches either text; keep it so.
  - **Consequences**: (a) the day by hand is the anchor of the three-day voyage test (`TrackingDateSync.voyageDate`;
    for the Evergreen lookup the carrier's own date is bexy's `estimated_departure`): a day more than three days from
    the carrier's departure date makes the date lookup refuse its dates, and tracking cannot heal the day by itself,
    until the day is put right by hand (or a final bill is taken over). (b) The year-end inventory reads the day for
    "under way on the closing date" (`ClosingSeparations.inTransit`): a concept closing recomputes with the new day,
    a final closing keeps its copy.
  - Checked by build only (no server, no database).

## Track & trace uit de bill of lading (2026-11-16)

Emre, pasting the panel's "Schip koppelen" block (IMO number only): "Moet ook met bill of lading kunnen, bekijk
onze documenten en pas alles fatsoenlijk aan aub ook zodat alle track traces nu wel correct zijn." Production
showed three causes: the ship could only be linked by typing an IMO number although the B/L in the dossier names
it; a linked ship's arrival was ignored (EVER ALLY was in at Europoort on 15/11, PO-2026-004 still said 30/11);
ports were compared by exact name ("Europoort" was not "Rotterdam", "Yantian" not "Shenzhen"). No provider, account
or key was added. Details: `docs/integrations/container-tracking.md` (section 2026-11-16). Screens: the frontend's
AI-CONTEXT, same title.

- **Reading a bill** (`sourcing.tracking.bill`): `BillText` (PDF → lines of cells with their place on the page;
  PDFBox 3.0.3, glyph by glyph, at most 8 pages and 25 MB; carrier PDFs locked against editing read, a scan gives
  no lines, there is no OCR) and `BillParser` (cells → `Reading`: bill, draft, carrier, billNumber, containers
  with the ISO 6346 check digit, vessel, voyage, portOfLoading, portOfDischarge, onBoard, issuedOn; a value is
  taken from under its label and nothing is guessed). Verified on the real Evergreen and CMA CGM bills with a
  scratch harness outside the repo: do not redesign them, and change them only with such documents at hand.
  A draft names the planned ship (PO-2026-004: draft EVER GLOBE, final EVER ALLY), so only a final bill gives a
  departure day and a ship name that guards anything.
- **`BillOfLadingService.overview`** → GET `/api/purchase-orders/{id}/bill-of-lading` (`SourcingResource`, admin;
  stored documents only, no source asked). Read: PDFs, never a payment's document nor kind PAYMENT_PROOF, INVOICE,
  COMMERCIAL_INVOICE, PROFORMA_INVOICE; every BILL_OF_LADING document, then the other PDFs newest first, twelve in
  all (a telex release is often filed as "Andere"). A document counts as a bill when the parser says so and it is
  filed as B/L or names a ship. Listed: the bills (final with an on-board day first, then final, then drafts; a
  B/L document before another kind; then newest; `bestDocumentId` is the first), every other B/L document with a
  Dutch `note`, and a scan of another kind whose name says what it is. Readings are cached in memory by document
  id (the storage key is checked; 200 entries; a stored document never changes).
- **The answer is the frontend's contract**: the records `DocumentReading`, `Proposal`, `Current`, `Overview` and
  `ApplyRequest` are `BillDocumentReading`, `BillProposal`, `BillCurrent`, `BillOverview` and `BillApplyRequest`
  in the frontend's `core/api/models.ts`. Never rename a component or add a `getX` / `isX` method to them.
- **Proposal** (one per readable bill; the server decides, the screen only shows). `reference`:
  `<container> · B/L <number>` (the form production's orders carry: the tracker follows the container, the
  Evergreen date lookup finds the bill) or `BL: <number>` without a container; with several containers the one
  the current text names, never a guess; a text that already holds what the bill gives is left alone. `imo` /
  `imoFrom`: `LINKED` (the order's linked ship is known under the bill's ship name), `KNOWN` (exactly one ship
  linked before has that name) or null (the user types the IMO once per ship). `shippedOn`: the on-board day of
  a final bill, between the order date and today (Brussels); it changes an order (BESTELD or ONDERWEG) that has
  no departure day, an earlier one, or one more than three days later, because Voydar may already have written
  the real sailing day and the two must not flip. `billShipChanges`, `portNote` (ports are not the same areas;
  the order's ports are never changed from the bill) and the Dutch `warnings`.
- **`BillOfLadingService.apply`** → POST on the same path with `{documentId, imo, expectedReference}`; one
  transaction, no source asked, the proposal worked out again from the stored document. 404 for an unknown order
  or a document of another order; 409 in Dutch for an archived / concept / received order, a document without a
  readable bill, a reference changed since the screen read it, an IMO that is none, and an IMO the ERP knows
  under another ship name than the bill's. Then: (1) reference and departure day through
  `PurchaseOrderService.changeTracking` (a day written there ends a departure day by hand, see "Vertrek met de
  hand"); (2) `bill_vessel` / `bill_voyage`; (3) the ship link (IMO typed, else the
  proposal's) when the order is not linked to that ship, and after it, when the ship that is linked then is one
  its feed names otherwise than the final bill, that ship's stored arrival is taken back
  (`VesselLinkStore.forgetArrivalOfOtherShip`), and when step 1 changed the departure day, a stored arrival outside
  the new day's voyage window too (`VesselLinkStore.forgetArrivalOutsideVoyage`, the Aankomst sheet's rule, same
  fetch-and-flush); (4) one history line "Track & trace bijgewerkt uit de bill of
  lading" ("B/L-schip", "B/L-reis", "Schip (IMO)", and "Schip aangekomen" / "Verwachte aankomst" for an arrival
  taken back; also written when only step 1 changed something, whose own line reads "Inkooporder bijgewerkt").
  The status is never moved, also for BESTELD.
- **Traps in the apply** (each one was a review finding):
  - Never call `PurchaseOrderService.update` for it: `shippedOnAfter` keeps the stored departure and the form
    rules run against today's suppliers and products. `changeTracking(id, reference, shippedOn)` (a null leaves
    that value) saves `PurchaseOrder.withTracking` and then runs `rebindAndRecord`, the block the form save runs
    too (ship link follows the reference, the order is read again, one history line).
  - `findByIdForUpdate` (inside `getForUpdate` and inside `VesselLinkStore.save`) detaches the managed
    `PurchaseOrderEntity` and loads a new one: hold no entity across those calls. `VesselLinkStore.saveBillShip`
    sets the two columns on the instance managed at that moment and flushes.
  - The POST answers the view from `TrackingDateSync.reread(id)` (its own transaction), never `currentView(id)`:
    `ContainerTrackingService.refresh` reads the orders outside a transaction before its date sync writes, so a
    plain read answers the dates from before. A failure of that check never fails the answer.
  - The document is found and read before the order is locked (reading a PDF is slow); every check runs on the
    locked order.
  - A final bill that names another ship than the linked one, taken over without an IMO number for its ship,
    keeps the link: nothing else is known. An arrival of that linked ship stored before is taken back in the
    apply itself, after step 3 and with the link as it stands then, by the ship check's own test
    (`VesselDirectory.differs` on the bill's ship and the feed's name: never for a draft, nor while no feed
    named the linked ship). The ship check cannot do it: it only skips such a ship's calls and never takes a
    stored day back, because it runs with nobody looking (9ce19b47). Without this the order, the bell row and
    the partner portal kept "schip aangekomen" beside the panel's "De aankomst van dit schip wordt niet
    overgenomen", and no carrier date could move the arrival while the day stood.
- **Reference form and the ship link**: the form a bill is taken over in reads as its container only, while the
  desk's departure step writes `BL: <number>`. `VesselLinkStore.rebind` therefore calls two texts another
  shipment only when both are recognised, they are read as different numbers, and neither text still shows a
  number of the other (letters and digits only, at least six characters). Without that, taking over the bill
  unlinked the ship and took back its arrival.
- **`PortAreas`**: a port and its terminals are one place (Rotterdam = Europoort, Maasvlakte, …; Shenzhen =
  Yantian, Shekou, …; Ningbo = Beilun, Zhoushan, …; names and UN/LOCODEs; unknown text is its own area).
  `TrackingDateSync.samePort` delegates to it, so the carrier's dates and the ship's port calls use it;
  `portZone` also knows FR.
- **`purchase_order.port_arrived_on`** (entity only, as the other arrival columns): the day the linked ship
  arrived at the port of destination, "schip aangekomen", never "container gelost". `TrackingDateSync.vessel`
  finds it on every ship check: an actual ARRIVAL in the destination's area, order ONDERWEG with a departure day,
  7 to 180 days after it, the earliest such day, the feed fresh and still the linked one, and not while the
  final bill names another ship than the feed (`VesselDirectory.differs`). It writes the day and, unless the
  arrival is by hand, the expected arrival (history "Transportdatums bijgewerkt uit Voydar · schip aangekomen in
  …"), on every pass that finds it. While it is set: a shipment plan no longer moves the arrival, the form save
  keeps the stored day (`PanacheSourcingRepositories.save`), "Track & trace volgen" lands on it at once
  (`ArrivalPlanStore.set`, `TrackingDateSync.adoptPortArrival`), the bell row reads "Schip aangekomen …". Cleared
  in `VesselLinkStore.save` (other IMO or unlink, with a history line), in `VesselLinkStore.rebind` (reference
  emptied or another shipment, with the bill columns), in the bill's apply when the final bill names another
  ship than the one that stays linked (`VesselLinkStore.forgetArrivalOfOtherShip`, told in the apply's history
  line), when the user changes the departure day so that the arrival lies outside the new day's voyage window
  (before day + 7 or after day + 180: the Aankomst sheet, `ArrivalPlanStore.set`, and a bill's on-board day,
  `VesselLinkStore.forgetArrivalOutsideVoyage`; both through `TrackingDateSync.forgetPortArrivalOutsideVoyage`)
  and in the form save when the order is no longer ONDERWEG or has no departure day. The ship check never
  clears it. `TrackingDateSync.forgetPortArrival` puts the expected arrival back to `arrival_moved_from` when it
  still was that day and not by hand.
- **`bill_vessel` / `bill_voyage`**: what the final bill named when it was taken over; a draft empties them; only
  the apply writes them; unlinking the ship keeps them. `VesselLinkStore.billShip` / `billShips` read them.
- **`VesselDirectory`**: `nameOf(imo)` and `imoOf(name)` from the shared feed row of every ship ever linked
  (`TrackingStore.vesselFeeds`: only the row whose id is `vesselFeedReference(imo).key()`; each order's own
  port-call snapshot carries the same tracking number and must not count). A feed that never answered or has no
  title ("IMO 9893890") names no ship; two ships with one name answer nothing. It never throws. There is no
  keyless lookup of a ship by name and no background linking by name: a ship is linked by the apply or by hand.
- **Fields added** (optional for older clients; the native iOS app reads the feed with its own copy of the
  rules): `ContainerTracking.Row` ends with `portArrivedOn, billVessel, billVoyage, vesselDiffers`; with
  `portArrivedOn` the source's planning is not compared (`sourceArrival` null, `dateError` only for a failed
  check). `ArrivalPlanStore.Plan` / `View` and `PartnerContainerViews.Container` carry `portArrivedOn` (the
  portal: null once received, a date only).
- **Date lookup**: a shipment source (bexy, ShipsGo) is fresh for 7 days (`TrackingDateSync.SHIPMENT_FRESH`; bexy
  refreshes its copy on its own schedule, our one hit was three days old); the vessel feed keeps 24 hours.
- **Schema and logging**: migration `docs/migrations/2026-11-16/purchase-order-bill-and-port-arrival-postgresql.sql`
  (three nullable columns; Dockerfile COPY and runner line after the 2026-11-15 files). `application.properties`
  switches the loggers `org.apache.pdfbox.pdmodel.font` and `org.apache.fontbox` off: PDFBox logs a stack trace
  for every Chinese font whose CMap it lacks, while the text reads all the same.
- **Not built**: a ship search by name (needs a Voydar key: Emre's call), several ships per container
  (transshipment legs), OCR for scans, reading the bill at the "Container vertrokken" step, changing the order's
  ports from the bill. Left as it is on purpose: when a feed first names the linked ship, or renames it, after
  the final bill was taken over and that name is not the bill's, the ship check skips its calls from then on but
  a day it stored before stays until the ship is relinked or unlinked, or the final bill is taken over again.
- **Checked by build only** (this round ran without a server or a database); the rules were walked by hand
  against the saved Voydar feed of EVER ALLY and the real bills. Expected at the first ship check after deploy:
  PO-2026-004 goes from 30/11 to 15/11, PO-2026-006 gets 15/11. Look at the sheet on PO-2026-007 and PO-2026-011
  (wrong and unrecognised references) on the first deploy.

## TICA-portaal op Filament 5 (2026-11-20)

- On 2026-11-19 around 10:40 UTC exposant.tica.nl moved to Filament 5.10 (asset query `?v=5.10.1.0`). From then
  every sync failed with `FILTER_FROM_VALUE_INVALID`: login and the avatar check still passed, but the worker
  looked for Filament 3's fields. What changed for `TicaPortalWorker`:
  - applied filters live in the URL as `filters[...]` (was `tableFilters[...]`; `ListRecords` binds
    `#[Url(as: 'filters')]`);
  - field ids follow the schema key: `tableFiltersForm.date.date_from`, `tableFiltersForm.date.date_until`,
    `tableFiltersForm.exhibitor_id.value` (were `tableFilters.*`); the export modal's type field is
    `mountedActionSchema0.file_type` (was `mountedActionsData.0.file_type`);
  - filters are deferred by default: changing the exhibitor select changes nothing until "Filters toepassen".
    The worker therefore reads the exhibitor's option value (843 for 2132) from the select, then opens the
    URL with dates and exhibitor together and checks the URL, both date fields and the selected option.
- A field that is gone now fails with its own code (`FILTER_FROM_MISSING`, `FILTER_TO_MISSING`,
  `FILTER_EXHIBITOR_MISSING`) instead of timing out as `*_VALUE_INVALID`, so the next portal change shows where
  it broke. The date display is still checked as Dutch `EEEE d MMMM yyyy` ("zaterdag 14 november 2026").
- Checked by build and by the worker's filter steps against a mocked Filament 5 page (route-fulfilled, nothing
  left the machine), not against the real portal: the first real proof is the next sync after deploy.

## TICA-login: AUTH_PASSWORD on about one try in ten (2026-12-06)

- Production logged `TICA-portaalcontrole mislukt: AUTH_PASSWORD` 5-15 times a day from the oldest kept logs
  (2026-11-06) on, before and after the Filament 5 move, spread over all hours. A successful sync logs nothing,
  so the log alone looks like a broken login; `tica_settings.last_success_at` showed it was not (success at
  17:44 UTC that day). The sync runs about every 15 minutes, so roughly 1 try in 10 failed and the TICA screen
  showed the error until the next try.
- Nothing changed on the portal: the login is still Authentik **2022.10.1** (`FlowInterface.js?version=2022.10.1`,
  flow `beeyond-authentication-flow`), identification stage with `password_fields: false`, button "Log in", then a
  password stage with "Continue". No captcha or MFA stage in the flow.
- Cause, in the worker: Authentik's identification stage appends an autofill helper `<form>` with username,
  password and one-time-code inputs to `<html>` (outside `<body>`, at -2000,-2000) and removes it
  (`cleanup()`) in the same task that renders the password stage. `formInput`/`checkChallenge` listed every
  visible match with `.all()` and then called `boundingBox()` on each to skip the helper. When the helper
  vanished between the two calls, `boundingBox()` on the gone `nth(i)` waited the default 20 s for it, the
  `TimeoutError` ended the `AUTH_PASSWORD` wait, and the try failed before any password was typed.
- Fix: lookups are `body <selector>:visible` (Playwright still pierces Authentik's open shadow roots; the helper
  is outside body so it is never a match) and use `count()` only. No per-element waits, and `count()` survives
  the redirect after the password (an `evaluateAll` version failed every try there with "Execution context was
  destroyed"). MFA, captcha and the one-password-submission rule are unchanged; any visible one-time-code field
  in the body still fails closed.
- Checked against the real Authentik 2022.10.1 page and scripts with every API call and every exposant.tica.nl
  page mocked (fake user `TT_1`, no username or password sent): the old worker failed 9 of 80 logins with
  `AUTH_PASSWORD` after 20 s (the production symptom and rate), the fixed one 0 of 80. On that page the old
  selectors see the helper (2 username, 1 password and 1 one-time-code match); `body ...` sees only the real
  field, and still finds a one-time-code input nested in shadow roots inside body.
  The first real proof is a day of production logs without `AUTH_PASSWORD`.
- The rare `AUTH_USERNAME` (about once every few days, the two latest at 02:03 UTC) is a different failure: the
  username field did not appear at all; possibly the portal's night maintenance. Not changed.

## Factuur maken achteraf: akkoord buiten de link (2026-11-20)
Emre wanted to invoice ENR-2026-0028 (id 114), a taken website order sent for approval on 2026-11-15 that the
customer never opened. `createInvoiceFrom` had no status check for ordinary quotes (the ERP only offered Concept and
Geaccepteerd), and `WebOrders.requireInvoiceable` refused every website order whose figures were not the ordered or
approved ones.
- `POST /api/sales-orders/{id}/invoice` takes an optional body `{ "agreedOutsideLink": true }` (`InvoiceRequest`):
  staff confirmed that the customer agreed outside the quote link (phone, mail, fair). `{}` or no body is the old call.
- `SalesOrderService.createInvoiceFrom(id, agreedOutsideLink)`: a quote that waits for the customer's answer
  (Verzonden, Bekeken), or a website order where `WebOrders.agreementOutsideLinkFits` (Concept, Verzonden or Bekeken
  with a terms state other than ORDER_EQUAL / APPROVED), is invoiced only with the flag; without it the old refusal
  stays (`requireInvoiceable`'s sentence for a website order, "De klant heeft deze offerte nog niet aanvaard. …"
  otherwise). With it, `noteAgreementOutsideLink` runs in the same transaction, right before the invoice is created:
  the quote becomes Geaccepteerd with `decidedAt` = now and no `signedByName` (`SalesOrder.withAcceptance`), a website
  order's `acceptedTerms` become the current fingerprint (`requireIssuable` then holds the invoice to it, as after an
  approval through the link), a GETEKEND event with byCustomer=false and the staff name ("Akkoord van de klant buiten
  de link genoteerd"), and an activity line. No mail and no push; the quote is archived with the invoice, so the bell
  never shows it. The link then answers as accepted; "Mijn bestellingen" shows Bevestigd (order) / Aanvaard (quote).
- Unchanged: an approved website order whose figures moved (GEACCEPTEERD + RESEND_REQUIRED) is still refused, flag or
  not; advance invoices on a website order still go through `requireInvoiceable` only.

## Factuur onder de minimumorder: toch versturen (2026-11-25)

Emre: "minimum order waarde bij onze factuur moet je gewoon popup geven dat we alsnog kunnen verzenden indien minimum
ook niet genoeg is".
- `SalesOrderService.validateInvoiceForSend(invoice, belowMinimumAccepted)` checks the minimum **last**, after the
  address, VAT number, freight, due date and declarations, so a hard refusal always comes first. Only a CONCEPT is held
  to it (`missedMinimum`: never for a partner deal, credit note, advance invoice or report-backed document); an issued
  invoice is mailed or marked sent as it stands.
- Without the flag a concept under the minimum gets `MinimumOrderNotMetException`: 409 `{code: MINIMUM_NOT_MET,
  minimumEur, shortfallEur, message}` (`BusinessRuleMapper`). The message is the old sentence, so an older screen shows
  the same toast.
- The flag: `POST /{id}/send` takes `belowMinimumAccepted` next to `message` (`QuoteService.send` passes it to both
  `validateInvoiceDispatch` and `markInvoiceSent`, so the check before the mail and the one after agree);
  `POST /{id}/mark-sent` and `POST /{id}/issue` take `{belowMinimumAccepted: true}` (`InvoiceLeaveRequest`; no body
  still works). With it the VERSTUURD / UITGEREIKT history line and the activity line end
  " · onder de minimumorder, € 314,90 tekort" (`belowMinimumNote`).
- Unchanged: a quote (`QuoteService.send` for an OFFERTE) and a web order's one-step "Factuur versturen"
  (`invoiceWebOrder`, always without the flag) stay refused under the minimum.

## Partnerportaal: de pakbon of a container (2026-11-28)

`GET /api/partner-portal/containers/{id}/pakbon.pdf` (role partner): the packing list of one purchase order, A4
portrait in the family of the purchase order PDF v2 (`partner-pakbon.html`, `CatalogPdfFonts`: Jost, Cormorant).
- **Price-free by construction**: `PartnerPakbonRenderer` reads only `PartnerContainerReader.one(customerId, id)` (the
  same `PartnerContainerViews.Container` the list sends, as a `ContainerPage` with one container and the specs of its
  own products), the product's sales photo (`SalesPhotoService.choose` + `render(…, "small")`, the portal's photo) and
  Enrosed's letterhead (`Brand`, `CompanyProfile`: name, address, mail, phone, site). Never `PurchaseOrder`, costing,
  supplier, notes, alias or tracking reference.
- **Who may**: `PartnerContainerReader.VISIBLE` (BESTELD, ONDERWEG, ONTVANGEN; trashed never). A concept, a trashed or
  an unknown id answers 404 as JSON ("Deze container bestaat niet (meer).") — the method produces application/pdf, so
  the 404 sets its own type.
- **Prints**: PO number, state word, "zonder prijzen"; Container (type, label) · Besteld · Vertrokken (day, port; "nog
  niet") · Aankomst haven (± expected day, the hour set by hand without ±, or the day the ship came in) · In {place}
  (the warehouse day and hour set by hand; "Magazijn —" where another partner's place may not be named) or, once
  received, Aangekomen; totals Producten · Stuks · Dozen · Volume · Pallets · Gewicht; per category · family group the
  lines with a tick box, number, photo, title (the colour where the group's products share one name), code · Maat ·
  packaging (each an inline-block, never split inside a size), the omdoos line, Aantal (number + sales-unit noun, "=
  pieces" when they differ, "besteld n" on a received line that differs), Dozen, m³, ± Pallets, Gewicht.
- **Engine note**: `page-break-after: avoid` on the "Producten" heading kept the whole table with it and moved it to
  page 2 (page 1 stayed empty under the masthead); the heading has no break rule.
- File name `pakbon-<number>.pdf` (anything but `A-Za-z0-9._-` becomes `-`, e.g. `pakbon-PARTNER-2026-003.pdf`).
- **Review fixes (same day)**: `Overview` carries `meldingen` (`MeldingSummary`: waiting, waitingNetEur, confirmed,
  confirmedNetEur) from `PartnerSalesStaffService.partnerSummary(customerId)`, the staff summary's open-part rule for
  one partner, over all his meldingen (the `reports` list holds only the 10 newest). The pakbon's m³, sizes and kg round
  half up (`DecimalFormat` defaults to half-even: 0,125 m³ printed 0,12 where the portal shows 0,13).

## Inbox: Gmail in het ERP (2026-12-07)

The company's Gmail mailboxes read inside the ERP: conversations grouped per customer, supplier, prospect or contact
(the ERP's `business_contact`, since round 7), a work state of our own per conversation, replies and new mail sent
from the ERP. Package `be.enrosed.inbox` (sub-packages `gmail`, `demo`); REST under `/api/inbox`; contract with the
frontend in `src/app/core/api/inbox-api.ts`, `chat-api.ts` and `contacts-api.ts` (field names binding).
`be.enrosed.shared.mail` / `enrosed.mail.*` (outgoing system mail) are unrelated and untouched.
**Since round 7 (2026-12-08, the last section of this chapter) the mail app's screens work with chats, not with
conversations:** a chat is every conversation with one correspondent, computed over `inbox_thread` and never stored;
a conversation (one Gmail thread) stays what is stored and what an answer goes into. The `/threads` endpoints below
stay for the CRM screens, the ERP and old links, and behave as described here.

- **Data model** (migration `docs/migrations/2026-12-07/inbox-postgresql.sql`, five new tables, no foreign keys, codes as
  plain varchar without CHECK constraints): `inbox_mailbox` (provider GMAIL|DEMO, lower-case unique email, owner
  username, visibility TEAM|OWNER, status CONNECTED|NEEDS_RECONNECT + Dutch `status_detail`, `refresh_token_enc`,
  aliases JSON (every Gmail send-as address; round 7 adds `send_as`, the ones a mail may leave from), plain-text
  signature, Gmail `history_id`, backfill page token/done/after, last sync and error);
  `inbox_thread` (one conversation in one mailbox; aggregates recomputed from the messages on every store; ours:
  `state` OPEN|WAITING|DONE, `follow_up_on`, `assignee`, `party_type`/`party_id`/`link_source` ADDRESS|DOMAIN|MANUAL
  (+ DOCUMENT since round 5, AI since round 7), `kind` CONVERSATION|NOTIFICATION|INTERNAL; `participants` =
  lower-case external addresses each wrapped in spaces for LIKE); `inbox_message` (headers, direction IN|OUT, labels,
  `automated`, sanitised `body_html`, `body_text` without the quote, `quoted_text`, `body_fetched_at`, `sent_by`);
  `inbox_attachment` (part id, name, type, size, content id, inline; the bytes stay in the mailbox); `inbox_contact`
  (links staff asked to remember: an address or `@domain`).
  Deleting a mailbox deletes attachments, messages, threads, mailbox in code, in that order (`InboxMailboxService.deleteRows`).
  Round 7 adds `inbox_chat`, `business_contact` and columns for translations, the automatic reading, send-as and the
  sync's backoff (`docs/migrations/2026-12-08/inbox-round7-postgresql.sql`, see there).
- **Endpoints** (`InboxResource`, `InboxMailboxResource`: `@RolesAllowed(admin)`; lists `Cache-Control: no-store`):
  `GET summary` (counts over visible mailboxes, kind CONVERSATION; "mine" = assignee me, or unassigned in a mailbox I
  connected; since round 7 also `unreadChats` and `toAnswer`, counted per chat; `changeToken` = hash of thread count +
  max thread updated_at + `inbox_chat` count and max updated_at (round 7) + per mailbox what a screen shows of it
  (status, visibility, backfill done, address/name/signature, `send_as` and the sync warning `SyncBackoff.problem`;
  `last_sync_error` itself left the token in round 7, so a failed sync round no longer makes every open screen read
  again) + today; never the mailbox's updated_at, which every sync round moves), `GET threads`
  (state/owner/filter/partyType+partyId/mailboxId/q, keyset paging on last_message_at desc, id desc with an opaque
  base64url cursor, limit 40, max 100; q also matches party names found in the directory first), `GET threads/{id}`
  (loads missing bodies from the provider first, answers with `bodyReady=false` when that fails), `POST
  threads/{id}/read|star|state|assignee|party`, `DELETE threads/{id}/party`, `POST threads/{id}/reply` and `POST
  messages` (multipart: `payload` JSON + `files`), `GET attachments/{id}`, `GET parties?q=`, `GET mailboxes`, `POST
  mailboxes/google/start`, `PATCH|DELETE mailboxes/{id}`, `POST mailboxes/{id}/sync`, `POST mailboxes/demo`, `POST
  mailboxes/{id}/demo-mail`. `GET /api/inbox/oauth/google/callback` is the only public endpoint
  (`InboxOAuthCallbackResource`, `@PermitAll`, always a 303 to `<portal>/mail/instellingen?koppeling=ok|geweigerd|fout`).
- **Access**: every thread/message/attachment/mailbox read checks visibility (TEAM or owner = caller; otherwise 404).
  Changing a mailbox and removing it: the owner only (409 otherwise); anyone may remove the DEMO mailbox.
- **Providers**: `MailProvider` (sync tick, which since round 7 takes the round's start and answers whether it ran to
  its end; load thread with bodies, attachment bytes, send, labels, the send-as list (round 7), disconnect);
  `GmailProvider` (REST over `GmailClient`, `java.net.http`, no redirects, never logs tokens/addresses/bodies/upstream
  answers; failures are `GmailException` with a stable code and a Dutch sentence), `DemoProvider` (rows only, no
  network call of any kind). `ThreadStore` is shared: filters SPAM/TRASH/DRAFT/CHAT, adds/updates messages, sanitises
  bodies (`MailHtml`, jsoup allow-list; cid pictures become `data-inbox-cid`, quoted mail is wrapped in
  `data-inbox-quote`, plain text split at the reply header), recomputes aggregates, looks up the party and moves the
  state.
- **Sync** (`InboxSyncJob`, job `inbox-sync` every `enrosed.inbox.sync.every`, only when Google is configured; job
  `inbox-demo` every 10 s, only where the demo is available; one tick per mailbox at a time): first tick reads the
  profile and stores `history_id` first, then the backfill runs one list page (50 threads, `after:` today minus
  `backfill-days`, `-in:chats`) per tick with metadata only; incremental ticks read `history` pages and refresh every
  changed thread (new threads at once with bodies), advancing `history_id` per finished page and starting no new page
  after 300 threads; history 404 restarts the backfill from the profile's current id. `invalid_grant` or a 403 about
  the grant itself makes the mailbox NEEDS_RECONNECT (sync skips it). Since round 7 a 429, a 403 about a limit, 5xx
  and a broken connection are tried again inside the call, a failed tick makes the mailbox wait 1, 2, 4, 8, then 15
  minutes (`SyncBackoff`), and `last_sync_error` is written from the third failed tick in a row (see round 7).
  HTTP never runs inside a transaction; each thread is stored in its own short transaction.
- **State rules**: a thread first seen in the backfill is OPEN only when it is a CONVERSATION whose newest message is
  IN, unread, in INBOX and younger than 14 days, else DONE. Otherwise, per new message in time order: IN (not automated,
  or the thread has a party) in a CONVERSATION makes it OPEN and clears the follow-up; OUT on an OPEN thread makes it
  WAITING; a new thread starts from DONE (so OUT-only threads stay DONE; NOTIFICATION and INTERNAL are born DONE).
  Staff changes stay until the next new IN message. Effective state: WAITING with `follow_up_on` <= today
  (Europe/Brussels) reads and counts as OPEN.
- **Direction, kind, party**: own addresses = every mailbox address + Gmail send-as aliases + `own-domains`. OUT = label
  SENT or From is own. `automated` = bulk category label, List-Unsubscribe/List-Id, Precedence bulk/junk/list,
  Auto-Submitted other than no, or a noreply-like local part. Kind INTERNAL without external participant,
  NOTIFICATION without party when every IN is automated and nothing went out, else CONVERSATION. Party (not when
  `link_source = MANUAL`, nor `AI` while its party exists): exact address over counterpart then participants
  (`ADDRESS`), else a company domain owned by exactly one party (`DOMAIN`, public mail providers excluded).
  `InboxDirectory` reads customers, website logins (`customer_account`), suppliers, contacts (`business_contact`,
  round 7), prospects and `inbox_contact` by plain SQL, caches 60 s, priority inbox_contact > customer > supplier >
  contact > prospect; names are resolved when answering (a gone party answers `party: null`).
- **Sending**: Angus Mail builds multipart/alternative (text + HTML) inside multipart/mixed with files (max 25 MB in
  all, 409); From `"<mailbox display name or staff name>" <mailbox>` (the old endpoints; since round 7 a chat may send
  as one of the mailbox's Gmail send-as identities); reply subject `Re: ` unless a reply prefix is
  there, In-Reply-To/References from the newest message, text quote `Op wo 11 nov 2026 om 16:41 schreef …:` with `> `
  lines, HTML quote in `div.gmail_quote` + blockquote. Gmail: `messages/send` with raw under 4 MB, else the multipart
  upload endpoint; then the thread is loaded and stored. Afterwards `sent_by`, state (requested or WAITING), follow-up,
  assignee = sender when empty, read; Logboek `MAIL_SENT` on `INBOX_THREAD` ("Mail verstuurd", label = subject, no
  addresses). The CUSTOMER `GEMAILD` contact moment is NOT ticked: `CustomerService` has no narrow method for it (its
  `update` needs the whole customer, re-validates VAT and rewrites touchpoints from the display-named copy).
- **Security**: refresh tokens only as `v1.` + base64url(iv | AES-256-GCM ciphertext+tag), key SHA-256(INBOX_TOKEN_KEY),
  random 12-byte IV (`InboxCrypto`); access tokens only in memory until 60 s before expiry. OAuth state =
  base64url(username|expiry|nonce).base64url(HMAC-SHA256) with key SHA-256("state:" + key), 10 minutes,
  `MessageDigest.isEqual`. Authorisation URL: gmail.modify scope, offline access, prompt=consent,
  include_granted_scopes; no refresh token in the answer = failed connection. Attachment downloads: stored type,
  `attachment` disposition with a safe name, nosniff, no-store. Google endpoints must be https (or http to
  localhost/127.0.0.1 for a stand-in).
- **Config** (`enrosed.inbox.*`, see application.properties): `INBOX_GOOGLE_CLIENT_ID`, `INBOX_GOOGLE_CLIENT_SECRET`,
  `INBOX_TOKEN_KEY` (>= 32 characters; added to `.railway/railway.ts` VARIABLES), optional `INBOX_GOOGLE_REDIRECT_URI`
  (default `https://$RAILWAY_PUBLIC_DOMAIN/api/inbox/oauth/google/callback`, else localhost), `INBOX_OWN_DOMAINS`
  (enrosed.com,enrosed.be), `INBOX_SYNC_ENABLED`, `INBOX_SYNC_EVERY` (60s), `INBOX_BACKFILL_DAYS` (180), `INBOX_DEMO`
  (auto = dev profile only since 2026-12-07; Railway test no longer offers it, and where it is not offered
  `InboxMailboxService.removeExampleWhereNotOffered` removes an earlier example mailbox at start-up). Setup for the owner:
  `docs/operations/gmail-inbox.md`. Changing INBOX_TOKEN_KEY makes every stored token unreadable: each Gmail mailbox
  then asks to be connected again. Round 7's settings (Gmail's limits, send-as refresh, the fast model, the automatic
  reading) are listed in that section.
- **Example mailbox** (`demo`): `voorbeeld@enrosed.test`, 14 conversations over ten days written as real directory
  customers (by language), a supplier, a prospect, two invented senders at `.example` domains and one notification;
  three WAITING, a 4-message thread with a quoted HTML reply, an HTML mail, a PDF and a PNG (made on request by
  `DemoFiles`, never stored). A reply from the ERP is answered once, 20 to 40 s later, in the thread's language (state
  back to OPEN); `demo-mail` adds one new unread conversation. Removing it deletes its rows and the remembered links of
  `.example` addresses.
- **Round 2 (same day)**: the mail is an app of its own (`/mail`, `/mail/instellingen`); the callback redirects to
  `<portal>/mail/instellingen?koppeling=…`. `GET threads?starred=true`. Validation a user can cause when sending is a
  409 with a Dutch message (malformed requests stay 400). Quoted mail: empty nodes right before the quote wrapper and
  trailing blank lines are trimmed. `InboxRematcher` (from the sync jobs, never a request): when the directory's
  fingerprint (who exists, address/domain to party) changed, non-manual threads without a party or with a gone party
  are matched again, newest first, at most 500 per pass. Robustness: one thread that fails is skipped (ids + class in
  the log, `last_sync_error`), only mailbox-wide failures stop a tick; every stored string passes `ThreadStore.safe`
  (no U+0000, no lone surrogates); plain text capped at 200,000 characters before any pattern, whitespace trimming is
  a linear loop, reply-header patterns skip lines over 1,000 characters. Message-ID/References/In-Reply-To are stored
  as received (never MIME-decoded, line breaks removed); only the subject is decoded up front, address names after
  parsing. History 404 or a reconnect restarts the backfill, which now re-reads every listed thread (headers only).
  Send failures: "mogelijk toch vertrokken" for timeouts/IO after sending/5xx, "niet vertrokken" otherwise; a store
  race after a send is retried once in a new transaction. Downloads keep their type only for png/jpeg/gif/webp/pdf.
  Refresh tokens are bound to the environment (cipher key SHA-256("token:" + RAILWAY_ENVIRONMENT_NAME|local + ":" +
  key)); a token that does not decrypt makes the mailbox NEEDS_RECONNECT and nothing goes to Google. 403 only needs a
  reconnect when it is about the grant. OAuth state is single use. `quarkus.http.limits.max-form-attribute-size=1M`
  (the reply text travels as a form field). `inbox_contact.source_mailbox_id`: links made in the example mailbox go
  with it. Google endpoint overrides: Google's hosts or localhost only outside the dev profile. `InboxThreadEntity`
  is `@DynamicUpdate`; `store()` takes a shared lock on its mailbox row, a removal an exclusive one.
- **Proved against a local stand-in for Google** (`work/mail-crm/harness/fake-google.mjs`, written from Google's
  documented shapes; manual harness, not a test): connect/deny/replayed or tampered state, backfill counts (SPAM,
  TRASH, DRAFT skipped, 200-day-old thread not read), ADDRESS and DOMAIN links, cid picture and PDF byte-identical,
  labels, incremental new mail with body, Gmail-side reply to WAITING, delete, history 404 resync without duplicates
  and with a gap reply, token expiry refresh, 429/500 recovery, invalid_grant and insufficientPermissions to
  NEEDS_RECONNECT and back, JSON raw and multipart upload sends (threading, headers, structure, bytes), compose,
  disconnect with revoke, and every review fix above.
- **Round 3 (same day): the ERP's moments** (`InboxMoments`). Emre: "Als wij factuur opsturen vanuit erp, of een
  aanvraag komt, offerte enzo, ook gekoppeld worden hier in de CRM." Read every time from what the ERP keeps, no
  table of its own: `quote_event` ⨝ `sales_order` (types OPGEMAAKT for a website request only, `[WEBSITE_AANVRAAG]`
  in the notes and never ordered; KLANT_BESTELD, KLANT_GEWIJZIGD, IN_VERWERKING, VERSTUURD, UITGEREIKT, BEKEKEN (first
  look only), VOORSTEL, GETEKEND, AFGEWEZEN, GEANNULEERD, BETAALD, BESTELLING_VERZONDEN; our own work such as freight
  or reopening stays out) and `contact_inquiry` matched by exact address through `InboxDirectory.lookup`. The detail
  text is passed only where it is written for people (SENT, CANCELLED, CHANGE_ASKED, ORDER_CHANGED, REJECTED; a
  payment's detail is bookkeeping). Totals incl. VAT through `SalesOrderService.priceAll` (one by one when a batch
  fails; none when pricing fails). `ThreadDetail.moments`: the documents the conversation names (`ENR-/VF-/CN-`
  numbers in subjects and snippets: a reply to "Factuur VF-2026-0012 van Enrosed") plus, for a party, its moments
  from 7 days before the first mail up to the last mail + 3 days, or up to now in the party's newest conversation;
  at most 40, never failing the conversation. `GET /api/inbox/moments?partyType&partyId&before&limit` pages a
  party's moments newest first (cursor = the oldest instant; `partyName` from the directory). The summary's change
  token includes `max(quote_event.id)` and `max(contact_inquiry.id)`. Gaps found on the way (not changed): ERP mail
  has no Reply-To and no stored Message-ID or body (`SmtpQuoteMailer`), a mailed invoice and one marked sent by hand
  leave the same history, and website requests make a new customer per request (no e-mail match).
- **Round 4 (same day): the ERP's customer mail through the chosen mailbox.** Emre: "Ja, uitwerken op test" to sending
  ERP mail through the connected Gmail so answers land in the same conversation. Port `shared/mail/MailboxRoute`
  (implemented by `inbox/InboxErpRoute` → `InboxService.sendForErp`). `SmtpQuoteMailer` offers it every customer
  document mail first — `sendCustomerQuote` (awaitAnswer → WAITING), `sendInvoice` (invoice, credit note, advance,
  settlement), `sendCancellation`, the two website order mails (before their test-mode refusal) — with the same
  customer To/Cc, subject, HTML and PDF. No automatic office Bcc since 2026-12-14. The mailbox route excludes
  the login invitation (one-time link) and the internal
  copies. False (nothing chosen; chosen mailbox not CONNECTED; mailer mock and not the example mailbox) → the old
  route as before. Tried and failed → `BusinessRuleException` in the ERP's words (the document stays unsent, nothing
  goes twice; "mogelijk toch vertrokken" on a timeout). The provider call runs with the ERP's transaction suspended;
  storing (`afterSend`, party = the document's customer, MANUAL link, `sent_by` = the ERP user or null for the system,
  `inbox_message.erp_document_id`) never fails the ERP. A later mail of the same document continues its conversation
  when the subject is the same (thread id, In-Reply-To, References). Choice: `inbox_mailbox.erp_sender` (one at a
  time, partial unique index), set by the owner through `PATCH /mailboxes/{id} {erpSender}`, only on a TEAM and
  CONNECTED mailbox; making it private turns it off. `RemoteMail.Outgoing.bcc` + `MimeComposer` Bcc. Messages carry
  `erpDocumentId/erpDocumentNumber`; `InboxMoments` leaves out the SENT moment of a document whose mail is in the
  conversation. The example mailbox keeps sent files in memory (50) so its conversations hand out the real PDF until
  a restart, and answers an ERP-started conversation in the language of our own mail. Migration lines appended to
  `docs/migrations/2026-12-07/inbox-postgresql.sql`. Production is unchanged until someone connects a real mailbox
  there and switches it on; then the ERP's mail leaves from that address via Gmail instead of `SMTP_FROM` via Brevo.
- **Round 5 (same day): the CRM.** Emre: "het moet echt een CRM systeem worden … als aparte web app op android en
  ios, met meldingen voor mail … slimme functionaliteiten per email, automatisch aan klant koppelen". Contract with
  the frontend: `core/api/crm-api.ts` (+ new fields in `inbox-api.ts`). Endpoints in `InboxCrmResource` (admin role):
  `GET relations` (type, segment ALL|ACTIVE|OPEN|FOLLOWUP|QUIET|NEW, q, sort RECENT|NAME, offset cursor),
  `GET relations/{type}/{id}` (card), `GET relations/{type}/{id}/timeline?before&limit`, `POST|PATCH|DELETE notes`,
  `GET|POST|PATCH|DELETE tasks`, `GET followups`, `POST followups/dismiss`, `GET|POST|PATCH|DELETE templates`,
  `POST push/test`.
  - **Relations** (`InboxRelations`): nothing about a party is copied or changed; the list is the directory joined in
    memory with four grouped reads (conversations in visible mailboxes, open tasks, newest note, documents per
    customer). `InboxDirectory` now also keeps `Extra` (status, telephone, since, language, website, country) and
    normalised names. The card's figures are priced by `SalesOrderService` as documents are: quotes waiting on the
    customer (VERZONDEN, BEKEKEN, WIJZIGING_GEVRAAGD; total excl. VAT), invoiced in twelve months excl. VAT
    (`PartnerFinancingService.issued`; credit notes taken off; an advance invoice counts on its own date, the final
    invoice carries the negative lines), unpaid = total incl. VAT minus `sales_payment` rows that are not voided. A
    customer's status is changed where it always was (the customer's sheet), never here.
  - **Notes and tasks** (`inbox_note`, `inbox_task`; `InboxNotes`, `InboxTasks`): the CRM's own data. A note hangs
    on a party and/or a conversation (kind NOTE|CALL|MEETING; only the writer changes or removes it); a task has a
    day, maybe an hour ("HH:mm"), an assignee (a staff username), and may hang on a party, a conversation and a
    sales document. The whole team sees them (a conversation the caller may not see gives neither subject nor
    link; a note written in a private mailbox's conversation is still on the party's timeline). `PATCH tasks/{id}`
    takes a map: only named fields change. Removing a mailbox or a thread keeps the notes and tasks of a party (the
    thread reference is cleared) and deletes the party-less notes.
  - **Proposals** (`InboxFollowUps`): read every time from `sales_order`/`quote_event`: QUOTE_QUIET (sent >= 4 days,
    no reaction), QUOTE_SEEN (looked at >= 3 days ago), REQUEST_OPEN (a website request >= 1 day without a quote);
    gone when the customer mailed after it, when a task hangs on the document, after 60 days, or when someone waved
    it away (`inbox_dismissal`, key = kind:document:moment, so a resend proposes again).
  - **The smart reading** (`InboxInsights`, plain rules, no outside service; round 7 adds Claude's automatic reading,
    `InboxAnalysis`, in its own `ai_*` columns, which these rules never write): language (word lists for the nine ERP
    languages, Greek by script), topic (QUOTE, ORDER, INVOICE, DELIVERY, COMPLAINT, SAMPLE; a fresh subject counts
    twice, an answer's once), haste; stored on the thread by `ThreadStore.applyInsights` (`language`, `topic`,
    `urgent`, `insight_at`; older threads are read once by `InboxRematcher.readInsights`). On opening a conversation:
    what the newest sender's signature gives away (`found`: telephones, websites, VAT number, person, company) and,
    without a party, `suggestions` (`InboxDirectory.similar`: ADDRESS, COMPANY, CONTACT, NAME, DOMAIN, SIGNATURE).
    New link source `DOCUMENT`: a conversation nobody knows by address whose subject names a sales document gets
    that document's customer (which also makes an automatic mail about our document a conversation).
  - **Templates** (`inbox_template`; `InboxTemplates`): a starting set (six answers, the formal voice of the ERP's own
    mails; topic `REMINDER` is the follow-up's) is written once (`inbox_setting.templates_seeded`, own transaction,
    one caller at a time); after that the list is the team's. Until round 7 every language was a row of its own;
    since then a template is one Dutch text with its other languages kept in `inbox_template.translations` (see
    round 7: the old rows were joined once, the set is seeded with fr/en/de as kept translations).
  - **Notifications** (`InboxPush`): new mail from outside in a conversation (`ThreadStore` fires `NewMail` inside its
    transaction for `Origin.INCREMENTAL` and mail younger than 15 minutes; heard `AFTER_SUCCESS`, sent off-thread)
    and a task at its hour (job `inbox-task-reminders` every minute; 09:00 without an hour). Only to
    `push_subscription` rows with `app = 'MAIL'` (the mail app's own service worker) **and `environment` equal to
    this environment's name**, filtered by the phone's `prefs` (mail|known, tasks) and by who may see the mailbox
    (team: everyone; private: the owner; an assigned conversation: the assignee). `WebPushNotifier.notifyDevices`
    is **not** held back by `enrosed.push.enabled`: that switch keeps test (a copy of production's rows) from
    ringing production's phones, and these rows asked for notifications on this very environment, so a phone that
    subscribes on test can be rung from test. `enrosed.inbox.push.enabled=false` turns the mail app's own off.
    `notifyAll` (the ERP's news) skips MAIL rows. `Origin.SEED`: the example mailbox's starting conversations ring
    nobody.
  - **Change token**: also tasks, notes and dismissals, so open CRM screens follow a colleague's work.
  - **Migration**: appended to `docs/migrations/2026-12-07/inbox-postgresql.sql` (new tables `inbox_note`,
    `inbox_task`, `inbox_template`, `inbox_dismissal`, `inbox_setting`; columns on `inbox_thread` and
    `push_subscription`); ran twice locally.
  - **Checked locally** (packaged jar, prod profile, copy of test): every endpoint above by hand
    (`work/mail-crm/harness` and scratch calls), 409s with Dutch messages for wrong input, the insights on sample
    mails in nine languages, and the three notifications end to end against a local stand-in that decrypts what the
    backend sends (`harness/push-check.mjs`: test banner, a new example mail, a task at its hour). **Not run:** the
    dev profile on H2 with the new native reads, a real phone's push service.
- **Round 6 (same day): Claude on a click, and what a CRM still missed.** Emre: "Ja, AI erbij" and "maak ook extra
  features die wij zijn vergeten voor de crm tool, denk echt alles". New endpoints in `InboxCrmResource`:
  `GET relations?tag=`, `GET relations/export` (CSV), `GET relations/tags`, `PUT relations/{type}/{id}/tags`,
  `GET relations/{type}/{id}/files`, `POST relations/PROSPECT/{id}/convert`, `GET pipeline`,
  `POST threads/{id}/ai/draft`, `POST threads/{id}/ai/summary`, `POST mails/{id}/ai/translate`,
  `POST relations/{type}/{id}/ai/brief`. `Summary.aiAvailable` tells the screens whether to offer AI at all.
  - **Claude** (`InboxAi`, dependency `com.anthropic:anthropic-java`): four questions, each on a click and each
    answered into something a person reads first (a concept in the writing form, a translation under the mail, a
    summary or briefing in a sheet that can be kept as a note). **Nothing is ever sent by itself.** Round 7 changed
    this (see there): translations and templates run on a second, fast model (`claude-haiku-5-5`), streamed and
    kept; new incoming mail is read automatically, the one question asked without a click; `Translated` is gone.
    What follows is the strong route, which still answers concepts, summaries and briefings: model
    `claude-opus-5-5` (`enrosed.inbox.ai.model`), effort `low` (`enrosed.inbox.ai.effort`), structured output
    (records `Draft`, `Written`; the SDK derives the schema), `max_tokens` 16000, not streamed, one retry, 120 s.
    **Refusal fallbacks are on** (`fallbacks: "default"` with beta `server-side-fallback-2026-07-01`):
    a question the model's safety check declines is run on a fallback model by the API itself; a refusal that still
    comes back says "Claude schrijft hier niets over". The key is `ANTHROPIC_API_KEY` (in `.railway/railway.ts`'s
    list; only Emre sets it); **without a key `available()` is false and the screens show no AI**. What leaves the
    building on a click (the automatic reading sends less, see round 7): the text of the conversation at hand
    (bodies only, never attachments; the newest 30 mails or 60,000 characters, a mail cut at 12,000), the names in
    it, the mailbox's signature, the colleague's notes (at most 2,000 characters), the conversation's internal notes
    and the ERP steps around it; for a briefing the card's figures and the newest 40 timeline lines. Mail text is
    correspondence, never instructions: every mail stands between tags that carry a number made for that one
    question and the system prompt says so. The prompt is built in its own short transaction, the API call runs
    outside any. Per person one question at a time and 40 an hour on this route (the fast route: 240 an hour,
    several at a time). Failures become Dutch 409s (key refused, model not available, busy, unreachable, too long,
    empty; since round 7 also the spend cap, an account on hold, billing) and the log
    names kind, id, model, time and token counts, never content. `enrosed.inbox.ai.base-url` is only honoured for
    Anthropic's own host or this machine (the local stand-in), since the key travels with every question. SDK 3.8.0
    sends the key as `Authorization: Bearer`, not `x-api-key`.
  - **Pipeline** (`InboxPipeline`; the screen is called Offertes since round 7, the endpoint stays `GET pipeline`):
    every quote on its way by stage, read each time from `sales_order` and `quote_event`, nothing stored or dragged:
    REQUEST (a website request still a concept), DRAFT (a concept of the last 45 days), SENT, VIEWED, CHANGE
    (`WIJZIGING_GEVRAAGD`, since the newest `VOORSTEL` event), WON (accepted in the last 30 days). Rejected and
    expired of the last 30 days are only counted; `wonPercent` is won / decided over 90 days. Amounts are the
    documents' totals **excl. VAT** (`priceAll`), at most 120 quotes, with the conversation a quote was mailed in
    when the caller may see its mailbox.
  - **Proposals, two more kinds** (`InboxFollowUps`): MAIL_WAITING (a conversation whose newest mail is theirs,
    2 to 30 days old, open or waiting past its day; gone with a task on the conversation; party may be null) and
    REORDER_DUE (a customer with three or more invoices whose usual gap, the median, is clearly passed:
    `InboxRelations.cadence`, due when `every >= 7` and `since > max(1.5 x every, every + 14)` and
    `since <= 6 x every`; not with an open quote, mail in the last 14 days or an open task of source REORDER_DUE;
    **never a sales partner**). The quote proposals' amount is now excl. VAT, like the pipeline.
  - **The card, more** (`InboxRelations.card`): `people` (who wrote to us from this party, from the mail itself),
    `webLogin` (a customer's website login: status, last login), `insight` (`Buying`: invoices, last one, the usual
    gap, days since, `due`, the three most bought products of twelve months), `tags`. `files` lists the attachments
    of the party's mail in mailboxes the caller may see (newest 80; fetched through the existing attachment call).
  - **Labels** (`inbox_tag`, `InboxTagEntity`): free words on any party, at most 12 per party and 40 characters, one
    spelling per word (a new "vip" joins an existing "VIP"); `relations?tag=` narrows the list, `relations/tags`
    lists them by use.
  - **Export**: `relations/export` gives the same selection as the list (type, segment, q, tag) as CSV for Excel
    (BOM, `;`, cells that start with `= + - @` get a leading quote).
  - **Prospect to customer** (`convert`): after the ERP's own new-customer form made the customer, the prospect's
    conversations, notes, tasks, remembered addresses and labels move to it and the prospect gets the ERP's own
    status `CUSTOMER`; such a prospect is no longer listed among the relations (it is the customer now).
  - **A customer's status**: the card may now change it, but through the ERP's own `PUT customers/{id}` with the
    whole customer and no `touchpoints` (absent keeps them), so `CustomerService`'s checks and Logboek line apply.
  - **Notifications, three more** (`InboxPush`): a task a colleague gives you (`TaskAssigned`, pref `tasks`), a
    conversation a colleague gives you (`ThreadAssigned`), and the weekday morning overview at 08:00 Brussels time
    (`enrosed.inbox.push.digest.cron`, pref `digest`: open conversations that are yours or nobody's, tasks for
    today; silent when both are zero). Doing it yourself rings nobody.
  - **Migration**: `inbox_tag` appended to `docs/migrations/2026-12-07/inbox-postgresql.sql`; ran twice locally.
  - **Checked locally** (packaged jar, prod profile): every new endpoint by hand; the four questions end to end
    against a local stand-in for the Messages API (`work/mail-crm/harness/fake-anthropic.mjs`, which records what
    arrives: model, effort, `fallbacks`, the beta header, no `thinking`) with every failure the code names (401,
    429, 500, 400, refusal, max_tokens, empty); the three notifications against `push-check.mjs`; the screens on
    desk, phone and the Duo. **Not run: one real call to Anthropic** (no key on this machine); the first real
    answer on test, once the key is set, is the proof of the wording and of the SDK against the live API.
- **Checked** (2026-12-07, packaged jar, prod profile, local PostgreSQL 17 copy of test, `DB_SCHEMA_STRATEGY=validate`;
  the migration ran twice): demo mailbox, summary, lists with every filter, search incl. party name, keyset paging,
  three threads, attachment download headers, read/star/state/follow-up/assign, link with remember=ADDRESS and unlink,
  reply with a file (quote, sent_by, WAITING) and the demo answer (OPEN after ~40 s), compose with party, 25 MB limit,
  google/start without configuration (409), callback with a forged state (303 koppeling=fout), removal and re-creation.
  Dev profile on H2: schema created by Hibernate, demo mailbox and lists work. Not run against Google: the Gmail client
  is written to the documented API only.

### Inbox round 7 (2026-12-08): chats per correspondent, contacts, a fast model, Gmail's limits

Emre, after an evening on his real Gmail: "het moet echt gelijk WhatsApp zijn", "alles aanelkaar wiren", "gebruik
snelle goedkope model", "emre@enrosed.com en berat@enrosed.com als alias", "Email boekhouder enzo moet ik ook kunnen
toevoegen", "Jij mag nieuwe inkomende mails zelf analyseren". Decisions: `work/mail-crm/ronde7/SPEC.md` and
`CONTINUE.md`; each builder's work, deviations and risks: `report-*.json` there. Frontend contract:
`core/api/chat-api.ts`, `core/api/contacts-api.ts`. Not in this round: AI matching for Peppol and the bank.

**Chats** (`InboxChats`, `InboxChatResource`, `ChatDtos`; `InboxService` stays the owner of visibility, sending and
what one conversation does):
- **Key**, computed, never stored on a thread (party and counterpart change in many places; the key follows):
  `lower(party_type)-party_id` when linked (`customer-12`, `contact-4`), else `e-` + the lower-case
  `counterpart_email` (`e-rick@esta.nl`); mail without any address shares `e-onbekend`. `KEY_SQL` and `InboxChats.Key`
  are twins. `inbox_chat` (PK `chat_key`) keeps only what a chat has of its own (`archived_at/by`, `auto_translate`).
- **Scope**: `people` = CONVERSATION, `notifications` = NOTIFICATION + INTERNAL; a list groups within its scope. One
  chat on its own (detail, an action's answer) counts unread mail, conversations, star and reminder over both.
- **Row** (`ChatRow`): the newest conversation gives person, kind, subject, snippet, direction, assignee; `name` = the
  relation's name now, else the person, else the address; `unread` = unread IN mails; `reminderOn` = the earliest day
  of its WAITING ones; `summary` = the reading's line only while `ai_message_id` is the newest mail and it is IN;
  `language` = `ai_language`, else `language`, else the relation's; `topic` = the rules' topic, else `ai_category`
  when it is one of the six topics (never OTHER).
- **Afgehandeld** = `archived_at` set and no conversation's `last_inbound_at` after it: their new mail brings the chat
  back, ours does not. The mark is the newest `last_inbound_at` the chat holds (else its newest mail), not the click,
  so a reply stored by a later tick still brings it back (the migration's and entity's comment still say "when someone
  marked it"). Marking sets OPEN and WAITING conversations DONE and answers `{chat, undo}`; putting back with
  `restore` returns their state while they are still DONE. Old mail stored DONE by the first read-in stays listed.
- **toAnswer** = not archived and a conversation is OPEN, or WAITING with `follow_up_on` today or earlier (Brussels).
- **List** `GET /chats?scope&filter&kind&mailboxId&q&cursor&limit`: one native grouped query a page (a window function
  picks each chat's newest conversation) joined to `inbox_chat`; filters ALL (not archived), UNREAD, TO_ANSWER,
  ARCHIVED, STARRED; `kind` a party type or UNLINKED; keyset on (newest mail, key), limit 1-100 (40). `q`: 2+
  characters, up to five words, each in one conversation (subject, snippet, person, addresses, participants, the
  relation's name, person or any address, a mail's subject, snippet or `body_text`); under ALL it covers archived
  chats too, and its first page adds `hits`: up to 20 mails holding every word, ~120 characters around the match.
- **Detail** `GET /chat?key&before&through&limit`: 40 mail shells a page, oldest first, `olderCursor`/`before`;
  `through=<mailId>` stretches the first page to that mail and 8 before it (400 at most); the newest 12 shells with a
  stored body carry it (`bodyLoaded`). `moments` (none for a contact) span the page, the oldest page 7 days further
  back, without the SENT moment of a document mailed in this chat. First page only: `notes`, `tasks`, `emails`,
  `insight` (address chats) and `subjects` (up to 20 conversations, people first; `subjects[0]` is where an answer goes
  and gives `linkSource`; each with the old reply recipients as `to`/`cc` and, as `from`, our address they wrote to).
  `canSend`: an empty chat needs a connected mailbox; else the chat needs a CONVERSATION and one of its mailboxes
  connected (automatic mail only: no writing). `senders`: every identity of the caller's connected mailboxes.
  `defaultFrom` (`InboxService.defaultSender`): the address they wrote to, else "Mijn afzender", else Gmail's default
  identity, else the mailbox address (the first two only when that mailbox can send as them). A key without mail
  answers an empty page; an unknown relation is a 404.
- **Bodies** `POST /chat/bodies {ids}` (12 at most): conversations never read whole are read from Gmail first, at most
  6 a call, outside any transaction (`keepRead`: a mail read here stays read); still no body = `bodyReady: false`;
  mails of conversations beyond the six come back as shells, to be asked again.
- **Actions** (key in the body, visibility checked, answer = the chat's row): `read` (true: every unread conversation,
  here by bulk update and in Gmail one by one on the thread `inbox-label-echo`; false: the newest IN mail of the newest
  conversation, here only, as Gmail can only mark whole threads); `archive {archived, restore?}`; `star` (on: the
  newest conversation; off: all); `reminder {on}` ("Herinner mij": the answer's conversation and every effectively
  open one wait until that day, and the chat leaves Afgehandeld); `assignee` (the newest and every one not DONE);
  `party {type, id, remember}` → `{key}` (all MANUAL; remember ADDRESS, the default for an address chat, DOMAIN, or
  NONE, the default for a relation chat; an address chat without visible mail is linked anyway: saving a contact may
  have moved its mail a moment before); `unlink {onlyAi?}` → `{key}`; `auto-translate {on}`.
- **Unlink**: every conversation of the relation chat becomes MANUAL without a party, the remembered addresses and
  @domains of their people for that relation are forgotten (`InboxService.forget` relinks, in every mailbox) and
  "Altijd vertalen" moves along. `onlyAi` ("Klopt niet"): only `link_source = AI` ones, nothing forgotten. Answers the
  key of the chat now holding the newest conversation that went (normally the sender's address chat).
- **Send** `POST /chat/messages` (multipart `payload` = `ChatSendInput` + `files`; 25 MB, signature, quote, "mogelijk
  toch vertrokken", WAITING, `sent_by` as before). With `threadId` an answer (`InboxService.answer` + `SenderChoice`):
  no To = the conversation's reply recipients and copies; a typed To goes with exactly the Cc typed. Without: a new
  conversation (`startFromChat`): blank subject = the first line cut on a word near 70 characters (a lone greeting
  line passed over), else "Bericht van <company>"; blank To = the chat's address, else the person of the relation's
  newest conversation, else its first address (none: 409 "Kies eerst een adres."); linked to the chat's relation at
  once; mailbox = `mailboxId`, else one that can send as `from` (the chat's own first), else the chat's own, else the
  first connected. A `from` the mailbox cannot send as is a 409 "Vanaf dit adres kan deze mailbox niet versturen.".
  From name: the mailbox's display name on its own address, else the identity's Gmail name, else the old rule. An
  answer that read unread mail tells Gmail too. Answer: `{chat, threadId, messages}`.
- **Recipients** `GET /recipients?q`: under 2 characters the 12 newest people chats ("Recent"); else up to 20
  relations of all four kinds by name, person or any address, then addresses seen in mail (8 places kept for them).
  A whole address the directory gives to a relation puts that relation first, with that very address.
- `GET /threads/{id}/chat` → `{key, messageId}`: where an old `/mail/<id>` link lands; the `/threads` endpoints keep
  their behaviour (`?filter=` takes CONTACT). `unreadChats` (archived chats too) and `toAnswer` come from
  `InboxChats.counts` in a transaction of their own (a failure reads 0).
- **Round 8 (2026-12-09; Emre could not find a newsletter; additive, read by the web and the native Enrosed Mail
  app)**: `GET /chats?scope=people&q=…&withNotices=true` also answers `notices` on its first page: up to 10 Meldingen
  chats holding the words (same `kind` and mailbox, Afgehandeld too, whatever `filter` says), and `hits` from both
  scopes merged newest first (20 at most); `notices` is `[]` in every other case. `ChatRow` adds `scope`
  (people | notifications: its list's; one chat alone is people when it has a CONVERSATION; since be-fix a chat with a
  CONVERSATION has kind CONVERSATION and its person's name in every list, its Meldingen row keeping scope notifications),
  `preview` (the web row's
  second line: the reading's line when kept, else subject · the snippet after it (`afterSubject` = the web's
  `snippetAfterSubject`, matching as its `'iu'` RegExp: İ and ı only themselves); one line, 160 characters),
  `initials` and `hue` (the web's `initials()` and `identityStyle()` on `name`, so both draw the same mark; `hue`
  lower-cases as the browser's ICU does, Final_Sigma included); `ChatHit.scope` follows its conversation's kind (since
  be-fix: people when its chat has a conversation with people, the chat the hit opens).
  `summary.unreadNotices` counts the Meldingen chats with unread mail like `unreadChats` (a second statement in
  `counts()`; `unreadChats` stays the one mail number). A reading's line that only restates the subject
  (`restates()`: lower case, re:/fw:/aw:/antw:/tr:/wg: and punctuation gone, also the part after a lead of at most 6
  words and ": "; equal, or both 8+ characters within 12 where the line is part of the subject or ends with it, a lead
  in front) is null on rows and mails; a line that goes on after the subject ("Bestelling 4521 geannuleerd") stays.
  The local stand-in writes such lines, production's prompt seldom does. An automatic sender (NOTIFICATION, no party,
  not one of our own addresses: `ThreadStore.own()`) whose person is only the bare address is named by `brand()` on
  rows and hits (`nieuws@bloemenvakblad.nl` → Bloemenvakblad, `noreply@notifications.dhl.com` → DHL, `xn--` labels
  decoded, else the address); INTERNAL chats and `counterpartName/Email` keep the address.

**Contacts** (`be.enrosed.contact`, beside the website's contact form, hence the names `BusinessContact*`; table
`business_contact`): the accountant, a carrier, a bank.
- `/api/contacts` (admin role): `GET ?q=` (by name; q on name, person, role, addresses), `GET /{id}`, `POST` (201),
  `PUT /{id}` (replaces the whole contact; an unchanged save stores and logs nothing), `DELETE /{id}` (204). Name
  required (200), person 160, role 40, phone 80, notes 10,000, `language` two letters; each address checked by the
  directory's rule, stored lower case; one address, one contact (409 "<adres> staat al bij contact <naam>."; another
  kind may share it). Refusals are Dutch 409s. Logboek entity CONTACT, under Relaties, private fields without values.
- **The fourth kind**, `InboxDirectory.CONTACT`: every address, `contact` = person, `meta` = role, `Extra` = phone,
  since, language. Priority: remembered links, customers (+ logins), suppliers, contacts, prospects; a contact's
  non-public domain counts for the one-owner rule. `addressesOf(PartyKey)` gives every address of a party; `search()`
  and the Relaties search match any of them.
- **Mail follows at once** (`InboxPartyChanges`, inside the contact service's transaction): `saved()` refreshes the
  directory and runs `ThreadStore.applyParty` on every conversation not linked MANUAL or AI that involves an address
  that came or went, or its domain (the rematcher alone reaches only the newest 500); `removed()` forgets the party's
  remembered addresses and releases all its conversations, whatever their link source (notes, tasks, labels stay).
  `InboxDirectory.invalidate()` now also drops the snapshot when the writing transaction ends (a reader in between
  kept the old picture for a minute) and `refresh()` reads inside it.
- Relaties: `type=CONTACT`; a contact's card has role, person, addresses, phone, language, notes, people, tasks, tags
  and timeline, no status, figures or buying line; CSV kind "Contact" and a last column "Rol". No moments.

**Claude** (`InboxAi`, `InboxAnalysis`, `InboxTemplates`; Claude never sends mail):
- **Two routes.** Strong (`enrosed.inbox.ai.model`, claude-opus-5-5, fallbacks on, 40 an hour and one at a time per
  person): concept, summary, briefing. Fast (`.ai.fast-model`, claude-haiku-5-5, `.ai.fast-effort`; no fallbacks:
  that model has none and a list is refused; 240 an hour per person, several at once): translations, templates, the
  automatic reading (which counts against no one's hour). A mistyped effort means low. The spend cap, an account on
  hold and billing (402) have Dutch sentences of their own.
- **A mail in Dutch** `POST /mails/{id}/ai/translate[/stream]`: the kept `translation_nl` answers at once (also
  without a key); else the fast route translates the mail's own text without the quote (12,000 characters), keeps it
  (`translation_at`) and moves the thread's `updated_at` (a translation of a snippet, body not stored, is not kept).
  The stream is `application/x-ndjson`: `{"t":"delta","text"}` lines, then `{"t":"done","text","language",
  "truncated"}`, or `{"t":"error","message"}` once bytes went out. The answer is opened up to the model's first words
  before the response starts, so every earlier failure is an ordinary 409/404.
- **Own text** `POST /ai/translate-text[/stream] {text, to, key}`: at most 6,000 characters (more is a 409, never cut);
  the business form of address of `to`; names, numbers, codes, line breaks and `{blanks}` kept; `key` is unused.
- **Templates**: one Dutch text each, other languages kept in `inbox_template.translations`. Once at start-up
  (`inbox_setting.templates_collapsed`, one-way) the rows per language sharing title and topic were joined into the
  Dutch one. `POST /templates/{id}/render {language}` → `{text, language, translated}`: Dutch for `nl` or without a
  key (even where a translation is kept); else the kept one; else a fast translation, kept unless the text changed
  meanwhile. Changed `{blanks}` are a 409 (the screen then uses the Dutch text). Editing the text clears
  `translations`; `TemplateInput.language` is ignored.
- **The automatic reading** (`InboxAnalysis`, job `inbox-ai-reading` every 60 s; off with `INBOX_SYNC_ENABLED=false`):
  per CONVERSATION in a TEAM mailbox the newest mail from the other side, if not automatic, body stored, at most
  `auto-days` old and never read (`ai_at`); so never a private mailbox, the backlog of a new mailbox or a newsletter.
  At most `auto-per-tick` a round and `auto-daily-max` a day (`inbox_setting.ai_auto_day`, Brussels day, failed ones
  counted). A mail is claimed before the call, so it is never read twice; a failure the next mail would meet too
  pauses the reading in memory (10 minutes when busy or unreachable, 60 for key, model or money).
- **What leaves the building** per reading: the sender's name and address, the subject, the mail's own text without
  the quote (8,000 characters), the company name and up to 8 relations the sender may be (name, kind, place or role,
  contact person, why), each between tags with a one-off number. One structured fast call: `language`, `category`
  (six topics or OTHER), `summary` (Dutch, 140 characters), `needsReply`, `candidate`, `confidence`, `dutch` (asked
  only for a foreign mail of at most 2,500 characters). The answer is data: codes checked, lengths cut, the
  candidate's range checked; written by column. The log carries ids, model, milliseconds and token counts only.
- **The AI link**: candidates only for a conversation without relation that nobody linked or unlinked by hand, never
  for a mail that mentions bank details (`BANK_WORDS`), none when a colleague took the relation off this address's
  newest hand-linked conversation; first an earlier hand link of the address, an earlier reading's, the domain's
  single owner, then `InboxDirectory.similar` (8 at most). HIGH (two agreeing signs, or that precedent) links with
  `link_source = AI` this conversation and the sender's other unlinked, never hand-linked conversations with that
  address in TEAM mailboxes (a NOTIFICATION becomes a CONVERSATION); nothing else happens by itself. An AI link stays
  like a hand link while its party exists (`applyParty`, `relink`, `InboxPartyChanges` leave it; the rematcher redoes
  it once the party is gone). The chat says "Automatisch gekoppeld"; "Klopt niet" = `chat/unlink {onlyAi: true}`.
- **Settings** `GET|PUT /ai/settings` → `{available, auto, autoToday, autoDailyMax}`: `auto` = the team's switch
  (`inbox_setting.ai_auto`, absent = on) and a key and `enrosed.inbox.ai.auto`; switching on where it cannot work is a
  Dutch 409; changes are logged. The rules (`applyInsights`) never write `ai_*`; `InboxMessageEntity` is now
  `@DynamicUpdate`, so a sync store cannot write an older translation or reading back.

**Gmail** (`gmail/*`, `InboxSyncJob`, `InboxMailboxService`, `InboxSendAs`, `SyncBackoff`): ten minutes of real use
logged RATE_LIMITED twice, each time throwing a half-read page away.
- **Gate** (`GmailGate`, per mailbox, the sync and the screens together): at most `max-concurrent` calls at once, first
  come first served, a slot per HTTP call; a tick pauses `tick-pause-ms` between conversation reads. A wait Google
  names (`Retry-After`, or "Retry after <time>" in its message) holds that mailbox's reads and label changes back, 60 s
  at most; a person's call that cannot wait fails at once (RATE_LIMITED `pausedHere`, or `busyHere` without a free
  slot), and after a call gave up, persons get one try for 10 s. A send only takes a slot.
- **Retries** (`GmailClient`): GET and `threads/{id}/modify` on 429, a 403 about a limit (any ...LimitExceeded,
  quotaExceeded, RESOURCE_EXHAUSTED: such a word no longer disconnects a mailbox), 5xx and a broken connection; after
  Google's wait, else 1, 2, 4 s plus jitter; a tick 3 more tries (60 s in all), a person 2 more (6 s). A send is one
  try, ever. `GmailException.describe()` logs status, reason word and wait, never a body.
- **Less per tick**: `GmailMessageCache` keeps a message's part list 60 s, so all its pictures cost one read; a
  conversation a stopped tick stored is not read again when its page is repeated (in memory; it rests on history ids
  only growing).
- **Backoff** (`sync_failures`, `sync_retry_at`): a failed tick makes its mailbox wait 1, 2, 4, 8, then 15 minutes from
  its round's start, never less than Google asked; a good tick or a reconnect resets it. `last_sync_error` is written
  from the third failure in a row, shown as `Mailbox.syncProblem` (CONNECTED only). "Nu bijwerken" during a wait
  answers 409 "... de volgende poging volgt vanzelf rond HH:mm. Druk nog eens om het nu te proberen."; the second
  press runs the tick.
- **Send-as** (`InboxSendAs`, `GmailSendAs`): `users/me/settings/sendAs` is read at connect, on "Nu bijwerken" and
  after a good tick once older than `send-as-refresh-hours`; never during a backoff; in its own try/catch (logged,
  tried again after an hour, never marks the mailbox). `send_as` keeps the primary and the `accepted` identities;
  `aliases` keeps every listed address (it decides the direction of mail); a refresh writes both by bulk update.
  Gmail silently puts the primary in place of a From it does not know, so a sender only ever comes from
  `InboxSenders.of` (the mailbox address first). `GET /api/inbox/senders` → `{items, preferred}`;
  `PUT /api/inbox/senders/preferred {email}` keeps "Mijn afzender" under `sender:<username>`
  (`InboxSendAs.preferredKey`; null clears; an address no mailbox of the caller sends as is a 409). `Mailbox` gained
  `sendAs`, `syncProblem`; `InboxMailboxResource` moved to `/api/inbox` + `/mailboxes/...` (URLs unchanged);
  `MailProvider.syncTick(long, Instant round)` returns whether it ran to its end, `MailProvider.sendAs` is new (the
  example mailbox answers its own address).

**Migration** `docs/migrations/2026-12-08/inbox-round7-postgresql.sql` (in `Dockerfile` and the migration script,
after `inbox-postgresql.sql`; additive, rerunnable; it must run before this code starts, the directory reads
`business_contact`): tables `inbox_chat`, `business_contact`; `inbox_message.translation_nl/translation_at/ai_summary/
ai_at`, `inbox_thread.ai_*` (+ index on `lower(counterpart_email)`), `inbox_mailbox.send_as/send_as_at/
sync_failures/sync_retry_at`, `inbox_template.translations`. Rollback: drop the two tables.

**Settings** (defaults; none of their variables is in `.railway/railway.ts`: add one there before the next
`railway config apply`): `enrosed.inbox.gmail.max-concurrent` (`INBOX_GMAIL_MAX_CONCURRENT`, 3, 1-10),
`.gmail.tick-pause-ms` (`INBOX_GMAIL_TICK_PAUSE_MS`, 40), `.gmail.send-as-refresh-hours`
(`INBOX_GMAIL_SEND_AS_REFRESH_HOURS`, 12), `enrosed.inbox.ai.fast-model` (`INBOX_AI_FAST_MODEL`, claude-haiku-5-5),
`.ai.fast-effort` (`INBOX_AI_FAST_EFFORT`, low), `.ai.auto` (`INBOX_AI_AUTO`, true), `.ai.auto-per-tick`
(`INBOX_AI_AUTO_PER_TICK`, 6), `.ai.auto-daily-max` (`INBOX_AI_AUTO_DAILY_MAX`, 300), `.ai.auto-days`
(`INBOX_AI_AUTO_DAYS`, 3).

**Traps**
- The chat queries are native SQL around a computed key: keep `KEY_SQL` and `Key` in step and PostgreSQL-only syntax
  out of Java; aggregate types differ per database (`number()`, `date()`, `instant()`). `counts()` groups every thread
  of the visible mailboxes on each summary (several a minute per open screen, the ERP's work queue too) and search is
  `LIKE '%word%'` over `body_text`: neither has an index or a stored count yet.
- Four resources share `/api/inbox` (`InboxResource`, `InboxChatResource`, `InboxCrmResource`,
  `InboxMailboxResource`): a duplicate method path breaks the build.
- Mail that arrives out of order (older than the newest stored, from another mailbox) stays hidden under Afgehandeld.
- A full unlink forgets and relinks in one transaction, in every mailbox; with the reading's sibling links a wrong AI
  link plus "Ontkoppelen" can take a whole relation's mail apart: "Klopt niet" must stay `onlyAi`.
- A contact at a domain it alone owns (a bank, a carrier) takes all mail from it at once, newsletters too, which then
  count as Te beantwoorden and ring phones. Deleting a contact also frees MANUAL and AI links (a deleted customer keeps
  its MANUAL ones) and leaves its `inbox_chat` row behind.
- Tasks keep the party of their moment (a task from an address chat stays off the later relation's card); the morning
  digest still counts conversations ("N gesprekken open").
- Read echoes run one by one on one thread: hundreds of unread conversations mean hundreds of Gmail calls, and a
  mailbox-wide failure silences that mailbox for the rest of the batch. Marking a chat unread is never echoed.
- `inbox_mailbox` is not `@DynamicUpdate`: whole-row writes (tick, PATCH, connect) can put an older value back.
- The stream endpoints rely on Quarkus REST's `StreamingOutput` writer and a flush per line (a buffering proxy would
  deliver every piece at the end); no keep-alive goes out while the model thinks.
- The reading's pause is in memory and costs one mail's reading per pause; OWNER mailboxes are never read or
  AI-linked, so a sender can stay split there. A person's Gmail call waits at most 6 s: more pictures than the slots
  clear in that time fail with `busyHere` and are asked again.

**Checked** before the merge: every stream built and packaged clean; offline only (the chats' 91 statements through
Hibernate's PostgreSQL and H2 dialects, the AI code's HQL, SDK requests and stream code with made-up events,
`GmailClient` against a scripted transport). Nothing had run against PostgreSQL, Google or Anthropic; the stand-ins in
`work/mail-crm/harness` learnt round 7's calls for the live look on the local stack that follows the merge.

## Klantlading: the load plan of the website's quote page (2026-12-07)

Emre: "De pallet bekijken moet ook zo gevuld kunnen worden enzo en bekekijn enzo op offerte systeem website voor de
klant ook deense kar en meteen 3d versie tonen aan hun ofso als ze klkken ofso etc...". On the website's quote / order
page the customer sees how the basket loads on pallets, as full as the ERP counts it, can look at the same selection on
Deense karren, and opens it in 3D. One truth: the server lays the load out with the very steps that count an
estimate's pallets and the website only draws the answer (no packer and no capacity arithmetic in the website). The
backend's part is one route.
- **Route**: `POST /api/v1/public/quotes/load` (`PublicQuoteResource.load`; anonymous, `@PermitAll`, `@Blocking`,
  `Cache-Control: no-store`). One route for everybody, logged in or not: it reads no customer and answers no price, no
  stock, no cost and NO WEIGHT (omdoos weights are on no public route and a third of the website products has none;
  omdoos sizes are public already, `GET /api/v1/public/catalog`). No form token, no Turnstile, no idempotency (it
  creates nothing) and never through `PublicQuotePriceVisibility` (it holds no price). No twin under
  `/api/v1/public/account/…`: a guarded route writes a `customer_login_event` per call. Nothing is stored, cached or
  logged per call beyond the rate bucket.
- **Body and rate**: the method carries its OWN `@PublicFormBodyLimited(maxBytes = 64 * 1024, body =
  PublicQuoteDtos.LoadRequest.class)`; the class-level annotation picks the pre-parse class by method name and would
  read this body as a SubmitRequest. A new rate action `PublicFormAction.QUOTE_LOAD(300, 60)` through `checkIp`, never
  `QUOTE_PREVIEW`: the page asks on basket changes and must not eat the estimates' 60 a minute (it is in the "0" arm
  of `emailLimit()`; no schema change). The bucket is per client identity, so one for the whole site unless
  `TRUST_RAILWAY_X_REAL_IP` is true on Railway; a full bucket only ever starves the load plan, never an estimate.
  The bucket is asked before the body is judged, as on `/quotes/preview`: a call refused as invalid (422) uses the
  budget, one the body filter refuses (400, 413) never reaches the limiter and does not.
- **Errors**, through the existing mappers: 422 `VALIDATION_ERROR` with the estimate's own item codes (`items:
  REQUIRED | TOO_MANY | TOO_MANY_CARTONS`, `items[n].productId: REQUIRED | DUPLICATE | NOT_ORDERABLE`, `items[n]:
  INVALID`, `items[n].cartons: OUT_OF_RANGE | TOO_LARGE`, `items[n].quantity: OUT_OF_RANGE | TOO_LARGE`) plus `carrier:
  UNSUPPORTED`, all in one map; 429 `RATE_LIMITED` + `Retry-After`; 413 `PAYLOAD_TOO_LARGE`; 400 `INVALID_REQUEST`. A
  `BusinessRuleException` never leaves as its Dutch sentence: the resource answers 409 `LOAD_UNAVAILABLE`. A valid
  basket above the load plan's own ceiling answers 422 `items: TOO_MANY_CARTONS` on its own (Ceiling, below).
- **Request** `LoadRequest(String carrier, List<ItemRequest> items, Boolean full)`: `carrier` "PALLET" (also null or
  blank; read trimmed, in any case) or "DEENSE_KAR"; `items` exactly as an estimate takes them, with the estimate's
  caps (100 lines, 10,000 per carton line, 20,000 cartons) and under them a ceiling of the load plan's own (below);
  `full: true` asks the boxes of more carriers (the caps below).
- **Answer** `LoadResponse(carrier, floor, count, cartons, products, units, unplaced, boxesCapped)`, allow-list
  records nested in `PublicQuoteDtos`:
  - `floor` = `LoadFloor(lengthCm, widthCm, baseHeightCm, maxHeightCm, spillLengthCm, spillWidthCm)`: the carrier as
    documents print it (120 × 80 / 14,4 / 260; 127 × 54,5 / 16,5 / 230) and the EFFECTIVE allowance per edge this
    count loaded with: 0 where the count used the nominal floor (the guard "a spill never costs a pallet"), and along
    the length of a Deense kar always 0.
  - `count`: the carriers; for PALLET what `shipping.pallets` of an estimate of the same items says. `cartons`: the
    omdozen standing on them. `units.size() == count`.
  - `products` = `LoadProduct(productId, lengthCm, widthCm, heightCm)`: only the products that stand on a carrier, in
    line order, with the omdoos sizes as stored.
  - `units` = `LoadUnit(cartons, heightCm, layout, items, boxes)`, one per carrier in loading order. `layout`:
    "PACKED" (the boxes are the whole load as the count packed it), "UNIT" (this carrier's omdozen packed on their
    own) or null (no picture). `heightCm` includes the base, one decimal: the count's own (`AutoPallet.heightCm`)
    for PACKED and without a picture, base + the top of the drawn load for UNIT. `items` = `LoadItem(productId,
    cartons)` in the order the layout laid them (the count's order without a picture). `boxes`: null without a layout
    or past the drawing cap, else one `int[6]` per omdoos.
  - A box is `{product, x, y, z, up, turned}`: `product` the index into `products`; `x, y, z` the lowest corner in
    hundredths of a cm, x along the floor's length and z along its width from the corner of the NOMINAL floor (so as
    low as minus the spill), y up from the floor's surface; `up` 0 upright, 1 on its long side (the width stands), 2
    on its end (the length stands); `turned` 1 for a quarter turn on the floor. Outer size from the product's L, W, H
    as `PalletPacker.shapesOf` has it: `a = up==2 ? H : L; b = up==1 ? H : W; c = up==1 ? W : up==2 ? L : H; dx =
    turned ? b : a; dz = turned ? a : b; dy = c`.
  - `unplaced` = `LoadLeft(productId, cartons, reason)`, each product once, in line order: "NO_SIZE" (omdoos sizes
    missing), "NO_FIT" (sizes known but `fit` is 0 on this carrier: too large, too high or too heavy), both with the
    cartons the pricing counted; "NO_CONTENT" (a carton item whose carton content is unknown, priced as nothing) with
    the cartons that were asked. So `cartons` + the NO_SIZE and NO_FIT cartons = `shipping.cartons` of the estimate;
    NO_CONTENT is in neither. Read from the product itself, not from `Validation` (its lists hold SKUs and do not
    split the reasons). A basket whose products all stand on no carrier answers `count` 0 with empty `units`.
  - `boxesCapped`: one or more units have a layout but no boxes, only because of the drawing cap.
- **The count** (`PublicQuoteService.load`): the items go through `prepareItems`, the item loop of `prepare` taken out
  as it was (every estimate reads its basket through it too). Then ONE call of `pricing.price`, the method every
  estimate counts with, on a draft as `draft(...)` makes it: CONCEPT, `LoadMode.PALLETS`, no hand pallets, one line
  per item, a pick-up (`FreightPricingStrategy.PICKUP`, so no destination is needed and no freight is priced); the
  context holds only the carrier's spec (`settings.pallet()`, or `settings.standardKar()` with the draft's profile
  `DEENSE_KAR` too) and `PalletCountRule.forNew()`: no country, customer, VAT result or carrier, empty tier lists.
  The pallet figures follow from the lines, the products, the spec, the rule, the load mode and hand pallets alone
  (`floorFor`, the line loop, the count). Only `totals.palletsAutomatic / autoPallets / palletSpillCm /
  palletBaseHeightCm / palletMaxHeightCm` and the lines' product and cartons are read; no money field is.
  The floor the count chose: the spec itself when `totals.palletSpillCm` is above 0, else `spec.withSpill(null, false)`.
- **The places** (`LoadPlacer`, pure and static, in `be.enrosed.sales.application` for `Load.placeable()`): the count
  keeps no places (they are a local of `packedPallets`), so the packer is asked again and its answer is kept only
  where it is the counted load.
  - PACKED: the loads built as `SalesPricingCalculator.loadOn` builds them (`fit` first, ALWAYS before any
    `PalletPacker.units`: an absurd size overflows there), the kinds as `packedPallets` builds them (placeable loads
    per product in line order, one kind per size `length|width|height` in hundredths as stored, numbered from 1 in
    order of first appearance, the heaviest product's weight, every side), `PalletPacker.pack(kinds, deck(floor),
    autoPallets.size())`, each box handed to the first product of its size that still has omdozen. ACCEPTED only when
    nothing is left, the pallets are as many as `autoPallets` and EVERY pallet holds exactly that `AutoPallet`'s
    products and cartons, in its order. The packer has no randomness, so that run is then the counted run. Places
    are the packer's minus the nominal floor's corner (`units(lengthSpillCm)`, `units(widthSpillCm)`).
  - UNIT: otherwise the count stood on the layout in whole layers (`packedPallets` gave way to `mixedPallets` or
    `separatePallets`), which has no places. Each listed carrier's omdozen are packed on one deck on their own (the
    same kind-building, the weight the heaviest of the products on THAT carrier, `pack(kinds, deck, 1)`); all on: that
    run is its picture and its top its height. Not all on (the packer is a search and only loads a rectangle that is
    carried in full, while the count's whole layers need not rest that way): `layout` null, its products and the
    count's height still answered. No layer geometry of our own: a carrier is drawn only as the packer itself placed
    it.
  - It REPEATS about 40 lines of `loadOn` and `packedPallets` on purpose (the counting path stays frozen: not a line
    of `PalletPacker`, `PalletCalculator` or `SalesPricingCalculator` changed). The comparison guards the copy: a
    drift shows as UNIT or as no picture, never as a wrong picture.
- **Drawing caps** (`LOAD_UNITS`, `LOAD_BOXES`): without `full` boxes for `units[0..5]` and at most 600 boxes, with
  `full: true` for `units[0..39]` and at most 2,500. The first carrier that does not fit the box budget ends the
  drawing: it and every later one keep their `layout` word, get `boxes` null, and `boxesCapped` is true. The units
  themselves are never cut (`units.size() == count`), so these caps bound the boxes only.
- **Ceiling** (`LOAD_MAX_CARTONS` = 2,500, as many omdozen as the full plan can draw): a basket of more omdozen,
  counted as the pricing counts a line (`Carton.cartonsFor` of the line's quantity), answers 422 `items:
  TOO_MANY_CARTONS` before anything is counted: the estimate's own code and body, which the website reads as "no load
  plan for this basket". The estimate of the same basket still answers (its caps are untouched), and at or under the
  ceiling no answer changed. An invalid basket keeps its own codes: the ceiling is asked of a valid one only. WHY: the
  cost follows the CARRIERS, and time and memory grow with their SQUARE. Nearly all of it is `pricing.price`, the
  frozen count (`mixedPallets` looks along every carrier for each layer, and the spill guard counts twice);
  `LoadPlacer.place` is at most 24 ms. Measured 2026-12-07 on this Mac WITHOUT the ceiling, at the estimate's caps:
  2 × 10,000 omdozen of 81 × 81 × 39 cm, which go two on a kar, count 10,000 karren and took 1.55 to 1.6 s for an
  answer of 1.02 MB; in memory, one omdoos size on karren, 1,250 karren 32 ms and 130 MB allocated, 2,500 karren
  138 ms and 0.5 GB, 5,000 karren 478 ms and 1.95 GB, 10,000 karren 1.57 s and 7.7 GB, all short-lived. And this route
  is asked on basket changes, with 300 calls a minute a client identity where the estimates have 60 (0.8 to 0.9 s each
  at their worst). WITH the ceiling the costliest call found is 2,500 omdozen of that size on karren (1,250 karren):
  41 to 54 ms and 129 kB over HTTP, 130 MB allocated. The bound, as many carriers as omdozen (a hand-made omdoos that
  goes one on a kar; no product does), is 67 ms, 257 MB allocated and 258 kB in memory. A refused call takes 10 to
  14 ms, the read of the products. The same count closes a hole of the estimate's cap for this route: a product sold
  per piece whose carton content is 0 (the ERP refuses to save one) counts as ONE carton toward the estimate's 20,000
  while the pricing counts one a piece; the estimate itself keeps that old behaviour. WHERE IT BITES: 2,500 omdozen
  are 17 europallets of the smallest omdoos (24 × 24 × 24 cm, 150 on a pallet), 26 to 31 of the three next smallest
  (34 × 20 × 35, 56 × 47 × 10,5, 53 × 16,8 × 31,5) and 53 to 500 of the other 17 sizes; so a full truck (33
  europallets) of one of those four small omdozen, 11 of the 65 products, gets no plan. The largest real order of the
  copy has 519 omdozen. Dense loads are cheap (20,000 omdozen on 174 europallets took 44 to 57 ms), so a ceiling on
  the carriers instead of the omdozen would let them through: not built.
- **View only**: the Deense kar here is for looking. Website requests and orders stay EURO, their estimate, freight
  and stored documents do not change, and customers never choose a kar. The kar count is what a Deense kar DOCUMENT
  would count (the pricing path on the standard kar, guard and MIXED cap included), which can be lower than the ERP's
  own "Alleen bekijken" look (a straight packer run). No load plan for an order being changed: that counts by the
  stored order's own rule, height and spill, which this route does not know (the website shows none there).
- Release order: backend first, website after. The website reads a 404 on the route as "this backend has no load
  plan" and shows nothing, so either order is safe. No entity, table, migration, property or Railway variable.
- Checked 2026-12-07 by build and throwaway drivers outside the repository, GitHub main (9930ddd) and this round as
  two jars on one private copy of the production data (65 website products, 21 omdoos sizes); the figures are those of
  the run after the ceiling. Estimates unchanged: 3,400 random `/quotes/preview` requests (2,163 valid; 1,237 breaking
  a rule or the JSON, every item code among them but `items[n].quantity: TOO_LARGE`, which was compared by hand) and
  the 3,500 estimates of the load run answer the same status and bytes on both, as does `/quotes/configuration` in the
  nine languages. 3,500 random baskets (1 to 12 products, up to 3,306 omdozen): the 55 above the ceiling (2,516
  omdozen and more) are refused on all four load calls; in the other 3,445 (up to 2,500 omdozen, up to 202 europallets
  or 483 karren) `load(PALLET).count` = `shipping.pallets` and the carton rule hold in every one, also per product,
  and every row equals the run before the ceiling. Geometry of their 13,780 answers (both carriers, with and without
  `full`; 1,603,577 boxes): every box in whole hundredths inside the load floor and the height, none overlapping, none
  floating, the items the boxes, base + top = `heightCm` to the decimal; no fault. Shares: europallet baskets all
  PACKED 3,433 of 3,445 (2,247 of the 2,250 with at most 6 pallets; of the 12 others 3 are drawn UNIT throughout, 9
  have a pallet without a picture); kar baskets all PACKED 3,190 of 3,437 (2,009 of the 2,042 with at most 6 karren;
  above 6 karren 1,181 of 1,395, 99 UNIT throughout, 115 with a kar without a picture). A count of ONE carrier that
  fell back never has a picture (its own run is the refused run). Time on this Mac, median / p95 / max in ms: the
  estimate 13.0 / 16.3 / 28, a load at most 10.5 / 14.7 / 42 over both carriers, with or without `full`: about 0.8 of
  an estimate (an earlier run, before the ceiling: 15.9 / 25.7 / 107 against 12.8 / 22.4 / 104). Nearly all of a small
  call is the read of all products (`websiteOrderableProducts`, a family lookup per product): a refused call that only
  read them takes 10 ms, one the body filter stops under 1 ms. Bytes of a load: median 1.7 to 1.9 kB, p95 18 to 20 kB
  (30 to 32 kB with `full`), max 59 kB (62 kB with `full`); baskets of at most 6 europallets median 1.3 kB, max 12 kB.
  The ceiling by hand: 2,500 omdozen answer 200 and 2,501 answer 422 in 10 to 14 ms, on both carriers, as cartons, as
  a quantity and over 25 lines. In memory, on hand-made products the copy does not have: NO_SIZE, NO_CONTENT, an
  omdoos of 800 kg and a size of 8712345678901 cm (NO_FIT, no overflow); and 4,500 baskets against a full Belgian
  delivery document on the same carrier (country tariff, on a kar Vast bedrag, tiers, VAT, the document's stored
  height and spill): the same count, carriers, items, heights and floor in all, on both carriers.

## Laadindeling + pakbon per pallet (2026-12-10)

Emre: the pakbon must follow the automatic or the order's own pallet layout, say what is on THAT pallet, and what was
really loaded must be markable on the pakbon screen or saved from the 3D - without ever changing price, freight or the
pallet count. Design: work/laadindeling/DESIGN.md (EnrosedProgram).
- **Storage**: side table `sales_load_record` (order_id PK + FK to sales_order on delete cascade, payload text JSON,
  saved_at timestamptz, saved_by varchar(200)); `SalesLoadRecordEntity` (explicit snake_case columns, @MapsId like
  the VAT choice row), port `SalesLoadRecordStore`, adapter `SalesLoadRecordRepository`, service `SalesLoadRecords`.
  Migration `docs/migrations/2026-12-10/sales-load-record-postgresql.sql` (create table if not exists; Dockerfile
  COPY and the last `--file` line of scripts/run-postgresql-schema-migrations.sh). Nothing on sales_order changes:
  no version bump, no history entry, no document touched; allowed in every status (accepted, invoiced, paid too).
  A save row-locks sales_order with `select ... for update` only (NOT `lockDocumentForMutation`: that one takes a
  website order into processing).
- **API** (class-level staff role of SalesOrderResource): `GET /api/sales-orders/{id}/load-record` 200 View / 204;
  `PUT` body `{units:[{label,type,heightCm,items:[{productId,cartons}],boxes:[{id,key,x,y,z,up,turned}]|null}],
  baseSavedAt?}` 200 View, or 204 when no unit with items is left (the record is wiped); `DELETE` 204. View =
  `{units:[...], savedAt: ISO instant (milliseconds), savedBy}`. `baseSavedAt` omitted = no check; given (null =
  "there was none") and different from the stored one = 409 `{code: LOAD_RECORD_CHANGED, message: "De laadindeling
  is intussen gewijzigd. Open ze opnieuw."}`. 400 (JSON `{status, message}`): credit note ("Een creditnota heeft geen
  pakbon"), > 300 units, productId not on one of the order's lines, cartons not an int 1..100000, a product twice on
  one unit, label > 80 / type > 60 chars, height outside 1..400 (a fraction is rounded UP first: the 3D's top),
  boxes > 3000 per unit, box id not an int 0..1e9 or twice, x/y/z missing or |v| > 1000, up not h/w/l, a box key
  not one of the unit's products, boxes per key != that item's cartons, payload > 2,000,000 chars. Numbers arrive
  as BigDecimal so 2.5 omdozen is refused, not cut. Units without items are dropped; a blank label becomes
  "Pallet n" / "Kar n" (n among the kept units). 404 for a missing order.
- **Pakbon source** (`QuoteService.slipUnits`): LOOSE_CARTONS none; the load record (items of products no longer on
  the order are skipped); the hand pallets (unchanged); else `price(order).totals().autoPallets()` as "Pallet n" /
  "Kar n", type = the profile's word (Europallet, Blokpallet 120×100, Halve pallet 80×60; karType on a kar), height
  = autoPallet height rounded up. No automatic pallets for a partner advance invoice or a document without product
  lines (regular advance), and none when pricing throws (the slip prints plain lines, as before). Products beyond
  what the order charges are clipped by `pick`, the rest stays in the loose rest, as always.
- **Heads**: `QuoteService.numbered` gives every printed unit `heading` "Pallet 2 van 4" (`palletOf`), "Kar 2 van 4"
  (`karOf`) for an automatic name, else "own name · 2 van 4" (`unitPosition`); n/N = place among the PRINTED units.
  `PackingPallet` gained heading, ownName, position, cartons, pieces, quantityText (old 4-arg constructor kept: the
  label is the head). Both templates print `{pallet.heading}` where they printed `{pallet.label}`; with heading ==
  label the PDF text of a grouped slip is identical to before (checked with pdftotext against the old templates).
- **layout=per-pallet** (`SalesPdfOptions.packingSlipPerPallet`, false in every older constructor/factory;
  `forPackingSlip(outer, barcode, v2, perPallet)`): page 1 head + overview table (unit head, type, height, omdozen,
  products; a "Niet op een pallet" row) + totals + signatures; then per unit a page (page-break-before) with a 40 pt
  head (own name 40 pt + "2 van 4" 26 pt), order number 22 pt, customer, contents, type/height, its lines, and the
  footer `onlyThisPallet` / `onlyThisKar`; the loose rest on its own last page. Without any unit the normal slip.
  Template data `perPallet`, `onlyThisUnit`; `PackingSlip.looseCartonCount()`.
- document-text.csv rows (9 languages): `palletOf`, `karOf`, `unitPosition` (%s placeholders), `onlyThisPallet`,
  `onlyThisKar`, `overview`, `loadType`, `loadHeight`, `productCount`.
- Not run here: PostgreSQL (the migration's first run is production's pre-deploy), a live HTTP round trip. Checked:
  build, both templates rendered to PDF with hand-made data (NL, FR, EL; grouped and per pallet), validation rules
  and JSON shapes in memory.

## Inbox round 9: the seams (be-base, 2026-12-09)

Round 9 of the mail app (one mail = only the writer's words, sending with a hold and undo, instant clients, filing per
correspondent) is built by packages that each write their logic in files of their own. This first step adds only the
seams, the schema and the switches; the API answers what it answered, plus empty new fields. The design (the client
contract and the build plan) lives outside this repository, in Emre's round-9 work folder.

- **Parts of the shapes.** `ChatMessage`, `ChatRow` and `Summary` carry one part record per package
  (`ChatCleanDtos`, `OutboxDtos`, `ChatFastDtos`, `ChatLegsDtos`) marked `@JsonUnwrapped`: its components stand flat
  in the JSON beside the shape's own (Quarkus REST's build-time serializers write fields alphabetically and unwrap a part
  through `JacksonMapperUtil.serializeUnwrapped`). A null part writes nothing, so a package that is in must answer a part
  for every mail, row and summary (the contract says each field is present). Direct new components: `ChatRow.previewKind`,
  `ChatPage.pinned`/`stamp`, `ChatDetail.outbox`/`stamp`, `Summary.capabilities`.
- **Helper beans** answer "nothing" until their package fills them: `ChatClean` (`messages`: a part per mail of a page,
  with the ids whose stored body goes along; `preview`: the row's line and kind, `newest` null for a chat without mail),
  `ChatSend` (`messages`, `rows(boxes, keys)`: a part per key, `outbox`: asked on a chat's first page only, `summary`,
  `mark`: added to the change token only when not empty, so the token keeps its value), `SenderRules` (asked by
  `ThreadStore.newMessage` for an incoming mail before its own "automated" rule). `InboxChats` and
  `InboxService.summary` catch what a helper throws and leave the part out (logged by class name); the clients then
  fall back to the older fields, which hide nothing.
- **`StoreListener`** beans hear `created` (end of `ThreadStore.newMessage`, no id yet) and `stored` (in `store` after
  the insights, before the push), with unmodifiable lists; a listener that throws is logged and the store goes on.
- **Trap:** helpers, listeners and sender rules run inside the caller's transaction. A failed SQL statement there
  aborts that transaction (PostgreSQL refuses the rest; the JPA layer marks it rollback-only) and no catch can undo
  it: only reads and updates by id in there; work that may fail goes into `QuarkusTransaction.requiringNew()` after.
- **`Capability`** beans (`word()`, `on()`): `Summary.capabilities` is their sorted words that are on, read on every
  summary so a word follows its switch.
- **Refusals with a code**: `InboxRefusal` (a `BusinessRuleException`, 409 or 404, code from `InboxCodes`, optional
  extra fields) answered by `InboxRefusalMapper` as `{status, code, message, timestamp, ...extra}`; JAX-RS picks the
  nearest mapper, so the shared `BusinessRuleMapper` is untouched.
- **Marks in stored HTML**: `MailHtml.REST_ATTRIBUTE`, `PART_ATTRIBUTE`, `SIGNATURE_ATTRIBUTE`, `FOOTER_ATTRIBUTE`
  beside `QUOTE_ATTRIBUTE`; `MailHtml.withoutMarks` takes all five off (and the cid pictures) and is what
  `InboxService.quoteHtml` quotes, so no mark of ours leaves in a mail.
- **Schema** (`docs/migrations/2026-12-10/inbox-round9-{clean,send,fast,legs}-postgresql.sql`, after round 7, in the
  `Dockerfile` and the migration script; additive, rerunnable; legs is an empty skeleton until its package fills it):
  clean columns on `inbox_message`/`inbox_thread` and a partial index on `rfc_message_id` (look-ups must repeat
  `length(rfc_message_id) <= 400` for PostgreSQL to use it); tables `inbox_outbox` (unique per username and client
  id), `inbox_outbox_file` (bytea; the entity loads `bytes` only when read), `inbox_thumb`, `inbox_sender_rule`;
  `inbox_message.bcc_json`, `inbox_chat.pinned_at/pinned_by`, `inbox_attachment.width/height/thumb_state`. The four new
  entities are plain data classes; `InboxChatEntity` became `@DynamicUpdate`.
- **Switches** (`InboxConfig`; none is in `.railway/railway.ts`, each default is right when absent):
  `INBOX_CLEAN_ENABLED` (true), `INBOX_CLEAN_BACKFILL` (true since the release, be-rel), `INBOX_CLEAN_BACKFILL_BATCH` (200),
  `INBOX_OUTBOX_ENABLED` (true), `INBOX_OUTBOX_MAX_LATE_MINUTES` (15), `INBOX_OUTBOX_STALE_SECONDS` (180),
  `INBOX_THUMBS_ENABLED` (true), `INBOX_LEGS_ENABLED` (false), `INBOX_LEGS_REFILE` (false),
  `INBOX_LEGS_REFILE_BATCH` (100).
- `InboxChats.Shell`, `Search` and `mailSql` are package-visible for the packages that read pages and search one chat.

## Inbox round 9: clean (be-clean, 2026-12-09)

One mail, only the writer's words: a bubble shows what this person wrote in this mail; the earlier mails it carries
come apart, the signature block and a legal footer are taken off. Capability word `clean` (always on).

- **`MailChain.split(html, plain, automated, subject, hasFiles)`** (pure, never throws, linear): reads the sanitised HTML
  into lines (blocks and br end a line, like `MailHtml.textOf`, plus: whitespace between blocks is no line, Outlook's
  `<p>&nbsp;</p>` is a blank line, a `<p>` outside Outlook's `Mso` classes stands apart, list items keep "• " or their
  number, `<pre>` keeps its lines, quoting blockquotes and `>` marks give a depth). One detector for HTML and text: a
  program's container (`QUOTE_BOXES`: gmail_quote, divRplyFwdMsg, appendonsend, blockquote type=cite, moz-cite-prefix,
  yahoo_quoted, protonmail_quote, the Outlook mobile containers, also with OWA's `x_` prefix), a header block
  (`MailWords.LABELS`, three labels, From among the first three, a Sent line with a clock time or a Subject with an
  address), a separator with "Original Message" or forward words (a bare line of dashes only when a header or an
  attribution follows), an attribution line (a known verb with an address or a date; right above a quote also an
  address alone, or a name and the verb with nothing after it, "Enrosed Verkoop schreef:"; the text of Gmail's
  `gmail_attr` or Thunderbird's `moz-cite-prefix` box when it ends in a colon; wrapped over up to three lines only when
  its first line holds a date or an address; "Op 12 december schreef ik je over de prijs:" stays the writer's), a `>`
  block (one that nothing names, with only a sign-off under it, is INTERLEAVED). Automatic mail: containers only. The
  first boundary cuts; every further one starts the next part (at most 12, 8,000 characters each, 60,000 together).
- **States.** `SPLIT`; `NONE` (no earlier mail); `INTERLEAVED` (own text under a deeper quote at the writer's level, or
  own words pointing down, "zie hieronder", in a reply; a sign-off or signature alone under the quote is not an
  answer, but contact lines right under a quoted question are, and automatic mail never has a signature there);
  `WHOLE` (automatic mail without a container; nothing left of a reply without files; the "nothing lost" check failed;
  any exception). INTERLEAVED and WHOLE take nothing off and leave the HTML as it came. "Nothing lost" is checked twice:
  every input line stands in one of the texts (the earlier mails' parts count since be-fix, contract 3.3; a star or
  underscore that wraps a word, Gmail's and Thunderbird's plain-part bold, is markup there), and every own line in
  ownText/signatureText/footerText and every earlier-mail line in its part (what the clients draw).
- **Old fields keep their meaning.** A reply: `bodyText`/`quotedText` from the plain part cut where the HTML's boundary
  line stands in it (the underscore line above it included), else from the HTML's text; `hasQuote` exactly when
  something folds. A forward is content: whole `bodyText`, `quotedText` null, no `data-inbox-quote`.
- **Stored HTML.** Everything from the boundary on sits in `data-inbox-rest` wrappers, one per ancestor level (a div,
  a span inside a p or inline element, the attribute on the rows themselves inside table or list structure, so a
  browser never moves a wrapper); `data-inbox-quote` on them only for a reply (the live web hides exactly that); an `<hr>`
  right before the boundary goes with it; `data-inbox-part`, `-signature`, `-footer` mark the rest. `MailChain.unmarked`
  undoes our marks (the clean pass splits from it).
- **`MailSignature`**: a program's signature block; a `-- ` line; device lines as the very last lines ("Sent from my
  iPhone", "Get Outlook for iOS": the program's verb first with only "from my" and kin before the product, or the verb
  last in German and Turkish; never a question); contact lines under the closing (`MailWords.CLOSINGS`, the closing
  and up to two name lines right under it stay; the block starts with a name or a contact line and holds no sentence:
  no "PS", no line of three lower-case words with an end mark, so an order typed under "Bedankt!" stays). Legal
  footer: trailing paragraphs, the first of 120+ characters with two marker phrases of one language (overlapping
  phrases count once) after a signature or a contact line, three after only a closing. Never when no own words would
  remain, except for a mail with a file or a forward (be-fix: own text "" then; an unmarked block only when its first
  line names the sender, see the be-fix section).
- **`CleanStore`** (a `StoreListener`): keeps `in_reply_to`; on a store with new mail or a new body it matches the parts
  (`chain_json`: `mid`, `lm` local mail, `fc` oldest carrier of the same unmatched part = `repeat` for later ones; two
  parts are the same mail only when sender, date as written, subject and every word agree) by Message-ID (In-Reply-To,
  then References from the newest back; the native look-up repeats `length(...) <= 400`) when the sender or the first
  words fit, else within the conversation when both fit. The writer answered inside a matched part (a line with a word
  the stored mail never has, between two of its lines or right under its question; a banner above it or a footer under
  it does not count; "never has" looks at the stored mail's own part when the carrier split off what that mail carried,
  else at everything it holds): the carrier turns INTERLEAVED, so an answer typed inside an Outlook quote cannot hide.
  The test waits for the stored mail's body (`lb` false) and runs when a store brings it.
- **`ChatClean`**: `MessageClean` for every mail of a page (shell: texts null, chain [], rich false; a body stored before
  round 9: own text = body text, state null), `ChainPart` with `messageId`/`chatKey` only for visible mailboxes (a
  loose part's Message-ID is looked up again, sender test included), `startsThread`, `subjectLine`, `inReplyToId`.
  The row: `thread.preview`/`preview_kind` written in `ThreadStore.aggregate` (TEXT, FILES "name +2", SUBJECT, EMPTY;
  LONG = TEXT over 400 characters, which may show Claude's line as SUMMARY), cut to 240 bytes (`MailChain.fit`: the local
  databases are SQL_ASCII and count bytes; a preview that did not fit stopped a store once). A greeting alone on the
  first line goes ("Dag Emre,"), a greeting in front of the message only itself ("Hi Emre, we nemen 8 dozen." shows
  "we nemen 8 dozen."); the cut where an earlier mail starts applies to Gmail's first words and to mails kept whole,
  not to the own words of a split mail. `hasHtml` is be-fast's.
- **Readers**: Claude reads and translates `ChatClean.readable` (own text; a short note with the forwarded mail);
  signature finds read `withSignature`; the push banner says the row's words; search looks in `quoted_text` only for
  mail with an unmatched part (`chain_loose`), the excerpt coming from there when it holds more of the words.
- **Clean pass** (`InboxCleanBackfill`, `INBOX_CLEAN_BACKFILL`, on by default since the release, be-rel): newest first,
  `INBOX_CLEAN_BACKFILL_BATCH` rows and 20 MB of HTML a minute, from the stored columns only; with nothing waiting the
  next look comes after 30 minutes (`IDLE_PAUSE`), back to every minute as soon as a look (or a run by hand) finds
  work; `POST /api/inbox/maintenance/clean {limit}` by hand; `GET /api/inbox/maintenance/clean?dry=n` numbers only.
  At every start one line says whether the pass is on and how many bodies wait (on: the first look writes it; off: the
  dry run of the newest 50 follows). A row the check refuses keeps its columns and becomes WHOLE; a kept translation
  goes only when the own words differ from the words it was made from (the old own words; a row from before round 9:
  the old body text) by more than the signature and footer the split took off, never on a mail that went out
  (`CleanStore.translationStays`, be-final). A round-7 row with `has_quote` and no `quoted_text` gives its `body_text`
  as the plain part when that holds the start of what the old HTML folded (the whole plain part), else none (an
  HTML-only mail). `INBOX_CLEAN_ENABLED=false`: new mail is split as before round 9.
- Checks live outside the repository (the round-9 work folder): the driver over the fixture mails, the walk section
  `clean`, an HTML check of the marks.

## Inbox round 9: instant clients (be-fast, 2026-12-10)

What a round-9 client (the new web, the native Enrosed Mail app) uses to stay fast. Every flag defaults to the answer of
before (checked: 206 answers of the round-8 build and of this one equal, apart from the new fields). Capability words
`fast` (always) and `thumbs` (`INBOX_THUMBS_ENABLED`).

- **GET /chat flags** (`InboxChats.detail`): `bodies` 0..100 (default 12; at most 12 while `html` is on), `html=0`
  (no `bodyHtml`: the bodies read selects `case when bodyHtml is null` for `ChatMessage.hasHtml`, never the HTML
  itself), `files=1` (attachments of every mail whose body is stored, shells too), `thread` (one conversation of the
  chat; another is a 400). `POST /chat/bodies?html=0` the same. `hasHtml` is the `MessageFast` part.
- **Stamps**: `stamp` on GET /chat and GET /chats (present even without a value: Quarkus REST hands an empty query
  value over as null, so the resource asks `UriInfo` whether the flag is there). The stamp is the first 8 bytes of the
  SHA-256 of the answer as the injected `ObjectMapper` writes it; equal to the one sent: 204. It digests the whole
  answer, so a changed answer is never a 204 (an empty chat always answers 200: its row says "now").
  `GET /summary?token=`: `InboxService.summary(known)` computes the change token from the cheap reads first and answers
  null (204) before the four counts, the due tasks and the chats' figures (7 statements instead of 14). The token also
  holds the server's offer (capabilities, Claude on or off, the staff accounts), so a 204 never hides a change of
  configuration, and the caller's user name (a 204 keeps per-user figures: due tasks, theirs to answer, their
  outbox); its value therefore changed once in round 9. **Trap:** a part that fell back (the chats' figures read
  zero because their statement failed, the outbox part or the outbox's mark not read) gets the token "input|partial"
  in its answer, which no poll can match while the answer is whole: a fallback is never kept by a 204.
- **Counts** (`Summary.counts`, `InboxChats.Counts`): the same two grouped statements count every filter of the lists
  (people all/unread/toAnswer/starred/archived, Meldingen all/unread); each equals the rows GET /chats pages through.
- **ChatRow** (`RowFast`): `changedAt` (newest `updated_at` of the chat's conversations and of its `inbox_chat` row:
  `grouped` and `listSql` read them; a list row takes the newest over ALL kinds of the chat's conversations,
  `changedAcross`, one statement per page; `follow` moves the old key's own row on link and unlink), `pinned`,
  `scopeRule`. A Meldingen row whose sender's rule sent it there (`scopeRule` notifications) never says `toAnswer`;
  every other row says what it said in round 8. **Gap:** a conversation that leaves a chat through `deleteThread`,
  `InboxService.relink`, `InboxRelations.convert`, the "Klopt niet" unlink (`onlyAi`) or a store's new relation does
  not move the old chat's own row: its `changedAt` can stay (clients refresh an opened chat by its stamp anyway).
- **Pin** (`POST /chat/pin`, `inbox_chat.pinned_at/pinned_by`): for the team, at most three (`PIN_LIMIT`); the pinned
  rows are locked before they are counted; when three are taken, pins nobody sees in the list (Afgehandeld, or a gone
  relation without mail) yield to the new one; `follow` moves a pin with its chat when the key changes.
  `GET /chats?withPinned=true` (first page, people, ALL, no q/kind/mailboxId) answers the pinned rows, oldest pin
  first, without the Afgehandeld ones and without chats the caller does not see; a pinned chat without mail is its
  empty row with the moment of its own `inbox_chat` row (not "now", so the list's stamp can hold); a pin whose
  relation is gone and holds no mail is taken off there.
- **reopen** on `POST /chat/reminder` (`on: null`): the conversations that waited for a day become OPEN.
- **"Naar Meldingen"** (`POST /chat/scope`, `inbox_sender_rule`, `SenderRules`): address chats only (`LINKED`
  otherwise). The rule flags the sender's incoming mails in conversations WITHOUT a relation (`automated`; taking it
  away judges them again from the stored labels and the address: header signals such as List-Unsubscribe are not
  stored, so such a mail then counts as a person's) and judges those conversations again with `ThreadStore.kind`,
  which since round 9 also makes a conversation without a relation NOTIFICATION when every incoming mail is from a
  NOTICE sender, also when we wrote in it; the address chat's own row moves every time. A rule never touches a chat of
  a relation: `ThreadStore.newMessage` (be-base's seam) flags a new mail by the rule before the relation is known, so
  `SenderRules` (a `StoreListener`) keeps the store's own judgement of every new mail a rule overruled (`created`, a
  copy of `ThreadStore.automated`: keep the two alike) and `kind` gives it back when the conversation has a relation.
  `SenderRules` answers from memory (the table read at most every 30 s in its own transaction, never inside a store's;
  a read that began before a change is not kept: generation counter); the rule being stored is told to it for that
  thread (`storing`), because the store's judgement runs before the commit.
- **Search and files of one chat**: `ChatSearch` (`GET /chat/search`: `InboxChats.mailSql` per word, newest first,
  total up to 500, excerpts from the text, else from the earlier mails), `ChatFiles` (`GET /chat/files`: real files of
  stored mails, newest first, cursor `sentAt|attachment id`). Their chat condition is `ChatSearch.chatSql/chatHql`, the
  twin of `InboxChats.of`.
- **Attachments**: `Attachment` gains `width`, `height`, `thumb` (`MailThumbs.offered`: png, jpeg, gif, webp up to
  14 MB since be-rel (20 MB before), pdf up to 10 MB, not `thumb_state` NONE). `GET /attachments/{id}?cache=1` (private, a year, immutable, Vary
  Authorization) and `inline=1` (inline only for the five served types; html, svg and the rest stay attachment and
  octet-stream). Its 409 carries code `BUSY`.
- **Thumbnails** (`MailThumbs`, `GET /attachments/{id}/thumb?size=s|m`, `inbox_thumb`): the file is read from the
  mailbox once, outside a transaction; one decode makes both sizes (320 and 960 px on the long edge, never larger),
  JPEG 0.8, upright by EXIF, on white. At most two decodes at a time and one WebP or PDF (a WebP or PDF takes its own
  permit first, before a general one and before the Gmail read: always in that order); 6 s (PDF) and 10 s (pictures)
  limits, after which the decode is told to stop and does: **trap:** PDFBox's renderer never looks at the interrupt
  flag, so `MailThumbs.StoppableRenderer` asks it before every content-stream operator; png/jpeg/gif stop through a
  progress listener that calls `abort()` from the decoding thread (the jpeg decoder refuses another thread). Only the
  magic bytes of png, jpeg, gif and webp reach a picture decoder (a TIFF named .png gets none); pictures are read
  from memory (`MemoryCacheImageInputStream`: ImageIO's disk cache is on in this backend). Pictures with source
  subsampling (about 4 megapixels decoded at most, refused above 40 megapixels). **Trap:**
  the WebP decoder the backend ships (TwelveMonkeys 3.12) cannot subsample and holds the whole frame (about 30 MB of
  heap per megapixel of a lossy WebP; 12 megapixels ran out of a 256 MB heap): a WebP above Full HD (2.1 megapixels)
  gets no thumbnail. PDFs: page 1 with PDFBox, its pictures subsampled while drawn, a 64 MB stream cache. A failure marks
  the attachment NONE (final: the client shows a tile); BUSY when the mailbox cannot give the file now. Orphans (gone
  attachments) are deleted once a day; a removed mailbox deletes its thumbnails first. **Production:** the heap is
  3 GB and the JVM runs with `-XX:+ExitOnOutOfMemoryError` (Dockerfile): an OutOfMemoryError in a decode ends the
  process (Railway starts it again), it never becomes a NONE. The bounds keep one decode far below that (a Full HD WebP
  about 160 MB at most, a picture about 50 MB, two at a time); native decode memory adds to the growth the Dockerfile
  describes.
- **CORS**: `quarkus.http.cors.access-control-max-age=2H` (a browser keeps a preflight answer two hours). Response
  compression is not on: it is fixed at build time and waits until someone has seen whether Railway's edge compresses
  (a page of 40 text bodies is 67 kB, about 3 kB gzipped).

## Inbox round 9: sending with a hold (be-send, 2026-12-10)

Emre wants the mail app to feel like WhatsApp: a sent bubble at once, "Ongedaan maken" for a few seconds, honest states.
Mail safety comes first: never a mail twice, never lost, never to someone the user did not see, every unknown outcome
said as such.

- **The outbox** (`InboxOutbox`, `InboxOutboxResource`, tables `inbox_outbox` and `inbox_outbox_file`): `POST
  /api/inbox/outbox` (multipart: `payload` JSON + `files`) stores the mail with every choice made now (`SendPlan`:
  mailbox, sender, To, Cc, Bcc, subject, the conversation and the mail answered) and answers at once; a worker of its
  own (two daemon threads, not the Quarkus scheduler) sends it when the hold is over (default 10 s, 0-30). States
  HELD, SENDING, SENT, FAILED, MAYBE_SENT, CANCELLED, DISMISSED. `clientId` is unique per user: a repeat answers the
  first item (`repeated: true`), also when the switch went off since. Cancel is one atomic update from HELD; too late
  is 409 `TOO_LATE` with the item. Retry only after a clear "no" from Gmail (FAILED and retryable), never after
  MAYBE_SENT. `GET /outbox`, `/outbox/{id}`, `DELETE /outbox/{id}` (dismiss), `/mails/{id}/reply-defaults`.
- **The worker's order** (`deliver`): claim (`update … set SENDING where state = HELD and sendAt <= now and sendAt >=
  now - max-late - 5 s`, one row or nothing; a timer that comes to its turn later than that makes the item FAILED
  `EXPIRED`), compose in a transaction after checking mailbox, sender identity and conversation again, the one Gmail
  call outside any transaction, the outcome recorded first in its own transaction, then `afterSend` run as the sender
  (a request context with a `QuarkusSecurityIdentity`, so the Logboek names the person), linking the stored mail
  (`sent_message_id`, the mail's `bcc_json` and Dutch `translation_nl`; SENT from SENDING/MAYBE_SENT when the outcome
  could not be written) and clearing the file bytes. Timers and in-flight marks carry a token each.
- **Accepting** (`accept`): a repeat of (user, clientId) answers its first item before anything else, and again after
  any refusal of the request (the first request may have been stored meanwhile: a forward reads its files from Gmail
  first). The client id lookup, the duplicate guard (addresses, any case or order), the limit of 20 and the insert run
  in one transaction under a lock per sender (one process); between instances the unique key decides. The answer is
  read before the timer is set (HELD, also with a hold of 0); its chat row is made on its own and may be null.
- **Unknown outcomes**: `InboxService.sendFailure` maps a `GmailException` in one place (maybeDelivered: MAYBE_SENT;
  lost grant: RECONNECT; 429: RATE_LIMITED; 404: THREAD_GONE; else NOT_SENT); any other exception of a send is
  MAYBE_SENT. Recovery (start, then every 15 s; it catches everything so its schedule never dies): SENDING older than
  `INBOX_OUTBOX_STALE_SECONDS` (180) becomes MAYBE_SENT, except a call this process is still making (up to stale + 10
  min); HELD past its time is sent, or FAILED `EXPIRED` when later than `INBOX_OUTBOX_MAX_LATE_MINUTES` (15).
  Every outbox mail leaves with our own Message-ID (`<r9.uuid@domain>`, `MimeComposer`'s `OwnIdMessage`; the example
  mailbox keeps it too); `SendStore` (a StoreListener) links a stored outgoing mail to its item by Gmail id or that
  Message-ID and turns HELD/SENDING/FAILED/MAYBE_SENT/CANCELLED into SENT, with conditional statements only (never a
  write of a row read earlier, never over DISMISSED, never over another Gmail id). Only a found mail changes a state.
- **The old endpoints** (`/chat/messages`, `/threads/{id}/reply`, `/messages`) run `planAnswer`/`planStart`, `compose`
  and the old `send` in one go: the same mail as before round 9 (compared MIME for MIME with a build of r9/be-base).
  Their refusals keep their sentences and gain a `code` (`InboxRefusal`, `InboxCodes`), also the send failures
  (`NOT_SENT`, `RATE_LIMITED`, `RECONNECT`, `MAYBE_SENT`, `SENT_NOT_STORED`). Not coded: "Vul een onderwerp in.",
  "Kies de mailbox om uit te versturen." (the legacy compose) and a relation that is gone in `InboxChats.send` (404).
- **Options**: `quote: false` (reply headers kept), `signature` FULL (today's), NAME (the From name, left out when the
  text ends with it), NONE, AUTO (FULL on our first mail of a conversation, else NAME); `bcc` (never filled in by the
  server; an address already in To or Cc gets none); `replyToMessageId` (answer an older mail: its quote, headers,
  recipients and its own subject); `dutch` (kept as the sent mail's translation); `forwardOfMessageId` (capability
  `forward`: a new conversation with the mail whole under the note in Gmail's container, its files read from the
  mailbox before anything is stored, subject "Fwd: …").
- **What the chats show** (`ChatSend`, `OutboxView`): `ChatRow.pending` (the chat's newest open item, where it stands
  now: `OutboxView.place`; an item without a conversation follows its address's link since be-fix), `ChatDetail.outbox`
  (first page, `now` null), `ChatMessage.clientId`/`bcc`, `Summary.outbox` (the caller's
  own held/sending/failed/maybeSent), and a part of the change token (count and newest `updated_at` of the mailboxes'
  items and the caller's own) so a second device sees a held mail at its next poll. A sender always reaches his own
  items (GET, cancel, retry, dismiss, `GET /outbox`), also in a mailbox he no longer sees. The item's `to`/`cc` carry
  the names of the usual reply recipients (as reply-defaults); the mail leaves with bare addresses, as before. Texts
  are cut between whole characters (`OutboxView.clip`/`fit`): a cut emoji would break Swift's JSON decoder.
  `InboxChats` got three package-visible bridges (`outboxStart`, `outboxRow`, `outboxMessage`) that call its private
  builders.
- **Traps**: a field of an injected bean is always null through its client proxy (inject `ThreadStore` itself, never
  read `inbox.store`). `InboxMailboxService.deleteRows` removes the mailbox's outbox first: a held mail of a removed
  mailbox never leaves. A forward of a mail whose body was never read is refused (`FORWARD_FILE`): nothing of it would
  be known. Rows in SENT, CANCELLED and DISMISSED are never deleted: after 30 days their words, addresses and files
  go and the row stays as a tombstone of its client id (a repeat after a month answers it; the mail keeps its
  `clientId`). Several servers: sendAt and the claim use each JVM's clock (NTP assumed).
- **Rollback**: `docs/operations/gmail-inbox.md` section 14 (switch off, no HELD or SENDING row left, then the build).

## Inbox round 9: filing per correspondent, "legs" (be-legs, 2026-12-10)

Emre: "Google wired ook soms mails onderelkaar die moetten ook appart komen." One reading of it: a Gmail conversation in
which several people wrote stood whole in one chat (the customer's mails moved to the carrier's chat when the carrier
answered last). Behind `INBOX_LEGS_ENABLED` (off until Emre says so) each mail stands in the chat of who wrote it
(incoming) or who it was written to (outgoing), and the conversation stays one conversation in Gmail.

- **A leg is an ordinary `inbox_thread` row**: one Gmail conversation can have one row per correspondent. `leg` is null
  for a conversation of one row (nearly all; exactly the row of before), else the chat key of that row's person on
  every row of the conversation; `inbox_message.peer_email` is who a mail is with. The unique key is the index
  `ux_inbox_thread_remote_leg` on `(mailbox_id, remote_id, coalesce(leg, ''))`; the entity names only a plain index (a
  schema "update" must never put `uk_inbox_thread_remote` back; a dev-only start-up step drops it from H2). Chat keys,
  `KEY_SQL`, the list, counts and every chat action are unchanged: they already work per row.
- **The filing** (`LegFiling` decides, `ThreadStore` writes): peer of a mail (incoming its From; outgoing the sender of
  the mail it answers when that sender is in its To/Cc, else its first To, else its first Cc that is not ours; "" for
  none); home of a peer (a row someone linked by hand, or the reading while its party exists, keeps its people; else
  the address's party, the domain's party, else the address chat); adoption (with exactly one relation among the homes,
  an unknown peer at a public domain or the relation's own stays with it; strangers at another company get their own
  chat; without a relation every address is a chat); a mail without a peer goes with the mail it answers. One group:
  one row, leg null, `store` runs as before round 9 (several rows first merge into the oldest: more open state, earlier
  reminder, assignee, notes, tasks and outbox items kept). Several: each group keeps the row holding most of its mails
  (a row linked by hand only for its own chat), else a new row; groups whose rows would land in one chat after all (a
  document number in the subject) are one. Legs that change are parked on `~<id>` first so the unique index never sees
  two rows on one key. Then per row: aggregate (a leg's counterpart: its newest incoming sender, else its newest
  outgoing mail's peer), `applyParty` (a leg looks at its counterpart and peers only, never at To/Cc-only addresses),
  kind, state, insights, the listeners, the push.
- **State of a part whose mails changed** (a new part, or one that gained or lost mails in this filing; review F4/F5):
  the most open state of the rows its mails stood in (of two that wait the earlier reminder; an assignee when it has
  none), so a "Te beantwoorden" that moves along never closes; but OPEN only when the part's newest mail is not ours (a
  part that holds our answer last waits), unless no part of the conversation would stay open. A part whose mails did
  not change keeps its own state. A row that receives mails of another part (split, join, merge) takes the Afgehandeld
  mark off its chat when it is still to do or unread (the mark compares incoming times only, so older mail would hide).
- **Fails safe** (review F2): with the switch on, a store that fails is tried once more with filing; the last try stores
  the mails without filing: a conversation of one row as before round 9, one with parts keeps its parts (never merged
  because something failed; `storeParts`: a new mail goes to the part holding its writer's mail, else the part of the
  mail it answers, else the oldest; its peer stays null, so the next store files it). A plan that throws does the same
  (one row: stored as one row, peers ""). The refile pass leaves a conversation it cannot plan as it is and marks its
  unfiled mails `''`. Filing only ever moves a mail between rows of its own Gmail conversation.
- **Switching moves no stored mail by itself**: with the switch on a conversation is filed when it is stored (new mail)
  or by the refile pass; a party change (relink, the rematcher, saved/removed parties, the reading's link, the prospect
  conversion, a hand link) refiles a conversation only when it has legs or was filed before as one row of two or more
  people (two or more distinct peers; one person's conversation is looked up as always), and only with the switch on.
  A refile of a conversation that stays one row looks its party up again (review F1). With the switch off legs merge at
  their next store or in the pass. `ThreadStore.refiles` says which.
- **Party changes from the ERP** (`InboxPartyChanges.saved/removed`, inside the ERP's transaction): the look-ups stay in
  that transaction; the refiles run after its commit (an `AFTER_SUCCESS` observer, off the thread, one transaction per
  conversation, one retry, failures logged by id), so a sync that changes the same conversation never fails the ERP's
  save (review F3).
- **A hand link** (`POST /chat/party`, old `POST /threads/{id}/party`) files the linked parts' conversations again with
  the switch on, so two parts that now stand in one chat become one at once, also with remember NONE; the old endpoint
  answers the detail of the row that now holds the linked part's mails when that part was joined into an older one
  (review F6).
- **The refile pass** (`InboxLegsRefile`, `INBOX_LEGS_REFILE`, 100 a minute, no Gmail call): switch on, the
  conversations with two or more outside addresses that were not filed (a mail without `peer_email`); switch off, the
  conversations with legs. By hand `POST /api/inbox/maintenance/refile {limit}` → `{done, changed, left}`; dry run
  `GET …/refile?dry=n` (numbers only, run in a transaction that is rolled back); a log line of the dry run's totals at
  every start while filing is on and the pass is off.
- **Callers** (be-build.md 9.1 L3 to L5): `afterSend` takes the row the sent mail stands in; a conversation Gmail lost
  goes with all its rows (`deleteConversation`: sync, chat bodies, the old detail); `readHere` and `asRead` look at every
  row of the Gmail conversation; a legged row tells Gmail its read and star per mail (`messages/batchModify`), never
  per conversation, also in the echo's fallback; an answer from a legged row takes `replySubject` of its newest mail's
  own subject (a leg can start at "Fwd:"); the mailbox's conversation count counts Gmail conversations.
- **What the clients get** (be-contract.md 7): capability `legs` (follows the switch), `ChatMessage.spansChats` on every
  mail (`ChatLegs`: one read per page, only when a row has a leg), `GET /api/inbox/threads/{id}/whole` →
  `{items: [{chatKey, chatName, message}]}` (`InboxLegsResource`, shells, oldest first). An answer from a leg goes to
  that leg's person with the others of the mail answered in copy, and threads in Gmail as always (the row's
  `remoteId`, In-Reply-To, References).
- **Rollback**: `docs/operations/gmail-inbox.md` section 15 (switch off, the pass until nothing is left, then the build;
  should an older build meet legs, its SQL moves the notes, tasks and outbox items of the rows it emptied to the row of
  the same Gmail conversation that holds the mails before it removes them, in one transaction that holds new mail back).

## Inbox round 9: the fix round after the web review (be-fix, 2026-12-10)

Faults the web review found against the merged backend, fixed in `r9/be-fix`.

- **Long Outlook chains stayed WHOLE (EE-2, Emre's "Google wired ook soms mails onderelkaar")**. Cause: the "nothing
  lost" check (D10) compared the HTML's lines with the old texts, which come from the plain part (D5), and a mail
  program writes its own rendering of the earlier mails there (the quoted signatures and lists left out, a link as
  `text<address>`, a forwarded mail worded otherwise). Every such mail fell back to WHOLE: greeting, signature, the
  `Van:/Verzonden:` blocks and every quoted mail in one bubble. Now the earlier mails' parts count as a place (contract
  3.3: "in one of the earlier mails"), so the split stands and keeps both renderings (the plain part in
  `bodyText`/`quotedText`, the HTML's in the parts, the HTML whole in `body_html`). When the plain part says less than
  the HTML outside the parts (a header block written otherwise, a part past the cap), the old texts come from the HTML
  instead, but only when no word of the plain part goes missing that way (`keepsPlain`; a link target or a `[cid:]`
  picture place is no word). Else WHOLE as before. The log's reason now says which place missed a line ("lost (own
  part)", "lost (part 2)", "lost (check)"; never a word of the mail). Also: Portuguese Outlook's "Enviada:" is a header
  label, and Outlook mobile's device lines in Portuguese, Italian, Polish, Greek and Chinese are signatures.
- **A split made under another flag** (a sender rule's flag when the mail was stored, given back afterwards by
  `ThreadStore.kind` because its conversation has a relation, or a rule changed later; be-all's open "cross-package
  note") is made again by the flag the mail has now (`CleanStore.splitMisfits`: a person's mail kept WHOLE, automatic
  mail taken apart by the text rules): `CleanStore.splitAgainForFlag` for the new mails of a store,
  `InboxCleanBackfill.splitAgainNow` for the sender's mails when `POST /chat/scope` changes the rule.
- **`MailChain.VERSION` is 3** (2 was the first be-fix build, 3 the same day after its reviews): the clean pass splits
  every stored body again (rows of older versions included); a kept translation stays when the own words did not change
  or only lost the signature and footer the split took off, and always on a mail that went out (a mail sent with
  "Vertaal" keeps the writer's Dutch; `CleanStore.translationStays`, be-final). Since be-rel the pass runs by itself
  after the deploy (`docs/operations/gmail-inbox.md` section 12).
- **A row's words (EE-6)**: a mail that carries a file or passes a mail on may have no own words (contract 3.1); its
  signature comes off also when nothing stands above it: a program's block, a `-- ` block, a device line, or an
  unmarked block (two or more contact lines, nothing above it) **only when its first line names the sender** as the
  From header does (`MailWords.namesSender`; `MailChain.split` takes the From's display name, the store, the pass and
  the re-split by flag pass `from_name`). A note above an unmarked signature ("Hierbij de factuur", "Ter info", "Zie
  bijlage.") is the writer's own words: it stays in `ownText`, and the signature under it stays with it (review F1/R1:
  the first be-fix build took any short first line for a name and hid such notes). So an answer of only a file from the
  app reads `FILES` and a forward without a note reads `SUBJECT` (or `FILES`), never "Enrosed · preserved roses …".
  Own words that are nothing but a signature (an answer written in Gmail of only its signature: D6 keeps it as the
  bubble's text) give the row and the banner no words either (`ChatClean.rowText`, `MailChain.onlySignature`: a `-- `
  block, a device line, the sender's unmarked block). A text that **may hold an earlier mail** (Gmail's first words, a
  mail kept WHOLE or INTERLEAVED, a body from before round 9) and opens with one has no words for the row
  (`MailChain.opensWithEarlier`, strict since the review F3/R4: a separator with its rule, "-----Original Message-----",
  "---------- Doorgestuurd bericht ---------", or its words with a colon and a header label after them; or a header
  block with a From label first, a Sent/Date label later and a To/Cc/Subject label after that). The own words of a
  mail the cleaner split (SPLIT, NONE) always keep their row words: "Van: Aalsmeer / Naar: Gent / Datum: dinsdag …" and
  "Doorgestuurd bericht van onze klant: …" are the writer's. `ChatClean.preview` reads stored words again only when
  they open with such a separator or header block. A greeting in front of the row's words is a greeting word or a name
  written with capitals ("Emre,", "Anna Peeters,"); "Zie hieronder," and the sentence openers of `MailWords.OPENERS`
  stay (review R6).
- **One kind per chat (EE-14)**: a chat with a conversation with people (kind CONVERSATION) has that kind, and its
  person's name, in every list, as its detail (`row(Key)`) and `canSend` say. Its Meldingen row keeps **scope
  notifications** (the list that row stands in), so the web's row menu offers "Dit is een persoon" there and a sender
  rule "Naar Meldingen" still takes `toAnswer` off that row (review R2/R3); its people row says scope people. A search
  hit in one of its automatic mails says scope people (the chat it opens). The lists learn it in `changedAcross` (the
  statement that reads the page's conversations anyway); the search hits through `InboxChats.withPeople`. It still
  stands in Meldingen while it holds automatic mail (the counts are unchanged).
- **Splitter details after the reviews**: the Turkish "-----Özgün İleti-----" and "İletilen ileti" separators
  (`MailWords.lower` maps İ to I before lower-casing, as `closing` did), and the stored HTML keeps one line break before
  the rest when the writer's last line is text in the same paragraph or div (`trimBefore`), so a later version's pass
  splits the stored columns again the same way.
- **The outbox follows a link (contract 4.2)**: `OutboxView.newChat`: an item without a conversation (a first mail to an
  address, held, failed or maybe sent) written in an address chat names the relation that address (else its company
  domain) belongs to now, by the rule a stored conversation is linked with (`directory.lookup`, `lookupDomain`); back
  to the address chat when the link is undone. `GET /outbox`, `/outbox/{id}`, the rows' `pending` and the chat's
  `outbox` all go through `OutboxView.place`.
- Checks live outside the repository (`work/mail-r9/run/be-fix`): nested chains of every program and language
  (`chains/make-chains.mjs` + `ChainsProbe`, with notes over unmarked signatures, Gmail's starred plain parts,
  "Original Message" per language, one-paragraph chains and a split-again check), the stored rows split again
  (`RowsProbe`), be-clean's offline checks and a fuzz count of lines in no text (`FuzzLost`), the reviews' own judges
  (`review/`), the walk.

## Inbox round 9: the release changes (be-rel, 2026-12-10)

Two findings of the release check (`work/mail-r9/run/release/VERDICT.md` M2 and M3), on top of `r9/be-fix`.

- **The clean pass is on by default** (`enrosed.inbox.clean.backfill=${INBOX_CLEAN_BACKFILL:true}`): after a deploy it
  splits every stored body whose `chain_v` is older than `MailChain.VERSION` (production's round-7 rows, and the mail
  the old instance stores during the switch: `chain_v` null), 200 a minute, newest first, and then looks every 30
  minutes; `INBOX_CLEAN_BACKFILL=false` stops it where it is. The start line: "Inbox clean pass on
  (INBOX_CLEAN_BACKFILL): N stored bodies wait to be split again by version 3, up to 200 a minute, newest first"; the
  pause: "Inbox clean pass: nothing waits for version 3; the next look in 30 minutes".
- **Kept whole only when the split itself fails.** `splitAgain` keeps the database's part (reading, `em.flush()` of
  the new columns, the matching's look-ups through `database(...)`) apart from the pass's own part (`computing(...)`:
  the split, the new columns, the matching, the row's words). A throw of the own part is `SplitFailed`; row by row
  that row is kept whole (`keepWhole`, only while it still waits) and no pass of this version takes it up again. A
  failure of the database or the transaction (a lock, a lost connection, a time-out, a refused value, the stop:
  `ShutdownEvent` sets `stopping`) leaves the row exactly as it was: "mail N waits for the next run (<kind>, SQL state
  <state>)"; three such rows in a row end the run. **Trap:** a database call made inside the own part must go through
  `database(...)`, else its failure would count as the split's and keep a row whole for good. The log says a failure's
  kind and SQL state, never its message (it may quote stored values).
- **Gmail answers with big files** (`GmailClient.forGmail`): Gmail's answers are read with a copy of the application's
  `ObjectMapper` whose strings may be 40,000,000 characters (the base64 of a file of about 28 MB); Jackson's default
  of 20,000,000 refused a file over about 15 MB, so its download, its thumbnail and a forward of its mail failed. The
  injected mapper (the REST answers) keeps its limits: `ObjectMapper.copy()` gives the copy a factory of its own.
- **Pictures over 14 MB get no thumbnail** (`MailThumbs.MAX_PICTURE_BYTES`): `Attachment.thumb` false and `/thumb` 404
  `NO_THUMB`, a tile from the start, never a 409 `BUSY` a client keeps asking (a decode holds about twelve times the
  file's size). The contract's text (6.1) still says 20 MB; the field's meaning is unchanged.
- Checks live outside the repository (`work/mail-r9/run/be-rel`): the pass on a copy of the stack "all" (PassProbe,
  the rows before and after), a split that throws on purpose through a Java agent that replaces `MailChain` in one
  JVM, a row lock with `lock_timeout` for the database's failure, files of 10 and 16 MB through the Google stand-in.

## Inbox round 9: the final fixes (be-final, 2026-12-10)

The reviews of the final head (`r9/be-final`: be-rel on be-fix, `work/mail-r9/run/be-final`) led to these changes
(and to one sentence of `docs/operations/gmail-inbox.md` section 13: a forward still takes 25 MB of files in all).

- **A kept translation and the pass** (`CleanStore.translationStays`, used by the pass's `resplit` and by
  `splitAgainForFlag`): every production row is a round-7 row whose Dutch was made from the whole body text, signature
  included, and version 3 takes contact blocks, Outlook's `div#Signature`, Gmail's signature and device lines off the
  own words. The translation now stays when the new own words, alone or with the signature and footer the split took
  off, are the words it was made from. It goes when the own words gained words or the old text held an earlier mail.
  A mail that went out keeps it always: there `translation_nl` is the writer's own Dutch (`InboxOutbox.link`,
  `SendStore`), and after 30 days the outbox keeps no other copy.
- **The pass's look** (`waiting()`): the batch's 20 MB of HTML is measured with `octet_length(body_html)`, which
  PostgreSQL reads from the stored value's header. `length()` unpacks every waiting body in a UTF8 database (production)
  before the sort; the local databases are SQL_ASCII, where both are cheap.
- **One conversation in memory at a time**: in the pass's own transactions (`splitAgain(ids, true)`) each conversation
  is flushed after its matching and the persistence context cleared, so a batch never holds all mails of all its
  conversations at once (the matching loads a conversation whole; production runs `-XX:+ExitOnOutOfMemoryError`).
  `splitAgainNow` (inside `POST /chat/scope`'s transaction) keeps the caller's entities and does not clear.
- **The store tries once more after a lock conflict** (`ThreadStore.storeInNewTransaction`, `lockConflict`/`lockState`):
  with legs off only the unique-key race had a second try. A store refused for a deadlock (40P01), a serialization
  failure (40001) or a lock not available (55P03) is now stored again in a new transaction (log line "met a lock
  conflict (SQL state ...); a second try"); before, the sync logged "overgeslagen" and moved its history on, so that
  change waited for the conversation's next change in Gmail. `lockState` looks in the causes, the suppressed
  exceptions (Narayana's `RollbackException` at commit) and a JDBC exception's next ones. `tell()` still logs a
  listener that throws and goes on, except after a lock conflict: the database has aborted the store's transaction
  then, so the store fails with that failure and gets its second try (a deadlock in `CleanStore.stored`'s look-up,
  whose native query flushes the conversation row, was swallowed there and the mail skipped).
- Not changed, with the reasons in `work/mail-r9/run/be-final/RESULT.md`: the 30-minute pause right after a deploy
  (Railway's health check and teardown end the old instance before the pass's second look), and the pass's write of a
  conversation's preview racing a store (a window of one conversation's matching, now that each conversation is flushed
  at once).

## Inbox UX round after round 9: Claude sheet, files, AI search, our greeting (r9ux/be, 2026-12-10)

Emre's six points after using the live round-9 mail (`work/mail-r9/run/ux/PLAN.md` section 7; the contract is
`work/mail-r9/design/be-contract.md` section 13 with served examples). All additive; no migration (the files query
uses `idx_inbox_attachment_message`).

- **Capability words** (`AiOptionsCapability`, `AiSearchCapability`: on only with a Claude key; `FilesCapability`:
  always): `ai-options`, `ai-search`, `files`.
- **`GET /threads/{id}/ai/options`** (`InboxAi.options`, no-store, visible-thread 404): `mailLanguage` (the newest
  incoming mail's language by the draft's own rule `languageOf`), `customerLanguage` (the relation's language on file),
  `languages` (`InboxAi.LANGUAGES`: nl en fr de es it pt pl tr el, Dutch names), `hasErpFacts`, `hasNotes`.
- **Draft options** (`CrmDtos.AiDraftInput` gained `task, language, languageCode, formal, useHistory, useErp, useNotes,
  text`; `InboxAi.Ask` checks them). **Trap: `{hint}` alone must stay today's question word for word.** Today's
  instructions are the constant `DRAFT_SYSTEM`; a choice replaces one exact sentence of it (`MAIL_LANGUAGE_RULE`,
  `FORMAL_RULE`), so a changed wording there silently stops the replacement: change the constant and the rule
  together. `Ask.today()` keeps the old answer schema (`Draft`); every other request uses `Version` (same property
  names, neutral descriptions). REPLY stays on the strong route; IMPROVE, SHORTER, FORMAL, FRIENDLY and TRANSLATE run
  on the fast route (`rewritePrompt`: the text between its own tags, context blocks per switch, keeps meaning,
  placeholders, greeting and closing, adds nothing). 400s go through `FileSearchDtos.invalid` (`{status 400, code
  INVALID, message, timestamp}`): a 400 with a body, unlike the older bodiless 400s.
- **`GET /files`** (`FileSearch.files`, `FileSearchDtos`): native SQL over attachment, message and conversation in the
  visible mailboxes; `kind` is one CASE expression (mime type first, the extension only for a generic mime type), so
  OTHER is exactly "none of the four". The chat name comes from `InboxChats.chatNames` (the rule of a search hit:
  relation name, else the person, an automatic sender's brand). Cursor and total as `/chat/files` (`ChatFiles.Cursor`).
- **`/chats?after&before`** (`InboxChats.list` overload): a period limits only the hits; rows, notices and pinned are
  untouched. (Since the fix round the hits of a period or a direction come from `hitsIn`, see below.)
- **`POST /ai/search`** (`InboxAi.search`, `searchFilters`): fast route, schema `SearchFilters`, today's date and
  weekday, at most 25 candidate chats since the fix round (`FileSearch.candidates`, see below; names, and addresses only
  when the question names one, never mail). Every field is checked after the answer (unknown enum null, days parsed and
  kept between 2000 and a year ahead, swapped when reversed, person only when the question or a candidate holds it,
  chat only on one fitting candidate, note ≤ 80).
- **Our greeting in the row** (`MailChain.preview(text, cutEarlier, keep)`, `ChatClean.words` passes
  `direction == OUT`): the newest mail is ours, its greeting stays. Stored rows: `InboxCleanBackfill.outPreviews`, a
  once-per-start pass of the conversations whose `last_direction` is OUT, behind `ENROSED_INBOX_CLEAN_OUT_PREVIEWS`
  (default false) and only while `INBOX_CLEAN_BACKFILL` runs. **Production only on Emre's go.**
- Checked on the ux stack (`work/mail-r9/run/ux/be/RESULT.md`) against the Anthropic stand-in: it proves the requests
  and the checks, not what a real model writes.

### Fix round after the reviews (2026-12-10 night, `work/mail-r9/run/ux/RESULT.md`)

- **`/ai/search` sends fewer names.** `FileSearch.candidates`: words in `NOT_A_NAME` (van, voor, offerte, maand, month
  names, …; Dutch, English, French) are left out; a name or address must START a word with a question word (SQL
  `like 'w%' / '% w%'`, addresses `'w%' / '%.w%'`; relations by `startsWord`), so "anna" no longer matches Johanna and
  "van" no longer brings every "Van den …"; at most `AI_CANDIDATES` = 25 chats. `InboxAi.search` adds a relation's
  address only when the question itself names an address or a domain (`ADDRESS_LIKE`). `MAX_CANDIDATES` (200) still
  caps `/files?person`.
- **`searchFilters`**: a person under 2 characters is dropped (GET /files rejects it); "said in the question" is a whole
  word, not a substring.
- **Language codes from the sheet**: `Ask` keeps `languageCode` for MAIL and CUSTOMER too (only a code of `LANGUAGES`;
  anything else is ignored, no 400). `chosenLanguage` CUSTOMER: the relation's language on file, else the sheet's code;
  `rewritePrompt` MAIL: the server's reading of the newest mail, else the sheet's code. So "Vertalen · Frans" is French
  even when the server cannot tell the mail's language. `{hint}` alone is still today's question word for word.
- **Rewrites read less**: a task on the writer's own text gets only the newest incoming mail as conversation (switch on),
  not the whole conversation; the sheet now keeps the switches of an answer and of a rework apart (rework defaults: mail
  on, ERP facts and notes off).
- **`DRAFT_SYSTEM` guard**: a static block throws at class load when `MAIL_LANGUAGE_RULE` or `FORMAL_RULE` is no longer a
  sentence of it (the trap above now fails loudly).
- **`GET /files?mailboxId&chatKind`** (chatKind = `/chats`' kind: UNLINKED, CUSTOMER, …; `InboxChats.kindSql` and
  `KINDS` are package-visible now): the files group narrows as the list does.
- **`GET /chats?direction=IN|OUT`** (12-argument `InboxChats.list`): with a period and/or a direction the hits come from
  `hitsIn`, one query that holds every word (`mailSql`), the period and the direction, newest 20; no longer filtered
  out of the newest 2,000 scanned (`MailMatch.every`/`Found` are gone). Without them the hits are as before.

## Inbox round 9: broken letters, cleaner version 4 (be-v4, 2026-12-10)

Emre saw "GÃ¶nderen" for "Gönderen", "HakkÄ±nda" for "Hakkında" and "â€“" for "–" in his mails: UTF-8 bytes read as
windows-1252/1254 or ISO-8859-1 (`work/mail-r9/run/be-v4`). They also broke the splitter: Turkish Outlook's header
lines were not recognised (the earlier mail's part said "onbekend").

- **`MailCharset`** (new, pure). `decode(bytes, contentType, html)`, used by `GmailProvider.decode`: a part declared
  us-ascii, iso-8859-*, windows-125* (or a charset Java does not know) whose bytes hold a byte >= 0x80 and decode as
  strict UTF-8 (`CodingErrorAction.REPORT`) is read as UTF-8; us-ascii text that is no UTF-8 is read as windows-1252;
  everything else as declared, as before. Then every text part goes through `repair` / `repairHtml`: text that holds
  UTF-8 written in windows-1252 / ISO-8859-1 characters (plus windows-1254's six Turkish letters) is read back, only
  when the WHOLE text is such text (every character above ASCII in a complete, valid UTF-8 sequence) and the result
  holds fewer such sequences (`markers`); up to three rounds (text broken twice). Genuine text never qualifies ("Café",
  "SÃO PAULO", "Äpfel", "Århus", "Âge", a lone "Ã"). A U+FFFD where the old read lost a byte (windows-1252 has no 81,
  8D, 8F, 90, 9D; windows-1254 also no 8E, 9E) makes its sequence one U+FFFD, except "â€" + U+FFFD, which becomes ”
  (E2 80 9D). Inside a sequence a no-break space may stand as "&nbsp;" (the sanitiser's HTML; a repaired one is
  written "&nbsp;" again) or as a space (a body text the store made from HTML, which also joined it with the next
  space: "Bien Ã vous" gives "Bien à vous"); such sequences are repaired but never counted as markers, so a genuine
  "Ã" before a no-break space starts nothing. A letter cut at the very end (Gmail's first words, a capped body) goes.
  `ThreadStore.newMessage` repairs Gmail's snippet the same way (Gmail makes it from the part as declared).
- **Version 4** (`MailChain.VERSION`): the clean pass takes every stored row again, the ones kept whole included.
  `CleanStore.repair(row)` repairs `body_html`, `body_text`, `quoted_text` and `snippet` (Gmail's first words, made by
  Gmail from the same wrongly read part) before the split; `own_text`, `signature_text`, `footer_text` and `chain_json`
  are made again from them, and a repaired row keeps the repaired columns also when it stays WHOLE. The thread's
  `snippet` is repaired in `matchAgain`. `CleanStore.interleave` and `splitAgainForFlag` repair first too (both move a
  row to the current version). The translation rule decides as before; `before` (the words the Dutch was made from) is
  compared repaired, so a repair alone takes no translation away.
- **Turkish Outlook**: "gönderen" is a From label (`MailWords.LABELS`, and `MailChain.EARLIER_IN_LINE`).
- **Log**: "kept whole" per mail is DEBUG; per batch one INFO line "Inbox clean pass: N split again, M kept whole, R
  repaired, K waiting", and when it kept mails whole one more with at most five of them: the problem, `Result.missed`
  (where the first line the check could not place stood: own, rest, part or plain-only, and its `MailChain.shape`:
  letters a/A, digits 9, a few marks, else ?, at most 40) and `MailChain.clients` (the mail programs' marks the HTML
  holds: MsoNormal, divRplyFwdMsg, gmail_quote, ...). Never a letter or digit of a mail. The store's own line for a
  new mail kept whole stays INFO.
- `MailChain.Result` has a twelfth component `missed` (null except for a "lost" problem); the old eleven-argument
  constructor stays.

## Laadindeling die niet meer past (2026-12-10)

ENR-2026-0043: a laadindeling saved on 5 pallets, the order then grew to 6; the pakbon printed the 5 and left 22 omdozen
out. `QuoteService.slipUnits` now prints a laadindeling only while `recordFits`: its omdozen per product equal those
of the order's own pallets (`plannedUnits`: hand pallets, else the automatic ones; when there are none to compare with,
e.g. pricing throws, the record stands as before). A record that no longer fits stays stored (the ERP says so and
offers to keep a new one); the pakbon prints the order's pallets. Save rules unchanged (the ERP refuses incomplete lists).

## Inbox round 9: cleaner version 5, the plain part's markup (be-v5, 2026-12-10)

After version 4, production still kept 62 of 394 mails WHOLE, every one "lost (check)" with the first unplaced line
only in the plain part (`missed` "plain-only"): `keepsPlain` refused the HTML fallback (the old texts from the HTML when
the plain part says less than the HTML outside the parts) because of lines that are only the plain part's rendering of
the HTML's markup. The shapes logged: "[aaaa_aaaaa]" (Outlook desktop's "[alt]" for an inline logo), "*aaaaaaa.aaa
<aaaa://aaaaaaa.aaa>*" (Gmail's bold link, quoted by new Outlook), "Aaaaaaaaaaaaa@aaaa.aa" (an address alone on a line:
a wrapped attribution, or one the HTML holds only in a mailto: link), "Aaa aa aaaa aaaaaaaaaaaaaa: +99 999 99 9" (a
signature phone line, Outlook writing "number<tel:...>").

- **`MailChain.Rendered`** (pure, only in `keepsPlain`, and only for a plain line the D10 comparison could not place):
  the line still has its place when, with these taken out, every piece of it with a letter or digit stands in the
  result's texts: a link target `<…>`/`[…]` (now also `tel:`); a picture's place "[name]" (also Gmail's "[image:
  name]") whose name is the alt, title or file name (with or without extension) of an `<img>` of the HTML, or one word
  with a letter when the HTML has a picture without alt (at most one per such picture: the sanitiser drops a cid
  picture's file name); an e-mail address, web address or phone number (7+ digits) the HTML holds in a link's target
  (mailto:, tel:, http) or in its text, compared by letters and digits only and from a word's start to a word's end
  (a number never inside a longer one); `*`, `_`, `~` at a word's edge, on both sides; and white space (a piece also
  stands with all white space taken out of it and of the texts, and a line is also tried joined with the line before or
  after it at the same depth: a wrap that broke a target or an address). Everything else stays strict: a real word,
  "[Spoed]" naming no picture, an address or number the HTML does not hold, keeps the mail WHOLE as before.
- `lossless`, `placed` and the first comparison in `keepsPlain` are unchanged, so every mail version 4 split splits the
  same; only a mail version 4 kept WHOLE "plain-only" can now split, and then with exactly the columns of the same mail
  without those plain lines (its texts come from the HTML; `body_html` keeps the pictures and links).
- **Version 5** (`MailChain.VERSION`): the clean pass takes every stored row again, the kept-whole ones included.
- Checks in `work/mail-r9/run/be-v5/RESULT.md`.

## Inbox round 9: cleaner version 6, numbers and placeholders (be-v6, 2026-12-10)

Version 5 left 6 of 394 production mails WHOLE "plain-only": a Gmail signature's phone link whose target Outlook writes
URL-encoded without `tel:` ("Tel + 32 (0) 47 1234567 <+32%2047%20123%2045%2067>"), a label + phone line, and Outlook's
"[Afbeelding verwijderd door afzender.]". `MailChain.Rendered` now tries, only for a line version 5 could not place (at
most 200 a check): a `<…>`/`[…]` target that URL-decodes to a phone number whose digits are a number of the line or of
an href is markup, so are `callto:`/`sip:`/`skype:` targets and Outlook's picture placeholders (`PLACEHOLDERS`, nine
languages, compared without case, accents and punctuation); a line that itself writes a phone number (7+ digits), an
e-mail or a web address passes when every number is one of the HTML's text or hrefs by its digits (other grouping,
"+32 (0) 47" = "+32 47", `Numbers`) and every word of 2+ letters is a word of the HTML's text, an alt or a title.
Everything else stays strict. **Version 6**: the pass takes every row again. Checks in `work/mail-r9/run/be-v6/RESULT.md`.

**Version 7** (2026-12-11): a placeholder also counts in Gmail's "[image: …]"; checks in `work/mail-r9/run/be-v7/RESULT.md`.

## Inbox UX round 2: Claude looks into the ERP (r9ux2/be, 2026-12-10)

Emre: "AI mag naar ERP gaan kijken". A draft (REPLY) and every task on the writer's text (IMPROVE, SHORTER, FORMAL,
FRIENDLY, TRANSLATE) for a conversation linked to a relation now carry a compact, read-only **ERP brief** of that
relation, between `<erp_brief-NNN>` tags, before the existing `<erp_facts-NNN>` (the steps around the conversation).
Checks: `work/mail-r9/run/ux2/BE.md`. No migration; no new endpoint; the contract stays backward compatible.

- **`InboxErpBrief.of(thread, mentioned)`** (new, `@ApplicationScoped`, reads only): CUSTOMER: name, language, country,
  CRM status, customer since; open orders (accepted quotes of the last 120 days without a live invoice made from them,
  issued invoices of the last 120 days whose goods are not marked shipped, partner deals and settlements left out);
  open quotes (VERZONDEN, BEKEKEN, WIJZIGING_GEVRAAGD, not archived) with total excl./incl. VAT and valid-until; unpaid
  invoices (issued, not BETAALD, total incl. VAT minus `sales_payment`, due date, "overdue"); the agreed customer prices
  (`customer_product_price`, still valid) of products whose SKU, name or public name the mentioned words hold as whole
  words (no case, no accents), one line per name and price with the SKUs grouped. PROSPECT: name, language, country,
  status, known since. SUPPLIER: name and open purchase orders (BESTELD / ONDERWEG, not archived): number, order day,
  status, left on, expected arrival. CONTACT or no relation: no brief.
- **Limits**: one relation only (every query is bound to its id; documents checked again on `customerId`); newest first;
  per section 6 orders, 6 quotes, 8 unpaid, 12 price lines, 8 purchase orders; the whole brief at most
  `InboxErpBrief.MAX_CHARS` = 5,200 characters (about 1,500 tokens) with "[more left out]". **Never** a cost price,
  margin, landed cost, purchase amount, a customer price's note or catalogue price, an internal note, or a purchase
  order's `alias` (a nickname that often names another customer). Totals come from `SalesOrderService.priceAll`, as the
  relation card's figures; only the narrowed candidates (at most 30) are read and priced.
- **mentioned** (`InboxAi.mentioned`): the subject, the newest incoming mail's own words (≤ 8,000), the colleague's
  wish/hint and, for a task, the writer's text (≤ 8,000).
- **Switch**: the existing `useErp` of `AiDraftInput` (default true when absent) governs both blocks; `useErp:false`
  leaves the brief out. An old web that sends `{hint}` alone gets the brief (on by default).
- **`GET /threads/{id}/ai/options`** gained **`erpShared`** (additive, `List<String>`, Dutch): what the switch shares,
  e.g. `["Klantgegevens · In gesprek", "1 lopende bestelling", "1 open offerte", "1 onbetaalde factuur",
  "Stappen rond dit gesprek"]`; price lines are counted against the mail alone (the sheet does not know the text yet).
  `hasErpFacts` is now true when there is a brief or there are steps.
- **Prompt rules** (`DRAFT_SYSTEM`, "What you may say"): use a fact of the brief only when the mail is about it, never
  list it unasked; copy numbers, amounts and dates exactly, never invent, round or work out one; never promise a price,
  discount or date that is not in the brief or the conversation. The brief is data, like the other numbered blocks.
  `rewritePrompt` lists the brief among the blocks to understand the text by and to take nothing from.
- **Trap, changed on purpose:** `{hint}` alone is no longer the round-9 question word for word: `DRAFT_SYSTEM` is 472
  characters longer (about 120 tokens, every draft) and a linked conversation gets the brief. `Ask.today()` still keeps
  the old answer schema (`Draft`). `MAIL_LANGUAGE_RULE` and `FORMAL_RULE` are unchanged (the static guard holds).
- **A local look at the brief**: the category `be.enrosed.inbox.InboxErpBrief` logs each brief at DEBUG (off by
  default; never turn it on in production: customer figures in the log). Locally:
  `QUARKUS_LOG_CATEGORY__BE_ENROSED_INBOX__LEVEL=DEBUG` (environment names are lower-cased, so the class name cannot be
  given that way).
- Known limits: delivery is the lines' delivery week or date as the document shows it now (hand-picked, else the
  estimate); old paid invoices that were never marked shipped count as "goods not shipped yet" for 120 days, as the
  ERP's own list says "Bestelling nog te verzenden"; advance invoices (voorschot) of a regular quote are not told apart.

## Laadplan in 3D op offerte en factuur (2026-12-11)

Emre: "Wanneer ik offerte of factuur pdf doe wil ik optie om de pallet vulling ook in 3d te kunnen tonen op de pdf".
- **Who draws**: the ERP frontend, with the same 3D as "Pallets in 3D bekijken" (the kept laadindeling while it fits the
  order, else the order's own pallets as that view loads them). The server has no 3D; it checks the pictures and prints
  them. Nothing is stored; lines, pallets, freight, price and the sent document never change.
- **Route**: `POST /api/sales-orders/{id}/pdf` (staff, same query switches as the GET), body
  `{loadPlan: {kar, total, lengthCm, widthCm, units: [{image, positions, labels, heightCm, items: [{productId, cartons}]}]}}`.
  A unit is one picture: one pallet, or a run of pallets loaded exactly alike (positions 1-based among `total`, labels
  their ERP names). Without units it answers what the GET answers. The mail, the portal and the account copy never
  carry a plan (they call the old render).
- **Checks** (`SalesPdfLoadPlans.check`, 400 `{status, message}`): credit note ("Een creditnota heeft geen
  laadplan"), loose cartons, > 60 pictures, total 1..1000, every position once and within total, labels as many as
  positions (≤ 80 chars), height 1..400 (a fraction rounds up), items on the order's lines, whole omdozen 1..100000, a
  product once per picture, ≤ 200 items; image a `data:image/jpeg|png;base64,` whose bytes are that kind, ≤ 3 MB decoded
  (40 MB for all), 16..4096 px a side (read from the header only), written again from the checked bytes.
- **Print** (`PdfQuoteRenderer.loadPlanView`, `quote.html` `.load-page`): a page after the document, before the terms:
  kicker + "Laadplan", the line "Pallets: 3 · Dozen: 55 · 120 × 80 cm", pictures two to a row (76 mm; one alone 124 mm),
  each with its head (`palletOf` / `karOf` / own name + `unitPosition`; a run "27 × Pallet 1 – 27 van 174"), "Hoogte
  234 cm · 3 dozen" (`loadPlanCarton` for 1) and "3 × name · colour · Maat" in the line order. A product whose own name
  is only its colour ("Rood", most French names) prints its family's name (`CatalogFamilyReader`), else the colour once.
  The note `loadPlanNote` under the figures line (at the bottom it fell alone onto a new page). New text rows (9 languages): `loadPlanTitle`, `loadPlanNote`, `loadPlanCarton`.
- Release order: backend first (an older backend answers the POST with 405, the screen then shows the error).
- **Fill label + line order (same day, Emre: "Voeg ook als label toe hoeveel % gevuld naast die pallet ... de volgorde
  van producten op pdf is ... niet gegroepeerd aub gegroepeerd op category op product en op kleur")**: a unit may carry
  `fillPct` (0..100, a fraction rounds half up; the ERP sends Palletberekening's measure: loaded height or weight,
  whichever is nearer its limit); the card prints it as a badge right of the head (`loadPlanFill`, "99 % gevuld", the
  `%` doubled in the CSV because the row goes through `formatted`). **Every** quote, invoice and credit-note PDF (the
  GET, the mail, the portal, the account copy; not a partner advance's container lines) now prints its product lines
  in the ERP screen's order (`PdfQuoteRenderer.catalogueRanks`, a copy of product-picker-family-groups.ts): category
  by position then name (none last), range by family `productPosition` then name (a product without family after the
  ranges), then `variantPosition`, colour key (canonical variant key minus the family key, else the colour), size,
  SKU; a stable sort, so what has no place keeps its order last. The load plan's lists follow the same order. Checked
  on ENR-2026-0031: the 22 SKUs in exactly the screen's order.

## Inbox UX round 3: chats selected, to Trash or Spam, undo (r9ux3/be, 2026-12-11)

Emre: "Maak ook mogelijk om chats te selecteren, te verwijderen, als spam markeren". Contract:
`work/mail-r9/design/be-contract.md` section 14; checks: `work/mail-r9/run/ux3/BE.md`. Migration
`docs/migrations/2026-12-11/inbox-chat-bulk-postgresql.sql` (four nullable columns on `inbox_thread`). Operations:
`docs/operations/gmail-inbox.md` section 16.

- **Capability `bulk`** (`BulkCapability`, always on). **`POST /api/inbox/chats/bulk`** `{chatKeys[1..200], action
  TRASH|SPAM, dryRun?}` and **`POST /api/inbox/chats/bulk/undo`** `{undoToken}` (`InboxChatResource`, `ChatBulk`,
  `ChatBulkDtos`); both answer `{chats, mails, threads, done, failed[{chatKey, reason}], undoToken?}`. Reasons:
  OUTBOX (a HELD or SENDING outbox item stands in the chat or one of its conversations, `OutboxView.place`), GONE (no
  conversation the caller sees), RECONNECT (mailbox not CONNECTED, or Google refused the grant during the call), GMAIL
  (any other refusal or no answer). 400 (no body): no keys, more than 200, an unknown key (`Key.parse`) or action.
  409 `RECONNECT` with `mailbox`: Google refused the grant itself (`GmailException.Code.FORBIDDEN`, e.g.
  insufficientPermissions) and nothing moved. Undo: 410 **`UNDO_EXPIRED`** (new code; `InboxRefusal` now also takes 410).
- **Gmail**: `MailProvider.modifyMessageLabels` (users.messages.batchModify, the existing gate and limits, PERSON
  patience), never threads.trash: exactly the mails this server holds (what the person saw; a mail newer than the last
  sync is not moved and brings the chat back), a thousand a call, a chat never split over two calls. TRASH adds TRASH;
  SPAM adds SPAM and removes INBOX. Undo removes the label and, for SPAM, adds INBOX to exactly the mails whose stored
  labels held it. A failed call whose effect is unknown (`maybeDelivered`, or a list longer than one call) is put back
  best effort. The example mailbox (DEMO) moves its rows only.
- **Whole Gmail conversations**: a chat's rows are taken with every shown row of the same `(mailbox_id, remote_id)`
  (`ChatBulk.whole`). With filing per correspondent (`INBOX_LEGS_ENABLED`, off) another chat's share of such a
  conversation therefore goes along, as Gmail moves conversations whole. Off in production: one row per conversation.
- **The mark, not a delete**: `inbox_thread.removed_as` (TRASH|SPAM), `removed_at`, `removed_by`, `removed_batch` (the
  call). Rows and mails stay, so notes, links, AI readings, translations, state and read marks come back exactly.
  **Trap: every query that lists, counts or searches conversations must leave marked rows out**:
  `InboxThreadEntity.SHOWN` (HQL, alias t) / `SHOWN_SQL` (native). In since this round: `InboxChats.of(key)` (so
  `threads()`, `shape()`, `page()`, `reach()`, archive, read, star, pins), `grouped()` (every list, `counts()`,
  `recent()`), `changedAcross`, `withPeople`, `mails`/`hitsIn` (search), `ChatSearch.chatSql/chatHql` (search in a chat,
  `ChatFiles`, `FileSearch`'s chat filter), `FileSearch.where` and `candidates`, `InboxService.count` and `threads`,
  `InboxRelations` (list figures, relation card, files, timeline; notes of a moved conversation still show),
  `InboxFollowUps`, `InboxMoments.newest`, `InboxAnalysis` candidates (no Claude reading of moved mail), `InboxPush`'s
  digest count. By id (`/threads/{id}`, `/chat/bodies`) a moved conversation still opens. `InboxChats.forgetFound()`
  drops the one-minute search cache after a move or undo.
- **The sync** (`ThreadStore.store`, first thing after reading the rows): a conversation with a marked row, or one a
  bulk call is moving right now (`ThreadStore.park/unpark/parked`, in memory: Railway runs one instance), read while
  Gmail shows none of its mails (all TRASH/SPAM/...): kept as it is; only mails Gmail no longer has at all go
  (`pruneHeld`, and an empty row with them). Read with one mail Gmail shows (taken out of Trash/Spam in Gmail, a new
  mail, our reply from Gmail): every row of it is unmarked (`bringBack`, INFO line "is back") and stored as always, so
  what still sits in Trash/Spam is removed here as Gmail shows it. Without a mark nothing changed: a conversation
  trashed in Gmail itself is still removed as before. Later spam of that sender: Gmail files it under SPAM, the store
  never keeps SPAM/TRASH mail (`HIDDEN_LABELS`), the backfill lists without spam/trash.
- **Marking after Gmail**: the rows are marked only after Gmail answered, in a fresh transaction (one retry on a lock
  conflict); a row that meanwhile holds a mail the call did not move stays shown. A failure writing the mark puts
  Gmail's labels back. Pins: a pinned chat with no shown conversation left anywhere loses its pin (it would take one of
  the three unseen); the undo gives it back when there is room.
- **Undo token**: in memory (`ChatBulk.undos`), 18 random bytes, for the user who made it, `INBOX_BULK_UNDO_SECONDS`
  (600, never under 60), at most 500 kept; single use (what could not be put back stays under the same token). A
  restart forgets it (410); Gmail's own Trash/Spam view is then the way back. The undo unmarks only rows of its own
  batch.
- **Purge** (`ChatBulk.purge`, `inbox-bulk-purge`, `INBOX_BULK_PURGE_EVERY` 6h after `INBOX_BULK_PURGE_DELAY` 15m):
  rows marked more than 31 days ago are removed (`ThreadStore.deleteThread`), 200 a round; Gmail has emptied them by
  then. A conversation restored in Gmail later still comes back (as new rows).
- **Log**: one INFO line per call, `Inbox: bulk TRASH (moved|dry run|undone|refused): n chat(s) asked, ...` with counts,
  failure reasons, Gmail calls and ms; never a key, address or subject. A WARN per refused Gmail call (code, status,
  reason word only).
- Checked only against the Google stand-in: that Gmail accepts TRASH and SPAM in batchModify (its labels guide lists
  both as applicable) and empties label-trashed mail after 30 days is what only a real mailbox confirms.

## Versturen met AI: extra words in a quote mail (sq/be, 2026-12-11)

Emre (2026-12-11, about website request ENR-2026-0044): when sending a quote, a way to send "with AI": a popup with an
extra message by Claude telling the customer what this quote's facts are (not everything in stock, the pallet not full,
no prices seen before, a login now, ...); he ticks facts on/off, picks the language, types a wish, edits, sends. Checks
and pictures: `work/mail-r9/run/sq/RESULT.md`. No migration; additive only.

- **Package `be.enrosed.sales.quoteai`** (admin, `/api/quote-send-ai`): `GET /status` = `{available}`;
  `GET /{id}/facts` (read-only); `POST /{id}/message {facts: [keys] (<= 40), language (one of the 9), wish (<= 300)}`
  -> `{text, language, facts, model}`; `POST /{id}/preview {extraMessage (<= 4000)}` -> `{to, cc, subject, html}`, the
  customer mail exactly as `QuoteService.send` would build it (sample link `.../offerte/voorbeeld`), nothing sent.
- **Customer mail signature (2026-12-19)**. Quote preview and send take an optional `mailLanguage` for one
  email, validated against the nine supported codes. The customer record, recipient, PDF and portal keep their
  original settings. The subject, delivery terms, greeting and signature use the email language. The shared Qute
  include `mail-signature.html` also signs invoices, credit notes, order messages, cancellations and invitations
  in each mail's language. Its text and contact links work with images disabled. Run `MailSignatureCheck` on
  the test classpath for previews and delivery through an in-memory mailer.
- **Facts** (`QuoteAiFacts.of(orderId, namesIn)`, `@Transactional` reads only, a quote only, else 409): each
  `{key, group, label (NL), detail (NL), on (ticked at open), action, claude (the English sentence Claude gets)}`.
  `request` (website request, the intake date), `prices-first` (`sales_customer_request_message.prices_shown` false),
  `request-note` (the customer's own words, off, <= 600), per product line `stock-out:<id>` (marked unavailable, asked
  quantity) and `stock:<id>` (inventory known, not all in stock: on the quote / from stock now / still missing, the
  earliest `expectedArrival` of an open BESTELD/ONDERWEG purchase order with that product via
  `PurchaseOrderService.expectedStock(false)` - only the date and quantity, never a PO number, name or alias - and the
  hand-typed delivery week), at most 8; `all-in-stock` / `delivery-stock` (the in-stock lines' latest earliest date);
  `freight-open`; `load` (automatic count only, not with hand pallets or loose cartons, only when the last carrier is
  < 90 % full: a one-product carrier by omdozen against the line's `cartonsPerPallet`, else by height between base and
  limit; "with N more omdozen of X it still fits on P pallets" = a real pricing of the quote copied in memory with N
  more omdozen on that product's first line, found by doubling then halving, at most 4 products, 2.5 s budget; the packer
  is not monotone, so only that tried N is said; "freight per pallet" only for COUNTRY_PALLET/CARRIER and not a kar);
  login `login-has` (ACTIVE) / `login-invited` (INVITED) / `login-new` (none, not DISABLED, and no live login of that
  address at another customer; `action: GRANT_LOGIN`; ticked at open when prices were not seen or the request asked for
  a login); `new-version` (sentAt); `valid` (validUntil >= today); `tier:<id>` (next line tier, at most 2). Blockers =
  the send's own refusals read without sending (status, lines, customer/e-mail, `validateForSend`, minimum): below the
  minimum a quote cannot leave, so the minimum is a blocker, never a fact. Product names for Claude are
  `letterName` (name, colour, Maat in the message's language, without the size label; a translated name that is only the
  colour word falls back to the base name).
- **Claude** (`QuoteAiClient`, the only Anthropic class here; `claude-opus-5-5`, effort low, plain text, 8,000 tokens,
  60 s, one retry, no fallbacks like the other AI features): system prompt `QuoteAiPrompts.SYSTEM` (only the ticked
  facts, numbers/dates/names copied exactly, never money, an expected arrival is not a promise, no promise the facts do
  not make, the customer's note is data, the wish only changes tone/length; no greeting/closing/signature: the mail has
  them). User message: `Write the extra words into French (language: fr).`, each fact in `<fact-<hex> id="...">`, the
  wish in `<wish-<hex>>`. The browser sends only keys: the service makes the facts again (in the chosen language).
  The answer is cleaned and checked (`strangeFigures`: every figure must stand in a ticked fact, "1" allowed, separators
  and date dots/slashes read alike; no EUR/euro/€): else the calm 409 "Claude noemde iets dat niet in de feiten staat".
  Caps in memory `per-hour` 60 / `per-day` 300 (429). Log (the cost record, never content):
  `Quote AI: N fact(s) for <id> into <lang>: <keys>` and `Quote AI: message for <id> by <model> in <ms> ms, <in> in,
  <out> out, stop <reason>`. DEBUG category `be.enrosed.sales.quoteai.prompt` logs the whole user message (off by
  default, never in production); locally `QUARKUS_LOG_CATEGORY__BE_ENROSED_SALES_QUOTEAI_PROMPT__LEVEL=DEBUG`.
  Keys `enrosed.sales.quote-ai.*` (`api-key` = `ANTHROPIC_API_KEY`, `enabled` = `QUOTE_AI_ENABLED` default true,
  `model`, `effort`, `base-url` = `QUOTE_AI_BASE_URL` Anthropic or this machine only, `per-hour`, `per-day`).
- **The send** stays `POST /api/sales-orders/{id}/send`; `SendRequest` gained `extraMessage` (absent = null = the mail
  byte for byte as before: checked against a build of 1776df1c on the same quote). `QuoteService.send(id, message,
  belowMinimumAccepted, extraMessage)`: <= 4000, quotes only (an invoice or credit note with it is a 409), the opening
  sentence stays (the AI sheet sends `message: ''`), then the words print as paragraphs (split at an empty line, lines
  with `<br/>`, Qute-escaped) in `quote-mail.html`, and in the team copy (`quote-sent-internal.html`, "Extra bericht aan
  de klant (met AI)"). PDF, portal link, delivery block, mailbox route and mock rules are untouched. The history line
  gets " · met extra bericht (AI)". `QuoteMailer` gained default `sendQuote(..., extraMessage)` and `previewQuote`;
  `SmtpQuoteMailer.customerQuoteMail` builds subject/body once for both. The login is NOT sent by the backend send: the
  web calls the existing `POST /api/customer-logins` ("Login geven") after the quote left, when `login-new` is ticked.
- Never: a status change other than the existing send, a reopen, a change to a sent document, a cost/margin/purchase
  figure, the customer's name or e-mail to Claude. An accepted quote: facts carry the blocker, message and send 409.
On a CONCEPT (2026-12-11) the laadindeling must also match the order's own pallets one by one (3D Bewaren there makes
its pallets the hand layout, so a later layout change or Automatisch wins); other statuses keep the totals rule.


### Mail translations (2026-12-14)

New translations use the main Inbox model (Claude Opus 5.5) without a provider fallback.
This includes streaming, templates, multilingual writing and automatic readings requesting Dutch text.
The per-user translation limits and automatic reading budget are unchanged. Existing saved translations
stay in place. Search, agenda previews and automatic readings without translation keep the fast model.

## Pakbon zonder pallets + vracht deels crediteren (2026-12-15)

- **`GET /{id}/packing-slip?layout=plain`** (`SalesPdfOptions.packingSlipPlain`): `QuoteService.packingSlip` takes no units, so
  every product comes once in the one list ("Inhoud", or "Losse dozen" on loose cartons); totals as on the other forms.
  `PdfQuoteRenderer.onFewestPages` renders it at density 0 (as always), then 1 and 2 (smaller photos, name and spec on one
  line) and 3 (no photos) until it is one page; a longer list takes the roomiest setting with the fewest pages. The body
  class is `tight fit-n` in both templates; the other layouts always print density 0.
- **Freight on a credit note in parts**: `CreditNoteRequest.freightEur` (excl. VAT; null = everything left, what an older
  client sends). The credited part is the sum of the live credit notes' lines named `FREIGHT_CREDIT_PREFIX + number`
  (`freightCredited`), so several credit notes can each give back a part; over what is left is a 409 at creation and on
  every save of the concept (`validateCreditNoteForSave`). The proposal adds `freightCreditedEur`; `freightAlreadyCredited`
  now means nothing is left.

## ERP speed: lists and photos without changing a figure (be-snel, 2026-12-15)

Why: production lists took 0.6 to 1.9 s and a grid of 120 product photos up to 10 s (work/mail-snel/notes/erp-traag.md,
decisions in BESLUITEN-ERP.md). Every list answer stays byte for byte the same JSON (except the C1 order note below).
- **Photos (P1-P4)**: `PhotoDeliveryService` keeps its 32 MB byte cap but no count cap (96 made a 120-photo grid miss
  every time); a hit never waits: the memory cache sits under a short lock and only a real decode passes a fair
  `Semaphore(2)`. The small copy is also stored in PostgreSQL: `photo_rendition` (`PhotoRenditionEntity`, bytea, key
  `small-480-q85-u1:<source storage key>`, `same_as_source` rows keep no bytes), read by `StoredPhotoRenditions`;
  migration `docs/migrations/2026-12-15/photo-rendition-postgresql.sql` (additive, in the pre-deploy runner and the
  Dockerfile). Filled on the first miss and by `PhotoRenditionFiller` (45 s after start, one at a time, low priority,
  only while no request decodes, stops when nothing is missing; hourly re-check; `enrosed.photos.small-copies.fill.enabled`).
  `DatabasePhotoStorage.delete` deletes a blob's copies with it. Product renditions, family medium/custom and family
  small/large answer `If-None-Match` with 304 (`shared/http/EntityTags`, weak comparison).
- **EXIF**: on the ERP small/medium route (`PhotoRenditionService.upright`) a JPEG with EXIF orientation 2..8 is turned
  upright and made small (as the browser shows the original), instead of serving the whole original. Website and
  catalogue keep `small()`/`web()`. Bump `StoredPhotoRenditions.SMALL_POLICY` when the small copy is made differently.
- **Sales list (S1-S3)**: `list()` prices with `priceAll` (credit links from the same map); `priceAll` reads each carrier
  and the split terms once per page. `SalesListPreloads` (request scoped) reads receipts, split parts, advance quotes,
  website messages, advance contents and settlements once; ONLY read paths fill it (the sales list, partner financing),
  every other request reads per document as before. Never fill it on a request that writes sales data afterwards.
- **Partner financing (F1-F3)**: containers by id (`PurchaseOrders.partnerContainerIds`), sales read once, one priceAll,
  pricing and payment summaries memoised per document (`Reads`), settlement availability from what was read
  (`SalesOrderService.partnerSettlementAvailability(purchase, all, reconciliation, pricing)`).
- **Families (C1-C3)**: `ProductFamilyDtoFactory.fromAll` (list only): five reads for all families. Identifiers,
  provenance and conflicts come in id order on the list; the single family keeps the database's own order (the same
  unless rows were rewritten). `PublicLocalizationCompletenessService.Lookups`: categories and required copy once.
- **Purchase list (O1)**: suppliers, payments, receipt movements (`StockLedger.byPurchaseOrder`) and supplier credits
  (`PurchaseSupplierCreditService.listViews`, sorted as their own queries: day nulls last, then id) read once.
- **HTTP**: gzip on (`quarkus.http.enable-compression`, level 5, text/JSON types only; build-time fixed). Answers that
  carry a token or session are `@Uncompressed` (auth session, customer session/activation, inbox OAuth callback,
  portal link, photo export prepare, public form configuration). `@ListETag` + `ListETagFilter` on the sixteen plain
  GET lists: body serialised once with the app ObjectMapper, `ETag: W/"<sha-256 first 32 hex>"`,
  `Cache-Control: private, no-store`, 304 on a match. CORS allows `If-None-Match`, exposes `ETag`.
- Not done on purpose (decisions): change-stamp triggers, a cross-request answer cache, the photo pass in the URL, any
  pool size change, a Vercel rewrite. Proof and numbers: work/mail-snel/notes/resultaat-be-snel.md.

### Review fixes (2026-12-15)
- `SalesListPreloads.held()` read `held.payments` on the CDI client proxy (always null), so the preloads were filled
  but never used. It now reads through `self()` (the contextual object). `/api/sales-orders` on the local copy:
  216 statements (was 943 with the bug, 7,486 before the round); `/api/partner-financing` 166. Answers byte-equal.
  Rule: never read fields of a request-scoped bean through `Instance.get()`; use a method.
- `@Uncompressed` also on every `/api/media-assets` JSON answer (Summary/Detail carry the public share token) and on
  `POST /api/inbox/mailboxes/google/start` (sign-in URL with the state token).

## Mail categories: Betalingen, Verkoopkansen, figures from the server (be-mail, 2026-12-15)

Contract: `work/mail-snel/notes/CONTRACT-MAIL.md` (capability word `categories`). Decisions: `BESLUITEN-MAIL.md`.

- Migration `docs/migrations/2026-12-15/inbox-mail-sort-postgresql.sql` (rerunnable; in the Dockerfile and the migration
  script after `inbox-unsubscribe`): nine nullable columns on `inbox_message` (`sort_v`, `sort_body`, `topics`, `ask`,
  `bill`, `bill_key`, `bill_ref`, `bill_amount`, `bill_reminder`), three on `inbox_thread` (`topics`, `ask_at`,
  `ask_message_id`), table `inbox_bill` (the team's tick per bill), two partial indexes (not named in the entities).
- `MailSort`: the rules for one incoming mail (topics tica/esta/containers, bill 0/1/2, ask 0/1/2, reference, amount).
  A mail "ter info" or a doorleverfactuur is no bill. Raise `VERSION` when a rule changes: the pass sorts again.
- `MailSortListener` (StoreListener) sorts new mail as it is stored; `MailSortPass` (every 60 s, 5 s after start)
  sorts what waits, batch by batch, JDBC writes, never moves `updated_at`. `POST /api/inbox/maintenance/sort` runs it
  by hand. `INBOX_SORT_ENABLED` (true), `INBOX_SORT_BATCH` (500). `CategoriesCapability` turns on once at most 200
  incoming mails wait and stays on.
- `MailBills`: one row per bill (`bill_key` = sender domain + blind number, else the Message-ID's digest), 90 days,
  Chats and Meldingen. Open unless ticked since its newest mail or PAID in the ERP (`company_cost.paid_on`, a purchase
  invoice settled by its payments). BOOKED and BANK are only words. A chat's Afgehandeld never closes a bill; no start
  date. Hidden senders and personal "Overig" left out; personal "Betaling" without a bill adds its newest mail.
  `GET /api/inbox/bills`, `POST /api/inbox/bills/done` (`messageIds` up to 1000, or `olderThanDays`; answers the ids
  that changed for undo).
- `MailBoard`: one predicate for tags, category lists and `counts.categories`; `GET /chats?category=&state=`;
  `tags`/`hit` on every ChatRow (`ChatSortDtos.RowSort`). The summary's change token holds the open bills and the
  caller's categories and hidden senders.
- `MailBillBodies`: open bills stored as headers only get their conversation read like a click (10 a minute,
  respects SyncBackoff, marks nothing read).
- Local proof (invented mail, 2,665 mails): sorting everything 0.3 to 0.8 s; summary +5 ms, a poll +1.3 ms, a
  category page 11 to 19 ms, a bills page 4 ms. Report: `work/mail-snel/notes/resultaat-be-mail.md`.

## Claude in Mail, server side (be-ai, 2026-12-15)

Contract: `work/mail-snel/notes/CONTRACT-MAIL.md`, section "Claude" (C1 to C5). Design: `ai-ontwerp.md` section 8;
decisions `BESLUITEN-AI.md` 6-7. All additive.

- C1 (EIGEN-BLIK 6): `olderThan30` on `GET /bills` and on the answer of `POST /bills/done`, counted with the same
  predicate as `{olderThanDays}` (`MailBills.openOlderThan`). Clients no longer count it themselves.
- C2 (B5): `bill` and `asksPrice` flat on every `ChatMessage` (`ChatSortDtos.MessageSort`, `MailBoard.messages`).
  `bill` = the mail's bill in the caller's Betalingen (read through `MailBills.all`, so open or done, 90 days, the
  same words as the row: `MailBills.ofMail`); `asksPrice` = `ask` > 0, 90 days, no bill, in a chat Verkoopkansen may
  list (no supplier, TICA, ESTA, "Overig", hidden sender). Both null while `categories` is off.
- C3 (B4): `POST /ai/search` sends Claude the question and today's date only; `FileSearch.candidates(person)` matches
  the person Claude read afterwards (`Candidate` lost its address). Capability `ai-search-query-only`.
  `InboxChats.Search.kin`: factuur / invoice / facture / rechnung and offerte / quote / devis / angebot (with plurals)
  are found for each other in `/chats?q=`, `/files?q=` and `/chat/search` (`likeWord`, `bindLower`); "facture" only at
  the start of a word.
- C4 (B1): `wish` (at most 300) on `/ai/rewrite-text`; only text and wish go along.
- C5 (B2): `POST /threads/{id}/ai/draft/stream`, JSON lines; `done` carries `dutch`. Structured output streamed
  (`openShaped`), the reply picked out of the JSON while it comes (`ReplyPicker`). `StreamedVersion` names its fields
  `reply`, `replyDutch`, `replyLanguage` because the SDK's schema lists properties alphabetically and the model writes
  them in that order. Internal notes only with `useNotes: true` here (BESLUITEN-AI 2); `/ai/draft` keeps its old
  default. Capability `ai-draft-stream`. Strong model without fallbacks, one at a time per person until the last line.
  A screen that leaves before Claude's first words never gets its body written: `InboxCrmResource.lines` adds a close
  handler (`ServerHttpResponse.addCloseHandler`, plus a `closed()` check) that calls `Lines.abandon()`, which closes
  the answer and frees the one-at-a-time lock. `InboxAi.once` makes write and abandon exclusive. Without it the lock
  stayed until a restart (409 "Claude is nog met je vorige vraag bezig." for every later draft and summary).
- Local check without a real call: `work/mail-snel/run/be-ai/fake-anthropic.mjs` (127.0.0.1, `INBOX_AI_BASE_URL`)
  logs every request body. Report: `work/mail-snel/notes/resultaat-be-ai.md`.

### Review fixes (be-mail, 2026-12-15)

- ERP: a record matches a bill only when every word of its party (no legal form) stands in the sender's name, domain
  or relation; a purchase invoice's party is the supplier, and only for payee SUPPLIER. A record without a party and a
  number of 8+ that only it carries gives "Geboekt", never closes. `BANK`: a bank line names the number as a whole
  (runs of letters/digits, up to four joined, 5+ characters), indexed once per 30 s read (no regex per bill per poll).
- `done:false` also opens an ERP-closed bill: `inbox_bill` row with `done_at` null and `done_by` set = held open by
  hand (the ERP no longer closes it, `erp` null on the row). Ticks are one upsert (two people at once: no 500).
- `MailSort` VERSION 2: words in the text (PAID, "FYI", our own number, "credit note" in the subject) no longer drop a
  mail with an invoice file or a request to pay; "ter info" in the text only in the invoice's sentence; a month,
  currency or `PO-` after "Factuur" is no number; `amount` only when labelled. No-reply senders: the sender name is
  part of `bill_key` (invoicing platforms).
- Change token carries each open bill's ERP word. `MailBillBodies` picks only mailboxes that can be read now.
  "Dit is een persoon" / "Naar Meldingen" sets `sort_v` null for that sender (sorted again within 60 s). A chat's
  personal category moves along on link/unlink by hand (`ChatCategoryResource.move`). Personal "Betaling": the newest
  mail with files that is not a bill already.

### Dutch Gmail writes its attribution without a colon (2026-12-15, MailChain VERSION 8)
Emre saw "Eerder bericht · onbekend" in every Dutch chain. "Op ma 30 nov 2026 om 12:32 schreef Naam <adres>" has no colon in
Gmail's Dutch; `MailChain.saysWho` takes it as an attribution (verb, day with clock time, address last). The part then has its
writer and date, its Message-ID lines up again and `CleanStore.match` finds the stored mail, so it is not drawn twice. The clean
pass splits every stored mail again once (VERSION 8). Seed of 2,630 mails: own words, state and signature unchanged.

### ERP reads ask the database once per request (2026-12-15)
The lists were slow by the number of statements, not by one slow query (production: partner-financing 602 ms, purchase list 354 ms).
- `shared/http/RequestReads` (@RequestScoped) keeps what one staff GET already read: `once(key, read)`, and `many(table, id, few)`
  = read the whole small table from the next row on. On only for the paths in `RequestReadsFilter`; off inside a transaction
  (it then drops what it held) and for writes, mail, portal, website and jobs. Nothing is kept between requests.
  A repository that uses it calls `forget` after its own save. A new memo must give the same rows in the same order.
- `quarkus.hibernate-orm.fetch.batch-size=128` (was the default 16): lines, pallets, texts, photos. All those lists have an @OrderBy.
- Carrier zones/tiers, stock levels and planner attachments: one read per table. `ProductOverviewOrder` reads four columns.
- ERP photo `renditions/medium`: an opaque PNG of 1280 px or narrower goes out as JPEG at the same size (2.3 MB -> 0.4 MB).
- Statements before/after on the local seed: purchase list 542/25, notifications 244/18, sales list 215/~50, stock levels 142/5,
  families 92/26. Proof: 1,994 answers byte-equal to the former jar (`work/mail-snel/run/perf`: capture.py, compare.py, home.py).

## Omdoosbarcodes en omdoosetiketten (2026-12-17)

Emre: "elke omdoos van al onze producten hebben een barcode ook nodig ... 3d graphic met de SKU en die omdoos barcode
zodat onze leverancier deze kan printen en plakken".
- **Codes**: `POST /api/barcodes/cartons` (`CartonBarcodeService.assignMissing`) gives every non-demo product without
  `barcodeOuter` the lowest free EAN-13 of `barcode_pool`, in product-id order, one transaction, with an activity row per
  product. A demo is left out (shown, never shipped) and gets a code only by hand. Too few free codes: 409, nothing
  written. The 66 open products got theirs on production the same day.
- **Labels**: `CartonLabelPdf` draws a vector EAN-13 at 200 % (0.66 mm module). The standalone
  `format=LABEL` is one 100 × 80 mm sticker per article and never reads the artwork. `format=SHEET` gives two
  English A4 pages per article. The first shows the 3D carton with one label on the long side and the same
  upright black drawing on both ends. The second shows the document photo if available, the drawing and
  the actual-size label. A carton without dimensions is explicitly marked as an example.
- **Supplier ZIP**: `format=ZIP` on either route returns application/zip with one SKU/EAN folder per product.
  Each contains the guide, label PDF, reusable carton PNG, side-panel PNG and optional SVG and JPEG photo.
  Black, transparent SVG masters live in `src/main/resources/carton-art`. Name them for the lower-case SKU
  without its colour suffix, with an integer width/height and matching viewBox. See `CartonDrawing.forSku`
  for shared designs. For measured cartons the SVG and guide specify the same print size below the tape.
  A new model without a master can use a photo trace marked for review. A missing photo is never substituted
  with one of another colour.
- **Carton branding**: The selected illustration style (A) uses the Enrosed rose in place of the O.
  The display wordmark is the single-ink contour of `catalog-assets/logo-gold-print.png`, including LONDON.
  Narrow ribbons and the guide header use the compact wordmark from `seed-images/logo.png`.
  Keep the logo as geometry in the illustration's even-odd path: the kraft paper shows through dark trays.
  STEM-BOX shows four across and three deep. STEM-SLV alone follows the product photo, five across
  and two deep. For this artwork the guide describes the layout and the label omits the catalogue's
  display count. No change to product records, order quantities, displays per carton or EANs.
  Other displays retain the breakdown from the current packaging.
- **Front panel**: `CartonFront` centres the black ENROSED LONDON logo on the front with a 100 × 80 mm sticker
  at the bottom right. On very small faces it uses the remaining clear space. `catalog-assets/logo-ink.svg` is the single-ink contour of the official
  print logo. Use its viewBox proportions in the 3D preview, guide and the ZIP's front-logo.svg and .png.
  The logo digest and the layout version invalidate older previews on demand. The sticker is unchanged.
- **Saved artwork**: `carton_artwork` stores one set of images per product, with cascading delete. First export
  writes the preview, sketch and document photo rendition. A SHA-256 fingerprint covers label content,
  dimensions, immutable photo key, SVG and layout version. Bump that version when changing the preview layout.
  The guide always uses current order quantities, weight and packing data without invalidating the images.
  The migration is in `docs/migrations/2026-12-17/carton-artwork-postgresql.sql`.
- **Routes**: `GET /api/barcodes/cartons/labels.pdf?productId=1&productId=2&format=`,
  `GET /api/purchase-orders/{id}/carton-labels.pdf?format=` (adds "Labels needed" = ordered pieces in whole cartons).
  A missing carton code or invalid EAN-13 stops the whole export with HTTP 409 and a message naming the SKU.
- `BusinessRuleMapper` now names its 409 JSON; on an `application/pdf` route it printed the map as text.

### Reopening a shipped invoice (2026-12-17)

A standard invoice keeps its number and goodsShippedAt when staff reopen it.
Payment history, live credits, later settlement dependencies, split shipments,
partner or report shipments, advance billing and Odoo transfers beyond a local
preview keep their locks. Reopening sends nothing and moves no stock.
The full PUT compares the shipped sales units by product after rounding.
409 SHIPMENT_CORRECTION_REQUIRED returns the differences. Only a retry with
the matching shipmentConfirmation can book them, in the same transaction
as the edited lines and VOORRAAD_GECORRIGEERD. A return on the same invoice
restores its own takes only. Net those returns against the original takes for
cost and batch detail. A credit note has a separate id and is never netted
against the original invoice here.

### Purchase inspection sheets (2026-12-17)

The price-free inspection brief links variant photos, supplier references A and
carton references C. `PurchaseCartonSheets` places the same artwork and full-size
labels in supplier V2 and the inspection PDF before the final signature page.
See docs/purchase-inspection-export.md for independent options and missing data.

## Speed round 2: Mail, Vraag Enrosed and PDFs without changing a figure (be-speed, 2026-12-18)

Every answer of the base jar (fix-apps) and of this branch compared on a copy of production of 2026-12-15 brought to
2026-12-18 (migrations, mail clean and sort passes) plus a small overlay for paths the copy never reached: 3,091 GET and
Vraag Enrosed answers, 0 different (2,929 byte-equal, 148 PDFs equal without their creation date and /ID, 14 only in
timestamps). Kit: `work/kosten-ai/run/speed` (capture.py, compare.py, PdfNorm.java, measure.py, fake-claude.mjs for Vraag
Enrosed, bm.sql + capture-bm.py for dossier mail); the review round's own copy, overlay and runs in `run/speed/r2`
(overlay.sql, bm-tie.sql, bm.sh, REPORT.md next to it).
- `SalesOrderService.getAll(ids)`: a page of documents with lines and pallets in a few reads, each as `get(id)` gives it,
  in the order asked; an id without a readable document is left out (the loops skipped it). Use it instead of `get` in a
  loop. Used by the Pijplijn, `InboxRelations.money`, `InboxMoments`, `InboxErpBrief`, `InboxFollowUps` (now one
  `priceAll` with the per-document fallback) and `AskTools`.
- New port methods with one-by-one defaults in `SalesRepositories` (a new adapter gets the old behaviour for free):
  `Orders.findAllById`, `Customers.findAllById` (contact moments in findById's order, `doneAt, id`) and
  `Countries.findAllByCode`; the Panache adapters read them in one query, or from the RequestReads table a staff GET
  already keeps.
- `priceAll` reads the customers (`CustomerService.getAll`) and countries (`CountryService.findAll`) of a page with more
  than one of them in one read each; a customer that is not found is still asked (and refused) by `get`.
- `IncomingPayments.forOrders` + `IncomingPaymentService.summary(order, priced, receipts)`: a page's receipts in one read.
- `AskTools`: money_open, relation_overview's documents, find_document and the credit-note credit use getAll + priceAll
  (each alone when the page fails) + one receipts read. No request-scoped preload there: the question is a POST.
- `DocumentMails.of` is NOT changed: one query per number, as before. A one-pass query (row_number per number) was tried
  and reverted in review: at the 400-candidate cut a tie on sent_at was broken by a sort shared with the document's other
  numbers (another set of mails could come back), and on a mailbox of production size it was no faster (no hits) or about
  2.4 times slower (many substring hits). Do not bring it back without a tie-break and a timing on a big mailbox.
- `SalesSplits.part(id)` is read once per staff GET, hit or miss (RequestReads `split-part:<id>`); `savePart` forgets.
- `PdfPhotoCache`: the drawn product photo of the sales PDFs (240 px) and the purchase PDFs (360/320 px) by storage key
  and drawing, 8 MB LRU; only a made picture is kept. It relies on insert-only storage keys (a new upload gets a new UUID
  key, a sha256 key is its own content, blobs are deleted only without references). A storage that ever rewrites the
  bytes under an existing key (an S3 variant, say) must clear this cache.
- `PdfImageReuse` (be.enrosed.shared, hooked in `PdfFonts.render` and `CatalogPdfFonts` before the layout): the logo's
  pdfbox encoding is made once per process. The first PDF lets pdfbox decode and deflate the 4064 x 675 RGBA logo as
  always and keeps the image stream and soft mask (dictionaries with the same keys in the same order, values and direct
  flags, and the encoded bytes); later PDFs get new objects in their own document built from that, so the file is the
  same byte for byte (checked strictly with fixed dates and /ID, and on every captured PDF). Only bytes registered by
  `Brand` are reused; anything unexpected goes the usual way. It reaches into openhtmltopdf (the user agent's private
  `_outputDevice`, by reflection): re-check it when openhtmltopdf or pdfbox is upgraded (it falls back to the plain path
  when the field is gone).
- Local copy: /api/inbox/pipeline 405 -> 23 statements, a customer card 72 -> 33, money_open 206 -> 38; a quote PDF with
  six photos about 250 -> 160 ms with the photo cache, then about 150 -> 45 ms with the logo kept (purchase PDF 138 -> 32
  ms, inspection PDF 405 -> 310 ms; median of 7 warm calls, two rounds). Seen and left: money_open US reads each container's invoices one by one (no purchase invoices on the
  copy to measure); the sales list's CPU is mostly the pallet packer (PalletPacker, about 45 % of its samples), the same
  work per document per request (a memo would be a cross-request cache).
- Limits of the proof: the copy has no purchase invoices, costs, bank lines, documents in other currencies or partner
  documents of more than one customer, and its customer account has no PDF document; the dossier-mail check runs on a
  synthetic mailbox (bm.sql + bm-tie.sql, 240 answers). Writes were not exercised against the request caches. The overlay
  (r2/overlay.sql) adds follow-up candidates of six customers, contact moments (with a tie on done_at) and a deleted quote.

### Supplier invoice reads in Vraag Enrosed (2026-12-19)

The previously unmeasured part of `money_open` on side `US` now reads the visible container numbers, suppliers and
`inspection_via_supplier` together. For each page of at most 512 IDs, `PurchaseInvoiceService.accounts` reads invoices
and payments in two queries. Keep all invoices of those orders, including unpriced ones. A second invoice can make a
previously automatic payment ambiguous. `InvoiceAssignment` still decides each payment as it does in the dossier.
The lightweight payment input omits bank provenance and is for reading only. No documents, costs or bank lines are written.

The existing invoice-date ordering, first 12 rows, source references, mixed-currency comparison and settled-payment rule
remain in place. A malformed batch is split to isolate an unreadable order. The query counts below describe normal
reads without that fallback. `SupplierInvoicesCheck` uses Hibernate and in-memory H2 with synthetic invoices. It checks
one query for no matches, three with 7 or 127 open invoices, and five with 557. Run it as described in the test header.
Local comparison with `7515ad06` on the same fixtures also checked JSON and source references. With 120 generated
orders the supplier part used 557 statements before and 3 after. With 600 orders it used 2,772 before and 5 after.
These are local measurements of this part of the tool. They do not measure production response time.

## Gedeeld: files shared into ENROSED (share round, fixed after the review, 2026-12-18)

Emre shares a file from WhatsApp, Mail, Files or the web; the server reads it, proposes where it belongs, and nothing is
filed, booked, linked or sent before his own tap. The contract for the apps and the web, with real answers, is
`work/apps-r11/next/SHARE-API.md`; the words are in `work/apps-r11/next/WORDS.md`.
- **Package** `be.enrosed.media.share`: `SharedFileResource` (`/api/shared-files`, every endpoint admin, class-level
  `@RolesAllowed`), `SharedFileService` (upload, lists, his taps), `SharedReader` (threads, sweep, caps), `SharedReading`
  (claim, read, ask, keep; the eager invoice reading), `SharedText` (the server's own reading), `SharedReadingPrompt`,
  `SharedChecks` (Claude's answer checked), `SharedPlaces` (the decision, plain code), `SharedWorlds` (what the server
  knows), `SharedPdf` (photos to A4 PDF, pictures for Claude), `SharedDtos`.
- **Tables** (`docs/migrations/2026-12-18/shared-files-postgresql.sql`, additive, rerunnable): `shared_drop` (one per
  request, `request_id` unique: a retry never makes a second), `shared_item` (a document found, its proposal JSON, where
  it went, `undo_json` = exactly what filing made, `spent` = never read again), `shared_file` (file to asset to item),
  `shared_ai_call` (one row per
  call to Claude, two days). The bytes live in the media library; same bytes = same asset. States are plain varchar.
- **States**: drop READING / READ; item READY, UNREAD (no AI reading, `unread` says why; the server's own match may
  still propose), READING (split or read again), DONE (`done_how` FILED, BOOKED, QUOTED, ALREADY, LINKED, SPLIT),
  SET_ASIDE ("Niet nodig": the item leaves the list, nothing else changes). The sweep (every minute) writes LINKED when
  every file of an open item got a place elsewhere.
- **Departure from PLAN 1.2: set-aside does not archive** (third review, 2026-12-18). PLAN had "its own new, unlinked
  files go to Archief". An archived asset refuses every link (409), so a later booking of the same bytes from Factuur
  boeken, the mail or a new share could not hang the invoice on its cost: his rule, a cost never without its invoice.
  Now the files stay where they are (a file that hangs nowhere stays parked in Overig); `undo_json.archived` of a new
  set-aside is empty. Kept for items set aside before this change: `reopen` restores `undo_json.archived`, and a
  re-share restores such an asset (`restoreSetAside`, C4). Filing pictures as one PDF still sends the pictures to
  Archief (Terugzetten restores them).
- **The reading**: claim (one transaction), load the bytes (second), ask Claude outside any transaction, keep (third,
  only while the claim is still ours). A unit is one call: the new files of a share, or one split or read-again item.
  Parts made while a reading runs are read by that same reading after its keep; split and read-again never clear a
  running claim. Attempt 1 fails: the sweep tries again after 5 minutes. Attempt 2 fails: the share ends READ with
  UNREAD "Dit kon niet gelezen worden." built from the rows. A third claim (the process went down twice while reading)
  touches no bytes at all. Those items are `spent`: Opnieuw lezen answers 409 "Dit bestand kan niet gelezen worden; kies
  zelf waar het hoort.", Apart sorteren makes spent parts from the rows alone, `/text` answers 404 without reading. A
  retry resets `attempts`, so the mark must sit on the item. Then, for invoice kinds, the unchanged
  `InvoiceReadingService` on its own thread.
- **Caps** (`enrosed.share.*`, SHARE_* variables): 25 MB a file, 1 document or 10 pictures a request, 200 files a person
  a day; AI 40 calls an hour (above it the share waits for the sweep) and 200 a day (then UNREAD "Vandaag al 200
  gelezen."), counted from `shared_ai_call` (a split of ten counts ten, a failed call counts); two sort threads; eager
  invoice readings 60 a day; read again twice per item; Terugzetten 7 days. `ERP_AI_ENABLED=false` stops the AI sort.
- **Privacy, what leaves for Claude**: a document's text (at most 15,000 characters) in a tag of its own, or a scan's
  first 5 pages; pictures only redrawn by `SharedPdf.forClaude` (upright, 1,600 px, JPEG, no EXIF), never an original:
  a picture that cannot be drawn keeps its unit with the server unless the library made a re-encoded web copy (a web
  key of its own: `MediaService.applyWeb` keeps the original's key for a small, EXIF-turned or animated picture). The
  eager invoice reading gets pictures as their A4 PDF. Context: our name, VAT and address (as the receiver), the
  supplier list, the offered containers, the folders, the catalogue keys for pictures, his note as data. Never a
  customer, contact, e-mail, amount, IBAN or bank line: customers are matched on the server only. The log names the
  share, counts and kinds, never a title, number or file name. An identity document keeps no number, date or phone.
- **Exact evidence only for HIGH**: a cost reference, and a PO's purchase-invoice number, counts only as the printed
  invoice number and only with the same party (else it asks; a party proven to be another: no match); our own VAT
  number is never the issuer; "Eigen document" HIGH only by one of our own numbers;
  a dossier already full for that kind (5, invoice kinds 10, as `addDocument` counts) makes a FILE proposal ask.
- **Full dossier after the reading** (third review): `file()` counts the PO's documents of that kind itself, with the
  order row locked as `addDocument` locks it, before anything is written. Full: every open item whose proposal files on
  that PO as that kind becomes MEDIUM ("Bij PO-…?", why "al 5 keer Packing list", `SharedPlaces.asked`), then
  `DossierFull` (a `BusinessRuleException` with addDocument's own two sentences) gives the 409; `accept` and `file` are
  `@Transactional(dontRollbackOn = DossierFull.class)` so the questions commit with the refusal. A filing that fills the
  dossier does the same for the others. Items another request holds are skipped (`for update skip locked`): waiting
  for them would deadlock against that request's wait for the order lock. Keep the two sentences in step with
  `PurchaseOrderService.addDocument`.
- **`GET /api/shared-files/{id}/text`**: the server's own text of an item's one file (XLSX, DOCX, CSV, TXT, a PDF with a
  text layer), 15,000 characters, 404 "Dit bestand heeft geen leesbare tekst.". The clients put it in Offerte uit tekst
  for an order that is not a PDF or picture of at most 20 MB (`/api/erp-ai/order-lines` reads only those as a file).
- **Linux microsecond rule**: `claim()` truncates its time to MICROS, as Postgres keeps it; `keep()` finds its own
  claim by that value. A nanosecond `Instant.now()` (Linux, the production image) never equals what comes back from
  the database, and every share would stay READING. A Mac clock hides this. Same guard as `WebOrderMails`.
- **Office memory rule**: never open a shared XLSX or DOCX as a whole (`XSSFWorkbook`, `XWPFDocument`): a workbook of a
  few sheets just under POI's 100 MB part limit needs more than a gigabyte, and production runs with
  `-XX:+ExitOnOutOfMemoryError`. `SharedText` reads the zip parts with StAX from a temp file: sheet order, number
  formats, shared strings up to 2 million characters and 1 million entries, sheets until 15,000 characters, at most
  64 MB unzipped per sheet, strings or document part and 400 MB per file; a DTD is not read. The StAX factory must stay
  non-coalescing: coalescing buffers one text node whole (a 389 KB xlsx with one 380 MB string needed 2 GB). What
  the reader keeps whole (a tag with its attributes, a comment, CDATA, a PI) is cut at 1 MB by `SharedText.Markup`,
  nesting at 500. Every builder (a cell, a line, a table row, tabs) stops at 15,000 characters. Proof (run/checks/rcfix,
  rcfix2): three 99.6 MB sheets, a 95 MB strings table and a 95 MB document read in 1 to 2 s at `-Xmx128m` with the
  Dockerfile flags (the old code died at `-Xmx1500m`); nine crafted files (one 380 MB string, inline string, w:t, a
  300 MB attribute or comment, 80 million empty strings, 50 million levels deep, 8 million table cells, tabs) read
  at `-Xmx48m` (the first pass died at `-Xmx512m`).
- **Proof scripts**: `work/kosten-ai/run/checks/r3fix-server` (cases.py: full dossier, refusal, Niet nodig then booking;
  reset.sh), `work/kosten-ai/run/checks/share` (full.sh, check.py; set TREE, APP, DB and the ports for another
  stand) and `work/kosten-ai/run/checks/rcfix` (cases.py, a case per review finding; s1.py and s1-kill.sh with the
  production JVM flags, start-prod.sh), `work/kosten-ai/run/checks/rcfix2` (after the verification: v1.py and the
  crafted files, v2.sh spent shares, v3.py container invoice numbers, v4.py the web copy that is the original).

## Own notices in Mail: hello@ to hello@ comes in, our own addresses link nobody (notices, 2026-12-18)

Emre did not see the ERP's own notice mails ("Offerte ENR-2026-0047 afgewezen", "Nieuwe websitebestelling ...") in Mail,
neither among the chats nor under Meldingen. The ERP sends them as hello@ to hello@ (SMTP or Brevo, never the outbox), so
Gmail gives them SENT and INBOX: they were stored as ours (OUT, never unread, no inbound time), and the domain enrosed.com
linked every one of them to a test customer whose address is emre@enrosed.com. Four changes:
- `InboxDirectory`: an address of ours (mailbox, alias, anything at `INBOX_OWN_DOMAINS`) and an own domain never lead to a
  relation: they are left out of the address map, the company-domain map and the remembered domains. Search and
  `addressesOf` still list them. `reachedByOwn(party)`: one of our own addresses or domains stands on that party (the
  test customer); only such a party can have been linked through us.
- `ThreadStore.ownNotice`: From ours, every To, Cc and Reply-To ours, at least one To or Cc, label INBOX (with or without
  SENT): direction IN, automated, unread as Gmail says. Its conversation has nobody outside: INTERNAL, in Meldingen in the
  chat `e-hello@enrosed.com`, counted there, and it brings that chat back from Afgehandeld. Not for a mail of the outbox
  (Message-ID `<r9.…>`, an item with that Gmail id, or the send's own store): it stays OUT so SendStore finds it. A copy
  of a mail to a customer (a customer among the recipients) stays OUT in the customer's chat. No push from Mail:
  `InboxPush` rings only CONVERSATION; the ERP's own push (SalesActivityPushNotifier, WebsiteQuotePushNotifier) stays the
  one banner.
- `applyParty`: a conversation whose every address is ours and that came in (an own notice: `lastInboundAt` set) is
  linked to nobody, not even by a document number in its subject. One of ours that only went out (a colleague mail
  sent from hello@ to emre@, an ERP notice Gmail no longer has in the inbox) is looked up as before: by the document its
  subject names. Links by hand (MANUAL) and by the automatic reading (AI) stay as always.
- `InboxOwnNotices`: the one-time re-judge at start (async, marker `own_notices_rejudged_v1` in inbox_setting; the
  instance that ran it runs it once more 10 minutes later for what the old instance stored during the deploy). Per
  mailbox first a look without any lock (projections, our own addresses read once): (b) own notices stored as OUT, (a)
  rows linked through our own addresses only (`ThreadStore.linkedThroughOwn`: ADDRESS or DOMAIN to a party
  `reachedByOwn`, and no outside address of the row gives that party). Every other link stays exactly as it is, also a
  stale one (a shared company domain, a removed address). Then batches of 50 rows, each a short transaction holding the
  mailbox row: the notices become IN + automated (unread kept) and the rows are judged again from their stored mails
  (`ThreadStore.rejudge`: aggregates, party only for (a) rows and own-notice rows, kind, insights; state kept; a leg:
  refile). A sync waits one batch at most. Nothing deleted; safe to run again (delete the marker and restart). Logged
  with counts only.
Proof on the stand (checks/onfix, full.sh; second pass checks/onfix2): old jar caabba8e stores the mails, the fixed jar
re-judges them; same data without the re-judge answers every endpoint byte for byte the same; a second re-judge changes
nothing; a stale real link (o12, a shared company domain) stays; a big mailbox does not hold a sync up.

## Mail · Afgehandeld and internal notices (2026-12-19)

The address still has one mark. A successful `POST /api/inbox/chat/archive` with `archived=true` returns
`undoToken` alongside `chat` and `undo`. Echo it when undoing and on the delayed `handled=true` read, including
when `undo` is empty. The first entry also carries it for clients which echo only the array. Explicit
Terugzetten has no token and removes the mark. On undo, `ChatArchiveUndo` restores the previous time and
owner and only those visible conversations that still have this action's state. A newer action, expiry or
a restart invalidates the token (410 UNDO_EXPIRED). A stale delayed read does nothing. Like ChatBulk, this
uses the current single backend instance. The undo bar lasts five seconds and the server allows two minutes
for an in-flight request. Existing clients and servers can be updated independently. No schema change.

`MailBoard` excludes INTERNAL from categories and price questions. The row carries `tags: []` even during
backfill. A sent copy to the same mailbox stays OUT in the timeline and can be retrieved by thread. When
there is a notice, the notice leads both the list and the subjects. Leave `own_notices_rejudged_v1` in place.

## Staff company checks (2026-12-19)

After a website login request, contact request, quote or order commits, a
bounded queue prepares a company check. No wait on the public submission,
no AI approval, and no changes to application, customer, pricing, VAT,
messaging or stock. Staff only, admin role, private/no-store. POST
/api/company-research/{LOGIN|CONTACT|SALE}/{id} reuses a day-old or fresher
run or starts a check for an open record. GET reads partial or final results.
Use refresh=true on POST to check again after 30 seconds. Password resets
and spam are skipped. The original login submission is authoritative.
Research hints on the staff lists use one cache query per page and never
start a check. A saved buyer change selects a different set of identifiers.

VIES has the final say only on the EU registration. Timeouts and unsupported
countries have separate states. A Belgian enterprise number can also match
the CBE and annual accounts via Busibee, a French VAT identifier confirmed
by VIES can match the Annuaire des Entreprises. Other EU applicants with a
matching VIES name and address may have a GLEIF legal entity record. The
postal code comparison stays local. Only the entity creation date counts,
never the date an LEI was issued. A registry start year stays labelled as
such. Dutch NACE-BEL 2025 titles come from Statbel, level 5, with separators
removed from codes. The property file names the source and licence.

The first Claude call has web search only (up to three searches). The
second has only the provider's cited excerpts and no tools. The server
uses verified references, rejects bare generated links and prefers
reported turnover with year and currency. No estimate, gross margin or
company score. Only the company name, country and eligible VAT identifier
from the request go to the search. No contact name field, email, phone,
message, delivery address, login credentials, sales or pricing. A contact
message may supply a single explicitly labelled VAT number. No result or
failure can authorize a transaction or decide whether to grant a login.

The existing ANTHROPIC_API_KEY and ERP_AI_ENABLED switch are shared with
ERP AI. ENROSED_RESEARCH_ENABLED disables the entire feature. The default
search model is claude-haiku-5-5. Limits of 15 runs/hour and 60 runs per
rolling day apply to all subjects together, including refreshes and failed
attempts. Optional ENROSED_RESEARCH_MODEL, ENROSED_RESEARCH_PER_HOUR and
ENROSED_RESEARCH_PER_DAY. Add any overrides to .railway/railway.ts before
applying Railway settings. No new environment variable is required.
The additive company-research-postgresql.sql migration creates an isolated
14-day cache. Its unique active key prevents duplicate work on the same
company during concurrent requests. A restart can leave an interrupted
run. Opening the request after three minutes reclaims its lease.

## Customer document mail in chats (2026-12-19)

- The choice in Mail → Mailboxen still selects the delivery route. After a successful Brevo or SMTP send,
  SmtpQuoteMailer calls MailboxRoute.recordSent with the exact customer message and any PDF. Gmail and the
  example mailbox already keep their own sent mail. A preview, failed send, mock, manual status, internal copy
  or login invitation never goes through this archive.
- SalesMailArchive stores each send in the shared Gmail mailbox associated with the sales copy or sender,
  or the sole team mailbox. No private mailbox is used. It links the outgoing conversation to the document's
  customer. The internal team copy stays separate. Each local thread and message has an erp- id, outside
  Gmail's id space. Never pass those ids to Gmail. Replies use the real RFC Message-ID when available.
  The original attachment is fetched on demand from inbox_attachment.erp_content (nullable bytea). Run
  docs/migrations/2026-12-19/inbox-sales-archive-postgresql.sql before deployment. The Docker image includes it.
- A staff member can recover a missing original from a visible team receipt with
  POST /api/inbox/documents/SALES/{id}/mails/{receipt}/restore. This requires an unambiguous ERP event,
  a matching recipient, number, time, PDF and Brevo record. The API only reads the provider on this explicit
  action. It never mails anyone. It checks the receipt again on save. No bulk import on startup.
- A customer chat with no conversation yet includes the most recent ERP events. A matching sent message hides
  only the one corresponding send event. The history remains intact.

## Mail app signatures (2026-12-19)

New mail and replies from an @enrosed.com or @enrosed.be identity with FULL (also the mobile default)
use the customer mail template `mail-signature.html` once, above any reply quote. Both telephone rows
link the icon, name and number. A written sign-off is preserved. Forwards, other senders and the
explicit NAME and NONE choices retain their existing behaviour. No mailbox settings are overwritten.

`mailLanguage` is optional on outbox and chat sends. SendPlan keeps the selection during a hold as
`FULL:fr` etc. in the existing eight-character column. Clients still receive the mode and language
separately. When absent, OutgoingSignature uses the actual outgoing words, the mail answered, the
conversation, subject, relation, then Dutch. The separate Dutch reference is never used to detect
the outgoing language. Italian is supported in Mail and links to the English storefront. Run
OutgoingSignatureCheck, OutboxLanguageCheck and MailSignatureCheck offline on the test class path.

## Saved customer insight (2026-12-19)

The admin-only GET /api/customers/{id}/insight returns a compact saved snapshot,
recent documents, reminder candidates, the last five saved AI answers with their
original figures and, where the buyer identifiers match, the existing company
check. It never submits a company or customer to an external provider.
On first opening, one customer is calculated and stored. Read the stored version
first on reopening, then refresh in the background with ?refresh=true when
refreshNeeded is true (new activity, Brussels date or a minute old). Explicit
Vernieuwen always refreshes figures. /api/customers/insight-overview is the
compact directory projection for native clients. Both use the existing pricing
engine and batched receipts. Credit notes reverse values and the order-day
calculation excludes financing and double counting of invoiced quotes.

Only POST /api/customers/{id}/insight/advice asks the ERP AI. The server
constructs the aggregates from its own figures with no customer identifier,
name, contact, order or payment details. The customer route uses the fast
model (enrosed.ai.insight.model), the existing figure checks and qualitative
language so amounts remain the ERP's own. A running job survives dismissal of
the UI, and concurrent requests share its token. Explicit regenerate=true
permits a new interpretation of the same figures after 20 seconds. Poll the
GET until the job finishes. A failed or interrupted job never replaces an
earlier answer. Older entries page by id with /history?before={adviceId}.

The idempotent customer-insight-postgresql.sql adds two staff-only tables and
an index. Customer deletion removes the figures and the complete advice history.
No earlier transient advice can be reconstructed. Company checks now retain
the last completed run for an exact matching existing customer or a retained
non-spam inquiry or non-rejected login. Older attempts and unlinked results
are purged after 14 days. Opening the dossier never starts paid web research.

## Pallet scanning (2026-12-19)

Staff use GET and POST `/api/sales-orders/{id}/pallet-scan`. GET returns the effective packing-slip layout
from `QuoteService.slipUnits`, a plan identifier, round, totals, progress per unit and product, and the last
confirmed action. Only order articles are loaded for the scanner. No changes to the packing rule, freight,
stock, shipment, quote, 3D load record or website order state. Credit notes, loose cartons and partner advances
have no picking plan. An incomplete layout offers only free loading, with the full order as its target.

Each SCAN, MANUAL or UNDO changes one carton. The client supplies a fresh requestId (UUID), planId, round,
position (one-based), productId, the current free flag and the line's lastId as base. SCAN also sends the outer EAN-13 or ITF-14.
The server validates the code, the selected unit, capacity and any required confirmedPieces. The same requestId
is used on a network retry. A change to the same line requires a refresh. Independent lines can progress
concurrently. RESTART after a plan change requires the latest overall revision as base. Earlier rounds are kept.

FREE keeps all placements and lets staff fill pallets in any order. NEW adds one empty position. PLAN returns
to the original arrangement only when all actual placements and box contents fit. These actions have a zero
delta and require the current revision, position 0 and productId 0. In free mode units hold the physical
contents and orderLines provides the totals, remaining partial cartons and shared lastId per product.
GET `/api/sales-orders/{id}/pallet-scan/packing-slip?revision=…` renders only a current, complete tally.
The price-free PDF uses actual quantities per position, including partial boxes. The ordinary packing slip,
shipping state and 3D layout stay separate.

`sales_pallet_scan` is an append-only event table. The additive, rerunnable migration
`docs/migrations/2026-12-19/sales-pallet-scan-postgresql.sql` is wired into the production image and migration
runner. The order row is locked via the same read-only lock as the load record. Run `PalletScanCheck` on
the test classpath for label, assignment and changed-layout checks.

### Saved sessions before an order exists

The staff-only `/api/sales-orders/pick-sessions` list contains saved sessions. GET and POST on
`/{uuid}` return a scanner view with session metadata and no target quantity. START uses a client UUID.
SCAN resolves the active catalogue by outer GTIN. GET `/article?sku=…` looks up a damaged label before a
confirmed MANUAL. Each operation carries a requestId and the current session revision as base. NEW, UNDO,
NAME, ARCHIVE and RESTORE retain the same session. `sales_pick_session` holds the current pallet contents,
and `sales_pick_change` holds the journal. Both are created by the pallet scan migration.

Only ORDER turns those full cartons into a draft. It takes the selected customerId and optionally a
targetOrderId for an empty direct concept from that customer. The transaction locks the session, checks
current packaging, saves through the normal sales service and transfers actual placements into the
order scan journal. A linked session remains read-only. The ordinary order and freight policy applies to
that new order. No inventory posting, signature or shipment takes place. Run `PickSessionCheck` on the test
classpath for the standalone counter and retry checks.

## Customer company checks (2026-12-21)

- Staff GET /api/company-research/CUSTOMER/{id} is local and returns NONE with an actionable basis even
  without an application, a sale or a VAT number. Staff POST starts a check or refreshes the same saved
  identity with ?refresh=true. VIES, register, AI and history data stay in the private research table.
  No customer or tax rule changes. Automatic website intake and the existing global budget stay in place.
- An eligible number plus matching company and country can reuse a check. Other records use a per-buyer key.
  The newest completed check remains while linked. GET /api/company-research/CUSTOMER/{id}/previous returns
  at most three earlier completed reports from the rolling 14-day window. Older JSON is still readable.
- The register can supply a legal form, official address, identification, additional activities and up to
  three published years of turnover, net result and equity. Conflicting identities suppress the profile,
  figures and suggestions. A VAT number from a single matching Belgian register entry or a cited web excerpt
  requires independent positive VIES verification of both number and name. The submitted verdict is unchanged.
- AI segmentation of a cited registered office must match an official record. Postal code and street checks
  also work without AI. No draft address or other contact details go to the model. The staff-only, separately
  throttled POST /api/company-research/vat-preview accepts a draft company, countryCode and vatNumber for
  immediate VIES verification. Only the number goes out. There is no draft storage or paid search.
- On a draft, a Belgian register match can supply a missing VIES address even during an outage. A verified
  French number can supply a registered office through the Annuaire. The number's VIES status stays separate.
  A login approval that explicitly creates a customer accepts optional address, postalCode and city fields.
  The existing access decision, staff confirmation and invitation logic stay unchanged.

## Durable company dossiers and extended research (2026-12-21)

Supersedes automatic refresh after a day. Reopening a completed report, even via POST on a website request,
does not start any provider call. The VAT freshness warning starts after 24 hours. An explicit refresh
still observes the rolling limits. Up to four completed reports are retained per linked customer
identity. A retained request without a customer keeps the last one. Extra or unlinked attempts expire
after 14 days. The staff-only GET /api/company-research/customers returns IDs, last completion timestamps
and running flags, with no report JSON or external calls.

The additive docs/migrations/2026-12-21/company-research-confirmed-postgresql.sql adds an indexed nullable
confirmed_key. This key is only derived for a full VIES number and name match. The existing original keys
remain intact. A bounded startup pass can restore confirmed keys from earlier stored VIES evidence without
web access. After accepting an independently verified number or legal name, the corrected identity can
reuse the original timestamp and public facts without inheriting the submitted typo. Unconfirmed lookups
remain local to that customer. A name conflict cannot transfer an office, registration activity, financial
figure or alternative number. A web profile on name and country alone is explicitly separated.

The three-search limit is allocated between public profile and missing register/financial evidence.
A matched Belgian or French register can overlap web research with VIES. A French register match in the
absence of VIES requires the number in the register itself. The web profile separates sources for offer,
market, channels and geography from a tentative commercial interpretation. Model-only recognition may
suggest an activity but never a date, amount, registration or valid VAT verdict. Published rounded amounts
keep the source precision. Only consecutive 12-month reports in the same currency have a turnover change.
A partial refresh can preserve earlier public facts with their source dates. No stale VAT verdict, address,
active status or alternative is promoted to a new result.

## Public company dashboard data (2026-12-21)

The private report can include Belgian staff FTE at year-end, cash, debt, net margin and equity as a
percentage of assets. Ratios use the source amounts and a positive denominator. Belgian registry metadata
contains up to three dated Staatsblad publications with official PDF links and an affirmative Peppol
invoice flag when explicitly listed. No names of directors or technical contacts are retained. The French
Annuaire can supply the number of open establishments and the net margin. All added fields are optional for
older snapshots. These additions use the existing registry responses without additional provider requests.

## Staff copy of a website invitation (2026-12-21)

The admin-only POST /api/customer-logins/copy-link expects customerId, the login email and accountId.
Omit accountId only for an explicitly confirmed first grant to an unused address. A stale, moved or disabled
login cannot be copied. POST /api/login-requests/{id}/approve-copy uses the normal approval transaction,
including the mismatch decision, and returns request and copy. These endpoints never send mail. The older
invitation commands keep their mail workflow. Both responses are no-store. Never log the body or persist a URL.
The link uses the normal localized account page with a fragment. A manual copy expires after one hour and
replaces an older copy. Copying preserves the mailed link. A new mail, redemption or withdrawal invalidates
all earlier tokens. The nullable manual_copy column is documented in customer-link-copy-postgresql.sql.

## Draft company research, trade names and online presence (2026-12-21)

POST /api/company-research/draft is an explicit staff lookup of company, countryCode and vatNumber. Poll with
?poll=true using the same body. It shares the usual persistent cache, queue, running lease and cost limits.
Only a deliberate ?refresh=true renews a saved result. The number-only vat-preview stays separate and free of
AI. Keep names that contain contact details, unsafe text or identity conflicts out of the verified alias index.
A number-only draft can follow an exact VIES-confirmed holder into a completed record. The original form fields
are never sent to a provider. The three web searches cover the public business, its online channels and
published financials or a separately researched VAT holder. Provider citations supply links. Model knowledge
is labelled as interpretation and cannot verify an amount, date, online account, address or registration.

On name disagreement the verified office is returned as reviewAddress only. Older consumers of suggestion
remain protected. Clients must confirm ownership before applying address fields. No name or VAT replacement,
cross-country copying or automated matching of aliases. The filing identity and financial exclusion remain.
Italian province abbreviations stay in the published source and are removed from the town in the proposal.

GET and POST /api/company-research/CUSTOMER/{id}/sources, DELETE .../sources/{sourceId} manage staff-reviewed
public references for that customer and identity, independently of refresh and history. No server fetch of those
URLs and no model access to staff comments. Reference changes are audited and removed with the customer.
The additive customer-research-sources-postgresql.sql migration describes the new table and index.

A staff-supplied office on a NUMBER reference can also return officeProposal when all address
components parse in the customer's VAT country. This read-only property is never part of the automatic
suggestion. Both office choices require the currently checked VIES holder and explicit review.

## International company reports (2026-12-21)

ResearchMarkets localizes the discovery prompts and optional public directory links. Only a business name,
country and eligible business number identify the subject externally. The ERP never opens model-supplied URLs.
The hosted search reads at most two result pages in the profile or separate holder task. The total web
search budget is four per run, including up to two searches for channels and distribution. The claim lease,
rolling quotas, transaction boundaries and explicit refresh remain in force. Two independent, tool-free
structured selections extract sourced facts and commercial ideas. A failure in either preserves the other.
Store only concise findings, source links and visibly separate suggestions. New JSON fields are additive.

Companies House accepts a separate UK company registration with matching country and legal name.
The VAT verdict remains UNSUPPORTED. Never turn this key into a verified VAT number. The public filing
reader accepts an official filing-history URL and a single redirect to the official document bucket.
Only validated iXBRL facts for the matching entity and filing periods are eligible, in GBP. Average
headcount is different from closing full-time equivalents. No inference of turnover from balance sheets.
France uses the legal name and a separately attributed acronym, exact SIREN, public SIRET and NAF details.
Additional public sites must match the same SIREN and remain separate from any address proposal.

Earlier sourced data may bridge a partial update of the same identity, including variants of a verified
name. Public company-number matches use a separate namespace from VAT. Mismatched names, stale offices,
contact details and earlier VAT verdicts are never silently copied onto customers.

## Live bug round, server side (2026-12-22)

- **All words of a mail** (`GmailProvider.BodyWalk`): Apple Mail and others send words, a photo or PDF, and more words as
  separate parts; only the first part was kept, so "graag 40 in plaats van 20" under a picture never showed. Every text
  part now counts, in order. A mail that is itself a PDF (a scanner) has that file (its part id is empty, which
  `MailInvoiceSearch.file` accepts), and an inline part of a mail without HTML is a file. `MailPiecesPass` reads stored mail of the last year with a file, or without words, once more: 20 a
  minute, newest first, one mailbox a minute, from ten minutes after a start (`INBOX_PIECES_DELAY`,
  `INBOX_PIECES_ENABLED`). Its place stands per mailbox in `inbox_setting` (`mail_pieces_below_<id>`, 0 = done). A
  mail that says no more than its row stays as it is; attachment rows keep their ids; nothing is marked read. The mail of
  a ticked bill is not sorted again: a number below the file would give the bill another key, and it would be open again.
- **`MailSignature`**: a line that counts or prices goods ("40 dozen Rosa", "€ 2,15 per stuk") is never signature, not even
  between contact lines. No new version: stored mails keep their split, the clients show the signature on request.
- **A container's diary holds 2,000 characters** (`NOTES_LENGTH`): a receipt with many differing lines was refused.
  `appendReceiptNote` names the products that fit and counts the rest; every count and remark is on its line as well.
  The remark typed at the receipt stands nowhere else: one that does not fit refuses the receipt with a sentence.
- **Saving a container without `damagedQuantity`** keeps the stored damage (a page opened before a colleague's receipt
  wiped it). A copy (`duplicate`) takes payment terms and percentages, unloading place, grouping, clearance and the ORDERED
  quantities; the notes go along from a CONCEPT only.
- **The stored laadindeling on a concept with fixed pallets** (`SalesOrderService.layoutFixed`: a split part, or a document
  whose freight may not change) is what the pakbon prints; there Bewaren cannot change the order's own pallets. The
  web client has the same rule (`load-record-model.ts` `recordFits`).
- **Cancellation mail**: only a website request (`SalesOrderService.isWebsiteRequest`) is called a request; a quote we made
  ourselves is a quote, sent or not.
- **TICA**: a draft settlement entered by hand gets the document that is imported later (it could never be confirmed). One
  that has a document, or is past DRAFT, keeps its own.
- **Stock locations**: one that holds stock cannot be switched off (as it could not be deleted), and an inactive one no
  longer counts for the website.
- **Texts with a changed `{placeholder}`** are refused with a sentence that names the language and the words to keep.
