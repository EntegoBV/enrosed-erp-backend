package be.enrosed.contact;

import be.enrosed.inbox.InboxDirectory;
import be.enrosed.inbox.InboxPartyChanges;
import be.enrosed.inbox.ThreadStore;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.audit.ActivityChangeDto;
import be.enrosed.shared.audit.ActivityChangeSet;
import be.enrosed.shared.audit.ActivityLogService;
import be.enrosed.shared.security.CurrentActor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import static be.enrosed.contact.BusinessContactDtos.Contact;
import static be.enrosed.contact.BusinessContactDtos.ContactInput;

/**
 * The ERP's contacts: who the company deals with that is no customer, supplier or prospect (the accountant, a carrier,
 * a bank, a customs agent). Emre, 2026-12-07: "Email boekhouder enzo moet ik ook kunnen toevoegen en ook op mijn erp
 * systeem die emails". A plain list; only the name is required.
 *
 * The mail app reads the list as a fourth kind of relation (InboxDirectory, "CONTACT"), so mail from a contact's
 * addresses is one chat under its name. Every change is therefore told to the mail app in the same transaction
 * (InboxPartyChanges): the address book reads again at once and the mail that is already there follows. One address
 * belongs to one contact; an address a customer or supplier also has stays theirs (the address book's own order).
 */
@ApplicationScoped
public class BusinessContactService {
    public static final String ACTIVITY_ENTITY = "CONTACT";
    private static final int NAME_LENGTH = 200;
    private static final int PERSON_LENGTH = 160;
    private static final int ROLE_LENGTH = 40;
    private static final int PHONE_LENGTH = 80;
    private static final int EMAIL_LENGTH = 1_000;
    private static final int NOTES_LENGTH = 10_000;
    private static final Pattern LANGUAGE = Pattern.compile("^[a-z]{2}$");

    @Inject InboxPartyChanges mail;
    @Inject CurrentActor actor;
    @Inject Instance<ActivityLogService> activity;

    /** What a form sent, cleaned and checked; addresses: the ones in email, one by one. */
    private record Values(String name, String person, String role, String email, String phone, String language,
                          String notes, List<String> addresses) {}

