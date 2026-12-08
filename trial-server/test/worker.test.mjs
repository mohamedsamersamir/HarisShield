// Tests for src/index.js with a fake in-memory KV.
// Run: node test/worker.test.mjs   (Node 18+; no dependencies, no network)
import worker from "../src/index.js";
import { createHash } from "node:crypto";

/** Expected activation code, computed independently with node:crypto
 *  (same scheme as License.kt). */
function expectedCode(deviceId, secret) {
  const normalized = deviceId.replace(/-/g, "").replace(/ /g, "").toUpperCase();
  const digest = createHash("sha256").update(secret + normalized, "utf8").digest();
  const value =
    ((digest[0] << 24) >>> 0) + (digest[1] << 16) + (digest[2] << 8) + digest[3];
  return String(value % 1000000).padStart(6, "0");
}

function fakeKv() {
  const store = new Map();
  return {
    store,
    async get(k) {
      return store.has(k) ? store.get(k) : null;
    },
    async put(k, v) {
      store.set(k, v);
    },
    async delete(k) {
      store.delete(k);
    },
    async list(opts) {
      const prefix = (opts && opts.prefix) || "";
      const keys = [];
      for (const k of store.keys()) {
        if (k.startsWith(prefix)) keys.push({ name: k });
      }
      return { keys, list_complete: true, cursor: "" };
    },
  };
}

let passed = 0;
let failed = 0;
function check(name, cond, extra = "") {
  if (cond) {
    passed++;
    console.log("PASS", name);
  } else {
    failed++;
    console.log("FAIL", name, extra);
  }
}

const env = {
  TRIAL_KV: fakeKv(),
  LICENSE_SECRET: "testsecret1234567890abcd",
  ADMIN_KEY: "adminkey123",
};
const base = "https://haris-trial.example.workers.dev";

// 1. First register: new device gets firstSeenMs ~= now, status "trial".
let r = await worker.fetch(
  new Request(base + "/register", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "ABCD-1234" }),
  }),
  env,
);
let j = await r.json();
check("register new device -> 200", r.status === 200, "status=" + r.status);
check("register new device -> status trial", j.status === "trial", JSON.stringify(j));
check(
  "register new device -> trialEndsAtMs = firstSeenMs + 72h",
  j.trialEndsAtMs === j.firstSeenMs + 72 * 60 * 60 * 1000,
);
const firstSeen = j.firstSeenMs;

// 2. Second register, same id: firstSeenMs must NOT change.
r = await worker.fetch(
  new Request(base + "/register", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "ABCD-1234" }),
  }),
  env,
);
j = await r.json();
check("register twice -> same firstSeenMs", j.firstSeenMs === firstSeen, JSON.stringify(j));

// 3. Different id: different firstSeenMs (>= first one, its own record).
r = await worker.fetch(
  new Request(base + "/register", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "WXYZ-9876" }),
  }),
  env,
);
j = await r.json();
check("different device -> own record", j.status === "trial" && j.firstSeenMs >= firstSeen);

// 4. GET /status for a known device returns the stored record.
r = await worker.fetch(new Request(base + "/status?deviceId=ABCD-1234"), env);
j = await r.json();
check("GET /status known -> same firstSeenMs", j.firstSeenMs === firstSeen, JSON.stringify(j));
check("GET /status known -> status trial", j.status === "trial");

// 5. GET /status for an unknown device -> status "unknown", nulls.
r = await worker.fetch(new Request(base + "/status?deviceId=NOPE-0000"), env);
j = await r.json();
check(
  "GET /status unknown -> unknown + nulls",
  j.status === "unknown" && j.firstSeenMs === null && j.trialEndsAtMs === null,
  JSON.stringify(j),
);

