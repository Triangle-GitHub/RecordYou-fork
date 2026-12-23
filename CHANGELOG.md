# Changelog

All notable changes to this fork are documented here. Versions before 9.0 come from the
upstream [Record You](https://github.com/you-apps/RecordYou) project (last upstream release: 8.0).

## 9.1.0 — segment publishing that never masquerades as a lost recording (versionCode 22)

### Fixed
- **A finished rolled-over segment is no longer reported as an "unfinished recording".**
  Recordings are now tracked as segments: the active segment stays
  `pending_<session>_<index>.wav`, and once sealed it is renamed to
  `ready_<session>_<index>.wav` and handed to the publisher. The recovery banner only lists
  genuine `pending_*` crash leftovers, so a 4 GiB rollover (4095.0 MB) no longer appears
  mid-recording as a mysterious unsaved file.
- **No duplicate multi-GB publishes or accidental deletion.** All publishing goes through a
  single per-segment queue (single-flight + serial) and finished/failed segments have no
  Save/Delete button; deleting a crash leftover asks for confirmation first.
- **Segment naming fixed for the final segment.** Rolled-over and final segments now use the
  session start with `_2`, `_3`, … suffixes instead of colliding with the first segment and
  picking up a millisecond prefix.
- **Partial SAF copies can no longer be repaired into a valid-looking truncated file.** Copies
  write to a hidden `.part` target, checkpoint progress and only become visible after
  `inspect`/`seal` verification.

### Changed
- **Crash-safe resume.** Segment state (recording / ready / publishing / failed, plus copy
  checkpoints) is persisted in a lightweight registry; on startup the app resumes interrupted
  publishes and adopts unregistered ready segments automatically.
- **Resumable SAF copies.** Large copies to a user-picked folder resume from the last checkpoint
  (16 MiB checkpoints) instead of starting over, and are retried once automatically. A second
  failure keeps the source + checkpoint and shows a lightweight status banner with Retry (and the
  reason).
- **Lightweight segment status UI** during recording/stop: saving segment + progress, saved, or
  failed + Retry; the recovery banner delete action now requires confirmation.
- Legacy `pending_<millis>.wav` crash leftovers remain recoverable.

### Tests
- New JVM unit tests (`SegmentModelTest`) cover segment naming, legacy compatibility, registry
  persistence and state transitions; `WavContainerTest` stays green.

## 9.0.1 — WAV containers that can prove their own length (versionCode 21)

### Fixed
- **Crash-recovered recordings are sealed before they are published.** Recovery moved the
  `pending_*` file as-is, so the container kept the header of the last periodic seal and up to 64
  read buffers (~2.6 s at 44.1 kHz stereo) of audio stayed invisible to strict readers until the
  next app start re-sealed them. Recovery now seals from the file's own byte length and verifies
  the result before the file leaves `tmp/`.
- **The writer owns the final seal.** Stop used to patch the header after a *bounded* join; a
  writer that outlived the timeout could still append afterwards, and through the rename those
  buffered bytes landed in the published file. The writer thread now seals and closes its own file
  and releases a latch; the save waits for it and, if it is wedged, leaves the file in `tmp/` for
  the recovery scan instead of publishing a container it cannot vouch for.
- **Nothing is published before it is verified.** `WavFinalizer.publish()` seals, then checks
  `fileSize == dataOffset + dataSize` and `riffSize == fileSize - 8`, and verifies the file once
  more under its final name (a SAF copy can end short). A container that fails the seal and the
  re-seal is kept and reported, never silently handed over as a finished recording.
- **Long recordings no longer wrap the 32-bit length fields.** A WAV can declare ~4 GiB of PCM;
  at 44.1 kHz stereo that is 6.76 h. The recorder rolls over into a new file shortly before the
  limit (`…_2.wav`, `…_3.wav`, …) instead of writing a header whose length wraps to a tiny (or
  even zero) value, which strict readers read as a truncated recording.
- `repairBrokenWavs` no longer writes length fields at assumed offsets: it walks the chunk list and
  only re-seals files with the canonical 44-byte layout, so a foreign WAV with extra chunks
  (LIST/bext/…) is left alone instead of being corrupted.

### Changed
- `PcmConverter` lost its `audioLength = 0` default: writing a placeholder header is now an
  explicit `writePlaceholder()`, so a "forgot to pass the length" call cannot silently produce a
  zero-length container.
- Header inspection and repair share one code path: `sealFromSize()` is the only seal API and
  always derives the length from the file, never from a counter and never from
  `InputStream.available()`.

### Tests
- New JVM unit tests (`WavContainerTest`) pin the container contract: canonical placeholder,
  seal-from-size, the reported defect shape (a seal lagging exactly one 7168 B read buffer must be
  detected and repairable), short copies (declared > actual), and the 32-bit segment limit.

## 9.0 — first RecordYou-pro release (versionCode 20)

### Never lose a recording
- Lossless recordings are written as a **valid WAV from the first second**: a placeholder header
  is written up front and the length fields are re-sealed every few seconds, so an interrupted
  file is still playable instead of being an unreadable raw dump.
- Crash / force-stop recovery: the next app start offers the interrupted recording with
  **Save / Delete / Ignore** in a non-blocking banner. Recovered files are named `Recovered_…`.
- Saved files are named after the moment the recording **started** (taken from the pending file
  name) instead of the moment you pressed stop.
- Interrupted copies left behind in the output folder are re-sealed silently on start.

### Saving no longer blocks the app
- Stop = seal the header + move the file: an atomic rename on app-owned storage (instant), a
  buffered background copy for SAF folders.
- The finalise step runs on an application-scoped coroutine, so it survives service teardown.
- WAV header handling rewritten: exact length calculation (no reliance on
  `InputStream.available()`), no garbage tail on short reads, `FileChannel`-based header patching.
- Save feedback lives in the UI: a banner shows *Saving…* → *Saved: <file>* (or *Saving failed*)
  and dismisses itself; the notification always points at the real output file.

### Recording behaviour switches (Settings)
- **Tap anywhere to record** — hide the record button, start from the centre area; the original
  stop/pause buttons reappear while recording.
- **Keep recording when swiped away**.
- **Hide app from background tasks** (best effort).
- **Go to desktop after recording starts**.
- **Auto start recording on app open** (mutually exclusive with the previous switch).

### Reliability fixes
- Timer and waveform self-heal: both loops are self-sustaining and are re-synced whenever the app
  comes back to the foreground, so a recreated activity no longer sits at 0:00 or loses the
  waveform. The service exposes the true elapsed time for that re-sync.
- Fixed a crash when saving a recovered recording (toast on a non-Looper thread), plus a
  coroutine exception handler so a failing background save can never kill the app.
- Fixed the saving banner getting stuck after re-entering the home screen.
- The running recording's pending file is no longer offered as an "interrupted recording".
- App-bar title shows `RecordYou` with a superscript gold `PRO`.

### Housekeeping
- Application id is now `com.recordyou.pro` (own identity, so the fork can coexist with upstream
  and be eligible for F-Droid later).
- Release signing (keystore kept out of the repository) and a CI workflow that builds, verifies
  and attaches a signed APK for every `v*` tag.
- App name is `RecordYou-pro`; `versionCode` 20 / `versionName` 9.0.
