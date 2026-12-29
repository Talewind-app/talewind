// Takes problem reports and ideas from the Talewind app and turns them into issues in a public GitHub repository, so that
// nobody needs a GitHub account to send one. It runs on Cloudflare Workers; see "Feedback service" in the README.
//
// Anyone can find its address, so everything that comes in counts as untrusted: it's limited in size and number, and
// shows on GitHub as plain text, without links, pictures or mentions.

const MAX_REQUEST_BYTES = 200_000;
const MAX_WORDS = 5_000;
const MAX_REPORT = 58_000;
/** GitHub's own limit for the text of an issue. */
const MAX_ISSUE = 65_536;

export const PER_SENDER_AN_HOUR = 5;
export const PER_SENDER_A_DAY = 10;
export const FOR_EVERYONE_A_DAY = 60;

const LABELS = { problem: "bug", idea: "enhancement" };
const HOUR = 3_600_000;

export default {
  async fetch(request, env) {
    if (request.method === "GET") return answer(200, { service: "Talewind feedback", ready: Boolean(env.GITHUB_TOKEN) });
    if (request.method !== "POST") return answer(405, { error: "Send a report with POST." });
    if (!env.GITHUB_TOKEN) return answer(503, { error: "Reports can't be taken right now." });

    let sent;
    try {
      sent = JSON.parse(await readUpTo(request, MAX_REQUEST_BYTES));
    } catch {
      return answer(400, { error: "That isn't a report." });
    }
    const { kind, words = "", report = "", app = "" } = sent ?? {};
    const fits =
      Object.hasOwn(LABELS, kind) && isText(words, MAX_WORDS) && isText(report, MAX_REPORT) && isText(app, 200) &&
      // An idea without words says nothing; a crash can speak for itself.
      (words.trim() || (kind === "problem" && report.trim()));
    if (!fits) return answer(400, { error: "That isn't a report." });

    const issue = toIssue(kind, words.trim(), report, app);
    const limits = env.LIMITS.get(env.LIMITS.idFromName("all"));
    const ask = (body) => limits.fetch("https://limits/", { method: "POST", body: JSON.stringify(body) }).then((r) => r.json());
    const print = await digest(JSON.stringify(issue));
    const allowed = await ask({ sender: senderOf(request), print });
    // The answer to the first try got lost on the way, and the app sent it again.
    if (allowed.url) return answer(200, { url: allowed.url });
    if (!allowed.ok) return answer(429, { error: "Too many reports today. Please try again tomorrow." });

    const response = await fetch(`https://api.github.com/repos/${env.REPO}/issues`, {
      method: "POST",
      headers: {
        Authorization: `Bearer ${env.GITHUB_TOKEN}`,
        Accept: "application/vnd.github+json",
        "User-Agent": "talewind-feedback",
        "X-GitHub-Api-Version": "2022-11-28",
      },
      body: JSON.stringify(issue),
    });
    if (!response.ok) {
      // Shows in Cloudflare's log. 401 means the token has expired.
      console.error("GitHub refused an issue:", response.status, (await response.text()).slice(0, 300));
      return answer(502, { error: "GitHub didn't take the report." });
    }
    const { html_url: url } = await response.json();
    await ask({ print, url });
    return answer(201, { url });
  },
};

/** Counts reports in one place for the whole world, so the limits hold. Forgets everything after a day. */
export class Limits {
  constructor(state) {
    this.sql = state.storage.sql;
    this.sql.exec("CREATE TABLE IF NOT EXISTS sent (at INTEGER NOT NULL, sender TEXT NOT NULL, print TEXT NOT NULL, url TEXT)");
    this.sql.exec("CREATE TABLE IF NOT EXISTS salt (value TEXT NOT NULL)");
  }

  async fetch(request) {
    const { sender, print, url } = await request.json();
    if (url) {
      this.sql.exec("UPDATE sent SET url = ? WHERE print = ?", url, print);
      return Response.json({ ok: true });
    }
    // Internet addresses aren't kept, only something to tell senders apart by for a day.
    const who = await digest(this.salt() + sender);
    const now = Date.now();
    this.sql.exec("DELETE FROM sent WHERE at < ?", now - 24 * HOUR);
    const before = this.sql.exec("SELECT url FROM sent WHERE print = ? AND url IS NOT NULL", print).toArray()[0];
    if (before) return Response.json({ url: before.url });
    const count = (where, ...values) => this.sql.exec(`SELECT COUNT(*) AS n FROM sent WHERE ${where}`, ...values).toArray()[0].n;
    const ok =
      count("at > ?", 0) < FOR_EVERYONE_A_DAY &&
      count("sender = ?", who) < PER_SENDER_A_DAY &&
      count("sender = ? AND at > ?", who, now - HOUR) < PER_SENDER_AN_HOUR;
    if (ok) this.sql.exec("INSERT INTO sent (at, sender, print) VALUES (?, ?, ?)", now, who, print);
    return Response.json({ ok });
  }

  salt() {
    const saved = this.sql.exec("SELECT value FROM salt").toArray()[0];
    if (saved) return saved.value;
    const value = crypto.randomUUID();
    this.sql.exec("INSERT INTO salt (value) VALUES (?)", value);
    return value;
  }
}

export function toIssue(kind, words, report, app) {
  const first = words.split("\n")[0].trim();
  const title = (kind === "idea" ? "Idea: " : "") + (first.length > 80 ? first.slice(0, 79) + "…" : first || "Problem report");
  const quoted = words ? words.split("\n").map((line) => `> ${plain(line)}`).join("\n") : "> (nothing written)";
  const start = `${quoted}\n\nSent from the app. ${plain(app)}`;
  if (!report.trim()) return { title: unlinked(title), body: start, labels: [LABELS[kind]] };
  const open = "\n\n<details><summary>Report from the app</summary>\n\n```text\n";
  const close = "\n```\n\n</details>\n";
  // A fence inside would end the block, and the rest would show as formatted text.
  const inside = report.replaceAll("```", "'''").slice(0, MAX_ISSUE - start.length - open.length - close.length);
  return { title: unlinked(title), body: start + open + inside + close, labels: [LABELS[kind]] };
}

/** Text that shows on GitHub as it was typed. */
function plain(text) {
  const escaped = text.replaceAll("&", "&amp;").replaceAll("<", "&lt;").replace(/[\\`*_[\]()>~|!+\-=$]/g, "\\$&");
  return unlinked(escaped);
}

/** An invisible space keeps GitHub from turning names, numbers and addresses into mentions and links. */
function unlinked(text) {
  return text.replace(/[@#]|:(?=\/\/)|\bwww(?=\.)/gi, "$&\u200b");
}

function isText(value, max) {
  return typeof value === "string" && value.length <= max;
}

/** A home or phone gets a whole range of the newer, long addresses, so those count together. */
function senderOf(request) {
  const address = request.headers.get("CF-Connecting-IP") ?? "unknown";
  return address.includes(":") ? address.split(":").slice(0, 4).join(":") : address;
}

async function readUpTo(request, max) {
  const chunks = [];
  let size = 0;
  for await (const chunk of request.body ?? []) {
    size += chunk.length;
    if (size > max) throw new Error("Too big");
    chunks.push(chunk);
  }
  return new TextDecoder().decode(await new Blob(chunks).arrayBuffer());
}

async function digest(text) {
  const bytes = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text)));
  return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
}

function answer(status, body) {
  return Response.json(body, { status });
}
