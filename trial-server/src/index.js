/**
 * HarisShield — trial registration + temporary payment server
 * (Cloudflare Worker + KV).
 *
 * Job 1 — trial: remember the first time each device ever ran the app, so
 * the 3-day free trial cannot be restarted by uninstalling and reinstalling.
 * No personal data is stored — only deviceId -> firstSeenMs (a number).
 *
 * Job 2 — temporary automatic payment (v2.3, InstaPay / mobile wallet):
 * the customer pays by transfer the way they already know, taps
 * "أرسلت الدفع" in the app, and the server grants a 24h grace unlock
 * immediately. The seller approves the payment once a day on a small admin
 * page; approval generates the permanent activation code and the app picks
 * it up by polling /status. No code is ever issued from a screenshot —
 * approval is a human tap (or, later, a bank-SMS match).
 *
 * deviceId = the device code the app shows (e.g. "ABCD-1234"), derived from
 * ANDROID_ID. It is stable across reinstalls of the same app on the same
 * device and only changes on a factory reset.
 *
 * Secrets (Worker secrets, NEVER in the repo):
 *   LICENSE_SECRET — the same 24-char secret compiled into the app
 *     (License.kt); used to derive activation codes server-side.
 *   ADMIN_KEY — a random string; required for /admin/* calls.
 *
 * Endpoints:
 *   POST /register  {"deviceId": "ABCD-1234"}
 *     -> {"deviceId","firstSeenMs","trialEndsAtMs","status"}  status: "trial" | "expired"
 *        New deviceId: firstSeenMs = server time now, stored forever (never overwritten).
 *        Known deviceId: the stored firstSeenMs is returned unchanged.
 *   GET /status?deviceId=ABCD-1234
 *     -> trial fields + {"graceUntilMs","claimStatus","activationCode"}
 *        claimStatus: "none" | "pending" | "approved" | "rejected"
 *        activationCode is returned only when the claim was approved.
 *        Unknown deviceId: firstSeenMs/trialEndsAtMs null, status "unknown".
 *   POST /claim  {"deviceId": "ABCD-1234", "method": "..."}
 *     -> {"deviceId","status":"pending","graceUntilMs"}
 *        Creates a pending claim. The 24h grace unlock is granted ONCE
 *        per device, ever (tracked by a durable grace-used:<id> marker):
 *        the first claim grants it; re-claim while pending returns the
 *        same grace with no extension (even after it lapses); re-claim
 *        after rejection records a fresh pending claim for seller
 *        approval but grants NO new grace (graceUntilMs null) — the
 *        device stays locked until the seller approves.
 *        Method codes (v2.4+): "instapay" | "we_wallet" (Arabic mode,
 *        399 EGP) and "we_wallet_intl" (English mode, $9.99 sent from
 *        abroad to the WE Pay wallet, lands as ~540 EGP). v2.3 clients
 *        sent the Arabic label ("إنستاباي" / "محفظة وي") — still accepted
 *        and displayed the same way on the admin page.
 *   POST /admin/approve  {"deviceId","adminKey"} -> {"deviceId","status":"approved","activationCode"}
 *   POST /admin/reject   {"deviceId","adminKey"} -> {"deviceId","status":"rejected"}
 *   GET  /admin?key=ADMIN_KEY — tiny Arabic admin page listing pending
 *        claims with Approve / Reject buttons.
 */

const TRIAL_MS = 72 * 60 * 60 * 1000; // 3 days
const GRACE_MS = 24 * 60 * 60 * 1000; // 24 hours
const DEVICE_ID_RE = /^[A-Za-z0-9-]{1,64}$/;

const claimKey = (id) => `claim:${id}`;
const graceKey = (id) => `grace:${id}`;
const codeKey = (id) => `code:${id}`;
// Durable "this device already consumed its one grace" marker. Separate
// from grace:<id> (which is deleted on rejection and lapses after 24h),
// and never deleted, so reject -> re-claim cannot mint a second grace.
const graceUsedKey = (id) => `grace-used:${id}`;

