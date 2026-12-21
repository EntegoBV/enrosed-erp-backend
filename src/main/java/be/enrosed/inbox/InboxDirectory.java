package be.enrosed.inbox;

import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionSynchronizationRegistry;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Who is who: every customer, website login, supplier, contact and prospect address, plus the links staff asked to
 * remember. Read with plain SQL over the other packages' tables (portable between H2 and PostgreSQL), kept for a
 * minute and dropped at once when the inbox itself writes a link or the ERP changes a contact. Names are always read
 * from here, never stored on a thread.
 */
@ApplicationScoped
public class InboxDirectory {
    public static final String CUSTOMER = "CUSTOMER";
    public static final String SUPPLIER = "SUPPLIER";
    public static final String PROSPECT = "PROSPECT";
    /** Someone who is no customer, supplier or prospect (the accountant, a carrier): table business_contact. */
    public static final String CONTACT = "CONTACT";
    private static final long TTL_MILLIS = 60_000;
    /** Marks a transaction that already waits to forget the snapshot when it ends. */
    private static final String FORGET_PENDING = InboxDirectory.class.getName() + ".forget";
    private static final Pattern SEPARATORS = Pattern.compile("[;,\\s]+");
    private static final Pattern ADDRESS = Pattern.compile("^[^@\\s<>\"]+@[^@\\s<>\"]+\\.[^@\\s<>\"]+$");

    /** Mail providers anyone can have an address at: a domain match there would link strangers. */
    private static final Set<String> PUBLIC_DOMAINS = Set.of("gmail.com", "googlemail.com", "msn.com", "icloud.com",
            "me.com", "mac.com", "aol.com", "web.de", "t-online.de", "proton.me", "protonmail.com", "pm.me", "telenet.be",
            "skynet.be", "proximus.be", "scarlet.be", "ziggo.nl", "kpnmail.nl", "hetnet.nl", "home.nl", "planet.nl",
            "xs4all.nl", "orange.fr", "wanadoo.fr", "free.fr", "sfr.fr", "laposte.net", "libero.it", "virgilio.it",
            "tiscali.it", "alice.it", "freenet.de", "arcor.de", "mail.com", "mail.ru", "yandex.com", "yandex.ru",
            "zoho.com", "qq.com", "163.com", "126.com", "naver.com", "seznam.cz", "wp.pl", "o2.pl", "onet.pl",
            "bluewin.ch", "gmx.net", "outlook.com", "hotmail.com", "live.com", "yahoo.com");
    private static final List<String> PUBLIC_PREFIXES = List.of("hotmail.", "outlook.", "live.", "yahoo.", "gmx.",
            "ymail.", "windowslive.", "rocketmail.");

    public record PartyKey(String type, long id) {}

    public record Party(String type, long id, String name, String email, String meta, String contact) {
        public PartyKey key() {
            return new PartyKey(type, id);
        }
    }

    /** A lookup hit and how it was found (ADDRESS or DOMAIN). */
    public record Match(PartyKey party, String source) {}

    /**
     * What the CRM screens show of a party beside its name: the customer's status code (or the prospect's), a
     * telephone, since when we know them, their language, a website and the ERP's country code.
     */
    public record Extra(String status, String phone, java.time.LocalDate since, String language, String website,
                        String countryCode) {}

    /** A party found by resemblance, and why: ADDRESS, COMPANY, CONTACT, NAME, DOMAIN or SIGNATURE. */
    public record Hit(Party party, String reason) {}

    /** A party's name and contact person without case, accents, legal forms and punctuation, for comparing. */
    private record Norm(PartyKey key, String name, String contact) {}

    private record Snapshot(long loadedAt, Map<PartyKey, Party> parties, List<Party> ordered,
                            Map<String, PartyKey> byAddress, Map<String, PartyKey> byDomain, String fingerprint,
                            Map<PartyKey, Extra> extras, List<Norm> norms, Map<PartyKey, List<String>> addresses,
                            Set<PartyKey> ownReached, Set<String> ambiguousAddresses) {}

