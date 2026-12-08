# A.L.F.R.E.D. App for Android
![Kotlin](https://img.shields.io/badge/-Kotlin-7F52FF?style=flat&logo=kotlin&logoColor=white)
![Gradle](https://img.shields.io/badge/-Gradle-02303A?style=flat&logo=gradle&logoColor=white)

## Development Setup

To easily interact with the OpenRouter API during development without manually typing the API key in the app:
1. Create or open the `local.properties` file in the root directory.
2. Add your OpenRouter API key:
   ```properties
   OPENROUTER_API_KEY=sk-or-v1-your-key-here
   ```
This key will be bundled directly into your debug builds.

For building and installing a debug APK directly on a wirelessly connected
Android phone, see [Wireless APK Deployment](docs/developer-setup-notes.md#4-wireless-apk-deployment).

## Chat Models

The shipped remote chat choices are GLM 5.3 Flash (`z-ai/glm-5.3-flash`, default), GPT-6 Luna (`openai/gpt-6-luna`), and DeepSeek V4.1 Flash (`deepseek/deepseek-v4.1-flash`). GLM 5.3 Flash requests include GPT-6 Luna and DeepSeek V4.1 Flash as ordered fallbacks, GPT-6 Luna requests include DeepSeek V4.1 Flash as the fallback, and selecting DeepSeek V4.1 Flash directly does not add a fallback.

Existing saved GPT-6 Luna and DeepSeek V4.1 Flash preferences are preserved. Saved GPT-5.6 Luna selections migrate to GPT-6 Luna, DeepSeek V4 Flash selections migrate to V4.1 Flash, and retired Gemma, Qwen, free-router, and Ternary Bonsai choices migrate to GLM 5.3 Flash. Custom API model IDs remain supported.

## Chat History Storage

On first launch, Alfred asks the user to choose a parent folder for chat history. The app creates a fixed `Alfred/` subfolder inside that location and stores chat data there so users can inspect or back up their histories directly.

The storage layout is:

- `Alfred/workspaces/<uuid>-<initial-slug>/workspace.jsonl` stores workspace creation, renaming and deletion events.
- `Alfred/workspaces/<uuid>-<initial-slug>/conversation-<uuid>.jsonl` stores each chat's creation, messages, title and delete/restore events.
- A local Room database is a disposable read-model cache; JSONL files remain authoritative. Root-bound summaries survive reopen, while individual chat messages load on demand. Legacy metadata and workspace folders migrate when opened.

Workspace folder names are stable after creation. Renaming appends an event without renaming the folder. Turn saves fold and index only the affected conversation, including tool and reasoning metadata. Dirty-cache markers force authoritative recovery after interrupted writes; clean state is published only after indexing and required selections succeed. Writes through another store in the same process invalidate warm snapshots for the same resolved root. Background reconciliation refreshes externally edited history after initialization without holding the foreground writer lock during conversation reads; an explicit index rebuild also remains available.

New Chat immediately clears visible history and blocks input until the real conversation is persisted and loaded. It preserves previous chat files and reuses an already empty committed chat. Navigation is serialized so selected IDs, visible messages and prompt history commit together; failed reversible navigation restores the previous context.

Selecting a replacement history root cancels old work before adopting its storage and repository. Re-selecting the same resolved root preserves the active chat. Provider setup runs off the UI thread; unavailable folders use the existing folder-selection recovery dialog.

Tool-call and tool-result traces retain their original payloads during streaming and after reopening a saved conversation. “Copy full payload” copies that exact raw text whether the trace is collapsed or expanded; the 1,200-character collapsed display is only a visual preview. Existing history needs no migration, but payloads already cropped in the stored record cannot be reconstructed.

Remote tool-enabled chats can ask one structured clarification at a time through `ask_user`. Alfred suspends that same run and shows an inline panel above the composer. The user selects one offered choice or enters custom text, then submits explicitly. Cancel question records that no answer was supplied and lets Alfred continue; Stop cancels the run. Rotation and leaving Home retain the live question and draft in memory, but process death ends the run. Completed questions and exact structured answers remain in the ordinary tool trace. Hidden clarification and loop-limit panels stay out of a reciprocal vertical chain so the message list keeps the space above the composer. Local Gemma remains text-only.

## Agent Skills

Alfred implements the [agentskills.io](https://agentskills.io/specification) format under the user-selected storage location. Add each skill under `Alfred/skills/<skill-name>/SKILL.md`:

```text
Alfred/
  skills/
    meeting-prep/
      SKILL.md
      references/
        checklist.md
      assets/
        agenda.json
      scripts/
        extract.py
```

Each `SKILL.md` starts with YAML frontmatter containing required `name` (1–64 lowercase Unicode letters, digits, and single hyphens matching its folder) and `description` (1–1024 chars), plus optional `license`, `compatibility` (1–500 chars), `metadata` (string-to-string map), and `allowed-tools` fields. Discovery follows the agentskills.io client guide: Alfred loads only `<available_skills>` catalog metadata into the prompt, recovers common malformed YAML (such as unquoted colons) and minor name mismatches leniently when reading external skills, and skips entries with missing descriptions or `disable-model-invocation: true`. Activating a skill returns `<skill_content>` with a `<skill_resources>` listing so bundled text files in `references/`, `assets/`, and `scripts/` load on demand without eager reading. Skill files are rescanned at the start of every chat turn (and after mid-turn skill mutations), so external edits apply without restarting the app.

Chats can also manage skills through Alfred tools with strict spec validation: create (`CreateSkillTool`), update (`UpdateSkillTool`), or rename (`RenameSkillTool`) a skill, and write, move, or delete UTF-8 text resource files inside a skill directory (scripts must live under `scripts/`, not at the skill root). Renaming preserves bundled files and updates only the top-level `name` frontmatter in `SKILL.md`. Script execution, binary assets, remote downloads, and paths outside the skill directory are not supported.

## LLM Evals

LLM evals run as a separate verification lane in the `:evals` module, not as unit tests.

If you have `just` installed, you can run them using the `just` recipes (which dynamically pick up your environment's `JAVA_HOME`).

### Run smoke evals (fast)

```powershell
$env:OPENROUTER_API_KEY = 'sk-or-v1-your-key-here'
just eval-smoke
```
*Or manually:*
```powershell
$env:OPENROUTER_API_KEY = 'sk-or-v1-your-key-here'
.\gradlew evalSmoke
```

### Run full evals (slow/expensive)

```powershell
$env:OPENROUTER_API_KEY = 'sk-or-v1-your-key-here'
just eval-full
```
*Or manually:*
```powershell
$env:OPENROUTER_API_KEY = 'sk-or-v1-your-key-here'
.\gradlew evalFull
```

### Run full evals with LLM judge (DeepSeek)

```powershell
$env:OPENROUTER_API_KEY = 'sk-or-v1-your-key-here'
$env:EVAL_JUDGE_ENABLED = 'true'
$env:EVAL_JUDGE_MODEL = 'deepseek/deepseek-v3.2'
just eval-full
```
*Or manually:*
```powershell
$env:OPENROUTER_API_KEY = 'sk-or-v1-your-key-here'
$env:EVAL_JUDGE_ENABLED = 'true'
$env:EVAL_JUDGE_MODEL = 'deepseek/deepseek-v3.2'
.\gradlew evalFull
```

Judge mode is reference-free and enabled for `full` suite only by default when `EVAL_JUDGE_ENABLED=true`.

### Strict mode (non-zero exit on regressions)

```powershell
.\gradlew evalSmokeStrict
.\gradlew evalFullStrict
```

### Output artifacts

Each run writes artifacts to `evals/reports/<suite>-<timestamp>/`:

- `results.json`: machine-readable case results and score
- `summary.md`: human-readable summary
- `traces/<case-id>.json`: per-case traces, tool calls, and failures

If `OPENROUTER_API_KEY` is missing, evals are skipped by default and recorded as skipped in reports. Strict tasks fail in that case.
When judge mode is enabled, strict tasks also fail if average judge score is below `EVAL_JUDGE_MIN_AVG_SCORE` (default `3.5`).