function isValidDeviceId(v) {
  return typeof v === "string" && DEVICE_ID_RE.test(v);
}

function jsonResponse(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: {
      "Content-Type": "application/json",
      "Access-Control-Allow-Origin": "*",
    },
  });
}

function trialPayload(deviceId, firstSeenMs, now) {
  return {
    deviceId,
    firstSeenMs,
    trialEndsAtMs: firstSeenMs + TRIAL_MS,
    status: now < firstSeenMs + TRIAL_MS ? "trial" : "expired",
  };
}

/** Activation code: same scheme as License.kt — first 4 bytes of
 *  SHA-256(SECRET + normalizedDeviceCode), big-endian, mod 1,000,000,
 *  zero-padded to 6 digits. */
async function activationCode(deviceId, secret) {
  const normalized = deviceId.replace(/-/g, "").replace(/ /g, "").toUpperCase();
  const data = new TextEncoder().encode(secret + normalized);
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", data));
  const value =
    ((digest[0] << 24) >>> 0) +
    (digest[1] << 16) +
    (digest[2] << 8) +
    digest[3];
  return String(value % 1000000).padStart(6, "0");
}

async function readClaim(env, deviceId) {
  const raw = await env.TRIAL_KV.get(claimKey(deviceId));
  if (raw === null) return null;
  try {
    const c = JSON.parse(raw);
    if (c && typeof c.status === "string" && typeof c.claimedAtMs === "number") return c;
  } catch {
    // Corrupt claim: treat as absent.
  }
  return null;
}

async function readGraceUntil(env, deviceId) {
  const raw = await env.TRIAL_KV.get(graceKey(deviceId));
  if (raw === null) return null;
  const ms = Number(raw);
  if (!Number.isFinite(ms)) return null;
  return ms;
}

/** Has this device already consumed its one grace unlock?
 *  Devices from before the grace-used marker existed have no marker, but
 *  under the old code every claim was granted a grace, so any pre-existing
 *  claim record (pending/approved/rejected), grace key, or activation
 *  code proves the grace was already given. */
async function graceAlreadyUsed(env, deviceId, existingClaim) {
  if ((await env.TRIAL_KV.get(graceUsedKey(deviceId))) !== null) return true;
  if (existingClaim) return true;
  if ((await env.TRIAL_KV.get(graceKey(deviceId))) !== null) return true;
  if ((await env.TRIAL_KV.get(codeKey(deviceId))) !== null) return true;
  return false;
}

/** Write the grace-used marker if absent (backfills pre-marker devices so
 *  the record stays durable even if other keys are later removed). */
async function ensureGraceUsed(env, deviceId, whenMs) {
  if ((await env.TRIAL_KV.get(graceUsedKey(deviceId))) === null) {
    await env.TRIAL_KV.put(graceUsedKey(deviceId), String(whenMs));
  }
}

async function handleRegister(request, env) {
  let body;
  try {
    body = await request.json();
  } catch {
    return jsonResponse({ error: "invalid_json" }, 400);
  }
  const deviceId = body && body.deviceId;
  if (!isValidDeviceId(deviceId)) {
    return jsonResponse({ error: "invalid_deviceId" }, 400);
  }

  const now = Date.now();
  const stored = await env.TRIAL_KV.get(deviceId);
  if (stored !== null) {
    const firstSeenMs = Number(stored);
    if (Number.isFinite(firstSeenMs)) {
      return jsonResponse(trialPayload(deviceId, firstSeenMs, now));
    }
    // Corrupt value: fall through and re-register.
  }
  await env.TRIAL_KV.put(deviceId, String(now));
  return jsonResponse(trialPayload(deviceId, now, now));
}

