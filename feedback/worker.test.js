// Run with: node --test feedback/   (Node 22.13 or newer)
import assert from "node:assert/strict";
import { DatabaseSync } from "node:sqlite";
import { beforeEach, test } from "node:test";
import worker, { FOR_EVERYONE_A_DAY, Limits, PER_SENDER_AN_HOUR, toIssue } from "./worker.js";

let env, issues, github;

beforeEach(() => {
  const db = new DatabaseSync(":memory:");
  const exec = (sql, ...values) => {
    const rows = db.prepare(sql).all(...values);
    return { toArray: () => rows };
  };
  const limits = new Limits({ storage: { sql: { exec } } });
  env = {
    GITHUB_TOKEN: "secret-token",
    REPO: "someone/feedback",
    LIMITS: { idFromName: (n) => n, get: () => ({ fetch: (url, init) => limits.fetch(new Request(url, init)) }) },
  };
  issues = [];
  github = () => Response.json({ html_url: `https://github.com/someone/feedback/issues/${issues.length}` }, { status: 201 });
  globalThis.fetch = async (url, init) => {
    issues.push({ url, ...init, body: JSON.parse(init.body) });
    return github();
  };
});

async function send(body, address = "1.2.3.4") {
  const request = new Request("https://x/", {
    method: "POST",
    headers: { "CF-Connecting-IP": address },
    body: typeof body === "string" ? body : JSON.stringify(body),
  });
  const response = await worker.fetch(request, env);
  return { status: response.status, ...(await response.json()) };
}

test("a problem becomes an issue", async () => {
  const sent = await send({ kind: "problem", words: "It stopped\nafter a while", report: "== App ==\nTalewind 1", app: "Talewind 1, Android 15" });
  assert.deepEqual(sent, { status: 201, url: "https://github.com/someone/feedback/issues/1" });
  const [issue] = issues;
  assert.equal(issue.url, "https://api.github.com/repos/someone/feedback/issues");
  assert.equal(issue.headers.Authorization, "Bearer secret-token");
  assert.equal(issue.body.title, "It stopped");
  assert.deepEqual(issue.body.labels, ["bug"]);
  assert.match(issue.body.body, /^> It stopped\n> after a while\n\nSent from the app\. Talewind 1, Android 15\n\n<details>/);
  assert.match(issue.body.body, /```text\n== App ==\nTalewind 1\n```/);
});

test("an idea needs words and no report", async () => {
  assert.equal((await send({ kind: "idea", words: "A bigger play button" })).status, 201);
  assert.equal(issues[0].body.title, "Idea: A bigger play button");
  assert.deepEqual(issues[0].body.labels, ["enhancement"]);
  assert.equal((await send({ kind: "idea", words: " ", report: "x" })).status, 400);
  assert.equal((await send({ kind: "problem", words: "", report: "it crashed" })).status, 201);
});

test("refuses what isn't a report", async () => {
  const bad = [
    "", "nonsense", "null", "[]", {}, { kind: "constructor", words: "a" }, { kind: "problem" }, { kind: "problem", words: 5 },
    { kind: "problem", words: "a".repeat(5_001) }, { kind: "problem", report: "a".repeat(58_001) }, "a".repeat(300_000),
  ];
  for (const body of bad) assert.equal((await send(body)).status, 400);
  assert.equal(issues.length, 0);
});

test("text stays text", () => {
  const { title, body } = toIssue("problem", "@elric667 #1 https://spam.example ![x](http://y) <img src=z> www.spam.example", "a\n```\n@someone </details>", "");
  assert.ok(!/@\w|#\d|:\/\/|www\./.test(title));
  const words = body.split("\n")[0];
  assert.ok(!/@\w|#\d|:\/\/|www\.|<img|!\[/.test(words), words);
  // The report stays inside its one block.
  assert.equal(body.split("```").length, 3);
});

test("the longest report fits", () => {
  const { body } = toIssue("problem", "*".repeat(5_000), "`".repeat(58_000), "x".repeat(200));
  assert.ok(body.length <= 65_536);
  assert.ok(body.endsWith("</details>\n"));
});

test("limits one sender, and everyone together", async () => {
  let n = 0;
  const next = (address) => send({ kind: "idea", words: `Idea ${n++}` }, address);
  for (let i = 0; i < PER_SENDER_AN_HOUR; i++) assert.equal((await next("2001:db8:1:2:aaaa::1")).status, 201);
  // Another address from the same home.
  assert.equal((await next("2001:db8:1:2:bbbb::1")).status, 429);
  for (let i = PER_SENDER_AN_HOUR; i < FOR_EVERYONE_A_DAY; i++) assert.equal((await next(`10.0.0.${i}`)).status, 201);
  assert.equal((await next("10.0.1.1")).status, 429);
  assert.equal(issues.length, FOR_EVERYONE_A_DAY);
});

test("sending the same thing again makes no second issue", async () => {
  const first = await send({ kind: "idea", words: "Twice" });
  assert.deepEqual(await send({ kind: "idea", words: "Twice" }), { status: 200, url: first.url });
  assert.equal(issues.length, 1);
});

test("says so when GitHub or the token fails, without giving anything away", async () => {
  console.error = () => {};
  github = () => new Response("Bad credentials", { status: 401 });
  const failed = await send({ kind: "idea", words: "Hello" });
  assert.equal(failed.status, 502);
  assert.ok(!JSON.stringify(failed).includes("credentials"));
  github = () => Response.json({ html_url: "https://github.com/x" }, { status: 201 });
  assert.equal((await send({ kind: "idea", words: "Hello" })).status, 201);
  env.GITHUB_TOKEN = undefined;
  assert.equal((await send({ kind: "idea", words: "Hi" })).status, 503);
});
