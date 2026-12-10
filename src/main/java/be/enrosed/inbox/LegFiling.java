package be.enrosed.inbox;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Round 9, legs (be-build.md 9.1 L2; the rules of maps/be-threading.md 7.2): how the mails of one Gmail conversation are
 * filed per correspondent. It decides only: it writes nothing (ThreadStore writes what it decides, and a dry run writes
 * nothing at all). What it reads is the directory and the party look-up it is handed (ThreadStore.applyParty on a row
 * that is never stored).
 *
 * The rules, in order:
 * - Peer of a mail: incoming, its From; outgoing, the sender of the mail of this conversation it answers (In-Reply-To,
 *   else the last id of References) when that sender stands in its To or Cc, else its first To that is not ours, else its
 *   first such Cc; "" when there is nobody outside (a note to ourselves, a broken From).
 * - Home of a peer: the chat of a row someone linked by hand (MANUAL, also "unlinked by hand") or the automatic reading
 *   linked (AI, while its party exists) that holds this peer's mails: such a link stays where it was made; else the
 *   party of its address, else the party of its company domain, else its own address chat.
 * - Adoption: when the homes hold exactly one relation, a peer nobody knows whose domain is a public one or one of that
 *   relation's own stays with the relation. A stranger at another company gets an address chat. Without any relation
 *   every address is a chat of its own.
 * - A mail without a peer stays with the mail it answers, else with the conversation's first correspondent.
 * - One group: one row, leg null: exactly the row of before round 9. Several: each group keeps the row that holds most
 *   of its mails (in the order of their first mail; a row linked by hand only for its own chat), else a new row.
 * - Groups whose rows would land in the same chat after all (a link by a document number in the subject, say) are one.
 */
final class LegFiling {
    /** At most this many rounds of "assign rows, see where they land, join what lands together". */
    private static final int MAX_ROUNDS = 4;

    /** ThreadStore.applyParty(row, peers) for a row that is never stored. */
    interface PartyProbe {
        void apply(InboxThreadEntity row, List<String> peers);
    }

    /** One correspondent's part of the conversation. */
    static final class Group {
        /** The chat key its row will have (the row's leg). */
        String key;
        /** Its mails, oldest first. */
        final List<InboxMessageEntity> mails = new ArrayList<>();
        /** The row it keeps; null: a new row. */
        InboxThreadEntity row;
        /** For a new row: the row most of its mails come from (its state, reminder and assignee go along); null when none. */
        InboxThreadEntity source;

        Group(String key) {
            this.key = key;
        }
    }

    /**
     * What the filing comes to. groups: one (keep everything in the oldest row, leg null) or more; peers: the peer of every
     * mail by id ("" for none); removed: the rows no group keeps (their mails go elsewhere; their notes and tasks to the
     * oldest kept row).
     */
    record Plan(List<Group> groups, Map<Long, String> peers, List<InboxThreadEntity> removed) {
        boolean oneGroup() {
            return groups.size() <= 1;
        }

        /** How many mails change row (a new row counts all of its mails). */
        int moving() {
            int count = 0;
            for (Group group : groups) {
                for (InboxMessageEntity mail : group.mails) {
                    if (group.row == null || !group.row.id.equals(mail.threadId)) count++;
                }
            }
            return count;
        }
    }

    private final InboxDirectory directory;
    private final ObjectMapper json;
    private final ThreadStore.Own own;
    private final PartyProbe party;

    LegFiling(InboxDirectory directory, ObjectMapper json, ThreadStore.Own own, PartyProbe party) {
        this.directory = directory;
        this.json = json;
        this.own = own;
        this.party = party;
    }

