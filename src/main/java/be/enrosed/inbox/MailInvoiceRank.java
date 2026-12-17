package be.enrosed.inbox;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Factuur zoeken in je mail (2026-12-17): how well one mail answers one payment. Pure: the mail as stored (or as Gmail
 * listed it), what to look for (MailNames), the amount and the day in; a score, the reasons in Dutch, the kind (a file,
 * the mail itself, a link) and whether it is certain out.
 *
 * <p>Certain = (the sender or the name, or a number or IBAN of the bank text) and (the amount in the file or the mail).
 * Without a name the amount and the day must fit ("Stichting Mollie Payments" pays for EANcode.nl). A newsletter and a
 * logo are never a hit.</p>
 *
 * <p>Review fixes (2026-12-17), the order of evidence: (1) an invoice number of the bank text in the file, its name or
 * the subject decides; a short number (our customer number at that supplier) counts only when the bank text holds no
 * long one. (2) Without a number: the amount equal to the file's own total (or the total of a text mail) with the name;
 * an amount that only stands somewhere in a file whose known total differs is a hit, never certain. (3) The same amount
 * of the same sender: the latest mail on or before the payment's day first; a mail of a later day only when there is
 * none before it; two equal ones before it are both shown, not certain (settled()). (4) Reminders, statements, credit
 * notes, "payment received", quotes and pro formas are never certain and rank under an invoice.</p>
 */
final class MailInvoiceRank {
    /** Amount only, no name: within this many days of the payment. */
    static final int AMOUNT_ONLY_DAYS = 15;
    /** Certain by name and amount only within this many days of the payment (a number of the bank text: always). */
    static final int CERTAIN_DAYS = 60;

    static final String R_NUMBER = "Factuurnummer staat bij de betaling";
    static final String R_AMOUNT_FILE = "Bedrag staat in de factuur";
    /** The amount stands in the file, but the file's own total is another one (one line of it). */
    static final String R_AMOUNT_LINE = "Bedrag staat ergens in de factuur";
    static final String R_AMOUNT_MAIL = "Bedrag staat in de mail";
    static final String R_SENDER = "Afzender komt overeen";
    static final String R_NAME = "Naam komt overeen";
    static final String R_SUBJECT = "Naam staat in het onderwerp";
    static final String R_IBAN = "IBAN komt overeen";
    static final String R_DAY = "Rond dezelfde dag";

    static final String FILE = "FILE";
    static final String TEXT = "TEXT";
    static final String LINK = "LINK";

    private static final Pattern LINK_TEXT = Pattern.compile("(?is)(download|bekijk|bekijken|view|herunterladen|ansehen|"
            + "télécharger|telecharger|open|klik|click|hier)[^\\n]{0,60}(factuur|invoice|rechnung|facture|receipt|kwitantie|bon\\b|nota)"
            + "|(factuur|invoice|rechnung|facture|receipt)[^\\n]{0,80}(https?://|download|bekijk|herunterladen|online)");
    private static final Pattern LINK_HTML = Pattern.compile("(?is)<a\\b[^>]*href=[\"'][^\"']*(invoice|factuur|rechnung|facture|receipt|billing)[^\"']*[\"']"
            + "|<a\\b[^>]*>(?:(?!</a>).){0,200}?(factuur|invoice|rechnung|facture|receipt|kwitantie)");

    enum Named { NONE, SUBJECT, NAME, SENDER }

    /**
     * Not an invoice to book (rule 4), in Dutch, English, French and German, matched as words of the subject or a file
     * name: reminders, statements, credit notes, "payment received", quotes and pro formas.
     */
    private static final Pattern NOT_AN_INVOICE = Pattern.compile("(?iu)(?<![\\p{L}])("
            + "herinnering|betalingsherinnering|betaalherinnering|aanmaning|ingebrekestelling|rekeningoverzicht|rekeninguittreksel"
            + "|openstaande posten|saldo ?overzicht|creditnota|creditfactuur|credit ?note|creditnote|betaling ontvangen"
            + "|betaalbevestiging|offerte|proforma|pro[- ]forma"
            + "|reminder|payment reminder|overdue|statement|statement of account|account statement|payment received"
            + "|payment confirmation|quotation|quote"
            + "|rappel|relance|relev[eé] de compte|avoir|note de cr[eé]dit|paiement re[cç]u|devis|facture pro ?forma"
            + "|mahnung|zahlungserinnerung|kontoauszug|gutschrift|zahlung erhalten|zahlungseingang|angebot"
            + ")(?![\\p{L}])");

