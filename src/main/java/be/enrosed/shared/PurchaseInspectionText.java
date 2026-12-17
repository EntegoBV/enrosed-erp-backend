package be.enrosed.shared;

import java.util.Map;

/** The two document languages supported by the inspection worksheet. */
public final class PurchaseInspectionText {
    private PurchaseInspectionText() {}

    private static final Map<Language, Map<String, String>> TEXT =
            TranslationCsv.load("/i18n/purchase-inspection.csv");

    public static Map<String, String> of(Language language) {
        return TEXT.get(language);
    }
}