// 6. Expired: seed a record 73h in the past -> status "expired" on both endpoints.
env.TRIAL_KV.store.set("OLD-1111", String(Date.now() - 73 * 60 * 60 * 1000));
r = await worker.fetch(
  new Request(base + "/register", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "OLD-1111" }),
  }),
  env,
);
j = await r.json();
check("old record -> status expired", j.status === "expired", JSON.stringify(j));
r = await worker.fetch(new Request(base + "/status?deviceId=OLD-1111"), env);
j = await r.json();
check("GET old record -> status expired", j.status === "expired");

// 7. Validation: bad deviceIds -> 400.
for (const bad of ["", "has space", "bad!", "a".repeat(65), 123, null]) {
  r = await worker.fetch(
    new Request(base + "/register", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ deviceId: bad }),
    }),
    env,
  );
  check("invalid deviceId rejected: " + JSON.stringify(bad), r.status === 400, "status=" + r.status);
}
r = await worker.fetch(new Request(base + "/status?deviceId=bad!"), env);
check("GET invalid deviceId -> 400", r.status === 400);

// 8. Invalid JSON body -> 400; unknown path -> 404.
r = await worker.fetch(
  new Request(base + "/register", { method: "POST", body: "{not json" }),
  env,
);
check("invalid JSON -> 400", r.status === 400);
r = await worker.fetch(new Request(base + "/nope"), env);
check("unknown path -> 404", r.status === 404);

// 9. POST /claim: new device -> pending + 24h grace.
const beforeClaim = Date.now();
r = await worker.fetch(
  new Request(base + "/claim", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "CLM-0001", method: "instapay" }),
  }),
  env,
);
j = await r.json();
check("claim new device -> 200 + pending", r.status === 200 && j.status === "pending", JSON.stringify(j));
check(
  "claim new device -> graceUntilMs ~= now + 24h",
  typeof j.graceUntilMs === "number" &&
    j.graceUntilMs >= beforeClaim + 24 * 60 * 60 * 1000 &&
    j.graceUntilMs <= Date.now() + 24 * 60 * 60 * 1000,
  JSON.stringify(j),
);
const grace1 = j.graceUntilMs;

// 10. GET /status after claim -> grace + pending, no code yet.
r = await worker.fetch(new Request(base + "/status?deviceId=CLM-0001"), env);
j = await r.json();
check("status after claim -> claimStatus pending", j.claimStatus === "pending", JSON.stringify(j));
check("status after claim -> graceUntilMs matches", j.graceUntilMs === grace1, JSON.stringify(j));
check("status after claim -> activationCode null", j.activationCode === null, JSON.stringify(j));

// 11. Re-claim while pending -> same grace (idempotent), claimedAtMs unchanged.
r = await worker.fetch(
  new Request(base + "/claim", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "CLM-0001", method: "wallet" }),
  }),
  env,
);
j = await r.json();
check("re-claim pending -> same graceUntilMs", j.graceUntilMs === grace1, JSON.stringify(j));
check("re-claim pending -> still pending", j.status === "pending", JSON.stringify(j));
const claimRaw = await env.TRIAL_KV.get("claim:CLM-0001");
check("re-claim pending -> method kept as first (instapay)", JSON.parse(claimRaw).method === "instapay", claimRaw);

// 12. Claim validation: bad deviceId -> 400.
r = await worker.fetch(
  new Request(base + "/claim", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "bad!", method: "instapay" }),
  }),
  env,
);
check("claim bad deviceId -> 400", r.status === 400, "status=" + r.status);

// 13. Approve with wrong admin key -> 403; with right key -> code matches scheme.
r = await worker.fetch(
  new Request(base + "/admin/approve", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "CLM-0001", adminKey: "wrongkey" }),
  }),
  env,
);
check("approve wrong key -> 403", r.status === 403, "status=" + r.status);
r = await worker.fetch(
  new Request(base + "/admin/approve", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "CLM-0001", adminKey: "adminkey123" }),
  }),
  env,
);
j = await r.json();
const wantCode = expectedCode("CLM-0001", "testsecret1234567890abcd");
check("approve right key -> 200 + approved", r.status === 200 && j.status === "approved", JSON.stringify(j));
check("approve -> code matches License.kt scheme", j.activationCode === wantCode, `got ${j.activationCode} want ${wantCode}`);
check("approve -> code is 6 digits", /^\d{6}$/.test(j.activationCode || ""), JSON.stringify(j));

