package be.enrosed.publicform;

/** Separate rate-limit surfaces; previews never share a submission budget. */
public enum PublicFormAction {
    QUOTE_PREVIEW(60, 60),
    /** The load plan of the quote page, asked on basket changes: a budget of its own, so it never eats the estimates'. */
    QUOTE_LOAD(300, 60),
    QUOTE_SUBMIT(5, 3_600),
    CONTACT_SUBMIT(10, 3_600),
    ACCOUNT_REQUEST_SUBMIT(5, 3_600),
    ACCOUNT_LINK_REQUEST(5, 3_600),
    ACCOUNT_LOGIN(20, 900),
    /** Shared by inspecting an invitation link and activating it. */
    ACCOUNT_ACTIVATE(20, 3_600),
    /** Counted per account through checkKey, never per IP. */
    ACCOUNT_QUOTE_READ(120, 3_600),
    ACCOUNT_QUOTE_SUBMIT(10, 3_600),
    /** Staff notices about login requests, one global key per window (checkKey). */
    ACCOUNT_NOTICE_HOUR(6, 3_600),
    ACCOUNT_NOTICE_DAY(20, 86_400),
    /** One solved challenge buys one call on the account forms together (checkKey). */
    ACCOUNT_CHALLENGE(1, 86_400),
    /** Website orders of a logged-in customer; the per-account budgets go through checkKey. */
    ACCOUNT_ORDER_READ(240, 3_600),
    /** The capability probe of the quote page has a budget of its own, so browsing never starves it. */
    ACCOUNT_ORDER_DEFAULTS(600, 3_600),
    ACCOUNT_ORDER_WRITE(20, 3_600),
    ACCOUNT_ORDER_PDF(30, 3_600),
    /** A logged-in customer's own prices for the product pages; per account through checkKey, never per IP. */
    ACCOUNT_PRICE_READ(600, 3_600),
    /** Password sign-in of a partner portal login, per username through checkKey (20 per 15 minutes). */
    PARTNER_LOGIN(20, 900),
    /** Raw staff password checks only. Signed sessions never spend this budget. */
    STAFF_LOGIN(60, 900),
    /** The partner portal's customer search (a buyer of a direct sale), per login through checkKey (300 a day). */
    PARTNER_CUSTOMER_SEARCH(300, 86_400);

    private final int ipLimit;
    private final long windowSeconds;

    PublicFormAction(int ipLimit, long windowSeconds) {
        this.ipLimit = ipLimit;
        this.windowSeconds = windowSeconds;
    }

    public int ipLimit() {
        return ipLimit;
    }

    public long windowSeconds() {
        return windowSeconds;
    }

    public int emailLimit() {
        return switch (this) {
            case QUOTE_PREVIEW, QUOTE_LOAD, ACCOUNT_LINK_REQUEST, ACCOUNT_LOGIN, ACCOUNT_ACTIVATE,
                 ACCOUNT_QUOTE_READ, ACCOUNT_NOTICE_HOUR, ACCOUNT_NOTICE_DAY, ACCOUNT_CHALLENGE,
                 ACCOUNT_ORDER_READ, ACCOUNT_ORDER_DEFAULTS, ACCOUNT_ORDER_WRITE, ACCOUNT_ORDER_PDF,
                 ACCOUNT_PRICE_READ, STAFF_LOGIN, PARTNER_LOGIN, PARTNER_CUSTOMER_SEARCH -> 0;
            case ACCOUNT_QUOTE_SUBMIT -> 10;
            default -> 3;
        };
    }
}
