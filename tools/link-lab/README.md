# link-lab — serial link emulator + protocol peer for com_file_sync

`link-lab` is the regression-test harness for COM Port File Sync. It exists so the application can
be exercised the way it runs in the field — a real protocol counterpart, a slow imperfect link,
real timeouts firing — without a second physical machine. Almost everything here runs in a single
JVM with no hardware at all; only the two optional modes that talk to a live application need a
serial port pair on the system (see **What you need to run what** below).

It provides two things:

1. **A serial link emulator.** Every byte that crosses the wire is paced to the configured baud
   rate (plus latency and jitter) and can be dropped, corrupted, noised, delayed or tampered with.
   The application cannot tell the difference from a slow, imperfect cable.
2. **A protocol peer.** The peer is *the application itself*, compiled from `src/main/java` and run
   headless: a real `FileSyncManager` with its full listener loop answers heartbeats, negotiates
   roles, exchanges manifests, receives batches/deltas/appends, serves conflict content and shared
   text. Only the wire and the operator surface are new.

`peer` mode in one picture — the one mode that needs anything beyond a JVM:

```
   ┌───────────────────┐                     ┌──────────────────────────────┐
   │  app under test   │  COM10 ◄──────────► │  virtual serial pair         │
   │  (real Swing UI)  │                     │  COM11 ◄──────────────────┐  │
   └───────────────────┘                     └──────────────────────────┼──┘
                                                                       │
                                              ┌────────────────────────▼───────────┐
                                              │  link-lab                          │
                                              │  WireChannel: pace / drop / noise │
                                              │  FrameTap:   DROP DELAY INJECT    │
                                              │  RemotePeer: headless FileSyncMgr │
                                              │  workspace B + console + scenarios│
                                              └────────────────────────────────────┘
```

The project deliberately has **no cross-version wire compatibility**: the peer runs the same build
as the app under test (see `app.version` in `pom.xml`, keep it in sync with the application pom).

---

## What you need to run what

Almost nothing needs installing: only the two modes that talk to a live application open a serial
port at all. Find your row and read only what it asks for.

| You want to | You need |
|---|---|
| `selftest` — check the emulator's pacing and fault statistics | nothing |
| `mvn -o test` — the wire-model unit tests | nothing |
| `mvn -o test -Pe2e` — the two-ended regression suite (§9) | nothing |
| `peer` — one app instance plus one simulated remote machine | a serial port pair (§2) |
| `bridge` — two app instances relayed through the emulated wire | two serial port pairs (§2) |

Everything except the last two rows runs entirely in-process: no hardware, no driver, no ports. A
"pair" is two port names the operating system links together, so whatever one end writes the other
end reads; it comes from a virtual-serial driver of your choice — several exist, free and
commercial. link-lab never installs a driver; it opens whichever pair is already on the system,
and §2 shows where each mode's two ends live.

## 1. Building

