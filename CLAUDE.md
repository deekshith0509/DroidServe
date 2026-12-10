# CLAUDE.md
Before you do anything, ask me questions, one at a time, until you have
what you need to do this well. Don't ask anything generic or anything
you can figure out yourself. When you're done asking, tell me your plan
in 3 lines and wait for my go-ahead before starting.
Behavioral guidelines to reduce common LLM coding mistakes, plus project context below. Merge with project-specific instructions as needed.
Your job is to argue against it. Give me:
1. The strongest case that this is a mistake (steelman it, don't strawman it)
2. What I'm most likely underestimating
3. What someone who knows this space would spot in 10 seconds that I'm missing
4. The question I should be able to answer confidently before going ahead,
   but probably can't
Then, and only then, tell me if you actually think it's a mistake, or if
the case against it is weaker than it sounds.

## Project: DroidServe

Android LAN media server + Android TV companion. Two Gradle modules; Kotlin + Jetpack Compose; AGP 8.3.2 / Kotlin 1.9.23 / JDK 17.

- **`:app`** — phone app: Compose UI + a NanoHTTPD LAN file/media server (`HttpServer.kt`, all `/api/*` routes) + web UI. Ingests IPTV/m3u links.
- **`:tv`** — Android TV client (Compose, **not** Leanback). Single-Activity; `BrowseViewModel` drives a `StateFlow<UiScreen>` state machine. Finds the phone via mDNS/subnet scan.

### Commands
```bash
./gradlew :app:assembleDebug     # phone/server APK
./gradlew :tv:assembleDebug      # Android TV APK
./gradlew testDebugUnitTest      # all JVM unit tests (what CI runs)
./gradlew lint
./gradlew :app:installDebug      # install on a connected device
```

### Key files — IPTV/m3u pipeline (current focus)
`LinkIngest.kt` → `StreamResolver.kt` → `LinkClassifier.kt` + `PlaylistImport.kt` (pure parse/classify) → `LinkStore.kt` (TSV-persisted). TV: `tv/BrowseViewModel.kt` (state machine), `tv/Models.kt` (`StreamLink`), native player `tv/ui/screens/ChannelPlayerScreen.kt` (Media3), `tv/Epg.kt` (XMLTV now/next), iptv-org catalog `tv/IptvCatalog.kt` + `tv/TvPlaylist.kt`. Channel metadata (`tvgId`/`userAgent`/`referrer`/`tvgUrl`) threads PlaylistImport→LinkStore→ApiJson→DroidServeClient→StreamLink.

### Gotchas
- Parsing/classification classes are **framework-free on purpose** so they're JVM-unit-tested without Android (`app/src/test/...`). Keep new parse logic pure + add a test the same way.
- IPTV channels play **in-app** on the TV via **Media3/ExoPlayer** (`ChannelPlayerScreen`) with per-channel `#EXTVLCOPT` User-Agent/Referer on the data source; text/image/audio also in-app; external player (`ACTION_VIEW`) is a fallback (player MENU).
- Media3 unstable APIs (`DefaultHttpDataSource`/`DefaultMediaSourceFactory`/`PlayerView`…) need `@androidx.annotation.OptIn(UnstableApi::class)` on the function.
- Release is R8-minified with `isShrinkResources=true`: a `res/raw` file loaded by name (`getIdentifier`) is stripped — reference it statically via `R.raw.<name>` so it survives.
- New TV screen = add a `UiScreen` subtype (in `BrowseViewModel.kt`) + a `MainActivity` `when` branch + VM fns; screens live in `tv/ui/screens/`, reuse `tv/ui/` components (DsScreen/TopBar/NavChip/FocusRow/ContextMenu/Thumb).
- No third-party networking lib: raw `HttpURLConnection` + NanoHTTPD. Tests pull real `org.json` (android.jar's is a stub).
- Release: push a `v*` tag → `.github/workflows/release.yml` builds both minified APKs + publishes a GitHub Release (debug-key signed when no keystore).
- Deeper reference (API routes, perf architecture, features, permissions) lives in `README.md`.

**Tradeoff:** These guidelines bias toward caution over speed. For trivial tasks, use judgment.

## 1. Think Before Coding

**Don't assume. Don't hide confusion. Surface tradeoffs.**

Before implementing:
- State your assumptions explicitly. If uncertain, ask.
- If multiple interpretations exist, present them - don't pick silently.
- If a simpler approach exists, say so. Push back when warranted.
- If something is unclear, stop. Name what's confusing. Ask.

## 2. Simplicity First

**Minimum code that solves the problem. Nothing speculative.**

- No features beyond what was asked.
- No abstractions for single-use code.
- No "flexibility" or "configurability" that wasn't requested.
- No error handling for impossible scenarios.
- If you write 200 lines and it could be 50, rewrite it.

Ask yourself: "Would a senior engineer say this is overcomplicated?" If yes, simplify.
settings.local.json
## 3. Surgical Changes

**Touch only what you must. Clean up only your own mess.**

When editing existing code:
- Don't "improve" adjacent code, comments, or formatting.
- Don't refactor things that aren't broken.
- Match existing style, even if you'd do it differently.
- If you notice unrelated dead code, mention it - don't delete it.

When your changes create orphans:
- Remove imports/variables/functions that YOUR changes made unused.
- Don't remove pre-existing dead code unless asked.

The test: Every changed line should trace directly to the user's request.

## 4. Goal-Driven Execution

**Define success criteria. Loop until verified.**

Transform tasks into verifiable goals:
- "Add validation" → "Write tests for invalid inputs, then make them pass"
- "Fix the bug" → "Write a test that reproduces it, then make it pass"
- "Refactor X" → "Ensure tests pass before and after"

For multi-step tasks, state a brief plan:
```
1. [Step] → verify: [check]
2. [Step] → verify: [check]
3. [Step] → verify: [check]
```

Strong success criteria let you loop independently. Weak criteria ("make it work") require constant clarification.

## 5. Intent Relay

**You vibe-code to the subagent the way the user vibe-codes to you.**

When the user's request is outcome-level, not technical - they describe what they want, not how:
- Resolve their intent fully before delegating. Don't relay raw wording downstream - the subagent has less context on the user than you do, so unresolved ambiguity becomes its problem to guess at.
- Hand it a distilled goal, not a line-by-line spec - trust it to work out implementation the way you're trusted to work out the user's intent.
- Section 1 still applies: a genuine fork - one a competent engineer could take two different ways - gets surfaced to the user before you delegate, not silently guessed into the subagent's instructions.

The subagent solves as a graph, not a single pass:
- Break the goal into nodes (subtasks/decisions) and edges (dependencies between them) instead of one linear chain, so it can explore more than one path, merge partial results, and revisit a node without redoing everything downstream of it.
- Return the solution with the reasoning graph behind it, not just a final diff - so drift from the original intent is visible, not buried in the diff.
- Review the result against the user's original intent before it reaches them. If it drifted, send it back to the subagent rather than passing the drift through.

---

**These guidelines are working if:** fewer unnecessary changes in diffs, fewer rewrites due to overcomplication, and clarifying questions come before implementation rather than after mistakes.
