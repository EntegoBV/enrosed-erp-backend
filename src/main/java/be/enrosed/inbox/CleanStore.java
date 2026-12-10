package be.enrosed.inbox;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Round 9 (be-build.md 6.3 C5, D9): what the cleaner does when the store stores. created: keeps the mail's
 * In-Reply-To. stored: matches the earlier mails a mail carries (chain_json) to stored mails: lm, the local mail it is;
 * fc, the oldest mail of the conversation that carries the same unmatched part (repeat on the later ones). Never
 * matched = never hidden: a part without lm is drawn by the clients.
 *
 * One more guard of the first value: a part matched to a stored mail that holds clearly more text than that mail means
 * the writer answered inside it (Outlook in red, under "zie hieronder"); the mail then becomes INTERLEAVED, whole, so
 * no answer can hide behind "it is a bubble here already".
 *
 * Inside the store's transaction: reads, and changes to the rows the store already holds (updates by id). Nothing
 * here can fail a store (ThreadStore catches and logs a listener by its class name).
 */
@ApplicationScoped
public class CleanStore implements StoreListener {
    private static final Logger LOG = Logger.getLogger(CleanStore.class);
    /** chain_json is ours alone: a mapper of its own, so the stored shape never follows the application's settings. */
    static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<StoredPart>> PARTS = new TypeReference<>() {};
    /** A Message-ID longer than this is not looked up (the index of inbox-round9-clean-postgresql.sql stops there). */
    private static final int MAX_ID_CHARS = 400;
    /** A body applied this recently counts as new in this store (store() stamps chain_at with its own clock). */
    private static final Duration FRESH = Duration.ofMinutes(2);

    private final EntityManager em;
    private final ThreadStore store;

    public CleanStore(EntityManager em, ThreadStore store) {
        this.em = em;
        this.store = store;
    }

    /**
     * One earlier mail as chain_json keeps it. k kind, n and e who wrote it, st the date as written, sa the date when it
     * named a zone (ISO), s subject, t text, tr cut at the limit; mid the Message-ID it should have, lm the local mail it
     * was matched to, fc the oldest mail of the conversation that carries this same unmatched part; lb whether the
     * guard "the writer answered inside it" has compared the part with lm's stored body (false or absent: not yet, its
     * body was not stored; matching looks again once it is).
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record StoredPart(String k, String n, String e, String st, String sa, String s, String t, boolean tr, String mid,
                      Long lm, Long fc, Boolean lb) {
        StoredPart matched(String messageId, Long local, Long first) {
            return new StoredPart(k, n, e, st, sa, s, t, tr, messageId, local, first, lb);
        }

        StoredPart looked(Boolean looked) {
            return new StoredPart(k, n, e, st, sa, s, t, tr, mid, lm, fc, looked);
        }
    }

    static List<StoredPart> parts(String chainJson) {
        if (chainJson == null || chainJson.isBlank() || "[]".equals(chainJson)) return List.of();
        try {
            List<StoredPart> parts = JSON.readValue(chainJson, PARTS);
            return parts == null ? List.of() : parts;
        } catch (Exception unreadable) {
            return List.of();
        }
    }

    static String json(List<StoredPart> parts) {
        try {
            return JSON.writeValueAsString(parts);
        } catch (Exception failure) {
            return "[]";
        }
    }

    /* ================================================================== writing a split */

    /** The columns of one split on the row (ThreadStore.applyBody and the clean pass); the parts still unmatched. */
    static void write(InboxMessageEntity row, MailChain.Result result, Instant now) {
        row.bodyHtml = result.html() == null ? null : ThreadStore.safe(result.html());
        row.bodyText = ThreadStore.cut(result.bodyText(), ThreadStore.MAX_TEXT_CHARS);
        row.quotedText = result.quotedText() == null ? null : ThreadStore.safe(result.quotedText());
        row.hasQuote = result.hasQuote();
        row.ownText = ThreadStore.cut(result.ownText() == null ? "" : result.ownText(), ThreadStore.MAX_TEXT_CHARS);
        row.signatureText = ThreadStore.cut(result.signatureText(), ThreadStore.MAX_TEXT_CHARS);
        row.footerText = ThreadStore.cut(result.footerText(), ThreadStore.MAX_TEXT_CHARS);
        row.chainJson = partsJson(result);
        row.chainState = result.state().name();
        row.chainV = MailChain.VERSION;
        row.chainAt = now;
        row.chainLoose = !result.parts().isEmpty();
        row.ownRich = result.rich();
    }

