# BenchSMS.App

Android bridge app for [BenchSMS](../BenchSMS) -- turns a phone with a SIM
into an SMS/MMS gateway. Replaces Twilio for TechBench (or anything else
that can POST JSON).

## What it does

- Foreground service polls `GET /api/v1/device/outbox` on a configurable
  interval (default 30s) and sends each queued message from the SIM
  (`SmsManager.sendMultipartTextMessage` -- handles emoji/unicode/multipart
  automatically). Poll interval and batch size are set in the app's status
  screen and apply live -- no restart needed.
- Reports results back (`sent` / `delivered` / `failed` with the radio error)
- Inbound SMS arrives via `SMS_DELIVER`, gets written to the system provider,
  and is POSTed to `/api/v1/device/inbound` -- BenchSMS forwards it to the
  configured webhook (e.g. TechBench)
- Inbound MMS (`WAP_PUSH_DELIVER`): fetches the retrieve-conf from the
  carrier MMSC over the MMS APN, uploads text + media attachments
- Outbound MMS: composes an m-send.req PDU and hands it to the system via
  `sendMultimediaMessage` (media is downloaded from BenchSMS, which fetched
  it at queue time)
- Restarts itself on boot; heartbeats battery/signal/app version

## Requirements

- Android 8.0+ (API 26), a SIM with SMS/MMS service
- The app must be the **default SMS app** -- required for MMS (`WAP_PUSH_DELIVER`
  and `sendMultimediaMessage` are default-app-only). On a dedicated gateway
  phone this is what you want anyway.
- The phone needs a route to the BenchSMS server (same LAN, VPN, or public URL)

## Build

Open in Android Studio (it generates any missing wrapper bits), or:

```bash
./gradlew assembleDebug
# install:
adb install app/build/outputs/apk/debug/app-debug.apk
```

## Setup

1. In BenchSMS admin UI → Settings → **Generate pairing code**
2. On the phone: enter server URL, device name, the SIM's phone number
   (+61… format), and the pairing code
3. Buttons in order: **Grant permissions** → **Set as default SMS app** →
   **Pair** → **Exclude from battery optimisation** → **Start gateway**
4. Keep it on charge. The persistent notification means the gateway is up.
   Battery-optimisation exemption matters: Doze will throttle the poll loop
   otherwise.

## Notes

- **RCS is not supported** -- Android exposes no API for it; RCS lives in
  Google Messages. Correspondents on RCS get plain SMS/MMS from the SIM.
- The poll loop holds a partial wake lock -- this is a dedicated gateway
  device, that's the trade for reliable delivery.
- Token is stored in plain SharedPreferences; keep the phone secured.
- MMS receive requires mobile data on the SIM (MMSC is fetched over the
  cellular MMS APN -- Wi-Fi-only tablets can't do MMS).
- Group MMS arrives per-sender; threads aren't reconstructed (SMS
  replacement scope).