    private final EntityManager em;
    private final TransactionSynchronizationRegistry transactions;
    /* Notices 2026-12-18: our own addresses and domains (ThreadStore.own()) never point to a relation. */
    private final InboxConfig config;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
    private final Object lock = new Object();
    private volatile Snapshot snapshot;
    /** Counts the times the snapshot was dropped or replaced: a read that began before the last one keeps nothing. */
    private volatile long changes;

    public InboxDirectory(EntityManager em, TransactionSynchronizationRegistry transactions, InboxConfig config,
                          com.fasterxml.jackson.databind.ObjectMapper json) {
        this.em = em;
        this.transactions = transactions;
        this.config = config;
        this.json = json;
    }

    /**
     * Drops what was read; the next question reads again. Asked inside a transaction that is still writing, it drops
     * once more when that transaction is over: whoever read in between would otherwise keep the picture of before
     * the change for a minute.
     */
    public void invalidate() {
        forget();
        forgetAfterTransaction();
    }

    /**
     * Reads again now, inside the caller's transaction, so what that transaction just wrote (and flushed) counts for
     * the lookups it still does; dropped once more when the transaction is over, whichever way it ends.
     */
    public void refresh() {
        long mine = forget();
        Snapshot loaded = read();
        synchronized (lock) {
            /* Dropped again meanwhile: that change is newer than this reading, so the next question reads again.
               Otherwise this reading is kept, and one that someone outside this transaction began meanwhile is
               not kept over it. */
            if (changes == mine) {
                changes++;
                snapshot = loaded;
            }
        }
        forgetAfterTransaction();
    }

    /** Drops the snapshot; answers the count of changes it left behind. */
    private long forget() {
        synchronized (lock) {
            snapshot = null;
            return ++changes;
        }
    }

    private Snapshot read() {
        return QuarkusTransaction.isActive() ? load() : QuarkusTransaction.requiringNew().call(this::load);
    }

    private void forgetAfterTransaction() {
        try {
            if (transactions.getTransactionStatus() != Status.STATUS_ACTIVE || transactions.getResource(FORGET_PENDING) != null) return;
            transactions.registerInterposedSynchronization(new Synchronization() {
                @Override public void beforeCompletion() {}
                @Override public void afterCompletion(int ignored) { forget(); }
            });
            transactions.putResource(FORGET_PENDING, Boolean.TRUE);
        } catch (RuntimeException ending) {
            /* A transaction that is already on its way out takes no new listener; the minute's limit covers it. */
        }
    }

    /** Every customer, supplier, contact and prospect, in the order they were read (customers first). */
    public List<Party> all() {
        return current().ordered();
    }

    /**
     * Every address a party is known by, lower case: the ones in its own record (a customer's website logins too,
     * Party.email first), then the ones staff asked to remember for it.
     */
    public List<String> addressesOf(PartyKey key) {
        return key == null ? List.of() : current().addresses().getOrDefault(key, List.of());
    }

    /**
     * Notices 2026-12-18: whether one of our own addresses or domains (a mailbox, its aliases, anything at an own
     * domain) stands on this party, in its record, a website login, a remembered address or a remembered domain: before
     * the fix such an address led to it (the test customer with emre@enrosed.com). Only rows linked to such a party
     * can have been linked through us; the one-time re-judge (InboxOwnNotices) looks at those only.
     */
    public boolean reachedByOwn(PartyKey key) {
        return key != null && current().ownReached().contains(key);
    }

    public Extra extra(PartyKey key) {
        return key == null ? null : current().extras().get(key);
    }

    private static final Set<String> LEGAL_FORMS = Set.of("bv", "bvba", "nv", "vof", "cv", "sa", "sas", "sarl", "sprl", "srl",
            "eurl", "gmbh", "ag", "kg", "ug", "ohg", "ltd", "limited", "llc", "inc", "plc", "sl", "slu", "lda", "spzoo", "sp",
            "zoo", "aps", "ab", "oy", "the", "and", "en", "et", "und", "co", "company", "comm");