    /** One file of a mail: stored (attachmentId) or as Gmail lists it; facts when read. */
    static final class File {
        String partId;
        Long attachmentId;
        String fileName;
        String mimeType;
        long sizeBytes;
        boolean inline;
        MailInvoiceFacts.Facts facts;
        /** The stored status of its facts (READ, EMPTY, ...), null when never read. */
        String factStatus;
        private Set<String> nameNumbers;

        /** The numbers in its file name ("factuur-90031752.pdf" 90031752). */
        Set<String> nameNumbers() {
            if (nameNumbers == null) nameNumbers = fileName == null ? Set.of() : MailInvoiceFacts.numbers(fileName);
            return nameNumbers;
        }

        /** What one payment uses up of a mail: this file. */
        String key() {
            /* By name and size: the same mail in two mailboxes is one invoice. */
            return (fileName == null ? "" : fileName) + "|" + sizeBytes;
        }

        String offeredType() {
            return MailInvoiceSearch.offeredType(new RemoteMail.Part(partId, fileName, mimeType, sizeBytes, null, inline));
        }

        boolean offered() {
            String type = offeredType();
            if (type == null) return false;
            return "application/pdf".equals(type) || (!inline && !MailInvoiceSearch.signatureImage(fileName));
        }

        boolean pdf() {
            return "application/pdf".equals(offeredType());
        }
    }

    /** One mail; stored fields where it is stored (id, threadId, body), else what Gmail listed. */
    static final class Mail {
        long mailboxId;
        String remoteId;
        Long id;
        Long threadId;
        String chatKey;
        String fromName;
        String fromEmail;
        String subject;
        Instant sentAt;
        String snippet;
        Integer bill;
        String billRef;
        String billAmount;
        /** MailSort's word: a reminder of a bill (m.bill_reminder). */
        boolean billReminder;
        /** A stored mail whose text was read from the mailbox once (body_fetched_at); false: headers and snippet only. */
        boolean bodyFetched = true;
        /** The stored conversation (inbox_thread: its id and the mailbox's id for it), to read it from the mailbox. */
        String threadRemoteId;
        boolean newsletter;
        boolean hasAttachments;
        /** The file list is known (stored rows, or a Gmail read). */
        boolean filesKnown;
        /** The body was looked at (may still be null: headers only). */
        boolean bodyLoaded;
        String body;
        String html;
        String rfc;
        final List<File> files = new ArrayList<>();
        private String[] sender;
        private List<Long> textAmounts;
        /* Taken once per mail: the match compares one mail with up to 150 payments. */
        private Set<String> nameWords;
        private Set<String> localWords;
        private Set<String> labelWords;
        private Set<String> subjectWords;
        private String compactSubject;
        private Set<String> subjectNumbers;

        Set<String> nameWords() {
            if (nameWords == null) nameWords = words(fromName);
            return nameWords;
        }

        /** The words of the registered part of the sender's domain: esta, logistics. */
        Set<String> labelWords() {
            if (labelWords == null) {
                String domain = sender()[0];
                String label = domain == null ? null : MailNames.registeredLabel(domain);
                labelWords = label == null || label.indexOf('-') < 0 ? Set.of() : Set.of(label.split("-+")).stream()
                        .filter(word -> !word.isEmpty()).collect(java.util.stream.Collectors.toSet());
            }
            return labelWords;
        }

        Set<String> localWords() {
            if (localWords == null) {
                String local = sender()[4];
                localWords = local == null ? Set.of() : Set.of(local.split("[._+-]+"));
            }
            return localWords;
        }

        Set<String> subjectWords() {
            if (subjectWords == null) subjectWords = words(subject);
            return subjectWords;
        }

        String compactSubject() {
            if (compactSubject == null) compactSubject = MailNames.compact(subject);
            return compactSubject;
        }

