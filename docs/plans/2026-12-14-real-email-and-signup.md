# Real Email and Sign-up Pages Implementation Plan

**Goal:** Ticket mails and sign-up verification mails can reach real inboxes through Gmail, and Keycloak's sign-in, sign-up, verify, reset and error pages look like SeatFlow.

**Architecture:** MailHog stays the only mail server of every existing target. Real delivery is an opt-in: a Compose override plus `make up-realmail`, fed by two variables in the gitignored `.env`. Keycloak realm settings reach new and existing stacks through `tools/keycloak/seed-dev-users.sh`. The pages are a CSS and messages theme over Keycloak's own `keycloak.v2` templates, so passwords never pass through SeatFlow code.

**Tech Stack:** Spring Boot mail (Angus), Gmail SMTP (587, STARTTLS), Keycloak 26.0.7 (`start-dev`), PatternFly 5 CSS, Playwright, MailHog, GNU Make, Bash.

**Spec:** `docs/design/2026-12-06-booking-engine-design.md`, `web/DESIGN.md`, and the owner's two requests (this plan's Goal).

## Global Constraints

- No change to a project-rules.md section 3 invariant, the event envelope or the Ledger contract. If one seems needed, stop and ask.
- Credentials only in `deploy/compose/.env`. Never read, print, log or commit them. Never run `docker compose config` without `-q` or a pipe.
- MailHog stays the default for dev, tests, e2e and CI. No automated run may send real mail. Implementers and reviewers never run `make up-realmail`; only the owner does.
- The Keycloak pages are the website's design (`web/DESIGN.md`, `web/site/src/styles`, `app/Layout.css`), not a new direction: same tokens, fonts, wordmark and mark, nav height, panel, input, button and focus styles. Where this plan's CSS differs from the site, the site wins.
- Keycloak 26.0.7. The theme overrides no `.ftl` file. Desktop only, light and dark, self-hosted fonts, no external requests from the pages.
- UI words: plain and short, no em-dashes or en-dashes, one label per action ("Sign in", "Create account").
- Work on a branch `feat/real-email-signup`. Commit after each task. No push.
- Port 8080 on this machine is taken by an Apache `httpd`; set `KEYCLOAK_HOST_PORT` in `.env` before starting a stack (task-8b report).

## Owner steps (nobody else can do these)

1. Turn on 2-Step Verification for the sending Google account.
2. Create an app password at `https://myaccount.google.com/apppasswords`.
3. Add to `deploy/compose/.env` exactly these two lines, the 16 characters **without the spaces** Google shows (the file is sourced by Bash). Host, port, TLS and sender are derived from them. The lines alone send nothing: real mail starts only with `make up-realmail`.

```
GMAIL_ADDRESS=your-address@gmail.com
GMAIL_APP_PASSWORD=sixteenletterpwd
```

4. Approve the sign-up page in the browser (Task 3 gate).
5. Run the real-mail acceptance in Task 4, Step 5.

## Facts that shape the design

- The opt-in command is `make up-realmail`; `GMAIL_*` in `.env` alone changes nothing.
- Gmail allows roughly 500 recipients a day for a free account. A load test must never use it.
- Gmail replaces a `From` it does not own, so the sender is the account address with the display name "SeatFlow".
- Gmail accepts a wrong recipient and bounces later to the sending inbox, so `UNDELIVERABLE` will not catch a typo. Verified sign-up addresses make this rare.
- The mail links point to `http://localhost:8080` (`KC_HOSTNAME`), so they work only in a browser on the machine that runs the stack.
- A later `make up` or `make up-ledger` switches the stack back to MailHog.
- The sending account's Sent folder keeps copies of the mails, ticket QR codes and verification links included.

## File Structure

| File | Responsibility |
|---|---|
| `services/notification/src/main/resources/application.yml` | SMTP auth and TLS settings, all off by default |
| `.../notification/MailComposer.java`, `SendWorker.java` | refuse reserved test domains on real delivery; never drop mail on a Gmail quota answer |
| `deploy/compose/docker-compose.realmail.yml` (new) | the only place Gmail is wired into Notification |
| `tools/mail/require-mailhog.sh` (new) | stops automated targets on a stack that sends real mail |
| `tools/keycloak/seed-dev-users.sh` | realm SMTP, verification, reset, theme, on every `make up*` |
| `web/site/e2e/{mail.ts,signup.spec.ts}` (new) | sign-up and reset through MailHog |
| `deploy/compose/keycloak/themes/seatflow/login/**` (new) | the theme |

