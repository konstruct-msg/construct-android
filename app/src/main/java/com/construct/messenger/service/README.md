# service/

Long-running / background services. Sessions: `docs/SESSIONS.md`.

- `MessagingRuntime` — process-scoped lifecycle: give the core the store, restore CFE sessions, take back what was opened and not handled (`AppLaunched`), drain pending, start stream + router + processor. Started from `AuthRepository` after register/login/restore. Not a ViewModel.
- `MessagingForegroundService` — hosts the runtime; delivery without GMS.
- `MessageRouter` — stream frames → domain events (dedup, sealed-resolve, control vs message).
- `MessageProcessor` — CFE `handleEvent` for an incoming message; hands the answer to `CfeTimerBridge` and reads in it what the cursor does.
- `ProcessorEffectsImpl` — persist, E2E receipts, receiving open, DECRYPTION_ERROR send, retire and resend.
- `CfeTimerBridge` — the one executor of the core's answers, whatever the event: an opened message goes to `ProcessorEffects`, and once its effect is written the core is told `openedHandled`. Until then the core keeps it and hands it out again (vault `decisions/opened-message-is-stored-before-its-key-is-spent.md`). An effect must do the same done twice, and throw when it was not done.
- `SessionManager` — a send's session asked of the core's machine (`SessionNeeded`), account↔device resolution, bundle fetch for an open.
- `ServerMessageIds` — server-assigned id → our id, so a resend finds the message (Room, 30 days).
- `PendingResends` — the core's `ResendMessage`, kept in Room until sent; drained off the incoming pipeline and on every reconnect.