        Set<String> subjectNumbers() {
            if (subjectNumbers == null) subjectNumbers = MailInvoiceFacts.numbers(subject == null ? "" : subject);
            return subjectNumbers;
        }

        /** {domain, label, compact domain, compact name, compact local part}. */
        String[] sender() {
            if (sender != null) return sender;
            String email = fromEmail == null ? "" : fromEmail.strip().toLowerCase(Locale.ROOT);
            String domain = InboxDirectory.domainOf(email);
            boolean open = domain == null || InboxDirectory.isPublicDomain(domain);
            String label = open ? null : MailNames.registeredLabel(domain);
            String registered = label == null ? null : domain.substring(domain.lastIndexOf(label + "."));
            int at = email.indexOf('@');
            sender = new String[] {open ? null : domain, label == null ? null : MailNames.compact(label),
                    registered == null ? null : MailNames.compact(registered), MailNames.compact(fromName),
                    open && at > 0 ? email.substring(0, at) : null};
            return sender;
        }

        List<Long> textAmounts() {
            if (textAmounts != null) return textAmounts;
            List<Long> all = new ArrayList<>();
            all.addAll(MailInvoiceFacts.amounts(subject));
            all.addAll(MailInvoiceFacts.amounts(snippet));
            all.addAll(MailInvoiceFacts.amounts(billAmount));
            all.addAll(MailInvoiceFacts.amounts(body));
            textAmounts = all;
            return all;
        }

        /** The text changed (read, or listed by Gmail): its amounts are taken again. */
        void resetText() {
            textAmounts = null;
        }

        String key() {
            String message = rfc == null ? "" : rfc.strip().toLowerCase(Locale.ROOT);
            return message.isEmpty() ? mailboxId + "/" + remoteId : message;
        }

        List<File> offered() {
            List<File> out = new ArrayList<>();
            for (File file : files) if (file.offered()) out.add(file);
            return out;
        }

        /**
         * This mail without the files another payment used up (POST /match); null when nothing of it is left: all its
         * offered files, or the mail itself ("mail") as a receipt, are used.
         */
        Mail without(Set<String> used) {
            if (used.isEmpty()) return this;
            List<File> offeredFiles = offered();
            if (offeredFiles.isEmpty()) return used.contains("mail") ? null : this;
            List<File> left = new ArrayList<>();
            boolean any = false;
            for (File file : files) {
                if (used.contains(file.key())) any = true;
                else left.add(file);
            }
            if (!any) return this;
            if (left.stream().noneMatch(File::offered)) return null;
            Mail copy = new Mail();
            copy.mailboxId = mailboxId;
            copy.remoteId = remoteId;
            copy.id = id;
            copy.threadId = threadId;
            copy.chatKey = chatKey;
            copy.fromName = fromName;
            copy.fromEmail = fromEmail;
            copy.subject = subject;
            copy.sentAt = sentAt;
            copy.snippet = snippet;
            copy.bill = bill;
            copy.billRef = billRef;
            copy.billAmount = billAmount;
            copy.billReminder = billReminder;
            copy.bodyFetched = bodyFetched;
            copy.threadRemoteId = threadRemoteId;
            copy.newsletter = newsletter;
            copy.hasAttachments = hasAttachments;
            copy.filesKnown = filesKnown;
            copy.bodyLoaded = bodyLoaded;
            copy.body = body;
            copy.html = html;
            copy.rfc = rfc;
            copy.files.addAll(left);
            return copy;
        }

        /** Rule 4: MailSort's reminder, or a word of a reminder, statement, credit note, quote... in the subject. */
        boolean notAnInvoice() {
            return billReminder || notAnInvoiceWord(subject);
        }
    }

    static boolean notAnInvoiceWord(String text) {
        return text != null && !text.isBlank() && NOT_AN_INVOICE.matcher(text.replace('_', ' ').replace('-', ' ')).find();
    }

    /** What one payment looks for; cents null: no amount (the old search by words). */
    record Target(MailNames.Names names, Long cents, LocalDate day, boolean legacy) {}

