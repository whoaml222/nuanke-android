# Architecture

## Components

- Compose UI: onboarding, rules, focus timer, statistics, privacy, and manual update controls.
- `UsageGuardService` is a non-exported special-use foreground service. Explicit start requires usage access and overlay permission. It has a dedicated low-importance notification with a stop action. The independent timer uses a separate service and notification.
- `UsageReader` reads resume, pause, screen-off and lock events on IO. API 35+ prefers system filtering and can fall back to a range query. Unselected apps become anonymous transitions. `ForegroundEvents` handles overlap, pause grace and rapid reentry. Only the final foreground is eligible for a `TYPE_APPLICATION_OVERLAY` reminder. An explicit confirmation requests the Home activity.
- The foreground service checks elapsed time against uptime and the wall clock before crediting a delayed interval. It reads the full gap, splits switches at their event times and treats screen-off as an exit. If a query takes two seconds or longer, the service retries once through the present. A stale or failed result cannot trigger a block.
- At the next limit the guard requests a fresh observation with a single non-waking elapsed-time alarm. With [exact alarm access](https://developer.android.com/develop/background-work/services/alarms), an explicit immutable pending intent delivers only the due time to a non-exported receiver. It signals the existing guard only for a matching deadline. Without access the service continues regular checks and uses an in-process listener where available on API 34+. The alarm is cancelled on exit or stop. A timer callback alone cannot block an app or start a stopped guard.
- The optional 10-second test checks a real selected visit. It observes the same clock and uses the same window type. It cannot change a rule, cooldown or block count. Actual restrictions take priority. Guard alerts have a separate notification channel and are sent once even when window attachment needs a retry.
- The 90-second search interval applies to finding a launch. Once timing starts, a delayed check can still request an alert if the same app is in front. If the user already left, the test reports a missed reminder. The small countdown follows observed time and ignores taps.
- Local stores use the existing DataStore for rules, focus state, usage and cooldowns. A separate private preference records whether the user wants the guard running.
- `FocusTimerService`: a visible, user-started foreground timer; it does not schedule network work.
- The stable updater checks on foreground launch and explicit requests. Downloads require a tap.
- DailyBackup uses a persisted job and a startup catch-up after opt-in. A mutex serializes configuration and writes. A verified new copy must exist before older automatic copies can expire.
- DiaryActivity: non-exported, secure-window system-authentication boundary; no unlocked state survives a stop or recreation. System photo/document result callbacks are registered in the Activity, while sensitive Compose content is mounted only after authentication.
- DiaryRepository: independent lazy process-owned SQLite store with encrypted entry/photo blobs. A conflated signal drains per-entry immutable snapshots in transactions; failed writes retain the newest pending snapshot and expose a retry state. Photo import, backup and restore serialize with the writer. Existing guard/focus data formats are untouched.

## Rule precedence

1. Safety allowlist and the 暖刻 package are never blocked.
2. An active focus session blocks its selected distraction apps.
3. An unexpired cooldown blocks the app.
4. A daily limit blocks until the next local midnight.
5. A continuous-session limit starts the configured cooldown.

Daily exhaustion is recomputed from usage. Only a continuous-session limit persists a new cooldown. Disabling, deleting or changing limits clears the previous cooldown. A delayed write checks the current rule before saving. A Home request is not proof of a transition. Keep the reminder until a foreground exit or expiry and show a gesture hint if needed.

The service uses elapsed realtime for session durations so changing the wall clock cannot grant or consume session time. Local-date boundaries are used only for daily buckets.

## Recovery

The guard separates system authorization from its actual connection/loaded-rule state. Connection, event, screen-state and overlay errors are recorded in a bounded local diagnostic log. A failed overlay is not counted or marked as handled and is retried with backoff. Screen-off and own-activity transitions stop restricted-app counting. Home, system settings and the default phone are excluded from restriction.

DataStore has one process-lifetime shared read stream; timer commands read authoritative persisted state. Accepted usage writes outlive service teardown. Focus state and aggregate statistics commit in one transaction with an expected-state check, preventing duplicate completion and cancelled stop writes. Local-date usage is split at midnight.

The stop action clears user intent. A sticky service restart or foreground app launch can recover an enabled guard if permissions persist. There is no boot receiver, forced launch, or device management. System delivery latency, multi-window, hidden overlays, and vendor termination can interrupt detection. Uninstalling removes all local rules and data.

The timer advances through missed phases using their scheduled endpoints. A single transaction credits every elapsed study interval and writes the final state. Only the final phase transition can alert. Android renders the notification countdown. A session started without the guard has an empty focus block list, even if the guard connects later.
