# Free Vendors

## Free Model (no sign-up)

"Free Model" (免费模型) is a free model preset built into HuliCode. The gateway exposes a single free model with a **1M context window**, so **no sign-up, no sign-in, and no API key are required**.

To use it: open Settings, AI configuration, AI vendors, add a vendor, pick "免费模型" (Free Model) in the "Free quota (no sign-up)" group, and save. The free model is prefilled; you can also fetch models in the vendor editor to refresh the list.

The sign-in entry on Home and in Settings currently shows "Not yet available". That is unrelated to the free quota: the free model does not depend on an account.

::: tip
Each person can call it at most **1000 times per day** (counted by calls, not tokens). This is a hard in-app limit with local counting, resetting at **midnight Asia/Shanghai time**; once the limit is reached, the free model cannot be called again that day — use your own vendor API key until the reset. Model availability and reply quality are not guaranteed, and the gateway may be temporarily unavailable during maintenance.
:::
