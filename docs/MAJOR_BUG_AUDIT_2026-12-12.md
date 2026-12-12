# Major bug audit, 2026-12-12

## Scope and severity rule

Reviewed the phone/server and TV modules, HTTP routes, upload publication, playlist ingestion and persistence, discovery/navigation, native playback and resolution, service lifecycle, Android configuration, and both GitHub workflows. Changes are limited to confirmed security, data-loss, crash, and broken-core-workflow defects. About five findings per pipeline was a target, not a quota. Minor cleanup, speculative tuning, and transient listing improvements were excluded.

## HTTP serving and browser security

| Defect and concrete trigger | Fix | Regression evidence |
| --- | --- | --- |
| A foreign web origin could read an open LAN server's UI/API, including its upload CSRF token, because CORS allowed `*`. Protected servers also reflected arbitrary origins. | Only same-origin browser requests receive an allow-origin response. Native no-origin clients retain compatibility. | `HttpServerRouteTest.crossOriginCannotReadOpenServerApi` |
| Cross-site browser GET requests could clear saved links or issue cast/remote commands, bypassing the upload-only CSRF guard. | Reject known cross-site Origin/Referer and Fetch Metadata on legacy mutating routes. | `crossSiteClearCannotDeleteSavedLinks`, `crossSiteWithoutRefererCannotDeleteSavedLinks` |
| Any Authorization header bypassed upload CSRF on an open server, or with an authenticated cookie even when Basic authentication was invalid. Cached browser Basic credentials also require origin checks. | Authenticate Basic credentials independently and reject known cross-site browser writes before exemptions. | `arbitraryAuthorizationDoesNotBypassUploadCsrfOnOpenServer`, `invalidAuthorizationDoesNotBypassCsrfWithValidCookie`, `cachedBasicCredentialsDoNotAuthorizeCrossSiteBrowserWrites`, native-write compatibility test |
| Shared HTML/SVG could run scripts with the server origin and access session tokens or mutate files. | Sandbox untrusted active file responses, including HEAD/304/ranges. | `HttpServerStorageTest.sharedHtmlAndSvgAreSandboxedAgainstSameOriginScriptExecution` |
| A stale If-Range validator still returned partial new-file bytes, corrupting resumed downloads. | Ignore Range when If-Range does not validate the current representation. | `staleIfRangeReturnsFullOriginalRatherThanPartialBytes` |
| Cloud/pipe-backed documents with unknown size were returned with a zero-byte body. | Stream unknown-length documents with chunked responses instead of a false zero Content-Length. | `unknownLengthCloudDocumentStreamsAllBytes` |

## SAF upload integrity

| Defect and concrete trigger | Fix | Regression evidence |
| --- | --- | --- |
| Upload OVERWRITE to an existing directory recursively deleted that directory and its children. | Reject directory victims. | `overwriteCannotRecursivelyDeleteDirectory` |
| OVERWRITE deleted original bytes before publishing the new document. A provider rename failure lost the original. | Backup-rename the original, publish, then delete backup only after success. Roll back on failure. | `failedPublishPreservesOriginalBytesAndName` |
| Filtered/stale/failed browsing queries were used as authoritative collision checks, allowing REJECT to miss hidden or scratch files and treating an unavailable provider as an empty directory. | Query unfiltered fresh metadata for publication, fail closed on unavailable/malformed queries. | `hiddenAndScratchFilesStillReserveCollisionNames`, `failedDirectoryQueryDoesNotAuthorizeOverwrite` |
| Concurrent upload completions selected the same final name before either publication became visible. SAF permits duplicate names. | Serialize name selection and publication across transports. | `concurrentRejectUploadsHaveExactlyOneWinner` |

Four justified major findings are retained. Ordinary delete/rename listing-cache fixes were removed as insufficiently major for this request.

## Phone playlist ingestion and persistence

| Defect and concrete trigger | Fix | Regression evidence |
| --- | --- | --- |
| Text/plain or octet-stream IPTV lists failed to expand into channels. | Sniff playlists, preserving binary passthrough with a small prefix check. | `LinkPipelineRegressionTest.textPlainAndOctetStreamPlaylistsExpand`, binary passthrough test |
| Relative channel URLs were discarded before normalization. BOM-prefixed playlists failed sniffing. | Normalize before filtering and recognize BOM/relative collection input. | `relativeAndBomPlaylistChannelsExpandAndPreserveHeaders`, classifier test |
| Redirected playlists/watch pages resolved relative streams and metadata against the original URL. Explicit HTTP imports had the same relative-URL loss. | Use final fetched URL and normalize channel/logo/guide/referrer metadata. | `redirectUsesFinalPlaylistAndWatchPageBase`, `HttpServerRouteTest.redirectedImportResolvesRelativeChannelsAndMetadata` |
| Escaped HTML/JSON stream URLs retained entities/escapes or changed signed percent-encoded query bytes. | Decode markup/JavaScript escaping without form-decoding real media URLs. | `escapedSignedMediaUrlsAreDecodedWithoutChangingSignature` |
| Readding an imported channel discarded required User-Agent/Referer and group/EPG metadata, breaking previously playable channels. | Preserve existing channel metadata on deduplication. | `readdingImportedChannelPreservesRequiredPlaybackMetadata` |
| A refresh receiving HTML, empty/unsupported content, or an oversized response removed the saved group before validation. Two separate writes also exposed a transient empty group. | Validate/cap fetches before one atomic group replacement. | `failedRefreshPreservesSavedGroupAndVersion`, mislabeled HTML and oversize tests, `replaceGroupIsOneVersionChangeAndPreservesOtherGroups` |

