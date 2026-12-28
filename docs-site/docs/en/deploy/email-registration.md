# Email registration & sending setup

Email-code registration/sign-in on the public station sends codes via Resend. This page covers setting it up from scratch: sign up for Resend, verify a sending domain, create an API key, and configure the gateway. For deploying the gateway itself, see [Self-host your own public station](/en/deploy/gateway).

## Steps

1. Sign up at [resend.com](https://resend.com) (GitHub/Google or email).
2. **Domains → Add Domain**: add your sending domain or subdomain (e.g. `mail.example.com`; subdomains and the root domain are verified separately).
3. Add the DKIM / SPF records Resend shows to Cloudflare DNS exactly as given; CNAME records must be **DNS only** (grey cloud, no proxy) and values must not be truncated.
4. Wait until the domain shows **Verified** in Resend (usually minutes, up to hours with slow DNS).
5. **API Keys → Create API Key**: create a sending-only key.
6. In the gateway's `wrangler.toml` set:
   - `MAIL_API_URL = "https://api.resend.com/emails"`
   - `MAIL_FROM = "hulicode@mail.example.com"` (an address on your verified domain; a display name like `huli <noreply@mail.example.com>` works)
7. Set the Resend API key as a secret, never in the repo:

   ```bash
   npx wrangler secret put MAIL_API_KEY
   ```

   The code-hashing pepper is also required (a long random string):

   ```bash
   npx wrangler secret put EMAIL_CODE_PEPPER
   ```

8. Redeploy the gateway (`npx wrangler deploy`) and run through email sign-in in the app once — code received and sign-in succeeds means it works.

## Notes

- Do not switch `MAIL_FROM` before the domain is verified or Resend will reject sending.
- Without your own domain you can only use Resend's test sender to mail your own account address for debugging; open registration requires a verified domain.
- Open/close new-user registration from the Settings tab of the [Admin console](/en/deploy/admin): when closed, new emails cannot even request a code and cannot register, while existing accounts can still sign in.