    /** A name without case, accents, legal forms, one-letter words and punctuation: "Bloemen Janssens bv" is "bloemenjanssens". */
    public static String compact(String value) {
        if (value == null || value.isBlank()) return "";
        String bounded = value.length() > 2_000 ? value.substring(0, 2_000) : value;
        String folded = java.text.Normalizer.normalize(bounded, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder();
        for (String token : folded.split("[^\\p{L}\\p{N}]+")) {
            if (token.length() < 2 || LEGAL_FORMS.contains(token)) continue;
            out.append(token);
        }
        return out.toString();
    }

    /** The part of a domain a company chose: "mail.bloemen-janssens.co.uk" gives "bloemen-janssens". */
    public static String domainLabel(String domain) {
        if (domain == null) return null;
        String[] parts = domain.toLowerCase(Locale.ROOT).split("\\.");
        if (parts.length < 2) return null;
        int last = parts.length - 2;
        if (last >= 1 && Set.of("co", "com", "org", "net", "ac", "gov").contains(parts[last])) last--;
        return parts[last];
    }

    /**
     * Parties an unknown sender resembles, best first: the very address (a conversation someone unlinked by hand),
     * an address at the same company domain (several parties share it, so no link was made), the same contact person,
     * the same name, a company domain that reads like the name, or the name standing in the sender's signature. A
     * proposal for the screen, never a link.
     */
    public List<Hit> similar(String displayName, String email, String signature, int limit) {
        String name = displayName == null || displayName.contains("@") ? "" : compact(displayName);
        String domain = domainOf(email);
        String label = domain == null || isPublicDomain(domain) ? "" : compact(domainLabel(domain));
        String tail = signature == null ? "" : compact(signature.length() > 700 ? signature.substring(signature.length() - 700) : signature);
        record Ranked(Party party, String reason, int rank) {}
        List<Ranked> found = new ArrayList<>();
        Snapshot current = current();
        Set<PartyKey> taken = new HashSet<>();
        String address = email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
        PartyKey exact = current.byAddress().get(address);
        if (exact != null && current.parties().get(exact) != null && taken.add(exact)) {
            found.add(new Ranked(current.parties().get(exact), "ADDRESS", -2));
        }
        if (domain != null && !isPublicDomain(domain)) {
            for (Map.Entry<String, PartyKey> entry : current.byAddress().entrySet()) {
                if (!domain.equals(domainOf(entry.getKey())) || current.parties().get(entry.getValue()) == null) continue;
                if (taken.add(entry.getValue())) found.add(new Ranked(current.parties().get(entry.getValue()), "COMPANY", -1));
            }
        }
        for (Norm norm : current.norms()) {
            if (taken.contains(norm.key())) continue;
            String reason = null;
            int rank = 9;
            if (name.length() >= 5 && name.equals(norm.contact())) {
                reason = "CONTACT";
                rank = 0;
            } else if (name.length() >= 5 && !norm.name().isEmpty() && (name.equals(norm.name())
                    || (norm.name().length() >= 6 && name.contains(norm.name())) || (name.length() >= 6 && norm.name().contains(name)))) {
                reason = "NAME";
                rank = 1;
            } else if (label.length() >= 5 && norm.name().length() >= 5 && (norm.name().contains(label) || label.contains(norm.name()))) {
                reason = "DOMAIN";
                rank = 2;
            } else if (norm.name().length() >= 7 && tail.contains(norm.name())) {
                reason = "SIGNATURE";
                rank = 3;
            }
            Party party = reason == null ? null : current.parties().get(norm.key());
            if (party != null) found.add(new Ranked(party, reason, rank));
        }
        List<String> types = List.of(CUSTOMER, PROSPECT, SUPPLIER, CONTACT);
        found.sort(java.util.Comparator.<Ranked>comparingInt(Ranked::rank)
                .thenComparingInt(hit -> types.indexOf(hit.party().type()))
                .thenComparing(hit -> hit.party().name(), String.CASE_INSENSITIVE_ORDER));
        return found.stream().limit(Math.max(0, limit)).map(hit -> new Hit(hit.party(), hit.reason())).toList();
    }

    /** Changes when a party appears or goes, or an address or domain points elsewhere (within the cache minute). */
    public String fingerprint() {
        return current().fingerprint();
    }

    public Party party(String type, Long id) {
        if (type == null || id == null) return null;
        return current().parties().get(new PartyKey(type, id));
    }

    /** The party behind one address: exact address first, then a company domain owned by exactly one party. */
    public Match lookup(String email) {
        if (email == null) return null;
        String address = email.strip().toLowerCase(Locale.ROOT);
        Snapshot current = current();
        PartyKey exact = current.byAddress().get(address);
        if (exact != null) return new Match(exact, InboxThreadEntity.LINK_ADDRESS);
        return null;
    }

    /** A single exact, external address. A domain or a tie between two parties cannot pick document values. */
    Party uniqueRecipient(String email) {
        String address = address(email);
        if (address == null) return null;
        Snapshot data = current();
        PartyKey key = data.byAddress().get(address);
        return key == null || data.ambiguousAddresses().contains(address) ? null : data.parties().get(key);
    }

    public Match lookupDomain(String email) {
        String domain = domainOf(email);
        if (domain == null || isPublicDomain(domain)) return null;
        PartyKey owner = current().byDomain().get(domain);
        return owner == null ? null : new Match(owner, InboxThreadEntity.LINK_DOMAIN);
    }

    /** Up to limit parties whose name, contact or one of their addresses contains the text; customers first. */
    public List<Party> search(String text, int limit) {
        String needle = text == null ? "" : text.strip().toLowerCase(Locale.ROOT);
        List<Party> found = new ArrayList<>();
        if (needle.length() < 2) return found;
        Snapshot current = current();
        for (Party party : current.ordered()) {
            if (contains(party.name(), needle) || contains(party.contact(), needle)
                    || anyContains(current.addresses().get(party.key()), needle)) {
                found.add(party);
                if (found.size() >= limit) break;
            }
        }
        return found;
    }

    /** The parties whose name contains the text, for the thread search (unbounded, keys only). */
    public List<PartyKey> namesContaining(String text) {
        String needle = text == null ? "" : text.strip().toLowerCase(Locale.ROOT);
        List<PartyKey> keys = new ArrayList<>();
        if (needle.isEmpty()) return keys;
        for (Party party : current().ordered()) if (contains(party.name(), needle)) keys.add(party.key());
        return keys;
    }

    /** Customers with an address, in id order, with their language: the example mailbox writes as them. */
    public List<Party> customersWithAddress() {
        return current().ordered().stream()
                .filter(party -> CUSTOMER.equals(party.type()) && party.email() != null).toList();
    }

    public List<Party> withAddress(String type) {
        return current().ordered().stream().filter(party -> type.equals(party.type()) && party.email() != null).toList();
    }

    private static boolean contains(String value, String needle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static boolean anyContains(List<String> values, String needle) {
        if (values == null) return false;
        for (String value : values) if (value.contains(needle)) return true;
        return false;
    }

    public static String domainOf(String email) {
        if (email == null) return null;
        int at = email.lastIndexOf('@');
        if (at < 0 || at == email.length() - 1) return null;
        return email.substring(at + 1).strip().toLowerCase(Locale.ROOT);
    }

    public static boolean isPublicDomain(String domain) {
        if (domain == null) return true;
        String value = domain.toLowerCase(Locale.ROOT);
        if (PUBLIC_DOMAINS.contains(value)) return true;
        for (String prefix : PUBLIC_PREFIXES) if (value.startsWith(prefix)) return true;
        return false;
    }

    /** Every address in a free-text field ("a@b.be; c@d.be"), lower case. */
    public static List<String> addresses(String field) {
        List<String> found = new ArrayList<>();
        for (String piece : pieces(field)) {
            String address = address(piece);
            if (address != null && !found.contains(address)) found.add(address);
        }
        return found;
    }

    /** Such a field in the pieces it is read by, as they were typed: a form checks them one by one with address(). */
    public static List<String> pieces(String field) {
        List<String> pieces = new ArrayList<>();
        if (field == null || field.isBlank()) return pieces;
        String bounded = field.length() > 5_000 ? field.substring(0, 5_000) : field;
        for (String piece : SEPARATORS.split(bounded.strip())) if (!piece.isEmpty()) pieces.add(piece);
        return pieces;
    }

    /** One piece as the address it is (lower case, without <> or mailto:), or null when it is no address. */
    public static String address(String piece) {
        if (piece == null || piece.length() > 254) return null;
        String candidate = piece.strip().toLowerCase(Locale.ROOT);
        if (candidate.startsWith("<") && candidate.endsWith(">")) candidate = candidate.substring(1, candidate.length() - 1);
        if (candidate.startsWith("mailto:")) candidate = candidate.substring(7);
        return ADDRESS.matcher(candidate).matches() ? candidate : null;
    }

    private Snapshot current() {
        /* Read before the snapshot: a change that lands in between is then seen below, never missed. */
        long seen = changes;
        Snapshot cached = snapshot;
        if (cached != null && System.currentTimeMillis() - cached.loadedAt() < TTL_MILLIS) return cached;
        Snapshot loaded = read();
        synchronized (lock) {
            /* Dropped or replaced while this was being read: answer what was read, keep what is newer. */
            if (changes == seen) snapshot = loaded;
        }
        return loaded;
    }

    @SuppressWarnings("unchecked")
    private Snapshot load() {
        Map<PartyKey, Party> parties = new LinkedHashMap<>();
        /* Address to party per source, so the priority (remembered links, customers, suppliers, contacts, prospects)
           is applied once at the end. */
        Map<String, PartyKey> customerAddresses = new HashMap<>();
        Map<String, PartyKey> supplierAddresses = new HashMap<>();
        Map<String, PartyKey> contactAddresses = new HashMap<>();
        Map<String, PartyKey> prospectAddresses = new HashMap<>();
        Map<PartyKey, Extra> extras = new HashMap<>();
        /* Every address of a party, its own first: a search by a second address finds it too. */
        Map<PartyKey, Set<String>> known = new HashMap<>();

        for (Object[] row : (List<Object[]>) em.createNativeQuery(
                "select id, company, contact, email, city, countryCode, crm_status, phone, createdAt, language from customer order by id")
                .getResultList()) {
            long id = ((Number) row[0]).longValue();
            List<String> mails = addresses((String) row[3]);
            PartyKey key = new PartyKey(CUSTOMER, id);
            parties.put(key, new Party(CUSTOMER, id, nameOr((String) row[1], "Klant " + id),
                    mails.isEmpty() ? null : mails.get(0), meta((String) row[4], (String) row[5]), (String) row[2]));
            for (String mail : mails) customerAddresses.putIfAbsent(mail, key);
            known.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).addAll(mails);
            extras.put(key, new Extra(blankToNull((String) row[6]), blankToNull((String) row[7]), date(row[8]),
                    blankToNull((String) row[9]), null, blankToNull((String) row[5])));
        }
        for (Object[] row : (List<Object[]>) em.createNativeQuery(
                "select customer_id, email from customer_account").getResultList()) {
            if (row[0] == null) continue;
            PartyKey key = new PartyKey(CUSTOMER, ((Number) row[0]).longValue());
            if (!parties.containsKey(key)) continue;
            List<String> mails = addresses((String) row[1]);
            for (String mail : mails) customerAddresses.putIfAbsent(mail, key);
            known.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).addAll(mails);
        }
        for (Object[] row : (List<Object[]>) em.createNativeQuery(
                "select id, name, contact, email, city, country, phone from supplier order by id").getResultList()) {
            long id = ((Number) row[0]).longValue();
            List<String> mails = addresses((String) row[3]);
            PartyKey key = new PartyKey(SUPPLIER, id);
            parties.put(key, new Party(SUPPLIER, id, nameOr((String) row[1], "Leverancier " + id),
                    mails.isEmpty() ? null : mails.get(0), meta((String) row[4], (String) row[5]), (String) row[2]));
            for (String mail : mails) supplierAddresses.putIfAbsent(mail, key);
            known.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).addAll(mails);
            extras.put(key, new Extra(null, blankToNull((String) row[6]), null, null, null, null));
        }
        /* The ERP's contacts (the accountant, a carrier): the role stands where the others have their place. Read
           before the prospects, so a search that fills up shows someone the team added before a lead. */
        for (Object[] row : (List<Object[]>) em.createNativeQuery(
                "select id, name, person, email, role, phone, language, created_at from business_contact order by id")
                .getResultList()) {
            long id = ((Number) row[0]).longValue();
            List<String> mails = addresses((String) row[3]);
            PartyKey key = new PartyKey(CONTACT, id);
            parties.put(key, new Party(CONTACT, id, nameOr((String) row[1], "Contact " + id),
                    mails.isEmpty() ? null : mails.get(0), blankToNull((String) row[4]), (String) row[2]));
            for (String mail : mails) contactAddresses.putIfAbsent(mail, key);
            known.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).addAll(mails);
            extras.put(key, new Extra(null, blankToNull((String) row[5]), date(row[7]), blankToNull((String) row[6]),
                    null, null));
        }
        for (Object[] row : (List<Object[]>) em.createNativeQuery(
                "select id, business_name, email, country_code, status, created_at, language, website from prospect order by id")
                .getResultList()) {
            long id = ((Number) row[0]).longValue();
            List<String> mails = addresses((String) row[2]);
            PartyKey key = new PartyKey(PROSPECT, id);
            parties.put(key, new Party(PROSPECT, id, nameOr((String) row[1], "Prospect " + id),
                    mails.isEmpty() ? null : mails.get(0), meta(null, (String) row[3]), null));
            for (String mail : mails) prospectAddresses.putIfAbsent(mail, key);
            known.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).addAll(mails);
            extras.put(key, new Extra(row[4] == null ? null : String.valueOf(row[4]), null, date(row[5]),
                    blankToNull((String) row[6]), blankToNull((String) row[7]), blankToNull((String) row[3])));
        }

        Map<String, PartyKey> byAddress = new HashMap<>();
        Map<String, PartyKey> rememberedDomains = new HashMap<>();
        for (InboxContactEntity contact : InboxContactEntity.<InboxContactEntity>listAll()) {
            PartyKey key = new PartyKey(contact.partyType, contact.partyId);
            if (!parties.containsKey(key) || contact.email == null) continue;
            if (contact.email.startsWith("@")) {
                rememberedDomains.put(contact.email.substring(1), key);
            } else {
                byAddress.put(contact.email, key);
                known.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(contact.email);
            }
        }
        /* Notices 2026-12-18: an address of ours (a mailbox, its aliases, anything at an own domain) and an own domain
           never lead to a relation, wherever they stand (a test customer with emre@enrosed.com took every notice the ERP
           sends to itself, by the domain enrosed.com): no lookup by address or domain, no remembered link for them. */
        Set<String> ownAddresses = new HashSet<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select email, aliases from inbox_mailbox").getResultList()) {
            if (row[0] != null) ownAddresses.add(((String) row[0]).strip().toLowerCase(Locale.ROOT));
            for (String alias : MailAddresses.stringList(json, (String) row[1])) ownAddresses.add(alias.strip().toLowerCase(Locale.ROOT));
        }
        Set<String> ownDomains = new HashSet<>(config.ownDomains());
        java.util.function.Predicate<String> own = address -> {
            String value = address.strip().toLowerCase(Locale.ROOT);
            String domain = domainOf(value);
            return ownAddresses.contains(value) || (domain != null && ownDomains.contains(domain));
        };
        /* Which parties one of our own addresses or domains stood on (reachedByOwn), from every source. */
        Set<PartyKey> ownReached = new HashSet<>();
        for (Map<String, PartyKey> source : List.of(byAddress, customerAddresses, supplierAddresses, contactAddresses, prospectAddresses)) {
            for (Map.Entry<String, PartyKey> entry : source.entrySet()) if (own.test(entry.getKey())) ownReached.add(entry.getValue());
        }
        for (Map.Entry<String, PartyKey> entry : rememberedDomains.entrySet()) {
            if (ownDomains.contains(entry.getKey().strip().toLowerCase(Locale.ROOT))) ownReached.add(entry.getValue());
        }
        for (Map<String, PartyKey> source : List.of(customerAddresses, supplierAddresses, contactAddresses, prospectAddresses)) {
            for (Map.Entry<String, PartyKey> entry : source.entrySet()) byAddress.putIfAbsent(entry.getKey(), entry.getValue());
        }
        byAddress.keySet().removeIf(own);
        rememberedDomains.keySet().removeIf(domain -> ownDomains.contains(domain.strip().toLowerCase(Locale.ROOT)));
        /* A company domain counts only when exactly one party has addresses there. */
        Map<String, Set<PartyKey>> owners = new HashMap<>();
        for (Map.Entry<String, PartyKey> entry : byAddress.entrySet()) {
            String domain = domainOf(entry.getKey());
            if (domain == null || isPublicDomain(domain)) continue;
            owners.computeIfAbsent(domain, ignored -> new HashSet<>()).add(entry.getValue());
        }
        Map<String, PartyKey> byDomain = new HashMap<>();
        for (Map.Entry<String, Set<PartyKey>> entry : owners.entrySet()) {
            if (entry.getValue().size() == 1) byDomain.put(entry.getKey(), entry.getValue().iterator().next());
        }
        byDomain.putAll(rememberedDomains);
        List<Party> ordered = new ArrayList<>(parties.values());
        List<Norm> norms = new ArrayList<>(ordered.size());
        for (Party party : ordered) norms.add(new Norm(party.key(), compact(party.name()), compact(party.contact())));
        Map<PartyKey, List<String>> addressesByParty = new HashMap<>();
        // A Cc list can resolve many recipients at once. Check ties once per directory snapshot.
        Set<String> ambiguous = new HashSet<>();
        known.forEach((key, mails) -> {
            addressesByParty.put(key, List.copyOf(mails));
            for (String address : mails) {
                PartyKey owner = byAddress.get(address);
                if (owner != null && !owner.equals(key)) ambiguous.add(address);
            }
        });
        return new Snapshot(System.currentTimeMillis(), Map.copyOf(parties), List.copyOf(ordered),
                Map.copyOf(byAddress), Map.copyOf(byDomain), fingerprint(parties.keySet(), byAddress, byDomain),
                Map.copyOf(extras), List.copyOf(norms), Map.copyOf(addressesByParty), Set.copyOf(ownReached), Set.copyOf(ambiguous));
    }

    /** A hash of who exists and which address or domain points where; names do not count (they are read live). */
    private static String fingerprint(java.util.Set<PartyKey> parties, Map<String, PartyKey> byAddress,
                                      Map<String, PartyKey> byDomain) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            java.util.function.Consumer<String> add = value -> digest.update((value + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            parties.stream().map(key -> key.type() + ":" + key.id()).sorted().forEach(add);
            byAddress.entrySet().stream().map(entry -> "a " + entry.getKey() + "=" + entry.getValue().type() + ":"
                    + entry.getValue().id()).sorted().forEach(add);
            byDomain.entrySet().stream().map(entry -> "d " + entry.getKey() + "=" + entry.getValue().type() + ":"
                    + entry.getValue().id()).sorted().forEach(add);
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            return String.valueOf(System.nanoTime());
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /** A date column as either database gives it (a date, or a moment for the prospects). */
    private static java.time.LocalDate date(Object value) {
        if (value == null) return null;
        if (value instanceof java.time.LocalDate date) return date;
        if (value instanceof java.sql.Date date) return date.toLocalDate();
        if (value instanceof java.time.Instant instant) return instant.atZone(InboxService.ZONE).toLocalDate();
        if (value instanceof java.time.OffsetDateTime offset) return offset.atZoneSameInstant(InboxService.ZONE).toLocalDate();
        if (value instanceof java.sql.Timestamp timestamp) return timestamp.toInstant().atZone(InboxService.ZONE).toLocalDate();
        if (value instanceof java.time.LocalDateTime local) return local.toLocalDate();
        return null;
    }

    private static String nameOr(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    private static String meta(String city, String country) {
        String a = city == null ? "" : city.strip();
        String b = country == null ? "" : country.strip();
        if (a.isEmpty() && b.isEmpty()) return null;
        if (a.isEmpty()) return b;
        if (b.isEmpty()) return a;
        return a + ", " + b;
    }
}
