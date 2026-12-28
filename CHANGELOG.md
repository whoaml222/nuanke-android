# Changelog

## 1.0.0

- New signed stable application with side-by-side migration via encrypted diary files. Retain previous installations until data is verified.
- Opt-in daily encrypted backups, read-back checks, 30-day retention and manual export.
- Simplified focus home, visible diary backup status, full-screen usage guard and a foreground GitHub update check.

## 0.4.0

- Replace the accessibility service with a user-started foreground service, usage events and an application overlay. Enable usage access and display over other apps in Settings, then start the guard.
- Show separate access, running and sampling states. Stop from the notification, settings or reminder. A manual stop persists. Reopening the app can restore a previously requested guard.
- Coalesce overlapping event queries, pause while locked or idle, and wait for a real foreground exit after a Home request. Keep the existing limits, cooldowns, focus data, diary and manual updater.

## 0.3.2

- Restore elapsed focus and break phases against their scheduled boundaries. Credit study time to the correct local dates, reject duplicate transitions and use the Android notification countdown.
- Allow timer-only sessions while the guard is unavailable. Keep unsent focus settings across tabs and show all custom controls without horizontal scrolling.
- Re-arm reminders after Home even when the launcher emits no window change. Refresh the existing reminder in place. Re-evaluate daily limits after edits and discard obsolete cooldowns.
- Load the application picker off the UI thread, show today's usage, allow either limit to be disabled and ask before removing a rule.
- Show seven consecutive local dates, including days with zero minutes. Use a smaller set of vector icons.
- Flush diary edits before leaving the editor, preserve filters within an unlocked session, show all retained trash, and surface import and backup errors in context.
- Match the exact versioned GitHub assets and checksum. Add localized manual retry, connection cancellation and a release-page link. No new permissions or scheduled network requests.

## 0.3.1

- Fix omitted default diary dates changing on a later reload: persist all fields explicitly and recover missing legacy dates from creation timestamps.
- Record each new diary's current local date and 24-hour time once; allow independent manual date/time changes without later edits resetting them.
- Backfill older entries from their original creation timestamp without changing selected dates; persist time through encrypted backups and restores.
- Group entries by date and sort by recorded time, with clear time badges, a persistent write action, search clearing and responsive editor controls.
- Separate recording time, save status and writing area; dismiss time/date dialogs when leaving the editor or locking the diary.
- Add midnight, time validation, migration/retry, sorting, persistence and encrypted-backup regression coverage; no new permissions or networking.

## 0.3.0

- Add private diary with optional titles, backdating, moods/tags, search, month/day filters and focus-stat snapshots.
- Add up to six user-selected photos per entry, local encrypted storage, autosave with failure/retry state and 30-day trash.
- Protect the entire diary with system biometric/device-credential authentication and secure-window screenshot/preview protection; relock on background/exit.
- Add password-encrypted manual backup/merge restore; no account, cloud sync, analytics or automatic networking.
- Keep four bottom destinations (Today, Limits, Diary, Review); move Settings to a top-bar action.

## 0.2.1

- Repair guard lifecycle recovery, overlay deduplication/retry, foreground timing, cooldown release and focus persistence.
- Add local-only sanitized diagnostics and actual service connection state; harden manual update validation.

## 0.2.0

- Add validated custom focus, break, and round values with a responsive narrow-screen layout.
- Add focus-start and focus-end notifications with short vibration reminders.
- Count and show a restricted-app block once per real foreground entry, ignoring overlay and System UI event noise.
- Refine Today and Review screen density and explain blocked-entry statistics more clearly.
- Replace the launcher, themed, fallback, and notification artwork with the selected timer-ring and sprout design.
- Add foreground-entry and focus-cycle regression tests.

## 0.1.1

- Harden startup on vivo Android 16 and add an entirely local startup-recovery report.
- Keep the release build unminified while the physical-device startup path is validated.

## 0.1.0

- Add user-selected application rules with continuous-session and daily cumulative limits.
- Add customizable warm reminders, return-to-Home action, and cooldown re-entry interception.
- Add configurable focus/break cycles, local focus totals, seven-day review, and blocked-attempt statistics.
- Add a privacy-limited accessibility service with window-content retrieval disabled.
- Add manual-only GitHub Releases update checks with SHA-256 and APK-certificate verification.
- Add the `暖刻` warm Material 3 visual system and adaptive launcher icon.
