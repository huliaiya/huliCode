# Common Error Messages

First check whether the error is in a **chat bubble** or a **tool card**. Chat-bubble errors usually come from model requests; for tool-card errors, expand the card to see which step failed.

## Chat Request Failures

On "Retrying", wait for that retry to finish first. Default max 6 retries, adjustable in [Preferences](/en/guide/general); except cancellation, context over-limit, thinking signature errors, local request/response size protection, safety interceptions (such as `cyber_policy` session blocks), non-streaming timeouts with an uncertain outcome, conversation error codes auto-retry per the configured count — those are not resent, to avoid duplicate execution or billing. If the stream breaks at the transport layer after output has already started (background link reclaimed by the system, network switch, connection reset, idle watchdog), the partial text/thinking is cleared and the whole request is resent per the configured count (this may bill once more; set retries to 0 to disable; tools that never ran are not re-executed); a structured server error, certificate or local-policy rejection after output is still not resent. Offline waiting is capped at 120 seconds so retries are not burned during an outage. Note that deterministic errors (401 auth failures, 404, genuinely wrong 400 parameters, certificate errors) are not blindly retried: with multiple keys the app switches keys first; with a single key or no switchable key it fails fast, so a mistyped key surfaces immediately. Insufficient balance/quota, 429 rate limits and plain 403s (no balance evidence) instead back off and retry per the configured count (honoring `Retry-After` when present): a 403 from a public/free gateway, upstream WAF or relay is often transient rate limiting, risk control or a route rejection, so with multiple keys the app switches keys first, and when all keys return 403 or with a single key it backs off and resends like a 429, continuing automatically once quota recovers or the rate-limit/risk window passes; a genuine permission denial also retries until the configured count is exhausted — lower the retry count if you don't want to wait. Key-switch resends also back off first instead of immediately hammering the same rate-limit window. After repeated failure, follow the bubble's hint:

| Prompt seen | First action |
| --- | --- |
| Auth failed (401) or insufficient permission (403) | A 403 first auto-switches keys and retries with backoff per the configured count; if it still fails after retries, check the API key under "Settings → AI configuration → AI vendors", then confirm in the vendor console that the key has model permission and the account has balance. |
| Endpoint not found (404) | Verify Base URL and API path against vendor docs. |
| Too many requests (429) | Retry later; if recurring, check limits or quota in the vendor console. |
| Server error (5xx) | Wait for service recovery. If persistent, check the vendor's service status. |
| Context exceeds usable input budget / model context window configured too small | Verify total context, input and output windows in [model configuration](/en/guide/providers); total window at least 1024 tokens, input and output no larger than total. Or compact context first / reduce tools/MCP. |

**502/504 gateway errors**: model tests are extremely short streaming requests; passing does not mean long-context calls will not time out. 502/504 mean upstream did not respond within the gateway limit or was cut off by the gateway. When predicted input reaches 150k, the app force-compacts and persists it before the first send (regardless of window ratio), targeting about 60k and re-compacting if the re-estimate misses. Large-context 504s first retry identically twice with backoff (counted in the retry setting; a manual resend often succeeds), and only consecutive failures escalate to smaller packages (trimming tool output including recent results and array arguments → aggressive trim → persisted forced compaction → deeper compaction → minimal package), the thinking level is forced to low (never raising none/minimal; unknown levels are sent explicitly as low), each stage is re-estimated before sending and skipped if it barely shrank, and recovery keeps escalating even after dropping below the threshold. Slimming resends do not count toward the "Retry count" setting and compaction stages are always reserved; that setting still governs ordinary/identical retries (1000 means up to 1000 retries, 0 disables automatic resends including slimming), and after all five slimming stages the minimal package keeps retrying with the remaining count, while each backoff wait stays capped. With small context it simply retries identically per the setting. A gateway cut after part of the thinking/text has already streamed (including the `bad_response_status_code` shape returned directly as HTTP 504) also retries automatically; the partial output shown is cleared and regenerated, never duplicated. If it still fails after the count is exhausted, switch model/vendor or start a new session.

**Connection timeout, disconnect or parse failure**: check network and [proxy](/en/guide/proxy) first, then the Base URL domain and port. For certificate or secure-connection errors, verify the address scheme and the service's certificate config.

