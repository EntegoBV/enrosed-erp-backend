package be.enrosed.media.share;

import be.enrosed.assistant.ErpAiClient;
import be.enrosed.finance.reading.InvoiceReadingResource;
import be.enrosed.finance.reading.InvoiceReadingService;
import be.enrosed.media.MediaService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.control.ActivateRequestContext;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The reading of one share (Gedeeld, 2026-12-18), in the shape of InboxAnalysis: claim the share in one transaction,
 * read the files in a second, ask Claude outside any transaction, keep the answer in a third. It writes only shared_*
 * rows. A unit is what one Claude call reads: the new files of a share, or one item that is split or read again.
 * Without AI (switched off, used up today, not wanted, failed) the server's own reading still proposes what it can,
 * and the item is UNREAD with one sentence. Then, for invoices, the existing Factuur lezen on its own thread.
 *
 * The log names the share, the number of documents, their kinds and certainty; never a title, a number or a file name.
 */
@ApplicationScoped
public class SharedReading {
    private static final Logger LOG = Logger.getLogger(SharedReading.class);
    static final Duration STALE = Duration.ofMinutes(5);
    private static final int MAX_PDF_PAGES = 5;
    static final String NOT_READ = "Dit kon niet gelezen worden.";
    static final String AI_OFF = "De AI staat uit.";
    static final String NOT_WANTED = "Zonder AI gedeeld.";
    static final String NOT_READABLE = "Dit soort bestand wordt niet gelezen.";

    @Inject EntityManager em;
    @Inject ErpAiClient ai;
    @Inject MediaService media;
    @Inject SharedWorlds worlds;
    @Inject SharedReader reader;
    @Inject SharedFileService service;
    @Inject InvoiceReadingService invoices;
    @Inject ObjectMapper json;

    /**
     * `spent`: the share was claimed twice before (a reading that failed, or a process that went down while reading):
     * its bytes are never read again, the items are made from the rows alone.
     */
    private record Claim(long dropId, Instant at, boolean useAi, String why, String note, boolean spent, int attempt) {}

    /** What keep() wrote: the items whose invoice is read next, and whether parts made meanwhile still wait. */
    private record Kept(List<Long> eager, boolean again) {}

    /**
     * One file as read in the second transaction: the original and, for a picture, the redrawn copy for Claude (null
     * when it cannot be drawn: then no picture of that unit leaves). `bytes` is null when the share is spent.
     */
    private record Loaded(long fileId, int position, long assetId, String name, String contentType, long size, byte[] bytes,
                          byte[] forClaude, String claudeType) {}

    /** `spent`: an item whose bytes are never read again (its files come as rows only). */
    private record Unit(Long itemId, List<Loaded> files, boolean spent) {}

    /** `spent`: made by the spent rule, from the rows alone; the item keeps that mark. */
    private record Outcome(Unit unit, List<SharedChecks.Found> found, List<SharedPlaces.Decision> decisions, String why,
                           ErpAiClient.Reply<SharedReadingPrompt.SharedSorting> reply, boolean spent) {}

    /* ================================================================== the sort */

    /**
     * Claim, read, keep. A failure on the first attempt leaves the claim for the sweep (5 minutes); on the second the
     * share ends READ with UNREAD items made from its rows; a third claim (the process went down twice while reading)
     * reads no bytes at all. Parts that a split or read-again made while this reading ran are read right after it.
     */
    @ActivateRequestContext
    public void read(long dropId) {
        for (int round = 0; round < 3; round++) {
            boolean aiOn = ai.available();
            Claim claim = QuarkusTransaction.requiringNew().call(() -> claim(dropId, aiOn));
            if (claim == null) return;
            List<Outcome> outcomes;
            try {
                outcomes = claim.spent() ? unreadOnly(claim) : sorted(claim);
            } catch (RuntimeException failed) {
                if (claim.attempt() < 2) throw failed;
                LOG.infof("Gedeeld: share %d not readable (%s), kept as not read", dropId, failed.getClass().getSimpleName());
                outcomes = unreadOnly(claim);
            }
            List<Outcome> done = outcomes;
            Kept kept = QuarkusTransaction.requiringNew().call(() -> keep(claim, done));
            for (Long itemId : kept.eager()) reader.eager(itemId);
            if (!kept.again()) return;
        }
    }

