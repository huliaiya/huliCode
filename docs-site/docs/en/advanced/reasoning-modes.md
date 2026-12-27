# Model Thinking Reference: Reasoning Effort and "Turning Thinking Off"

The same "reasoning effort" button behaves very differently across models: some go from "no thinking at all" to "maximum effort", some have only two or three tiers, some cannot turn off at all, and some stop recognizing the parameter entirely behind a relay.

This page organizes real support by model family and gives ways to tell whether a setting actually took effect, for quickly locating the cause when "selecting does nothing".

::: tip Data sources
Tiers and "can it turn off" come from vendor documentation, verified item by item with real requests on real channels (judged by returned thinking token counts and whether thinking content still appears). Vendor model updates may introduce discrepancies; measurements win.
:::

## 1. Three Control Forms

| Form | Behavior | Typical models |
| --- | --- | --- |
| **Tiered** | Discrete tiers control thinking depth: some of off / minimal / low / medium / high / xhigh / max | GPT-5 family, Claude 4.6+, Gemini 3, Grok |
| **Budgeted** | A "thinking token cap" controls it, no tier concept; some models turn off at cap 0 | Gemini 2.5 family, Claude 4.5 and earlier |
| **Switched** | Only on/off, no middle tiers; some models offer switch plus tiers | Some DeepSeek, Kimi, GLM, Qwen models |

Higher tiers are rarer: `xhigh` and `max` exist only on some newer models, not every "thinking-capable" model.

## 2. Real Support by Family

### Claude (Anthropic)

| Generation | Form | Tiers | Can turn off |
| --- | --- | --- | --- |
| Claude 4.6 | Tiered | low / medium / high / max | Yes |
| Claude 4.7, 4.8, 5, 5.5 families (incl. Opus, Sonnet) | Tiered | low / medium / high / xhigh / max | Mostly; **Opus 5.5, Fable 5.1 always think** — off requests are ignored |
| Claude 4.5 and earlier | Budgeted | No tiers | Yes (no thinking budget consumed when off) |

Key points:

- **"xhigh"/"max" are not in every generation**; 4.6 tops out at `max` without `xhigh`.
- Sonnet 5.5's off semantics are special: off works only at low/medium/high tiers; at xhigh/max it is rejected or ignored.
- The Opus 5 generation caps the tier at "high" when thinking is off.

### GPT (OpenAI)

| Model | Tiers | Off |
| --- | --- | --- |
| GPT-5 (incl. mini / nano) | minimal / low / medium / high | Unsupported |
| GPT-5.1 | low / medium / high (+ off) | Supported |
| GPT-5.2, 5.3, 5.4, 5.5 | off / low / medium / high / xhigh | Supported |
| GPT-5.6 family | off / low / medium / high / xhigh / max | Supported |
| GPT-5 Pro, 5.2 Pro, 5.4 Pro, 5.5 Pro | Only medium / high / xhigh (some high only) | Unsupported |
| GPT-6 Astra, 6.1 Sol | low / medium / high / xhigh / max | **Unsupported** ("off" is rejected) |

Key points:

- **Whether "off" works depends on API form**: via `chat/completions`-style APIs some services treat "off" as "low"; only `responses`-style APIs truly zero it. If you selected off but it still thinks, first switch the vendor settings to the new unified endpoint (Responses) and retry.
- Official Pro models have few tiers, only "medium / high / xhigh"; selecting lower saves nothing.

### Gemini (Google)

| Model | Form | Notes |
| --- | --- | --- |
| Gemini 3 Pro / 3.1 Pro | Tiered | low / medium / high; **cannot turn off** |
| Gemini 3 family Flash | Tiered | minimal / low / medium / high; minimal is closest to "no thinking" but still not fully off |
| Gemini 3.7 / 3.8 Flash | Tiered | low / medium / high (**no minimal**) |
| Gemini image models (e.g. 3.1 Flash Image) | Tiered | Only minimal / high |
| Gemini 2.5 Pro | Budgeted | 152–32768 tokens, **cannot turn off** |
| Gemini 2.5 Flash / Flash-Lite | Budgeted | 0 turns off; Flash 0–24576, Flash-Lite 0 or 512–24576 |