    /**
     * The filing of one Gmail conversation. rows: all its rows, the oldest first (at least one); mails: all its mails,
     * oldest first (sentAt, id), each with the row it stands in now (a new mail stands in the oldest row).
     */
    Plan plan(List<InboxThreadEntity> rows, List<InboxMessageEntity> mails) {
        Map<Long, String> peers = peers(mails);
        Map<Long, InboxThreadEntity> rowById = new LinkedHashMap<>();
        for (InboxThreadEntity row : rows) rowById.put(row.id, row);
        Map<String, String> homes = homes(mails, peers, rowById);

        /* Each mail's home: its peer's; a mail without a peer the home of the mail it answers, else the first one. */
        Map<Long, String> homeOfMail = new HashMap<>();
        String first = null;
        for (InboxMessageEntity mail : mails) {
            String peer = peers.get(mail.id);
            if (peer == null || peer.isEmpty()) continue;
            String home = homes.get(peer);
            homeOfMail.put(mail.id, home);
            if (first == null) first = home;
        }
        if (first == null) return one(rows, mails, peers);
        Map<String, Long> byMessageId = new HashMap<>();
        for (InboxMessageEntity mail : mails) {
            String id = messageId(mail.rfcMessageId);
            if (id != null) byMessageId.putIfAbsent(id, mail.id);
        }
        for (InboxMessageEntity mail : mails) {
            if (homeOfMail.containsKey(mail.id)) continue;
            Long answered = byMessageId.get(answeredId(mail));
            String home = answered == null ? null : homeOfMail.get(answered);
            homeOfMail.put(mail.id, home != null ? home : first);
        }

        LinkedHashMap<String, Group> byHome = new LinkedHashMap<>();
        for (InboxMessageEntity mail : mails) {
            String home = homeOfMail.get(mail.id);
            byHome.computeIfAbsent(home, Group::new).mails.add(mail);
        }
        if (byHome.size() <= 1) return one(rows, mails, peers);

        /* Rows to the groups, then where each row would land; groups that land in one chat are one group. */
        List<Group> groups = new ArrayList<>(byHome.values());
        for (int round = 0; round < MAX_ROUNDS; round++) {
            assign(groups, rows, rowById);
            LinkedHashMap<String, Group> byChat = new LinkedHashMap<>();
            boolean joined = false;
            for (Group group : groups) {
                String chat = landing(group, peers);
                Group same = byChat.get(chat);
                if (same == null) {
                    group.key = chat;
                    byChat.put(chat, group);
                } else {
                    same.mails.addAll(group.mails);
                    joined = true;
                }
            }
            groups = new ArrayList<>(byChat.values());
            for (Group group : groups) group.mails.sort(ORDER);
            if (groups.size() <= 1) return one(rows, mails, peers);
            if (!joined) {
                List<InboxThreadEntity> removed = new ArrayList<>();
                Set<Long> kept = new HashSet<>();
                for (Group group : groups) if (group.row != null) kept.add(group.row.id);
                for (InboxThreadEntity row : rows) if (!kept.contains(row.id)) removed.add(row);
                return new Plan(groups, peers, removed);
            }
        }
        /* Groups that keep joining do not settle: the conversation stays one row (the safe side). */
        return one(rows, mails, peers);
    }