async function handleStatus(request, env) {
  const deviceId = new URL(request.url).searchParams.get("deviceId");
  if (!isValidDeviceId(deviceId)) {
    return jsonResponse({ error: "invalid_deviceId" }, 400);
  }
  const now = Date.now();
  const claim = await readClaim(env, deviceId);
  const graceUntilMs = await readGraceUntil(env, deviceId);
  const activeGrace = graceUntilMs !== null && graceUntilMs > now ? graceUntilMs : null;
  let activationCodeOut = null;
  if (claim && claim.status === "approved") {
    activationCodeOut = await env.TRIAL_KV.get(codeKey(deviceId));
  }
  const claimFields = {
    graceUntilMs: activeGrace,
    claimStatus: claim ? claim.status : "none",
    activationCode: activationCodeOut,
  };
  const stored = await env.TRIAL_KV.get(deviceId);
  if (stored === null) {
    return jsonResponse({
      deviceId,
      firstSeenMs: null,
      trialEndsAtMs: null,
      status: "unknown",
      ...claimFields,
    });
  }
  const firstSeenMs = Number(stored);
  if (!Number.isFinite(firstSeenMs)) {
    return jsonResponse({ error: "corrupt_record" }, 500);
  }
  return jsonResponse({
    ...trialPayload(deviceId, firstSeenMs, now),
    ...claimFields,
  });
}

async function handleClaim(request, env) {
  let body;
  try {
    body = await request.json();
  } catch {
    return jsonResponse({ error: "invalid_json" }, 400);
  }
  const deviceId = body && body.deviceId;
  if (!isValidDeviceId(deviceId)) {
    return jsonResponse({ error: "invalid_deviceId" }, 400);
  }
  const method =
    typeof body.method === "string" && body.method.length >= 1 && body.method.length <= 32
      ? body.method
      : "unknown";

  const now = Date.now();
  const existing = await readClaim(env, deviceId);
  if (existing && existing.status === "approved") {
    await ensureGraceUsed(env, deviceId, existing.claimedAtMs);
    const graceUntilMs = await readGraceUntil(env, deviceId);
    return jsonResponse({
      deviceId,
      status: "approved",
      graceUntilMs: graceUntilMs !== null && graceUntilMs > now ? graceUntilMs : null,
    });
  }
  if (existing && existing.status === "pending") {
    // Same claim, same grace: return the original grace window unchanged.
    // If it already lapsed (or this pending claim never had one because
    // the device's grace was consumed earlier), grant nothing new — one
    // grace per device, ever. claimedAtMs/method stay as first recorded.
    await ensureGraceUsed(env, deviceId, existing.claimedAtMs);
    const graceUntilMs = await readGraceUntil(env, deviceId);
    return jsonResponse({
      deviceId,
      status: "pending",
      graceUntilMs: graceUntilMs !== null && graceUntilMs > now ? graceUntilMs : null,
    });
  }
  // No claim, or a rejected one: record a fresh pending claim either way,
  // so the seller can still approve a genuine later payment. But the 24h
  // grace is granted only if this device has never consumed one.
  const used = await graceAlreadyUsed(env, deviceId, existing);
  await env.TRIAL_KV.put(
    claimKey(deviceId),
    JSON.stringify({ method, claimedAtMs: now, status: "pending" }),
  );
  if (used) {
    await ensureGraceUsed(env, deviceId, existing ? existing.claimedAtMs : now);
    // Clear any stale grace (expired, or left over from an inconsistent
    // state) so /status reports no grace until approval.
    await env.TRIAL_KV.delete(graceKey(deviceId));
    return jsonResponse({ deviceId, status: "pending", graceUntilMs: null });
  }
  const graceUntilMs = now + GRACE_MS;
  // Marker first: never grant a grace without recording it as consumed.
  await ensureGraceUsed(env, deviceId, now);
  await env.TRIAL_KV.put(graceKey(deviceId), String(graceUntilMs));
  return jsonResponse({ deviceId, status: "pending", graceUntilMs });
}

function checkAdminKey(request, env, body) {
  const key = body && body.adminKey;
  return typeof env.ADMIN_KEY === "string" && env.ADMIN_KEY.length > 0 && key === env.ADMIN_KEY;
}

