# Gmail in het ERP: eenmalige instelling

The mail app beside the ERP (`/mail`, its settings at `/mail/instellingen`) reads the company's Gmail mailboxes through the Gmail API. Google only lets an app
do that after a one-time setup in the Google Cloud console of the Enrosed Workspace organisation. This page is that
setup, step by step. Until it is done, the mail settings screen says Google is not configured; the example mailbox
("Voorbeeldmailbox") works without it locally only (dev profile, or `INBOX_DEMO=true`). Since 2026-12-07 it is no
longer offered on the Railway test environment, and where it is not offered an example mailbox made earlier is removed
at start-up. Sections 8 to 11 (2026-12-08) are for running it afterwards: sending from other addresses of a mailbox,
what Claude reads by itself and how to switch that off, what happens when Gmail asks to wait, and why test and
production never sync the same account.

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
even a revoke. Leave it so: test and production must never both sync the same Gmail account (section 11).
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

## 8. Sending from another address of the mailbox (Gmail "Send mail as")

An answer or a new message can leave from another address of the same mailbox, for example emre@enrosed.com or
berat@enrosed.com beside the mailbox's own address. The mail app only offers addresses Gmail itself lets that mailbox
send from, because Gmail silently puts the mailbox's own address in place of any other From.

1. Open Gmail signed in as that mailbox › Settings (gear) › **See all settings** › **Accounts** (on a personal Google
   account: Accounts and Import) › **Send mail as** › **Add another email address**. The name given there is the name
   that stands beside the address in the From.
2. Confirm the address when Google asks for it (it sends a link or a code to that address). An address that is not
   confirmed does not count: the app takes the mailbox's own address and the confirmed ones only.
3. In the mail app: Instellingen › the mailbox's card › **Nu bijwerken**. That reads the list again at once. Without
   it the app reads the list by itself after a sync round once its copy is 12 hours old
   (`INBOX_GMAIL_SEND_AS_REFRESH_HOURS`), and at every new connection.

The addresses then stand on the mailbox card under **Mijn afzender**: each staff member presses the one their new
messages leave from (Gmail's default until they choose). An answer leaves from the address the other side wrote to,
when the mailbox can send as it. An address removed in Gmail leaves the app at the next read.

## 9. Claude reads new mail (the automatic reading)

With `ANTHROPIC_API_KEY` set on the backend (only the owner sets it), each new mail a person sends to a **team**
mailbox is read once by Claude's fast model (`claude-haiku-5-5`): its language, what it is about, one Dutch line for
the chat list, whether it asks for an answer, the Dutch text of a short foreign mail, and, when Claude is sure, which
customer, supplier, prospect or contact it belongs to. Such a link shows as "Automatisch gekoppeld" in the chat;
"Klopt niet" takes it off. Nothing is sent, answered or closed by itself.

What leaves the building for one mail: the sender's name and address, the subject, the mail's own text without the
earlier mail quoted under it (at most 8,000 characters), the company name, and up to 8 relations from the address book
the sender may belong to (name, kind, place or role, contact person). Never attachments. Never read: private
mailboxes, automatic mail (newsletters, notifications), mail older than 3 days, the old mail of a mailbox that was
just connected. At most 6 mails a minute and 300 a day; the settings show how many were read today. Apart from this,
Claude only gets what a person clicks for (Vertaal, Concept van Claude, Samenvatten): the mail or the text at hand.

**ERP-gegevens in a concept or a rework (since 2026-12-10).** When a person asks Claude to write or rework a mail in a
chat that is linked to a customer, prospect or supplier, the question also carries a short summary of what the ERP
holds about that one relation: name, language, status and since when; a customer's open quotes, open orders (with the
delivery week the document shows), unpaid invoices (amount open, due date) and the prices agreed with that customer for
products the mail or the text names; a supplier's open purchase orders (number, status, expected arrival). At most
about 1,500 tokens, newest first. Never cost prices, margins, purchase amounts, internal notes or anything of another
customer. Claude is told to use these facts only when the mail is about them, to copy numbers and dates exactly, and
never to promise a price or date that is not there; the draft is still only a concept a person reads before sending.
The Claude sheet shows what goes along under **ERP-gegevens** and that switch turns it off for one question. A chat
without a relation, or linked to a contact (accountant, carrier), gets none.

To switch it off:

- For the whole team: Mail › Instellingen › Claude › **Nieuwe mail laten lezen door Claude**. Any staff member can
  turn it off or on again; the change stands in the Logboek.
