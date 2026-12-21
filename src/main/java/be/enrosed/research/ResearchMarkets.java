package be.enrosed.research;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static be.enrosed.research.CompanyResearch.*;

/** Query vocabulary is selected locally. A portal for manual verification is not a source of facts. */
final class ResearchMarkets {
    private ResearchMarkets() {}

    record Market(String language, String products, String registration, String publicName, String portal) {
        Market(String language, String products, String registration) {
            this(language, products, registration, null, null);
        }
        Presence directory() {
            if (portal == null) return null;
            return new Presence(publicName, URI.create(portal).getHost().replaceFirst("^www\\.", ""), portal);
        }
    }

    private static final Market INTERNATIONAL = new Market("Engels", "about us catalogue services stores wholesale delivery brands suppliers",
            "company register incorporation date published annual accounts turnover legal name");
    private static final Map<String, Market> COUNTRIES = Map.ofEntries(
            Map.entry("NL", new Market("Nederlands", "over ons assortiment webshop afnemers verkooppunten levering showroom leveranciers",
                    "kvk nummer handelsregister opgericht jaarrekening omzet SBI groothandel",
                    "KVK Handelsregister", "https://www.kvk.nl/zoeken/")),
            Map.entry("BE", new Market("Nederlands", "over ons assortiment groothandel verkooppunten webshop livraison grossiste",
                    "ondernemingsnummer jaarrekening jaaromzet activité BCE KBO", "KBO Public Search",
                    "https://kbopub.economie.fgov.be/kbopub/zoeknummerform.html")),
            Map.entry("FR", new Market("Frans", "qui sommes-nous catalogue produits professionnels vente en gros livraison points de vente",
                    "SIREN SIRET code NAF date de création chiffre d'affaires comptes annuels",
                    "Annuaire des Entreprises", "https://annuaire-entreprises.data.gouv.fr/")),
            Map.entry("GB", new Market("Engels", "about products suppliers stockists wholesale distribution marketplaces fulfilment partners",
                    "Companies House company number incorporated SIC filing history turnover accounts",
                    "Companies House", "https://find-and-update.company-information.service.gov.uk/")),
            Map.entry("IE", new Market("Engels", INTERNATIONAL.products(), "CRO company number incorporation accounts turnover")),
            Map.entry("IT", new Market("Italiaans", "chi siamo prodotti catalogo ingrosso rivenditori fornitori negozi spedizioni",
                    "partita IVA ATECO attività prevalente data di iscrizione costituzione fatturato bilancio",
                    "Registro Imprese", "https://www.registroimprese.it/")),
            Map.entry("DE", new Market("Duits", "Über uns Sortiment Großhandel Fachhandel Filialen Lieferanten Versand",
                    "Impressum Handelsregister HRB gegründet Umsatz Jahresabschluss",
                    "Unternehmensregister", "https://www.unternehmensregister.de/de")),
            Map.entry("AT", new Market("Duits", "Über uns Sortiment Großhandel Filialen Standorte Vertrieb Abholung",
                    "Firmenbuch FN Gründung Jahresumsatz Bilanz Unternehmensgegenstand")),
            Map.entry("CH", new Market("Duits", "Produkte Händler Standorte Grosshandel catalogue grossiste",
                    "Zefix Handelsregister UID registre du commerce Gründung Umsatz")),
            Map.entry("TR", new Market("Turks", "hakkımızda ürünler katalog toptan bayiler mağazalar satış ihracat tedarikçi",
                    "ticaret sicili şirket unvanı MERSİS kuruluş tarihi faaliyet konusu ciro bilanço",
                    "Türkiye Ticaret Sicili Gazetesi", "https://ticaretsicil.gov.tr/")),
            Map.entry("GR", new Market("Grieks", "εταιρεία προϊόντα κατάλογος χονδρική καταστήματα δίκτυο διανομής",
                    "ΓΕΜΗ ΑΦΜ δραστηριότητα ίδρυση κύκλος εργασιών οικονομικές καταστάσεις",
                    "ΓΕΜΗ · bedrijfsregister", "https://www.gov.gr/en/services/1000994/stoikheia-demosiotetas-emporikon-epicheiriseon-eggegrammenon-sto-geme")),
            Map.entry("ES", new Market("Spaans", "quiénes somos catálogo mayorista proveedores distribuidores tiendas envío",
                    "CIF NIF registro mercantil CNAE fecha constitución facturación cuentas anuales")),
            Map.entry("PT", new Market("Portugees", "quem somos produtos catálogo grossista revenda distribuidores lojas entregas",
                    "NIPC NIF CAE data de constituição volume de negócios contas anuais")),
            Map.entry("RO", new Market("Roemeens", "despre noi produse distribuitor en-gros magazine livrare importator",
                    "CUI cod CAEN activitate înființare cifră de afaceri bilanț")),
            Map.entry("DK", new Market("Deens", "om os produkter grossist forhandlere butikker sortiment levering",
                    "CVR branche stiftet omsætning årsregnskab")),
            Map.entry("PL", new Market("Pools", "o nas produkty hurtownia dystrybucja katalog sklepy dostawa",
                    "KRS NIP REGON PKD założenie przychody sprawozdanie finansowe")),
            Map.entry("SK", new Market("Slowaaks", "o nás produkty veľkoobchod predajne distribúcia",
                    "IČO DIČ obchodný register vznik činnosť tržby účtovná závierka")),
            Map.entry("CZ", new Market("Tsjechisch", "o nás produkty velkoobchod prodejny distribuce katalog",
                    "IČO DIČ ARES založení obrat účetní závěrka")),
            Map.entry("RS", new Market("Servisch", "o nama proizvodi veleprodaja prodavnice distribucija",
                    "APR PIB datum osnivanja delatnost prihodi finansijski izveštaj")),
            Map.entry("AE", new Market("Engels", "UAE distributor brands catalogue wholesale stockists Dubai import export منتجات تجارة الجملة",
                    "UAE trade licence registration business activity تأسيس الشركة financial statements")),
            Map.entry("MA", new Market("Frans", "Maroc produits grossiste catalogue distribution importateur points de vente",
                    "OMPIC ICE registre du commerce création activité chiffre d'affaires")),
            Map.entry("EG", new Market("Arabisch", "شركة من نحن موزع منتجات مستورد توريد wholesale Egypt",
                    "السجل التجاري تاريخ تأسيس نشاط الشركة مبيعات Egypt business register")),
            Map.entry("US", new Market("Engels", "company products stockists wholesale retailers distribution suppliers",
                    "corporation business registration incorporation SEC annual report net sales")),
            Map.entry("ZA", new Market("Engels", "South Africa wholesale distributor products shops catalog stockists",
                    "CIPC enterprise registration incorporation annual turnover")),
            Map.entry("SE", new Market("Zweeds", "om oss sortiment butiker återförsäljare grossist leverans",
                    "organisationsnummer bolagsverket omsättning årsredovisning")),
            Map.entry("NO", new Market("Noors", "om oss produkter grossist butikker forhandler distribusjon",
                    "organisasjonsnummer brønnøysundregistrene driftsinntekter stiftelsesdato årsregnskap",
                    "Brønnøysundregistrene", "https://virksomhet.brreg.no/en/oppslag/enheter")),
            Map.entry("FI", new Market("Fins", "yritys tuotteet tukkukauppa myymälät jälleenmyyjät",
                    "Y-tunnus kaupparekisteri liikevaihto perustettu tilinpäätös")),
            Map.entry("HU", new Market("Hongaars", "rólunk termékek nagykereskedés üzletek forgalmazó",
                    "cégjegyzékszám adószám alapítás árbevétel beszámoló"))
    );

