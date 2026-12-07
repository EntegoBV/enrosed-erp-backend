package be.enrosed.contact;

import java.time.Instant;

/**
 * The shapes of /api/contacts; field names follow the frontend contract (core/api/contacts-api.ts) exactly.
 * ContactDtos in this package belongs to the website's contact form, which is something else.
 */
public final class BusinessContactDtos {
    private BusinessContactDtos() {}

    /** email: one or more addresses, lower case, separated by a comma and a space. language: two lower-case letters. */
    public record Contact(long id, String name, String person, String role, String email, String phone,
                          String language, String notes, Instant createdAt, Instant updatedAt) {}

    /** Only the name is required; what is left out or blank is stored as "not known". */
    public record ContactInput(String name, String person, String role, String email, String phone, String language,
                               String notes) {}
}
