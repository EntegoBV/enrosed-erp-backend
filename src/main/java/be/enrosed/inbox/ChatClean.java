package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Round 9 seam of package be-clean (be-build.md 4.1 B2, 6.3 C6, C7): what InboxChats asks the cleaner while it builds a
 * page of mails or a row, and the words the server's own readers take from a mail (C8).
 *
 * InboxChats calls these inside its own read transaction. A statement that fails here ends that whole answer (the
 * database aborts the transaction), so reads only, by key or by a list of ids. Anything else that throws is caught
 * there and logged with the class name; the part is then left out and the clients fall back to the older fields
 * (bodyText, the round-8 preview), which hide nothing.
 */
@ApplicationScoped
public class ChatClean {
    /** A row's words are SUMMARY (Claude's Dutch line) when the newest mail's own words run over this. */
    private static final int LONG_TEXT = 400;
    /** A forward's note under this many characters reads together with the forwarded mail (C8). */
    private static final int SHORT_NOTE = 40;
    /** What the row says when a body was stored before the cleaner and its words are long: kept as kind LONG. */
    static final String KIND_LONG = "LONG";

    private final EntityManager em;
    private final ThreadStore store;

    public ChatClean(EntityManager em, ThreadStore store) {
        this.em = em;
        this.store = store;
    }

    /* ================================================================== the mails of a page (C7) */

    /**
     * What the cleaner knows of each mail of a page, by mail id. shells: the page, in the order it is drawn; withBody:
     * the mails whose stored body goes along in this answer (the others are shells); boxes: the mailboxes the caller may
     * see (a part names other mails only within these). A part for every shell.
     */
    Map<Long, ChatCleanDtos.MessageClean> messages(List<InboxChats.Shell> shells, Collection<Long> withBody,
                                                    Collection<Long> boxes) {
        if (shells.isEmpty()) return Map.of();
        List<Long> ids = shells.stream().map(InboxChats.Shell::id).distinct().toList();
        Set<Long> loaded = new HashSet<>(withBody);
        Map<Long, Object[]> light = new HashMap<>();
        for (Object[] row : em.createQuery("select m.id, m.automated, m.inReplyTo, m.referencesHeader"
                + " from InboxMessageEntity m where m.id in :ids", Object[].class).setParameter("ids", ids).getResultList()) {
            light.put((Long) row[0], row);
        }
        Map<Long, Object[]> heavy = new HashMap<>();
        List<Long> bodied = ids.stream().filter(loaded::contains).toList();
        if (!bodied.isEmpty()) {
            for (Object[] row : em.createQuery("select m.id, m.ownText, m.signatureText, m.footerText, m.chainJson,"
                    + " m.chainState, m.ownRich, m.bodyText from InboxMessageEntity m where m.id in :ids", Object[].class)
                    .setParameter("ids", bodied).getResultList()) {
                heavy.put((Long) row[0], row);
            }
        }
        Set<Long> starts = starts(shells);

        /* The mails the parts and In-Reply-To name: by local id (matched at store time) and by Message-ID. */
        Map<Long, List<CleanStore.StoredPart>> partsOf = new HashMap<>();
        Set<Long> named = new LinkedHashSet<>();
        Set<String> messageIds = new LinkedHashSet<>();
        Map<Long, String> answers = new HashMap<>();
        for (InboxChats.Shell shell : shells) {
            Object[] row = light.get(shell.id());
            if (row != null) {
                String answered = CleanStore.firstId((String) row[2]);
                if (answered == null) {
                    List<String> references = CleanStore.allIds((String) row[3]);
                    answered = references.isEmpty() ? null : references.get(references.size() - 1);
                }
                if (answered != null && answered.length() <= 400) {
                    answers.put(shell.id(), answered);
                    messageIds.add(answered);
                }
            }
            Object[] body = heavy.get(shell.id());
            if (body == null || body[1] == null) continue;
            List<CleanStore.StoredPart> parts = CleanStore.parts((String) body[4]);
            partsOf.put(shell.id(), parts);
            for (CleanStore.StoredPart part : parts) {
                if (part.lm() != null) named.add(part.lm());
                else if (part.mid() != null && part.mid().length() <= 400) messageIds.add(part.mid());
            }
        }
        List<Long> visible = List.copyOf(boxes);
        Map<Long, Seen> byId = new HashMap<>();
        Map<String, List<Seen>> byMessageId = new HashMap<>();
        if (!visible.isEmpty()) {
            for (Seen seen : seen(named, messageIds, visible)) {
                byId.put(seen.id(), seen);
                if (seen.messageId() != null) byMessageId.computeIfAbsent(seen.messageId(), ignored -> new ArrayList<>()).add(seen);
            }
        }
        ThreadStore.Own[] own = new ThreadStore.Own[1];
        Supplier<ThreadStore.Own> ours = () -> {
            if (own[0] == null) own[0] = store.own();
            return own[0];
        };

        Map<Long, ChatCleanDtos.MessageClean> out = new HashMap<>();
        for (InboxChats.Shell shell : shells) {
            Object[] row = light.get(shell.id());
            boolean automated = row != null && Boolean.TRUE.equals(row[1]);
            boolean first = starts.contains(shell.id());
            Object[] body = heavy.get(shell.id());
            boolean withText = loaded.contains(shell.id()) && body != null;
            String ownText = null;
            String signature = null;
            String footer = null;
            String state = null;
            boolean rich = false;
            List<ChatCleanDtos.ChainPart> chain = List.of();
            if (withText) {
                if (body[1] != null) {
                    ownText = (String) body[1];
                    signature = (String) body[2];
                    footer = (String) body[3];
                    state = (String) body[5];
                    rich = Boolean.TRUE.equals(body[6]);
                    if (MailChain.State.SPLIT.name().equals(state)) {
                        chain = chain(shell, partsOf.getOrDefault(shell.id(), List.of()), byId, byMessageId, ours);
                    }
                } else {
                    /* Stored before the cleaner ran: its own words are its body text until the clean pass reaches it. */
                    ownText = (String) body[7];
                }
            }
            String textForSubject = ownText != null ? ownText : MailHtml.unescape(shell.snippet());
            String subjectLine = first ? subjectLine(shell.mailSubject(), textForSubject) : null;
            Long inReplyTo = null;
            String answered = answers.get(shell.id());
            if (answered != null) {
                for (Seen seen : byMessageId.getOrDefault(answered, List.of())) {
                    if (seen.id() == shell.id()) continue;
                    if (inReplyTo == null || seen.mailboxId() == shell.mailboxId()) inReplyTo = seen.id();
                }
            }
            if (inReplyTo == null && !chain.isEmpty() && "REPLY".equals(chain.get(0).kind())) inReplyTo = chain.get(0).messageId();
            out.put(shell.id(), new ChatCleanDtos.MessageClean(ownText, signature, footer, state, chain, rich, automated,
                    shell.mailSubject(), subjectLine, first, inReplyTo));
        }
        return out;
    }

