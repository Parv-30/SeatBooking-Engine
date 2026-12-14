import { expect } from "@playwright/test";

const MAILHOG = `http://127.0.0.1:${process.env.MAILHOG_HOST_PORT || 8025}`;
const LINK = /http:\/\/localhost:\d+\/realms\/seatflow\/login-actions\/action-token\?[^\s"<>]+/;

/** Quoted-printable, enough for an ASCII link. */
const decode = (body: string) =>
  body.replace(/=\r?\n/g, "").replace(/=([0-9A-F]{2})/g, (_, hex: string) => String.fromCharCode(parseInt(hex, 16)));

type Mail = { Content: { Body: string; Headers: { Subject: string[]; From: string[] } } };

/** The mail Keycloak sent to `to` under `subject`, waiting for it to arrive: its link and its sender. */
export async function mailed(to: string, subject: string): Promise<{ link: string; from: string }> {
  let mail = { link: "", from: "" };
  await expect
    .poll(async () => {
      const found = await fetch(`${MAILHOG}/api/v2/search?kind=to&query=${encodeURIComponent(to)}`);
      const { items } = (await found.json()) as { items: Mail[] };
      const match = items.find((m) => m.Content.Headers.Subject.join(" ").includes(subject));
      mail = match
        ? { link: decode(match.Content.Body).match(LINK)?.[0] ?? "", from: match.Content.Headers.From.join(" ") }
        : { link: "", from: "" };
      return mail.link;
    }, { timeout: 30_000 })
    .not.toBe("");
  return mail;
}