From `tools/link-lab` (this repo's tool directory):

```bash
JAVA_HOME="C:/Users/liuke/.jdks/corretto-21.0.9" \
/c/Users/liuke/scoop/apps/maven/current/bin/mvn.cmd -o package
```

or just use `run.bat`, which builds without tests and launches:

```bat
run.bat peer --port COM11 --frames
```

The build compiles the application sources in place (build-helper add-source of
`../../src/main/java`), so the simulated peer always runs the exact protocol code of this build.
The shaded jar is `target/link-lab-<version>.jar`. This sub-project has its own `target/` (ordinary
build output); the *application's* `target/` remains the rollback archive and must never be
cleaned.

## 2. Modes

```
java -jar target/link-lab-1.0.0.jar ports
java -jar target/link-lab-1.0.0.jar selftest  [wire options]
java -jar target/link-lab-1.0.0.jar peer     --port COM11 [options]
java -jar target/link-lab-1.0.0.jar bridge   --ports COM11,COM14 [wire options]
```

### `ports`

Lists the serial ports jSerialComm can see — how you confirm your pair is visible to Java before a
`peer` or `bridge` run.

### `selftest`

Pushes a payload sized for roughly two seconds of wire time (clamped to 10,000-200,000 bytes, so a
9600 baud run sends 19,200 bytes) through the emulator and reports the delivered bytes against the
payload and the model rate. No hardware:

```bat
run.bat selftest --baud 9600
# [WIRE] selftest: 19200/19200 bytes delivered in 2001 ms -> 960 B/s (model: 960 B/s, loss 0.00%, PASS)
```

### `peer`

The simulated other machine. It listens on one end of a serial port pair, the app under test on
the other. This is one of the two modes that needs a pair on the system: create one with any
virtual-serial driver (several exist, free and commercial), confirm it shows up under `ports`, and
let the tool open one end — convention **COM11** — with the app on the other (**COM10**).

```bat
run.bat peer --port COM11 --workspace C:\lab\peerB --roles peer-sender --frames --trace trace.txt
```

| Option | Meaning | Default |
|--------|---------|---------|
| `--port COMx` | the tool's end of the virtual pair | required |
| `--workspace DIR` | the peer's sync folder (stands in for machine B) | `link-lab-workspace` |
| `--roles peer-sender\|peer-receiver\|auto` | deterministic role assignment | `peer-sender` |
| `--script FILE` | run a JSON scenario and exit (see §5) | none |
| `--frames` | log every control frame to the trace | off |
| `--trace FILE` | also write the trace to a file | stdout only |

The peer redirects the application's disk caches (`manifest-*`, `sigcache-*`) to
`java.io.tmpdir/link-lab-cache-<hash>` (hashed from the workspace's absolute path) - outside the
synced workspace, so a cache directory can never be synced to the other side - and runs never touch
`~/.filesync`.

### `bridge`

The tool becomes the cable: two real app instances talk through the emulated wire. Nothing of the
application protocol is replaced, which makes this the closest thing to a two-machine test. It
needs two pairs on the system — e.g. `COM10<->COM11` and `COM13<->COM14`; the app instances open
COM10 and COM13, the tool relays COM11 and COM14.

```bat
run.bat bridge --ports COM11,COM14 --baud 19200 --loss 0.5 --latency 10
```

## 3. The wire model

Parameters (all live: they can be changed mid-session from the console or a scenario).

| Parameter | Flag | Meaning |
|-----------|------|---------|
| baud | `--baud N` | line speed; the byte rate is `baud / bitsPerByte` |
| frame format | fixed 8N1 | one byte = 10 bit times, so 115200 baud = **11520 B/s**, 9600 = **960 B/s** |
| latency | `--latency MS` | one-way propagation delay per write batch (null-modem/USB adapter: 1-5 ms) |
| jitter | `--jitter MS` | random extra delay in `[0, jitter)` per batch |
| loss | `--loss PCT` | percent of bytes silently dropped |
| corruption | `--corrupt PCT` | percent of bytes delivered with one flipped bit |
| noise | `--noise PERIOD BURST` | a random `BURST`-byte burst after every `PERIOD` passing bytes |
| high water | (fixed 1 MiB) | bytes buffered before the writer is blocked — models a receiver that cannot keep up |

The pacing is exact, not approximate: each byte carries its wire departure time and the queue never
releases bytes early, so long-run throughput equals `baud/10` regardless of burstiness (verified by
`ByteScheduleTest` and `link-lab selftest`).

Backpressure is real too: if the receiving side stops reading, the emulator's buffer fills, the
pump stops draining the port, and the sender blocks — the same cascade as on a real cable.

A driver-provided pair passes bytes through instantly regardless of baud — it models nothing about
the line. The pacing, latency, loss, corruption and noise above are what make an emulated link
behave like the field; the pair itself is only the conduit.

### Frame tampering

Control frames (`[[SYNC:...]]`) are recognised in the byte stream and can be dropped, delayed,
corrupted, or surrounded by injected frames; raw XMODEM traffic always passes through untouched.
Rules are listed with `{"op":"tamper", ...}` in scenarios or `tamper ...` in the console:

```
tamper to-app drop HEARTBEAT_ACK#2                   drop the 2nd heartbeat ack toward the app
tamper to-app delay FILE_DATA#1 500                  hold a transfer announcement 500 ms
tamper to-app inject-after HEARTBEAT_ACK#1 '[[SYNC:DIRECTION_CHANGE:true]]'
```

Role assignment is deterministic: `--roles peer-sender` injects `DIRECTION_CHANGE` after the first
heartbeat in each direction (after the app's first `HEARTBEAT_ACK` toward the app, after the peer's
first `HEARTBEAT` toward the peer), so both sides settle without relying on the random
priority/tie-breaker negotiation. `--roles auto` leaves the real negotiation in place.

Frames are detected across read boundaries: a real driver merges ready bytes into one read, so a
frame split over two reads - or a frame followed in the same read by raw bytes (the XMODEM `'C'`
handshake byte right after an `ACK` frame) - is still detected as one frame. A partial marker at the
end of a write is **not** held back: an XMODEM block whose CRC happens to end in `[[` must pass
through immediately, or the sender waits for a window ACK while the receiver waits for those two
bytes (a deterministic 10 s stall per occurrence, reproduced by `TrailingBracketStallTest`).
Everything else passes through untouched, so the tap can never swallow raw transfer bytes (covered
by `FrameTapTest`).

## 4. Peer mode: the operator console

Started without `--script`, the peer reads commands from stdin while the trace streams:

```
state                              connection / role / syncing
ls                                 workspace files
push <file>                        send a workspace file (drop-file path)
sync                               start a sync as sender
cancel                             cancel the running sync
text <message>                     send shared text
texts                              texts received from the app
folder                             ask the app for its sync folder
content <path>                     fetch the app's copy of a file (conflict path)
applog                             fetch the app's log text
inject <to-app|to-peer> <frame>    put a raw frame on the wire
fault loss|corrupt|baud|latency|jitter|noise|clean ...
tamper <to-app|to-peer> <drop|delay|corrupt|inject-after|inject-before> <CMD>[#n] [arg]
stats                              wire statistics
disconnect / connect COMx          link cycle
quit
```

Trace lines look like:

```
[14:02:11.412][APP->LAB ] FRAME [[SYNC:HEARTBEAT]]
[14:02:11.418][LAB->APP ] FRAME [[SYNC:HEARTBEAT_ACK]]
[14:02:11.418][LAB->APP ] WIRE  TAMPER inject after HEARTBEAT_ACK - ... [[SYNC:DIRECTION_CHANGE:true]]
[14:02:12.004][PEER     ] SYNC_COMPLETE
[14:02:12.005][PEER     ] inbound  wire: 25123 B offered, 25123 B released (11519 B/s), ...
```

## 5. Scenarios (repeatable regressions)

A scenario is a JSON list of steps executed against a live peer. Every step has a timeout, so a
hung protocol path fails the run instead of stalling it. The runner exits non-zero when any step
fails (CI-friendly).

```bash
java -jar target/link-lab-1.0.0.jar peer --port COM11 --script scenarios/happy-path.json
```

| Step | Effect |
|------|--------|
| `waitMs` | sleep |
| `push` / `waitFile` | send a workspace file / wait until a file appears in the workspace |
| `sync` | peer performs a full sync as sender (preview + apply) |
| `cancel` | cancel the running sync |
| `text` / `expectText` | send shared text / assert text received from the app |
| `inject` | put a raw frame on the wire (`to-app` or `to-peer`) |
| `fault` | change wire parameters (`baud`, `lossPct`, `corruptPct`, `latencyMs`, `jitterMs`, `noisePeriodBytes`, `noiseBurstBytes`) |
| `tamper` | add a frame rule (`action`: `drop`, `delay`, `corrupt`, `inject-after`, `inject-before`) |
| `resetMeter` | restart the throughput meter |
| `expectThroughput` | assert the achieved bytes/s of a channel within `[minBps, maxBps]` |
| `expectStats` | assert e.g. `minDropped` bytes on a channel |
| `waitState` | wait for `syncing`, `connected`, `sender`, `roleNegotiated` to reach a value |
| `folder` / `content` / `applog` | exercise the folder-context, conflict-fetch and log-fetch paths |
| `linkCycle` | disconnect and reconnect on the same port |

Bundled scenarios: `scenarios/happy-path.json`, `scenarios/slow-link.json`,
`scenarios/dirty-link.json`.

## 6. Regression playbook (connection lifecycle through shared text)

The app's README features map to concrete lab sessions:

| Feature to regress | Suggested session |
|---|---|
| Connect + role negotiation | `peer --roles peer-receiver` (app becomes sender); watch `ROLE_NEGOTIATE` / `DIRECTION_CHANGE` in the trace |
| Sync preview + transfer | app: Sync Preview, tick rows, Start Sync; console: `sync` for the reverse direction |
| Large file / delta | put a 10 MB file in both workspaces, modify 100 kB in the peer's copy, `sync` — the trace shows `DELTA_SIG_REQ`, `FILE_DELTA` |
| Batch of small files | 200 small files in the peer workspace, `sync` — one `BATCH_DATA` per ~32 KiB |
| Cancel mid-transfer | start a sync on a slow link, app: Cancel; console: `cancel` — verify both sides return to idle |
| Reconnect | `disconnect`, then `connect COM11`; repeat a sync |
| Shared text during transfer | console `text hello`, then `sync` — inline text is interleaved between XMODEM blocks from the sending end; text queued on the receiving end rides the same gaps in the reverse direction |
| Noisy link | `--loss 1 --corrupt 0.05 --noise 20000 30` or the dirty-link scenario |
| Slow link | `--baud 9600 --latency 20`; note the app's 10 s XMODEM block timeout is exercised for real |
| Conflict resolution | same file modified on both sides; app: Sync Preview → conflict dialog; console `content <path>` fetches the app's copy |

## 7. What the tool does not model

- **Flow control (RTS/CTS) and FIFO sizes** are not modelled; only the byte rate, latency, loss,
  corruption and noise.
- A control frame cannot appear inside XMODEM block data in practice (the same assumption the app's
  own parser makes), and the tap uses that assumption.
- The app's UI still needs a human (or an external UI automation) to click buttons; the tool drives
  the *peer* and the *wire*, not the app's frames.
- The app's COM settings must match the tool's (115200 8N1 by default; change the app's Settings if
  you emulate a different rate, since the wire model only changes timing, not the port's baud
  register).

## 8. Semantics the tool relies on (protocol facts)

Useful when reading a trace or writing a scenario (all in `src/main/java`):

- Frames are `[[SYNC:<CMD>[:<escaped-param>]*]]\n`; params escape `\`, `:`, `]]` (`SyncProtocol.java:153-157,681-723`).
- Heartbeats answer each other immediately; during idle periods the link is declared lost after
  15 s without a received heartbeat. The timeout check is suppressed while a sync is running or a
  transfer is busy (`ConnectionService.java:16-19,166-184`).
- There is no greeting frame: the first byte on a fresh link is a heartbeat
  (`ConnectionService.waitForConnection`).
- Sender wins by higher `System.currentTimeMillis()*1000 + random.nextInt(1000)` priority, with a
  random `nextLong(Long.MAX_VALUE)` tie-breaker when priorities are equal
  (`RoleNegotiationService.shouldBeSenderForNegotiation`).
- Role state is versioned with a shared epoch: `ROLE_NEGOTIATE:<priority>:<tie-breaker>:<epoch>`
  and `DIRECTION_CHANGE:<sender>:<epoch>`. A settled negotiation takes `max(local, remote) + 1`
  on both ends. A healthy handshake is one request plus one settlement reply per side and no
  `DIRECTION_CHANGE`: a settled end recognises the peer's own settlement reply by its epoch and
  priority/tie-breaker identity and ignores it, and only answers with `DIRECTION_CHANGE`
  (`replyWithCurrentRole`) when the peer genuinely re-requests (its request or our reply was lost,
  or it reconnected with a fresh identity) - otherwise that echo would trail the handshake by a
  listener poll and race the first transfer after connect. Every locally originated change
  (direction toggle, forced CLI role) bumps the local epoch, and a `DIRECTION_CHANGE` older than
  the local epoch is ignored (logged as `Ignoring stale direction change`), so a late echo can
  never revert a manual switch issued right after connect. A frame without the epoch parameter
  (hand-injected `[[SYNC:DIRECTION_CHANGE:true]]`, as used by `--roles peer-sender`) is
  unversioned and always accepted.
- Every payload command is `ANNOUNCE -> ACK frame -> 'C' -> XMODEM`, except `DELTA_SIG_DATA`,
  where the roles reverse: the sync receiver announces the compressed signature payload and sends
  it over XMODEM, while the sync sender answers the ACK frame and sends the `'C'` handshake
  (`SyncProtocol.java:806-841`).
- XMODEM is CRC-only, blocks of 128/1024/4096, sender waits 10 s per block ACK, 10 retries
  (`XModemTransfer.java:98-100`).
- XMODEM tolerates flipped bits (per-block CRC + NAK re-send) but not silently dropped bytes: one
  dropped byte desynchronises the block stream and burns the 10-retry budget, so `--loss` models a
  fault the transfer layer cannot recover from. The end-to-end tests therefore flip bits with
  `--corrupt` and lose whole *frames* with a `tamper drop` rule instead.
- Manifests are always GZIP'd JSON; the batch envelope is `BTH\0` v2 (v2 adds a per-entry manifest
  MD5); signatures are `SGS\0` v2; deltas are `DLT\0` v1.
- Frame-level `ACK` is a text frame; XMODEM/interleave ACKs are the raw byte `0x06` — do not
  confuse them in a trace.

## 9. Two-ended regression tests (`src/test/java/com/filesync/lab/e2e`)

No hardware and no COM port: a `DuplexLink` wires two `LinkSerialPortManager`s back to back in one
JVM, and two *real* `FileSyncManager`s (`RemotePeer.attach`, headless) run the production protocol
stack against each other over the emulated wire. Roles are never forced — the real negotiation
decides, and the tests follow whichever side won, so the election stays under test.

| Test | Path under test |
|---|---|
| `fullSyncTransfersFilesAndDeletions` | sync preview + batch transfer + deletion propagation (strict mode) |
| `dropFileIsReceivedAndSaved` | drop-file receive: registry folder resolution, sanitising, collision rename |
| `droppedFolderArrivesUnpackedUnderDownloads` | folder drop: packed archive arrives and unpacks under Downloads (a lone folder keeps its name) |
| `remoteFolderContextAndChangeNotification` | remote-folder exchange + folder-change notification |
| `sharedTextIsInterleavedIntoALiveFileTransfer` | shared text queued mid-transfer, dispatched between XMODEM blocks |
| `sharedTextFromTheDropSenderRidesTheTransferGapsFromTheStart` | text queued at drop start (pre-block window) rides the block gaps and lands mid-transfer |
| `sharedTextFromTheDropReceiverInterleavesIntoTheIncomingTransfer` | reverse-direction interleave: text queued on the receiving end reaches the sender between blocks |
| `linkCycleLosesAndRecoversTheSession` | unplug → loss detection → re-plug → re-negotiation → resumed sync |
| `syncSurvivesALossyWire` | 40 kB payload carried through a wire that really flips bits, with retries |
| `aDroppedControlFrameIsRecoveredByReconnectingAndRetrying` | dropped `ACK` (tamper rule) → wedged exchange → disconnect/reconnect/retry |
| `reconnectAfterMidTransferDropLeavesNoStaleTransferState` | link dies mid-XMODEM: after reconnect both sides are transfer-idle, a full sync and the combined-log fetch both succeed |
| `arbitrationTracksWhichSideActuallyChangedTheFile` | conflict arbitration matrix: which side diverged decides silent transfer vs. conflict, and the resolved session advances the base |
| `aWriteFailureWithdrawsTheBaseAndTheFileIsRetransferred` | receiver write failure reported at session end withdraws the base; the file is sent again next sync |
| `aMidFileEditSyncsThroughTheCompressedDeltaPath` | mid-file edit after a full sync rides signature exchange, delta encode and compressed `FILE_DELTA` end to end |
| `aStaleReceiverBaseIsRejectedWithoutTouchingTheTarget` | receiver copy drifts after the signature exchange: `BASE_STALE`, target untouched, next sync converges by full transfer |
| `aWindowWhoseLastPacketEndsInDoubleBracketMustNotStall` | deterministic 10 Mbps stall: an XMODEM block ending in CRC `0x5B5B` (bytes `[[`) must not be held back by the frame tap |
| `eightMegabytesCrossTheTenMegabitLink` | full app stack at 10 Mbps: one 8 MiB file, asserting no stall, no false disconnect and an intact copy |
| `fastModeLeavesBinariesUnhashedAndArbitratesThemByTimestamp` | Fast Mode (`setFastMode(true)`): text files still hashed (line endings normalized), binaries left unhashed and arbitrated by timestamp |
| `remotePeerMirrorsTheSettingsFastModeDefault` | Production default without explicit opt-in: `RemotePeer` copies `SettingsManager.fastMode` (default true) into the manager, and a default sync skips a binary whose size and timestamp match the receiver's copy |
| `directionCanBeSwitchedMidSessionAndBackAgain` | mid-session direction switch on a live link, issued immediately after the opening sync: `DIRECTION_CHANGE` hands the sender role to the peer (late handshake echoes at an older role epoch are discarded), traffic flows both ways, link never drops |
| `anInterruptedTransferAboveFourMiBKeepsItsPrefixAndSendsOnlyTheTailNextTime` | 5 MiB transfer unplugged mid-stage: verified `.filesync-part` prefix is salvaged, reconnect resumes append-only with the missing tail only |
| `keepRemoteMergeAndSkipResolutionsTakeEffectAndOnlySkipSurvivesTheNextPreview` | conflict resolutions besides local-wins: `KEEP_REMOTE` adopts the receiver's bytes, `MERGE` writes and sends the merged text, `SKIP` moves nothing and resurfaces next preview |
| `cancelRemoteFetchAbortsTheConflictContentFetchAndTheSessionStaysUsable` | preview conflict fetch cancelled mid-XMODEM: no bytes handed back, peer stops without tearing the link down, follow-up fetch and full sync succeed |
| `cancellingADeltaTransferLeavesTheTargetUntouchedAndNoStagingFileBehind` | delta transfer cancelled mid-stream: existing base untouched, no `.filesync-part` / `.filesync-delta` residue, retry rides delta and completes |
| `receiverCancellingAnAppendTransferLeavesTheBaseUntouchedAndTheNextSyncResumesTheTail` | buffered append cancelled by the receiver mid-stream: base intact and no staging residue, the session stays up, next sync sends only the tail |
| `receiverCancellingADropTransferSavesNothingAndKeepsTheSessionUsable` | drop-file transfer cancelled by the receiver mid-XMODEM: busy guard clears, nothing saved on either side, follow-up sync works |
| `aSecondUnplugDuringTheResumedAppendKeepsTheNewPrefixAndResumesAgain` | 5.5 MiB file unplugged during the initial staged receive and again during the staged (>4 MiB) append resume: both salvages keep a strict prefix, third session completes via the final tail |
| `aHeaderChangeAfterTheFirstInterruptionAbandonsAppendAndFallsBackToFullTransfer` | sender edits the file header after an interrupted append: preview raises a conflict, the file is neither append-resumable nor a delta candidate, and a full transfer replaces the stale prefix |
| `aDirectionChangeDuringATransferIsRejectedAndTheTransferCompletes` | mid-sync DIRECTION_CHANGE frame is ignored while the transfer-busy guard is true and `previewSync` refuses to start; sender role and shared epoch stay unchanged |
| `simultaneousDirectionSwitchesFromBothEndsConvergeToComplementaryRoles` | both ends flip direction concurrently (including an unannounced epoch skew): every round settles on one sender / one receiver at one shared epoch and the session still syncs |
| `reconnectTieBreakAndEpochConflictConvergeToASingleSender` | equal-priority reconnect with differing role epochs: the higher tie-breaker is elected sender and both settle on max(local, remote)+1; swapping the tie-breaker elects the other side |
| `partialRetryAndPartialSkipOfLockedWritesResolveIndependentlyAndArbitrateCleanly` | four locked receiver files: retry A/B and skip C/D shrink the pending queue independently; the next preview treats the skipped files as plain transfers and a later edit to a retried file still transfers silently |
| `fastModeCombinesWithAppendDeltaAndRenames` | Fast Mode with a text append, a binary mid-file delta, a hashed text rename paired as a move, and an unhashed binary rename falling back to strict delete + full transfer |
| `fastModeLargeUnhashedBinaryConflictFetchesAndAdoptsTheRemoteVersion` | Fast Mode large binary conflict with no MD5s: content fetch rides XMODEM, `KEEP_REMOTE` adopts the receiver's bytes locally, next preview is clean |
| `strictModeRmdirLeavesReceiverIgnoredNonEmptyDirectoriesIntact` | strict-mode RMDIR: receiver `.filesyncignore` hides ignored files/subtrees from the manifest, so they are never scheduled; an ignored file racing a planned RMDIR makes the receiver's non-empty guard refuse it while a truly empty directory is removed |

`SyncFeaturePathsTest` adds the sync-feature paths the scenarios above do not reach: rename
propagation (hash-paired `FILE_RENAME` move instead of transfer+delete), the append-only tail
fast path and its prefix-shaped-conflict exemption, the `.gitignore` / `.filesyncignore` filters
on both ends (including the strict-delete exemption), the conflict content fetch + text diff the
UI's merge flow performs, the pending-write queue a locked receiver file produces (retry and
skip-all, then convergence on a later sync), strict-mode ("Mirror Mode") empty-directory creation
and removal on the receiver, a line-ending-only change (LF ↔ CRLF) not being treated as modified,
and a multi-item drop packed into one archive with a repeated drop renamed to `name (1).ext`.

The other e2e classes in the same package: `FastModeSyncTest`, `DirectionSwitchE2ETest`,
`InterruptedResumeE2ETest` and `ConflictResolutionE2ETest` (table rows above),
`ProtocolCancelAndInterruptE2ETest` (cancel of the preview conflict fetch, delta, append and drop
transfers), `ResumeDoubleInterruptionE2ETest` (second unplug during an append resume and header
invalidation of a salvaged prefix), `RoleConcurrencyE2ETest` (mid-transfer direction rejection,
simultaneous switches and reconnect tie-breaker / epoch convergence),
`PendingWriteSelectionE2ETest` (partial retry / skip of multiple locked writes),
`StalePreviewPlanE2ETest` (sender-side preview-plan drift: a file edited after preview fails the
receiver's md5 check, is withdrawn from the base and retransfers as a plain transfer next sync; a
file deleted after preview fails the sync without touching the receiver, and the link stays usable),
`ModeCombinationE2ETest` (Fast Mode + append/delta/rename/unhashed binary conflict, strict-mode
RMDIR vs receiver `.filesyncignore`), `DeltaEdgeCaseSyncTest` (delta-encoder edge shapes,
all-literal fallback, wrapped ring-window matches, large coalesced COPY runs), `MultiFileDeltaSyncTest`
(30 paths requested in one `DELTA_SIG_REQ` exchange), `ProtocolPathsE2ETest` (rename rejection
fallback, idle shared text and its XMODEM variant, content/log fetches crossing the XMODEM threshold,
mid-transfer cancel), `XmodemOverDuplexLinkTest` (bare `XModemTransfer` over the emulated link, no
app layer) and `DrainStragglerCTest` (the adaptive `'C'`-straggler drain pause and its packet count).

Boundary, rename-topology and auxiliary-protocol paths have their own classes:
`BoundaryDataAndPathE2ETest` covers zero-byte files (initial empty, empty→non-empty and
non-empty→empty truncation without broken delta/append handling) plus Unicode and special-character
paths (Chinese, spaces, parentheses, `%` and, where the filesystem allows it, `|`) through manifest,
delta, rename, delete and drop. `RenameTopologyE2ETest` covers case-only renames under both
case-insensitive and case-sensitive receiver semantics, an `a.txt ↔ b.txt` swap and an overlapping
`a → b → c` rename chain. `AuxiliaryProtocolE2ETest` covers the `CMD_LOG_MARKER_REQ` / `TimeSyncMarker`
exchange before a remote-log fetch and injected traversal or absolute-path `FILE_DATA`,
`FILE_DELETE`, `FILE_RENAME` and `DROP_FILE` frames (rejected or sanitized without escaping the
receiver's folder).

Operational notes for these tests:

- `RemotePeer` mirrors the production wiring by copying `SettingsManager.fastMode` (default true)
  into its `FileSyncManager`, so the suite runs in the production-default fast mode unless a test
  explicitly calls `setFastMode(false)` (as the hash-verified delta and cancellation scenarios do).
- Roles re-negotiate after every session rebuild, so which side is sender/receiver is read fresh
  each time (`sender()` / `receiver()`), and a payload assertion always checks the side that did
  *not* start with the file.
- `RemotePeer.halt()` + `restart()` are the deterministic equivalent of Disconnect/Connect:
  halting interrupts a listener that a lost control frame left parked in its protocol timeout,
  which waiting alone would not clear.
- Fault counters (`WireStats`) are owned per port manager and reused across channel re-attachments,
  so the counts describe the whole session, not just the latest conduit.
- A `STATE`-transition sampler thread logs both managers' liveness flags (connected, role
  negotiated, running, sender, syncing, plus the protocol's xmodem/awaiting/blocking flags) while
  each test runs; on failure it shows immediately which side was wedged.

### Where they run

The whole `com.filesync.lab.e2e` package is excluded from the default local build (`mvn test` runs
only the wire-model unit tests). It runs:

- in CI, from the GitHub Actions **"link-lab regression"** workflow (`.github/workflows/link-lab.yml`)
  — manual dispatch only, never on push or pull request;
- locally on demand: `mvn -o test -Pe2e` in this directory (all unit and e2e tests, ~4.5 minutes).

## 10. Development notes

- Unit tests cover the wire model without hardware: rate accuracy, backpressure, fault statistics,
  frame tampering, and the app-facing port wrapper (`mvn -o test` in this directory).
- Adding `-Pe2e` to the same command also runs the two-ended regression suite (§9): two
  real application instances over one emulated link, covering the sync, drop-file, folder,
  shared-text, link-cycle and noisy-wire paths end to end.
- `spotless` (google-java-format 1.28.0, AOSP style) is configured in the root pom and in this
  sub-project. A bare `spotless:apply` here formats only this sub-project's own `src/main` and
  `src/test`; the application sources under `../../src/main/java` are compiled in place but belong
  to the root pom's spotless run, so format them from the repository root. Use `-DspotlessFiles`
  on either run to limit it to specific files.
