# DroidServe — Web Upload (Phone ← Browser) Design

**Date:** 2026-10-24
**Status:** Draft for review → then `writing-plans`
**Origin:** GitHub issue #3 (feature request, @qwert1736)
**Target release:** TBD · **No ADB** · phone server (`app/`) + web UI

---

## 0. Architectural stance

This is a **LAN transfer tool, not a cloud ingest pipeline.** Several "enterprise upload" reflexes are actively wrong here: a single TCP stream already saturates Wi-Fi, so intra-file parallel chunking for throughput buys nothing and only multiplies SAF write contention. The real concerns on a LAN are **reliability (resume across Wi-Fi drops / phone doze), integrity, atomicity, and security of a now-mutating endpoint.** Optimize for those.

The server is currently **read-only** — it rejects everything but GET/HEAD/OPTIONS (`HttpServer.kt:253`). The SAF root is already taken with `FLAG_GRANT_WRITE_URI_PERMISSION` (`MainActivity.kt:210`), so the tree is writable with no permission changes.

## 1. Goal & exit criteria

Let an authenticated browser upload one or many files into the folder it is viewing, streamed straight to phone storage.

**Done when:**
- A user can drag-drop or pick files and upload them into the current directory; each shows live progress.
- Any file size streams with **constant memory and a single pass** (no temp-file staging) — a 20 GB file uploads on a 2 GB-RAM phone.
- An interrupted upload (Wi-Fi drop, screen-off doze) **resumes** without re-sending completed bytes and never leaves a corrupt file under its real name.
- Uploads are **off by default**, require auth, and are CSRF-safe.
- Pure logic (sanitizer, offset math, collision policy, checksum) is JVM-unit-tested; a desktop browser passes a manual large-file + mid-stream-disconnect check.