// 14. GET /status after approve -> approved + code delivered.
r = await worker.fetch(new Request(base + "/status?deviceId=CLM-0001"), env);
j = await r.json();
check("status after approve -> claimStatus approved", j.claimStatus === "approved", JSON.stringify(j));
check("status after approve -> activationCode delivered", j.activationCode === wantCode, JSON.stringify(j));

// 15. Approve again -> same code (idempotent).
r = await worker.fetch(
  new Request(base + "/admin/approve", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "CLM-0001", adminKey: "adminkey123" }),
  }),
  env,
);
j = await r.json();
check("approve twice -> same code", j.activationCode === wantCode, JSON.stringify(j));

// 16. Reject flow on a second device: claim -> reject -> grace gone, status rejected.
r = await worker.fetch(
  new Request(base + "/claim", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "CLM-0002", method: "wallet" }),
  }),
  env,
);
j = await r.json();
check("claim second device -> pending", r.status === 200 && j.status === "pending");
r = await worker.fetch(
  new Request(base + "/admin/reject", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "CLM-0002", adminKey: "wrongkey" }),
  }),
  env,
);
check("reject wrong key -> 403", r.status === 403, "status=" + r.status);
r = await worker.fetch(
  new Request(base + "/admin/reject", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "CLM-0002", adminKey: "adminkey123" }),
  }),
  env,
);
j = await r.json();
check("reject right key -> 200 + rejected", r.status === 200 && j.status === "rejected", JSON.stringify(j));
r = await worker.fetch(new Request(base + "/status?deviceId=CLM-0002"), env);
j = await r.json();
check("status after reject -> claimStatus rejected", j.claimStatus === "rejected", JSON.stringify(j));
check("status after reject -> graceUntilMs null", j.graceUntilMs === null, JSON.stringify(j));
check("status after reject -> activationCode null", j.activationCode === null, JSON.stringify(j));

// 17. Re-claim after rejection -> fresh pending claim recorded for seller
// approval, but NO new grace (one grace per device, ever).
r = await worker.fetch(
  new Request(base + "/claim", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "CLM-0002", method: "instapay" }),
  }),
  env,
);
j = await r.json();
check(
  "re-claim after reject -> pending recorded, graceUntilMs null",
  r.status === 200 && j.status === "pending" && j.graceUntilMs === null,
  JSON.stringify(j),
);
r = await worker.fetch(new Request(base + "/status?deviceId=CLM-0002"), env);
j = await r.json();
check("status after re-claim -> claimStatus pending", j.claimStatus === "pending", JSON.stringify(j));
check("status after re-claim -> graceUntilMs null (no new grace)", j.graceUntilMs === null, JSON.stringify(j));
check("status after re-claim -> activationCode null", j.activationCode === null, JSON.stringify(j));

// 18. Approve/reject with no claim -> 404.
r = await worker.fetch(
  new Request(base + "/admin/approve", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "NONE-9999", adminKey: "adminkey123" }),
  }),
  env,
);
check("approve with no claim -> 404", r.status === 404, "status=" + r.status);

// 19. Admin page: no key -> 403; right key -> 200 HTML listing the pending claim.
r = await worker.fetch(new Request(base + "/admin"), env);
check("admin page no key -> 403", r.status === 403, "status=" + r.status);
r = await worker.fetch(new Request(base + "/admin?key=adminkey123"), env);
const adminHtml = await r.text();
check("admin page right key -> 200", r.status === 200, "status=" + r.status);
check("admin page lists pending CLM-0002", adminHtml.includes("CLM-0002"), adminHtml.slice(0, 200));
check("admin page hides approved CLM-0001", !adminHtml.includes("CLM-0001"), adminHtml.slice(0, 200));

