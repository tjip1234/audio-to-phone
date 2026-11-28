# AudioLink

An Android app that streams audio from one phone to another nearby phone over Wi-Fi.
The phones don't need pairing or a PIN, and neither has to join a Wi-Fi network.
This is a proof of concept.

The same app runs on both phones. You pick a role (transmit or receive) on first launch,
and after that it starts in that role whenever you open it.

## Transports

### Wi-Fi Direct (default, "Auto")
Works on almost every Android 10+ phone.

- The transmitter creates an autonomous P2P group with a **fixed** network name
  (`DIRECT-AL-AudioLink`) and passphrase. The receiver joins it with
  `WifiP2pConfig.Builder` using the same credentials. Because no WPS/PIN negotiation
  happens, neither phone shows an invitation dialog.
- The group is placed on the same 2.4 GHz channel as the transmitter's current Wi-Fi
  connection, or on channel 6 if it isn't connected. Running on a different channel from
  the phone's own Wi-Fi forces the radio to hop between channels, which caused 30–300 ms
  latency spikes in testing.
- The receiver tries three join modes in turn: fixed frequency, the whole 2.4 GHz band,
  and framework default. Before joining it triggers a real Wi-Fi scan (at most once every
  30 s). On some phones a P2P join while connected to Wi-Fi only uses cached scan results,
  so without this scan the receiver never finds the group.
- Audio goes over UDP port 50006 from the group owner. Normal Wi-Fi stays connected
  on both phones.

> The passphrase is hard-coded in the app, so anyone with this app (or this source) in
> Wi-Fi range can join the group and listen. Don't use it for anything private.

### Wi-Fi Aware (NAN)
Both phones must support Wi-Fi Aware (`adb shell pm list features | grep aware`).

1. TX publishes `audiolink-v1`, RX subscribes to it.
2. RX discovers TX and sends `join:<nonce>` as a discovery message (repeated every 1 s).
3. Both sides call `requestNetwork(TRANSPORT_WIFI_AWARE)` with an open specifier, which
   brings up the data path (NDP, IPv6 link-local).
4. RX sends HELLO/PING to `[peer]:50005`. TX streams audio back and answers the PINGs.
5. If the link drops, or no packets arrive for 5 s, RX tears down and rediscovers.

A phone can't run a Wi-Fi Aware session and a Wi-Fi Direct group at the same time, so the
transmitter uses one transport at a time.

## Audio
- Raw PCM, 48 kHz mono, 16-bit, 10 ms frames (≈768 kbit/s) over UDP, no encryption.
- The receiver has a jitter buffer, adjustable and 40 ms by default. Missing frames are
  filled in (concealed).
- Transmit sources: test tone, a song file, microphone, or a laptop over USB (see below).

If loss at the edge of range turns out to be a problem, the obvious next step is Opus
(≈64 kbit/s via MediaCodec) with FEC.

## Build & install
Requires JDK 17–21. JBR 25, which ships with Android Studio, is too new for Gradle 8.11.

```
JAVA_HOME=~/.jdks/jbr-21.0.11 ./gradlew installDebug      # every attached phone
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
```

On first run, pick a role, tap Start and grant the permissions. On Xiaomi/HyperOS, also
set battery to "No restrictions" (there's a button for it in the app) and turn on Autostart.
Otherwise playback stops when the screen locks.

## Laptop audio
Plug the transmitter phone into the laptop over USB, set its source to *Laptop*, then run:

```
laptop/feed.py --serial <phone serial>              # what the laptop is playing
laptop/feed.py --source @DEFAULT_SOURCE@            # laptop microphone
```

It uses `adb reverse` on tcp:50010 and `parec` (PulseAudio/PipeWire).

## Testing
Stats are shown on screen and logged once per second. To watch the log:
`adb logcat -s AudioLink`.

1. **Bring-up** (phones 1 m apart): expect "Playing", 100 pkt/s, 0 lost.
2. **Latency** (source = test tone): lower the jitter buffer (40 → 20 → 10 ms) until
   `concealed`/`silent` start rising, then use the lowest value that stays clean. The
   on-screen latency figure is an estimate. To measure the real latency, record both phones
   with a third device and compare when the beeps arrive.
3. **Screen lock**: lock the receiver for 5 min. Audio should keep playing and
   `reconnects` should stay 0.
4. **Range**: walk away with the receiver and note where loss exceeds 1 %, where rebuffers
   start, and where the link drops. Then walk back and time the reconnect.

## Troubleshooting
- **Wi-Fi Aware unavailable**: Wi-Fi is off, the hotspot is on, or Location is off
  (Android ≤ 12).
- **Aware discovery works but the data path times out**: another app is holding the
  phone's only Aware data interface (Xiaomi Share / Interconnectivity can do this).
  Disable that app or reboot.
- **Wi-Fi Direct receiver can't find the group**: open the Wi-Fi settings page once to
  force a scan, or wait for the next automatic scan (up to 30 s).
- **Choppy audio on Wi-Fi Direct**: check that the group is on the same channel as the
  transmitter's own Wi-Fi. The status line shows the group's frequency.
- **Audio stops when locked**: battery restrictions, see *Build & install*.