    /**
     * file: the file that holds the number or the amount (first in the hit), null when none does; numberStrong: a long
     * number of the bank text stands in the mail (rule 1); before: the mail came on or before the payment's day;
     * secondary: a reminder, statement, credit note... (rule 4); evidence: the score without the day's points, to see
     * two equal mails.
     */
    record Scored(Mail mail, int score, boolean certain, String kind, List<String> reasons, long distanceSeconds,
                  boolean named, boolean amountInFile, boolean amountInMail, File file, boolean numberStrong,
                  boolean before, boolean secondary, int evidence) {
        Scored uncertain() {
            return certain ? new Scored(mail, score, false, kind, reasons, distanceSeconds, named, amountInFile, amountInMail,
                    file, numberStrong, before, secondary, evidence) : this;
        }
    }

    /** The order of hits: certain first, then invoices before reminders and the like, the score, earlier mail, the day. */
    static final java.util.Comparator<Scored> ORDER = java.util.Comparator
            .comparing((Scored one) -> !one.certain())
            .thenComparing(Scored::secondary)
            .thenComparing(java.util.Comparator.comparingInt(Scored::score).reversed())
            .thenComparing(one -> !one.before())
            .thenComparingLong(Scored::distanceSeconds);

    /** A receipt sent at the time of paying: within this many seconds of the payment no second equal mail makes it doubtful. */
    static final long SAME_TIME = 3 * 86_400L;

    /**
     * The hits of one payment in order, with what a single mail cannot see (rules 1 and 3): when a long number of the
     * bank text stands in any of these mails (numberSomewhere, also when that mail is used up), no mail without it is
     * certain; of equal mails (same evidence) the ones of a later day than the payment are not certain when one came
     * on or before it; two or more equal ones on the same side, the nearest more than three days off, are all not
     * certain (the nearest first). This holds for mails with the number too: a contract number stands on every month's
     * invoice.
     */
    static List<Scored> settled(List<Scored> all, boolean numberSomewhere) {
        List<Scored> out = new ArrayList<>();
        for (Scored one : all) out.add(numberSomewhere && !one.numberStrong() ? one.uncertain() : one);
        java.util.Map<Integer, List<Integer>> byEvidence = new java.util.HashMap<>();
        for (int index = 0; index < out.size(); index++) {
            Scored one = out.get(index);
            if (one.certain()) byEvidence.computeIfAbsent(one.evidence(), key -> new ArrayList<>()).add(index);
        }
        for (List<Integer> equal : byEvidence.values()) {
            if (equal.size() < 2) continue;
            boolean anyBefore = equal.stream().anyMatch(index -> out.get(index).before());
            List<Integer> side = new ArrayList<>();
            for (int index : equal) {
                if (anyBefore && !out.get(index).before()) out.set(index, out.get(index).uncertain());
                else side.add(index);
            }
            if (side.size() < 2) continue;
            long nearest = side.stream().mapToLong(index -> out.get(index).distanceSeconds()).min().orElse(0);
            if (nearest <= SAME_TIME) continue;
            for (int index : side) out.set(index, out.get(index).uncertain());
        }
        out.sort(ORDER);
        return out;
    }

    private MailInvoiceRank() {}

