# Quick Start

From installation to your first AI conversation.

## System Requirements

- Android 8.0 (API 26) or higher
- Each release ships two APKs; pick by device architecture: **arm64** for almost all Android phones and ARM tablets (`hulicode-<version>-arm64.apk`), **x86_64** for x86_64 emulators, some Intel/AMD tablets and Chromebooks (`hulicode-<version>-x86_64.apk`). Unsure? Phones: choose arm64. Emulators: check the CPU/ABI in emulator settings, or use an app like CPU-Z — `arm64-v8a` means arm64, `x86_64` means x86_64. Installing the wrong one fails with an incompatibility / parse error; just download the other APK.

## Download & Install

Download from [GitHub Releases](https://github.com/huliaiya/huliCode/releases). Each release contains only the arm64 and x86_64 APKs — no archives to extract. Stable versions have no suffix (e.g. `v1.22.2`); preview builds carry `-rc.N` and are marked Pre-release. After installing, the app checks for updates and shows current → new version with release notes; in-app download picks your architecture automatically and retries via mirrors on failure.

Tip: tapping "Download APK" on the [homepage](/en/) also opens GitHub Releases.

## 1. First Launch & Onboarding Guide

Open HuliCode and you will land on Home (container/SSH status); tap Chat in the bottom bar for conversations. Grant storage permission on first use — otherwise the AI cannot access files on your phone.

On first launch, the app automatically starts an interactive spotlight onboarding guide, walking you through the complete flow: "Open sidebar → Enter Settings to configure a vendor and fetch models → Return home to select model → Send first message". In each step, you can tap the highlighted target or the "Next" button on the card to proceed, or tap "Skip" at any time. If you want to review the walkthrough later, you can restart it anytime via "Settings → Re-run onboarding".

## 2. Configure an AI Vendor

HuliCode does not provide models itself; you need to connect a model service first.

1. Tap Settings in the bottom bar (Home / Chat / Groups / Files / Settings).
2. Go to "Settings → AI Config → AI Vendors" and tap + at the top-right to create one.
3. Fill in four fields:
   - **Name**: an alias, e.g. "OpenAI Official".
   - **Upstream Format**: pick one of `OpenAI` / `Anthropic` / `Gemini`. Third-party relay services usually use `OpenAI`.
   - **API Key**: your key, like `sk-xxx`.
   - **Base URL**: the API root. Including or omitting the trailing `/v1` is handled correctly; leave it empty to use the official address for the selected upstream format. Enable **Full URL** when the service requires an exact URL.

The entry saves automatically — no manual save button.

## 3. Add Models

1. Tap the vendor you just created to open its edit page, then switch to the "Models" tab at the bottom.
2. Two ways to add models:
   - Tap "Fetch Models" to sync the available list from the server and check the ones you want.
   - Tap + at the top-right to type a model name manually (e.g. `gpt-4o`). Use this when a relay doesn't return the full model list.
3. Optional: tap a model row to edit its metadata (context window, pricing, and capability toggles like image input and tool calls).

Models save automatically after being added.

## 4. Select a Model

Back on the Chat tab, tap the model button in the toolbar above the input box and pick the model you just added. The search box at the top filters models, and models are grouped by vendor.

## 5. Prepare the Execution Environment

Go to "Settings → Runtime → Container & Images". Two choices:

- **Local container** (default): uses the built-in Alpine Linux, nothing to configure.
- **Remote SSH**: use a remote server as the execution backend (see Remote SSH mode in the full documentation).

::: tip Open the terminal once first
The first-time container preparation (extracting the system, installing base tools) only triggers when you enter the **terminal page**. So go to the terminal from the title bar once, complete the initialization menu when prompted, and only then can the AI execute commands reliably.
:::

## 6. Start a Conversation

Type in the input box and hit send. The mode button on the left of the input box switches between BUILD, PLAN and AUTO — see the full documentation on the three modes for the differences.

## Useful Tips

- The model selected in an empty conversation becomes the default for new conversations. See [Workspaces](/en/guide/chat#workspace-management), [Modes](/en/guide/modes) and [Common Errors](/en/guide/error-codes).
- Image recognition, image generation and title summarization can each have a dedicated model (see Default & Dedicated Models in the full documentation).
- The AI records a snapshot before modifying code, so you can roll back safely with one tap (see Checkpoints & Undo in the full documentation).
- Before long-running tasks like compilation, enable background keep-alive in the system permissions to prevent the system from killing the process when switching away.

## Current navigation and no-key path

- The app opens on Home; the bottom bar is Home / Chat / Groups / Files / Settings (Groups opens the AI group chat list; the main bottom bar hides inside a group detail and returns on the list). Tapping Chat opens the chat picker first: search and open existing chats from all workspaces (pinned first, with running and current chats marked), or tap "New chat" to start one in the current workspace; inside a chat, tapping Chat in the bottom bar returns to the picker.
- The top of Home is the free-model card showing today's sent/remaining calls; the free model is preinstalled out of the box — no vendor to add, no sign-up or sign-in, no API key — just pick it in the chat model switcher (1M context, up to 1000 calls per day as a hard limit enforced by the app (blocked and not sent once used up), resetting at midnight Asia/Shanghai time, with server rate limits possibly triggering earlier). The local container card shows the current container name and usage from inside the container: memory is the total of container processes (absolute value plus its share of total device memory) and CPU is the container processes' share of all device cores, refreshed about every 5 seconds; it reads 0 when the container is not running and never substitutes whole-phone usage. No usage line is shown while the container is not installed; with SSH it shows connected/connecting/failed/not-connected plus remote usage. Below it, "Recent sessions" lists the 3 most recently updated sessions in the current workspace; tap one to open it.
