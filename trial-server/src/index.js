/**
 * HarisShield — trial registration server (Cloudflare Worker + KV).
 *
 * Job: remember the first time each device ever ran the app, so the 3-day
 * free trial cannot be restarted by uninstalling and reinstalling.
 * No personal data is stored — only deviceId -> firstSeenMs (a number).
 *
 * deviceId = the device code the app shows (e.g. "ABCD-1234"), derived from
 * ANDROID_ID. It is stable across reinstalls of the same app on the same
 * device and only changes on a factory reset.
 *
 * Endpoints:
 *   POST /register  {"deviceId": "ABCD-1234"}
 *     -> {"deviceId","firstSeenMs","trialEndsAtMs","status"}  status: "trial" | "expired"
 *        New deviceId: firstSeenMs = server time now, stored forever (never overwritten).
 *        Known deviceId: the stored firstSeenMs is returned unchanged.
 *   GET /status?deviceId=ABCD-1234
 *     -> same shape; for an unknown deviceId returns firstSeenMs/trialEndsAtMs
 *        null and status "unknown" (read-only, does not register).
 */

const TRIAL_MS = 72 * 60 * 60 * 1000; // 3 days
const DEVICE_ID_RE = /^[A-Za-z0-9-]{1,64}$/;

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
  const stored = await env.TRIAL_KV.get(deviceId);
  if (stored === null) {
    return jsonResponse({
      deviceId,
      firstSeenMs: null,
      trialEndsAtMs: null,
      status: "unknown",
    });
  }
  const firstSeenMs = Number(stored);
  if (!Number.isFinite(firstSeenMs)) {
    return jsonResponse({ error: "corrupt_record" }, 500);
  }
  return jsonResponse(trialPayload(deviceId, firstSeenMs, now));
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
