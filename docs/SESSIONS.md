# Sessions — what Android does and what the core does

> **Actualized 2026-10-01**, construct-core `0.27.1+1d5bc7ae2cad` (a first flight goes sealed whole with the certificate — `first_flight`; prekey bundles are fetched without a token; session envelope: an established session names its writer by tag, no certificate; suite 4: a PQ key per message; a stored session from core ≤ 0.25 is refused at restore — `SESSION_PREDATES_ENVELOPE` — and dropped; the orchestrator state, which holds the envelope book, is saved beside every session). Replaces `SESSION_INITIALIZATION.md`
> and `SESSTION_LIFECYCLE.md`, which described a protocol that no longer exists (ping/ready,
> SESSION_RESET_INIT, tie-break, heal, END_SESSION). They are in git history if you need to know
> what was there.

**The rule that governs this whole file: the core decides, Android executes.** Every session
decision — whether a message opens a state, which state decrypts, what to do when nothing
decrypts — is taken inside `construct-core` and returned as a typed `CfeAction`. Android fetches,
stores, sends and shows. If you are about to write a session decision in Kotlin, open
`construct-core/src/construct_core.udl` first: it is probably already there.

Decisions behind this file (vault `~/Code/construct-docs/decisions/`):

| Decision | What it says |
|---|---|
| `sessions-renew-by-sending.md` | A session renews by sending; a record keeps previous states; variant B replaced END_SESSION with a decryption error |
| `first-message-opens-without-the-server.md` | A first message opens with the key its sender certificate names — nothing is fetched to receive |
| `first-contact-queue-keyed-by-claimed-device.md` | Messages waiting for a session queue in the core, keyed by device |
| `session-is-one-state-machine.md` | The only phase left is "an init is in flight" (`Opening`), owned by the core |
| `identity-spaces.md` | Everything below the seam is a `CryptoDeviceId`, never an account id |

---

## 1. A session is a ratchet between two devices

A peer is an **account** above the seam (gRPC, the local store, contacts) and a **set of devices** below it.
`PeerDeviceRegistry` maps one to the other; `CryptoManager` hands the core only device ids.
Mixing the spaces does not throw — the Double Ratchet AD no longer matches and the message simply
never opens.

## 2. Sending opens, sending renews

- No session with a device → the send asks the core's machine (`SessionNeeded(device)`, core
  0.77, vault todo 305, `decisions/a-first-send-asks-the-machine-to-open.md`). It answers once per
  open: `OpenSession` to the first send — `CfeTimerBridge.needSession` fetches the bundle and
  answers with `SessionBundleFetched`, and the core opens a state (PQXDH) inside the event;
  `OpenInFlight` to a send that comes meanwhile — its copy waits in the outbox
  (`SessionManager.OpenInFlight` → `FanoutRetryQueue`; the row `QUEUED` while no device has it) and goes once the open
  is answered (`FanoutRetries.openAnswered`); `SessionHeld` when it opened in between. Kotlin
  holds no «open in flight» of its own. The first message carries the handshake header.
- A device the registry does not know is learned first from the non-destructive
  `GetPreKeyBundles`: a bundle fetched before the device is known would spend a one-time prekey
  before the core could say «already opening».
- A session held → the message goes out on the current state.
- **Any** message carrying the handshake header opens a new state beside the one held. The record
  keeps previous states and the core promotes the one that decrypts. Two sides opening at once
  converge by themselves: nothing is announced, confirmed, tie-broken or waited for.
- The core's `Opening` phase is only a lock: two inits in flight would spend two one-time
  prekeys for one state. An `Opening` restored after a restart holds no send: nobody runs it.
- **A bundle past the SPK age limit** (`PeerSpkStale { age_secs }`, 30 days) is not a dead end
  (vault `decisions/stale-peer-reachability.md`). The core decides inside `SessionBundleFetched`
  (0.77; Android judged it itself until then): with no session held and `plan_stale_spk` saying
  `OpenDegraded` (past the limit by more than a rotation takes to reach the key server) it opens
  and answers `SessionOpenedAtRisk`, and the device is marked in `AtRiskSessionStore`
  (`SessionManager.openedAtRisk`); `WaitForRotation`, or a session held, → refused, and the next
  open fetches again. Android waits on no timer here; iOS refetches twice, 60 s apart. The mark shows a banner in the chat (`AtRiskSessionBanner`) and ends
  on an event: the first message from that device the core decrypts (`SessionManager.heardFrom`:
  its reply ratchets past the stale prekey), or a clean open with it. iOS also re-keys on a 1 h
  cooldown once the peer's prekey looks fresh; Android does not (vault todo 282).

## 3. Receiving opens without the server

A sealed first message carries a sender certificate. `ReceivingOpenUseCase` gives the core the
certificate and the server's keys; the core checks the server signature and opens with the key the
certificate names (`CfeAction.OpenReceiving`). Android never fetches the sender's bundle to receive
and never guesses which device wrote.