Key point: Gemini 3 family **disallows combining** tier and budget settings; mixing errors directly.

### Domestic and Third-party (via OpenAI-compatible APIs)

| Family | Form | How to turn off | Notes |
| --- | --- | --- | --- |
| DeepSeek V4 family | Switch + tiers | **Only the dedicated off switch works**; the "off" tier still thinks | Tiers low / high / max |
| Kimi K3 | Tiered | None (K2.5 / K2.6 are switched, can turn off) | Tiers low / high / max |
| GLM 5 family | Switch + tiers | Dedicated off switch works | 5.2 only high / max; 5.3 low / high / max |
| Qwen 3.8 family | Switch + tiers | **Needs a different switch parameter than DeepSeek**; "off" tier ineffective | Tiers low / medium / xhigh |
| Grok 4.5 / 4.6 / 4.7 | Tiered | Channel-dependent; some channels ignore | Tiers low / medium / high / xhigh |
| MiniMax M3 | Switch + tiers | Version-dependent | M3.1 Flash tiers low–max |

Key points:

- **Vendors' "off" parameters are not interchangeable**: applying one vendor's off method to another commonly returns success while the model keeps thinking. Such "no error, no effect" cases are identifiable only by the method below.
- Relays (aggregator channels) may rewrite or use their own parameters; tier and switch behavior follows that channel's measurements.

## 3. Telling Whether a Setting Took Effect

Check token details in "Token statistics → Call records", or whether thinking still shows in conversation:

| Observation | Meaning |
| --- | --- |
| After selecting "off", this call's reasoning tokens are zero and no thinking shows in conversation | Off succeeded |
| After selecting "off", reasoning tokens remain clearly above 0, or thinking still shows | **Off ineffective**: the model always thinks, or the channel does not recognize this off parameter |
| After selecting "max", reasoning tokens are close to "high" | That model's top tier is only "high", or the channel downgraded it |
| Reasoning tokens barely change across tiers | The channel does not pass tier parameters through (common with relays) |

Reasoning tokens usually list separately (some services give only totals in usage; then judge by "does thinking still show").

> The app auto-learns tier allowlists from service error text (when errors carry `valid levels: …` / `Supported values are: …`).
> Once learned, that model on that channel lists only truly supported tiers without repeatedly hitting the same error; switching channels re-judges.

## 4. FAQ

**Q: Why does the same model behave differently on another relay?**
Whether tiers pass through and off works depends on the channel's actual API and upstream account permissions. The same model name can differ completely across channels; see section 3's method.

**Q: The relay renamed the model and tiers are unrecognized?**
All tiers list for manual selection. Find your model's class in section 2 first, then pick tiers it truly supports — selecting nonexistent tiers usually does not error but silently downgrades.

**Q: Selected "minimal" but it still thinks long?**
"Minimal" is not "off". Gemini 3 family and some domestic models' lowest tier still thinks; true zero needs "off" (where the model supports it).

**Q: A model supposedly supports "max" but feels like "high"?**
Either that generation has no higher tier (e.g. low/medium/high-only models), or the channel does not pass it through. Compare with section 3's method.

**Q: After turning thinking off, do earlier rounds' thinking contents error?**
No. Historical thinking passes back as usual; the server ignores or compatibly handles it.

## 5. Choosing Tiers

- **Daily Q&A, copy edits, simple commands**: low or medium — faster, cheaper.
- **Multi-file changes, complex bug hunts, writing tests**: high or xhigh.
- **Results only, wait and cost no object**: max (some models only).
- **Mechanical tasks needing no reasoning** (formatting, translation, field extraction): turn off if possible, most token-efficient.