    private List<Outcome> sorted(Claim claim) {
        List<Unit> units = QuarkusTransaction.requiringNew().call(() -> load(claim.dropId(), true));
        SharedPlaces.World world = worlds.load();
        List<Outcome> outcomes = new ArrayList<>();
        for (Unit unit : units) outcomes.add(unit.spent() ? unread(unit, world) : sort(claim, unit, world));
        return outcomes;
    }

    /** UNREAD "Dit kon niet gelezen worden." for every unit, from the shared_file and media_version rows only. */
    private List<Outcome> unreadOnly(Claim claim) {
        List<Unit> units = QuarkusTransaction.requiringNew().call(() -> load(claim.dropId(), false));
        SharedPlaces.World world = worlds.load();
        List<Outcome> outcomes = new ArrayList<>();
        for (Unit unit : units) outcomes.add(unread(unit, world));
        return outcomes;
    }

    /** One unit by the spent rule: UNREAD from its rows, marked spent. */
    private static Outcome unread(Unit unit, SharedPlaces.World world) {
        List<SharedChecks.UnitFile> files = new ArrayList<>();
        int number = 1;
        for (Loaded file : unit.files()) {
            files.add(new SharedChecks.UnitFile(number++, file.assetId(), file.name(), file.contentType(), file.size(), SharedText.PreRead.NONE));
        }
        Outcome made = outcome(unit, List.of(SharedChecks.unread(files, world, false)), world, NOT_READ, null);
        return new Outcome(made.unit(), made.found(), made.decisions(), made.why(), null, true);
    }

    private Claim claim(long dropId, boolean aiOn) {
        SharedDropEntity drop = em.find(SharedDropEntity.class, dropId, LockModeType.PESSIMISTIC_WRITE);
        if (drop == null || !SharedDropEntity.READING.equals(drop.state)) return null;
        /* Microseconds, as the database keeps them: keep() finds its own claim by this value (Linux clocks give nanoseconds). */
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        if (drop.claimedAt != null && drop.claimedAt.isAfter(now.minus(STALE))) return null;
        String why = null;
        boolean spent = drop.attempts >= 2;
        if (spent) why = NOT_READ;
        else if (!drop.readWanted) why = NOT_WANTED;
        else if (!aiOn) why = AI_OFF;
        else if (reader.dayReached()) why = reader.dayFull();
        else if (reader.hourFull()) return null; /* waits for the sweep */
        drop.claimedAt = now;
        drop.attempts++;
        return new Claim(dropId, now, why == null, why, drop.note, spent, drop.attempts);
    }

    private List<Unit> load(long dropId, boolean withBytes) {
        List<SharedFileEntity> files = em.createQuery("select f from SharedFileEntity f where f.dropId = :drop order by f.position",
                SharedFileEntity.class).setParameter("drop", dropId).getResultList();
        List<SharedItemEntity> reading = em.createQuery("select i from SharedItemEntity i where i.dropId = :drop and i.state = 'READING'"
                + " order by i.id", SharedItemEntity.class).setParameter("drop", dropId).getResultList();
        List<Unit> units = new ArrayList<>();
        List<Loaded> fresh = new ArrayList<>();
        Map<Long, List<Loaded>> byItem = new LinkedHashMap<>();
        Set<Long> spent = new HashSet<>();
        for (SharedItemEntity item : reading) {
            byItem.put(item.id, new ArrayList<>());
            if (Boolean.TRUE.equals(item.spent)) spent.add(item.id);
        }
        for (SharedFileEntity file : files) {
            if (file.itemId == null) fresh.add(withBytes ? loaded(file) : row(file));
            else if (byItem.containsKey(file.itemId)) byItem.get(file.itemId).add(withBytes && !spent.contains(file.itemId) ? loaded(file) : row(file));
        }
        if (!fresh.isEmpty()) units.add(new Unit(null, fresh, false));
        for (Map.Entry<Long, List<Loaded>> entry : byItem.entrySet()) {
            if (!entry.getValue().isEmpty()) units.add(new Unit(entry.getKey(), entry.getValue(), spent.contains(entry.getKey())));
        }
        return units;
    }

