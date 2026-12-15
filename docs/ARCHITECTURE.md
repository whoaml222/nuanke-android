# Architecture

## Components

- Compose UI: onboarding, rules, focus timer, statistics, privacy, and manual update controls.
- `FocusGuardAccessibilityService`: receives only foreground package transitions, runs a local monotonic timer, shows an accessibility overlay, and invokes the system Home action.
- Local stores: DataStore-backed rules, focus state, and daily aggregates. No cloud storage or usage-access permission.
- `FocusTimerService`: a visible, user-started foreground timer; it does not schedule network work.
- Manual updater: created and invoked only by an explicit UI action.
- DiaryActivity: non-exported, secure-window system-authentication boundary; no unlocked state survives a stop or recreation. System photo/document result callbacks are registered in the Activity, while sensitive Compose content is mounted only after authentication.
- DiaryRepository: independent lazy process-owned SQLite store with encrypted entry/photo blobs. A conflated signal drains per-entry immutable snapshots in transactions; failed writes retain the newest pending snapshot and expose a retry state. Photo import, backup and restore serialize with the writer. Existing guard/focus data formats are untouched.

## Rule precedence

1. Safety allowlist and the 暖刻 package are never blocked.
2. An active focus session blocks its selected distraction apps.
3. An unexpired cooldown blocks the app.
4. A daily limit blocks until the next local midnight.
5. A continuous-session limit starts the configured cooldown.

Daily exhaustion is recomputed from usage. Only a continuous-session limit persists a new cooldown. Disabling, deleting or changing limits clears the previous cooldown. A delayed write checks the current rule before saving. A successful Home action resets the foreground entry even if the launcher supplies no event.

The service uses elapsed realtime for session durations so changing the wall clock cannot grant or consume session time. Local-date boundaries are used only for daily buckets.

## Recovery

The guard separates system authorization from its actual connection/loaded-rule state. Connection, event, screen-state and overlay errors are recorded in a bounded local diagnostic log. A failed overlay is not counted or marked as handled and is retried with backoff. Screen-off and own-activity transitions stop restricted-app counting. Home, system settings and the default phone are excluded from restriction.

DataStore has one process-lifetime shared read stream; timer commands read authoritative persisted state. Accepted usage writes outlive service teardown. Focus state and aggregate statistics commit in one transaction with an expected-state check, preventing duplicate completion and cancelled stop writes. Local-date usage is split at midnight.

Disabling 暖刻's accessibility service immediately stops interception. Uninstalling the app removes all local rules and data. The app never obtains device-admin or device-owner privileges.

The timer advances through missed phases using their scheduled endpoints. A single transaction credits every elapsed study interval and writes the final state. Only the final phase transition can alert. Android renders the notification countdown. A session started without the guard has an empty focus block list, even if the guard connects later.
