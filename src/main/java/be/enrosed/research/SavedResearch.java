package be.enrosed.research;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static be.enrosed.research.CompanyResearch.*;

/**
 * Preserve evidence across a partial update of the same identity. A prior number verdict, VAT suggestion,
 * office or active/inactive status must never be represented as the outcome of today's check.
 */
final class SavedResearch {
    private SavedResearch() {}

    /** Keep verified VAT matches and confirmed Companies House registrations in separate namespaces. */
    static String confirmedKey(Report data) {
        if (data == null || data.identityConflict() || data.vat().fromMessage()) return null;
        if ("UNSUPPORTED".equals(data.vat().status()) && data.registry() != null
                && "FOUND".equals(data.registry().state()) && "Companies House".equals(data.registry().source())
                && "MATCH".equals(CompanyInput.compare(data.company(), data.registry().name()))) {
            var company = CompanyInput.create(data.company(), "GB", data.vat().number(), null, false);
            return CompaniesHouse.isCompanyNumber(company) && company.vat().domestic().equals(data.registry().registration())
                    ? company.confirmedKey() : null;
        }
        Suggestion suggestion = data.suggestion();
        String number = null;
        if (data.company().isBlank() && "VALID".equals(data.vat().status()) && data.vat().name() != null) {
            // A number-only draft can follow the exact holder returned by VIES into the saved customer.
            return CompanyInput.create(data.vat().name(), null, data.vat().number(), null, false).confirmedKey();
        }
        if (suggestion != null && suggestion.alternative() && suggestion.checkedAt() != null
                && "MATCH".equals(CompanyInput.compare(data.company(), suggestion.company()))) {
            number = suggestion.vatNumber();
        } else if ("VALID".equals(data.vat().status()) && "MATCH".equals(data.vat().nameMatch())) {
            number = data.vat().number();
        }
        if (number == null) return null;
        return CompanyInput.create(data.company(), null, number, null, false).confirmedKey();
    }

    /** Do not transfer a prior typo, submission-specific warning or proposed alternate to the corrected dossier. */
    static Report forConfirmed(Report data, CompanyInput input) {
        if (input.confirmedKey() == null || !input.confirmedKey().equals(confirmedKey(data))) return null;
        if (CompaniesHouse.isCompanyNumber(input)) {
            // A company number is never a VAT certificate, even after a confirmed name match.
            if (!"UNSUPPORTED".equals(data.vat().status())) return null;
            return new Report(input.company(), data.vat(), data.registry(), data.aiState(), data.activity(), data.founded(),
                    data.turnover(), data.warnings(), data.market(), data.accounts(), null, false, data.analysis(), data.retained());
        }
        Suggestion proposal = data.suggestion();
        Vat old = data.vat();
        boolean alternate = proposal != null && proposal.alternative();
        String holder = alternate ? proposal.company() : old.name();
        Vat checked = new Vat("VALID", input.vat().number(), holder, alternate ? null : old.address(),
                alternate ? proposal.checkedAt() : old.checkedAt(), "MATCH", false, false);
        Suggestion suggestion = proposal == null ? null : new Suggestion(proposal.company(), input.vat().number(),
                proposal.countryCode(), proposal.address(), proposal.postalCode(), proposal.city(),
                proposal.source(), proposal.url(), proposal.checkedAt(), false, null);
        List<String> notes = new ArrayList<>();
        if (data.registry() != null && "INACTIVE".equals(data.registry().situation())) {
            notes.add("Volgens het register is deze onderneming niet actief.");
        }
        return new Report(input.company(), checked, data.registry(), data.aiState(), data.activity(), data.founded(),
                data.turnover(), List.copyOf(notes), data.market(), data.accounts(), suggestion, false, data.analysis(), data.retained());
    }

    static Report fillGaps(Report now, Report prior, Instant previousDate) {
        if (now == null || prior == null || prior.identityConflict() || now.identityConflict()
                || !sameAlternative(now, prior) || !sameRegistration(now.registry(), prior.registry())) return now;
        List<Retained> carried = new ArrayList<>(now.retained());
        var activity = use("Activiteit", now.activity(), prior.activity(), prior, previousDate, carried);
        var market = use("Klanten", now.market(), prior.market(), prior, previousDate, carried);
        var founded = use("Startjaar", now.founded(), prior.founded(), prior, previousDate, carried);
        var turnover = now.turnover();
        if (turnover == null || prior.turnover() != null && turnover.year() < prior.turnover().year()) {
            turnover = use("Jaaromzet", null, prior.turnover(), prior, previousDate, carried);
        }
        var books = now.accounts();
        if (books.isEmpty() || !prior.accounts().isEmpty() && books.getFirst().year() < prior.accounts().getFirst().year()) {
            books = use("Jaarcijfers", null, prior.accounts().isEmpty() ? null : prior.accounts(), prior, previousDate, carried);
            if (books == null) books = List.of();
        }
        Analysis info = now.analysis(), before = prior.analysis();
        if (before != null && !before.byName()) {
            if (info == null) info = use("Bedrijfsprofiel", null, before, prior, previousDate, carried);
            else info = new Analysis(
                    use("Aanbod", info.products(), before.products(), prior, previousDate, carried),
                    use("Verkoopkanalen", info.channels(), before.channels(), prior, previousDate, carried),
                    use("Werkgebied", info.reach(), before.reach(), prior, previousDate, carried),
                    info.nameActivity(), activity == null ? info.modelActivity() : null,
                    info.opportunity(), info.question(), info.byName(), info.accountsSearched(),
                    profile(info.profile(), before.profile(), prior, previousDate, carried), null);
        }
        if (carried.equals(now.retained())) return now;
        return new Report(now.company(), now.vat(), now.registry(), now.aiState(), activity, founded, turnover,
                now.warnings(), market, books, now.suggestion(), false, info, carried);
    }