    /** A mail the caller may see, as a part or an answer names it. */
    private record Seen(long id, long threadId, long mailboxId, String messageId, String fromEmail, String fromName,
                        String direction, Instant sentAt, String chatKey) {}

    /** The mails with these ids or these Message-IDs in the visible mailboxes, with the chat each stands in now. */
    @SuppressWarnings("unchecked")
    private List<Seen> seen(Set<Long> ids, Set<String> messageIds, List<Long> boxes) {
        Set<Long> wanted = new LinkedHashSet<>(ids);
        if (!messageIds.isEmpty()) {
            /* One statement both databases know; the length condition repeated so PostgreSQL uses the partial index. */
            for (Object row : em.createNativeQuery("select id from inbox_message where rfc_message_id in (:ids)"
                    + " and length(rfc_message_id) <= 400 and mailbox_id in (:boxes)")
                    .setParameter("ids", List.copyOf(messageIds)).setParameter("boxes", boxes).getResultList()) {
                wanted.add(((Number) (row instanceof Object[] array ? array[0] : row)).longValue());
            }
        }
        if (wanted.isEmpty()) return List.of();
        List<Object[]> rows = em.createQuery("select m.id, m.threadId, m.mailboxId, m.rfcMessageId, m.fromEmail, m.fromName,"
                + " m.direction, m.sentAt from InboxMessageEntity m where m.id in :ids and m.mailboxId in :boxes", Object[].class)
                .setParameter("ids", List.copyOf(wanted)).setParameter("boxes", boxes).getResultList();
        Set<Long> threads = new HashSet<>();
        for (Object[] row : rows) threads.add((Long) row[1]);
        Map<Long, String> keys = new HashMap<>();
        if (!threads.isEmpty()) {
            for (Object[] row : em.createQuery("select t.id, t.partyType, t.partyId, t.counterpartEmail from InboxThreadEntity t"
                    + " where t.id in :ids", Object[].class).setParameter("ids", List.copyOf(threads)).getResultList()) {
                keys.put((Long) row[0], InboxChats.Key.of((String) row[1], (Long) row[2], (String) row[3]).text());
            }
        }
        List<Seen> seen = new ArrayList<>(rows.size());
        for (Object[] row : rows) {
            seen.add(new Seen((Long) row[0], (Long) row[1], (Long) row[2], (String) row[3], (String) row[4], (String) row[5],
                    (String) row[6], (Instant) row[7], keys.get((Long) row[1])));
        }
        return seen;
    }