// 20. GET /status for an unknown device still returns the new fields.
r = await worker.fetch(new Request(base + "/status?deviceId=NOPE-0000"), env);
j = await r.json();
check(
  "status unknown -> claim fields present",
  j.claimStatus === "none" && j.graceUntilMs === null && j.activationCode === null,
  JSON.stringify(j),
);

// 21. Foreign claim (v2.4 English mode): method we_wallet_intl -> pending +
// grace, stored as-is; admin page flags it as foreign with the $9.99 amount.
r = await worker.fetch(
  new Request(base + "/claim", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "INTL-0001", method: "we_wallet_intl" }),
  }),
  env,
);
j = await r.json();
check(
  "foreign claim -> pending + grace",
  r.status === 200 && j.status === "pending" && typeof j.graceUntilMs === "number",
  JSON.stringify(j),
);
const intlRaw = await env.TRIAL_KV.get("claim:INTL-0001");
check("foreign claim -> method stored", JSON.parse(intlRaw).method === "we_wallet_intl", intlRaw);
r = await worker.fetch(new Request(base + "/admin?key=adminkey123"), env);
const adminHtml2 = await r.text();
check("admin page lists foreign claim", adminHtml2.includes("INTL-0001"));
check("admin page flags foreign claim (أجنبي)", adminHtml2.includes("أجنبي"));
check("admin page shows foreign amount $9.99 ≈ 540", adminHtml2.includes("$9.99") && adminHtml2.includes("540"));
check("admin page highlights foreign row", adminHtml2.includes('class="row foreign"'));

// 22. Arabic claim (v2.4 code) shows the 399 EGP expectation on the admin page.
r = await worker.fetch(
  new Request(base + "/claim", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "ARAB-0001", method: "instapay" }),
  }),
  env,
);
j = await r.json();
check("arabic claim -> pending", r.status === 200 && j.status === "pending", JSON.stringify(j));
r = await worker.fetch(new Request(base + "/admin?key=adminkey123"), env);
const adminHtml3 = await r.text();
check("admin page lists arabic claim", adminHtml3.includes("ARAB-0001"));
check("admin page shows arabic amount 399", adminHtml3.includes("399 جنيه"));
check("admin page shows arabic method label", adminHtml3.includes("إنستاباي"));

// 23. Old v2.3 client claim (Arabic label as method) still works and displays.
r = await worker.fetch(
  new Request(base + "/claim", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "OLDV-0001", method: "محفظة وي" }),
  }),
  env,
);
j = await r.json();
check("v2.3 label claim -> pending + grace", r.status === 200 && j.status === "pending", JSON.stringify(j));
r = await worker.fetch(new Request(base + "/admin?key=adminkey123"), env);
const adminHtml4 = await r.text();
check("admin page lists v2.3 claim with wallet label", adminHtml4.includes("OLDV-0001") && adminHtml4.includes("محفظة وي"));

// 24. Foreign claim approve flow: code delivered via /status like any claim.
r = await worker.fetch(
  new Request(base + "/admin/approve", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId: "INTL-0001", adminKey: "adminkey123" }),
  }),
  env,
);
j = await r.json();
check(
  "foreign approve -> code matches scheme",
  r.status === 200 && j.activationCode === expectedCode("INTL-0001", "testsecret1234567890abcd"),
  JSON.stringify(j),
);
r = await worker.fetch(new Request(base + "/status?deviceId=INTL-0001"), env);
j = await r.json();
check(
  "foreign status after approve -> code delivered",
  j.claimStatus === "approved" && j.activationCode === expectedCode("INTL-0001", "testsecret1234567890abcd"),
  JSON.stringify(j),
);