async function handleAdminApprove(request, env) {
  let body;
  try {
    body = await request.json();
  } catch {
    return jsonResponse({ error: "invalid_json" }, 400);
  }
  if (!checkAdminKey(request, env, body)) {
    return jsonResponse({ error: "forbidden" }, 403);
  }
  const deviceId = body && body.deviceId;
  if (!isValidDeviceId(deviceId)) {
    return jsonResponse({ error: "invalid_deviceId" }, 400);
  }
  if (typeof env.LICENSE_SECRET !== "string" || env.LICENSE_SECRET.length === 0) {
    return jsonResponse({ error: "server_not_configured" }, 500);
  }
  const claim = await readClaim(env, deviceId);
  if (!claim) {
    return jsonResponse({ error: "no_claim" }, 404);
  }
  const existingCode = await env.TRIAL_KV.get(codeKey(deviceId));
  if (claim.status === "approved" && existingCode) {
    return jsonResponse({ deviceId, status: "approved", activationCode: existingCode });
  }
  const code = await activationCode(deviceId, env.LICENSE_SECRET);
  await ensureGraceUsed(env, deviceId, claim.claimedAtMs);
  await env.TRIAL_KV.put(codeKey(deviceId), code);
  await env.TRIAL_KV.put(
    claimKey(deviceId),
    JSON.stringify({ ...claim, status: "approved" }),
  );
  return jsonResponse({ deviceId, status: "approved", activationCode: code });
}

async function handleAdminReject(request, env) {
  let body;
  try {
    body = await request.json();
  } catch {
    return jsonResponse({ error: "invalid_json" }, 400);
  }
  if (!checkAdminKey(request, env, body)) {
    return jsonResponse({ error: "forbidden" }, 403);
  }
  const deviceId = body && body.deviceId;
  if (!isValidDeviceId(deviceId)) {
    return jsonResponse({ error: "invalid_deviceId" }, 400);
  }
  const claim = await readClaim(env, deviceId);
  if (!claim) {
    return jsonResponse({ error: "no_claim" }, 404);
  }
  await env.TRIAL_KV.put(
    claimKey(deviceId),
    JSON.stringify({ ...claim, status: "rejected" }),
  );
  // The grace this claim carried (if any) stays consumed forever:
  // a later re-claim is recorded for approval but gets no new grace.
  await ensureGraceUsed(env, deviceId, claim.claimedAtMs);
  await env.TRIAL_KV.delete(graceKey(deviceId));
  await env.TRIAL_KV.delete(codeKey(deviceId));
  return jsonResponse({ deviceId, status: "rejected" });
}