---

### Task 1: Real SMTP for ticket mail, opt-in only

**Files:**
- Modify: `services/notification/src/main/resources/application.yml`
- Modify: `services/notification/src/main/java/dev/seatflow/notification/MailComposer.java`, `SendWorker.java`
- Test: `services/notification/src/test/java/dev/seatflow/notification/MailComposerTest.java`, create `SendWorkerTest.java`
- Create: `deploy/compose/docker-compose.realmail.yml`, `tools/mail/require-mailhog.sh`
- Modify: `Makefile`, `deploy/compose/.env.example`

**Interfaces:**
- Produces: `make up-realmail`, `make mail-guard`, `.env` keys `GMAIL_ADDRESS` and `GMAIL_APP_PASSWORD`, and the call `bash tools/keycloak/seed-dev-users.sh real` (Task 2 implements the argument).

- [ ] **Step 1: Write the failing tests**

In `MailComposerTest.java` change the field to `new MailComposer("tickets@seatflow.local", false)` and add (imports `static org.assertj.core.api.Assertions.assertThatThrownBy`, `static org.assertj.core.api.Assertions.assertThatCode` if absent):

```java
    @Test
    void realDeliveryNeverMailsAReservedTestDomain() {
        var real = new MailComposer("SeatFlow <sender@gmail.com>", true);
        for (String address : List.of("customer1@seatflow.local", "u1@loadtest.invalid", "a@b.test", "a@example.com",
                "a@mail.example.org", "a@x.example", "a@localhost")) {
            assertThatThrownBy(() -> real.compose(new MimeMessage((Session) null), NotificationKind.FAILED,
                    booking(NAME, address, List.of()))).as(address).isInstanceOf(UndeliverableException.class);
        }
        assertThatCode(() -> real.compose(new MimeMessage((Session) null), NotificationKind.FAILED,
                booking(NAME, "someone@gmail.com", List.of()))).doesNotThrowAnyException();
    }
```

`SendWorkerTest.java`:

```java
package dev.seatflow.notification;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.mail.internet.InternetAddress;
import java.util.Map;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.junit.jupiter.api.Test;
import org.springframework.mail.MailSendException;

class SendWorkerTest {

    private static MailSendException refusal(int code, String answer) throws Exception {
        return new MailSendException(Map.of("mail",
                new SMTPAddressFailedException(new InternetAddress("a@b.com"), "RCPT TO", code, answer)));
    }

    @Test
    void onlyARefusalOfTheMailboxGivesAMailUp() throws Exception {
        assertThat(SendWorker.recipientRefused(refusal(550, "550 5.1.1 no such user"))).isTrue();
        // Gmail's quota and policy answers are about the sender: the mail waits
        assertThat(SendWorker.recipientRefused(refusal(550, "550-5.4.5 Daily user sending limit exceeded"))).isFalse();
        assertThat(SendWorker.recipientRefused(refusal(550, "550-5.7.1 unsolicited mail"))).isFalse();
    }
}
```

- [ ] **Step 2: Run them, expect a compile failure**

Run: `mvn -B -pl services/notification -am test -Dtest='MailComposerTest,SendWorkerTest' -Dsurefire.failIfNoSpecifiedTests=false`

- [ ] **Step 3: Implement**

`MailComposer.java`:

```java
    private static final Pattern RESERVED_DOMAIN = Pattern.compile(
            "(?i)(.*\\.)?(local|localhost|test|invalid|example|example\\.(com|net|org))");

    private final String from;
    private final boolean realDelivery;

    public MailComposer(@Value("${notification.mail.from:tickets@seatflow.local}") String from,
            @Value("${notification.mail.real-delivery:false}") boolean realDelivery) {
        this.from = from;
        this.realDelivery = realDelivery;
    }
```

In `compose`, directly after `InternetAddress to = recipient(booking.contactEmail());`:

```java
        // test accounts must never leave the machine, whatever made the booking
        if (realDelivery && RESERVED_DOMAIN.matcher(to.getAddress().substring(to.getAddress().indexOf('@') + 1)).matches()) {
            throw new UndeliverableException();
        }
```

`SendWorker.java`: make `recipientRefused` package-private (`static boolean`) and replace its inner `if`:

```java
                if (next instanceof SMTPAddressFailedException refused
                        && NO_SUCH_RECIPIENT.contains(refused.getReturnCode()) && !aboutTheSender(refused)) {
                    return true;
                }
```