    /**
     * Version 4 (2026-12-10, broken letters): the columns the store wrote from a mail's decoded parts, repaired where
     * they hold UTF-8 read as a single-byte charset (MailCharset): body_html, body_text, quoted_text, and Gmail's first
     * words (snippet, which Gmail made from the same wrongly read part). The split's own columns (own_text,
     * signature_text, footer_text, chain_json) are made again from these by whoever calls this. True when one changed.
     */
    static boolean repair(InboxMessageEntity row) {
        boolean changed = false;
        String html = MailCharset.repairHtml(row.bodyHtml);
        if (!Objects.equals(html, row.bodyHtml)) {
            row.bodyHtml = html;
            changed = true;
        }
        String text = MailCharset.repair(row.bodyText);
        if (!Objects.equals(text, row.bodyText)) {
            row.bodyText = text;
            changed = true;
        }
        String quoted = MailCharset.repair(row.quotedText);
        if (!Objects.equals(quoted, row.quotedText)) {
            row.quotedText = quoted;
            changed = true;
        }
        String snippet = MailCharset.repair(row.snippet);
        if (!Objects.equals(snippet, row.snippet)) {
            row.snippet = snippet;
            changed = true;
        }
        return changed;
    }

    /** chain_json of a split, every part still unmatched. */
    static String partsJson(MailChain.Result result) {
        List<StoredPart> parts = new ArrayList<>(result.parts().size());
        for (MailChain.Part part : result.parts()) {
            parts.add(new StoredPart(part.kind().name(), ThreadStore.cut(part.fromName(), 200),
                    part.fromEmail() == null ? null : ThreadStore.cut(part.fromEmail().toLowerCase(Locale.ROOT), 254),
                    ThreadStore.cut(part.sentText(), 200), part.sentAt() == null ? null : part.sentAt().toString(),
                    ThreadStore.cut(part.subject(), 500), ThreadStore.safe(part.text()), part.truncated(), null, null, null,
                    null));
        }
        return json(parts);
    }

    /**
     * Whether a stored split does not fit the mail's automated flag (it was made under another flag: a sender rule's
     * at store time, or a rule changed later): a person's mail kept WHOLE, or automatic mail taken apart by the
     * text rules (NONE, or a signature or footer taken off). Automatic mail only splits at a program's container.
     */
    static boolean splitMisfits(InboxMessageEntity row) {
        if (row == null || row.bodyFetchedAt == null || row.chainState == null) return false;
        if (!row.automated) return MailChain.State.WHOLE.name().equals(row.chainState);
        return MailChain.State.NONE.name().equals(row.chainState)
                || (MailChain.State.SPLIT.name().equals(row.chainState) && (row.signatureText != null || row.footerText != null));
    }

    /**
     * Round 9 fix (EE-2): a mail whose split does not fit its flag (splitMisfits) is split again from its stored
     * columns by the flag it has now: a person's mail kept WHOLE by a split made while it counted as automatic mail
     * comes apart, automatic mail split as a person's is whole again. A person's mail is written only when the new
     * split takes something apart; every split only when it passes its own checks. A kept translation goes when the
     * own words changed (translationStays). True when the row was written.
     */
    static boolean splitAgainForFlag(InboxMessageEntity row, Instant now) {
        if (!splitMisfits(row)) return false;
        String before = MailCharset.repair(row.ownText == null ? "" : row.ownText);
        repair(row);
        MailChain.Result result = InboxCleanBackfill.split(row.bodyHtml, row.bodyText, row.quotedText, row.hasQuote,
                row.automated, row.subject, row.hasAttachments, row.fromName);
        if (result.problem() != null || (!row.automated && result.state() == MailChain.State.WHOLE)) return false;
        write(row, result, now);
        if (row.translationNl != null && !translationStays(row, before)) {
            row.translationNl = null;
            row.translationAt = null;
        }
        return true;
    }