    private Loaded loaded(SharedFileEntity file) {
        MediaService.FileRef original = media.file(file.assetId);
        byte[] bytes = bytes(original);
        boolean picture = original.contentType() != null && original.contentType().startsWith("image/");
        byte[] forClaude = null;
        String claudeType = null;
        if (picture) {
            try {
                forClaude = SharedPdf.forClaude(bytes);
                claudeType = "image/jpeg";
            } catch (RuntimeException undecodable) {
                /* A picture Java cannot draw (a WebP): the library's own web copy when it made one, never the original. */
                if (webCopy(file.assetId)) {
                    MediaService.FileRef web = media.webFile(file.assetId);
                    forClaude = bytes(web);
                    claudeType = web.contentType();
                }
            }
        }
        return new Loaded(file.id, file.position, file.assetId, original.originalFilename(), original.contentType(), bytes.length, bytes,
                forClaude, claudeType);
    }

    /** A file as its rows know it, without its bytes. */
    private Loaded row(SharedFileEntity file) {
        Object[] version = (Object[]) em.createNativeQuery("select v.original_filename, v.content_type, v.size_bytes from media_asset a"
                + " join media_version v on v.id = a.current_version_id where a.id = :asset").setParameter("asset", file.assetId)
                .getResultStream().findFirst().orElse(new Object[] {"Bestand", null, 0L});
        return new Loaded(file.id, file.position, file.assetId, version[0] == null ? "Bestand" : version[0].toString(), (String) version[1],
                version[2] == null ? 0L : ((Number) version[2]).longValue(), null, null, null);
    }

    /**
     * Whether the library made a web copy of its own (re-encoded). Without one, or when its web copy is the original
     * itself (a picture already small, turned by EXIF, animated: MediaService.applyWeb keeps the original's key), its
     * web file is the original, with its EXIF and GPS, and it never leaves.
     */
    private boolean webCopy(long assetId) {
        Object made = em.createNativeQuery("select v.web_storage_key is not null and v.web_storage_key <> v.storage_key"
                + " from media_asset a join media_version v"
                + " on v.id = a.current_version_id where a.id = :asset").setParameter("asset", assetId).getResultStream().findFirst().orElse(null);
        return Boolean.TRUE.equals(made);
    }

    /** One Claude call for one unit, or the server's own reading only. Never inside a transaction. */
    private Outcome sort(Claim claim, Unit unit, SharedPlaces.World world) {
        List<SharedChecks.UnitFile> files = new ArrayList<>();
        int number = 1;
        for (Loaded file : unit.files()) {
            boolean picture = file.contentType() != null && file.contentType().startsWith("image/");
            files.add(new SharedChecks.UnitFile(number++, file.assetId(), file.name(), file.contentType(), file.size(),
                    picture ? SharedText.PreRead.NONE : SharedText.read(file.bytes(), file.contentType())));
        }
        boolean pictures = files.stream().allMatch(SharedChecks.UnitFile::picture);
        String why = claim.why();
        List<ErpAiClient.Part> parts = new ArrayList<>();
        String tag = SharedReadingPrompt.tag();
        if (why == null) {
            if (pictures) {
                /* Only redrawn pixels leave: a picture that could not be drawn keeps the whole unit with the server. */
                if (unit.files().stream().anyMatch(file -> file.forClaude() == null)) why = NOT_READABLE;
                else for (Loaded file : unit.files()) parts.add(ErpAiClient.Part.file(file.forClaude(), file.claudeType()));
            } else {
                SharedChecks.UnitFile only = files.get(0);
                Loaded loaded = unit.files().get(0);
                if (files.size() == 1 && only.preRead().textLayer()) {
                    parts.add(ErpAiClient.Part.text(SharedReadingPrompt.document(only.preRead().text(), tag)));
                } else if (files.size() == 1 && SharedText.PDF.equals(only.contentType())) {
                    parts.add(ErpAiClient.Part.file(SharedPdf.firstPages(loaded.bytes(), MAX_PDF_PAGES), SharedText.PDF));
                } else {
                    why = NOT_READABLE;
                }
            }
        }
        if (why == null) {
            parts.add(ErpAiClient.Part.text(SharedReadingPrompt.context(world, files, claim.note(), pictures, tag)));
            /* Every call counts for the caps, also one that fails or is answered without use. */
            QuarkusTransaction.requiringNew().run(() -> em.createNativeQuery("insert into shared_ai_call (drop_id, called_at) values (:drop, :at)")
                    .setParameter("drop", claim.dropId()).setParameter("at", Instant.now()).executeUpdate());
            try {
                ErpAiClient.Reply<SharedReadingPrompt.SharedSorting> reply = ai.read("share-sort", SharedReadingPrompt.SYSTEM,
                        SharedReadingPrompt.SharedSorting.class, parts, files.size() > 4 ? 8_000L : 4_000L);
                List<SharedChecks.Found> found = SharedChecks.documents(reply.answer(), files, world);
                if (!found.isEmpty()) return outcome(unit, found, world, null, reply);
                why = NOT_READ;
            } catch (ErpAiClient.AiFailed failed) {
                why = NOT_READ;
            }
        }
        return outcome(unit, List.of(SharedChecks.unread(files, world, true)), world, why, null);
    }