// --- One grace per device, ever (grace loophole fix) ---
async function doClaim(deviceId, method) {
  const res = await worker.fetch(
    new Request(base + "/claim", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ deviceId, method }),
    }),
    env,
  );
  return { status: res.status, body: await res.json() };
}
async function doAdmin(action, deviceId) {
  const res = await worker.fetch(
    new Request(base + "/admin/" + action, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ deviceId, adminKey: "adminkey123" }),
    }),
    env,
  );
  return { status: res.status, body: await res.json() };
}
async function doStatus(deviceId) {
  const res = await worker.fetch(new Request(base + "/status?deviceId=" + deviceId), env);
  return { status: res.status, body: await res.json() };
}

// 25. Full cycle on a fresh device: first claim grants grace; pending
// re-claim returns the same grace; after the grace lapses while pending,
// re-claim does NOT extend it.
let c = await doClaim("GRACE-0001", "instapay");
check(
  "grace cycle: first claim -> pending + 24h grace",
  c.status === 200 && c.body.status === "pending" && c.body.graceUntilMs > Date.now(),
  JSON.stringify(c.body),
);
const graceFirst = c.body.graceUntilMs;
check(
  "grace cycle: grace-used marker written on first claim",
  (await env.TRIAL_KV.get("grace-used:GRACE-0001")) !== null,
);
c = await doClaim("GRACE-0001", "instapay");
check("grace cycle: pending re-claim -> same grace, no extension", c.body.graceUntilMs === graceFirst, JSON.stringify(c.body));
// Simulate 24h passing with the claim still pending.
env.TRIAL_KV.store.set("grace:GRACE-0001", String(Date.now() - 1000));
c = await doClaim("GRACE-0001", "instapay");
check(
  "grace cycle: pending re-claim after lapse -> graceUntilMs null, not refreshed",
  c.body.status === "pending" && c.body.graceUntilMs === null,
  JSON.stringify(c.body),
);
let s = await doStatus("GRACE-0001");
check(
  "grace cycle: status after lapse -> pending, grace null",
  s.body.claimStatus === "pending" && s.body.graceUntilMs === null,
  JSON.stringify(s.body),
);

// 26. Reject, then re-claim: recorded pending, still no grace; approving
// that second claim delivers the code; approved re-claim stays approved
// with no new grace and the code still delivered via /status.
let a = await doAdmin("reject", "GRACE-0001");
check("grace cycle: reject -> rejected", a.status === 200 && a.body.status === "rejected", JSON.stringify(a.body));
c = await doClaim("GRACE-0001", "we_wallet");
check(
  "grace cycle: re-claim after reject -> pending, graceUntilMs null",
  c.body.status === "pending" && c.body.graceUntilMs === null,
  JSON.stringify(c.body),
);
s = await doStatus("GRACE-0001");
check(
  "grace cycle: status of second claim -> pending, grace null, code null",
  s.body.claimStatus === "pending" && s.body.graceUntilMs === null && s.body.activationCode === null,
  JSON.stringify(s.body),
);
a = await doAdmin("approve", "GRACE-0001");
check(
  "grace cycle: approve second claim -> code matches scheme",
  a.status === 200 && a.body.activationCode === expectedCode("GRACE-0001", "testsecret1234567890abcd"),
  JSON.stringify(a.body),
);
s = await doStatus("GRACE-0001");
check(
  "grace cycle: status after approve -> approved + code delivered",
  s.body.claimStatus === "approved" &&
    s.body.activationCode === expectedCode("GRACE-0001", "testsecret1234567890abcd"),
  JSON.stringify(s.body),
);
c = await doClaim("GRACE-0001", "instapay");
check(
  "grace cycle: approved re-claim -> approved, no new grace",
  c.body.status === "approved" && c.body.graceUntilMs === null,
  JSON.stringify(c.body),
);

// 27. Repeat loop stays closed: reject a no-grace second claim and claim a
// third time -> still pending with no grace.
a = await doAdmin("reject", "CLM-0002");
check("repeat loop: reject second claim -> rejected", a.body.status === "rejected", JSON.stringify(a.body));
c = await doClaim("CLM-0002", "instapay");
check(
  "repeat loop: third claim -> pending, graceUntilMs null",
  c.body.status === "pending" && c.body.graceUntilMs === null,
  JSON.stringify(c.body),
);