    /**
     * be-final (review TRANSLATION-DROP): whether a kept Dutch translation still belongs to a mail split again (the
     * clean pass, the re-split by flag), after the new columns are on the row. before: the words it was made from, the
     * own words an earlier splitter wrote, or the body text of a mail stored before round 9 (round 7 translated the body
     * text whole, its signature included). It stays when the new own words are those words, or are those words with the
     * signature and the footer the split now takes off them (the Dutch then holds a sign-off more, as it always did); it
     * goes when the own words gained words or the old text carried an earlier mail. A mail that went out keeps it
     * always: there it is the writer's own Dutch, kept when the mail left with "Vertaal" (InboxOutbox.link, SendStore),
     * made from no split, and after 30 days the outbox keeps no other copy of it.
     */
    static boolean translationStays(InboxMessageEntity row, String before) {
        if (InboxMessageEntity.OUT.equals(row.direction)) return true;
        String was = MailChain.compact(before == null ? "" : before);
        String own = MailChain.compact(row.ownText == null ? "" : row.ownText);
        if (own.equals(was)) return true;
        return (own + MailChain.compact(row.signatureText == null ? "" : row.signatureText)
                + MailChain.compact(row.footerText == null ? "" : row.footerText)).equals(was);
    }

    /**
     * A stored mail made INTERLEAVED after all (a matched part held clearly more than its mail): the HTML without our
     * marks, the whole text as its own words, nothing folded. The text is body_text and quoted_text joined (the mail as
     * its plain part said it, as cut before).
     */
    static void interleave(InboxMessageEntity row, Instant now) {
        /* Version 4: a row stored before it is repaired here too, as its chain_v moves to this version. */
        repair(row);
        String text = join(row.bodyText, row.quotedText);
        write(row, MailChain.interleaved(MailChain.unmarked(row.bodyHtml), text), now);
    }

    static String join(String first, String second) {
        if (first == null || first.isBlank()) return second;
        if (second == null || second.isBlank()) return first;
        return first + "\n\n" + second;
    }

    /* ================================================================== the store's calls */

    @Override
    public void created(InboxMessageEntity row, RemoteMail.Message message) {
        row.inReplyTo = MailChain.fit(ThreadStore.cut(ThreadStore.headerValue(message.header("In-Reply-To")), 998), 998);
    }

    @Override
    public void stored(InboxMailboxEntity mailbox, InboxThreadEntity thread, List<InboxMessageEntity> all,
                       List<InboxMessageEntity> added, ThreadStore.Origin origin) {
        Instant now = Instant.now();
        /* Round 9 fix (EE-2): a new mail a sender rule flagged was split by the rule's flag (as automatic mail only a
           program's container splits it), and ThreadStore.kind gave the store's own judgement back afterwards (its
           conversation has a relation): it is split again by the flag it has now, before the matching below. */
        InboxMessageEntity last = all.isEmpty() ? null : all.get(all.size() - 1);
        boolean newestSplitAgain = false;
        for (InboxMessageEntity row : added) newestSplitAgain |= splitAgainForFlag(row, now) && row == last;
        if (newestSplitAgain) {
            ChatClean.Words words = ChatClean.words(last, thread.subject, () -> ChatClean.fileNames(last.id));
            thread.preview = words.text();
            thread.previewKind = words.kind();
        }
        Set<Long> fresh = new HashSet<>();
        for (InboxMessageEntity row : added) if (row.id != null) fresh.add(row.id);
        for (InboxMessageEntity row : all) {
            if (row.chainAt != null && row.chainAt.isAfter(now.minus(FRESH))) fresh.add(row.id);
        }
        /* Nothing new in this conversation: the matching of last time stands. */
        if (fresh.isEmpty()) return;
        boolean any = false;
        for (InboxMessageEntity row : all) any |= row.chainJson != null && row.chainJson.length() > 2;
        if (!any) return;
        Map<Long, InboxMessageEntity> byId = new HashMap<>();
        List<Mail> mails = new ArrayList<>(all.size());
        for (InboxMessageEntity row : all) {
            byId.put(row.id, row);
            mails.add(Mail.of(row));
        }
        List<Outcome> outcomes = match(mails, this::byMessageId, store.own(), fresh);
        InboxMessageEntity newest = all.get(all.size() - 1);
        boolean newestChanged = false;
        for (Outcome outcome : outcomes) {
            InboxMessageEntity row = byId.get(outcome.id());
            if (row == null) continue;
            if (outcome.interleaved()) {
                interleave(row, now);
                newestChanged |= row == newest;
                LOG.infof("Inbox: mail %d holds more than the mail it quotes; shown whole (INTERLEAVED)", row.id);
                continue;
            }
            if (!Objects.equals(row.chainJson, outcome.chainJson())) row.chainJson = outcome.chainJson();
            if (!Objects.equals(row.chainLoose, outcome.loose())) row.chainLoose = outcome.loose();
        }
        if (newestChanged) {
            ChatClean.Words words = ChatClean.words(newest, thread.subject, () -> ChatClean.fileNames(newest.id));
            thread.preview = words.text();
            thread.previewKind = words.kind();
        }
    }