    private static final Comparator<InboxMessageEntity> ORDER = Comparator
            .comparing((InboxMessageEntity mail) -> mail.sentAt, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(mail -> mail.id, Comparator.nullsFirst(Comparator.naturalOrder()));

    /** One group: everything in the oldest row. */
    private static Plan one(List<InboxThreadEntity> rows, List<InboxMessageEntity> mails, Map<Long, String> peers) {
        Group group = new Group(null);
        group.mails.addAll(mails);
        group.row = rows.get(0);
        return new Plan(List.of(group), peers, rows.subList(1, rows.size()));
    }

    /* ------------------------------------------------------------------ peers */

    /** The peer of every mail ("" for none), by mail id. */
    Map<Long, String> peers(List<InboxMessageEntity> mails) {
        Map<String, InboxMessageEntity> byMessageId = new HashMap<>();
        for (InboxMessageEntity mail : mails) {
            String id = messageId(mail.rfcMessageId);
            if (id != null) byMessageId.putIfAbsent(id, mail);
        }
        Map<Long, String> peers = new HashMap<>();
        for (InboxMessageEntity mail : mails) peers.put(mail.id, peerOf(mail, byMessageId));
        return peers;
    }

    private String peerOf(InboxMessageEntity mail, Map<String, InboxMessageEntity> byMessageId) {
        if (InboxMessageEntity.IN.equals(mail.direction)) {
            String from = lower(mail.fromEmail);
            return from.isEmpty() || own.contains(from) ? "" : ThreadStore.cut(from, 254);
        }
        List<RemoteMail.Address> to = MailAddresses.fromJson(json, mail.toJson);
        List<RemoteMail.Address> cc = MailAddresses.fromJson(json, mail.ccJson);
        InboxMessageEntity answered = byMessageId.get(answeredId(mail));
        if (answered != null && InboxMessageEntity.IN.equals(answered.direction)) {
            String sender = lower(answered.fromEmail);
            if (!sender.isEmpty() && !own.contains(sender) && (holds(to, sender) || holds(cc, sender))) return ThreadStore.cut(sender, 254);
        }
        for (List<RemoteMail.Address> list : List.of(to, cc)) {
            for (RemoteMail.Address address : list) {
                String email = lower(address.email());
                if (!email.isEmpty() && !own.contains(email)) return ThreadStore.cut(email, 254);
            }
        }
        return "";
    }

    private static boolean holds(List<RemoteMail.Address> addresses, String email) {
        for (RemoteMail.Address address : addresses) if (email.equals(lower(address.email()))) return true;
        return false;
    }

    /** The Message-ID a mail answers: its In-Reply-To, else the last id of its References (mail stored before round 9). */
    static String answeredId(InboxMessageEntity mail) {
        String named = messageId(mail.inReplyTo);
        return named != null ? named : lastMessageId(mail.referencesHeader);
    }

    /** The first "<...>" of a header value (the whole value when it has none); null for nothing. */
    static String messageId(String value) {
        if (value == null) return null;
        int open = value.indexOf('<');
        int close = open < 0 ? -1 : value.indexOf('>', open);
        String id = open >= 0 && close > open ? value.substring(open, close + 1) : value.strip();
        return id.isEmpty() ? null : id;
    }

    /** The last "<...>" of a References header; null for none. */
    static String lastMessageId(String references) {
        if (references == null) return null;
        int close = references.lastIndexOf('>');
        int open = close < 0 ? -1 : references.lastIndexOf('<', close);
        return open >= 0 ? references.substring(open, close + 1) : null;
    }

    /* ------------------------------------------------------------------ homes */

    /** A link a person (or the automatic reading, while its party exists) made: it stays on the row it was made on. */
    boolean sticky(InboxThreadEntity row) {
        if (InboxThreadEntity.LINK_MANUAL.equals(row.linkSource)) return true;
        return InboxThreadEntity.LINK_AI.equals(row.linkSource) && row.partyId != null
                && directory.party(row.partyType, row.partyId) != null;
    }

    /** The home (a chat key) of every peer. */
    private Map<String, String> homes(List<InboxMessageEntity> mails, Map<Long, String> peers, Map<Long, InboxThreadEntity> rowById) {
        /* Per peer: how many of its mails each row with a link that stays holds. */
        Map<String, Map<Long, Integer>> stuck = new LinkedHashMap<>();
        Set<String> ordered = new LinkedHashSet<>();
        for (InboxMessageEntity mail : mails) {
            String peer = peers.get(mail.id);
            if (peer == null || peer.isEmpty()) continue;
            ordered.add(peer);
            InboxThreadEntity row = rowById.get(mail.threadId);
            if (row != null && sticky(row)) stuck.computeIfAbsent(peer, ignored -> new HashMap<>()).merge(row.id, 1, Integer::sum);
        }
        Map<String, String> homes = new LinkedHashMap<>();
        Map<String, InboxDirectory.PartyKey> relationOf = new LinkedHashMap<>();
        Set<String> unknown = new LinkedHashSet<>();
        for (String peer : ordered) {
            Map<Long, Integer> counts = stuck.get(peer);
            if (counts != null) {
                InboxThreadEntity best = null;
                int most = 0;
                for (InboxThreadEntity row : rowById.values()) {
                    int count = counts.getOrDefault(row.id, 0);
                    if (count > most) {
                        best = row;
                        most = count;
                    }
                }
                InboxChats.Key key = InboxChats.Key.of(best);
                homes.put(peer, key.text());
                if (key.party()) relationOf.put(key.text(), new InboxDirectory.PartyKey(key.type(), key.id()));
                continue;
            }
            InboxDirectory.Match match = directory.lookup(peer);
            if (match == null) match = directory.lookupDomain(peer);
            if (match != null) {
                String key = InboxChats.Key.of(match.party().type(), match.party().id(), null).text();
                homes.put(peer, key);
                relationOf.put(key, match.party());
            } else {
                homes.put(peer, "e-" + peer);
                unknown.add(peer);
            }
        }
        if (relationOf.size() == 1 && !unknown.isEmpty()) {
            String relation = relationOf.keySet().iterator().next();
            Set<String> domains = ownDomains(relationOf.get(relation), relation, homes);
            for (String peer : unknown) {
                String domain = InboxDirectory.domainOf(peer);
                if (InboxDirectory.isPublicDomain(domain) || domains.contains(domain)) homes.put(peer, relation);
            }
        }
        return homes;
    }

    /** A relation's own company domains: of the addresses the directory knows for it and of its peers here. */
    private Set<String> ownDomains(InboxDirectory.PartyKey party, String relation, Map<String, String> homes) {
        Set<String> domains = new HashSet<>();
        for (String address : directory.addressesOf(party)) {
            String domain = address.startsWith("@") ? address.substring(1).toLowerCase(Locale.ROOT) : InboxDirectory.domainOf(address);
            if (domain != null && !InboxDirectory.isPublicDomain(domain)) domains.add(domain);
        }
        for (Map.Entry<String, String> entry : homes.entrySet()) {
            if (!relation.equals(entry.getValue())) continue;
            String domain = InboxDirectory.domainOf(entry.getKey());
            if (domain != null && !InboxDirectory.isPublicDomain(domain)) domains.add(domain);
        }
        return domains;
    }

    /* ------------------------------------------------------------------ rows */

    /**
     * Each group, in the order of its first mail, keeps the row that holds most of its mails and is not taken yet (a row
     * linked by hand only for a group of its own chat); else it gets a new row, and the row most of its mails come from
     * is its source.
     */
    private void assign(List<Group> groups, List<InboxThreadEntity> rows, Map<Long, InboxThreadEntity> rowById) {
        Set<Long> taken = new HashSet<>();
        for (Group group : groups) {
            Map<Long, Integer> counts = new HashMap<>();
            for (InboxMessageEntity mail : group.mails) {
                if (rowById.containsKey(mail.threadId)) counts.merge(mail.threadId, 1, Integer::sum);
            }
            InboxThreadEntity best = null;
            int most = 0;
            InboxThreadEntity source = null;
            int sourceMost = 0;
            for (InboxThreadEntity row : rows) {
                int count = counts.getOrDefault(row.id, 0);
                if (count > sourceMost) {
                    source = row;
                    sourceMost = count;
                }
                if (count == 0 || taken.contains(row.id)) continue;
                if (sticky(row) && group.key != null && !group.key.equals(InboxChats.Key.of(row).text())) continue;
                if (count > most) {
                    best = row;
                    most = count;
                }
            }
            group.row = best;
            group.source = best != null ? null : source != null ? source : rows.get(0);
            if (best != null) taken.add(best.id);
        }
    }

    /** The chat a group's row lands in: what ThreadStore.applyParty makes of it, on a copy that is never stored. */
    private String landing(Group group, Map<Long, String> peers) {
        InboxThreadEntity probe = new InboxThreadEntity();
        if (group.row != null) {
            probe.partyType = group.row.partyType;
            probe.partyId = group.row.partyId;
            probe.linkSource = group.row.linkSource;
        }
        probe.leg = group.key == null ? "?" : group.key;
        InboxMessageEntity firstMail = group.mails.get(0);
        probe.subject = firstMail.subject == null || firstMail.subject.isBlank() ? ThreadStore.NO_SUBJECT : firstMail.subject.strip();
        probe.participants = " ";
        Counterpart counterpart = counterpart(group.mails, mail -> peers.getOrDefault(mail.id, ""), json, own);
        probe.counterpartEmail = counterpart.email();
        probe.counterpartName = counterpart.name();
        party.apply(probe, peersOf(group.mails, peers));
        return InboxChats.Key.of(probe).text();
    }

    /** The peers of some mails, each once, in the order of the mails. */
    static List<String> peersOf(List<InboxMessageEntity> mails, Map<Long, String> peers) {
        LinkedHashSet<String> found = new LinkedHashSet<>();
        for (InboxMessageEntity mail : mails) {
            String peer = peers.get(mail.id);
            if (peer != null && !peer.isEmpty()) found.add(peer);
        }
        return List.copyOf(found);
    }

    /** Who a row is with. */
    record Counterpart(String email, String name) {}

    /**
     * The counterpart of a row filed per correspondent (mails oldest first): the newest incoming mail with a sender;
     * without one, the peer of the newest outgoing mail that has one (with the name its To or Cc gives); without that,
     * the first To of the newest mail that is not ours (as for every row). Also ThreadStore.aggregate's rule for such a row.
     */
    static Counterpart counterpart(List<InboxMessageEntity> mails, Function<InboxMessageEntity, String> peerOf,
                                   ObjectMapper json, ThreadStore.Own own) {
        for (int index = mails.size() - 1; index >= 0; index--) {
            InboxMessageEntity mail = mails.get(index);
            if (!InboxMessageEntity.IN.equals(mail.direction) || mail.fromEmail == null || mail.fromEmail.isBlank()) continue;
            String name = mail.fromName == null || mail.fromName.isBlank() ? mail.fromEmail : mail.fromName;
            return named(ThreadStore.cut(mail.fromEmail, 254), ThreadStore.cut(name, 200));
        }
        for (int index = mails.size() - 1; index >= 0; index--) {
            InboxMessageEntity mail = mails.get(index);
            if (InboxMessageEntity.IN.equals(mail.direction)) continue;
            String peer = peerOf.apply(mail);
            if (peer == null || peer.isEmpty()) continue;
            String name = null;
            List<RemoteMail.Address> named = new ArrayList<>(MailAddresses.fromJson(json, mail.toJson));
            named.addAll(MailAddresses.fromJson(json, mail.ccJson));
            for (RemoteMail.Address address : named) {
                if (peer.equals(lower(address.email())) && address.name() != null && !address.name().isBlank()) {
                    name = address.name();
                    break;
                }
            }
            return named(ThreadStore.cut(peer, 254), ThreadStore.cut(name == null ? peer : name, 200));
        }
        InboxMessageEntity newest = mails.get(mails.size() - 1);
        List<RemoteMail.Address> to = MailAddresses.fromJson(json, newest.toJson);
        RemoteMail.Address target = to.stream().filter(address -> !own.contains(address.email())).findFirst()
                .orElse(to.isEmpty() ? null : to.get(0));
        if (target == null) return named("", "");
        return named(ThreadStore.cut(target.email(), 254), ThreadStore.cut(target.name() == null ? target.email() : target.name(), 200));
    }

    private static Counterpart named(String email, String name) {
        String value = email == null ? "" : email;
        String shown = name == null || name.isBlank() ? (value.isBlank() ? "(onbekend)" : value) : name;
        return new Counterpart(value, shown);
    }

    private static String lower(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }

    /** For the log: no addresses, numbers only. */
    static String describe(Plan plan) {
        return plan.groups().size() + " part(s), " + plan.moving() + " mail(s) moving, " + plan.removed().size() + " row(s) going";
    }
}