- On the server: `INBOX_AI_AUTO=false` on the backend service; the switch in the app can then not be turned on.
  Without `ANTHROPIC_API_KEY` there is no AI help at all.
- The bounds have their own variables: `INBOX_AI_AUTO_PER_TICK` (6), `INBOX_AI_AUTO_DAILY_MAX` (300),
  `INBOX_AI_AUTO_DAYS` (3).

None of the variables named in sections 8 to 10 (`INBOX_AI_*`, `INBOX_GMAIL_*`) is listed in `.railway/railway.ts`.
Add the name there before the next `railway config apply`, or the plan will want to delete the variable again.

## 10. When Gmail asks to wait (rate limits and the sync warning)

Gmail limits how much one account may ask at the same time and per minute. The app keeps at most 3 calls to Google
per mailbox at once (the sync and the screens together, `INBOX_GMAIL_MAX_CONCURRENT`), pauses briefly between the
conversations of a sync round, and tries a refused read again after the wait Google names, else after 1, 2 and 4
seconds. A send is never tried twice: when it is unclear whether a mail left, the app says "De mail is mogelijk toch
vertrokken. Kijk in Verzonden voor je opnieuw verstuurt."

A sync round that fails makes that mailbox wait 1, 2, 4, 8, then 15 minutes before its next round; a round that works
ends the wait. Only after three failed rounds in a row does the mailbox card show one quiet line, for example "Gmail
vroeg om even te wachten; de volgende poging volgt vanzelf." It goes away after the next good round, and the mail
already read stays usable meanwhile. "Nu bijwerken" during such a wait answers "Het bijwerken mislukte; de volgende
poging volgt vanzelf rond HH:mm. Druk nog eens om het nu te proberen."; a second press tries at once.

Nothing needs doing for a short warning. If it stays for hours: check that no other environment or tool syncs the
same account (section 11), and look in the backend log for lines like "Inbox: synchroniseren van mailbox 3 mislukt
(RATE_LIMITED, status 429, reden rateLimitExceeded, Retry-After 30 s); 4 keer op rij, de volgende poging na ...". A
`Retry-After` of hours is a daily quota: it passes by itself. "Opnieuw koppelen" on the card instead of the quiet
line means the connection itself is gone (below).

## 11. One Gmail account, one environment

Test and production must never both sync the same Gmail account. Gmail's limits are per account, so two environments
reading one mailbox share them and push each other into the warning above; read and star marks set in one come back
in the other; Claude would read each new mail twice (twice the cost, two daily budgets); and removing the mailbox on
one side gives the access back to Google, which can end the other side's connection as well. A production mailbox
copied to test with the database stays "Opnieuw koppelen" there (section 6): leave it so. If test should read Gmail,
connect an account there that production does not sync.

## 12. One mail, only the writer's words (round 9)

Since round 9 every mail that is stored is taken apart: the bubble shows only what that person wrote in it; the
earlier mails it carries (an Outlook or iPhone answer with the whole conversation under it, a forward) become parts of
their own, and a signature block or a legal footer is taken off. "Volledige mail" always shows the mail as it came.
When the cleaner is not sure (answers typed between the quoted lines, "zie hieronder in het rood", automatic mail) it
takes nothing off.

Three variables, none of which needs setting:

| Variable | Default | Meaning |
|---|---|---|
| `INBOX_CLEAN_ENABLED` | `true` | New mail is taken apart. `false`: new mail is stored as before round 9 (the mail app keeps working; nothing needs undoing). |
| `INBOX_CLEAN_BACKFILL` | `true` | The pass that takes apart the mail stored before, newest first, without asking Gmail anything. `false` stops it where it is. |
| `INBOX_CLEAN_BACKFILL_BATCH` | `200` | Mails per minute for that pass. |