    /** The mails of every mailbox with one of these Message-IDs (ids over 400 characters are never asked). */
    @SuppressWarnings("unchecked")
    List<Mail> byMessageId(Collection<String> messageIds) {
        List<String> ids = messageIds.stream().filter(id -> id != null && !id.isBlank() && id.length() <= MAX_ID_CHARS)
                .distinct().toList();
        if (ids.isEmpty()) return List.of();
        /* One statement both databases know; the length condition repeated so PostgreSQL uses the partial index. */
        List<Long> found = new ArrayList<>();
        for (Object row : em.createNativeQuery("select id from inbox_message where rfc_message_id in (:ids)"
                + " and length(rfc_message_id) <= " + MAX_ID_CHARS).setParameter("ids", ids).getResultList()) {
            found.add(((Number) (row instanceof Object[] array ? array[0] : row)).longValue());
        }
        if (found.isEmpty()) return List.of();
        List<Mail> mails = new ArrayList<>();
        for (Object[] row : em.createQuery("select m.id, m.threadId, m.mailboxId, m.rfcMessageId, m.inReplyTo,"
                        + " m.referencesHeader, m.fromEmail, m.fromName, m.direction, m.sentAt, m.ownText, m.bodyText,"
                        + " m.quotedText, m.signatureText, m.footerText, m.snippet, m.bodyFetchedAt"
                        + " from InboxMessageEntity m where m.id in :ids", Object[].class)
                .setParameter("ids", found).getResultList()) {
            mails.add(Mail.of(row));
        }
        return mails;
    }

    /* ================================================================== matching (D9, be-threading 8.4) */

    /**
     * A mail as the matcher sees it. text: its own words (else its body, else Gmail's first words); full: everything of
     * it that is stored (for the test "the part holds clearly more than this mail"); bodied: its body is stored.
     */
    record Mail(long id, long threadId, long mailboxId, String rfcMessageId, String inReplyTo, String references,
                String fromEmail, String fromName, String direction, Instant sentAt, String text, String full, String own,
                boolean bodied, String chainJson) {
        /** A mail whose own part is not known apart (only its whole text): everything counts as its own. */
        Mail(long id, long threadId, long mailboxId, String rfcMessageId, String inReplyTo, String references,
             String fromEmail, String fromName, String direction, Instant sentAt, String text, String full,
             boolean bodied, String chainJson) {
            this(id, threadId, mailboxId, rfcMessageId, inReplyTo, references, fromEmail, fromName, direction, sentAt, text,
                    full, full, bodied, chainJson);
        }

        static Mail of(InboxMessageEntity row) {
            return new Mail(row.id, row.threadId, row.mailboxId, row.rfcMessageId, row.inReplyTo, row.referencesHeader,
                    row.fromEmail, row.fromName, row.direction, row.sentAt, textOf(row.ownText, row.bodyText, row.snippet),
                    String.join("\n", nz(row.bodyText), nz(row.quotedText), nz(row.ownText), nz(row.signatureText),
                            nz(row.footerText)),
                    String.join("\n", nz(row.bodyText), nz(row.ownText), nz(row.signatureText), nz(row.footerText)),
                    row.bodyFetchedAt != null, row.chainJson);
        }

        static Mail of(Object[] row) {
            String ownText = (String) row[10];
            String bodyText = (String) row[11];
            return new Mail((Long) row[0], (Long) row[1], (Long) row[2], (String) row[3], (String) row[4], (String) row[5],
                    (String) row[6], (String) row[7], (String) row[8], (Instant) row[9],
                    textOf(ownText, bodyText, (String) row[15]),
                    String.join("\n", nz(bodyText), nz((String) row[12]), nz(ownText), nz((String) row[13]), nz((String) row[14])),
                    String.join("\n", nz(bodyText), nz(ownText), nz((String) row[13]), nz((String) row[14])),
                    row[16] != null, null);
        }

        private static String textOf(String ownText, String bodyText, String snippet) {
            if (ownText != null && !ownText.isBlank()) return ownText;
            if (bodyText != null && !bodyText.isBlank()) return bodyText;
            return snippet == null ? "" : MailHtml.unescape(snippet);
        }

        private static String nz(String text) {
            return text == null ? "" : text;
        }
    }