## 2. Decisions (baked)
- **Primary transport:** raw streaming `PUT` (one file = one body, straight to SAF). No multipart on the fast path.
- **Resumable transport:** [tus.io](https://tus.io) semantics (`POST`/`HEAD`/`PATCH`) for large files — adopt the open standard + `tus-js-client`, do **not** hand-roll a resume protocol.
- **Fallback:** plain `<form enctype=multipart/form-data>` for JS-off (progressive enhancement only).
- **Integrity:** CRC32C computed inline during the copy (transport-corruption detection on a LAN — ~10× cheaper than SHA-256, hardware-accelerated, `java.util.zip.CRC32C`, API 29+). Not cryptographic.
- **Atomicity:** write to `<name>.part`, fsync, then `renameDocument` to the final name. Rename is the only moment the file becomes visible.
- **Collision policy:** auto-suffix `name (1).ext` by default; silent overwrite never.
- **Opt-in:** new `ServerOptions.allowUploads` (default `false`), optional `maxUploadBytes`.
- **Non-goals:** intra-file parallel chunking for speed; `parseBody` temp staging; SHA-256; transcoding; cross-device sync.

## 3. Architecture

```
Browser (drag-drop / picker / webkitdirectory)
  │  small / many files        large files
  ▼                            ▼
PUT /api/upload/<dir>/<name>   POST /api/upload  (create)   ← tus
  │  raw body                  HEAD /api/upload/<id>  (resume offset)
  │                            PATCH /api/upload/<id> (append chunk)
  ▼
HttpServer.dispatch  ── auth (checkAuth) + CSRF + Origin + allowUploads gate
  │
  ├─ resolveFast(dir) → parent docId
  ├─ createDocument(parent, mime, "<name>.part") → docUri
  ├─ openOutputStream(docUri) → FileChannel
  ├─ single-pass streaming copy (256 KB buf, bounded by Content-Length, inline CRC32C)
  ├─ fsync
  └─ renameDocument(.part → final, collision-suffixed)   ← atomic visibility flip
```

## 4. Security (mutating endpoint — higher bar than reads)

| Threat | Mitigation |
|---|---|
| Unauthenticated write | Reuse `checkAuth`. If no password is set, uploads require `Origin` match **+** CSRF token. |
| **CSRF** (cookie auto-sent by browser) | Require `Origin`/`Referer` == server origin **and** a per-session CSRF token echoed from the page into `X-Droidserve-CSRF`. Basic-auth-header requests are intrinsically CSRF-immune. |
| Path traversal / crafted filename | Sanitize to one segment: reject `/ \ ..`, control chars; NFC-normalize; cap 255; strip trailing dots/spaces. Reuse existing per-segment guard (`HttpServer.kt:267`). |
| Storage exhaustion (DoS) | Pre-flight `StatFs` free-space vs declared `Upload-Length`; `maxUploadBytes` cap; reject early `507`. |
| Overwrite / data loss | Auto-suffix; explicit overwrite only via flag. |
| Orphaned partials | `.part` GC on server start + periodic sweep. |

## 5. Data path — performance core

**Do NOT call `session.parseBody(files)`** — it buffers the whole body to a temp file first (double I/O, temp-storage blowup). Route PUT/PATCH before any body parsing and stream `session.inputStream` directly, **reading exactly `Content-Length` bytes** (NanoHTTPD's input stream is shared/pre-buffered — bound the read, never read to EOF).

```
buf = ByteArray(256 KB)        // sweet spot for SAF/FUSE streams; benchmark 64KB..1MB
remaining = contentLength; crc = CRC32C()
while remaining > 0:
    n = in.read(buf, 0, min(buf.size, remaining))
    if n < 0: fail (truncated)
    out.write(buf, 0, n); crc.update(buf, 0, n)
    remaining -= n; report progress
fsync(pfd)
```
- 256 KB buffer, one pass, O(1) memory — streams any size.
- CRC32C folded into the copy (bytes already in cache → effectively free); compared against `X-Upload-Checksum` when sent.
- **No intra-file parallelism:** on a LAN one stream hits the Wi-Fi ceiling; parallelism belongs at the **file level** (client worker pool of 3–4), never within a file.

## 6. Resumable append (tus)

SAF append mode (`"wa"`) is unreliable across providers — use **positioned writes** instead:
```
pfd  = openFileDescriptor(partUri, "rw")
chan = FileOutputStream(pfd.fileDescriptor).channel
chan.position(uploadOffset)    // resume point from PATCH Upload-Offset
... streaming copy into chan ...
```
- `HEAD` returns the `.part` length as `Upload-Offset` — resume point is just file length; no server-side offset bookkeeping to corrupt.
- `PATCH Upload-Offset` must equal current length; mismatch → `409` (client re-HEADs, realigns).
- Single-writer lock per upload id.

## 7. Atomicity & completion
1. Bytes land in `<name>.part`.
2. Verify final length == declared, and checksum if provided; mismatch → delete + `422`.
3. `renameDocument(.part → finalName)`, resolving collisions here. A crash before the rename leaves only a reapable `.part`.
4. Orphan GC: sweep stale `.part` files on server start and on a periodic timer (reuse foreground-service lifecycle).

## 8. Concurrency & lifecycle
- NanoHTTPD is multi-threaded per connection; per-file write lock prevents overlapping writers.
- Hold the existing CPU/Wi-Fi **WakeLock** during uploads so transfers survive screen-off (same mechanism downloads use).
- Mark active transfers so the inactivity auto-stop waits for them (mirror the `incrementRequests` vs. long-poll distinction already in the code).
- Client worker pool: 3–4 concurrent file uploads (diminishing returns beyond that on one radio).

## 9. Frontend (progressive enhancement, no framework)
- **Base:** `<form method=post enctype=multipart/form-data>` — works JS-off.
- **Enhanced:** intercept → XHR/`fetch` with the `File`/`Blob` as raw PUT body; `xhr.upload.onprogress` per-file bars; drag-drop zone; multi-select; `Blob.slice()` feeds tus chunks; folder upload via `webkitdirectory` (relative path in URL; server `createDocument`s intermediate dirs).
- Queue UI: pending / uploading / done / failed-with-retry; resume re-HEADs and continues.
- CSRF token embedded in the page, sent on every mutating request.

## 10. Config surface
`ServerOptions`: `allowUploads: Boolean = false`, `maxUploadBytes: Long? = null`, `overwritePolicy ∈ {SUFFIX, OVERWRITE, REJECT} = SUFFIX`. Wire through `Intent` extras / persisted prefs exactly like `password` (`EXTRA_*` / `KEY_*`). Toggle (+ optional cap) in `MainActivity`. When off: routes 404 and the UI hides the upload affordance.

## 11. Observability & testing
- `ServerLog` already records every request; extend upload responses with bytes + throughput and surface recent uploads in the UI.
- **Tests** (match `*Test.kt` / `ClientIntegrationTest` style): filename sanitizer (traversal, Unicode, length, reserved names); offset/resume math; truncated-body + checksum-mismatch; collision suffixing; property/fuzz test on the multipart fallback parser; large-file constant-memory assertion; mid-stream disconnect integration.

## 12. Phased delivery

| Phase | Scope | Value |
|---|---|---|
| **1 — MVP** | `allowUploads` flag; Tier A raw PUT; `.part`→rename atomicity; sanitizer; auth+CSRF+Origin; free-space check; drag-drop + progress | Usable single/multi-file upload |
| **2 — Reliability** | tus resumable; orphan GC; retry/resume UI; inline CRC32C | Survives Wi-Fi drops / doze |
| **3 — Polish** | Folder upload; overwrite-policy UI; throughput metrics; multipart no-JS fallback | Feature-complete |

## 13. Open questions
- Default `maxUploadBytes` — unbounded, or a sane cap surfaced in UI?
- Expose uploads in the native/TV clients, or web-only for v1? (Design assumes web-only.)
- Threshold for Tier A → Tier B switch (draft: 256 MB).