The pass runs by itself after a deploy (since the release of 2026-12-10). A newer cleaner splits again what an older
one wrote: the pass takes every stored body whose version (`chain_v`) is older than the cleaner's, so after the deploy
of version 3 (long Outlook answers no longer stay one block with every earlier mail and signature in it; an answer of
only a file no longer reads as the signature, and a short note above an Outlook signature stays the mail's words) it
takes every mail stored before, also what the old backend stores during the switch.

**Version 4 (2026-12-10, broken letters such as "GÃ¶nderen" for "Gönderen" or "â€“" for "–").** Some mail programs
(Outlook with a Gmail account, Turkish Windows) declare an old charset (iso-8859-*, windows-125*, us-ascii) for text
that is UTF-8, and some send text that was read wrongly once already. New mail: a part whose declared charset is such
a one-byte charset and whose bytes are valid UTF-8 is read as UTF-8; text that holds UTF-8 read as windows-1252 or
ISO-8859-1 is read back, but only when the whole text is such text, so a genuine "Café", "SÃO PAULO" or a German "Ä"
never changes. Stored mail: the pass takes every row again (version 4, the rows kept whole included), repairs the
stored body (HTML, text, the quoted text and Gmail's first words) the same way before it splits it, and keeps the
repaired text also when the mail stays whole. A letter that the wrong read had lost already (a "?" in a diamond) stays
lost; only the closing quote ” is put back. Turkish Outlook's "Gönderen:" is now known as the sender of an earlier
mail, so that part names who wrote it. What to see in the Railway log:

- At the start: "Inbox clean pass on (INBOX_CLEAN_BACKFILL): 1234 stored bodies wait to be split again by version 4,
  up to 200 a minute, newest first".
- Every minute while mail waits, one line per batch: "Inbox clean pass: 190 split again, 10 kept whole, 7 repaired,
  1034 waiting", down to 0 (about 200 a minute: 10,000 mails take under an hour). "repaired" counts the mails whose
  broken letters were put right.
- When a batch kept mails whole, one more line with at most five of them: "Inbox clean pass: kept whole, the first
  line the check could not place (shape only): mail 123 lost (check) rest "Aaaaaaa: Aaaa aaaa <aaaa@aaaa.aaa>"
  [MsoNormal divRplyFwdMsg]; ...". The shape writes every letter as a or A and every digit as 9 (never a word of the
  mail); own, rest, part or plain-only says where that line stood (the writer's own part, below the cut, inside an
  earlier mail, only in the plain-text part), and the names in brackets are the mail programs' marks the HTML carries.
- Then: "Inbox clean pass: nothing waits for version 4; the next look in 30 minutes". From then on it looks every half
  hour, which costs one small count; a mail that waits again (stored by an old backend) is taken at the next look.

**Version 5 (2026-12-10, mails kept whole "plain-only").** After version 4 some mails still showed the whole chain in
one bubble: the kept-whole line said `plain-only`, so the only line the check could not place stood in the plain-text
part alone, and it was the plain part's way of writing something the HTML has as markup: Outlook's "[logo_name]" for a
picture, Gmail's "*site <http://...>*" for a bold link, an address or phone number the HTML holds in a link (or with
other spacing), a line a wrap cut in two. Those no longer keep a mail whole; a real word that stands only in the plain
part still does. The pass takes every stored row again (version 5, the kept-whole ones included); the log lines are
the same as above with "version 5". Mails kept whole for another reason (own, rest, part) are not affected.

**Version 6 (2026-12-10).** Three more plain-part shapes no longer keep a mail whole: a phone link whose target Outlook
writes as a bare URL-encoded number ("Tel + 32 (0) 47 1234567 <+32%2047%20...>", also callto:, sip:, skype:), a line
with a phone number, e-mail or web address whose numbers and words all stand in the HTML (in another grouping, "+32 (0)
47" as "+32 47", a word only in a picture's alt), and Outlook's "[Afbeelding verwijderd door afzender.]" / "[Image
removed by sender.]" (nine languages). The pass takes every row again; the log lines say "version 6".

**Version 7 (2026-12-11).** Also "[image: Afbeelding verwijderd door afzender.]"; the log lines say "version 7".
- A mail whose cleaning goes wrong stays as it was: the per-mail line "mail N kept whole (lost ...)" (the check found a
  line that would get lost) is written at DEBUG only since version 4 (the batch line counts it), "mail N kept as it was
  (its split failed: ...)" at WARN: the mail is then shown whole, as before round 9, and is not tried again. "mail N
  waits for the next run (...)" means the database did not take it at that moment (a lock, a lost connection, a
  restart): nothing of it changed and the next run tries again. Only numbers and kinds of errors are logged, never
  words of a mail.

