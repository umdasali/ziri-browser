# Download manager — test cases

Last run: 23 Dec 2026 on a Xiaomi 22041216I (Android 14), debug build of 1.0.8 + uncommitted work.
Test file: `https://proof.ovh.net/files/10Mb.dat` (10 485 760 bytes, supports `Range`, SHA-256 `e5b844cc…3e55d`).
Engine cases were driven through the engine API (a temporary debug hook, removed afterwards), so they check the engine, not the screens.

| ID | Case | Steps | Expected | Result |
|----|------|-------|----------|--------|
| DM-01 | Basic download | Enqueue the 10 MB file | Ends `COMPLETED`, size = 10 485 760, SHA-256 matches the server's file | PASS |
| DM-02 | Multi-connection | Same, watch the row while running | Parts are used (`parts` > 1) and the file is still byte-identical | PASS (2 parts) |
| DM-03 | Pause and resume | Throttle to 400 KB/s, pause at ~25 %, wait, resume | Stops at `PAUSED` keeping its progress, resumes from there, final hash matches | PASS |
| DM-04 | Remove while downloading | Start, remove at ~25 % | Row gone, nothing left in MediaStore | PASS |
| DM-05 | Server error | Enqueue a URL that returns 404; retry | `FAILED` with "Server returned HTTP 404"; retry runs again and fails again; removing it deletes its placeholder | PASS |
| DM-06 | App killed mid-download | Start, force-stop the app at ~25 %, reopen | Row comes back `PAUSED` with its progress; Resume completes; hash matches | PASS |
| DM-07 | Duplicate link | Enqueue the same URL again | `Duplicate` returned, pointing at the first download; nothing new starts | PASS |
| DM-08 | Concurrency cap | Cap = 2, enqueue 4 | 2 `DOWNLOADING`, 2 `QUEUED` | PASS |
| DM-09 | HLS to MP4 | Enqueue an `.m3u8` (Apple bipbop 4:3, ~330 MB) | Segments saved, converted, final file is `.mp4` (starts with `ftyp`), row `COMPLETED` | PASS |
| DM-10 | Unit tests | `./gradlew testDebugUnitTest --tests '*download*'` | All pass (HLS parser, byte ranges, variants, segmented downloader, file names) | PASS |

## Not covered (needs hands on the screen, or a special setup)

| ID | Case | Why not run |
|----|------|-------------|
| DM-11 | Download prompt, "save as" name and folder choices | Needs taps (phone blocks input injection) |
| DM-12 | Notification: progress, pause/resume buttons, tap to open | Needs taps |
| DM-13 | Wi-Fi only setting stops a download on mobile data | Needs switching network |
| DM-14 | Out of storage | Needs a full phone |
| DM-15 | Private-tab download: cookie and row removed on next start | Needs a private tab and a restart |
| DM-16 | Tor-tab download only ever runs through Tor | Needs Tor connected |
| DM-17 | Expired / signed link (link refreshing) | Not implemented: an expired link just fails |
| DM-18 | Pinterest pin video: correct pin, title name, sound | Waiting for your check |

## Observations
- A failed download keeps an empty placeholder in MediaStore until it is removed or retried successfully. Removing it cleans it up (checked in DM-05).
- While an HLS download converts to MP4 the row shows the whole file as downloaded, with the "Converting to MP4…" message, for about 1–2 minutes on a 330 MB stream.