```java
    /** Gmail answers 550 for its daily limit (5.4.5) and its policy blocks (5.7.x): not a fact about the mailbox. */
    private static boolean aboutTheSender(SMTPAddressFailedException refused) {
        String answer = String.valueOf(refused.getMessage());
        return answer.contains("5.4.5") || answer.contains("5.7.");
    }
```

`application.yml`, the `spring.mail` block and `notification.mail`:

```yaml
  mail:
    host: ${SMTP_HOST:mailhog}
    port: ${SMTP_PORT:1025}
    # empty for MailHog; Spring treats an empty value as none
    username: ${SMTP_USERNAME:}
    password: ${SMTP_PASSWORD:}
    properties:
      mail.smtp.auth: ${SMTP_AUTH:false}
      mail.smtp.starttls.enable: ${SMTP_STARTTLS:false}
      mail.smtp.starttls.required: ${SMTP_STARTTLS:false}   # never send a password in the clear
      mail.smtp.ssl.checkserveridentity: true
      # every socket step is bounded: a dead or silent SMTP server costs a retry, never a stuck worker
      mail.smtp.connectiontimeout: 5000
      mail.smtp.timeout: 10000
      mail.smtp.writetimeout: 10000
```

```yaml
notification:
  mail:
    from: ${MAIL_FROM:tickets@seatflow.local}
    # a server that asks for a login is a real one: reserved test domains are then refused
    real-delivery: ${SMTP_AUTH:false}
```

- [ ] **Step 4: Run the tests** (command of Step 2, expect PASS), then `mvn -B -pl services/notification -am verify` (NotificationIT against MailHog, needs Docker).

- [ ] **Step 5: Override, guard, Make targets**

`deploy/compose/docker-compose.realmail.yml`:

```yaml
# Real mail through Gmail, for a person's own use (`make up-realmail`). No other target uses this file, so tests,
# e2e, CI and load runs stay on MailHog whatever .env holds.
services:
  notification:
    environment:
      SMTP_HOST: smtp.gmail.com
      SMTP_PORT: "587"
      SMTP_AUTH: "true"
      SMTP_STARTTLS: "true"
      SMTP_USERNAME: ${GMAIL_ADDRESS:?set GMAIL_ADDRESS in deploy/compose/.env}
      SMTP_PASSWORD: ${GMAIL_APP_PASSWORD:?set GMAIL_APP_PASSWORD in deploy/compose/.env}
      MAIL_FROM: SeatFlow <${GMAIL_ADDRESS}>
```

`tools/mail/require-mailhog.sh`:

```bash
#!/usr/bin/env bash
# Stops an automated run against a stack that delivers real mail. A part that is not running cannot send.
. "$(dirname "$0")/../lib.sh"
export MSYS_NO_PATHCONV=1

refuse() { echo "this stack sends real mail ($1): run 'make up-ledger' first" >&2; exit 1; }

host="$(compose exec -T notification printenv SMTP_HOST 2>/dev/null | tr -d '\r')" || host=""
[ -z "$host" ] || [ "$host" = mailhog ] || refuse "Notification"

kcadm() { compose exec -T keycloak /opt/keycloak/bin/kcadm.sh "$@"; }
if kcadm config credentials --server http://localhost:8080 --realm master \
     --user "$KEYCLOAK_ADMIN" --password "$KEYCLOAK_ADMIN_PASSWORD" >/dev/null 2>&1; then
  host="$(kcadm get realms/seatflow 2>/dev/null | jget smtpServer.host)" || host=""
  [ -z "$host" ] || [ "$host" = mailhog ] || refuse "Keycloak"
fi
```

`Makefile` changes:

```make
up-realmail: env ## core plus ledger, sending REAL mail through Gmail (GMAIL_* in .env); never for tests
> $(COMPOSE) -f deploy/compose/docker-compose.realmail.yml --profile core --profile ledger up -d --build --wait
> bash tools/keycloak/seed-dev-users.sh real

mail-guard: ## fail if the running stack sends real mail
> @bash tools/mail/require-mailhog.sh
```

Add `up-realmail mail-guard` to `.PHONY`. Make `mail-guard` a prerequisite: `smoke: env mail-guard`, `web-e2e: env web-env mail-guard`, `test-int: env mail-guard`, `loadtest: mail-guard`. In `lint`, add `tools/mail/*.sh` to the `bash -n` line and add:

```make
> GMAIL_ADDRESS=lint@example.com GMAIL_APP_PASSWORD=lint $(COMPOSE) -f deploy/compose/docker-compose.realmail.yml --profile core config -q
```

`.env.example`, after the `MAIL_FROM` line:

```
# Real mail (make up-realmail only; every other target uses MailHog). Gmail address and its app password,
# written without spaces. Only in your .env: never commit them.
# GMAIL_ADDRESS=
# GMAIL_APP_PASSWORD=
```

- [ ] **Step 6: Verify and commit**

Run: `make lint`, then `make up smoke`. Expected: lint ok; smoke passes, `mail-guard` silent.

```bash
git add services/notification deploy/compose/docker-compose.realmail.yml deploy/compose/.env.example tools/mail Makefile
git commit -m "feat(notification): opt-in real SMTP through Gmail"
```

---

### Task 2: E-mail verification and password reset, proven through MailHog

**Files:**
- Modify: `tools/keycloak/seed-dev-users.sh`, `tools/checks/keycloak.sh`, `Makefile` (`web-e2e`)
- Create: `web/site/e2e/mail.ts`, `web/site/e2e/signup.spec.ts`

**Interfaces:**
- Consumes: `seed-dev-users.sh real`, `make mail-guard` (Task 1).
- Produces: realm with `verifyEmail`, `resetPasswordAllowed`, SMTP set; `mailedLink(to: string, subject: string): Promise<string>`.

- [ ] **Step 1: Write the failing smoke asserts** in `tools/checks/keycloak.sh`, after its `kcadm config credentials` call:

```bash
realm="$(kcadm get realms/seatflow)"
assert_eq "sign-up addresses are verified" "true" "$(printf '%s' "$realm" | jget verifyEmail)"
assert_eq "password reset is offered" "true" "$(printf '%s' "$realm" | jget resetPasswordAllowed)"
assert_eq "Keycloak mails go to MailHog" "mailhog" "$(printf '%s' "$realm" | jget smtpServer.host)"
```

Run `bash tools/checks/keycloak.sh`; expected: three FAIL lines.

- [ ] **Step 2: Implement in `seed-dev-users.sh`**

The realm JSON is imported only into an empty database, so everything here lives in this script, which every `make up*` runs. In `seed_user`, after the `create` line (an existing account must stay usable with verification on):

```bash
  local id
  id="$(kcadm get users -r seatflow -q "username=$u" -q exact=true --fields id --format csv --noquotes | tr -d '\r')"
  kcadm update "users/$id" -r seatflow -s emailVerified=true >/dev/null
```

Before the `kcadm update realms/seatflow -s registrationAllowed=true ...` line:

```bash
# Keycloak's own mails (verify address, reset password). "real" is passed by make up-realmail only; an argument,
# not an environment variable, so nothing exported in a shell can switch a test stack to Gmail.
if [ "${1:-}" = real ]; then
  : "${GMAIL_ADDRESS:?set it in deploy/compose/.env}" "${GMAIL_APP_PASSWORD:?set it in deploy/compose/.env}"
  smtp="$(printf '{"host":"smtp.gmail.com","port":"587","starttls":"true","ssl":"false","auth":"true","user":"%s","password":"%s","from":"%s","fromDisplayName":"SeatFlow"}' \
    "$GMAIL_ADDRESS" "$GMAIL_APP_PASSWORD" "$GMAIL_ADDRESS")"
else
  smtp='{"host":"mailhog","port":"1025","starttls":"false","ssl":"false","auth":"false","user":"","password":"","from":"accounts@seatflow.local","fromDisplayName":"SeatFlow"}'
fi
# through stdin, so the password is in no command line
printf '{"smtpServer":%s}' "$smtp" | kcadm update realms/seatflow -m -f - >/dev/null
```

Replace the realm update line with:

```bash
kcadm update realms/seatflow -s registrationAllowed=true -s bruteForceProtected=true -s verifyEmail=true \
  -s resetPasswordAllowed=true -s actionTokenGeneratedByUserLifespan=1800 -s displayName=SeatFlow >/dev/null
```

(The default link lifetime is 5 minutes, too short for real mail.) Extend the last client update, so that Keycloak's information and error pages can link back:

```bash
kcadm update "clients/$site_id" -r seatflow -s 'attributes."post.logout.redirect.uris"=+' \
  -s baseUrl=http://localhost:5173/ >/dev/null
```

Run `make seed-dev-users` and the check again; expected: PASS. Also `make smoke`: all pass (seeded users, the throwaway `newbie` with `emailVerified=true`, and service accounts are unaffected).

- [ ] **Step 3: Write the browser flow**

`web/site/e2e/mail.ts`:

