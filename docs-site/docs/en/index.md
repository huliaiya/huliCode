---
layout: home
title: HuliCode - AI Coding Tool & Linux Terminal on Android
titleTemplate: false
description: HuliCode is an open-source AI coding tool for Android that needs no computer. It ships a built-in Linux container and terminal so the AI Agent can read/write code and run builds on its own, with Git version control, the MCP protocol and remote SSH support.
head:
  - - meta
    - name: keywords
      content: HuliCode, Android AI coding, mobile development, Linux terminal, PRoot, Termux, AI Agent, MCP, code editor, Git client, mobile workstation, remote SSH

hero:
  name: HuliCode
  text: AI Coding Tool & Mobile Workstation on Your Phone
  tagline: No computer needed — write, debug and commit entirely from your phone. A built-in Linux container and terminal let the AI Agent read/write files, run shell commands and execute builds on its own, with Git, MCP, remote SSH and a full model ecosystem.
  image:
    src: /logo.png
    alt: HuliCode
  actions:
    - theme: brand
      text: Quick Start
      link: /en/guide/quick-start
    - theme: alt
      text: Download APK
      link: https://github.com/huliaiya/huliCode/releases/latest
    - theme: alt
      text: GitHub
      link: https://github.com/huliaiya/huliCode

features:
  - title: AI Agent
    details: Protocol layer supports OpenAI Chat Completions / Responses, Anthropic Messages and Gemini generateContent, with vendor adapters for GLM, DeepSeek, Doubao, Qwen, Kimi, MiniMax, xAI and Mistral plus 24 searchable grouped presets in total (23 vendors plus Huli Public Station). Built-in tools cover file read/write, shell execution, background terminal, web search and image recognition, with streaming output and automatic context compression for long conversations.
  - title: Built-in Terminal & Linux Container
    details: A local container built on Termux components and PRoot, shipping with an Alpine image. Import custom rootfs, mount host directories, and keep terminals running in the background.
  - title: Remote SSH & InstaBox Keepalive
    details: Commands run over the exec channel, files over SFTP, terminals over the shell channel. InstaBox keepalive combines activity leases with lightweight real exec to prevent idle suspension and extend runtime, with clear pause-reason diagnostics.
  - title: Skill Tags & Sending While Running
    details: Typing /skill shows only a capsule tag while the skill instructions are injected once as a system section. Messages sent while the agent is running queue by default and send in order after the current round, or switch to insert-into-conversation to enter the current round's next step without interrupting tools or restarting the run.
  - title: Backup & Restore with Model Parameters
    details: Back up all provider and model settings (context windows, pricing, capabilities, reasoning levels), app settings, skills, MCP, SSH, prompts, plugins, InstaBox config and optional sessions. Secrets require password encryption; restore offers preview, category selection, conflict policy and a rollback snapshot.
  - title: Goal Pro Mode & Tool Management
    details: Goals can enable Pro mode (off by default) to auto-retry on errors with context kept until done; built-in tools toggle individually in settings (all on by default), and the AI can query and change app settings.
  - title: Deep Thinking Settings
    details: Repetitive-thinking detection is off by default, with selectable detection method and judge model; confirmed loops auto-retry without ending the conversation, with a judgement log to inspect.
  - title: Checkpoints & Undo
    details: File snapshots are recorded automatically before the AI modifies code, so you can roll back with one tap in the conversation — restore code only, conversation only, or both.
  - title: MCP, Skills & Memory
    details: Connect local stdio and remote HTTP MCP servers to dynamically extend tools. Global and project-level skills plus long-term memory let the AI reuse experience across sessions.
  - title: Credentials & One-tap OAuth
    details: Dedicated credentials entry, encrypted generic credentials with ask-first AI prompts, one-tap GitHub/GitLab/Gitee authorization, and opt-in credential backup under passphrase encryption.
  - title: Super Island & Fox Overlay
    details: Entry under Settings → General → Super Island for Xiaomi, vivo/iQOO and OPPO/OnePlus system islands, plus an edge-docking fox floating window for other phones. See "Super Island & Fox Floating Window" in the guide.
  - title: Git & Workspace Sync
    details: Built-in status, branch, commit, diff and tag management. SFTP / FTP sync support, plus a built-in FTP server for managing files from your computer.
  - title: AI Group Chat & Bridge
    details: Multiple agents collaborate in a group chat while the commander supervises member runs and handles failures and interruptions; group announcements, group files and message-bridge binding are supported.
  - title: Push Notifications
    details: On task completion, failure, or approval waiting, push to WeCom, DingTalk, Feishu, a generic webhook, or SMTP email.
  - title: GitHub Mirror Speed Test
    details: The network proxy page has a built-in GitHub download mirror that speed-tests free nodes at startup and picks the fastest, with custom mirror or direct connection options.
---