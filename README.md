# AudioLink — zero-touch audio over Wi-Fi Aware

One app, two roles:

| Phone | Role | Notes |
|---|---|---|
| POCO F7 (Android 16) | **Transmit** | publishes `audiolink-v1`, sends audio |
| POCO X3 | **Receive** | open app → finds transmitter → plays. No pairing, no PIN, no Wi-Fi join. |

Audio: raw PCM, 48 kHz mono, 10 ms frames (768 kbit/s) over UDP on an **open**
(unencrypted) Wi-Fi Aware data path (NDP). Jitter buffer on the receiver (default 40 ms).

## Flow
1. TX `publish("audiolink-v1")` · RX `subscribe("audiolink-v1")`
2. RX discovers TX → sends discovery message `join:<nonce>` (repeated every 1 s)
3. Both sides `requestNetwork(TRANSPORT_WIFI_AWARE, open specifier)` → NDP up (IPv6 link-local)
4. RX sends HELLO/PING to `[peerIpv6]:50005`; TX streams AUDIO back, echoes PONGs
5. Link lost / no packets 5 s → RX tears down and re-discovers automatically

## Build & install
```
./gradlew installDebug          # installs on every attached phone
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
```
First run on each phone: pick role → Start → grant permissions. After that the app
auto-starts its role on open. On Xiaomi/HyperOS also: **Allow background running** button →
"No restrictions", and Settings → Apps → AudioLink → **Autostart ON**, or playback dies when locked.

## Test plan
Watch stats on screen or `adb -s <serial> logcat -s AudioLink` (one `STATS` line per second).

1. **Bring-up** (phones 1 m apart): TX source = Song (or Test tone). Expect RX status "Playing", 100 pkt/s, lost 0.
2. **Latency** (TX source = Test tone): lower the RX jitter buffer (40 → 20 → 10 ms) until `concealed`/`silent` start
   appearing; pick the lowest clean value. The "Est. latency" line is a model — for the real
   number, record both phones with a third device and measure the offset between the 1 kHz beeps.
3. **Screen lock**: lock the RX phone for 5 min; audio must not stop, `reconnects` stays 0.
4. **Range**: walk away with RX. Note distance where `lost` > 1 % (audible), where `rebuffers`
   start, and where the link drops (`reconnects` increments). Walk back: time to auto-recover.
   Repeat through a wall / with a body between phones.
5. **Laptop audio**: TX source = Laptop, plug F7 into laptop, run `laptop/feed.py --serial <F7 serial>`.

## Likely failure points
- **Aware unavailable**: Wi-Fi off, hotspot on, or (Android ≤ 12) Location off. Status says so.
- **Discovery but NDP never comes up** ("Data path timed out"): another app holds the single
  NDI (Xiaomi Share / Interconnectivity can) — disable it, or reboot the phone.
- **Audio stops when locked**: HyperOS battery saver. See above.
- **X3 support**: check `adb shell pm list features | grep aware` on it before testing.
- PCM at 768 kbit/s is fine for Aware; if range tests show loss at the edge, the next step is
  Opus (≈64 kbit/s, MediaCodec) + FEC for more margin.

## Proof-of-concept findings (2026-11-27)
- Hardware: laptop RTL8821CE (`rtw_8821ce`) has no NAN/P2P → cannot be a Wi-Fi Aware transmitter.
  POCO F7 (SM8735, Android 16): Wi-Fi Aware ✔, Wi-Fi Direct ✔. REDMI Note 15 5G (SM6475, Android 15): no Wi-Fi Aware, Wi-Fi Direct ✔.
- F7 cannot run a Wi-Fi Aware session and a Wi-Fi Direct group at once
  (`HalDeviceManager: Failed to create P2p iface`) → transmitter runs one transport, Auto = Wi-Fi Direct.
- Zero-touch Wi-Fi Direct works: fixed-credential group + `WifiP2pConfig.Builder` join, no prompts,
  joined in ~0.5–2 s, 0 packets lost at 1 m.
- Group on a different channel than the GO's own Wi-Fi (MCC) → 30–300 ms RTT bursts, choppy audio.
  Group on the same channel as the GO's Wi-Fi (SCC) → clean playback.
- Receiver connected to home Wi-Fi: its P2P join scan is served from cache (~2 ms, never on air), so
  it can't find the group until a real scan happens (opening Wi-Fi settings fixed it). Receiver now calls
  `WifiManager.startScan()` before joining (≤1 per 30 s) — **not yet verified on the Redmi**.
- Build: `JAVA_HOME=~/.jdks/jbr-21.0.11 ./gradlew assembleDebug` (Studio's bundled JBR 25 is too new for Gradle 8.11).