    /** What matching decided for one carrying mail. */
    record Outcome(long id, String chainJson, boolean loose, boolean interleaved) {}

    /**
     * Matches the parts of every mail of one conversation (oldest first). byMessageId looks Message-IDs up in every
     * mailbox; fresh: the mails whose chain was just written or that just came (the caller's reason to match now).
     * Answers an Outcome for each mail with parts; interleaved when a part matched now holds clearly more than its mail.
     */
    static List<Outcome> match(List<Mail> conversation, Function<Collection<String>, List<Mail>> byMessageId,
                               ThreadStore.Own own, Set<Long> fresh) {
        List<Mail> ordered = new ArrayList<>(conversation);
        ordered.sort(Comparator.comparing(Mail::sentAt, Comparator.nullsFirst(Comparator.naturalOrder())).thenComparing(Mail::id));
        Map<Long, List<StoredPart>> partsOf = new LinkedHashMap<>();
        Map<Long, List<String>> idsOf = new HashMap<>();
        Set<String> wanted = new LinkedHashSet<>();
        for (Mail mail : ordered) {
            List<StoredPart> parts = parts(mail.chainJson());
            if (parts.isEmpty()) continue;
            partsOf.put(mail.id(), parts);
            List<String> ids = candidates(mail);
            idsOf.put(mail.id(), ids);
            wanted.addAll(ids);
        }
        if (partsOf.isEmpty()) return List.of();
        Map<String, List<Mail>> byId = new HashMap<>();
        for (Mail found : byMessageId.apply(wanted)) {
            if (found.rfcMessageId() != null) byId.computeIfAbsent(found.rfcMessageId(), ignored -> new ArrayList<>()).add(found);
        }
        Map<Long, Mail> local = new HashMap<>();
        for (Mail mail : ordered) local.put(mail.id(), mail);
        for (List<Mail> list : byId.values()) for (Mail mail : list) local.putIfAbsent(mail.id(), mail);

        Map<Long, List<StoredPart>> matched = new LinkedHashMap<>();
        Set<Long> interleaved = new HashSet<>();
        for (Mail carrier : ordered) {
            List<StoredPart> parts = partsOf.get(carrier.id());
            if (parts == null) continue;
            List<String> ids = idsOf.get(carrier.id());
            Set<Long> used = new HashSet<>();
            used.add(carrier.id());
            for (StoredPart part : parts) if (part.lm() != null) used.add(part.lm());
            List<StoredPart> result = new ArrayList<>(parts.size());
            for (int index = 0; index < parts.size(); index++) {
                StoredPart part = parts.get(index);
                String mid = index < ids.size() ? ids.get(index) : part.mid();
                Long lm = part.lm();
                Boolean looked = part.lb();
                if (lm == null) {
                    Mail chosen = choose(part, mid, ids, byId, ordered, carrier, used, own);
                    if (chosen != null) {
                        lm = chosen.id();
                        used.add(lm);
                        looked = null;
                    }
                }
                /* The guard runs once per match, when the quoted mail's body is there: at the match, or later, when the
                   body of a mail matched as a shell arrives (also when the mail quoted came after its carrier). */
                if (lm != null && !Boolean.TRUE.equals(looked)) {
                    Mail quoted = local.get(lm);
                    if (quoted != null && quoted.bodied()) {
                        /* A next part follows: the carrier split off what the quoted mail carried itself, so this part
                           can only hold that mail's own words, and an answer made of its earlier mails' words is seen. */
                        if (more(part.t(), quoted, index + 1 < parts.size())) interleaved.add(carrier.id());
                        looked = true;
                    } else {
                        looked = false;
                    }
                }
                result.add(part.matched(mid, lm, null).looked(lm == null ? null : looked));
            }
            matched.put(carrier.id(), result);
        }
        /* repeat: the oldest carrier of an unmatched part draws it; later ones in the conversation point to it. */
        Map<String, Long> first = new HashMap<>();
        List<Outcome> outcomes = new ArrayList<>();
        for (Map.Entry<Long, List<StoredPart>> entry : matched.entrySet()) {
            List<StoredPart> parts = new ArrayList<>(entry.getValue().size());
            boolean loose = false;
            for (StoredPart part : entry.getValue()) {
                Long fc = null;
                if (part.lm() == null) {
                    loose = true;
                    String key = identity(part);
                    if (key != null) fc = first.computeIfAbsent(key, ignored -> entry.getKey());
                }
                parts.add(part.matched(part.mid(), part.lm(), fc));
            }
            outcomes.add(new Outcome(entry.getKey(), json(parts), loose, interleaved.contains(entry.getKey())));
        }
        return outcomes;
    }

