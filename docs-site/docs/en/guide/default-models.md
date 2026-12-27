# Default Models

Under "Settings → AI Configuration → Default Models" you can assign dedicated models for four specific purposes: vision, compaction, titles, and image generation.

## Chat Default Model

The chat default model is not set on this page: switch models inside an empty session that has not sent any message yet, and that choice is remembered as the new-session default; later new sessions bind to it by default, while existing sessions keep their model. When unset, new sessions fall back to the currently enabled vendor. Deleting a model in use falls the related selections back to the default model; see [AI Vendors & Models](/en/guide/providers).

## Compaction Model

When context auto-compacts (at the threshold in [Preferences](/en/guide/general)) or you run `/compress` manually, the model set here summarizes the earlier conversation.

- **Follow current chat model** (default): compaction also uses the current session's chat model.
- **Specify a dedicated model**: pick one with a large enough context window at a low price; compaction reads a long history, and a model with too small a window may fail and fall back to the local extractive summary.

## Vision Model

When the current chat model supports vision, images attach directly to the current conversation and are analyzed by the chat model; only when it does not is this configuration used to start a separate vision session.

- **Follow current chat model** (default): the separate vision session also uses the current chat model, which must support image input.
- **Specify a dedicated model**: the separate vision session uses the specified model, suitable when the chat model cannot take images. The configured vendor must be enabled with an API key filled in, otherwise it falls back to the current chat model.

Each model in the list is labeled with whether it supports image input, for reference. Note there is **no hard block** here: if you pick a model without image support, vision fails and the AI receives the error and handles it itself (usually suggesting a different model).

Worth knowing about vision usage:

- The AI can pass at most **5 images** at once for comparison.
- With directly attached images, just keep asking in the current chat; separate vision sessions get a session identifier the AI can reuse for follow-ups, retaining previously seen images and Q&A.
- Default clarity and original-first modes prefer keeping JPEG, PNG, WebP and GIF originals up to **4 MiB**; other images convert to JPEG with the longest side at most **1536 pixels**.
- Low-clarity mode converts to JPEG with the longest side at most **512 pixels**, saving tokens.

## Image Generation Model

Sets the model used by the `generateImage` tool, supporting OpenAI- and Gemini-compatible APIs.

- OpenAI-compatible APIs support size, count, quality, background, style and output format parameters.
- Gemini-compatible APIs use the model's default size and resolution; generating multiple images calls multiple times.
- Images save by default to `~/.hulicode/generated-images/`, or to a workspace path you specify. Single image cap 20 MB, per-call total cap 48 MB.

## Image Models Generating in Chat

After connecting a chat model with image output via a Gemini-compatible API, it can generate images directly, accept reference uploads, and keep modifying results in later conversation.

## Subagent Model Tiers

Subagent model tiers and concurrency limits have moved to "Settings → Subagent settings"; see the [subagent docs](/en/guide/subagent#model-tiers).

## Title Summary Model

After a new session's first message, HuliCode automatically generates a session title. Specify a dedicated model for that task here.

- **Follow current chat model** (default).
- **Specify a dedicated model**: a cheap, fast small model is recommended; titles do not need a strong model.

Title generation runs asynchronously in the background and does not slow your conversation. If it fails or returns nothing, the temporary title truncated from the first sentence is kept, with no impact on use.

The title-generation prompt can also be customized; see "Custom Prompts".
