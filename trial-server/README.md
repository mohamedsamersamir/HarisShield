# HarisShield — trial server (Cloudflare Worker + KV)

Small free server that remembers the first time each device ran the app, so
the 3-day free trial cannot be restarted by uninstalling and reinstalling.

- **What it stores:** only `deviceId -> firstSeenMs` (a number). No names,
  no emails, no phone numbers, nothing personal.
- **deviceId** is the device code the app shows (e.g. `ABCD-1234`), derived
  from ANDROID_ID. It survives reinstalls of the same app and only changes
  on a factory reset.
- **Cost:** Cloudflare Workers free tier (100,000 requests/day) + KV free
  tier (100,000 reads/day, 1,000 writes/day) — far above this app's needs.

## Endpoints

| Method | Path | Result |
|---|---|---|
| POST | `/register` `{"deviceId": "ABCD-1234"}` | `{"deviceId","firstSeenMs","trialEndsAtMs","status"}` — `status` is `"trial"` or `"expired"`. A new deviceId is stored with the server time and **never overwritten**; a known one returns its stored value. |
| GET | `/status?deviceId=ABCD-1234` | Same shape; unknown deviceId returns `firstSeenMs: null` and `status: "unknown"` (read-only). |

Invalid deviceId (empty, >64 chars, or chars outside `[A-Za-z0-9-]`) → `400`.

## Deploy (first time, ~5 minutes)

Prerequisite: a free Cloudflare account (sign up at https://dash.cloudflare.com/sign-up).

```bash
cd trial-server
npm install          # installs wrangler (only needed once, on this machine)
npx wrangler login   # opens the browser to authorize this machine

# 1. Create the KV namespace (one-time):
npx wrangler kv namespace create TRIAL_KV
#    -> copy the printed "id" (a hex string) into wrangler.toml,
#       replacing REPLACE_WITH_KV_NAMESPACE_ID.

# 2. Test locally (optional, uses local fake KV):
npm test             # node tests of the handler logic (no network)
npx wrangler dev --local   # then: curl -X POST localhost:8787/register -d '{"deviceId":"TEST-1234"}'

# 3. Deploy:
npx wrangler deploy
#    -> prints the Worker URL, e.g. https://haris-trial.<subdomain>.workers.dev
```

## Connect the app to the deployed Worker

1. In `app/src/main/java/com/haris/shield/TrialServer.kt` replace the
   `WORKER_URL` placeholder with the deployed URL (no trailing slash).
2. Bump `versionCode`/`versionName` in `app/build.gradle.kts`, commit, push
   — GitHub Actions builds the signed release APK.
3. Create a GitHub Release for the new version on the usual download page.

Until `WORKER_URL` is replaced, the app skips the server check entirely and
uses the local trial only — the app never breaks because of the server.

## Notes / limits

- A device that is factory-reset gets a new ANDROID_ID and therefore a new
  trial. That is an accepted edge case (a full reset is real friction).
- The Worker never deletes records. If cleanup is ever needed, delete keys
  with `npx wrangler kv key delete --binding TRIAL_KV <deviceId>`.
- KV is eventually consistent in rare cases; the app caches the last good
  server answer locally, so a stale read cannot extend a trial.