    /** The parts of one mail as the contract shapes them (be-contract.md 3.1). */
    private List<ChatCleanDtos.ChainPart> chain(InboxChats.Shell shell, List<CleanStore.StoredPart> parts, Map<Long, Seen> byId,
                                                Map<String, List<Seen>> byMessageId, Supplier<ThreadStore.Own> own) {
        List<ChatCleanDtos.ChainPart> chain = new ArrayList<>(parts.size());
        for (int index = 0; index < parts.size(); index++) {
            CleanStore.StoredPart part = parts.get(index);
            Seen mail = part.lm() == null ? null : byId.get(part.lm());
            if (mail == null && part.lm() == null && part.mid() != null) {
                /* Not matched when it was stored (the mail came later, in another conversation): by its Message-ID now,
                   when its sender fits; never by the id alone (a wrong match would hide the part). */
                for (Seen candidate : byMessageId.getOrDefault(part.mid(), List.of())) {
                    if (candidate.id() == shell.id()) continue;
                    CleanStore.Mail view = new CleanStore.Mail(candidate.id(), candidate.threadId(), candidate.mailboxId(),
                            candidate.messageId(), null, null, candidate.fromEmail(), candidate.fromName(), candidate.direction(),
                            candidate.sentAt(), "", "", false, null);
                    if (CleanStore.senderFits(part, view, own.get())) {
                        mail = candidate;
                        break;
                    }
                }
            }
            Instant sentAt = mail != null ? mail.sentAt() : parseInstant(part.sa());
            boolean repeat = mail == null && part.lm() == null && part.fc() != null && part.fc() != shell.id();
            chain.add(new ChatCleanDtos.ChainPart(index, part.k() == null ? MailChain.Kind.REPLY.name() : part.k(),
                    new ChatCleanDtos.PartFrom(part.n(), part.e()), sentAt, part.st(), part.s(), part.t() == null ? "" : part.t(),
                    part.tr(), mail == null ? null : mail.id(), mail == null ? null : mail.chatKey(), repeat));
        }
        return chain;
    }

