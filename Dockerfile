# Build and run on Java 25.
#
# Railway's default buildpacks ship an older JDK; this Dockerfile pins the
# toolchain so the platform has no say in it. Two stages: Maven builds the
# fast-jar, a bare JRE runs it. The Maven stage caches dependencies in a
# separate layer, so code-only pushes rebuild in seconds instead of minutes.

FROM maven:3-eclipse-temurin-25 AS build
WORKDIR /build

# Dependencies first: this layer only invalidates when the pom changes.
COPY pom.xml .
RUN mvn -q -B dependency:go-offline

COPY src ./src
RUN mvn -q -B package -DskipTests

FROM eclipse-temurin:25-jre
WORKDIR /app

# Railway runs schema migrations in this same image before starting the app.
# The PostgreSQL client keeps that path independent from Quarkus/Hibernate, so
# schema validation cannot run before the additive DDL has been applied.
RUN apt-get update \
    && apt-get install -y --no-install-recommends postgresql-client tini \
    && rm -rf /var/lib/apt/lists/*

# Quarkus fast-jar layout: lib/ changes rarely, app code often — copy in
# that order so image pushes stay small.
COPY --from=build /build/target/quarkus-app/lib/ ./lib/

# Install the matching headless browser at image build time. TICA exports use
# short-lived browser processes; no credentials or browser profiles enter the image.
ENV PLAYWRIGHT_BROWSERS_PATH=/ms-playwright
RUN java -cp './lib/main/*' com.microsoft.playwright.CLI install --with-deps --only-shell chromium \
    && rm -rf /var/lib/apt/lists/*
ENV PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1

COPY --from=build /build/target/quarkus-app/*.jar ./
COPY --from=build /build/target/quarkus-app/app/ ./app/
COPY --from=build /build/target/quarkus-app/quarkus/ ./quarkus/

COPY scripts/run-postgresql-schema-migrations.sh ./scripts/
COPY docs/migrations/2026-08-27/public-pickup-locations-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-01/product-supplier-agreement-photos-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-01/product-line-discount-target-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-03/document-media-manager-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-03/media-folders-shares-web-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-03/sales-order-column-lengths-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-03/website-visits-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-03/purchase-line-issue-note-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-04/purchase-order-inspection-cost-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-04/purchase-order-other-costs-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-04/orders-archived-at-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-04/sales-order-extra-lines-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-04/product-photo-lead-roles-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-04/category-photos-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-04/stock-movement-purchase-order-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-07/sales-order-partner-deal-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/partner-customers-and-settlements-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/sales-channel-and-company-costs-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/product-cost-history-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/push-subscription-username-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/recurring-costs-and-bank-balances-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/purchase-order-partner-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/purchase-line-extra-share-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/purchase-order-separate-allocation-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/partner-invoices-and-incoming-payments-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/bank-balance-as-of-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-09/bank-movements-and-refunds-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-09/partner-schedules-and-partial-settlements-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-09/advance-quote-arrangements-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-10/partner-advance-contents-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-10/partner-advance-financing-basis-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-10/partner-invoice-declaration-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-10/deleted-items-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-11/sales-splits-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-11/sales-line-availability-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-13/container-cost-markup-mode-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-13/greek-language-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/sales-line-cost-snapshot-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/media-link-company-cost-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/customer-fiscal-representative-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/purchase-order-payment-split-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/company-number-prefixes-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/company-partner-number-series-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/purchase-payment-settles-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-11/purchase-payment-instalment-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-08/purchase-payment-payees-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-13/shared-supplier-agreements-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-14/website-quote-settings-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-21/family-catalogue-photo-choices-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-21/product-20ft-capacity-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-22/product-family-localized-tags-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-22/product-shopify-identities-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-22/product-short-skus-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-22/product-localized-tags-seed-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-22/product-sales-unit-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-22/family-website-quote-photo-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-22/product-unit-key-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-24/catalog-export-order-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-25/credit-notes-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-27/product-text-variant-size-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-28/product-text-variant-size-neutral-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-28/prospects-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-29/purchase-supplier-credit-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-29/purchase-order-freight-via-supplier-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-30/glass-box-twelve-roses-postgresql.sql ./migrations/
COPY docs/migrations/2026-09-30/sales-advance-billing-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-01/glass-box-thirteen-roses-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-05/customer-account-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-08/sales-web-order-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-09/stock-inventory-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-11/staff-contact-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-12/cost-parties-fairs-and-incl-amount-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-12/bank-links-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-12/vat-regimes-and-cost-payments-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-13/odoo-bank-source-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-13/bank-account-registry-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-13/odoo-cost-import-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-13/bank-cost-registration-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-14/product-order-step-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-15/purchase-invoice-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-15/purchase-document-invoice-kind-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-16/cash-forecast-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-16/bank-classification-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-16/product-cost-history-basis-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-19/tica-sales-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-19/tica-settlement-documents-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-19/tica-settlements-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-19/odoo-bank-auto-sync-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-19/purchase-document-proforma-kind-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-20/product-channel-price-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-20/tica-stock-ledger-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-20/cost-party-aliases-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-20/purchase-payment-origin-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-25/product-supplier-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-25/stock-batches-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-25/odoo-document-mark-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-08/bank-ai-match-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-26/container-tracking-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-26/container-vessel-link-postgresql.sql ./migrations/
COPY docs/migrations/2026-10-26/container-arrival-reminders-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-04/sales-order-pallet-count-rule-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-06/customer-prices-and-catalog-exports-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-06/sales-line-price-source-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-07/customer-crm-status-touchpoints-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-10/purchase-order-arrival-moved-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-10/sales-line-per-piece-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-10/partner-portal-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-12/partner-portal-r2-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-13/stock-radar-removed-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-15/purchase-order-arrivals-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-15/customer-login-activity-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-16/purchase-order-bill-and-port-arrival-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-16/purchase-order-departure-by-hand-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-20/sales-request-prices-shown-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-25/customer-price-history-reference-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-25/sales-pallet-copy-source-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-25/sales-order-deense-kar-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-26/sales-order-vat-choice-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-26/sales-order-pallet-spill-postgresql.sql ./migrations/
COPY docs/migrations/2026-11-26/catalog-export-load-basis-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-07/inbox-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-08/inbox-round7-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-10/product-tica-location-prices-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-10/product-tica-price-sales-points-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-10/product-sku-codes-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-10/sales-load-record-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-10/inbox-round9-clean-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-10/inbox-round9-send-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-10/inbox-round9-fast-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-10/inbox-round9-legs-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-11/inbox-chat-bulk-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-13/inbox-unsubscribe-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-15/inbox-mail-sort-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-14/sales-stock-guide-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-15/photo-rendition-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-17/carton-artwork-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-17/cost-supplier-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-17/inbox-invoice-facts-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-18/bank-line-parts-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-18/planner-mail-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-18/shared-files-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-18/website-stock-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-19/company-research-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-19/inbox-sales-archive-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-19/carrier-markup-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-19/customer-insight-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-19/sales-pallet-scan-postgresql.sql ./migrations/
COPY docs/migrations/2026-12-20/sales-structured-reference-postgresql.sql ./migrations/
RUN chmod 0555 ./scripts/run-postgresql-schema-migrations.sh

# Retain image-heavy PDF export headroom while allowing the idle heap to shrink
# to 128 MiB. Keep the existing idle collection policy: a periodic full G1
# collection can reclaim old image buffers without waiting for mixed GC cycles.
# Framework/native memory remains outside this heap floor; 3 GiB is the heap
# ceiling, not a process-RAM limit. SoftMaxHeapSize is not used by G1.
#
# Native memory (2026-12-06): the container grew from ~1.2 GB after a deploy to
# ~5.2 GB within four working days and stayed there, while the heap is allowed
# to shrink. Image decoding, fonts and PDF compression allocate outside the heap
# through glibc malloc, which keeps freed memory in per-thread arenas and does
# not hand it back. MALLOC_ARENA_MAX=2 caps those arenas; TrimNativeHeapInterval
# makes the JVM return freed native memory to the system every minute.
ENV MALLOC_ARENA_MAX=2
ENV JAVA_TOOL_OPTIONS="-XX:+UseG1GC -Xms128m -Xmx3g \
    -XX:G1PeriodicGCInterval=120000 -XX:-G1PeriodicGCInvokesConcurrent \
    -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=30 \
    -XX:MaxMetaspaceSize=320m -Xss512k -XX:+ExitOnOutOfMemoryError \
    -XX:TrimNativeHeapInterval=60000"

# Railway injects PORT; application.properties picks it up.
EXPOSE 8080
ENV QUARKUS_PROFILE=prod
ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["java", "-jar", "quarkus-run.jar"]