    /** Every contact by name; q narrows on the name, the person, the role and the addresses. */
    @Transactional
    public List<Contact> list(String q) {
        String needle = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        List<BusinessContactEntity> rows = new ArrayList<>(BusinessContactEntity.<BusinessContactEntity>listAll());
        rows.sort(Comparator.comparing((BusinessContactEntity row) -> row.name, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(row -> row.id));
        List<Contact> found = new ArrayList<>();
        for (BusinessContactEntity row : rows) {
            if (needle.isEmpty() || contains(row.name, needle) || contains(row.person, needle) || contains(row.role, needle)
                    || contains(row.email, needle)) {
                found.add(dto(row));
            }
        }
        return found;
    }

    @Transactional
    public Contact get(long id) {
        return dto(required(id));
    }

    @Transactional
    public Contact create(ContactInput input) {
        Values values = values(input);
        refuseSharedAddress(values.addresses(), null);
        Instant now = Instant.now();
        BusinessContactEntity row = new BusinessContactEntity();
        apply(row, values);
        row.createdBy = actor.current().username();
        row.createdAt = now;
        row.updatedAt = now;
        row.persistAndFlush();
        mail.saved(InboxDirectory.CONTACT, row.id, values.addresses());
        record(ActivityLogService.ACTION_CREATED, row.id, row.name, "Contact toegevoegd", List.of());
        return dto(row);
    }

    /** Replaces the whole contact by what the form sent; a save that changes nothing stores and tells nothing. */
    @Transactional
    public Contact update(long id, ContactInput input) {
        BusinessContactEntity row = required(id);
        Values values = values(input);
        /* What the Logboek keeps of the change: the person, the addresses, the telephone and the note without their words. */
        List<ActivityChangeDto> changes = ActivityChangeSet.create()
                .add("name", "Naam", row.name, values.name())
                .privateValue("person", "Persoon", row.person, values.person())
                .add("role", "Rol", row.role, values.role())
                .privateValue("email", "E-mail", row.email, values.email())
                .privateValue("phone", "Telefoon", row.phone, values.phone())
                .add("language", "Taal", row.language, values.language())
                .privateValue("notes", "Notitie", row.notes, values.notes())
                .build();
        if (changes.isEmpty()) return dto(row);
        /* Mail is looked up again only when the addresses changed; one that left matters as much as one that came. */
        Set<String> moved = new LinkedHashSet<>();
        if (!Objects.equals(row.email, values.email())) {
            refuseSharedAddress(values.addresses(), id);
            moved.addAll(InboxDirectory.addresses(row.email));
            moved.addAll(values.addresses());
        }
        apply(row, values);
        row.updatedAt = Instant.now();
        BusinessContactEntity.flush();
        mail.saved(InboxDirectory.CONTACT, id, moved);
        record(ActivityLogService.ACTION_UPDATED, id, row.name, "Contact bijgewerkt", changes);
        return dto(row);
    }

    /** The contact goes; its mail stays and stands under the sender's address again. */
    @Transactional
    public void delete(long id) {
        BusinessContactEntity row = required(id);
        String name = row.name;
        row.delete();
        BusinessContactEntity.flush();
        mail.removed(InboxDirectory.CONTACT, id);
        record(ActivityLogService.ACTION_DELETED, id, name, "Contact verwijderd", List.of());
    }

    private static BusinessContactEntity required(long id) {
        BusinessContactEntity row = BusinessContactEntity.findById(id);
        if (row == null) throw new NotFoundException("Contact", id);
        return row;
    }

    private static void apply(BusinessContactEntity row, Values values) {
        row.name = values.name();
        row.person = values.person();
        row.role = values.role();
        row.email = values.email();
        row.phone = values.phone();
        row.language = values.language();
        row.notes = values.notes();
    }

    private static Values values(ContactInput input) {
        String name = input == null ? null : line(input.name());
        if (name == null) throw new BusinessRuleException("Geef het contact een naam.");
        if (name.length() > NAME_LENGTH) throw new BusinessRuleException("De naam mag hoogstens 200 tekens lang zijn.");
        String person = line(input.person());
        if (person != null && person.length() > PERSON_LENGTH) {
            throw new BusinessRuleException("De naam van de persoon mag hoogstens 160 tekens lang zijn.");
        }
        String role = line(input.role());
        if (role != null && role.length() > ROLE_LENGTH) throw new BusinessRuleException("De rol mag hoogstens 40 tekens lang zijn.");
        String phone = line(input.phone());
        if (phone != null && phone.length() > PHONE_LENGTH) {
            throw new BusinessRuleException("Het telefoonnummer mag hoogstens 80 tekens lang zijn.");
        }
        String language = line(input.language());
        if (language != null) {
            language = language.toLowerCase(Locale.ROOT);
            if (!LANGUAGE.matcher(language).matches()) throw new BusinessRuleException("Geef de taal als twee letters, bijvoorbeeld nl.");
        }
        String notes = input.notes() == null || input.notes().isBlank() ? null
                : ThreadStore.safe(input.notes()).replace("\r\n", "\n").strip();
        if (notes != null && notes.length() > NOTES_LENGTH) {
            throw new BusinessRuleException("De notitie mag hoogstens 10.000 tekens lang zijn.");
        }
        List<String> addresses = addresses(input.email());
        String email = addresses.isEmpty() ? null : String.join(", ", addresses);
        if (email != null && email.length() > EMAIL_LENGTH) throw new BusinessRuleException("Dat zijn te veel adressen voor één contact.");
        return new Values(name, person, role, email, phone, language, notes, addresses);
    }

    /** The addresses of the e-mail field, each one checked by the rule the mail app's address book reads them with. */
    private static List<String> addresses(String field) {
        List<String> addresses = new ArrayList<>();
        if (field == null || field.isBlank()) return addresses;
        /* Longer than any list of addresses someone types; the address book would read only its start. */
        if (field.length() > 2 * EMAIL_LENGTH) throw new BusinessRuleException("Dat zijn te veel adressen voor één contact.");
        for (String piece : InboxDirectory.pieces(ThreadStore.safe(field))) {
            String address = InboxDirectory.address(piece);
            if (address == null) {
                throw new BusinessRuleException("\"" + (piece.length() > 60 ? piece.substring(0, 60) : piece) + "\" is geen e-mailadres.");
            }
            if (!addresses.contains(address)) addresses.add(address);
        }
        return addresses;
    }

    /** One address, one contact: mail from it can stand in one chat only. */
    private static void refuseSharedAddress(List<String> addresses, Long ownId) {
        if (addresses.isEmpty()) return;
        for (BusinessContactEntity other : BusinessContactEntity.<BusinessContactEntity>listAll()) {
            if (other.id.equals(ownId)) continue;
            for (String taken : InboxDirectory.addresses(other.email)) {
                if (addresses.contains(taken)) throw new BusinessRuleException(taken + " staat al bij contact " + other.name + ".");
            }
        }
    }

    /** The authenticated staff member is named by ActivityLogService itself, never taken from the request. */
    private void record(String action, long id, String name, String summary, List<ActivityChangeDto> changes) {
        if (activity == null || !activity.isResolvable()) return;
        activity.get().record(action, ACTIVITY_ENTITY, String.valueOf(id), name, summary, changes);
    }

    private static Contact dto(BusinessContactEntity row) {
        return new Contact(row.id, row.name, row.person, row.role, row.email, row.phone, row.language, row.notes,
                row.createdAt, row.updatedAt);
    }

    /** A one-line field as it is stored: no line breaks, no doubled or outer spaces; null when nothing is left. */
    private static String line(String value) {
        if (value == null) return null;
        String line = ThreadStore.safe(value).replaceAll("\\s+", " ").strip();
        return line.isEmpty() ? null : line;
    }

    private static boolean contains(String value, String needle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
    }
}
