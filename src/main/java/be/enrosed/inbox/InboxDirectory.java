package be.enrosed.inbox;

import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Who is who: every customer, website login, supplier and prospect address, plus the links staff asked to remember.
 * Read with plain SQL over the other packages' tables (portable between H2 and PostgreSQL), kept for a minute and
 * dropped at once when the inbox itself writes a link. Names are always read from here, never stored on a thread.
 */
@ApplicationScoped
public class InboxDirectory {
    public static final String CUSTOMER = "CUSTOMER";
    public static final String SUPPLIER = "SUPPLIER";
    public static final String PROSPECT = "PROSPECT";
    private static final long TTL_MILLIS = 60_000;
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

    private record Snapshot(long loadedAt, Map<PartyKey, Party> parties, List<Party> ordered,
                            Map<String, PartyKey> byAddress, Map<String, PartyKey> byDomain, String fingerprint) {}

    private final EntityManager em;
    private volatile Snapshot snapshot;

    public InboxDirectory(EntityManager em) {
        this.em = em;
    }

    public void invalidate() {
        snapshot = null;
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

    public Match lookupDomain(String email) {
        String domain = domainOf(email);
        if (domain == null || isPublicDomain(domain)) return null;
        PartyKey owner = current().byDomain().get(domain);
        return owner == null ? null : new Match(owner, InboxThreadEntity.LINK_DOMAIN);
    }

    /** Up to limit parties whose name, contact or address contains the text; customers first. */
    public List<Party> search(String text, int limit) {
        String needle = text == null ? "" : text.strip().toLowerCase(Locale.ROOT);
        List<Party> found = new ArrayList<>();
        if (needle.length() < 2) return found;
        for (Party party : current().ordered()) {
            if (contains(party.name(), needle) || contains(party.contact(), needle) || contains(party.email(), needle)) {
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
        if (field == null || field.isBlank()) return found;
        String bounded = field.length() > 5_000 ? field.substring(0, 5_000) : field;
        for (String piece : SEPARATORS.split(bounded.strip())) {
            if (piece.length() > 254) continue;
            String candidate = piece.strip().toLowerCase(Locale.ROOT);
            if (candidate.startsWith("<") && candidate.endsWith(">")) candidate = candidate.substring(1, candidate.length() - 1);
            if (candidate.startsWith("mailto:")) candidate = candidate.substring(7);
            if (ADDRESS.matcher(candidate).matches() && !found.contains(candidate)) found.add(candidate);
        }
        return found;
    }

    private Snapshot current() {
        Snapshot cached = snapshot;
        if (cached != null && System.currentTimeMillis() - cached.loadedAt() < TTL_MILLIS) return cached;
        Snapshot loaded = QuarkusTransaction.isActive() ? load() : QuarkusTransaction.requiringNew().call(this::load);
        snapshot = loaded;
        return loaded;
    }

    @SuppressWarnings("unchecked")
    private Snapshot load() {
        Map<PartyKey, Party> parties = new LinkedHashMap<>();
        /* Address to party per source, so the priority (remembered links, customers, suppliers, prospects) is applied
           once at the end. */
        Map<String, PartyKey> customerAddresses = new HashMap<>();
        Map<String, PartyKey> supplierAddresses = new HashMap<>();
        Map<String, PartyKey> prospectAddresses = new HashMap<>();

        for (Object[] row : (List<Object[]>) em.createNativeQuery(
                "select id, company, contact, email, city, countryCode from customer order by id").getResultList()) {
            long id = ((Number) row[0]).longValue();
            List<String> mails = addresses((String) row[3]);
            PartyKey key = new PartyKey(CUSTOMER, id);
            parties.put(key, new Party(CUSTOMER, id, nameOr((String) row[1], "Klant " + id),
                    mails.isEmpty() ? null : mails.get(0), meta((String) row[4], (String) row[5]), (String) row[2]));
            for (String mail : mails) customerAddresses.putIfAbsent(mail, key);
        }
        for (Object[] row : (List<Object[]>) em.createNativeQuery(
                "select customer_id, email from customer_account").getResultList()) {
            if (row[0] == null) continue;
            PartyKey key = new PartyKey(CUSTOMER, ((Number) row[0]).longValue());
            if (!parties.containsKey(key)) continue;
            for (String mail : addresses((String) row[1])) customerAddresses.putIfAbsent(mail, key);
        }
        for (Object[] row : (List<Object[]>) em.createNativeQuery(
                "select id, name, contact, email, city, country from supplier order by id").getResultList()) {
            long id = ((Number) row[0]).longValue();
            List<String> mails = addresses((String) row[3]);
            PartyKey key = new PartyKey(SUPPLIER, id);
            parties.put(key, new Party(SUPPLIER, id, nameOr((String) row[1], "Leverancier " + id),
                    mails.isEmpty() ? null : mails.get(0), meta((String) row[4], (String) row[5]), (String) row[2]));
            for (String mail : mails) supplierAddresses.putIfAbsent(mail, key);
        }
        for (Object[] row : (List<Object[]>) em.createNativeQuery(
                "select id, business_name, email, country_code from prospect order by id").getResultList()) {
            long id = ((Number) row[0]).longValue();
            List<String> mails = addresses((String) row[2]);
            PartyKey key = new PartyKey(PROSPECT, id);
            parties.put(key, new Party(PROSPECT, id, nameOr((String) row[1], "Prospect " + id),
                    mails.isEmpty() ? null : mails.get(0), meta(null, (String) row[3]), null));
            for (String mail : mails) prospectAddresses.putIfAbsent(mail, key);
        }

        Map<String, PartyKey> byAddress = new HashMap<>();
        Map<String, PartyKey> rememberedDomains = new HashMap<>();
        for (InboxContactEntity contact : InboxContactEntity.<InboxContactEntity>listAll()) {
            PartyKey key = new PartyKey(contact.partyType, contact.partyId);
            if (!parties.containsKey(key) || contact.email == null) continue;
            if (contact.email.startsWith("@")) rememberedDomains.put(contact.email.substring(1), key);
            else byAddress.put(contact.email, key);
        }
        for (Map<String, PartyKey> source : List.of(customerAddresses, supplierAddresses, prospectAddresses)) {
            for (Map.Entry<String, PartyKey> entry : source.entrySet()) byAddress.putIfAbsent(entry.getKey(), entry.getValue());
        }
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
        return new Snapshot(System.currentTimeMillis(), Map.copyOf(parties), List.copyOf(ordered),
                Map.copyOf(byAddress), Map.copyOf(byDomain), fingerprint(parties.keySet(), byAddress, byDomain));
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