```ts
import { expect } from "@playwright/test";

const MAILHOG = `http://127.0.0.1:${process.env.MAILHOG_HOST_PORT || 8025}`;
const LINK = /http:\/\/localhost:\d+\/realms\/seatflow\/login-actions\/action-token\?[^\s"<>]+/;

/** Quoted-printable, enough for an ASCII link. */
const decode = (body: string) =>
  body.replace(/=\r?\n/g, "").replace(/=([0-9A-F]{2})/g, (_, hex: string) => String.fromCharCode(parseInt(hex, 16)));

type Mail = { Content: { Body: string; Headers: { Subject: string[] } } };

/** The link Keycloak mailed to `to` under `subject`, waiting for it to arrive. */
export async function mailedLink(to: string, subject: string): Promise<string> {
  let link = "";
  await expect
    .poll(async () => {
      const found = await fetch(`${MAILHOG}/api/v2/search?kind=to&query=${encodeURIComponent(to)}`);
      const { items } = (await found.json()) as { items: Mail[] };
      const mail = items.find((m) => m.Content.Headers.Subject.join(" ").includes(subject));
      link = mail ? (decode(mail.Content.Body).match(LINK)?.[0] ?? "") : "";
      return link;
    }, { timeout: 30_000 })
    .not.toBe("");
  return link;
}
```

`web/site/e2e/signup.spec.ts`:

```ts
import { expect, test } from "@playwright/test";
import { mailedLink } from "./mail";

test("a new account opens the mailed link to sign in, and can reset its password", async ({ page }) => {
  const name = `e2e${Date.now()}`;
  const email = `${name}@seatflow.local`;
  const password = `pw-${crypto.randomUUID()}`;
  const signedIn = page.getByRole("button", { name: "Sign out" });

  await page.goto("/");
  await page.getByRole("button", { name: "Create account" }).click();
  await page.locator("#username").fill(name);
  await page.locator("#password").fill(password);
  await page.locator("#password-confirm").fill(password);
  await page.locator("#email").fill(email);
  await page.locator("#firstName").fill("Nia");
  await page.locator("#lastName").fill("Test");
  await page.locator("#kc-register-form [type=submit]").click();
  await expect(page.locator("#kc-page-title")).toContainText(/verification/i);

  await page.goto(await mailedLink(email, "Verify email"));
  await expect(signedIn).toBeVisible();

  await page.getByRole("button", { name: "Sign out" }).click();
  await page.getByRole("button", { name: "Sign in" }).click();
  await page.getByRole("link", { name: /forgot password/i }).click();
  await page.locator("#username").fill(email);
  await page.locator("#kc-reset-password-form [type=submit]").click();

  await page.goto(await mailedLink(email, "Reset password"));
  const changed = `pw-${crypto.randomUUID()}`;
  await page.locator("#password-new").fill(changed);
  await page.locator("#password-confirm").fill(changed);
  await page.locator("#kc-passwd-update-form [type=submit]").click();
  await expect(signedIn).toBeVisible();
});
```

In the `web-e2e` recipe read the port and pass it on:

```make
> @p="$$(sed -n 's/^DEV_USER_PASSWORD=//p' "$(ENV_PATH)" | head -n 1 | tr -d '\r')"; \
>  m="$$(sed -n 's/^MAILHOG_HOST_PORT=//p' "$(ENV_PATH)" | head -n 1 | tr -d '\r')"; \
>  cd web/site && npm ci && npx playwright install chromium && DEV_USER_PASSWORD="$$p" MAILHOG_HOST_PORT="$$m" npm run e2e
```

- [ ] **Step 4: Run**

Run: `make up-ledger seed web-e2e`. Expected: 3 passed. If a form id differs in 26.0.7, read it from the Playwright trace and fix the selector. If the link shows a "Click here to proceed" page first, add a click on that link. Also run `make web-check`.

- [ ] **Step 5: Commit**

```bash
git add tools/keycloak/seed-dev-users.sh tools/checks/keycloak.sh web/site/e2e Makefile
git commit -m "feat(keycloak): verify sign-up addresses and offer password reset"
```

---

### Task 3: Theme, sign-up page first (OWNER GATE)

**Files:**
- Create under `deploy/compose/keycloak/themes/seatflow/login/`: `theme.properties`, `messages/messages_en.properties`, `resources/css/seatflow.css`, `resources/fonts/*`
- Modify: `deploy/compose/docker-compose.yml` (keycloak volumes), `tools/keycloak/seed-dev-users.sh`

**Interfaces:**
- Consumes: the realm settings of Task 2. No element id changes, so `signup.spec.ts` and `helpers.ts` keep working.

- [ ] **Step 1: Mount and select.** Add to the keycloak service's `volumes`:

```yaml
      - ./keycloak/themes/seatflow:/opt/keycloak/themes/seatflow:ro
```

Add `-s loginTheme=seatflow` to the realm update in `seed-dev-users.sh`. `start-dev` does not cache themes, so CSS edits show on reload. An existing stack gets both on the next `make up` (Keycloak is recreated, its data stays in Postgres).

- [ ] **Step 2: Theme files**

`theme.properties`:

```properties
parent=keycloak.v2
import=common/keycloak
styles=css/styles.css css/seatflow.css
```

`messages/messages_en.properties` (the header is the site's wordmark and the way back to it):

```properties
loginTitleHtml=<a href="http://localhost:5173/">SeatFlow</a>
registerTitle=Make an account
doRegister=Create account
loginAccountTitle=Welcome back
doLogIn=Sign in
```

Fonts, from the already installed packages:

```bash
t="deploy/compose/keycloak/themes/seatflow/login/resources/fonts"; n=web/site/node_modules/@fontsource-variable
mkdir -p "$t"
cp $n/bricolage-grotesque/files/bricolage-grotesque-latin{,-ext}-standard-normal.woff2 "$t/"
cp $n/schibsted-grotesk/files/schibsted-grotesk-latin{,-ext}-wght-normal.woff2 "$t/"
cp $n/bricolage-grotesque/LICENSE "$t/OFL-bricolage-grotesque.txt"
cp $n/schibsted-grotesk/LICENSE "$t/OFL-schibsted-grotesk.txt"
```

`resources/css/seatflow.css`:

```css
/* SeatFlow over keycloak.v2. Tokens copied from web/site/src/styles/tokens.css; see web/DESIGN.md. */
@font-face { font-family: "Bricolage SF"; font-weight: 200 800; font-stretch: 75% 100%; font-display: swap;
  src: url("../fonts/bricolage-grotesque-latin-standard-normal.woff2") format("woff2"); unicode-range: U+0000-00FF, U+2000-206F, U+20AC; }
@font-face { font-family: "Bricolage SF"; font-weight: 200 800; font-stretch: 75% 100%; font-display: swap;
  src: url("../fonts/bricolage-grotesque-latin-ext-standard-normal.woff2") format("woff2"); unicode-range: U+0100-024F, U+1E00-1EFF; }
@font-face { font-family: "Schibsted SF"; font-weight: 400 900; font-display: swap;
  src: url("../fonts/schibsted-grotesk-latin-wght-normal.woff2") format("woff2"); unicode-range: U+0000-00FF, U+2000-206F, U+20AC; }
@font-face { font-family: "Schibsted SF"; font-weight: 400 900; font-display: swap;
  src: url("../fonts/schibsted-grotesk-latin-ext-wght-normal.woff2") format("woff2"); unicode-range: U+0100-024F, U+1E00-1EFF; }

:root {
  --paper: #fcfaf5; --sunk: #f1eee6; --raised: #fffdf8; --ink: #151311; --muted: #5b5650;
  --tomato: #ff5436; --lime: #c8f23c; --sky: #66c7ff; --on-accent: #151311;
  --tomato-text: #b82f14; --sky-text: #005a8c; color-scheme: light dark;
}
@media (prefers-color-scheme: dark) {
  :root { --paper: #121110; --sunk: #1c1a18; --raised: #262320; --ink: #fcfaf5; --muted: #b8b2a8;
    --tomato-text: #ff8a73; --sky-text: #8ad4ff; }
}

html body#keycloak-bg, html.pf-v5-theme-dark body#keycloak-bg {
  min-width: 1100px; background: var(--paper); color: var(--ink); font: 17px/1.55 "Schibsted SF", system-ui, sans-serif;
  --pf-v5-global--FontFamily--text: "Schibsted SF", system-ui, sans-serif;
  --pf-v5-global--FontFamily--heading: "Bricolage SF", system-ui, sans-serif;
  --pf-v5-global--Color--100: var(--ink); --pf-v5-global--Color--200: var(--muted);
  --pf-v5-global--link--Color: var(--sky-text); --pf-v5-global--link--Color--hover: var(--ink);
}

/* the site's frame: a 72px nav with the wordmark (app/Layout.css), one panel below it */
.pf-v5-c-login { padding: 0; justify-content: flex-start; }
.pf-v5-c-login__container {
  display: grid; grid-template-columns: minmax(0, 1fr); grid-template-areas: "brand" "main";
  justify-items: center; align-content: start; gap: 40px; width: 100%; max-width: 1440px; padding: 0 40px 64px;
}
#kc-header { grid-area: brand; justify-self: stretch; height: 72px; display: flex; align-items: center; padding: 0; }
#kc-header-wrapper { padding: 0; text-transform: none; letter-spacing: 0; }
#kc-header-wrapper a {
  display: inline-flex; align-items: center; gap: 10px; color: var(--ink); text-decoration: none;
  font: 800 27px/1 "Bricolage SF", system-ui, sans-serif; font-stretch: 85%;
  transition: font-stretch 400ms cubic-bezier(0.34, 1.45, 0.5, 1);
}
#kc-header-wrapper a:hover { font-stretch: 100%; }
/* the .mark of the nav: tomato leaf, sky dot, lime half round */
#kc-header-wrapper a::before {
  content: ""; width: 26px; height: 26px;
  background: url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 26 26'%3E%3Cpath fill='%23ff5436' d='M0 9a9 9 0 0 1 9-9h1a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H2a2 2 0 0 1-2-2z'/%3E%3Ccircle fill='%2366c7ff' cx='20' cy='6' r='6'/%3E%3Cpath fill='%23c8f23c' d='M2 14h22a2 2 0 0 1 2 2c0 6-4 10-13 10S0 22 0 16a2 2 0 0 1 2-2z'/%3E%3C/svg%3E");
}
.pf-v5-c-login__main {
  grid-area: main; width: 520px; margin: 0; background: var(--sunk); color: var(--ink);
  border-radius: 32px 32px 32px 8px; box-shadow: none; overflow: clip;
}
#kc-page-title { font: 800 44px/0.95 "Bricolage SF", system-ui, sans-serif; color: var(--ink); }

