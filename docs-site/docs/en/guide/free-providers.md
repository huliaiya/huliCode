# Free Vendors

## Free Model (no sign-up)

"Free Model" (免费模型) is a free model preset built into HuliCode. The gateway exposes a single free model with a **1M context window**, so **no sign-up, no sign-in, and no API key are required**.

It is **preinstalled out of the box — nothing to add**: the "免费模型" (Free Model) vendor is already in the list, so just pick it in the chat model switcher; no API key to fill in. The free-model card at the top of Home shows today's sent/reference-remaining calls. The sign-in entry in Settings currently shows "Not yet available", unrelated to the free quota: the free model does not depend on an account.

::: tip
About **1000 calls per day** is a local soft-count reference (counted by generation requests actually sent, not tokens; each chat retry, connectivity test, and image request sent counts once). It is **not a hard limit** and resets at **midnight Asia/Shanghai time**; you can keep sending past the reference count, and actual availability depends on server rate limits — if rate-limited, wait or use your own vendor API key. Model availability and reply quality are not guaranteed, and the gateway may be temporarily unavailable during maintenance.
:::

The free entry defaults to a concurrency of 2, with excess requests queued; when the gateway rate-limits, the app will suggest waiting or using your own key. Do not enter a paid API key on the free entry (it is not needed and would be sent to the free gateway), and do not change its base URL or model — empty-key access no longer applies after such changes. See the [Terms](/en/terms) for fair use.