    /** The Message-IDs a mail's parts should have, in order: In-Reply-To, then References from the newest back. */
    static List<String> candidates(Mail mail) {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        String inReplyTo = firstId(mail.inReplyTo());
        if (inReplyTo != null) ids.add(inReplyTo);
        List<String> references = allIds(mail.references());
        for (int index = references.size() - 1; index >= 0; index--) ids.add(references.get(index));
        if (mail.rfcMessageId() != null) ids.remove(mail.rfcMessageId());
        return new ArrayList<>(ids);
    }

    /**
     * The stored mail a part is: the Message-ID it should have (In-Reply-To or References) when its sender fits or
     * its words agree; another of the mail's Message-IDs, or a mail of the same conversation, only when both fit.
     */
    private static Mail choose(StoredPart part, String mid, List<String> ids, Map<String, List<Mail>> byId,
                               List<Mail> conversation, Mail carrier, Set<Long> used, ThreadStore.Own own) {
        if (mid != null) {
            for (Mail candidate : byId.getOrDefault(mid, List.of())) {
                if (used.contains(candidate.id())) continue;
                if (senderFits(part, candidate, own) || textFits(part, candidate)) return candidate;
            }
        }
        for (String id : ids) {
            if (id.equals(mid)) continue;
            for (Mail candidate : byId.getOrDefault(id, List.of())) {
                if (used.contains(candidate.id())) continue;
                if (senderFits(part, candidate, own) && textFits(part, candidate)) return candidate;
            }
        }
        for (Mail candidate : conversation) {
            if (used.contains(candidate.id()) || candidate.id() == carrier.id()) continue;
            if (candidate.sentAt() != null && carrier.sentAt() != null && candidate.sentAt().isAfter(carrier.sentAt())) continue;
            if (senderFits(part, candidate, own) && textFits(part, candidate)) return candidate;
        }
        return null;
    }

    /**
     * The part's writer is the candidate's: the address equal; with only a name, the name equal without case and
     * accents; or the part is ours (one of our addresses) and the candidate went out.
     */
    static boolean senderFits(StoredPart part, Mail candidate, ThreadStore.Own own) {
        if (part.e() != null && candidate.fromEmail() != null && part.e().equalsIgnoreCase(candidate.fromEmail())) return true;
        if (part.e() == null && part.n() != null && candidate.fromName() != null
                && MailWords.fold(part.n()).equals(MailWords.fold(candidate.fromName()))) return true;
        return part.e() != null && own != null && own.contains(part.e()) && InboxMessageEntity.OUT.equals(candidate.direction());
    }

    /** The first 200 letters and digits of the part and of the candidate's words agree (the shorter starts the other). */
    static boolean textFits(StoredPart part, Mail candidate) {
        String a = MailChain.compact(part.t() == null ? "" : part.t());
        String b = MailChain.compact(candidate.text() == null ? "" : candidate.text());
        if (a.length() > 200) a = a.substring(0, 200);
        if (b.length() > 200) b = b.substring(0, 200);
        int shortest = Math.min(a.length(), b.length());
        if (shortest < 20) return false;
        return a.startsWith(b.substring(0, shortest)) && b.startsWith(a.substring(0, shortest));
    }

    /**
     * The writer answered inside the earlier mail (Outlook's answers in red, be-threading 8.2): the part, which should be
     * the stored mail it was matched to, has a line with a word that mail never has, standing between two lines of that
     * mail, or right under a line of it that asks something ("Welke kleur wil je?" then "Rood."). However short the
     * answer. Lines above the mail's first line or under its last one (a banner of the receiving side such as "You don't
     * often get email from …", a gateway's footer) do not count. Only when that mail's body is stored: else nothing can
     * be told, and matching looks again when it comes (lb).
     */
    static boolean more(String partText, Mail matched) {
        return more(partText, matched, false);
    }

