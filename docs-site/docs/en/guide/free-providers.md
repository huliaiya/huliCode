# Free Vendor

## Huli Public Station

Huli Public Station is HuliCode's free model service, built in as an AI vendor preset pinned at the top of the add-vendor sheet (above Custom Vendor).

### Account sign-in (recommended, no key to enter)

Sign-in entries sit at the top of Settings, at the top of Home, and below the Huli Public Station card in the add-vendor sheet; all share the same state. Tap **Sign in** and choose either:

- **GitHub**: enter the code shown in the sheet on the GitHub authorization page that opens in your browser; the flow continues automatically. Your GitHub avatar is shown by default.
- **Email code**: enter your email, tap **Send code**, then enter the code from your inbox. You can upload a local avatar, which takes priority over the GitHub avatar and is stored only on this device.

On success, available models are fetched and the Huli Public Station vendor is configured automatically — no manual key needed. Signing out clears the token on this device but keeps the vendor config; sign-in state, token and local avatar are never included in backups, so sign in again after restoring one. See [AI Vendors & Models](/en/guide/providers#huli-public-station-account-sign-in) for details.

### Daily quota and reset notifications

- Daily quota: **500 requests / 5,000,000 tokens**; whichever runs out first limits further calls, resetting at midnight Beijing time (UTC+8 calendar day).
- The account sheet shows used / limit / remaining for requests and tokens plus the reset time, and can be refreshed manually.
- **Quota reset notifications** are off by default; when on, a local notification fires when the quota resets, once per day. If midnight was missed, opening the account sheet or refreshing quota within 12 hours delivers it once.

### Linking and merging accounts

The account sheet shows GitHub and email link status. Email accounts can link GitHub and GitHub accounts can link email, both with two-step confirmation: first preview usage for both accounts and the merged total, choose which account to keep if one already exists (or cancel to keep them separate), then confirm to merge. After merging, today's usage is added together (capped at the daily limit), the merged account's tokens are revoked, and both sign-in methods share one account and quota; ordinary sign-in never merges automatically. Unlinking/relinking is not offered.

### Get a key from the QQ group (fallback)

You can also join the HuliCode QQ group (group number: 992913382) to get an API key: [Join the HuliCode QQ group](https://qun.qq.com/universal-share/share?ac=1&authKey=M5HjDjdEAbqly5Ky3sY%2Ft0kQStMjiuniYVWM723bcEOOK%2F1ySBTK7Hd2ITlNm9l5&busi_data=eyJncm91cENvZGUiOiI5OTI5MTMzODIiLCJ0b2tlbiI6IlF0WlU4Q25VVHR0MHFqckVabk9rbzZNRUFGUlE1SWl3TjQrR242ZFczQlBuNFk0YWNEcjl4S0o4U2daZXBhUDEiLCJ1aW4iOiIyMjA5MTc2NjY2In0%3D&data=6l_qgnYScnyy8G7QvfyFpn_tR3r5fhUJuJCTNL75dIMhJMZNn_N3UcLsGK66WNtMGemG4AAhfPkQb5YNub017g&svctype=4&tempid=h5_group_info). Open "Settings → AI Vendors", choose the "Huli Public Station" preset, enter the key, then fetch models.

::: tip
Available models follow the account sheet's fetched list and QQ group announcements. Do not share your API key with others.
:::