function escapeHtml(s) {
  return String(s)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

/** Display info for a claim's payment method on the admin page: an Arabic
 *  label plus the amount the seller should look for in InstaPay / the WE
 *  wallet before approving. Foreign claims (English mode, $9.99 sent from
 *  abroad) are flagged so they stand out. Unknown methods (older clients)
 *  are shown as-is with no amount hint. */
function methodInfo(method) {
  switch (method) {
    case "instapay":
    case "إنستاباي":
      return { label: "إنستاباي", amount: "399 جنيه", foreign: false };
    case "we_wallet":
    case "wallet":
    case "محفظة وي":
      return { label: "محفظة وي", amount: "399 جنيه", foreign: false };
    case "we_wallet_intl":
      return {
        label: "أجنبي — محفظة وي (تحويل من الخارج)",
        amount: "$9.99 ≈ 540 جنيه",
        foreign: true,
      };
    default:
      return { label: String(method), amount: "", foreign: false };
  }
}

async function handleAdminPage(request, env) {
  const key = new URL(request.url).searchParams.get("key");
  if (typeof env.ADMIN_KEY !== "string" || env.ADMIN_KEY.length === 0 || key !== env.ADMIN_KEY) {
    return new Response("غير مصرّح", { status: 403, headers: { "Content-Type": "text/plain; charset=utf-8" } });
  }
  const list = await env.TRIAL_KV.list({ prefix: "claim:" });
  const rows = [];
  for (const item of list.keys) {
    const claim = await readClaim(env, item.name.slice("claim:".length));
    if (claim && claim.status === "pending") {
      rows.push({ deviceId: item.name.slice("claim:".length), ...claim });
    }
  }
  rows.sort((a, b) => a.claimedAtMs - b.claimedAtMs);
  const rowsHtml =
    rows.length === 0
      ? "<p>لا توجد طلبات دفع بانتظار المراجعة.</p>"
      : rows
          .map((r) => {
            const info = methodInfo(r.method);
            const amountHtml = info.amount
              ? `<br><span class="amt">المبلغ المتوقع: ${escapeHtml(info.amount)}</span>`
              : "";
            return `<div class="row${info.foreign ? " foreign" : ""}">
  <div><b>${escapeHtml(r.deviceId)}</b> — ${escapeHtml(info.label)}${amountHtml}<br>
  <span class="t">${escapeHtml(new Date(r.claimedAtMs).toLocaleString("ar-EG"))}</span></div>
  <div class="btns">
    <button class="ok" onclick="decide('${escapeHtml(r.deviceId)}','approve')">موافقة ✓</button>
    <button class="no" onclick="decide('${escapeHtml(r.deviceId)}','reject')">رفض ✕</button>
  </div>
</div>`;
          })
          .join("\n");
  const html = `<!DOCTYPE html>
<html lang="ar" dir="rtl"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>حارس — مراجعة طلبات الدفع</title>
<style>body{font-family:sans-serif;max-width:640px;margin:0 auto;padding:16px}
.row{border:1px solid #ccc;border-radius:8px;padding:12px;margin:10px 0;display:flex;justify-content:space-between;align-items:center;gap:8px}
.row.foreign{border:2px solid #b58900;background:#fff8e1}
.amt{font-weight:bold}
.t{color:#666;font-size:13px}.btns{display:flex;gap:6px}
button{padding:10px 14px;font-size:16px;border-radius:8px;border:0;cursor:pointer}
.ok{background:#1a7f37;color:#fff}.no{background:#c00;color:#fff}</style>
</head><body>
<h2>طلبات الدفع بانتظار المراجعة (${rows.length})</h2>
<p>تأكد من وصول التحويل بالمبلغ المتوقع في إنستاباي / المحفظة قبل الموافقة (الطلبات الأجنبية مميزة باللون الأصفر). الموافقة ترسل كود التفعيل الدائم للتطبيق تلقائياً.</p>
${rowsHtml}
<script>
const key = new URLSearchParams(location.search).get('key');
async function decide(deviceId, action) {
  if (action === 'approve' && !confirm('تأكيد وصول الدفع لكود ' + deviceId + '؟')) return;
  if (action === 'reject' && !confirm('رفض طلب ' + deviceId + '؟ سيلغى التفعيل المؤقت.')) return;
  const r = await fetch('/admin/' + action, {method:'POST',headers:{'Content-Type':'application/json'},body: JSON.stringify({deviceId, adminKey: key})});
  const j = await r.json();
  alert(action === 'approve' ? ('تمت الموافقة. كود التفعيل: ' + (j.activationCode || '')) : 'تم الرفض.');
  location.reload();
}
</script>
</body></html>`;
  return new Response(html, { headers: { "Content-Type": "text/html; charset=utf-8" } });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    try {
      if (request.method === "POST" && url.pathname === "/register") {
        return await handleRegister(request, env);
      }
      if (request.method === "GET" && url.pathname === "/status") {
        return await handleStatus(request, env);
      }
      if (request.method === "POST" && url.pathname === "/claim") {
        return await handleClaim(request, env);
      }
      if (request.method === "POST" && url.pathname === "/admin/approve") {
        return await handleAdminApprove(request, env);
      }
      if (request.method === "POST" && url.pathname === "/admin/reject") {
        return await handleAdminReject(request, env);
      }
      if (request.method === "GET" && url.pathname === "/admin") {
        return await handleAdminPage(request, env);
      }
      if (request.method === "OPTIONS") {
        return new Response(null, {
          status: 204,
          headers: { "Access-Control-Allow-Origin": "*" },
        });
      }
      return jsonResponse({ error: "not_found" }, 404);
    } catch (e) {
      return jsonResponse({ error: "server_error", message: String(e) }, 500);
    }
  },
};
