# Three Modes: Build / Plan / Auto

Tap the mode button below the input box to switch between BUILD, PLAN and AUTO. Which one you pick depends on whether you want to see a plan first or let the AI start working.

## BUILD

Use BUILD for everyday coding. The AI can edit files and run commands; when an action needs approval you will see a [tool authorization prompt](/en/guide/permissions) so you can check what it is about to do first.

New sessions start in BUILD by default. To start in PLAN or AUTO instead, or to keep the mode you last switched to manually, change "Default mode for new sessions" in [Preferences](/en/guide/general).

## PLAN

When you are not sure how to change something, or only want the AI to explain code, switch to PLAN first. The AI can read files and look things up, but cannot edit files or run commands. For tasks that need planning first, the AI can also ask to enter PLAN itself.

1. Send the task and ask the AI to explain what it would change and how it would verify the result.
2. If the plan is not right, keep discussing it in PLAN.
3. When you are ready to implement, the AI can request to exit PLAN. Review the plan and tap "Approve and implement".

Entering PLAN from BUILD returns to BUILD after approval; entering from AUTO returns to AUTO.

## AUTO

When the scope is confirmed and you want the AI to run to completion without stopping, switch to AUTO manually. AUTO is the highest permission level: ordinary tool calls are approved automatically and commands are not heuristically intercepted (variable expansion, command substitution, redirection, etc. all pass through), so it no longer waits for a prompt for every file write or command. Exceptions remain: truly destructive operations such as deleting system directories, formatting, or shutting down/restarting still prompt once for confirmation (that prompt also disappears if you enable [disable safety interception](/en/guide/permissions#disabling-safety-interception), which likewise lets ordinary BUILD operations pass directly); explicit `deny` rules still run first under AUTO; and `Shizuku`, `Root`, `PhoneControl` host control plus credential/sensitive-config writes confirm per call, cannot be remembered, and never pass silently under AUTO, while ordinary settings and tool operations pass directly. The AI cannot enable AUTO for you.

::: warning Confirm the scope before enabling AUTO
Operations involving deletion, pushing, or modifying shared content still need explicit authorization for that operation. Destructive operations prompt once; see [Tool Authorization](/en/guide/permissions). If you are not sure what the AI will change, use PLAN first.
:::

## Switching While Running

You do not need to wait for the current round to finish. Switching to PLAN restricts subsequent write operations; switching to AUTO lets ordinary operations be approved automatically. The mode reminder the app attaches only describes the permission change and is not treated as a new task from you. To interrupt the current task immediately, tap "Stop" rather than just switching modes. While a [session goal](/en/guide/goal) is running, pause the goal before switching to PLAN.
