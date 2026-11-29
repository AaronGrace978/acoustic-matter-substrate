# acoustic-matter-substrate

**Substrate: internet without the internet.**

Phones and laptops near each other share files and messages **through their speakers and
microphones**. You don't need an ISP, cell towers, Wi-Fi, pairing, accounts or servers. It works at a
concert, during a blackout, at a protest, or in a school network that blocks everything.

This is the first build: **acoustic file and message transfer between Windows PCs and Android
phones** (and any OS with Java 17+). All devices share one modem implementation, so any device can
talk to any other.

## What works today

| | Windows / desktop | Android |
|---|---|---|
| Send files | drag & drop, file picker, **Explorer → Send to → Substrate** | **Share → Substrate from any app**, file picker |
| Send text | message box, drag text in, clipboard | message box, clipboard, **select text in any app → "Send over sound"** |
| Receive | always listening, saves to `Downloads\Substrate` | listening while open, saves to `Downloads/Substrate` |
| Integrity | SHA-256 checked before saving | same |
| Many listeners | yes, it's a broadcast | yes |

### Speed (measured air time)

| Mode | Throughput | 10 KB file | Short message |
|---|---|---|---|
| Robust (noisy rooms) | ~90 B/s | ~1 min 50 s | under 1 s |
| Normal | ~170 B/s | ~1 min | under 1 s |
| Fast (quiet, close) | ~280 B/s | ~37 s | under 1 s |

Compressible files (text, documents) are gzipped first, so they go faster. Sound suits messages,
notes, contacts, keys, small images and documents. Large files (apps, videos) need the planned
Wi-Fi Direct and Bluetooth transports (see the roadmap).

## Get the apps