    /** The mail as a hit for this payment, or null when it is none. */
    static Scored score(Mail mail, Target target) {
        MailNames.Names names = target.names();
        Named named = named(mail, names);
        List<File> offered = mail.offered();
        Long cents = target.cents();
        /* A short number of the bank text ("4471") counts only beside the name, or when the search has no name and no
           amount at all (a number typed in the search field); a long one on its own. */
        boolean nameless = cents == null && names.domains().isEmpty() && names.labels().isEmpty() && names.phrases().isEmpty();
        int mailStrength = mailNumberStrength(mail, names);
        int numberStrength = mailStrength;
        /* Per file: the number, and the amount as its labelled total or its largest amount (3; 5 of 11 sample invoices
           have no labelled total, one a misread one), or only somewhere in it (1: one line). The best file goes first. */
        File best = null;
        int bestRank = -1;
        int amountRank = 0;
        boolean conflict = false;
        for (File file : offered) {
            int strength = fileNumberStrength(file, names);
            numberStrength = Math.max(numberStrength, strength);
            int here = 0;
            if (cents != null && file.facts != null) {
                long largest = 0;
                for (long one : file.facts.amounts()) largest = Math.max(largest, one);
                if ((file.facts.total() != null && file.facts.total() == (long) cents) || largest == cents) here = 3;
                else if (file.facts.amounts().contains(cents)) here = 1;
                else if (file.facts.total() != null) conflict = true;
            }
            amountRank = Math.max(amountRank, here);
            int rank = strength * 10 + here * 2 + (notAnInvoiceWord(file.fileName) ? 0 : 1);
            if ((strength > 0 || here > 0) && rank > bestRank) {
                bestRank = rank;
                best = file;
            }
        }
        boolean numberStrong = numberStrength == 2;
        boolean number = numberStrong || (numberStrength == 1 && (named != Named.NONE || nameless));
        boolean iban = iban(mail, offered, names);
        boolean inFile = amountRank >= 2;
        boolean inLine = amountRank == 1;
        boolean inMail = cents != null && !inFile && mail.textAmounts().contains(cents);
        boolean mailTotal = inMail && mailTotal(mail, cents);
        /* Without a name, a figure somewhere in a mail (one line of an order) is not enough: it must be the mail's
           total, or its largest amount. */
        if (inMail && named == Named.NONE && !number && !iban && !mailTotal) inMail = false;
        if (inFile || inLine || inMail) conflict = false;
        /* The amount as the total of the file or of the mail; otherwise only a line of it. */
        boolean amountTotal = inFile || (inMail && mailTotal && !inLine);
        boolean amount = inFile || inLine || inMail;
        /* A card payment keeps the nearest mail to the day the card was used (its receipt is often mailed after the
           bank's booking day); only a transfer prefers the latest mail on or before its day (rule 3). */
        LocalDate cardDay = names.cardDay();
        long distance = distance(mail, cardDay != null ? cardDay : target.day());
        boolean before = cardDay != null || before(mail, target.day());
        boolean nameSide = named.compareTo(Named.SUBJECT) > 0 || number || iban;
        boolean anyName = named != Named.NONE || number || iban;
        if (!anyName && !(amount && distance <= AMOUNT_ONLY_DAYS * 86_400L)) return null;
        boolean invoiceWord = MailInvoiceSearch.invoiceWord(mail.subject) || (mail.bill != null && mail.bill > 0)
                || offered.stream().anyMatch(file -> MailInvoiceSearch.invoiceWord(file.fileName));
        if (mail.newsletter && !amount && !number && !invoiceWord) return null;
        String kind;
        if (!offered.isEmpty()) kind = FILE;
        else if (mail.hasAttachments && !mail.filesKnown) kind = FILE;
        else if (link(mail)) kind = LINK;
        else if (inMail && (invoiceWord || MailInvoiceSearch.invoiceWord(head(mail.body)))) kind = TEXT;
        else return null;
        if (LINK.equals(kind) && target.legacy()) return null;
        /* Rule 4: a reminder, statement, credit note... in the subject or MailSort's word, or the file it would offer. */
        boolean secondary = mail.notAnInvoice() || (best != null ? notAnInvoiceWord(best.fileName)
                : !offered.isEmpty() && offered.stream().allMatch(file -> notAnInvoiceWord(file.fileName)));
        int score = 0;
        if (named == Named.SENDER || named == Named.NAME) score += 40;
        else if (named == Named.SUBJECT) score += 20;
        if (number) score += 60;
        if (iban) score += 50;
        if (inFile) score += 45;
        else if (inMail) score += amountTotal ? 35 : 20;
        else if (inLine) score += 10;
        if (conflict) score -= 25;
        if (offered.stream().anyMatch(File::pdf)) score += 10;
        if (invoiceWord) score += 5;
        if (mail.newsletter) score -= 10;
        if (secondary) score -= 30;
        int evidence = score;
        /* Rule 3: a mail of the payment's day or before it always ranks above one of a later day. */
        if (before) {
            if (distance <= 3 * 86_400L) score += 10;
            else if (distance <= 15 * 86_400L) score += 6;
            else if (distance <= 45 * 86_400L) score += 3;
            else score += 1;
        } else if (distance > 3 * 86_400L) {
            score -= distance <= 15 * 86_400L ? 1 : 2;
        }
        /* An invoice of months ago with the same amount is no certain match without its number. */
        boolean certain = !secondary && amount
                && (numberStrong || (amountTotal && (number || (nameSide && distance <= CERTAIN_DAYS * 86_400L))));
        List<String> reasons = new ArrayList<>();
        if (number) reasons.add(R_NUMBER);
        if (inFile) reasons.add(R_AMOUNT_FILE);
        else if (inMail) reasons.add(R_AMOUNT_MAIL);
        else if (inLine) reasons.add(R_AMOUNT_LINE);
        if (named == Named.SENDER) reasons.add(R_SENDER);
        else if (named == Named.NAME) reasons.add(R_NAME);
        else if (named == Named.SUBJECT) reasons.add(R_SUBJECT);
        if (iban) reasons.add(R_IBAN);
        if (reasons.size() < 2 && distance <= 3 * 86_400L) reasons.add(R_DAY);
        if (reasons.size() > 3) reasons = new ArrayList<>(reasons.subList(0, 3));
        return new Scored(mail, score, certain, kind, List.copyOf(reasons), distance, nameSide, inFile, inMail, best,
                numberStrong && number, before, secondary, evidence);
    }