    private static Instant parseInstant(String text) {
        if (text == null || text.isBlank()) return null;
        try {
            return Instant.parse(text);
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    /** The mails of the page that are the oldest of their conversation (also when older pages are not loaded). */
    private Set<Long> starts(List<InboxChats.Shell> shells) {
        List<Long> threads = shells.stream().map(InboxChats.Shell::threadId).distinct().toList();
        Map<Long, long[]> oldest = new HashMap<>();
        for (Object[] row : em.createQuery("select m.threadId, m.id from InboxMessageEntity m where m.threadId in :ids and m.sentAt ="
                + " (select min(n.sentAt) from InboxMessageEntity n where n.threadId = m.threadId)", Object[].class)
                .setParameter("ids", threads).getResultList()) {
            long thread = (Long) row[0];
            long id = (Long) row[1];
            long[] known = oldest.get(thread);
            if (known == null || id < known[0]) oldest.put(thread, new long[] {id});
        }
        Set<Long> starts = new HashSet<>();
        for (long[] id : oldest.values()) starts.add(id[0]);
        return starts;
    }

    /**
     * The bold first line of a bubble that starts its conversation: the subject without reply and forward marks, unless
     * it says nothing (empty, "(geen onderwerp)", one the server made itself) or the text opens with it.
     */
    static String subjectLine(String subject, String text) {
        if (subject == null) return null;
        String bare = MailWords.bare(subject);
        if (bare.isEmpty() || ThreadStore.NO_SUBJECT.equals(bare) || bare.startsWith("Bericht van ")) return null;
        String words = text == null ? "" : ThreadStore.oneLine(text);
        if (!words.isEmpty() && !InboxChats.afterSubject(bare, words).equals(ThreadStore.oneLine(words).strip())) return null;
        return bare;
    }

    /* ================================================================== the row (C6, be-contract.md 3.7) */

    /**
     * A row's second line and its kind. newest: the chat's newest conversation, null for a chat nobody wrote in yet;
     * summary: its reading's line when the row may show it (the newest mail came from the other side), else null;
     * language: the row's language (a two-letter code or null). SUMMARY only for a mail in another language than Dutch or
     * with more than 400 characters of own words; otherwise the words the store kept (TEXT, FILES, SUBJECT, EMPTY), or,
     * for a conversation no store or pass touched since round 9, Gmail's first words.
     */
    ChatCleanDtos.RowPreview preview(InboxThreadEntity newest, String summary, String language) {
        if (newest == null) return new ChatCleanDtos.RowPreview("", "EMPTY");
        String text = newest.preview;
        String kind = newest.previewKind;
        /* Round 9 fix (EE-6): words an older rule kept that open with an earlier mail (a forward without a note) are no
           words of the mail: read again from Gmail's first words, which then give the subject. The clean pass keeps the
           right words from then on. */
        boolean stale = text != null && ("TEXT".equals(kind) || KIND_LONG.equals(kind))
                && MailChain.opensWithEarlier(text);
        if (text == null || kind == null || stale) {
            Words words = words(null, newest.snippet, newest.subject, List::of, true,
                    InboxMessageEntity.OUT.equals(newest.lastDirection));
            text = words.text();
            kind = words.kind();
        }
        boolean foreign = language != null && !"nl".equals(language);
        if (summary != null && !summary.isBlank() && (foreign || KIND_LONG.equals(kind))) {
            return new ChatCleanDtos.RowPreview(MailChain.clip(ThreadStore.oneLine(summary), MailChain.PREVIEW_CHARS), "SUMMARY");
        }
        if (KIND_LONG.equals(kind)) kind = "TEXT";
        return new ChatCleanDtos.RowPreview(MailChain.clip(text, MailChain.PREVIEW_CHARS), kind);
    }

    /** inbox_thread.preview is varchar(240): its words always fit in 240 bytes (MailChain.fit). */
    private static final int PREVIEW_BYTES = 240;

    /** A row's words and their kind as the store keeps them on the conversation (thread.preview, preview_kind). */
    record Words(String text, String kind) {
        Words {
            text = MailChain.fit(text == null ? "" : text, PREVIEW_BYTES);
        }
    }

    /** The words of a conversation's newest mail (ThreadStore.aggregate, the clean pass). */
    static Words words(InboxMessageEntity newest, String subject, Supplier<List<String>> files) {
        String source = newest.ownText != null ? rowText(newest)
                : newest.bodyFetchedAt != null && newest.bodyText != null && !newest.bodyText.isBlank() ? newest.bodyText
                : MailHtml.unescape(newest.snippet);
        String own = newest.subject == null || newest.subject.isBlank() ? subject : newest.subject;
        return words(newest.ownText != null ? newest.ownText : null, source, own, newest.id == null ? List::of : files,
                mayHoldEarlier(newest), InboxMessageEntity.OUT.equals(newest.direction));
    }

    /**
     * The own words a row and a banner say of a mail the cleaner read: ownText, or "" when those are nothing but a
     * signature (review R5: an answer written in Gmail of only its signature keeps it as the bubble's text, D6, but it
     * says nothing: the row gives the files or the subject). Only for the own words of a split mail (SPLIT, NONE).
     */
    static String rowText(InboxMessageEntity mail) {
        if (mail.ownText == null) return null;
        if (!mayHoldEarlier(mail) && mail.signatureText == null && MailChain.onlySignature(mail.ownText, mail.fromName)) {
            return "";
        }
        return mail.ownText;
    }

    /**
     * Whether a mail's row words may still hold an earlier mail (MailChain.preview cuts where one starts): yes for
     * Gmail's first words, a body stored before round 9, a mail kept whole or INTERLEAVED; no for the own words of a
     * mail the cleaner split (SPLIT, NONE), where "Zoals ik op 12 december schreef, …" is the writer's own sentence.
     */
    static boolean mayHoldEarlier(InboxMessageEntity mail) {
        return mail.ownText == null || !(MailChain.State.SPLIT.name().equals(mail.chainState)
                || MailChain.State.NONE.name().equals(mail.chainState));
    }

    /** keep: the mail is ours, its greeting stays (UX round, be-contract.md 13.6; MailChain.preview). */
    private static Words words(String ownText, String source, String subject, Supplier<List<String>> files,
                               boolean cutEarlier, boolean keep) {
        String text = MailChain.preview(source, cutEarlier, keep);
        if (!text.isEmpty()) {
            boolean longText = (ownText != null ? ownText : source == null ? "" : source).length() > LONG_TEXT;
            return new Words(text, longText ? KIND_LONG : "TEXT");
        }
        List<String> names = files.get();
        if (!names.isEmpty()) {
            String first = names.get(0) + (names.size() > 1 ? " +" + (names.size() - 1) : "");
            return new Words(MailChain.clip(ThreadStore.oneLine(first), MailChain.PREVIEW_CHARS), "FILES");
        }
        String bare = MailWords.bare(subject);
        if (!bare.isEmpty() && !ThreadStore.NO_SUBJECT.equals(bare)) {
            return new Words(MailChain.clip(ThreadStore.oneLine(bare), MailChain.PREVIEW_CHARS), "SUBJECT");
        }
        return new Words("", "EMPTY");
    }

    /** The names of a mail's real files (not the pictures inside its text), in the order they came. */
    static List<String> fileNames(Long messageId) {
        if (messageId == null) return List.of();
        List<String> names = new ArrayList<>();
        for (InboxAttachmentEntity file : InboxAttachmentEntity.<InboxAttachmentEntity>list(
                "messageId = ?1 and inlinePart = false order by id", messageId)) names.add(file.fileName);
        return names;
    }

    /* ================================================================== the server's own readers (C8) */

    /**
     * What Claude reads and translates of a mail (InboxAi, InboxAnalysis): its own words; when those are under 40
     * characters and it forwards a mail, the forwarded mail too; a mail the cleaner has not seen: its body text; else
     * Gmail's first words. Never more than before round 9.
     */
    static String readable(InboxMessageEntity mail) {
        if (mail.ownText != null) {
            String own = mail.ownText.strip();
            if (own.length() < SHORT_NOTE && MailChain.State.SPLIT.name().equals(mail.chainState)) {
                List<CleanStore.StoredPart> parts = CleanStore.parts(mail.chainJson);
                if (!parts.isEmpty() && MailChain.Kind.FORWARD.name().equals(parts.get(0).k()) && parts.get(0).t() != null) {
                    String joined = own.isEmpty() ? parts.get(0).t() : own + "\n\n" + parts.get(0).t();
                    if (!joined.isBlank()) return joined;
                }
            }
            if (!own.isEmpty()) return mail.ownText;
        }
        if (mail.bodyText != null && !mail.bodyText.isBlank()) return mail.bodyText;
        return mail.snippet;
    }

    /**
     * What the signature finds read ("Lijkt op", telephone, VAT: InboxService.insight, InboxAnalysis): the own words and
     * the signature; a mail the cleaner has not seen: its body text.
     */
    static String withSignature(InboxMessageEntity mail) {
        if (mail.ownText == null) return mail.bodyText;
        if (mail.signatureText == null || mail.signatureText.isBlank()) return mail.ownText;
        return mail.ownText + "\n" + mail.signatureText;
    }

    /** Lower case, for comparing an address. */
    static String lower(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }
}
