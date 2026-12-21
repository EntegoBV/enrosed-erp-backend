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

    /** Only independent VIES confirmation of both the number and matching name can make a second lookup key. */
    static String confirmedKey(Report data) {
        if (data == null || data.identityConflict() || data.vat().fromMessage()) return null;
        Suggestion suggestion = data.suggestion();
        String number = null;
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
                    info.opportunity(), info.question(), info.byName(), info.accountsSearched());
        }
        if (carried.equals(now.retained())) return now;
        return new Report(now.company(), now.vat(), now.registry(), now.aiState(), activity, founded, turnover,
                now.warnings(), market, books, now.suggestion(), false, info, carried);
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