    static Market forCompany(CompanyInput input) {
        String code = country(input);
        Market known = COUNTRIES.get(code);
        if (known == null) known = INTERNATIONAL;
        if (known.portal() == null && Set.of("AT","BG","CY","CZ","DK","EE","ES","FI","HR","HU","IE","LT","LU","LV",
                "MT","PL","PT","RO","SE","SI","SK").contains(code)) {
            return new Market(known.language(), known.products(), known.registration(), "Europese handelsregisters",
                    "https://e-justice.europa.eu/topics/registers-business-insolvency-land/business-registers-search-company-eu/general-information-find-company_en");
        }
        return known;
    }

    static String country(CompanyInput input) {
        if (!input.country().isBlank()) return input.country();
        if (input.vat().problem() != null) return "";
        return switch (input.vat().prefix()) { case "EL" -> "GR"; case "XI" -> "GB"; default -> input.vat().prefix(); };
    }

    static void apply(Map<String, Object> query, CompanyInput input) {
        String country = country(input);
        if (country.isBlank()) return;
        var market = forCompany(input);
        query.put("land", country);
        query.put("landnaam", new Locale.Builder().setRegion(country).build().getDisplayCountry(Locale.ENGLISH));
        query.put("taal", market.language());
        query.put("zoektermenHandel", market.products());
        query.put("zoektermenRegister", market.registration());
    }
}