Download them from **[Releases](https://github.com/AaronGrace978/acoustic-matter-substrate/releases/latest)**:

- **Android**: `Substrate-…-android.apk`
- **Windows**: `Substrate-…-windows-setup.msi`, or the portable `…-windows-portable.zip`
- **macOS / Linux**: `substrate-….jar` (needs Java 17+)

To publish a new release, bump the number in [`VERSION`](VERSION), or push a tag such as `v0.2.0`. CI builds everything,
creates the release and attaches the files.
Every other push also builds the apps, under **Actions → build → run → Artifacts**:

- **Substrate-android**: `Substrate.apk`. Install it, allow "install unknown apps", and grant
  microphone access.
- **Substrate-windows-portable**: unzip it and run `Substrate\Substrate.exe`. Java is bundled.
  Then use **Tools → Add to Explorer "Send to" menu**.
- **Substrate-windows-installer**: a `.msi` file, built when the runner has WiX available.
- **substrate-jar**: `java -jar substrate.jar` runs on Windows, macOS and Linux.

## The demo: two laptops, one file, no network

1. Open Substrate on both laptops and turn the volume up to about 70–100%.
2. On laptop A, drop a file onto the **Send** box.
3. Laptop B shows the file filling in under *Incoming*, then under *Received files*.

Any number of other laptops and phones in the room receive it too. The sender repeats the file
("passes"). A listener that missed a packet, or joined late, fills the gap on the next pass.

### Command line

```bash
java -jar substrate.jar send -p fast notes.pdf
```

```bash
java -jar substrate.jar send -m "Meet at the north gate at 9"
```

```bash
java -jar substrate.jar receive ~/inbox
```

```bash
java -jar substrate.jar encode -p robust photo.jpg out.wav
```

```bash
java -jar substrate.jar decode out.wav
```

`encode` writes a WAV file that you can play from any device, including a phone's music player, a
PA system or a cassette. `decode` reads a recording back.

## How it works

```
 app layer   Outgoing / Assembler    MESSAGE | META + DATA chunks, gzip, SHA-256, carousel
 link layer  packet                  payload + CRC-32, ≤1024 bytes
 coding      K=7 r=1/2 convolutional code, soft-decision Viterbi, bit interleaving
 PHY         OFDM, 96 carriers 1.1–5.6 kHz, DBPSK/DQPSK differential in time
 sync        900→6000 Hz chirp, FFT matched filter, re-sync on every packet
```

- **Packet on air:** `[chirp 85 ms][gap][reference symbol][2 header symbols][payload symbols][silence]`.
  OFDM symbols use a 1024-point FFT at 48 kHz with a 256-sample cyclic prefix, which absorbs about
  5 ms of room echo.
- **Differential modulation** encodes each bit as a phase *change* from one symbol to the next. The
  receiver therefore never has to estimate the speaker, room or microphone response.
- **Per-carrier reliability weighting** comes from decision-directed phase-error variance. Carriers
  hit by a fan's hum or a speaker's notch count less when the Viterbi decoder decides.
- **Robust mode** sends every bit on two carriers 2.25 kHz apart (frequency diversity).
- The **header** always uses the robust format and says which mode the payload uses, so receivers
  need no configuration.
- Each packet re-synchronises on its own chirp, so clock mismatch between devices (tens of ppm)
  doesn't matter.
- The **broadcast carousel** needs no back channel. A sender loops META + chunks and repeats META
  every 12 chunks, so late joiners can still identify the transfer.

The protocol is specified in
[`core/.../transfer/Protocol.kt`](core/src/main/kotlin/ams/substrate/transfer/Protocol.kt) and
[`core/.../modem/ModemConfig.kt`](core/src/main/kotlin/ams/substrate/modem/ModemConfig.kt).

### Tested

`./gradlew :core:test` runs the modem through a simulated speaker-to-room-to-microphone channel:

- 5 echo paths, including one longer than the cyclic prefix
- a band-limited "tinny speaker"
- an 80 ppm sample-clock mismatch
- Gaussian noise: Robust at 4 dB SNR, Normal at 9 dB, Fast at 15 dB
- audio fed in random chunk sizes

It also checks for zero false packets from 20 s of noise. A full file transfer must survive 20%
packet loss across carousel passes. A message must round-trip through a WAV file.

## Project layout

```
core/      pure Kotlin/JVM: FFT, modem, FEC, transfer protocol (shared by every platform)
desktop/   Windows/macOS/Linux app (Swing + Java Sound), CLI, jpackage packaging
android/   Android app (no third-party deps): share target, text-selection action
```

## Building locally

- **Core and desktop** need JDK 17+. Run `./gradlew :core:test :desktop:fatJar`. On Windows, run
  `gradlew :desktop:packageApp` to build `Substrate.exe`, or add `-Ptype=msi` to build an installer.
- **Android** needs the Android SDK. Set `ANDROID_HOME` or add `local.properties` with `sdk.dir`,
  then run `./gradlew :android:assembleDebug`. The `:android` module is included only when an SDK
  is present, so the rest builds anywhere.

The release APK from CI is signed with the debug key so it installs directly. Sign it with your own
key before publishing it anywhere.

## Limits and safety

- **Anyone in earshot can receive what you send.** Treat every broadcast as public. End-to-end
  encryption is on the roadmap.
- Android listens only while the app is on screen. Background listening would need a
  foreground service.
- Bluetooth speakers and headsets add latency and often low-pass the audio. Use the built-in
  speaker.
- Very loud environments (inside a concert) need Robust mode with phones held close. A future
  near-ultrasonic mode (17–20 kHz) would let it run silently between phones.

## Roadmap

1. ✅ Acoustic modem plus file and message broadcast on Windows and Android
2. Encryption: a passphrase or QR key exchange, with authenticated sender identity
3. **Mesh**: store-and-forward relaying, so a message hops phone to phone across a crowd
4. More transports under the same protocol: Wi-Fi Direct / Wi-Fi Aware and Bluetooth LE for
   megabyte-scale files and apps. Sound stays as the zero-setup discovery and key-exchange channel.
5. Near-ultrasonic profile, background listening service, iOS and macOS native builds