    /**
     * ownOnly: only the stored mail's own part counts as known (own words, signature and footer, not the mails it
     * quoted), because the carrier split off the mails it carried itself. Otherwise everything the stored mail holds
     * counts, its earlier mails included: an inner mail the splitter did not separate then cannot look like an answer.
     */
    static boolean more(String partText, Mail matched, boolean ownOnly) {
        if (matched == null || !matched.bodied() || partText == null || partText.isBlank()) return false;
        Set<String> known = new HashSet<>(words(ownOnly ? matched.own() : matched.full()));
        if (known.isEmpty()) return false;
        String[] lines = partText.split("\n", -1);
        /* 0: no words; 1: every word is the mail's; 2: a word the mail never has. */
        int[] kind = new int[lines.length];
        int firstKnown = -1;
        int lastKnown = -1;
        for (int index = 0; index < lines.length; index++) {
            List<String> words = words(LINK_TARGET.matcher(lines[index]).replaceAll(" "));
            if (words.isEmpty()) continue;
            kind[index] = known.containsAll(words) ? 1 : 2;
            if (kind[index] == 1) {
                if (firstKnown < 0) firstKnown = index;
                lastKnown = index;
            }
        }
        if (firstKnown < 0) return false;
        int previous = -1;
        for (int index = firstKnown; index < lines.length; index++) {
            if (kind[index] == 0) continue;
            if (kind[index] == 2) {
                if (index < lastKnown) return true;
                if (previous >= 0 && kind[previous] == 1 && asks(lines[previous])) return true;
            }
            previous = index;
        }
        return false;
    }

    /** A plain part's link target or picture reference ("<http://www.x.example/>", "[cid:image001.png@01DB…]"). */
    private static final java.util.regex.Pattern LINK_TARGET =
            java.util.regex.Pattern.compile("<(?:https?://|mailto:)[^>\\s]{0,500}>|\\[cid:[^\\]\\s]{0,300}]");

    private static boolean asks(String line) {
        String text = line.strip();
        return text.endsWith("?") || text.endsWith("？");
    }

    private static List<String> words(String text) {
        List<String> words = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        String raw = text.length() > 60_000 ? text.substring(0, 60_000) : text;
        String value = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFC);
        for (int index = 0; index <= value.length(); index++) {
            char c = index < value.length() ? value.charAt(index) : ' ';
            if (Character.isLetterOrDigit(c)) {
                word.append(Character.toLowerCase(c));
            } else if (!word.isEmpty()) {
                if (word.length() >= 2) words.add(word.toString());
                word.setLength(0);
            }
        }
        return words;
    }

    /**
     * What makes two unmatched parts of one conversation the same mail (repeat: only the oldest carrier draws it): who
     * wrote it, its date as written, its subject and all of its words. Two order confirmations of one shop share their
     * opening but not their order: any difference makes them two mails, and drawing one twice is the safe side.
     */
    static String identity(StoredPart part) {
        String who = part.e() != null ? part.e().toLowerCase(Locale.ROOT) : part.n() != null ? MailWords.fold(part.n()) : "";
        String text = MailChain.compact(part.t() == null ? "" : part.t());
        if (who.isEmpty() && text.length() < 20) return null;
        String when = part.st() == null ? "" : MailChain.compact(part.st());
        String subject = part.s() == null ? "" : MailChain.compact(MailWords.bare(part.s()));
        return who + "|" + when + "|" + subject + "|" + (part.tr() ? "cut|" : "") + text;
    }

    /* ================================================================== Message-IDs */

    /** The first <id> of a header value, with its brackets ("<a@b> (comment)" is "<a@b>"); a bare value as it is. */
    static String firstId(String value) {
        List<String> ids = allIds(value);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /** Every <id> of a References header, in order, with their brackets. */
    static List<String> allIds(String value) {
        List<String> ids = new ArrayList<>();
        if (value == null || value.isBlank()) return ids;
        int at = 0;
        while (at < value.length() && ids.size() < 200) {
            int open = value.indexOf('<', at);
            if (open < 0) break;
            int close = value.indexOf('>', open);
            if (close < 0) break;
            String id = value.substring(open, close + 1).strip();
            if (id.length() > 2 && id.indexOf(' ') < 0) ids.add(id);
            at = close + 1;
        }
        if (ids.isEmpty() && value.strip().indexOf(' ') < 0) ids.add(value.strip());
        return ids;
    }
}
