package be.enrosed.media.share;

import be.enrosed.finance.adapter.out.persistence.CompanyCostEntity;
import be.enrosed.media.MediaDtos;
import be.enrosed.media.MediaKind;
import be.enrosed.media.MediaRole;
import be.enrosed.media.MediaService;
import be.enrosed.media.MediaTargetType;
import be.enrosed.media.MediaUploadPolicy;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.security.AdminIdentityProvider;
import be.enrosed.shared.security.CurrentActor;
import be.enrosed.sourcing.application.PurchaseOrderService;
import be.enrosed.sourcing.domain.PurchaseDocument;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Gedeeld (2026-12-18): a file shared from the phone or the web goes into the media library first, exactly as an
 * upload in Documenten & media (type sniffed from the bytes, the same bytes give the same asset, parked under Overig);
 * these rows keep the share, the server's proposal and where it went. Nothing is filed, booked or linked here before a
 * person's own request: accept and file call the existing services (a purchase document through
 * PurchaseOrderService.addDocument, a media link, a folder move) in that request, with the item locked, so a double
 * tap files once. Terugzetten takes back, within 7 days, exactly what filing made and nothing else.
 *
 * Who sees what (D3, 2026-12-18): everyone's shares, each row with who shared it.
 */
@ApplicationScoped
public class SharedFileService {
    static final Set<String> SOURCES = Set.of("SHARE", "OPEN_IN", "FILES", "WEB");
    static final Duration UNDO = Duration.ofDays(7);
    static final Set<String> INVOICE_KINDS = Set.of("SUPPLIER_INVOICE", "RECEIPT", "CREDIT_NOTE", "COMMERCIAL_INVOICE");
    static final String CHANGED = "Deze deelcode hoort bij een ander bestand. Deel het opnieuw.";
    /** Opnieuw lezen on an item whose reading took the process down or failed twice (409). */
    static final String SPENT = "Dit bestand kan niet gelezen worden; kies zelf waar het hoort.";
    private static final int MAX_OPEN = 50;
    private static final int MAX_RECENT = 100;
    private static final int RECENT_DAYS = 14;

    /**
     * An open item counts as done and leaves the open list at once when its PDF got a link or became a purchase
     * document, or when every one of its files hangs somewhere and at least one of them got that place after the share:
     * a lost /done, or the same file attached elsewhere by hand, never leaves a stale row. "Every file" keeps an item
     * open when another share that holds one of the same pictures is filed: its other pictures still wait for him.
     */
    static final String LINKED_SQL = "((exists (select 1 from shared_file lf where lf.item_id = i.id)"
            + " and not exists (select 1 from shared_file lf where lf.item_id = i.id"
            + " and not exists (select 1 from media_link ml where ml.asset_id = lf.asset_id)"
            + " and not exists (select 1 from media_legacy_source ms where ms.asset_id = lf.asset_id))"
            + " and exists (select 1 from shared_file lf join shared_drop ld on ld.id = lf.drop_id where lf.item_id = i.id and ("
            + "exists (select 1 from media_link ml where ml.asset_id = lf.asset_id and ml.created_at > ld.created_at)"
            + " or exists (select 1 from media_legacy_source ms where ms.asset_id = lf.asset_id and ms.indexed_at > ld.created_at))))"
            + " or (i.pdf_asset_id is not null and (exists (select 1 from media_link ml where ml.asset_id = i.pdf_asset_id and ml.created_at > i.created_at)"
            + " or exists (select 1 from media_legacy_source ms where ms.asset_id = i.pdf_asset_id and ms.indexed_at > i.created_at))))";
    static final String OPEN_SQL = "i.state in ('READY', 'UNREAD') and not " + LINKED_SQL;

    @Inject EntityManager em;
    @Inject MediaService media;
    @Inject PurchaseOrderService orders;
    @Inject CurrentActor actor;
    @Inject AdminIdentityProvider names;
    @Inject ObjectMapper json;
    @Inject SharedReader reader;
    @Inject Event<SharedReader.Read> reading;

    @ConfigProperty(name = "enrosed.share.per-day-files", defaultValue = "200") int perDayFiles;

    public record NamedFile(String name, MediaUploadPolicy.ValidatedFile file) {}

    public record Upload(String requestId, String source, Instant sharedAt, String note, boolean read, List<NamedFile> files) {}

    public record Outcome(int status, SharedDtos.Drop drop) {}

    /* ================================================================== upload */

    @Transactional
    public Outcome upload(Upload upload) {
        String me = actor.current().username();
        List<String> shas = upload.files().stream().map(file -> sha256(file.file().bytes())).toList();
        SharedDropEntity known = drop(upload.requestId(), true);
        if (known != null) return new Outcome(200, retry(known, shas));
        long today = ((Number) em.createNativeQuery("select count(*) from shared_file f join shared_drop d on d.id = f.drop_id"
                        + " where d.created_by = :me and d.created_at >= :since")
                .setParameter("me", me).setParameter("since", SharedReader.startOfToday()).getSingleResult()).longValue();
        if (today + upload.files().size() > perDayFiles) throw refusal(429, null, "Vandaag al " + perDayFiles + " bestanden gedeeld.");
        Instant now = Instant.now();
        /* Two retries of one share at the same moment can never make two drops. */
        Object inserted = em.createNativeQuery("insert into shared_drop (request_id, created_by, created_at, shared_at, source, note, file_count,"
                        + " read_wanted, state, attempts) values (:request, :me, :now, :shared, :source, :note, :count, :read, :state, 0)"
                        + " on conflict (request_id) do nothing returning id")
                .setParameter("request", upload.requestId()).setParameter("me", me).setParameter("now", now)
                .setParameter("shared", upload.sharedAt() == null ? now : upload.sharedAt()).setParameter("source", upload.source())
                .setParameter("note", upload.note()).setParameter("count", (short) upload.files().size()).setParameter("read", upload.read())
                .setParameter("state", SharedDropEntity.READING)
                .getResultStream().findFirst().orElse(null);
        if (inserted == null) return new Outcome(200, retry(drop(upload.requestId(), true), shas));
        SharedDropEntity drop = em.find(SharedDropEntity.class, ((Number) inserted).longValue(), LockModeType.PESSIMISTIC_WRITE);
        List<SharedFileEntity> files = new ArrayList<>();
        for (int index = 0; index < upload.files().size(); index++) {
            NamedFile named = upload.files().get(index);
            MediaDtos.UploadResult stored = media.upload(named.name(), named.file(), null);
            /* Shared again, so wanted again: bytes that an older "Niet nodig" put in Archief come back, or no booking could link them. */
            if (stored.reused()) restoreSetAside(stored.asset().id());
            SharedFileEntity file = new SharedFileEntity();
            file.dropId = drop.id;
            file.position = (short) (index + 1);
            file.contentSha256 = shas.get(index);
            file.assetId = stored.asset().id();
            file.reused = stored.reused();
            file.createdAt = now;
            em.persist(file);
            files.add(file);
        }
        em.flush();
        /* Every file already hangs somewhere: nothing to read, the item says where. */
        List<String> places = new ArrayList<>();
        for (SharedFileEntity file : files) places.add(file.reused ? placeOf(file.assetId, now) : null);
        if (places.stream().allMatch(place -> place != null)) {
            SharedItemEntity item = newItem(drop, me, now, SharedItemEntity.DONE);
            item.title = SharedReadingPrompt.cut(originalName(files.get(0).assetId), 120);
            item.doneHow = "ALREADY";
            item.doneLabel = SharedReadingPrompt.cut(places.get(0).replaceFirst("^Staat al bij ", ""), 120);
            item.doneAt = now;
            item.doneBy = me;
            em.persist(item);
            em.flush();
            for (SharedFileEntity file : files) file.itemId = item.id;
            drop.state = SharedDropEntity.READ;
            return new Outcome(200, view(drop));
        }
        /* The same bytes already sit in one open item: that item, no second one. */
        Long open = null;
        boolean allInOne = true;
        for (SharedFileEntity file : files) {
            Long holder = file.reused ? openItemWith(file.assetId, drop.id) : null;
            if (holder == null || open != null && !open.equals(holder)) { allInOne = false; break; }
            open = holder;
        }
        if (allInOne && open != null) {
            drop.state = SharedDropEntity.READ;
            return new Outcome(200, view(drop));
        }
        /* The same bytes are still being read in another share: no second reading, that share's items answer. */
        if (files.stream().allMatch(file -> file.reused && readingDropWith(file.assetId, drop.id) != null)) {
            drop.state = SharedDropEntity.READ;
            return new Outcome(200, view(drop));
        }
        reading.fire(new SharedReader.Read(drop.id));
        return new Outcome(202, view(drop));
    }