## TV connection, navigation, and image loading

| Defect and concrete trigger | Fix | Regression evidence |
| --- | --- | --- |
| A late connection/auth result from an old phone or after Back could reconnect or overwrite current navigation. | Single tracked connection job and request-generation checks. | `NavigationPipelineTest` generation invalidation tests and production callsite review |
| Cancelled/superseded folder loads caught cancellation as ordinary failure and could replace the selected folder or reenter after Back. | Propagate cancellation and reject stale completions. | Folder-generation tests and production callsite review |
| Switching phones retained old links/music caches. Old link/cast/remote/EPG producers could update the new session. | Clear connection-specific state, cancel producers, and guard their late results. | `NavigationPipelineTest` old-producer generation test and production callsite review |
| Arbitrary playlist logos were read without a compressed-byte cap, risking TV process OOM before bounded bitmap decoding. | Cap image input, including missing/false Content-Length. | Exact-cap, oversized, and unbounded stream tests in `NavigationPipelineTest` |

Four justified findings are retained. Generation tests exercise the production helper, but do not simulate the full Compose/ViewModel end-user workflow.

## TV resolution and playback

| Defect and concrete trigger | Fix | Regression evidence |
| --- | --- | --- |
| Relative collection channels were filtered out, and redirected sources used the old base. | Normalize before filtering against the final URL. | `tv.StreamResolverTest.redirectedPlaylistResolvesRelativeChannelsAgainstFinalLocation` |
| Extracted media probes configured method/Referer after connecting, throwing or failing required-header probes. | Configure method and headers before connection and preserve them across redirects. Carry page Referer to playback. | `extractedMediaProbeSetsMethodAndRefererBeforeConnecting` |
| Signed HTML/JSON media URLs retained escaping or underwent destructive URL form decoding. | Decode markup/JavaScript escaping without changing signed URL bytes. | HTML signature and JSON escaping tests |
| Resolution cache keyed only by URL returned another channel's identity and playback headers. | Cache using full channel identity/metadata. | `cacheDoesNotReplaceAnotherChannelsIdentityOrHeaders` |
| Brief READY/error flaps reset reconnect attempts indefinitely. | Keep a separate retry budget, reearned only after sustained readiness or explicit reset. | Three `PlaybackRetryBudgetTest` tests |
| Generic-MIME IPTV collections failed to expand and relative guide URLs remained broken. | Sniff generic playlist input and normalize guide URLs. Binary octet-stream input uses a small prefix to avoid buffering movies. | Generic content-type/guide and binary passthrough tests |

Retry-budget wiring is compiled with the actual Media3 screen. Tests do not run a real stream through ExoPlayer on a TV.

## Android lifecycle, compatibility, and release

| Defect and concrete trigger | Fix | Regression evidence |
| --- | --- | --- |
| Duplicate service start deliveries launched competing socket binds. A losing bind could stop the winning service. | Guard repeated starts during binding/running. | `ServerStartLifecycleTest` and configuration/callsite check |
| Android-denied boot/update foreground-service starts escaped the receiver as crashes. | Contain IllegalStateException/SecurityException and preserve restart configuration. | `BootReceiverTest` |
| A tree picker requesting persistent READ+WRITE crashed on read-only/nonpersistent grants. | READ fallback and commit selection only after retained access succeeds. | Three `FolderPermissionTest` tests |
| java.util.Base64 in resolvers was unavailable on supported API21-25 devices. | Enable core-library desugaring in both modules. | Configuration checks, desugar library implementation inspection, APK build validation |
| Phone target35 blocked intentional HTTP IPTV imports because cleartext traffic was not enabled. | Explicitly enable intentional phone HTTP access, as the TV already does. | Manifest/configuration check |
| Manual releases built the selected/default branch instead of the requested version tag, potentially publishing unrelated binaries under that tag. | Validate tag input and check out that explicit tag. | Actual workflow validation shell executed for valid/invalid inputs and checkout configuration check |

The ordinary build workflow was reviewed. No major defect was fabricated to create five findings for a short YAML file.

## Validation and limitations

- The original project test suite passed before changes.
- New tests use real production code, local HTTP requests, and Robolectric where Android APIs are required. Storage tests use a synthetic DocumentsProvider behind real DocumentsContract/HTTP boundaries.
- Standalone fixtures exposed bugs, but were not treated as substitutes for the actual Android Gradle compile. A JDK-only HTTP fixture and a Robolectric legacy-query dispatch issue were repaired after real build feedback.
- Final project suites passed: **176 app tests + 53 TV tests = 229 tests, zero failures**. This includes 28 actual HTTP route tests and eight storage tests through real HTTP/DocumentsContract boundaries with a synthetic provider.
- Six lifecycle/release configuration checks passed, including execution of the actual release input-validation shell. Debug APKs for both modules built successfully.
- Minified release builds are being rechecked with controlled memory after concurrent builds exhausted shared RAM/swap. Earlier release validation reached lint-vital and R8 but was deliberately stopped, not recorded as passing.
- No GitHub release was published. No app was installed over the user's connected device.
- SAF does not offer a general atomic transaction across process death or external writers. Failed restoration retains backup bytes, but cannot guarantee the original name when the provider itself refuses rollback.
- Pre-existing metadata-validator limitations, complete physical-TV playback, OEM background restrictions, and legacy API21-25 execution are not fully covered by JVM tests.
- Pre-existing untracked media/graph/design artifacts are untouched. Concurrent timeout, keep-awake text, alarm scheduling, and audio-lock edits are preserved but excluded from audit commits.