    private static Outcome outcome(Unit unit, List<SharedChecks.Found> found, SharedPlaces.World world, String why,
                                   ErpAiClient.Reply<SharedReadingPrompt.SharedSorting> reply) {
        List<SharedPlaces.Decision> decisions = new ArrayList<>();
        for (SharedChecks.Found document : found) decisions.add(SharedPlaces.decide(world, document.doc()));
        return new Outcome(unit, found, decisions, why, reply, false);
    }

    /** Writes the items; only while the claim is still ours. Returns the items whose invoice is read next. */
    private Kept keep(Claim claim, List<Outcome> outcomes) {
        SharedDropEntity drop = em.find(SharedDropEntity.class, claim.dropId(), LockModeType.PESSIMISTIC_WRITE);
        if (drop == null || !SharedDropEntity.READING.equals(drop.state) || drop.claimedAt == null || !drop.claimedAt.equals(claim.at())) {
            return new Kept(List.of(), false);
        }
        Instant now = Instant.now();
        List<Long> eager = new ArrayList<>();
        long inTokens = 0;
        long outTokens = 0;
        String model = null;
        String error = null;
        List<String> logged = new ArrayList<>();
        boolean eagerOn = invoices.status().available();
        for (Outcome outcome : outcomes) {
            if (outcome.reply() != null) {
                model = outcome.reply().model();
                inTokens += outcome.reply().inputTokens();
                outTokens += outcome.reply().outputTokens();
            }
            if (outcome.why() != null) error = outcome.why();
            for (int index = 0; index < outcome.found().size(); index++) {
                SharedChecks.Found found = outcome.found().get(index);
                SharedPlaces.Decision decision = outcome.decisions().get(index);
                SharedItemEntity item;
                if (outcome.unit().itemId() != null && index == 0) {
                    item = em.find(SharedItemEntity.class, outcome.unit().itemId(), LockModeType.PESSIMISTIC_WRITE);
                    if (item == null || !SharedItemEntity.READING.equals(item.state)) continue;
                    /* Read again: its files may now be grouped otherwise, so what was made of the old ones goes. */
                    item.pdfAssetId = null;
                    item.readingState = "NONE";
                    item.readingJson = null;
                } else {
                    item = new SharedItemEntity();
                    item.dropId = drop.id;
                    item.createdBy = drop.createdBy;
                    item.createdAt = now;
                    item.readingState = "NONE";
                    item.splitFrom = outcome.unit().itemId();
                }
                item.state = outcome.why() == null ? SharedItemEntity.READY : SharedItemEntity.UNREAD;
                if (outcome.spent()) item.spent = Boolean.TRUE;
                item.kind = decision.kind();
                item.title = SharedReadingPrompt.cut(found.title(), 120);
                item.certainty = decision.certainty();
                item.notes = found.notes() == null ? null : SharedReadingPrompt.cut(found.notes(), 200);
                item.proposalJson = service.write(new SharedDtos.Stored(decision.proposal(), decision.alternatives(), decision.customer(), outcome.why()));
                item.factsJson = service.write(found.facts());
                item.updatedAt = now;
                if (item.id == null) em.persist(item);
                em.flush();
                for (Integer filePosition : found.numbers()) {
                    Loaded file = outcome.unit().files().get(filePosition - 1);
                    SharedFileEntity row = em.find(SharedFileEntity.class, file.fileId());
                    if (row != null) row.itemId = item.id;
                }
                logged.add(decision.kind() + "/" + decision.certainty());
                boolean invoice = SharedFileService.INVOICE_KINDS.contains(decision.kind()) && found.doc().aiRead()
                        && !"LOW".equals(found.doc().kindConfidence()) && !"ASIDE".equals(decision.proposal().action());
                if (invoice && eagerOn && reader.eagerAllowed()) {
                    item.readingState = "BUSY";
                    em.flush();
                    eager.add(item.id);
                }
            }
        }
        em.flush();
        long waiting = ((Number) em.createNativeQuery("select count(*) from shared_item i where i.drop_id = :drop and i.state = 'READING'"
                        + " and exists (select 1 from shared_file f where f.item_id = i.id)")
                .setParameter("drop", drop.id).getSingleResult()).longValue();
        /* A split or read-again during this reading made new parts: they are read next, by this same thread. */
        drop.state = waiting > 0 ? SharedDropEntity.READING : SharedDropEntity.READ;
        if (waiting > 0) {
            drop.claimedAt = null;
            drop.attempts = 0;
        }
        if (model != null) {
            drop.readAt = now;
            drop.model = SharedReadingPrompt.cut(model, 60);
            drop.inputTokens = (int) Math.min(Integer.MAX_VALUE, inTokens);
            drop.outputTokens = (int) Math.min(Integer.MAX_VALUE, outTokens);
        }
        drop.error = error == null ? null : SharedReadingPrompt.cut(error, 200);
        LOG.infof("Gedeeld: share %d read, %d documents %s%s", drop.id, logged.size(), logged, error == null ? "" : ", not read by AI");
        return new Kept(eager, waiting > 0);
    }

