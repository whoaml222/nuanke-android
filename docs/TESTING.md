# Verification and remaining device checks

## Automated coverage

Run `./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease` with JDK 21. The API 36 simulation needs Java 21. Android application bytecode still targets Java 17.

The suite combines pure JVM checks with Robolectric framework scenarios on API 28 and 34. Service runtime tests also run on API 36 to exercise the filtered usage event query.

- missed focus and rest phases, single final notification, partial stops, duplicate recovery and midnight accounting
- Android private countdown flags, a Home action with no launcher callback and an existing overlay updated in place
- changing or removing a rule while its cooldown write is pending, daily quota edits and seven calendar days spanning New Year
- exact release filenames, checksum pairing, missing and ambiguous assets, localization of network failures and redaction of raw exceptions
- explicit diary save failure, retention of the latest draft and immediate retry

- independent usage access, overlay access and user intent checks, notification stop, sticky restart and revocation
- polling against Android usage events, delayed and overlapping batches, same-app navigation, rapid Home and reentry, stale events at lock, and pending-write teardown
- a single launch and a minute of video with empty polls and delays of 8, 12 and 35 seconds, switching between two restricted apps, late launches and transient query failures
- an optional 10-second test, real limit after test confirmation, cancellation, timeout and notification privacy
- four seconds of use followed by a 113-second delay, an initial delayed query, a stale read during a switch, and a one-minute rule with one count after recovery
- a non-interactive timer, explicit alarm scheduling and delivery, stale callbacks, rescheduling for the real limit and cancellation on stop
- notification fallback during a failed overlay attachment and rechecking the foreground at a scheduled limit
- actual reminder view attachment, 66 noisy events counted once, cooldown expiry, own-activity and screen-off handling;
- deliberately failed overlay attachment: no false count, service survives and retry works;
- focus start, duplicate start, manual stop, partial-work persistence, and notification;
- atomic focus state/statistics updates with duplicate completion rejected;
- activity startup and sanitized local diagnostics;
- limit precedence, entry reset, elapsed-clock gaps, midnight/DST boundaries, version and update-URL validation.
- randomized diary encryption with record-bound associated data, wrong-key/tamper rejection, password-encrypted backup round trip including photos and trash;
- malformed date/ID/path, repeated ID, text/photo limits, search and 30-day trash boundary;
- encrypted SQLite blobs, transaction rollback, 100 rapid edits retaining the latest value, failed-save retry and expired-photo cleanup;
- lost-key fail-closed behavior, backup merge preserving local edits and duplicate import idempotence;
- diary locked startup, secure-device requirement, FLAG_SECURE, no explicit saved-state content/unlock flag and relocking on stop.
- multi-activity visibility handoff: returning to the diary must stop timing the previously used restricted app, just like returning to Today.
- diary date/time from a single instant at midnight, strict 24-hour HH:mm validation, legacy JSON fallback to createdAt, stable time-zone interpretation and selected-time sorting;
- durable legacy time migration with failure rollback/retry; explicit recorded time retained through rapid edits, trash, reload and encrypted backup/restore.
- native time picker 24-hour mode, initial value, cancel versus confirm, zero padding and secure-window flag on API 28/34.
- omitted legacy default dates recover from creation; encrypted database payloads always include date, time and creation timestamp, even when equal to defaults.

These are framework-backed JVM checks. They do not prove vivo Android 16 background survival, return-to-Home behavior or notification delivery under all system settings.

## Phone acceptance checklist

For the offline preview, cover-install the matching preview build. Check the 10-second self-test with and without optional Alarms & reminders access. Verify the countdown, confirm the test window, repeat with an early exit and inspect the check and query times in Settings. See [vivo setup](VIVO_SETUP.md).

1. Cover-install the same-key release without uninstalling or clearing data; old rules and history should remain.
2. With accessibility off, grant usage access and display over other apps separately. Confirm that neither alone suffices. Start the guard and verify the running status, system notification, stop, and restart. Verify a permission revocation stops monitoring.
3. Set a test app to a one-minute session and one-minute cooldown. Keep it visible until a single reminder appears. Repeated window events must not flash or increase the count.
4. Confirm Home, reopen once during cooldown, then check availability after expiry. A daily limit or active focus period can still block it.
5. Lock the phone and switch to 暖刻: neither should keep counting the previous restricted app. Home, system settings and the default phone must remain accessible.
6. Start and stop a one-minute focus round. Check reminders, channel vibration settings, partial focus statistics and repeated taps. Repeat with notification permission denied and while locked.
7. Test a reboot and a vendor background cleanup. Reopen the app to recover a previously enabled guard. A deliberate stop must persist. Copy the local diagnostic report from Settings and verify it excludes package names, app lists and screen/chat content.
8. Open 随记. Without a lock-screen password it must stay locked; with one configured, try fingerprint/password, cancel, failed authentication, background/resume, screen off/on, rotation and recreation. Confirm screenshots, casting and recents are blocked on the physical vivo. No diary content may appear before authentication.
9. Write Chinese composing text and long paragraphs, backdate, set optional mood/tags and insert today's focus snapshot. Rapidly switch pages and background, then reopen after the status says saved. Simulate storage failure and verify retry retains the draft. Abrupt termination before “已保存” may lose the most recent unsaved keystrokes.
10. Select 1–6 photos including HEIC/large/corrupt/inaccessible images, remove one and return from the picker (re-authenticate if backgrounded). Check no duplicate imports, correct orientation/readability and absent EXIF metadata; originals must remain unchanged. The framework suite tests encryption/storage, not the physical picker/decoder or visual layout.
11. Test month/day filters, cross-month backdating, all-date search, trash/restore and confirmed permanent deletion. Check 30-day expiration on reopening, small screens, large fonts, keyboard insets and photo previews.
12. Export locally and restore with wrong/correct passwords and truncated/tampered files, then re-import to check no duplicates/overwrites. Verify photos/text/trash on a separate test install. Simulate insufficient space and the 64 MiB limit; a failed/partial file must not import. Never uninstall the user's real copy for this test.
13. Upgrade with existing diaries: selected dates/text/photos must remain; missing times should match original creation time. Create an entry, note its date/time, wait and edit text/photos: the time must stay fixed. Change time to 10:23/22:23/00:00 and date independently, cancel a picker, then reload/restore from backup and check persistence and sorting. Check the native picker uses 24-hour time and closes on lock/background.
14. Check the grouped list, bottom-right write button, separate editor time/save state and wrapping action chips at 320/360 dp widths, landscape and large fonts, with the keyboard open. These visual checks require a device; framework logic tests are not visual acceptance.

Do not reset the phone, grant device-admin privileges or disable system-wide security to run these checks. Users can always disable the guard in system settings.
