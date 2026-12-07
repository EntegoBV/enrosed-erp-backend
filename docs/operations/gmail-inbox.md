# Gmail in het ERP: eenmalige instelling

The mail app beside the ERP (`/mail`, its settings at `/mail/instellingen`) reads the company's Gmail mailboxes through the Gmail API. Google only lets an app
do that after a one-time setup in the Google Cloud console of the Enrosed Workspace organisation. This page is that
setup, step by step. Until it is done, the mail settings screen says Google is not configured; the example mailbox
("Voorbeeldmailbox") works without it locally only (dev profile, or `INBOX_DEMO=true`). Since 2026-12-07 it is no
longer offered on the Railway test environment, and where it is not offered an example mailbox made earlier is removed
at start-up.

## 1. A Cloud project inside the Workspace organisation

1. Sign in at https://console.cloud.google.com with a Workspace administrator account of Enrosed.
2. Top bar › project picker › **New project**. Name: `Enrosed ERP`. Organisation: the Enrosed Workspace organisation
   (not "No organisation"). Create it and select it.

## 2. Enable the Gmail API

APIs & Services › Library › search **Gmail API** › **Enable**.

## 3. OAuth consent screen

APIs & Services › OAuth consent screen (in the newer console: Google Auth Platform › Branding / Audience):

- **User type: Internal**. Only accounts of the Enrosed organisation can connect; Google's app review is not needed.
- App name `Enrosed ERP`, support e-mail and developer contact: an Enrosed address.
- Scopes (Data access): add `https://www.googleapis.com/auth/gmail.modify`. This lets the ERP read mail, change the
  read and star marks and send mail; it cannot delete mail permanently or change settings.

## 4. OAuth client

APIs & Services › Credentials › **Create credentials › OAuth client ID**:

- Application type: **Web application**, name `Enrosed ERP backend`.
- **Authorised redirect URIs**: exactly the address the mail settings screen (`/mail/instellingen`) shows under "Redirect-URI" (on Railway it is
  `https://<backend domain>/api/inbox/oauth/google/callback`). One per environment that should connect mailboxes.
- Create. Copy the **Client ID** and the **Client secret** (the secret is shown once; download the JSON if you like and
  keep it in the password manager, never in the repository).

## 5. Admin console (only if Google asks)

If connecting a mailbox says the app is blocked: https://admin.google.com › Security › Access and data control ›
**API controls** › Manage third-party app access › configure the `Enrosed ERP` client ID as **Trusted**.

## 6. The three Railway variables

On the backend service of the environment (production and, if wanted, test), set:

| Variable | Value |
| --- | --- |
| `INBOX_GOOGLE_CLIENT_ID` | the Client ID from step 4 |
| `INBOX_GOOGLE_CLIENT_SECRET` | the Client secret from step 4 |
| `INBOX_TOKEN_KEY` | a long random string, at least 32 characters (for example 48 letters and digits from the password manager's generator) |

The token key encrypts the stored Google refresh tokens and signs the connection request. Keep it in the password
manager. Changing it later makes every stored connection unreadable: each mailbox then has to be connected again.

**Test and production must have different `INBOX_TOKEN_KEY` values.** The stored tokens are also bound to the
environment (`RAILWAY_ENVIRONMENT_NAME`): a copy of the production database on test can never read the production
tokens, so test never acts on the real mailboxes. A mailbox copied along with the database shows "Opnieuw koppelen"
on test ("De opgeslagen koppeling hoort bij een andere omgeving of sleutel") and nothing is sent to Google for it, not
even a revoke; connect it again there only if test really should read it.
The names are listed in `.railway/railway.ts`; values are never written in the repository. Redeploy (or restart) the
backend afterwards.

Optional: `INBOX_GOOGLE_REDIRECT_URI` when the backend is reached under another address than `RAILWAY_PUBLIC_DOMAIN`;
`INBOX_OWN_DOMAINS` (default `enrosed.com,enrosed.be`) for the domains that count as our own.

## 7. Connect each mailbox

Mail › Instellingen (`/mail/instellingen`) › **Mailbox koppelen**. Google asks which account to use and to allow access; choose the
mailbox (for example verkoop@enrosed.be) and allow. The browser comes back to `/mail/instellingen?koppeling=ok` ("gekoppeld"); `geweigerd` when access was refused, `fout` otherwise. Repeat for
every mailbox, each time signed in to Google as that mailbox (or as a user who can sign in to it).

The first sync starts within a minute: new mail at once, older mail (the last 180 days) in the background, 50
conversations per minute. Older conversations open with their text read from Gmail on first open.

The staff member who connects a mailbox owns it in the ERP: only they can change its visibility (whole team or only
themselves), its signature and name, or remove it.

## What breaks a connection, and how to repair it

The mailbox shows "Opnieuw koppelen" with a sentence why. Causes:

- The Google password of that mailbox was changed, or an administrator signed it out everywhere.
- The access was removed in the Google account (Security › Third-party apps) or in the Admin console.
- The OAuth client secret was renewed or the client deleted in the Cloud console (then also update the variable).
- `INBOX_TOKEN_KEY` was changed, or the database was copied to another environment.
- The account was suspended or deleted.

Repair: Mail › Instellingen › **Mailbox koppelen** again with the same account. The mailbox keeps all its conversations, states
and links; only the connection is renewed. If Google answers without lasting access ("Google gaf geen blijvende
toegang"), remove the ERP's access in that Google account (myaccount.google.com › Security › Third-party apps) and
connect again.

Removing a mailbox in the ERP gives the access back to Google and deletes its conversations from the ERP (not from
Gmail).
