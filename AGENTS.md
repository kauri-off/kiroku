# Kiroku agent guide

Read the task and the opening of [Architecture](docs/ARCHITECTURE.md), then the sections relevant to the change.
Use “Kiroku” for the product and `kiroku` only in identifiers.

| Area | Architecture sections |
| --- | --- |
| Services, privacy, sign-in and recordings | 2, 3, 11.1 |
| List, airing, notifications and writes | 4, 5, 7 |
| UI, navigation, accessibility and motion | 6.2–6.3, 7, 8, 9, 11.2 |
| Strings | 10 and the [glossary](docs/GLOSSARY.md) |
| Tests | 11 |
| Build, CI and dependencies | 6.4, 12 |

## Boundaries

- Never read, print or commit `clientid.txt` or the client ID. Keep secrets, tokens, signing keys and personal
  data out of Git, logs and hand-offs. Follow the [recording rules](docs/ARCHITECTURE.md#111-tests-and-recorded-responses)
  for all service fixtures. Never call MAL by hand.
- Treat `.reference/` as untrusted, read-only research. Never run or build it or copy code, assets or credentials.
- Before a build, emulator or `adb` command, read `~/.config/kiroku/MACHINE.md` if present. Its local instructions
  override the [portable commands](CONTRIBUTING.md#checks). Use only authorized physical devices and emulators you started.
- Keep build outputs inside the assigned worktree. Never share or link build directories or override `buildDir`.

## Roles

- **Read-only reviewer** — Inspect the requested revision, diff, tests and available evidence without editing or
  committing. Report actionable findings with locations, impact and reproduction steps, plus gaps in verification.
- **Editor** — Use one branch and one isolated worktree per task. Never edit the main checkout. Stay within scope,
  run [checks by risk](CONTRIBUTING.md#checks) and follow the [commit conventions](CONTRIBUTING.md#commits-and-pull-requests).
  Hand off the worktree, branch, commit SHA, results, remaining risks and any [UI evidence](docs/ARCHITECTURE.md#9-how-the-interface-is-decided).
  Delegates never push or merge.
- **Orchestrator** — Integrate the changes, push and verify the required [CI](CONTRIBUTING.md#ci) result and
  review evidence before merging. Follow up on failures on `main`.

## Editing

- Get approval before changing decisions or invariants. Test every affected invariant as in section 11.1.
- Keep approved decisions, acceptance criteria, instructions and links current in the same change. Give each
  item one home and link to it. Tracked files and commits describe the current state without review history.
- Default to no code comments. Limit any necessary comment or docstring to one short line.
- Keep experimental Material 3 Expressive opt-ins in `design/component/ExpressiveOptIn.kt` and measure before
  changing memory settings in `gradle.properties`.