    /** The amount is the mail's labelled total, or the largest amount it writes. */
    static boolean mailTotal(Mail mail, long cents) {
        String text = (mail.subject == null ? "" : mail.subject + "\n") + (mail.body != null ? mail.body : mail.snippet == null ? "" : mail.snippet);
        Long total = MailInvoiceFacts.total(text);
        if (total != null) return total == cents;
        long largest = 0;
        for (long one : mail.textAmounts()) largest = Math.max(largest, one);
        return largest == cents;
    }

    /** How the mail names the merchant: by its sender address, the sender's name, or only in the subject. */
    static Named named(Mail mail, MailNames.Names names) {
        String[] sender = mail.sender();
        String domain = sender[0];
        String label = sender[1];
        String registered = sender[2];
        if (domain != null) {
            for (String wanted : names.domains()) {
                if (domain.equals(wanted) || domain.endsWith("." + wanted)) return Named.SENDER;
            }
            for (String wanted : names.labels()) {
                if (wanted.equals(label) || wanted.equals(registered)) return Named.SENDER;
                /* A whole word of the address: "esta" in esta-logistics.com, "koch" never in kochshop.de. */
                if (wanted.length() >= 4 && mail.labelWords().contains(wanted)) return Named.SENDER;
                if (label != null && label.length() >= 6 && wanted.length() >= 6 && (label.contains(wanted) || wanted.contains(label))) {
                    return Named.SENDER;
                }
            }
        }
        String name = sender[3];
        Set<String> nameWords = mail.nameWords();
        String local = sender[4];
        Set<String> localWords = mail.localWords();
        for (String wanted : names.labels()) {
            if (nameWords.contains(wanted) || localWords.contains(wanted)) return Named.NAME;
            if (!name.isEmpty() && (name.equals(wanted) || (wanted.length() >= 6 && name.startsWith(wanted))
                    || (wanted.length() >= 8 && name.contains(wanted)))) return Named.NAME;
            if (local != null && wanted.length() >= 6 && MailNames.compact(local).contains(wanted)) return Named.NAME;
        }
        String subject = mail.subject == null ? "" : mail.subject.toLowerCase(Locale.ROOT);
        String compactSubject = mail.compactSubject();
        Set<String> subjectWords = mail.subjectWords();
        for (String wanted : names.domains()) if (subject.contains(wanted)) return Named.SUBJECT;
        for (String wanted : names.labels()) {
            if (wanted.length() >= 6 && compactSubject.contains(wanted)) return Named.SUBJECT;
            if (wanted.length() >= 3 && subjectWords.contains(wanted) && !MailInvoiceSearch.invoiceWord(wanted)) return Named.SUBJECT;
        }
        return Named.NONE;
    }

