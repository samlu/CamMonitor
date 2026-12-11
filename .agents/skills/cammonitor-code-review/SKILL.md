---
name: cammonitor-code-review
description: >-
  Executes CamMonitor's complete, step-by-step code review checklist from AGENTS.md
  covering Concurrency & Lifecycle races, Security & Protocol v2, Platform/TargetSDK &
  Browser compatibility, Camera/WebRTC/Power architecture, i18n/Config/Docs parity, and
  automated test & R8 release verification. Use whenever the user asks to "do a code
  review according to AGENTS.md's complete code review checklist", runs a full/PR/release
  code review, or audits CamMonitor changes.
---

# CamMonitor Complete Code Review Skill

This skill enforces a **strict, phased, step-by-step code review** for CamMonitor (Android + Web Viewer) so no checklist item is skipped, blurred together, or forgotten.

## Non-Negotiable Operating Rules

1. **Read-Only Audit First**:
   - Do **NOT** modify production code while reviewing unless the user explicitly asked to review *and* fix in one pass.
   - Output all findings to `code_review/CodeReview_<YYYYMMDD>.md` (or increment suffix `_2` if a report already exists for that date).
   - **NEVER** run `git commit` or `git push`.
2. **Strict One-Phase-At-A-Time Execution**:
   - Before inspecting any code, register all **7 phases** using `update_steps`.
   - Work through **ONE phase at a time** in exact order (`Phase 0` → `Phase 1` → `Phase 2` → `Phase 3` → `Phase 4` → `Phase 5` → `Phase 6`).
   - Do **NOT** mix domains (e.g., do not audit Security while still inside Concurrency).
   - After finishing each phase:
     1. Append that phase's completed table and findings directly into `code_review/CodeReview_<YYYYMMDD>.md` so progress is persisted on disk and never lost to context pressure.
     2. Mark that phase `done` and the next phase `in_progress` in `update_steps`.
     3. Give the user a 1–2 sentence progress update (phase result + what comes next).
3. **Zero Silent Skips**:
   - Every checklist ID (`C1`–`C7`, `S1`–`S9`, `P1`–`P6`, `I1`–`I5`, `T1`–`T5` — **32 checks total**) MUST appear in the report with an explicit status:
     - `PASS`: Verified directly in current code/test output with `file:line` or command evidence.
     - `FAIL`: Concrete defect found — requires severity (`P0`–`P3`), exact `file:line`, failure timeline/repro, and concrete code fix.
     - `WARN`: Latent risk, missing test, or non-blocking fragility with `file:line`.
     - `N/A`: Strictly out of scope for a scoped diff review (must state why).
   - Never report a check as `PASS` without actually reading the relevant file(s) or running the relevant command.
4. **Optional Subagent Isolation (for Full-Repo or Large Diff Audits)**:
   - When reviewing the entire repository or >15 changed files, you may delegate individual read-only phases (`Phase 1`, `Phase 2`, `Phase 3`) to separate `research` subagents so each phase gets a clean context window — but you MUST still verify every cited `file:line` before writing the consolidated report.

---

## Step-by-Step Phase Workflow

Read the full itemized checklist in [references/checklist.md](./references/checklist.md) before starting `Phase 1`.

### Phase 0 — Scope, Spec Baseline & Automated Precheck
1. Read `Specification.md` (relevant sections or full TOC/constraints) and `AGENTS.md`.
2. Determine review scope:
   - If the user specified files, a PR, or "recent changes": inspect `git status --short` and `git diff --stat`.
   - If the user requested a full repository review: map both `app/` (Android) and `docs/viewer/` (Web Viewer).
3. Run the mechanical red-flag scanner script:
   ```powershell
   powershell -ExecutionPolicy Bypass -File .agents\skills\cammonitor-code-review\scripts\precheck.ps1
   ```
4. Initialize `code_review/CodeReview_<YYYYMMDD>.md` with the Scope, Changed Files Inventory, and Precheck Scan Summary.

### Phase 1 — Concurrency, Lifecycle & State Machine (`C1`–`C7`)
- Audit **only** `C1`–`C7` from [references/checklist.md](./references/checklist.md#phase-1-concurrency-lifecycle--state-machine-c1c7).
- **Mandatory**: Explicitly trace the 3 adversarial timing scenarios in `C6` step-by-step (`Cam A → Back mid-connect → Cam B in <200ms`, `rapid retry / double-tap / network drop`, `background/recreate while CameraMonitorService.isRunning`).
- Write Phase 1 table + findings to the report file. Mark Phase 1 `done`.

### Phase 2 — Security, Cryptography & Protocol v2 (`S1`–`S9`)
- Audit **only** `S1`–`S9` from [references/checklist.md](./references/checklist.md#phase-2-security-cryptography--protocol-v2-s1s9).
- Cross-check both Android (`CryptoUtils`, `ProtocolV2`, `SecurityRepository`, `SignalingClient`, `RateLimiter`, `AndroidManifest.xml`, `proguard-rules.pro`) and Web Viewer (`crypto.js`, `storage.js`, `signaling.js`, `pairing.js`, `index.html`).
- Write Phase 2 table + findings to the report file. Mark Phase 2 `done`.

### Phase 3 — Platform, TargetSDK, Browser & Media/Power (`P1`–`P6`)
- Audit **only** `P1`–`P6` from [references/checklist.md](./references/checklist.md#phase-3-platform-targetsdk-browser--mediapower-p1p6).
- Explicitly verify Android `targetSdk` (API 37 `ACCESS_LOCAL_NETWORK` under `Nearby devices` / `鄰近裝置`), Chrome LNA, iOS Safari PWA, OLED Black Screen wake-lock (`Gotcha #1`), dynamic `WifiLock` (`Gotcha #2`), and CameraX/WebRTC transceiver invariants.
- Write Phase 3 table + findings to the report file. Mark Phase 3 `done`.

### Phase 4 — i18n, Config Parity & Documentation Sync (`I1`–`I5`)
- Audit **only** `I1`–`I5` from [references/checklist.md](./references/checklist.md#phase-4-i18n-config-parity--documentation-sync-i1i5).
- Verify all 4 Android `strings.xml` files, Web Viewer `i18n.js`, `cammonitor.config.json` parity, `Specification.md`, and `README.md` / `README_TW.md` / `README_JA.md`.
- Write Phase 4 table + findings to the report file. Mark Phase 4 `done`.

### Phase 5 — Automated Tests, R8 Release Build & Coverage Audit (`T1`–`T5`)
- Execute all required verification commands from [references/checklist.md](./references/checklist.md#phase-5-automated-tests-r8-release-build--coverage-audit-t1t5):
  - `node scripts/sync-web-config.mjs --check`
  - `node --test docs/viewer/test/*.test.js`
  - `.\gradlew.bat testDebugUnitTest`
  - `.\gradlew.bat assembleRelease` (for release/full reviews or whenever ProGuard/manifest/dependencies changed)
- Check `T4` regression test gaps for every new/modified code path.
- Write Phase 5 table + exact pass/fail counts to the report file. Mark Phase 5 `done`.

### Phase 6 — Consolidated Verdict & Action Plan
- Add the **Executive Summary**, **Severity-Ranked Findings List** (`P0` → `P1` → `P2` → `P3`), and **Recommended Fix Order** at the top of `code_review/CodeReview_<YYYYMMDD>.md`.
- Mark all phases `done` in `update_steps`.
- Present a concise summary to the user with a clickable link to the report and ask whether they want you to proceed with fixing the findings.
