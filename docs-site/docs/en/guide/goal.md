# Session Goals (Goal)

A "goal" makes the AI **loop autonomously** around a result you specify: it plans, executes and verifies on its own, and at the end of each round judges whether the goal is met, stopping only when complete, blocked, or out of budget. It suits tasks with a clear endpoint that can verify their own progress, such as "make the checkout tests all green" or "bring an endpoint's p95 latency under 120ms".

::: tip Version note
Goals were introduced in 1.13.0.
:::

## Setting a Goal

Type in the input box:

```
/goal Make all unit tests on the current branch pass without changing the public API
```

The AI immediately starts the autonomous loop. Setting a goal is itself an authorization: **while the goal runs, tool calls are approved automatically** (destructive operations such as deleting system/workspace root directories, formatting, or shutdown/restart still prompt once), and **PLAN mode is paused** — because plan mode needs your step-by-step approval, which conflicts with autonomous completion.

A good goal can prove itself:

- State what counts as done and how to verify it, e.g. "`./gradlew test` all green", "the page builds locally".
- Point to the files, logs or references the AI should read.
- Weak goal: "Write docs for this feature"; strong goal: "Produce the Goals docs page covering lifecycle and commands, and make sure the local build passes".

## Viewing and Managing

| Command | Effect |
| --- | --- |
| `/goal <goal>` | Set or overwrite the goal and start immediately |
| `/goal` | View the current goal and status |
| `/goal pause` | Pause the autonomous loop |
| `/goal resume` | Resume the autonomous loop |
| `/goal clear` | Clear the goal |

A goal bar stays visible below the input box showing the status (running / paused / completed / blocked / budget exhausted) with pause, resume and clear buttons, so you do not need to remember commands.

## What Happens While Running

- After each round, the AI judges against the goal and evidence whether it is met; if not and budget remains, it automatically enters the next round without stopping to ask "continue?".
- To intervene midway, just send a message. Your message takes priority over the loop; the goal continues after it is handled.
- When met, the AI marks the goal "completed"; when it hits a blocker needing you (missing credentials, a decision), it marks "blocked" and stops.
- Tapping "Stop" pauses the goal automatically (so it does not resume on your next message); use `/goal resume` to continue.
- Safety valve: if the loop makes no progress for 3 consecutive rounds (no tool calls and no visible output), it is automatically marked "blocked" and stops, avoiding empty token burn.
- Reaching the budget limit stops the loop and marks "budget exhausted"; then `/goal resume` to continue or `/goal clear` to clear.

## Budget Limits

The autonomous loop keeps consuming tokens, so there are two safeguards, adjustable in **Settings → General → Preferences → Goal**:

- **Max continuation rounds**: default 50.
- **Token budget**: default 500,000, counting input + output tokens during the loop.

Hitting either stops the loop with a notice; you get one early warning when over 90% of the budget is used.

## Pro Mode

**Settings → General → Preferences → Goal → Pro mode**, off by default. When on, a running goal never stops on errors (network/timeout, rate limits, server errors, stream breaks, tool failures, loop-thinking interrupts, compaction failures, insufficient balance/quota, etc.); it retries automatically with 5/15/30/60-second backoff (honoring Retry-After for rate limits), keeping full context, until the task completes. Repeated failures switch strategy (change approach, split into smaller steps, tidy context).

It stops only when: the goal is achieved, you manually stop/pause, the max rounds / token budget is reached, or an error retrying cannot fix occurs — invalid API key or login authorization needed — which stops with a clear prompt for you to handle; a plain 403 with no balance evidence first retries with backoff per the retry count (multi-key switches first) and only stops if it is still 403 after retries are exhausted. Insufficient balance/quota no longer stops it: a 403 carrying balance evidence such as `INSUFFICIENT_BALANCE` retries with backoff and continues automatically once balance recovers or quota refreshes. Each automatic retry leaves a line in the conversation (attempt number, delay, latest error), and `/goal` status shows the cumulative retry count.

## Notes

- PLAN mode cannot be used while a goal is running; `/goal pause` or `/goal clear` first if you need to plan.
- Goals are saved per session; switching sessions does not affect them.