    /* ================================================================== the invoice reading of G2 */

    /**
     * The existing Factuur lezen on the shared file (the photos as their A4 PDF), unchanged: its own caps count it. The
     * temp file is removed whatever happens; a refusal leaves `reading` NONE and Factuur boeken reads when opened.
     */
    @ActivateRequestContext
    public void eager(long itemId) {
        record Source(String name, String type, byte[] bytes) {}
        Source source = QuarkusTransaction.requiringNew().call(() -> {
            SharedItemEntity item = em.find(SharedItemEntity.class, itemId);
            if (item == null || !"BUSY".equals(item.readingState)) return null;
            List<SharedFileEntity> files = em.createQuery("select f from SharedFileEntity f where f.itemId = :item order by f.position",
                    SharedFileEntity.class).setParameter("item", itemId).getResultList();
            if (files.isEmpty()) return null;
            List<byte[]> pictures = new ArrayList<>();
            for (SharedFileEntity file : files) {
                MediaService.FileRef ref = media.file(file.assetId);
                if (ref.contentType() == null || !ref.contentType().startsWith("image/")) {
                    return files.size() == 1 ? new Source(ref.originalFilename(), ref.contentType(), bytes(ref)) : null;
                }
                pictures.add(bytes(ref));
            }
            String base = item.title == null || item.title.isBlank() ? "gedeeld" : item.title.replaceAll("[^\\p{L}\\p{N} ._-]", " ").strip();
            /* Pictures always as their A4 PDF, also one: only redrawn pixels leave (no EXIF), and it is the file /pdf makes for Boeken. */
            return new Source(base + ".pdf", SharedText.PDF, SharedPdf.photos(pictures));
        });
        if (source == null) {
            eagerNone(itemId);
            return;
        }
        Path temp = null;
        try {
            temp = Files.createTempFile("gedeeld-", ".bin");
            Files.write(temp, source.bytes());
            InvoiceReadingResource.Result result = invoices.read(temp, source.name(), source.type());
            String text = json.writeValueAsString(result);
            QuarkusTransaction.requiringNew().run(() -> {
                SharedItemEntity item = em.find(SharedItemEntity.class, itemId, LockModeType.PESSIMISTIC_WRITE);
                if (item == null) return;
                item.readingJson = text;
                item.readingState = "READY";
                item.updatedAt = Instant.now();
            });
            LOG.infof("Gedeeld: item %d invoice read when shared", itemId);
        } catch (Exception failed) {
            LOG.infof("Gedeeld: item %d invoice not read when shared (%s)", itemId, failed.getClass().getSimpleName());
            eagerNone(itemId);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    /* the temp folder is cleaned by the system */
                }
            }
        }
    }

    @ActivateRequestContext
    public void eagerNone(long itemId) {
        QuarkusTransaction.requiringNew().run(() -> {
            SharedItemEntity item = em.find(SharedItemEntity.class, itemId, LockModeType.PESSIMISTIC_WRITE);
            if (item != null && "BUSY".equals(item.readingState)) {
                item.readingState = "NONE";
                item.updatedAt = Instant.now();
            }
        });
    }

    /* ================================================================== the sweep */

    /**
     * Shares to read (never started after a minute, or a claim older than 5 minutes); items done by a link elsewhere;
     * readings stuck after a restart; retention: reading_json cleared 30 days after done, done rows after 90 days.
     */
    @ActivateRequestContext
    @SuppressWarnings("unchecked")
    public List<Long> sweep() {
        return QuarkusTransaction.requiringNew().call(() -> {
            Instant now = Instant.now();
            List<Long> due = ((List<Object>) em.createNativeQuery("select id from shared_drop where state = 'READING' and"
                            + " ((claimed_at is null and created_at < :minute) or claimed_at < :stale) order by id")
                    .setParameter("minute", now.minusSeconds(60)).setParameter("stale", now.minus(STALE)).setMaxResults(50).getResultList())
                    .stream().map(id -> ((Number) id).longValue()).toList();
            for (Object id : em.createNativeQuery("select i.id from shared_item i where i.state in ('READY', 'UNREAD') and "
                            + SharedFileService.LINKED_SQL)
                    .setMaxResults(200).getResultList()) {
                linked(((Number) id).longValue(), now);
            }
            em.createNativeQuery("update shared_item set reading_state = 'NONE' where reading_state = 'BUSY' and updated_at < :stuck")
                    .setParameter("stuck", now.minus(Duration.ofMinutes(15))).executeUpdate();
            em.createNativeQuery("update shared_item set reading_json = null where reading_json is not null and done_at < :month")
                    .setParameter("month", now.minus(Duration.ofDays(30))).executeUpdate();
            em.createNativeQuery("delete from shared_item where state = 'DONE' and done_at < :old")
                    .setParameter("old", now.minus(Duration.ofDays(90))).executeUpdate();
            em.createNativeQuery("delete from shared_ai_call where called_at < :days").setParameter("days", now.minus(Duration.ofDays(2))).executeUpdate();
            em.createNativeQuery("delete from shared_drop d where d.state = 'READ' and d.created_at < :old"
                            + " and not exists (select 1 from shared_item i where i.drop_id = d.id)")
                    .setParameter("old", now.minus(Duration.ofDays(90))).executeUpdate();
            return due;
        });
    }

    /** The item's file got a link or a dossier copy elsewhere: DONE (LINKED), with that place. */
    @SuppressWarnings("unchecked")
    private void linked(long itemId, Instant now) {
        SharedItemEntity item = em.find(SharedItemEntity.class, itemId, LockModeType.PESSIMISTIC_WRITE);
        if (item == null || !Set.of(SharedItemEntity.READY, SharedItemEntity.UNREAD).contains(item.state)) return;
        List<Object[]> rows = em.createNativeQuery("select target_type, target_id from ("
                        + " select ml.target_type, ml.target_id, ml.created_at at from media_link ml where ml.created_at > :since and ml.asset_id in"
                        + " (select f.asset_id from shared_file f where f.item_id = :item union select cast(:pdf as bigint))"
                        + " union all select ms.target_type, ms.target_id, ms.indexed_at at from media_legacy_source ms where ms.indexed_at > :since"
                        + " and ms.asset_id in (select f.asset_id from shared_file f where f.item_id = :item union select cast(:pdf as bigint))"
                        + ") found order by at limit 1")
                .setParameter("since", since(item)).setParameter("item", itemId).setParameter("pdf", item.pdfAssetId == null ? -1L : item.pdfAssetId)
                .getResultList();
        if (rows.isEmpty()) return;
        item.state = SharedItemEntity.DONE;
        item.doneHow = "LINKED";
        item.doneType = (String) rows.get(0)[0];
        item.doneId = ((Number) rows.get(0)[1]).longValue();
        item.doneLabel = null;
        item.doneAt = now;
        item.doneBy = "systeem";
        item.updatedAt = now;
    }

    /** From when the share came in: a place a file got while it was being read counts too. */
    private Instant since(SharedItemEntity item) {
        SharedDropEntity drop = em.find(SharedDropEntity.class, item.dropId);
        return drop == null || drop.createdAt == null || drop.createdAt.isAfter(item.createdAt) ? item.createdAt : drop.createdAt;
    }

    private static byte[] bytes(MediaService.FileRef ref) {
        try (InputStream data = ref.data()) {
            return data.readAllBytes();
        } catch (IOException unreadable) {
            throw new IllegalStateException("Gedeeld: a stored file could not be read", unreadable);
        }
    }
}