.pf-v5-c-form__label-text { color: var(--ink); font-weight: 650; }
.pf-v5-c-form-control, .pf-v5-c-input-group .pf-v5-c-form-control {
  background: var(--raised); color: var(--ink); border: 2px solid var(--ink); border-radius: 12px;
}
.pf-v5-c-form-control::before, .pf-v5-c-form-control::after { border: 0 !important; }
.pf-v5-c-form-control > input { color: var(--ink); padding: 12px 14px; font: 500 18px "Schibsted SF", system-ui, sans-serif; }
.pf-v5-c-form-control:focus-within { border-color: var(--ink); outline: 3px solid var(--ink); outline-offset: 3px; }
.pf-v5-c-form-control.pf-m-error, .pf-v5-c-form-control[aria-invalid="true"] { border-color: var(--tomato-text); }
.pf-v5-c-helper-text__item-text, .pf-v5-c-helper-text__item-text.pf-m-error { color: var(--tomato-text); }

/* the site's .button: a full pill that squares on hover while lime floods in from below */
.pf-v5-c-button.pf-m-primary {
  background: linear-gradient(var(--lime), var(--lime)) bottom / 100% 0 no-repeat, var(--tomato);
  color: var(--on-accent); border-radius: 999px; padding: 14px 28px; font: 650 17px "Schibsted SF", system-ui, sans-serif;
  transition: border-radius 280ms cubic-bezier(0.2, 0.9, 0.2, 1), background-size 520ms cubic-bezier(0.2, 0.9, 0.2, 1);
}
.pf-v5-c-button.pf-m-primary:hover { border-radius: 16px; background-size: 100% 100%; color: var(--on-accent); }
.pf-v5-c-button.pf-m-control { color: var(--ink); background: transparent; border: 0; }
.pf-v5-c-button:focus-visible, #keycloak-bg a:focus-visible { outline: 3px solid var(--ink); outline-offset: 3px; }
.pf-v5-c-alert { background: var(--sunk); color: var(--ink); border-radius: 12px; }
.pf-v5-c-alert__title { color: var(--ink); }
.pf-v5-c-login__main-footer-band { background: var(--raised); color: var(--ink); }
@media (prefers-reduced-motion: reduce) { * { transition: none !important; animation: none !important; } }
```

- [ ] **Step 3: Check the sign-up page in the browser.** `make up seed`, `make web-dev`, then "Create account". Check side by side with the site (nav wordmark, panel, inputs, button, focus) in light and dark (OS or emulated colour scheme) at 1440 x 900 and 1100 wide: no Keycloak or PatternFly background image or blue, fonts loaded (network tab), the wordmark is a link to the site (if Keycloak's sanitizer strips the `href`, stop and report; the fallback is a `template.ftl` override, which this plan avoids), field errors readable (submit empty), focus visible by keyboard. PF5 class names are from the 26.0 templates and were not run while planning: fix selectors against the real DOM. Save both screenshots under `.tmp/dev-cache/`.

- [ ] **Step 4: GATE.** Show the owner the running page. **Stop until the owner approves.** Shared styles will already show on other pages; they are not worked on or counted done before approval.

- [ ] **Step 5: Run `make web-e2e` (3 passed) and commit**

```bash
git add deploy/compose/keycloak/themes deploy/compose/docker-compose.yml tools/keycloak/seed-dev-users.sh
git commit -m "feat(keycloak): SeatFlow sign-up page"
```

---

### Task 4: The other pages, docs, real-mail acceptance (after approval)

**Files:**
- Modify: the theme's `seatflow.css` and `messages_en.properties`; `web/DESIGN.md`, `docs/project-rules.md`, `README.md`, `docs/deferred-scope.md` or the notes in the file that lists "Real email" as next

- [ ] **Step 1: Walk every page in light and dark** and fix only what differs from the approved design: sign-in (also with a wrong password), "Forgot password", "Email verification", new password, an expired link (open the used verification link again), the error page (`/realms/seatflow/protocol/openid-connect/auth?client_id=seatflow-site&redirect_uri=http://elsewhere`), sign-out confirmation. Add to `messages_en.properties`:

