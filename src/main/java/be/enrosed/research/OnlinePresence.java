package be.enrosed.research;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static be.enrosed.research.CompanyResearch.Presence;
import static be.enrosed.research.CompanyWebSearch.*;

/** Only direct, cited business pages. No generated domains, redirects, search URLs or personal profiles. */
final class OnlinePresence {
    private OnlinePresence() {}

    static List<Presence> of(List<Evidence> sources, Selection pick, CompanyInput input, boolean independent) {
        Map<String, Presence> links = new LinkedHashMap<>();
        add(links, at(sources, pick.websiteBron()), "Website");
        add(links, at(sources, pick.webshopBron()), "Webshop");
        if (pick.profielen() != null) {
            for (Integer nr : pick.profielen()) {
                if (nr != null) add(links, at(sources, nr), null);
            }
        }
        String key = CompanyInput.nameKey(input.company());
        if (!independent && !links.containsKey("Website") && key.length() >= 5) {
            for (var item : sources) {
                var parts = item.excerpt().bron().split("\\.");
                if (parts.length < 2 || !CompanyInput.nameKey(parts[0]).equals(key)) continue;
                if (!item.exactEntity() && !CompanyInput.nameKey(item.excerpt().titel()).contains(key)) continue;
                add(links, item, "Website");
                if (links.containsKey("Website")) break;
            }
        }
        return links.values().stream().limit(8).toList();
    }

    private static void add(Map<String, Presence> links, Evidence source, String requested) {
        if (source == null) return;
        URI uri = URI.create(source.url());
        String host = source.excerpt().bron().toLowerCase(Locale.ROOT);
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        if (uri.getRawQuery() != null || uri.getRawFragment() != null || path.contains("..")
                || path.matches(".*(?:/login|/share|/search|/redirect|/url/|/account/|/auth/|\\.pdf$).*")
                || host.matches(".*(?:google\\.|bing\\.|youtube-nocookie|t\\.co$|bit\\.ly$|tinyurl|linktr\\.ee|wikipedia\\.|"
                + "companyweb|dnb\\.com|kompass\\.|opencorporates|registre|register|registro|ufficiocamerale|"
                + "pappers\\.|europa\\.eu|gov\\.|\\.gov$|kvk\\.nl|gouv\\.fr|busibee|gleif\\.|tripadvisor|trustpilot|"
                + "yelp\\.|bloomberg|crunchbase|indeed\\.|glassdoor|pagesjaunes|societe\\.com|infogreffe).*")) return;
        String label = switch (host) {
            case "linkedin.com", "be.linkedin.com", "nl.linkedin.com", "fr.linkedin.com", "it.linkedin.com",
                    "de.linkedin.com", "uk.linkedin.com", "es.linkedin.com" ->
                    path.matches("/company/[\\w.-]+/?") ? "LinkedIn" : null;
            case "facebook.com", "m.facebook.com", "fr-fr.facebook.com", "nl-nl.facebook.com" ->
                    path.matches("/(?:p/|pages/)?[\\w.-]{3,}/?") && !path.contains("profile.php") ? "Facebook" : null;
            case "instagram.com" -> path.matches("/[\\w.-]{2,}/?") && !path.matches("/(?:explore|stories|reels|tv)/?") ? "Instagram" : null;
            case "tiktok.com" -> path.matches("/@[\\w.-]+/?") ? "TikTok" : null;
            case "youtube.com" -> path.matches("/(?:@|channel/|c/)[\\w.-]+/?") ? "YouTube" : null;
            case "pinterest.com", "pinterest.fr", "pinterest.it", "nl.pinterest.com", "be.pinterest.com" ->
                    path.matches("/[\\w.-]{3,}/?") && !path.startsWith("/pin/") ? "Pinterest" : null;
            case "x.com", "twitter.com" -> path.matches("/[\\w-]{2,}/?") ? "X" : null;
            default -> host.matches(".*(?:facebook|youtube|instagram|pinterest|tiktok|linkedin|twitter)\\..*") ? null : requested;
        };
        if (label == null || links.values().stream().anyMatch(link -> link.url().equals(source.url()))) return;
        links.putIfAbsent(label, new Presence(label, host, source.url()));
    }
}