    /** A number of the bank text in the file, the mail's invoice number, the subject or the text: any. */
    static boolean number(Mail mail, List<File> offered, MailNames.Names names) {
        return numberStrength(mail, offered, names) > 0;
    }

    /**
     * 2: a strong number of the bank text (six characters with five digits, a +++ reference) stands in a file's
     * numbers or name, the mail's invoice number, the subject or (only a strong one) the text; 1: only a short one (four
     * digits) in a file, its name, the invoice number or the subject, and the bank text holds no strong number (else
     * the short one is our customer number at that supplier, on all its invoices); 0: none.
     */
    static int numberStrength(Mail mail, List<File> offered, MailNames.Names names) {
        int best = mailNumberStrength(mail, names);
        for (File file : offered) {
            if (best == 2) break;
            best = Math.max(best, fileNumberStrength(file, names));
        }
        return best;
    }

    static int mailNumberStrength(Mail mail, MailNames.Names names) {
        if (names.numbers().isEmpty()) return 0;
        int best = 0;
        Set<String> subjectNumbers = mail.subjectNumbers();
        String billRef = mail.billRef == null ? "" : MailNames.compact(mail.billRef).toUpperCase(Locale.ROOT);
        String body = null;
        for (String wanted : names.numbers()) {
            boolean strong = names.strong().contains(wanted);
            boolean found = false;
            if (!billRef.isEmpty() && (billRef.equals(wanted) || (strong && billRef.contains(wanted)))) found = true;
            if (subjectNumbers.contains(wanted)) found = true;
            if (!found && strong && mail.body != null) {
                if (body == null) body = MailNames.compact(mail.body).toUpperCase(Locale.ROOT);
                if (body.contains(wanted)) found = true;
            }
            if (found && strong) return 2;
            if (found && names.strong().isEmpty()) best = 1;
        }
        return best;
    }

    static int fileNumberStrength(File file, MailNames.Names names) {
        if (names.numbers().isEmpty()) return 0;
        int best = 0;
        for (String wanted : names.numbers()) {
            boolean found = (file.facts != null && file.facts.numbers().contains(wanted)) || file.nameNumbers().contains(wanted);
            if (!found) continue;
            if (names.strong().contains(wanted)) return 2;
            if (names.strong().isEmpty()) best = 1;
        }
        return best;
    }

    static boolean iban(Mail mail, List<File> offered, MailNames.Names names) {
        if (names.ibans().isEmpty()) return false;
        for (String wanted : names.ibans()) {
            for (File file : offered) if (file.facts != null && file.facts.ibans().contains(wanted)) return true;
            if (mail.body != null && mail.body.toUpperCase(Locale.ROOT).replace(" ", "").contains(wanted)) return true;
        }
        return false;
    }

    /** The invoice stands behind a link in the mail ("Download je factuur"). */
    static boolean link(Mail mail) {
        if (mail.body != null && LINK_TEXT.matcher(head(mail.body)).find()) return true;
        if (mail.html == null) return false;
        String html = mail.html.length() > 200_000 ? mail.html.substring(0, 200_000) : mail.html;
        return LINK_HTML.matcher(html).find();
    }

    private static String head(String text) {
        if (text == null) return "";
        return text.length() > 6000 ? text.substring(0, 6000) : text;
    }

    private static Set<String> words(String text) {
        if (text == null || text.isBlank()) return Set.of();
        Set<String> out = new java.util.HashSet<>();
        for (String word : text.split("[^\\p{L}\\p{N}]+")) {
            String compact = MailNames.compact(word);
            if (!compact.isEmpty()) out.add(compact);
        }
        return out;
    }

    /** The mail came on the payment's day or before it (Brussels days). */
    static boolean before(Mail mail, LocalDate day) {
        return mail.sentAt == null || !mail.sentAt.atZone(InboxService.ZONE).toLocalDate().isAfter(day);
    }

    /** Seconds between the mail and noon of the payment's day. */
    static long distance(Mail mail, LocalDate day) {
        if (mail.sentAt == null) return Long.MAX_VALUE / 4;
        Instant noon = day.atTime(LocalTime.NOON).atZone(InboxService.ZONE).toInstant();
        return Math.abs(Duration.between(noon, mail.sentAt).toSeconds());
    }
}