```properties
emailForgotTitle=Forgot your password?
errorTitle=That did not work
backToApplication=Back to SeatFlow
```

"Back to SeatFlow" appears on information and error pages because Task 2 set the client's `baseUrl`. The verification mail keeps Keycloak's default wording, signed "SeatFlow" through `displayName`. The account page behind "Edit account" is a separate theme and stays as it is.

- [ ] **Step 2: Docs**
  - `web/DESIGN.md`: a short section "Sign in and sign up": Keycloak's pages with the `seatflow` theme; the site's nav wordmark above one panel, with the site's inputs and buttons; follows the OS colour scheme, not the site's switch (another origin); tokens are copied into `seatflow.css` and change together.
  - `docs/project-rules.md` section 7: `make up-realmail` and `make mail-guard` in Commands; the Keycloak bullet (verification and reset on, set by the seed script, theme mounted); the MailHog sentence (default everywhere; Gmail only through the override; reserved domains refused on real delivery).
  - `README.md`: a "Real email" paragraph with the owner steps above, the localhost-link limit and the daily limit; "Creating an account needs the link in MailHog (`127.0.0.1:8025`)".
  - Remove "Real email" and "Email verification" from the to-do list that names them.

- [ ] **Step 3: Verify**: `make lint`, `make web-check`, `make up-ledger seed smoke web-e2e`. Expected: all pass, and every mail of the run is in MailHog.

