package be.enrosed.inbox;

import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static be.enrosed.inbox.CrmDtos.Note;
import static be.enrosed.inbox.CrmDtos.NoteInput;

/**
 * Internal notes: what staff write down about a party or inside a conversation (a note, a call, a visit). Never
 * sent. Everyone on the team reads them; only the writer changes or removes one. A note made in a conversation
 * belongs to that conversation and to its party of that moment.
 */
@ApplicationScoped
public class InboxNotes {
    private static final int MAX_BODY = 10_000;
    private static final Set<String> KINDS = Set.of(InboxNoteEntity.NOTE, InboxNoteEntity.CALL, InboxNoteEntity.MEETING);

    @Inject InboxService inbox;
    @Inject InboxDirectory directory;
    @Inject AdminIdentityProvider names;

    /** The notes inside one conversation, oldest first; the caller has checked that the conversation is visible. */
    List<Note> ofThread(long threadId, String me) {
        return InboxNoteEntity.<InboxNoteEntity>list("threadId = ?1 order by createdAt, id", threadId).stream()
                .map(row -> dto(row, me)).toList();
    }

    /**
     * A party's notes before a moment, newest first: the ones written on the party and the ones written in its
     * conversations (threadIds: the party's conversations the caller may see).
     */
    List<InboxNoteEntity> ofParty(String type, long id, List<Long> threadIds, Instant before, int limit) {
        List<InboxNoteEntity> rows = new ArrayList<>(InboxNoteEntity.<InboxNoteEntity>find(
                "partyType = ?1 and partyId = ?2 and createdAt < ?3 order by createdAt desc, id desc", type, id, before)
                .page(0, limit).list());
        if (!threadIds.isEmpty()) {
            Set<Long> known = new java.util.HashSet<>();
            for (InboxNoteEntity row : rows) known.add(row.id);
            for (InboxNoteEntity row : InboxNoteEntity.<InboxNoteEntity>find(
                    "threadId in ?1 and createdAt < ?2 order by createdAt desc, id desc", threadIds, before).page(0, limit).list()) {
                if (known.add(row.id)) rows.add(row);
            }
            rows.sort(java.util.Comparator.comparing((InboxNoteEntity row) -> row.createdAt).reversed());
        }
        return rows.size() > limit ? rows.subList(0, limit) : rows;
    }

    @Transactional
    public Note create(NoteInput input) {
        String me = inbox.me();
        if (input == null) throw new BusinessRuleException("Schrijf eerst de notitie.");
        InboxNoteEntity row = new InboxNoteEntity();
        row.body = body(input.body());
        row.kind = kind(input.kind());
        if (input.threadId() != null) {
            InboxThreadEntity thread = inbox.visibleThread(input.threadId(), me);
            row.threadId = thread.id;
            row.partyType = thread.partyType;
            row.partyId = thread.partyId;
        }
        if (input.partyType() != null && !input.partyType().isBlank()) {
            String type = InboxService.partyType(input.partyType());
            if (input.partyId() == null || directory.party(type, input.partyId()) == null) {
                throw new BusinessRuleException("Deze relatie bestaat niet meer.");
            }
            row.partyType = type;
            row.partyId = input.partyId();
        }
        if (row.threadId == null && row.partyId == null) {
            throw new BusinessRuleException("Een notitie hoort bij een relatie of bij een gesprek.");
        }
        row.createdBy = me;
        row.createdAt = Instant.now();
        row.persist();
        return dto(row, me);
    }

    @Transactional
    public Note update(long id, NoteInput input) {
        String me = inbox.me();
        InboxNoteEntity row = mine(id, me);
        if (input != null && input.body() != null) row.body = body(input.body());
        if (input != null && input.kind() != null) row.kind = kind(input.kind());
        row.updatedAt = Instant.now();
        return dto(row, me);
    }

    @Transactional
    public void delete(long id) {
        mine(id, inbox.me()).delete();
    }

    private InboxNoteEntity mine(long id, String me) {
        InboxNoteEntity row = InboxNoteEntity.findById(id);
        if (row == null) throw new NotFoundException("Notitie", id);
        if (!row.createdBy.equals(me)) throw new BusinessRuleException("Alleen wie de notitie schreef, kan ze wijzigen.");
        return row;
    }

    Note dto(InboxNoteEntity row, String me) {
        InboxDtos.Party party = null;
        if (row.partyType != null && row.partyId != null) {
            InboxDirectory.Party found = directory.party(row.partyType, row.partyId);
            if (found != null) party = new InboxDtos.Party(found.type(), found.id(), found.name());
        }
        return new Note(row.id, party, row.threadId, row.kind, row.body, names.displayNameFor(row.createdBy), row.createdAt,
                row.updatedAt, row.createdBy.equals(me));
    }

    private static String body(String value) {
        String text = value == null ? "" : ThreadStore.safe(value).strip();
        if (text.isEmpty()) throw new BusinessRuleException("Schrijf eerst de notitie.");
        if (text.length() > MAX_BODY) throw new BusinessRuleException("Een notitie mag hoogstens 10.000 tekens lang zijn.");
        return text;
    }

    private static String kind(String value) {
        String kind = value == null || value.isBlank() ? InboxNoteEntity.NOTE : value.strip().toUpperCase(java.util.Locale.ROOT);
        if (!KINDS.contains(kind)) throw new BusinessRuleException("Onbekend soort notitie.");
        return kind;
    }
}