// 28. Legacy devices (pre-marker state seeded directly in KV):
// (a) rejected claim, no marker/grace -> re-claim gets no grace, marker backfilled.
env.TRIAL_KV.store.set(
  "claim:LEGACY-0001",
  JSON.stringify({ method: "instapay", claimedAtMs: Date.now() - 48 * 60 * 60 * 1000, status: "rejected" }),
);
c = await doClaim("LEGACY-0001", "instapay");
check(
  "legacy rejected claim -> re-claim pending, no grace",
  c.body.status === "pending" && c.body.graceUntilMs === null,
  JSON.stringify(c.body),
);
check(
  "legacy rejected claim -> grace-used marker backfilled",
  (await env.TRIAL_KV.get("grace-used:LEGACY-0001")) !== null,
);
// (b) pending claim with lapsed grace, no marker -> re-claim does not refresh.
env.TRIAL_KV.store.set(
  "claim:LEGACY-0002",
  JSON.stringify({ method: "محفظة وي", claimedAtMs: Date.now() - 48 * 60 * 60 * 1000, status: "pending" }),
);
env.TRIAL_KV.store.set("grace:LEGACY-0002", String(Date.now() - 24 * 60 * 60 * 1000));
c = await doClaim("LEGACY-0002", "we_wallet");
check(
  "legacy pending + lapsed grace -> re-claim pending, grace not refreshed",
  c.body.status === "pending" && c.body.graceUntilMs === null,
  JSON.stringify(c.body),
);
// (c) approved claim + code, no marker -> approved re-claim preserved.
env.TRIAL_KV.store.set(
  "claim:LEGACY-0003",
  JSON.stringify({ method: "instapay", claimedAtMs: Date.now() - 72 * 60 * 60 * 1000, status: "approved" }),
);
env.TRIAL_KV.store.set("code:LEGACY-0003", expectedCode("LEGACY-0003", "testsecret1234567890abcd"));
c = await doClaim("LEGACY-0003", "instapay");
check(
  "legacy approved -> re-claim approved, no new grace",
  c.body.status === "approved" && c.body.graceUntilMs === null,
  JSON.stringify(c.body),
);
s = await doStatus("LEGACY-0003");
check(
  "legacy approved -> code still delivered via status",
  s.body.activationCode === expectedCode("LEGACY-0003", "testsecret1234567890abcd"),
  JSON.stringify(s.body),
);
// (d) grace key only (claim record gone), grace lapsed -> claim gets no grace.
env.TRIAL_KV.store.set("grace:LEGACY-0004", String(Date.now() - 1000));
c = await doClaim("LEGACY-0004", "instapay");
check(
  "legacy grace-only -> claim pending, no new grace",
  c.body.status === "pending" && c.body.graceUntilMs === null,
  JSON.stringify(c.body),
);

// 29. Old v2.3 Arabic method labels still work in the no-grace path:
// reject the v2.3-label claim from section 23, re-claim with the other
// Arabic label -> pending recorded, no grace, admin page shows the label.
a = await doAdmin("reject", "OLDV-0001");
check("v2.3 label: reject -> rejected", a.body.status === "rejected", JSON.stringify(a.body));
c = await doClaim("OLDV-0001", "إنستاباي");
check(
  "v2.3 label: re-claim with Arabic label -> pending, no grace",
  c.body.status === "pending" && c.body.graceUntilMs === null,
  JSON.stringify(c.body),
);
r = await worker.fetch(new Request(base + "/admin?key=adminkey123"), env);
const adminHtml5 = await r.text();
check(
  "v2.3 label: admin page lists re-claim with إنستاباي + 399",
  adminHtml5.includes("OLDV-0001") && adminHtml5.includes("إنستاباي") && adminHtml5.includes("399 جنيه"),
);

console.log(`\n${passed} passed, ${failed} failed`);
process.exit(failed === 0 ? 0 : 1);
