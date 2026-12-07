// Tests for src/index.js with a fake in-memory KV.
// Run: node test/worker.test.mjs   (Node 18+; no dependencies, no network)
import worker from "../src/index.js";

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

const env = { TRIAL_KV: fakeKv() };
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

console.log(`\n${passed} passed, ${failed} failed`);
process.exit(failed === 0 ? 0 : 1);