Each batch is its own transaction: a restart or a deploy in the middle loses nothing (the batch that was running is
simply done again). To look at what the pass would do without it writing: `GET /api/inbox/maintenance/clean?dry=20`
(signed in as staff) answers per mail the state before and after, the length of the own words before and after and
whether every line was kept (`lossless`). `POST /api/inbox/maintenance/clean` with `{"limit": 200}` does a batch by
hand. To stop the pass: set `INBOX_CLEAN_BACKFILL=false` (the backend restarts with the variable); every start then
writes "Inbox clean pass off (INBOX_CLEAN_BACKFILL=false): N stored bodies wait ..." and, while mail waits, the dry run
of the newest 50 ("Inbox clean dry run on the newest 50 of 1234 stored bodies the pass would split again: states
{SPLIT=12, NONE=38}, lossless 50, ..."). A variable set in Railway belongs in `.railway/railway.ts` before the next
`railway config apply`. A kept Dutch translation stays when the words did not change (version 4 compares them with the
broken letters repaired on both sides), also when the pass only takes a signature or footer off them (a mail from before round 9 was translated whole, signature included); it goes only when
the bubble's words gained words or the old text held an earlier mail ("Vertaal" makes it again). A mail that went out
always keeps it: there it is the writer's own Dutch, sent with "Vertaal".

**Words below a photo or a PDF (2026-12-22).** Mail stored before this release can miss the words under a picture. From ten
minutes after the start the server reads the stored mails of the last year that have a file, or no words, once more: at
most 20 a minute, newest first, and only once per mailbox. The log says how many got their words back ("stored mails read
again"). `INBOX_PIECES_ENABLED=false` stops it where it is; nothing else changes. Nothing is marked read.

## 13. Pictures and PDFs as thumbnails (round 9)

The mail app shows pictures and the first page of PDFs as small previews. The first time a preview is asked, the
backend reads the file from Gmail once and keeps two small JPEGs of it in the database (table `inbox_thumb`, about
10 to 40 kB each); every later look costs no Gmail call. A file that cannot get a preview (another type, a picture over
14 MB or 40 megapixels, a WebP larger than Full HD, a PDF over 10 MB or one that takes longer than 6 seconds, a damaged
file) shows as a tile with its name; that is final for that file. Files of up to about 28 MB can be read from Gmail
(downloaded; forwarded as long as the forward's files together stay within 25 MB); before the release of 2026-12-10 a
file over about 15 MB could not be read at all.

- Switch: `INBOX_THUMBS_ENABLED` (default `true`). `false` stops making previews at once (the apps show tiles); the
  ones made stay in the table. Set it as a Railway variable only when previews cause trouble, and add it to
  `.railway/railway.ts` before the next `railway config apply`.
- Previews of files that are gone are removed once a day; removing a mailbox removes its previews with it.
- To empty the table by hand (it fills again when previews are asked): `delete from inbox_thumb;`.
- Memory: at most two previews are made at a time (one of them a WebP or PDF), each with a time limit after which it
  stops. One preview needs at most about 160 MB of the 3 GB heap. The backend runs with `-XX:+ExitOnOutOfMemoryError`
  (Dockerfile): should a preview ever run out of memory, the process ends and Railway starts it again (a restart, not
  a tile). If restarts show `OutOfMemoryError` in the log around preview requests, set `INBOX_THUMBS_ENABLED=false`.

The same round lets a browser remember the answer to its cross-origin preflight for two hours
(`quarkus.http.cors.access-control-max-age=2H` in `application.properties`), which saves a round trip on most calls
of the web app. Response compression is not switched on in the backend: whether Railway's edge already compresses
answers should be seen first (it is a build setting, not a variable).

## 14. Sending with a wait and "Ongedaan maken" (the outbox, round 9)

From round 9 a mail written in the mail app is kept on the server first: the app answers at once, the mail waits 10
seconds (the client may choose 0 to 30) and only then goes to Gmail, also when the phone or browser is closed by then.
During the wait "Ongedaan maken" takes it back. Each mail is sent once at most: when it is unclear whether Gmail took
it (no answer in time, a Google error, the server stopped during the call), the mail shows "Mogelijk toch vertrokken"
in amber and is never sent again by itself; the person looks in Verzonden and decides. A mail Gmail clearly refused
shows "Niet verzonden · Opnieuw". The old way of sending (the web of round 7, the ERP's quotes and invoices) is
unchanged.

Variables (none is in `.railway/railway.ts`; each default is right when the variable is absent):

- `INBOX_OUTBOX_ENABLED` (true): new mail goes through the outbox. `false`: the clients send the old way; mail that
  already waits is still sent.
- `INBOX_OUTBOX_MAX_LATE_MINUTES` (15): a waiting mail whose time passed while the server was away for longer than
  this is not sent; it shows "Niet verzonden" with "De server was even weg" and can be sent again with one press.
- `INBOX_OUTBOX_STALE_SECONDS` (180): how long after a send began without an outcome it becomes "Mogelijk toch
  vertrokken". Never set it under 120 (a send may take that long) outside a local check.

The server gives every outbox mail a Message-ID of its own (`<r9.…@domain>`), so a mail that left while the server
stopped is recognised at the next sync and its "Mogelijk toch vertrokken" turns into a normal sent mail by itself.
After go-live, `select rfc_message_id from inbox_message where sent_by is not null order by id desc limit 5` shows
whether Gmail keeps those ids (if it does not, such a mail stays amber until the person dismisses it; it is never sent
twice either way).

What is in the outbox: `select state, count(*) from inbox_outbox group by state`. Rows that left, were undone or
dismissed lose their files at once; after 30 days also their text and addresses, but the row itself stays (it is what
keeps a phone that comes back after weeks from sending the same mail again). Failed and "mogelijk" rows stay until
their sender acts; a sender always sees his own, also in a mailbox that is no longer shared with him.

Going back to a build before round 9: first `INBOX_OUTBOX_ENABLED=false`, wait a minute, then the query above must show
no `HELD` or `SENDING` row (the older build would never send them). `FAILED` and `MAYBE_SENT` rows are only visible to
round-9 clients: tell the people concerned first. The two tables (`inbox_outbox`, `inbox_outbox_file`) and the column
`inbox_message.bcc_json` can stay.

## 15. One chat per person in a conversation of several people (filing per correspondent, round 9)

Gmail keeps a conversation together when several people write in it: a customer, our answer with a carrier in copy,
the carrier's answer. Before round 9 the whole conversation stood in one chat. With filing per correspondent each mail
stands in the chat of who wrote it (incoming) or who it was written to (outgoing); the conversation is one row per
person here (a "leg"), and stays one conversation in Gmail: answers still thread there. Someone unknown who writes
from a public address (gmail, hotmail, ...) or from the relation's own domain stays with that relation. Reading or
starring one chat tells Gmail about that chat's mails only.

It is **off** until Emre says so. Variables (none is in `.railway/railway.ts`; each default is right when absent):

- `INBOX_LEGS_ENABLED` (false): mail stored from now on is filed per correspondent (each conversation as a whole, the
  moment it gets new mail). Nothing that is stored moves by the switch alone.
- `INBOX_LEGS_REFILE` (false): the pass that makes stored conversations agree with `INBOX_LEGS_ENABLED`: with it on,
  the conversations in which two or more outside people took part are filed per correspondent; with it off, the
  conversations that have legs become one row again. It only moves mail between rows of the same conversation; it
  never deletes mail, never calls Gmail.
- `INBOX_LEGS_REFILE_BATCH` (100): conversations a minute.

Before switching on (the order matters, mail changes chat once):

1. Set `INBOX_LEGS_ENABLED=true` and deploy. The deploy log then shows one line "Inbox refile dry run on the newest 50
   of N conversations ...: X would change, rows A -> B, M mails would change chat" (numbers only).
2. Look closer: `GET /api/inbox/maintenance/refile?dry=20` (staff sign-in) answers per conversation `{id, mails,
   legsNow, legsAfter, mailsThatMove}` and the totals; it writes nothing.
3. Tell Emre the totals. Then either `INBOX_LEGS_REFILE=true` (it works through everything, 100 a minute, and logs
   "Inbox refile pass: ...") or by hand `POST /api/inbox/maintenance/refile {"limit": 500}` → `{done, changed, left}`.
   Switch the pass off again when `left` is 0.

Checks: `select count(*) from inbox_message` and `select count(*) from inbox_attachment` are the same before and
after; `select count(*) from inbox_thread t where not exists (select 1 from inbox_message m where m.thread_id = t.id)`
is 0; the rows of one conversation: `select id, leg, counterpart_email from inbox_thread where remote_id = '<Gmail
thread id>'`.

Going back: `INBOX_LEGS_ENABLED=false` and deploy (nothing moves by itself), then the refile pass as above (dry run
first: every conversation with legs going back to one row) until `left` is 0. Only then, if wanted, a build before
round 9. Should an older build meet legs anyway, it moves every mail of a conversation it stores into the first row it
finds and leaves the other rows of that conversation without mails. After its next sync remove those rows. Their notes,
tasks and outbox items first go to the row of the same Gmail conversation that holds its mails: a note or a task made
on a conversation without a relation has no other way to be seen. Run it as one transaction; it holds new mail back for
that moment, so no mail can arrive in a row while it is removed:

```sql
begin;
set local lock_timeout = '15s';
lock table inbox_message in share mode;
create temporary table legs_empty on commit drop as
  select e.id, (select min(k.id) from inbox_thread k where k.mailbox_id = e.mailbox_id and k.remote_id = e.remote_id
                  and exists (select 1 from inbox_message m where m.thread_id = k.id)) as survivor
  from inbox_thread e where not exists (select 1 from inbox_message m where m.thread_id = e.id);
update inbox_note n set thread_id = x.survivor from legs_empty x where n.thread_id = x.id;
update inbox_task k set thread_id = x.survivor from legs_empty x where k.thread_id = x.id;
update inbox_outbox o set thread_id = x.survivor from legs_empty x where o.thread_id = x.id;
update inbox_outbox o set sent_thread_id = x.survivor from legs_empty x where o.sent_thread_id = x.id;
delete from inbox_thread t using legs_empty x where t.id = x.id;
commit;
```

A row without a survivor (a conversation whose every mail is gone) leaves its notes and tasks without a row
(`thread_id` null). Run it again until it deletes nothing. The unique index of the migration
(`ux_inbox_thread_remote_leg`) keeps protecting against a double row while `leg` is empty.

## 16. Chats selected: to the Prullenbak or Spam, and "Ongedaan maken" (UX round 3)

In the chat list a person selects chats and moves them to Gmail's **Prullenbak** (Trash) or **Spam**. The chats leave
every list, count and search at once; "Ongedaan maken" brings back exactly what moved (10 minutes). Nothing is ever
deleted for good here: Gmail keeps its Trash and its Spam 30 days and empties them itself.

- What moves: every Gmail conversation of those chats, whole, and of it exactly the mails the ERP holds (the ones the
  person saw). Our own mails in those conversations go along. A mail that arrives later in such a conversation brings
  the chat back (as Gmail shows that conversation in the inbox again); so does a conversation someone takes out of
  the Prullenbak or Spam in Gmail itself. "Spam" also teaches Gmail: later mail of that sender lands in Gmail's Spam,
  which the ERP never reads.
- Not moved: a chat with a mail that still waits in the outbox (it says so; undo or send that mail first), a chat in a
  mailbox that must be connected again, and anything Gmail refuses at that moment (the rest goes; the person sees
  which chats stayed).
- The ERP keeps the moved conversations with their notes, links and readings, out of sight, so an undo is exact. 31
  days after the move they are removed from the ERP too (Gmail has emptied them by then).

Variables (none is in `.railway/railway.ts`; each default is right when the variable is absent):

- `INBOX_BULK_UNDO_SECONDS` (600): how long "Ongedaan maken" holds; never less than 60. The undo lives in the
  server's memory: a deploy or restart in those minutes ends it (the person sees "Ongedaan maken kan niet meer"; the
  chats can still be brought back in Gmail, see below).
- `INBOX_BULK_PURGE_EVERY` (6h), `INBOX_BULK_PURGE_DELAY` (15m): how often, and how long after a start, the ERP
  removes conversations that were moved more than 31 days ago.

Database: `docs/migrations/2026-12-11/inbox-chat-bulk-postgresql.sql` (four nullable columns on `inbox_thread`;
production's schema update adds them too). What sits in the Prullenbak or Spam now:
`select removed_as, count(*), min(removed_at) from inbox_thread where removed_as is not null group by removed_as`.

Bringing a chat back after its undo is over: in Gmail, open the Prullenbak (or Spam), select the conversation and
choose "Verplaatsen naar Inbox" (or "Geen spam"). At the next sync the chat is back with everything it had.

Google's permission: the ERP has always asked for `gmail.modify` (read, label, move to Trash; never delete for good),
which is enough. Should Google refuse it for a mailbox, the person sees "Google laat deze koppeling geen mails
verplaatsen in <mailbox>": connect that mailbox again (Mail › Instellingen › **Mailbox koppelen**, same account) and
allow access to Gmail.

The log has one line per call, without addresses or subjects, e.g.
`Inbox: bulk TRASH (moved): 3 chat(s) asked, 3 chat(s), 3 done, 0 failed, 3 conversation(s), 37 mail(s), 1 Gmail call(s), 182 ms`
and a WARN line for each call Gmail refused.

Going back to an older build: it does not know the mark and lists the moved conversations again (their mails stay in
Gmail's Prullenbak or Spam) until its sync removes them at their next change in Gmail. The columns can stay.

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
