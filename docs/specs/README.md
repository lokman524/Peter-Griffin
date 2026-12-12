# Specs

Every non-trivial feature gets a folder here: `docs/specs/<kebab-case-feature>/`.

| File | Owner | Question |
|---|---|---|
| `spec.md` | planner | What are we building, and how do we know it works? |
| `design.md` | planner | How will it work? |
| `tasks.md` | planner | What do we do, in what order? |
| `progress.md` | orchestrator | Where are we now? |
| `review.md` | reviewer | What is wrong with the diff? |
| `verify.md` | verifier | Does it meet the acceptance criteria? |

Every file starts with:

```yaml
---
status: draft | approved | in_progress | done
owner: planner | implementer | reviewer | verifier
depends_on: []
---
```

## Flow

`/feature <brief>` → spec (gate) → design (gate) → tasks (gate) → implement one
task at a time → review (max 2 rounds) → verify → human deploys.

## Fast lane

For a one- or two-file change, skip this folder entirely and use `/quick`.
Create artifacts only when the work touches more than one layer, or when the
decision itself needs to be reviewed.

## Templates

Copy `_template/` to start a feature, or let the planner write the files.
