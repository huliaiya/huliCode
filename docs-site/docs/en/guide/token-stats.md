# Token Statistics and Cost

"Settings → Token statistics" records every AI call's consumption: token usage, cost, cache hits and estimated output rate.

The page has three views — "Overview", "Request log" and "Analysis" — with the period and vendor/model filters at the top shared across views. Data is recorded from when the feature launched; historical calls do not get fabricated timing data. The page refreshes in real time.

## Period Switching and Dimension Filters

Four tabs at the top: Today / Last 7 days / Last 30 days / All. Switching updates all cards, charts and lists below. "Today" trend charts are hourly; others are daily.

Below the period is a dimension filter bar:
- **Vendor filter**: dropdown for "All vendors" or a specific vendor.
- **Model filter**: dropdown for "All models" or a specific model.
- **Clear filters**: appears when a filter is active; one tap resets to all data.
- Also, tapping any row in "Vendor statistics" or "Model statistics" quickly sets it as the filter; tap again to clear.

## Overview

The overview first shows total consumption (input + output), request count, cost, cache hit rate, average output rate and average time-to-first-byte; below are a recent-usage dot matrix, request-health timeline and token trend. The dot matrix follows the selected period: today 24 hours, last 7 days 7 days, last 30 days 30 days, all up to 52 weeks. Recent usage is colored by total input+output tokens; the health timeline by success rate, listing success, failure and cancellation counts. Periods with no requests show a neutral color. Rate and latency are computed only from successful chat calls with valid timing data.

Cost is an **estimate**, preferring your custom unit prices under "Vendor → Model", otherwise models.dev public prices: cache reads use the cache price, or 10% of input price if none; cache writes use the cache-write price, or 1.25× input price if none. Total cost applies prices per "channel + model" and sums, so the same model via different vendors is priced separately. Cache hit rate is cache reads divided by total input; the card also shows the period's cache read/write token volumes.

::: tip Cost is for reference only
This is estimated from public prices, not a bill. Relay services with changed prices or discounts, or models without price data, will differ from actual charges. Your vendor's billing console is authoritative.
:::

## Consumption Trend

The line chart shows input, output and cache-hit lines for the period (blue input, orange output, purple cache) with translucent fill below to distinguish overlaps. The left axis is token count (k / M abbreviations).

The time axis expands fully for the period, with zero-filled days/hours without records, so concentrated usage still shows a clear trend.

**Channel statistics** aggregate by vendor: channel name, configured key credential count, success-rate percentage with a horizontal bar, and request count and token consumption highlighted on the right, sorted by total consumption descending.

**Model statistics** aggregate by model: model name, input/output consumption, call count and success rate per row, sorted by total consumption descending.

The Analysis view contains channel and model rankings. Tapping any channel or model row quickly filters the whole page by it.

## Request Log

10 per page, newest first: model, vendor, call type, status, input/output tokens, rate and total duration. Each record also marks the token source: **Upstream** means usage came from the server response, **Local estimate** means at least one token figure was filled in locally, **No usage** means no tokens were recorded for that call. Expanding a record shows reasoning effort, the actual reasoning parameters sent, cache read/write, cache hit rate, time to first token, cost, retry count, finish reason and failure info.

Filter by call type (chat, context compaction, title generation, vision) and status (success, failure, cancelled), combined with the top vendor/model filters.

Per-call output rate is "output tokens ÷ (client request duration − time to first token)", shown only for successful chat calls; it excludes pre-first-token waiting and is a client estimate, not pure server decode speed. Missing timing, non-positive generation window, or no output tokens shows `-`. Pure tool calls also record time to first token; without measurable output tokens no rate is shown.

## Reset

The trash icon at the top right clears all call records and zeroes statistics. A confirmation appears; **clearing cannot be undone**.