With [multi-key mode](/en/guide/providers), key auth failure, insufficient permission (403) or rate limiting may switch to another key; switch resends count toward the retry total and back off before resending. When all keys are rate-limited, out of balance or returning plain 403s, the app backs off and restarts a rotation round (bounded by the retry count); deterministic failures such as 401 error out directly once all keys fail. Key switching cannot fix timeouts, network disconnects or server faults. Auth/permission/rate-limit errors returned mid-stream also trigger key switching; safety interception ends the round directly without blind retry. When responses truncate, incompletely generated tool calls do not execute and the app auto-continues writing.

## AI Says a File Was Not Changed

Open that tool call to see which file it names. If the file was already modified (`STALE_FILE`), the original text is not found (`NO_MATCH`), or the match is not unique (`MULTIPLE_MATCHES`), have the AI re-read the file and edit locally at the current position. That write was rejected without overwriting the original.

For `FILE_NOT_FOUND`, verify the path before deciding to create; for `FILE_EXISTS`, have the AI read the existing file and modify it instead of overwriting directly.

If errors recur, check whether another session, terminal or editor is modifying the same file. Pause one side, or assign different files to the two sessions. For conflicts when saving in the editor yourself, check the diff per [Saving and Concurrency](/en/guide/files#saving-and-concurrency).

## Undo Says Files Were Skipped

[Checkpoints and Undo](/en/guide/checkpoint) preserves concurrent changes it cannot safely overwrite. To restore skipped files, verify them with the editor or Git first. Rolling back files created this round deletes them; if another session already added content, back up before deciding.

## Distinguishing Balance, Quota and Rate Limits

| Keywords | Meaning | Handling |
| --- | --- | --- |
| `insufficient_quota`, `insufficient balance`, `INSUFFICIENT_BALANCE`, `quota_exceeded` | Insufficient balance or quota exhausted (may arrive as HTTP 403); multi-key switches keys first, and when all keys are out of balance or with a single key it retries with backoff for the configured count (continuing automatically once balance/quota recovers) | Top up / check quota in the vendor console, or switch vendor/key; free quotas often reset daily — wait for reset |
| `rate_limit_exceeded`, `rate_limit_error`, 429 | Too many requests in a short time | Wait before sending again; if recurring, lower concurrency, switch model, or check vendor limits. Honor `Retry-After` when present |
| 401 / auth failed | Key invalid, expired or mistyped | Re-copy the key (watch surrounding spaces); confirm it belongs to the current vendor |
| HTTP 400 `Invalid request parameters` with wrapper code `11133`/`400102`, or with a `server_error` / please-retry hint | Upstream wraps a server fault as a parameter error (only this shape; ordinary `invalid_request_error` and genuinely wrong parameters are not included and fail fast without burning quota) | The app retries automatically in three degradation stages: stage 1 trims old tool output, disables penalty params and lowers reasoning; stage 2 aggressively trims and strips snapshots with reasoning at the lowest level; stage 3 transiently compacts (or strips thinking snapshots/images entirely if compaction can't shrink it), regardless of context size. It does not resend once output has started or the retry count is exhausted. No manual resend needed |
| HTTP 400 `openai_error` (`code=bad_response_status_code`) | The gateway wraps a non-2xx upstream response as an unreadable error, passing through only the status code without naming any parameter; usually a transient upstream channel/route failure (genuinely wrong parameters with a specific `param` are not included and fail fast) | The app retries automatically with gateway-style backoff (starting at 5s, per the configured count; large contexts retry as-is first, then slim down in stages), and does not resend once output has started. No manual resend needed |
| `multimodal processing is not enabled` / `max_tokens exceeds the limit of …` / `Unsupported parameter: 'max_tokens'` | The upstream endpoint has multimodal disabled but received images, the model's output cap exceeds this deployment's actual limit, or the endpoint rejects the current output-cap field name (newer models only accept `max_completion_tokens`, some endpoints only `max_tokens`) | The app corrects and resends automatically (not if output has already started; counts toward the retry setting, 0 disables auto-resend): for multimodal-disabled errors (including variants like `does not support image`) it strips all images from this request (including history/tool-result images, without changing session history); for max_tokens overflow it lowers the output cap to the limit in the error (OpenAI/Anthropic/Gemini phrasings recognized, up to 3 successive lowerings); for a rejected field name it switches to the other field. The learned cap and field name are remembered per provider + base URL + model across turns, so later requests are correct on first send, including tool-loop and non-streaming compaction/judge calls; thinking budgets no longer raise max_tokens above the cap. No manual resend needed — if it still fails, switch to an image-capable model or lower the model's output window |
| `invalid presence_penalty: only 0 is allowed for this model` | The model (usually a reasoning model) only accepts penalty parameters of 0, so the default non-zero frequency/presence penalty values are rejected | The app corrects and resends once automatically (not if output has already started): it drops both frequency/presence penalty parameters and resends, instead of retrying identically and then interrupting. No manual resend needed, and no need to change the penalty settings |
| 403 / insufficient permission (no balance evidence) | May be a key lacking that model's permission or a region/account restriction, or a transient rate-limit / risk-control / route rejection from a public gateway, WAF or relay; a 403 carrying balance evidence such as `INSUFFICIENT_BALANCE` counts as insufficient balance (backoff starting at 5s) | Handled automatically: multi-key switches keys first, and when all keys return 403 or with a single key it retries with exponential backoff per the configured count, like a 429 (honoring `Retry-After`); if it is still 403 after retries, enable model permission in the vendor console or switch to a permitted model |

## Deep Thinking Repetition, Interruption or Misjudgment

- Repetition-thinking detection is **off by default**. Once enabled (the "Deep thinking" group under "Settings → General → Preferences"), local rules screen suspected snippets first: with detection method "Local suspicion + auxiliary model confirmation", snippets go to the auxiliary model to judge; judged normal continues the original stream, confirmed loops auto-retry the round (max 2), retaining full context without clearing the conversation.
- Normal conversation misjudged and interrupted: check the trigger rule and auxiliary model reply in the "Judging log" first; switch to a stronger auxiliary model, raise duration/token caps, or just disable detection.
- Thinking repeating one sentence for long: enable detection with an auxiliary model chosen; without one it falls back to local judging and auto-retries.
- Snippets heavy in quote lines, identifiers/paths do not participate in judging; exact periodic repetition of one unit detects earlier. Repeated tool calls never interrupt.
- Search `LoopJudge` on the logs page for each suspicion, judging request and result (keys never logged).

## Context Compaction Failure

The compaction status bar shows stage, percentage, processed/total tokens, speed and estimated remaining; expand for chunk details, or cancel (context undamaged). On failure check the failure card's reason first: usually the compaction model is unavailable, rate-limited or timed out. Handling: switch to an available model and retry, retry later, or reduce tools/MCP then compact; the degradation ladder and local fallback summary try automatically, erroring only if all fail. Returning from background re-reconciles status, never pretending to still compact.

## Git Credential and Push Failures

- Credential list shows "Verification failed": token expired/insufficient permission; regenerate the token (check repository read/write permission) and update under "Credentials & Identity", then test connection.
- Push rejected (non-fast-forward): the remote has new commits; pull/rebase before pushing, never force-push over others' commits.
- Repository crossed to another session: Git repositories bind per session; switching sessions switches the Git page; unbound shows the empty state; clone/init auto-binds; unbinding removes only the relationship, not files.
- Empty identity: fill global user.name/user.email under "Credentials & Identity", or set a per-repository identity for the current repository only.

## Container, SSH and Build Failures

- Container won't connect/start: check container status and logs, confirm the image finished pulling and storage suffices; for InstaBox free tier idling 30 minutes paused with cooldown `409 machine_cooldown`, wait as prompted instead of retrying frequently.
- SSH connection failure: verify host, port, username and key/password; confirm the server firewall allows it; the stop button still works with a dead connection, and reconnecting continues the session.
- Build failure: expand build logs for the first error (compile errors are usually file:line); have the AI fix per the log and rerun; do not look only at the last line.

## Update Detection and Installation

- No new version detected: confirm network/proxy reaches GitHub; preview (rc) builds need the preview channel allowed in update settings (per in-app options).
- Update dialog shows only a version number without notes: versions without release notes say so explicitly, never filling with the version number; tap "Browser download" to fetch the APK manually.
- Installation failure: verify architecture (phones arm64; x86_64 emulators/some tablets/Chromebooks x86_64; wrong choice reports incompatibility/package parse failure); back up before uninstall-reinstall; signature mismatch requires uninstalling the old version first (data clears — export a backup first).

## Reporting Problems

Note the exact error text, time, and which step failed, then copy relevant logs per [Logs and Troubleshooting](/en/guide/logs). Check and mask secrets and other sensitive info before sending.