    /** Separate history for a differing legal name. Only the exact same, still verified holder may be shown. */
    static Report retainHolder(Report now, Report prior, Instant previousDate) {
        if (!now.identityConflict() || !prior.identityConflict() || now.vat().countryMismatch() || now.vat().fromMessage()
                || !"VALID".equals(now.vat().status()) || !"MATCH".equals(CompanyInput.compare(now.vat().name(), prior.vat().name()))
                || prior.analysis() == null || prior.analysis().holder() == null || now.analysis() != null && now.analysis().holder() != null
                || !prior.analysis().holder().number().equals(now.vat().number())) return now;
        Analysis current = now.analysis();
        if (current == null) current = new Analysis(null, null, null, null, null, null, null, true, false, null, null);
        var original = prior.retained().stream().filter(entry -> entry.field().equals("Btw-houder")).findFirst()
                .orElse(new Retained("Btw-houder", previousDate));
        return new Report(now.company(), now.vat(), now.registry(), now.aiState(), null, null, null, now.warnings(),
                null, List.of(), null, true, current.withHolder(prior.analysis().holder()), List.of(original));
    }

    private static Profile profile(Profile now, Profile old, Report prior, Instant at, List<Retained> kept) {
        if (old == null) return now;
        if (now == null) return use("Online profiel", null, old, prior, at, kept);
        var links = new ArrayList<>(now.links());
        for (Presence item : old.links()) {
            if (links.size() >= 8) break;
            if (links.stream().noneMatch(entry -> entry.label().equals(item.label()) || entry.url().equals(item.url()))) {
                links.add(use("Online · " + item.label(), null, item, prior, at, kept));
            }
        }
        return new Profile(use("Positionering", now.positioning(), old.positioning(), prior, at, kept),
                use("Doelgroep", now.audience(), old.audience(), prior, at, kept),
                use("Online profiel", now.online(), old.online(), prior, at, kept), links,
                now.context(), now.consideration(), now.nextStep(), now.searched(),
                use("Activiteitscode", now.classification(), old.classification(), prior, at, kept),
                use("Inschrijving", now.registration(), old.registration(), prior, at, kept),
                use("Rechtsvorm", now.legalForm(), old.legalForm(), prior, at, kept),
                dossier(now.dossier(), old.dossier(), prior, at, kept));
    }

    private static Dossier dossier(Dossier now, Dossier old, Report prior, Instant at, List<Retained> kept) {
        if (old == null) return now;
        if (now == null) return use("Handelsprofiel", null, old, prior, at, kept);
        if (old.findings().isEmpty()) return now;
        var findings = new ArrayList<>(now.findings());
        var references = new ArrayList<>(now.references());
        for (var item : old.findings()) {
            if (findings.size() >= 10) break;
            if (findings.stream().anyMatch(current -> current.label().equals(item.label())
                    || current.fact().text().equalsIgnoreCase(item.fact().text()))) continue;
            // Do not mix old conclusions, volatile dates or sales conditions with a new complete check.
            if (!now.partial() && !now.findings().isEmpty() && !"KVK-nummer".equals(item.label())) continue;
            if ("Ontwikkelingen".equals(item.label())) continue;
            findings.add(use("Handel · " + item.label(), null, item, prior, at, kept));
            if (references.stream().noneMatch(entry -> entry.url().equals(item.fact().url())))
                references.add(new Presence(item.label(), item.fact().source(), item.fact().url()));
        }
        return new Dossier(findings, now.role(), now.testOffer(), now.followUp(), now.localQuestion(), now.translation(),
                now.language(), references, now.sourcesRead(), now.partial(), now.directory());
    }

    private static boolean sameRegistration(Registry left, Registry right) {
        return left == null || right == null || left.registration() == null || right.registration() == null
                || left.registration().equals(right.registration());
    }

    private static boolean sameAlternative(Report left, Report right) {
        String a = left.suggestion() != null && left.suggestion().alternative() ? left.suggestion().vatNumber() : null;
        String b = right.suggestion() != null && right.suggestion().alternative() ? right.suggestion().vatNumber() : null;
        return java.util.Objects.equals(a, b);
    }

    private static <T> T use(String label, T current, T previous, Report prior, Instant at, List<Retained> kept) {
        if (current != null || previous == null) return current;
        Instant origin = prior.retained().stream().filter(entry -> entry.field().equals(label)
                        || entry.field().equals("Bedrijfsprofiel") && List.of("Aanbod", "Verkoopkanalen", "Werkgebied").contains(label))
                .map(Retained::checkedAt).findFirst().orElse(at);
        kept.removeIf(old -> old.field().equals(label));
        kept.add(new Retained(label, origin));
        return previous;
    }
}
