# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project
uses [Semantic Versioning](https://semver.org/).

## [Unreleased]

App-readiness pass: the library is now a foundation for GUIs and daemons,
not just the CLI. See `docs/LIBRARY.md`.

### Added
- `ConnectionManager`: GATT connect retries, resume, clock sync,
  session-long keepalive, `ensure()` reconnect, wake hint on `CameraAsleep`.
- `Camera` events (`EVENT_STATE` with a field diff, `EVENT_NOTIFICATION`,
  `EVENT_DISCONNECTED`), `poll()`, `wait_for()`, `start_keepalive()` /
  `stop_keepalive()`, `moments()` returning typed `MomentInfo`.
- Moment metadata: per-moment timestamps and scores from LIST_MOMENTS
  (live-validated), `session_start_time()`.
- `Syncer` with plan/run, progress callbacks, cancellation, custom path
  layout; `Catalog` index of downloads; `WifiJoiner` abstraction with
  `NmcliWifi`, `ManualWifi`, `NullWifi`.
- `openclips.aio`: `AsyncCamera` and `AsyncConnection`.
- `ConnectionLost` detection in the btgatt transport; `UnsafeRequest`,
  `WifiError` exceptions in `openclips.errors`.
- CLI: `watch` command, `capture --wait`, `moments` shows time and score,
  `sessions` shows start time, `--retries`, catalog-aware `sync`.
- Packaging build check, Python 3.14 in CI, coverage, Dependabot, release and
  PyPI publish workflows, pre-commit config, CITATION.cff.

### Added (Windows)
- `openclips.wifi_netsh.NetshWifi`: joins the camera's SoftAP on Windows with
  `netsh wlan` (temporary WPA2 profile, removed on leave; previous network
  restored). `openclips sync` now works on Windows.
- CLI picks the platform's defaults: `--transport` is `btgatt` on Linux and
  `bleak` elsewhere; `sync` uses NetworkManager on Linux and netsh on Windows,
  and explains the manual route on other platforms.
- Windows CI job.

### Fixed
- `BleakTransport` on Windows reads the GATT table uncached. After a factory
  reset Windows' cached table hides the indicate characteristic and every
  connect failed with "Characteristic … was not found".
- `BleakTransport` raises bleak connect and write errors as
  `ConnectionError`, so `ConnectionManager` retries a flaky first connect and
  `Camera` reports a dropped link as `ConnectionLost` instead of a traceback.
- `Catalog` stores relative paths with forward slashes on every OS.
- Tests that need POSIX (`termios`, file modes) are skipped on Windows.

### Changed
- `Camera(..., log=)` removed in favour of stdlib `logging` under `openclips.*`.
- `CameraState.update_from()` returns a dict of changes instead of a bool.
- `parse_list_moments()` takes an optional `session_id` and returns
  `timestamps_ms`, `scores`, `triage` and `moments`.
- `Camera.close()` stops the keepalive thread and clears the session.
- Exceptions moved to `openclips.errors` (still importable from `openclips`).

## [0.1.0] - 2026-09-20

First public release. Everything below is validated live against a GC-6013
on firmware 1.8 from Linux (pair, status, sessions, complete and a full
`sync` of three moments on 2026-09-20).

### Added
- `openclips` package: protobuf codec, framing, P-256 pairing, HMAC proofs,
  HKDF key schedule, AES-EAX channel, request builders and parsers.
- `Camera` session class: pair, resume, state notifications, heartbeat
  thread, sessions/moments, delete, SoftAP credentials, HTTP media fetch.
- Transports: `BtgattTransport` (Linux, proven) and `BleakTransport`
  (macOS/Windows, untested).
- CLI: `scan`, `pair`, `status`, `sessions`, `moments`, `capture`,
  `complete`, `delete`, `wifi`, `sync`, `forget`, `encode`.
- Pairing store under `$XDG_CONFIG_HOME/openclips/pairings.json`.
- Offline test suite with an in-process fake camera.
- Documentation: protocol specification, hardware notes, reverse
  engineering record, roadmap; authored `.proto` schemas.