    private SharedDtos.Drop retry(SharedDropEntity drop, List<String> shas) {
        @SuppressWarnings("unchecked")
        List<String> stored = em.createNativeQuery("select content_sha256 from shared_file where drop_id = :drop order by position")
                .setParameter("drop", drop.id).getResultList();
        if (!new java.util.TreeSet<>(stored).equals(new java.util.TreeSet<>(shas)) || stored.size() != shas.size()) {
            throw refusal(409, "SHARE_REQUEST_CHANGED", CHANGED);
        }
        return view(drop);
    }

    /* ================================================================== reading the list */

    @Transactional
    public SharedDtos.Drop drop(String requestId) {
        SharedDropEntity drop = drop(requestId, false);
        if (drop == null) throw new NotFoundException("Gedeeld bestand", 0L);
        return view(drop);
    }

    @Transactional
    public SharedDtos.Item item(long id) {
        return items(List.of(required(id))).get(0);
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public SharedDtos.ListView list(String view) {
        boolean recent = "recent".equalsIgnoreCase(view);
        List<SharedDtos.Drop> busy = readingDrops();
        List<Long> ids;
        if (recent) {
            ids = longs(em.createNativeQuery("select i.id from shared_item i where i.created_at >= :since and i.state <> 'READING'"
                            + " and coalesce(i.done_how, '') <> 'SPLIT' order by i.created_at desc, i.id desc")
                    .setParameter("since", Instant.now().minus(Duration.ofDays(RECENT_DAYS))).setMaxResults(MAX_RECENT).getResultList());
        } else {
            ids = longs(em.createNativeQuery("select i.id from shared_item i where " + OPEN_SQL + " order by i.created_at desc, i.id desc")
                    .setMaxResults(MAX_OPEN).getResultList());
        }
        long open = ((Number) em.createNativeQuery("select count(*) from shared_item i where " + OPEN_SQL).getSingleResult()).longValue();
        return new SharedDtos.ListView(busy, items(load(ids)), open);
    }

    @Transactional
    public SharedDtos.Summary summary() {
        Object[] row = (Object[]) em.createNativeQuery("select count(*), count(*) filter (where i.state = 'READY'),"
                + " count(*) filter (where i.kind in ('SUPPLIER_INVOICE', 'RECEIPT', 'CREDIT_NOTE', 'COMMERCIAL_INVOICE'))"
                + " from shared_item i where " + OPEN_SQL).getSingleResult();
        long busy = ((Number) em.createNativeQuery("select count(*) from shared_drop where state = 'READING'").getSingleResult()).longValue();
        return new SharedDtos.Summary(((Number) row[0]).longValue(), ((Number) row[1]).longValue(), busy, ((Number) row[2]).longValue(),
                reader.available());
    }

    /** The stored invoice reading, exactly as POST /api/invoice-reading answers it. */
    @Transactional
    public String reading(long id) {
        SharedItemEntity item = required(id);
        if (item.readingJson == null || !"READY".equals(item.readingState)) throw new NotFoundException("Factuurlezing", id);
        return item.readingJson;
    }

    /**
     * The server's own text of the item's one file (XLSX, DOCX, CSV, TXT, or a PDF with a text layer), at most 15,000
     * characters, read with the same bounded reader as the sort: for Offerte uit tekst when the file itself cannot go.
     */
    @Transactional
    public SharedDtos.TextView text(long id) {
        SharedItemEntity item = required(id);
        List<SharedFileEntity> files = files(item.id);
        /* A file whose reading took the process down or failed twice is never parsed again. */
        if (files.size() == 1 && !Boolean.TRUE.equals(item.spent) && !isPicture(files.get(0).assetId)) {
            MediaService.FileRef ref = media.file(files.get(0).assetId);
            SharedText.PreRead read = SharedText.read(bytes(ref), ref.contentType());
            if (read.textLayer() && !read.text().isBlank()) return new SharedDtos.TextView(ref.originalFilename(), read.text());
        }
        throw refusal(404, null, "Dit bestand heeft geen leesbare tekst.");
    }

    /* ================================================================== his taps */

    /**
     * A filing on a PO whose dossier already holds the most of that kind: the dossier's own 409. The proposals that
     * would be refused the same way are kept as questions in this same transaction, so it commits.
     */
    static final class DossierFull extends BusinessRuleException {
        DossierFull(PurchaseDocument.Kind kind) {
            /* addDocument's own sentences: this check runs first, so nothing is undone by a rollback. */
            super(SharedPlaces.dossierMost(kind) == 10 ? "Per container horen hoogstens tien factuurbestanden"
                    : "Per categorie horen hoogstens vijf bestanden bij een order");
        }
    }

    /** One tap on a choice the server made: files exactly that, nothing the client rebuilt. */
    @Transactional(dontRollbackOn = DossierFull.class)
    public SharedDtos.Item accept(long id, SharedDtos.AcceptRequest request) {
        SharedItemEntity item = locked(id);
        SharedDtos.Stored stored = stored(item);
        int number = request == null || request.choice() == null ? 0 : request.choice();
        SharedPlaces.Choice choice = null;
        if (stored != null && number == 0) choice = stored.proposal();
        else if (stored != null && stored.alternatives() != null && number >= 1 && number <= stored.alternatives().size()) choice = stored.alternatives().get(number - 1);
        if (choice == null) throw new BusinessRuleException("Deze keuze bestaat niet meer. Vernieuw de lijst.");
        switch (choice.action()) {
            case "FILE" -> { /* below */ }
            case "BOOK" -> throw new BusinessRuleException("Dit gaat via Factuur boeken.");
            case "QUOTE" -> throw new BusinessRuleException("Dit gaat via Offerte maken.");
            case "ASIDE" -> throw new BusinessRuleException("Dit is niet nodig; zet het opzij met Niet nodig.");
            default -> throw new BusinessRuleException("Kies eerst waar het hoort.");
        }
        SharedPlaces.Target target = choice.target();
        String documentKind = request != null && request.documentKind() != null && !request.documentKind().isBlank()
                ? request.documentKind() : choice.documentKind();
        return file(item, new SharedDtos.FileRequest(target.type(), "FOLDER".equals(target.type()) ? null : target.id(), target.ids(),
                "FOLDER".equals(target.type()) ? target.id() : null, documentKind, choice.documentLabel(), choice.asPdf()));
    }

    @Transactional(dontRollbackOn = DossierFull.class)
    public SharedDtos.Item file(long id, SharedDtos.FileRequest request) {
        return file(locked(id), request);
    }

    private SharedDtos.Item file(SharedItemEntity item, SharedDtos.FileRequest request) {
        if (request == null || request.targetType() == null) throw new BusinessRuleException("Kies waar het hoort.");
        String type = request.targetType().strip().toUpperCase(Locale.ROOT);
        Long targetId = "FOLDER".equals(type) ? request.folderId() : request.targetId();
        if (SharedItemEntity.DONE.equals(item.state)) {
            if ("FILED".equals(item.doneHow) && type.equals(item.doneType) && java.util.Objects.equals(targetId, item.doneId)) return items(List.of(item)).get(0);
            throw new BusinessRuleException("Dit bestand staat al bij " + (item.doneLabel == null ? "een andere plaats" : item.doneLabel) + ".");
        }
        if (SharedItemEntity.SET_ASIDE.equals(item.state)) throw new BusinessRuleException("Dit staat opzij. Bekijk het eerst opnieuw.");
        if (SharedItemEntity.READING.equals(item.state)) throw new BusinessRuleException("Dit wordt nog gelezen.");
        List<SharedFileEntity> files = files(item.id);
        if (files.isEmpty()) throw new BusinessRuleException("Dit bestand bestaat niet meer.");
        boolean pictures = files.stream().allMatch(file -> isPicture(file.assetId));
        String label = request.label() == null || request.label().isBlank() ? null : SharedReadingPrompt.line(request.label(), 120);
        Instant now = Instant.now();
        List<Long> links = new ArrayList<>();
        List<Long> archived = new ArrayList<>();
        List<Long> restored = new ArrayList<>();
        Map<Long, Long> folders = new LinkedHashMap<>();
        Long orderId = null;
        Long documentId = null;
        String documentKind = null;
        String documentLabel = null;
        String doneLabel;
        Long doneRef = null;
        switch (type) {
            case "PURCHASE_ORDER" -> {
                if (targetId == null) throw new BusinessRuleException("Kies de container.");
                String filed = filedOnOrder(item.id, targetId, files);
                if (filed != null) throw new BusinessRuleException("Dit bestand staat al bij " + filed + ".");
                PurchaseDocument.Kind kind = documentKind(request.documentKind());
                /* Before anything is written: a full dossier refuses, and every proposal that would meet it only asks. */
                long inKind = dossierCount(targetId, kind);
                if (inKind >= SharedPlaces.dossierMost(kind)) {
                    askOnFullDossier(targetId, kind, inKind, null);
                    throw new DossierFull(kind);
                }
                long assetId;
                if (pictures) {
                    assetId = pdfAsset(item, files);
                    for (SharedFileEntity file : files) archiveOwn(file, archived);
                } else {
                    if (files.size() != 1) throw new BusinessRuleException("Kies één bestand.");
                    assetId = files.get(0).assetId;
                }
                MediaService.FileRef ref = media.file(assetId);
                byte[] bytes = bytes(ref);
                folders.put(assetId, folderOf(assetId));
                PurchaseDocument document = orders.addDocument(targetId, kind, label, null, pictures ? pdfName(item) : ref.originalFilename(),
                        ref.contentType(), bytes);
                /* This filing filled it: the others that propose the same would be refused next. */
                if (inKind + 1 >= SharedPlaces.dossierMost(kind)) askOnFullDossier(targetId, kind, inKind + 1, item.id);
                orderId = targetId;
                documentId = document.id();
                documentKind = document.kind().name();
                documentLabel = document.label();
                doneRef = document.id();
                doneLabel = poNumber(targetId) + " · " + (label == null ? kind.dutchLabel() : label);
            }
            case "COMPANY_COST" -> {
                if (targetId == null || em.find(CompanyCostEntity.class, targetId) == null) throw new NotFoundException("Kost", targetId == null ? 0 : targetId);
                long assetId = single(item, files, pictures, request.asPdf(), archived);
                restoreIfArchived(assetId, restored);
                folders.put(assetId, folderOf(assetId));
                Long link = linkNew(assetId, MediaTargetType.COMPANY_COST, targetId);
                if (link != null) links.add(link);
                doneRef = link;
                CompanyCostEntity cost = em.find(CompanyCostEntity.class, targetId);
                doneLabel = "kost " + SharedReadingPrompt.cut(cost.party == null || cost.party.isBlank() ? cost.description : cost.party, 60);
            }
            case "PRODUCT" -> {
                List<Long> products = new ArrayList<>(new LinkedHashSet<>(request.productIds() == null || request.productIds().isEmpty()
                        ? targetId == null ? List.of() : List.of(targetId) : request.productIds()));
                if (products.isEmpty()) throw new BusinessRuleException("Kies een product.");
                if (products.size() > 10) throw new BusinessRuleException("Hoogstens 10 producten tegelijk.");
                targetId = products.get(0);
                List<Long> assets = files.stream().map(file -> file.assetId).toList();
                for (Long assetId : assets) {
                    restoreIfArchived(assetId, restored);
                    folders.put(assetId, folderOf(assetId));
                }
                for (Long product : products) {
                    for (Long assetId : assets) {
                        Long link = linkNew(assetId, MediaTargetType.PRODUCT, product);
                        if (link != null) links.add(link);
                    }
                }
                doneLabel = products.size() == 1 ? productName(products.get(0)) : products.size() + " producten";
            }
            case "FOLDER" -> {
                if (targetId == null) throw new BusinessRuleException("Kies een map.");
                List<Long> assets = pictures && Boolean.TRUE.equals(request.asPdf()) ? List.of(single(item, files, true, true, archived))
                        : files.stream().map(file -> file.assetId).toList();
                for (Long assetId : assets) {
                    restoreIfArchived(assetId, restored);
                    folders.put(assetId, folderOf(assetId));
                    media.move(assetId, targetId);
                }
                doneLabel = "map " + folderName(targetId);
            }
            default -> throw new BusinessRuleException("Kies een container, kost, product of map.");
        }
        item.state = SharedItemEntity.DONE;
        item.doneHow = "FILED";
        item.doneType = type;
        item.doneId = targetId;
        item.doneRef = doneRef;
        item.doneLabel = SharedReadingPrompt.cut(doneLabel, 120);
        item.doneAt = now;
        item.doneBy = actor.current().username();
        item.updatedAt = now;
        Map<Long, Long> placed = new LinkedHashMap<>();
        for (Long assetId : folders.keySet()) placed.put(assetId, folderOf(assetId));
        item.undoJson = write(new SharedDtos.Undo(orderId, documentId, links, archived, folders, restored, documentKind, documentLabel, placed));
        return items(List.of(item)).get(0);
    }

    /**
     * The dossier's files of this kind outside payments, counted as PurchaseOrderService.addDocument counts them, with
     * the order locked as addDocument locks it (the same row lock, taken first), so two filings never both pass.
     */
    private long dossierCount(long orderId, PurchaseDocument.Kind kind) {
        em.createNativeQuery("select id from purchase_order where id = :id for update").setParameter("id", orderId).getResultList();
        return ((Number) em.createNativeQuery("select count(*) from purchase_document where orderid = :order and paymentid is null"
                + " and kind = :kind").setParameter("order", orderId).setParameter("kind", kind.name()).getSingleResult()).longValue();
    }

    /**
     * Every open item whose proposal files on this PO as this kind becomes a question (MEDIUM, the line ends with "?",
     * why "al 5 keer Packing list"), as SharedPlaces decides for a dossier that was full when the share was read: it
     * leaves Bewaar alle and the one-tap row, his tap opens it. Only the proposal changes. An item another request holds
     * right now is skipped, never waited for (that request waits for this order's lock, so waiting would deadlock): it
     * is filed or meets this same refusal, which asks for it.
     */
    private void askOnFullDossier(long orderId, PurchaseDocument.Kind kind, long count, Long filedNow) {
        String why = SharedPlaces.fullWhy(count, kind);
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("select id, proposal_json from shared_item where state in ('READY', 'UNREAD')"
                + " and proposal_json like '%PURCHASE_ORDER%'").getResultList();
        Instant now = Instant.now();
        for (Object[] row : rows) {
            if (filedNow != null && filedNow.equals(((Number) row[0]).longValue())) continue;
            String before = (String) row[1];
            SharedDtos.Stored stored = read(before, SharedDtos.Stored.class);
            SharedPlaces.Choice proposal = stored.proposal();
            if (proposal == null || !"FILE".equals(proposal.action()) || proposal.target() == null
                    || !"PURCHASE_ORDER".equals(proposal.target().type()) || !Long.valueOf(orderId).equals(proposal.target().id())) continue;
            String proposed = proposal.documentKind() == null ? PurchaseDocument.Kind.OTHER.name() : proposal.documentKind();
            if (!kind.name().equals(proposed)) continue;
            SharedPlaces.Choice asked = SharedPlaces.asked(proposal, why);
            if (asked.equals(proposal)) continue;
            String after = write(new SharedDtos.Stored(asked, stored.alternatives(), stored.customer(), stored.unread()));
            long id = ((Number) row[0]).longValue();
            /* Locked by this request already (the item tapped) or taken now; held by another request: skipped. The update
               below still checks the proposal it read, in case that request changed it meanwhile. */
            if (em.createNativeQuery("select id from shared_item where id = :id for update skip locked").setParameter("id", id)
                    .getResultList().isEmpty()) continue;
            em.createNativeQuery("update shared_item set proposal_json = :after, certainty = case when certainty = 'LOW' then certainty"
                            + " else 'MEDIUM' end, updated_at = :now where id = :id and state in ('READY', 'UNREAD') and proposal_json = :before")
                    .setParameter("after", after).setParameter("now", now).setParameter("id", id)
                    .setParameter("before", before).executeUpdate();
        }
    }

    /** Booked in Factuur boeken, or a quote made from it: the record must exist. */
    @Transactional
    public SharedDtos.Item done(long id, SharedDtos.DoneRequest request) {
        SharedItemEntity item = locked(id);
        String how = request == null || request.how() == null ? "" : request.how().strip().toUpperCase(Locale.ROOT);
        String type = request == null || request.type() == null ? "" : request.type().strip().toUpperCase(Locale.ROOT);
        if (!Set.of("BOOKED", "QUOTED").contains(how)) throw new BusinessRuleException("Zeg of het geboekt is of een offerte werd.");
        String table = switch (type) {
            case "COMPANY_COST" -> "company_cost";
            case "PURCHASE_ORDER" -> "purchase_order";
            case "SALES_ORDER" -> "sales_order";
            default -> throw new BusinessRuleException("Zeg bij welke kost, container of offerte het hoort.");
        };
        if (request.id() == null || ((Number) em.createNativeQuery("select count(*) from " + table + " where id = :id")
                .setParameter("id", request.id()).getSingleResult()).longValue() == 0) {
            throw new NotFoundException(switch (type) {
                case "COMPANY_COST" -> "Kost";
                case "PURCHASE_ORDER" -> "Inkooporder";
                default -> "Offerte";
            }, request.id() == null ? 0L : request.id());
        }
        if (SharedItemEntity.DONE.equals(item.state) && how.equals(item.doneHow) && type.equals(item.doneType) && request.id().equals(item.doneId)) {
            return items(List.of(item)).get(0);
        }
        boolean open = SharedItemEntity.READY.equals(item.state) || SharedItemEntity.UNREAD.equals(item.state)
                || SharedItemEntity.DONE.equals(item.state) && "LINKED".equals(item.doneHow);
        if (!open) throw new BusinessRuleException("Dit bestand staat al bij " + (item.doneLabel == null ? "een andere plaats" : item.doneLabel) + ".");
        Instant now = Instant.now();
        item.state = SharedItemEntity.DONE;
        item.doneHow = how;
        item.doneType = type;
        item.doneId = request.id();
        item.doneRef = null;
        item.doneLabel = SharedReadingPrompt.cut(recordLabel(type, request.id()), 120);
        item.doneAt = now;
        item.doneBy = actor.current().username();
        item.updatedAt = now;
        item.undoJson = null;
        return items(List.of(item)).get(0);
    }

    /** Terugzetten: within 7 days, exactly what filing made, while nothing else uses it. */
    @Transactional
    public SharedDtos.Item undo(long id) {
        SharedItemEntity item = locked(id);
        /* A retry after a lost answer: already back in the list, nothing more to take back. */
        if (SharedItemEntity.READY.equals(item.state) || SharedItemEntity.UNREAD.equals(item.state)) return items(List.of(item)).get(0);
        if (!SharedItemEntity.DONE.equals(item.state) || !"FILED".equals(item.doneHow) || item.undoJson == null
                || item.doneAt == null || item.doneAt.plus(UNDO).isBefore(Instant.now())) {
            throw new BusinessRuleException("Terugzetten kan hier niet meer.");
        }
        SharedDtos.Undo undo = read(item.undoJson, SharedDtos.Undo.class);
        if (undo.documentId() != null) {
            @SuppressWarnings("unchecked")
            List<Object[]> rows = em.createNativeQuery("select d.paymentid, (select count(*) from purchase_invoice i where i.document_id = d.id),"
                    + " d.kind, d.label from purchase_document d where d.id = :id").setParameter("id", undo.documentId()).getResultList();
            if (!rows.isEmpty()) {
                Object[] row = rows.get(0);
                /* Used by an invoice or a payment, or renamed or given another kind in the dossier since: his now, not ours. */
                boolean changed = undo.documentKind() != null && (!undo.documentKind().equals(row[2])
                        || !java.util.Objects.equals(blankToNull(undo.documentLabel()), blankToNull((String) row[3])));
                if (row[0] != null || ((Number) row[1]).longValue() > 0 || changed) {
                    throw new BusinessRuleException("Dit wordt al gebruikt; pas het aan in het dossier.");
                }
                orders.deleteDocument(undo.orderId(), undo.documentId());
            }
        }
        for (Long linkId : undo.links() == null ? List.<Long>of() : undo.links()) {
            Object[] link = linkRow(linkId);
            if (link != null) media.unlink(((Number) link[0]).longValue(), linkId);
        }
        for (Long assetId : undo.archived() == null ? List.<Long>of() : undo.archived()) restore(assetId);
        /* Back to Archief only what filing took out of it and that hangs nowhere else now. */
        for (Long assetId : undo.restored() == null ? List.<Long>of() : undo.restored()) {
            if (exists(assetId) && hangsAt(assetId, null) == null) archive(assetId);
        }
        if (undo.folders() != null) {
            for (Map.Entry<Long, Long> entry : undo.folders().entrySet()) {
                if (exists(entry.getKey()) && stillPlaced(entry.getKey(), entry.getValue(), undo)) media.move(entry.getKey(), entry.getValue());
            }
        }
        reopenState(item);
        return items(List.of(item)).get(0);
    }

    /**
     * A file goes back to its folder only while it is still where filing left it: the folder of the move or the link, or
     * for a dossier copy any folder under Inkooporders (the indexer moves it there within the minute). Moved since by
     * hand: it stays where he put it.
     */
    private boolean stillPlaced(long assetId, Long before, SharedDtos.Undo undo) {
        Long now = folderOf(assetId);
        if (java.util.Objects.equals(now, before)) return false;
        if (undo.placed() == null) return true;
        if (undo.placed().containsKey(assetId) && java.util.Objects.equals(now, undo.placed().get(assetId))) return true;
        return undo.orderId() != null && now != null && "inkooporders".equals(rootName(now));
    }

    private String rootName(long folderId) {
        Object name = em.createNativeQuery("with recursive up(id, parent_id, name, depth) as (select id, parent_id, name, 0 from media_folder where id = :id"
                        + " union all select f.id, f.parent_id, f.name, up.depth + 1 from media_folder f join up on f.id = up.parent_id where up.depth < 20)"
                        + " select lower(name) from up where parent_id is null")
                .setParameter("id", folderId).getResultStream().findFirst().orElse(null);
        return name == null ? null : name.toString().strip();
    }

    /**
     * "Niet nodig": the item leaves the list and nothing else changes. Its files stay where they are (a file that hangs
     * nowhere stays parked in Overig), so a later booking of the same bytes from Factuur boeken, the mail or a new share
     * can always link the invoice: a cost never without its invoice. Departure from PLAN 1.2 (2026-12-18, third review):
     * set-aside no longer moves files to Archief, because an archived file refuses every link.
     */
    @Transactional
    public SharedDtos.Item setAside(long id) {
        SharedItemEntity item = locked(id);
        if (SharedItemEntity.SET_ASIDE.equals(item.state)) return items(List.of(item)).get(0);
        if (!SharedItemEntity.READY.equals(item.state) && !SharedItemEntity.UNREAD.equals(item.state)) {
            throw new BusinessRuleException("Dit kan nu niet opzij.");
        }
        item.state = SharedItemEntity.SET_ASIDE;
        item.doneAt = Instant.now();
        item.doneBy = actor.current().username();
        item.updatedAt = item.doneAt;
        /* Nothing was moved, so nothing to take back: `archived` stays empty. */
        item.undoJson = write(new SharedDtos.Undo(null, null, List.of(), List.of(), Map.of(), List.of(), null, null, Map.of()));
        return items(List.of(item)).get(0);
    }

    @Transactional
    public SharedDtos.Item reopen(long id) {
        SharedItemEntity item = locked(id);
        if (!SharedItemEntity.SET_ASIDE.equals(item.state)) return items(List.of(item)).get(0);
        SharedDtos.Undo undo = item.undoJson == null ? null : read(item.undoJson, SharedDtos.Undo.class);
        /* Only an item set aside before 2026-12-18's third review has files in Archief: they come back. */
        if (undo != null && undo.archived() != null) for (Long assetId : undo.archived()) restore(assetId);
        reopenState(item);
        return items(List.of(item)).get(0);
    }

    /** "Apart sorteren": every file its own item, each read again. */
    @Transactional
    public SharedDtos.Split split(long id) {
        SharedItemEntity item = locked(id);
        if (SharedItemEntity.DONE.equals(item.state) && "SPLIT".equals(item.doneHow)) {
            /* A retry after a lost answer: the parts it already made. */
            return new SharedDtos.Split(items(em.createQuery("select i from SharedItemEntity i where i.splitFrom = :item order by i.id",
                    SharedItemEntity.class).setParameter("item", item.id).getResultList()));
        }
        if (!SharedItemEntity.READY.equals(item.state) && !SharedItemEntity.UNREAD.equals(item.state)) {
            throw new BusinessRuleException("Dit kan nu niet apart.");
        }
        List<SharedFileEntity> files = files(item.id);
        if (files.size() < 2) throw new BusinessRuleException("Dit is maar één bestand.");
        Instant now = Instant.now();
        String me = actor.current().username();
        item.state = SharedItemEntity.DONE;
        item.doneHow = "SPLIT";
        item.doneAt = now;
        item.doneBy = me;
        item.updatedAt = now;
        SharedDropEntity drop = em.find(SharedDropEntity.class, item.dropId, LockModeType.PESSIMISTIC_WRITE);
        List<SharedItemEntity> made = new ArrayList<>();
        for (SharedFileEntity file : files) {
            SharedItemEntity part = newItem(drop, me, now, SharedItemEntity.READING);
            part.splitFrom = item.id;
            /* Parts of a file that could not be read are made from their rows alone, never read again. */
            part.spent = item.spent;
            part.title = SharedReadingPrompt.cut(originalName(file.assetId), 120);
            em.persist(part);
            em.flush();
            file.itemId = part.id;
            made.add(part);
        }
        rearm(drop);
        return new SharedDtos.Split(items(made));
    }

    /** After the AI was off or failed: read once more, at most twice per item, within the caps. */
    @Transactional
    public SharedDtos.Item readAgain(long id) {
        SharedItemEntity item = locked(id);
        /* A retry while it is being read again: the same answer, not a second count. */
        if (SharedItemEntity.READING.equals(item.state)) return items(List.of(item)).get(0);
        if (!SharedItemEntity.READY.equals(item.state) && !SharedItemEntity.UNREAD.equals(item.state)) {
            throw new BusinessRuleException("Dit kan nu niet opnieuw gelezen worden.");
        }
        if (Boolean.TRUE.equals(item.spent)) throw refusal(409, null, SPENT);
        if (item.readAgain >= 2) throw refusal(429, null, "Twee keer opnieuw gelezen; kies zelf waar het hoort.");
        String refused = reader.refusedNow();
        if (refused != null) throw refusal(429, null, refused);
        item.readAgain++;
        item.state = SharedItemEntity.READING;
        item.updatedAt = Instant.now();
        rearm(em.find(SharedDropEntity.class, item.dropId, LockModeType.PESSIMISTIC_WRITE));
        return items(List.of(item)).get(0);
    }

    /** The photos as one A4 PDF asset, made once (Factuur boeken shows and books that file). */
    @Transactional
    public SharedDtos.PdfView pdf(long id) {
        SharedItemEntity item = locked(id);
        List<SharedFileEntity> files = files(item.id);
        if (files.isEmpty() || !files.stream().allMatch(file -> isPicture(file.assetId))) throw new BusinessRuleException("Alleen foto's worden een pdf.");
        return new SharedDtos.PdfView(pdfAsset(item, files), files.size());
    }

    /* ================================================================== the views */

    SharedDtos.Drop view(SharedDropEntity drop) {
        String me = actor.current().username();
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery(FILE_ROWS + " where f.drop_id = :drop order by f.position").setParameter("drop", drop.id).getResultList();
        List<SharedDtos.FileView> files = new ArrayList<>();
        List<SharedDtos.Already> already = new ArrayList<>();
        List<Long> holders = new ArrayList<>();
        for (Object[] row : rows) {
            SharedDtos.FileView file = fileView(row);
            files.add(file);
            if (Boolean.TRUE.equals(row[7])) {
                String place = placeOf(file.assetId(), drop.createdAt);
                if (place != null) already.add(new SharedDtos.Already(file.position(), place));
                Long holder = itemWith(file.assetId(), drop.id);
                if (holder != null && !holders.contains(holder)) holders.add(holder);
            }
        }
        List<SharedItemEntity> items = em.createQuery("select i from SharedItemEntity i where i.dropId = :drop"
                + " and coalesce(i.doneHow, '') <> 'SPLIT' order by i.id", SharedItemEntity.class).setParameter("drop", drop.id).getResultList();
        String state = drop.state;
        if (items.isEmpty() && SharedDropEntity.READ.equals(drop.state)) {
            items = load(holders);
            /* It joined a share that is still being read: READING until that one has its items. */
            if (items.isEmpty() && rows.stream().anyMatch(row -> Boolean.TRUE.equals(row[7])
                    && readingDropWith(((Number) row[3]).longValue(), drop.id) != null)) state = SharedDropEntity.READING;
        }
        return new SharedDtos.Drop(drop.requestId, state, drop.sharedAt, drop.source, names.displayNameFor(drop.createdBy),
                drop.createdBy.equals(me), files, already, items(items));
    }

    private static final String FILE_ROWS = "select f.item_id, f.drop_id, f.position, f.asset_id, v.original_filename, v.content_type,"
            + " v.size_bytes, f.reused from shared_file f join media_asset a on a.id = f.asset_id join media_version v on v.id = a.current_version_id";

    private static SharedDtos.FileView fileView(Object[] row) {
        return new SharedDtos.FileView(((Number) row[2]).intValue(), ((Number) row[3]).longValue(), (String) row[4], (String) row[5],
                ((Number) row[6]).longValue());
    }

    /** The views of these items with their files and drops in two batch queries. */
    List<SharedDtos.Item> items(List<SharedItemEntity> items) {
        if (items.isEmpty()) return List.of();
        String me = actor.current().username();
        List<Long> ids = items.stream().map(item -> item.id).toList();
        Map<Long, List<SharedDtos.FileView>> files = new HashMap<>();
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery(FILE_ROWS + " where f.item_id in (:ids) order by f.item_id, f.position").setParameter("ids", ids).getResultList();
        for (Object[] row : rows) files.computeIfAbsent(((Number) row[0]).longValue(), key -> new ArrayList<>()).add(fileView(row));
        Map<Long, SharedDropEntity> drops = new HashMap<>();
        for (SharedDropEntity drop : em.createQuery("select d from SharedDropEntity d where d.id in :ids", SharedDropEntity.class)
                .setParameter("ids", items.stream().map(item -> item.dropId).distinct().toList()).getResultList()) {
            drops.put(drop.id, drop);
        }
        List<SharedDtos.Item> views = new ArrayList<>();
        for (SharedItemEntity item : items) {
            SharedDropEntity drop = drops.get(item.dropId);
            SharedDtos.Stored stored = stored(item);
            SharedDtos.Done done = null;
            if (SharedItemEntity.DONE.equals(item.state) || SharedItemEntity.SET_ASIDE.equals(item.state)) {
                String how = SharedItemEntity.SET_ASIDE.equals(item.state) ? "ASIDE" : item.doneHow;
                Instant until = "FILED".equals(item.doneHow) && item.undoJson != null && item.doneAt != null ? item.doneAt.plus(UNDO) : null;
                done = new SharedDtos.Done(how, item.doneType, item.doneId, item.doneLabel, item.doneAt, names.displayNameFor(item.doneBy), until);
            }
            Map<String, String> facts = item.factsJson == null ? null : readFacts(item.factsJson);
            views.add(new SharedDtos.Item(item.id, drop.requestId, item.state, drop.sharedAt, names.displayNameFor(item.createdBy),
                    item.createdBy.equals(me), drop.source, files.getOrDefault(item.id, List.of()), item.pdfAssetId, item.kind,
                    item.kind == null ? null : SharedChecks.kindLabel(item.kind), item.title, facts, item.certainty,
                    stored == null ? null : stored.proposal(), stored == null || stored.alternatives() == null ? List.of() : stored.alternatives(),
                    stored == null ? null : stored.customer(), item.readingState, item.notes, stored == null ? null : stored.unread(), done, item.splitFrom));
        }
        return views;
    }

    private List<SharedDtos.Drop> readingDrops() {
        List<SharedDropEntity> drops = em.createQuery("select d from SharedDropEntity d where d.state = 'READING' order by d.createdAt desc, d.id desc",
                SharedDropEntity.class).setMaxResults(20).getResultList();
        List<SharedDtos.Drop> views = new ArrayList<>();
        for (SharedDropEntity drop : drops) {
            SharedDtos.Drop view = view(drop);
            views.add(new SharedDtos.Drop(view.requestId(), view.state(), view.sharedAt(), view.source(), view.sharedBy(), view.mine(),
                    view.files(), view.already(), view.items().stream().filter(item -> SharedItemEntity.READING.equals(item.state())).toList()));
        }
        return views;
    }

    /* ================================================================== small parts */

    private SharedItemEntity newItem(SharedDropEntity drop, String me, Instant now, String state) {
        SharedItemEntity item = new SharedItemEntity();
        item.dropId = drop.id;
        item.createdBy = drop.createdBy == null ? me : drop.createdBy;
        item.createdAt = now;
        item.updatedAt = now;
        item.state = state;
        item.readingState = "NONE";
        return item;
    }

    /**
     * Read the share's READING parts. While a reading of this share is running (a claim younger than 5 minutes) it is
     * left alone: it reads the new parts right after its own answer is kept, so a paid answer is never thrown away.
     */
    private void rearm(SharedDropEntity drop) {
        boolean running = SharedDropEntity.READING.equals(drop.state) && drop.claimedAt != null
                && drop.claimedAt.isAfter(Instant.now().minus(SharedReading.STALE));
        if (running) return;
        drop.state = SharedDropEntity.READING;
        drop.claimedAt = null;
        drop.attempts = 0;
        reading.fire(new SharedReader.Read(drop.id));
    }

    private void reopenState(SharedItemEntity item) {
        SharedDtos.Stored stored = stored(item);
        item.state = stored != null && stored.unread() != null || stored == null ? SharedItemEntity.UNREAD : SharedItemEntity.READY;
        item.doneHow = null;
        item.doneType = null;
        item.doneId = null;
        item.doneRef = null;
        item.doneLabel = null;
        item.doneAt = null;
        item.doneBy = null;
        item.undoJson = null;
        item.updatedAt = Instant.now();
    }

    /** The one asset that is filed: the photos' PDF when they are pictures (and a PDF is wanted), else the only file. */
    private long single(SharedItemEntity item, List<SharedFileEntity> files, boolean pictures, Boolean asPdf, List<Long> archived) {
        if (pictures && (asPdf == null || asPdf || files.size() > 1)) {
            long pdf = pdfAsset(item, files);
            for (SharedFileEntity file : files) archiveOwn(file, archived);
            return pdf;
        }
        if (files.size() != 1) throw new BusinessRuleException("Kies één bestand.");
        return files.get(0).assetId;
    }

    private long pdfAsset(SharedItemEntity item, List<SharedFileEntity> files) {
        if (item.pdfAssetId != null && exists(item.pdfAssetId)) return item.pdfAssetId;
        List<byte[]> pictures = new ArrayList<>();
        for (SharedFileEntity file : files) pictures.add(bytes(media.file(file.assetId)));
        byte[] pdf = SharedPdf.photos(pictures);
        MediaDtos.UploadResult stored = media.upload(pdfName(item), new MediaUploadPolicy.ValidatedFile(pdfName(item), "application/pdf",
                MediaKind.DOCUMENT, pdf), null);
        if (stored.reused()) restoreSetAside(stored.asset().id());
        item.pdfAssetId = stored.asset().id();
        item.updatedAt = Instant.now();
        return item.pdfAssetId;
    }

    private static String pdfName(SharedItemEntity item) {
        String base = item.title == null || item.title.isBlank() ? "Gedeeld " + item.id : item.title.replaceAll("[\\\\/:*?\"<>|]", " ").strip();
        base = base.replaceAll("(?i)\\.(jpe?g|png|gif|webp)$", "");
        return SharedReadingPrompt.cut(base, 100) + ".pdf";
    }

    /** A link made here, or null when that exact link was already there (then undo leaves it). */
    private Long linkNew(long assetId, MediaTargetType type, long targetId) {
        Long before = linkId(assetId, type, targetId);
        if (before != null) return null;
        Object primary = em.createNativeQuery("select id from media_link where target_type = :type and target_id = :target and role = 'INTERNAL'"
                        + " and primary_slot = 1").setParameter("type", type.name()).setParameter("target", targetId)
                .getResultStream().findFirst().orElse(null);
        media.link(assetId, new MediaDtos.LinkRequest(type, targetId, MediaRole.INTERNAL));
        Long made = linkId(assetId, type, targetId);
        /* A shared file is added beside what the product or cost already had: its first file stays the first. */
        if (primary != null && made != null) {
            em.flush();
            em.createNativeQuery("update media_link set primary_slot = null where id = :made").setParameter("made", made).executeUpdate();
            em.createNativeQuery("update media_link set primary_slot = 1 where id = :primary").setParameter("primary", ((Number) primary).longValue()).executeUpdate();
        }
        return made;
    }

    private Long linkId(long assetId, MediaTargetType type, long targetId) {
        return em.createQuery("select l.id from MediaLinkEntity l where l.assetId = :asset and l.targetType = :type and l.targetId = :target"
                        + " and l.role = :role", Long.class)
                .setParameter("asset", assetId).setParameter("type", type).setParameter("target", targetId).setParameter("role", MediaRole.INTERNAL)
                .getResultStream().findFirst().orElse(null);
    }

    private Object[] linkRow(long linkId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("select asset_id, legacy_only from media_link where id = :id").setParameter("id", linkId).getResultList();
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Only a picture this share brought in and that hangs nowhere goes to Archief; a library file he already had stays. */
    private void archiveOwn(SharedFileEntity file, List<Long> archived) {
        if (!file.reused && hangsAt(file.assetId, null) == null) archiveIfNew(file.assetId, archived);
    }

    private void archiveIfNew(long assetId, List<Long> archived) {
        Object state = em.createNativeQuery("select archived from media_asset where id = :id").setParameter("id", assetId).getResultStream().findFirst().orElse(null);
        if (Boolean.FALSE.equals(state)) {
            media.archive(assetId);
            archived.add(assetId);
        }
    }

    private void restoreIfArchived(long assetId, List<Long> restored) {
        Object state = em.createNativeQuery("select archived from media_asset where id = :id").setParameter("id", assetId).getResultStream().findFirst().orElse(null);
        if (Boolean.TRUE.equals(state)) {
            media.restore(assetId);
            restored.add(assetId);
        }
    }

    private void restore(long assetId) {
        if (exists(assetId)) media.restore(assetId);
    }

    private void archive(long assetId) {
        if (exists(assetId)) media.archive(assetId);
    }

    private boolean exists(long assetId) {
        return ((Number) em.createNativeQuery("select count(*) from media_asset where id = :id").setParameter("id", assetId).getSingleResult()).longValue() > 0;
    }

    private Long folderOf(long assetId) {
        Object folder = em.createNativeQuery("select folder_id from media_asset where id = :id").setParameter("id", assetId).getSingleResult();
        return folder == null ? null : ((Number) folder).longValue();
    }

    private boolean isPicture(long assetId) {
        Object kind = em.createNativeQuery("select kind from media_asset where id = :id").setParameter("id", assetId).getSingleResult();
        return "IMAGE".equals(kind);
    }

    private String originalName(long assetId) {
        Object name = em.createNativeQuery("select v.original_filename from media_asset a join media_version v on v.id = a.current_version_id"
                + " where a.id = :id").setParameter("id", assetId).getResultStream().findFirst().orElse(null);
        return name == null ? "Bestand" : name.toString();
    }

    /**
     * Where a known file already hangs (a link or a dossier copy), as one line: "Staat al bij PO-2026-014 · Packing list";
     * null when it hangs nowhere. With `before`, only what was there before that moment.
     */
    @SuppressWarnings("unchecked")
    String hangsAt(long assetId, Instant before) {
        var legacyQuery = em.createNativeQuery("select s.target_type, s.target_id, d.kind, d.label from media_legacy_source s"
                        + " left join purchase_document d on s.source_type = 'PURCHASE_DOCUMENT' and d.id = s.source_id"
                        + " where s.asset_id = :asset" + (before == null ? "" : " and s.indexed_at < :before") + " order by s.id")
                .setParameter("asset", assetId);
        if (before != null) legacyQuery.setParameter("before", before);
        List<Object[]> legacy = legacyQuery.setMaxResults(1).getResultList();
        if (!legacy.isEmpty()) {
            Object[] row = legacy.get(0);
            String what = row[3] != null ? row[3].toString() : row[2] != null ? PurchaseDocument.Kind.valueOf(row[2].toString()).dutchLabel() : null;
            String target = recordLabel((String) row[0], ((Number) row[1]).longValue());
            return SharedReadingPrompt.cut("Staat al bij " + target + (what == null ? "" : " · " + what), SharedPlaces.MAX_LINE);
        }
        var linkQuery = em.createNativeQuery("select target_type, target_id from media_link where asset_id = :asset"
                        + (before == null ? "" : " and created_at < :before") + " order by legacy_only, id")
                .setParameter("asset", assetId);
        if (before != null) linkQuery.setParameter("before", before);
        List<Object[]> links = linkQuery.setMaxResults(1).getResultList();
        if (links.isEmpty()) return null;
        return SharedReadingPrompt.cut("Staat al bij " + recordLabel((String) links.get(0)[0], ((Number) links.get(0)[1]).longValue()), SharedPlaces.MAX_LINE);
    }

    /**
     * Where a known file already is: a link or a dossier copy, else an earlier share that filed, booked or quoted it
     * (a dossier copy reaches the library only when the indexer runs, within the minute).
     */
    private String placeOf(long assetId, Instant before) {
        String place = hangsAt(assetId, before);
        if (place != null) return place;
        Object label = em.createNativeQuery("select i.done_label from shared_file f join shared_item i on i.id = f.item_id where f.asset_id = :asset"
                        + " and i.state = 'DONE' and i.done_how in ('FILED', 'BOOKED', 'QUOTED') and i.done_label is not null and i.done_at < :before"
                        + " order by i.done_at desc")
                .setParameter("asset", assetId).setParameter("before", before).setMaxResults(1).getResultStream().findFirst().orElse(null);
        return label == null ? null : SharedReadingPrompt.cut("Staat al bij " + label, SharedPlaces.MAX_LINE);
    }

    /** An open item (or one being read) of another share that holds this asset. */
    private Long openItemWith(long assetId, long dropId) {
        Object id = em.createNativeQuery("select i.id from shared_file f join shared_item i on i.id = f.item_id where f.asset_id = :asset"
                        + " and f.drop_id <> :drop and i.state in ('READY', 'UNREAD', 'READING') order by i.id desc")
                .setParameter("asset", assetId).setParameter("drop", dropId).setMaxResults(1).getResultStream().findFirst().orElse(null);
        if (id != null) return ((Number) id).longValue();
        return null;
    }

    /** Another share, still being read, that holds this asset in its files not yet sorted. */
    private Long readingDropWith(long assetId, long dropId) {
        Object id = em.createNativeQuery("select d.id from shared_file f join shared_drop d on d.id = f.drop_id where f.asset_id = :asset"
                        + " and f.drop_id <> :drop and f.item_id is null and d.state = 'READING' order by d.id")
                .setParameter("asset", assetId).setParameter("drop", dropId).setMaxResults(1).getResultStream().findFirst().orElse(null);
        return id == null ? null : ((Number) id).longValue();
    }

    /**
     * An archived asset that only "Niet nodig" put there (before 2026-12-18's third review; set-aside no longer archives):
     * it hangs nowhere and no filed, booked or quoted item holds it. A picture that filing turned into a PDF stays in Archief.
     */
    private void restoreSetAside(long assetId) {
        Object archived = em.createNativeQuery("select archived from media_asset where id = :id").setParameter("id", assetId)
                .getResultStream().findFirst().orElse(null);
        if (!Boolean.TRUE.equals(archived) || hangsAt(assetId, null) != null) return;
        long held = ((Number) em.createNativeQuery("select count(*) from shared_file f join shared_item i on i.id = f.item_id"
                + " where f.asset_id = :asset and i.state = 'DONE' and coalesce(i.done_how, '') <> 'SPLIT'").setParameter("asset", assetId)
                .getSingleResult()).longValue();
        if (held == 0) media.restore(assetId);
    }

    /** The label of another item that filed one of these files on this PO already, else null. */
    private String filedOnOrder(long itemId, long orderId, List<SharedFileEntity> files) {
        Object label = em.createNativeQuery("select i.done_label from shared_item i join shared_file f on f.item_id = i.id where i.id <> :item"
                        + " and i.state = 'DONE' and i.done_how = 'FILED' and i.done_type = 'PURCHASE_ORDER' and i.done_id = :order"
                        + " and f.asset_id in (:assets) order by i.done_at desc")
                .setParameter("item", itemId).setParameter("order", orderId)
                .setParameter("assets", files.stream().map(file -> file.assetId).toList())
                .setMaxResults(1).getResultStream().findFirst().orElse(null);
        return label == null ? null : label.toString();
    }

    /**
     * For the view of a share that gave back the item of an earlier share: that item, also once it is filed, so the
     * phone that polls this requestId sees where it went.
     */
    private Long itemWith(long assetId, long dropId) {
        Object id = em.createNativeQuery("select i.id from shared_file f join shared_item i on i.id = f.item_id where f.asset_id = :asset"
                        + " and f.drop_id <> :drop and coalesce(i.done_how, '') <> 'SPLIT' order by (i.state in ('READY', 'UNREAD', 'READING')) desc, i.id desc")
                .setParameter("asset", assetId).setParameter("drop", dropId).setMaxResults(1).getResultStream().findFirst().orElse(null);
        return id == null ? null : ((Number) id).longValue();
    }

    private String recordLabel(String type, long id) {
        String query = switch (type == null ? "" : type) {
            case "PURCHASE_ORDER" -> "select number from purchase_order where id = :id";
            case "COMPANY_COST" -> "select 'kost ' || coalesce(nullif(party, ''), description) from company_cost where id = :id";
            case "PRODUCT" -> "select name || coalesce(' ' || lower(colour), '') from product where id = :id";
            case "PRODUCT_FAMILY" -> "select name from product_family where id = :id";
            case "PLANNER_ITEM" -> "select 'agenda · ' || title from planner_item where id = :id";
            case "SALES_ORDER" -> "select number from sales_order where id = :id";
            default -> null;
        };
        if (query == null) return "een andere plaats";
        Object label = em.createNativeQuery(query).setParameter("id", id).getResultStream().findFirst().orElse(null);
        return label == null ? "een andere plaats" : SharedReadingPrompt.cut(label.toString(), 60);
    }

    private String poNumber(long id) {
        return recordLabel("PURCHASE_ORDER", id);
    }

    private String productName(long id) {
        return recordLabel("PRODUCT", id);
    }

    private String folderName(long id) {
        Object name = em.createNativeQuery("select name from media_folder where id = :id").setParameter("id", id).getResultStream().findFirst().orElse(null);
        return name == null ? "map" : SharedReadingPrompt.cut(name.toString(), 60);
    }

    private static PurchaseDocument.Kind documentKind(String value) {
        if (value == null || value.isBlank()) return PurchaseDocument.Kind.OTHER;
        try {
            return PurchaseDocument.Kind.valueOf(value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            throw new BusinessRuleException("Kies een soort document van de container.");
        }
    }

    private SharedDropEntity drop(String requestId, boolean lock) {
        SharedDropEntity drop = em.createQuery("select d from SharedDropEntity d where d.requestId = :request", SharedDropEntity.class)
                .setParameter("request", requestId).getResultStream().findFirst().orElse(null);
        if (drop != null && lock) em.lock(drop, LockModeType.PESSIMISTIC_WRITE);
        return drop;
    }

    private SharedItemEntity required(long id) {
        SharedItemEntity item = em.find(SharedItemEntity.class, id);
        if (item == null) throw new NotFoundException("Gedeeld bestand", id);
        return item;
    }

    private SharedItemEntity locked(long id) {
        SharedItemEntity item = em.find(SharedItemEntity.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (item == null) throw new NotFoundException("Gedeeld bestand", id);
        return item;
    }

    private List<SharedFileEntity> files(long itemId) {
        return em.createQuery("select f from SharedFileEntity f where f.itemId = :item order by f.position", SharedFileEntity.class)
                .setParameter("item", itemId).getResultList();
    }

    private List<SharedItemEntity> load(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        Map<Long, SharedItemEntity> found = new HashMap<>();
        for (SharedItemEntity item : em.createQuery("select i from SharedItemEntity i where i.id in :ids", SharedItemEntity.class)
                .setParameter("ids", ids).getResultList()) {
            found.put(item.id, item);
        }
        return ids.stream().map(found::get).filter(java.util.Objects::nonNull).toList();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static List<Long> longs(List<?> values) {
        return values.stream().map(value -> ((Number) value).longValue()).toList();
    }

    SharedDtos.Stored stored(SharedItemEntity item) {
        return item.proposalJson == null ? null : read(item.proposalJson, SharedDtos.Stored.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> readFacts(String text) {
        return read(text, Map.class);
    }

    private <T> T read(String text, Class<T> type) {
        try {
            return json.readValue(text, type);
        } catch (JsonProcessingException broken) {
            throw new IllegalStateException("Gedeeld: stored JSON is unreadable", broken);
        }
    }

    String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static byte[] bytes(MediaService.FileRef ref) {
        try (InputStream data = ref.data()) {
            return data.readAllBytes();
        } catch (IOException unreadable) {
            throw new BusinessRuleException("Het bestand kon niet gelezen worden.");
        }
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** The usual JSON body of a refusal, with a status of its own and, when there is one, a code. */
    static WebApplicationException refusal(int status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status);
        if (code != null) body.put("code", code);
        body.put("message", message);
        body.put("timestamp", Instant.now().toString());
        return new WebApplicationException(message, Response.status(status).type(MediaType.APPLICATION_JSON_TYPE)
                .header("Cache-Control", "no-store").entity(body).build());
    }
}