Messages that arrive before their session is open wait **in the core** (`MessageQueuedPendingInit`);
what only the envelope says (the account, the server's time and order, whether it is our own copy)
goes in with the message as `EnvelopeFacts` and comes back when it opens. Android keeps nothing
beside the core's queue; do not start.

An opened message is in the store before its key is spent, and stays there until Android says its
effect is written (`openedHandled`). One that was not handled comes again on the next launch or
redelivery (vault `decisions/opened-message-is-stored-before-its-key-is-spent.md`).

### The responder learns who opened — post-quantum

The first flight also names the initiator's ML-KEM-1024 identity key (derived in the core from the
hybrid key, never stored separately). The responder pins it per device, encapsulates to it and mixes
the secret into its first reply; the answer rides on its messages until the initiator, able to
decapsulate, sends on a later chain. Only then is the responder's session `ReceivedProven`
(`decisions/responder-authenticates-initiator-by-kem.md`).

**Consequence for this app: a payload goes to the core whole.** The answer is a field of the wire
payload, and a message rebuilt from components drops it — the initiator then cannot read the
reply. The core exports `encryptToWire` / `decryptWirePayload` and nothing that takes components;
do not add a Kotlin copy of the layout.

## 4. When nothing decrypts — DECRYPTION_ERROR (content type 28)

There is **no END_SESSION** since 2026-09-28. The device that failed answers the writer:

```
reader                                          writer
  │ message on a state it cannot read              │
  │  core → SendDecryptionError(payload)           │
  │ ── sealed type 28 (fixed 191 bytes) ─────────▶ │
  │                                                │ core compares the named ratchet key:
  │                                                │  • current state → SessionRetired
  │                                                │      + ResendMessage(id) once
  │                                                │  • an older state → ResendMessage once
  │                                                │  • unknown → nothing (stale error)
  │ ◀── resent message, opens a new state ──────── │
```

- The payload names the **ratchet key** the unread message was written on, so a stale error
  (redelivered, reordered, about a state already replaced) is recognised exactly and does nothing.
  That is what the old time windows, cooldowns and retry budgets were guessing at — do not rebuild
  any of them.
- The payload is built and sealed by the core (to the writer's identity key). Android sends the
  bytes as they are: `SessionControlUseCase.sendDecryptionError`.
- `SessionRetired.withoutOneTimePrekey`: the reader said the prekey the handshake named is gone.
  The core keeps that per device and its next open uses neither one-time key (core 0.64); the flag
  is for the log. Before a fetch, `SessionManager` asks `opensWithoutOneTimePrekey` and does not
  consume one of the peer's on the server for an open that would drop it. Android kept the mark
  itself until 2026-11-08 (vault todo 282).
- `ResendMessage(messageId)` names the id **the peer received**. For a sealed copy that is the
  id the server assigned, so `ServerMessageIds` maps it back to ours before
  `SendMessageUseCase.resend`. The map is a table in the core's store, kept 30 days, as long as the server keeps
  a queue: the error usually arrives when the reader next comes online, after the sender has
  restarted (in memory until 2026-09-30, and such an error resent nothing). Only text is resent.
  The core asks once per message, so the request is kept: `PendingResends` writes it to the store and
  sends it off the incoming pipeline, and every reconnect of the stream tries what the network
  refused (20 tries, 30 days). Until 2026-09-30 it ran inline — a dead stream held the pipeline
  60 s and the message was lost.
- Content type 21 (END_SESSION) from an older build is acknowledged and ignored.

## 5. Local operations send nothing

Manual reset, chat deletion, contact deletion and logout are **local**. `CryptoManager.retireSession`
moves the current state aside so the next send opens a new one; deletion forgets the device. Nothing
is sent to the peer: a message that names no state is exactly what was removed.

## 6. Where the actions are executed

| Action | Executed in |
|---|---|
| everything returned for an incoming message | `MessageProcessor` → `ProcessorEffectsImpl` |
| everything returned for a timer, launch, reconnect or a decryption error received | `CfeTimerBridge` |
| `SaveToSecureStore(slot, data)` | `SessionStateStore` (the core's `kv`), typed slots |

Both `when`s are exhaustive over `CfeAction`. A new core action does not compile until it is
handled — that is intended; never add an `else ->`.

**Persist before send.** Send and receive persist the state the core returned *before* the RPC,
so a crash cannot leave the peer ahead of our stored ratchet.

## 7. One-time prekeys survive the process

The core holds OTPK privates in memory only. Persist them before upload
(`KeystoreManager.saveOneTimePrekeys`), import them before `setLocalUserId`, re-persist after a
receiving open consumed one, and replace the server pool when nothing was persisted. Android lost
every one on each restart until 2026-09-24.

## 8. What is not done here

- **`CfeAction.OpenSession` is answered by an event** (core 0.21.0). `CfeTimerBridge.answerOpenSession`
  fetches the named device's bundle and sends `SessionBundleFetched` (or `SessionBundleUnavailable`);
  the core reopens inside the event and answers with the save of the record, the messages that
  waited behind the open, and the end of `Opening` — or `OPEN_SESSION_REFUSED`, the held session
  kept. Do not call `reopen_session` for it: that call returns an id and nothing else, which is
  how the record went unsaved and the queue undrained until 2026-09-28. The next ordinary message
  carries the handshake header. The stand check is `IMPLEMENTATION_PLAN.md` A1.
- Android↔iOS SENDER_SYNC between two devices of one account has not been run on the stand.