- [ ] **Step 4: Commit**

```bash
git add deploy/compose/keycloak/themes web/DESIGN.md project-rules.md README.md docs
git commit -m "feat(keycloak): theme the remaining pages; docs for real email"
```

- [ ] **Step 5: Owner's real-mail acceptance** (only the owner; an implementer records what they report)

1. `make up-realmail seed`, then `make web-dev`.
2. Create an account with a real address. The verification mail arrives (check spam once); its link, opened on this machine, signs in.
3. Book one seat with the test card. The ticket mail arrives; open the PNG attachment and scan it with a phone: it shows a token starting `v1.`.
4. `make smoke` must refuse with "this stack sends real mail".
5. `make up-ledger` to return to MailHog.

If nothing arrives: `make logs SVC=notification` shows `mail not sent, will retry` with the exception type (`MailAuthenticationException` means a wrong app password; a network that blocks port 587 shows `MailSendException`). Mails wait and retry, up to every 5 minutes, so fixing `.env` and running `make up-realmail` again delivers them. A Keycloak failure shows on the page as a failed send; signing in again sends a new link.

---

## Self-review

- Coverage: Gmail for both senders (Tasks 1, 2); credentials and MailHog default (Task 1 override); no automated real mail (override, guard, reserved domains); verifyEmail, existing users, existing stacks, Playwright (Task 2); limits, From, failures, link host, QR (facts, Task 4 Step 5); pages, fonts, light and dark, back link, gate (Tasks 3, 4).
- Not run while planning (no Docker): the theme's selectors, the link in the header surviving the sanitizer, `kcadm update -m -f -` for `smtpServer`, the form ids in `signup.spec.ts`. Each has a step that exercises it.
