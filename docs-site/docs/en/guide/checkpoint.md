# Checkpoints and Undo

If you are not happy with the code the AI wrote in a round, you can go back to before you sent that message. Checkpoints are created automatically by HuliCode before the AI modifies files with file tools; you do not need to save them manually.

## How to Roll Back

1. Find the **message you sent** that you want to roll back to in the chat history.
2. Tap the undo icon next to the message and choose what to restore:
   - **Restore code and conversation**: both code and conversation go back, and your original prompt is put back into the input box. Good for tweaking the request and redoing the round.
   - **Restore conversation only**: removes the selected message and everything after it, keeping the current code.
   - **Restore code only**: undoes file changes from this round onward, keeping the conversation so you can review what happened.

Restoring the conversation stops the current session request first. If restoring an individual file fails (for example the remote connection dropped), that file is skipped and listed in the result while the rest still restore; an overall rollback failure only shows the reason and never crashes the app. Context summaries generated after the rollback point are also undone; original messages before the rollback point are kept. Model usage and costs already incurred are not refunded.

## Scope and Limits

Checkpoints only record changes the AI made **through file tools**. For files modified, moved or deleted via terminal commands, check [Git](/en/guide/git) for a recoverable version. Files larger than 8 MiB are not snapshotted; such an edit fails outright and the file is left unchanged.

### Another Session Changed the Same File

If an existing file was modified by another session or by you after the checkpoint, rollback may skip that file and list it in the result. Review the changes on disk before continuing.

::: warning Rollback deletes files created in that round
Even if another session later wrote into those new files, rollback deletes them. Back up first if unsure, especially files never tracked by Git.
:::
