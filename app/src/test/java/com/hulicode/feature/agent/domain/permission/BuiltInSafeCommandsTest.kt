package com.hulicode.feature.agent.domain.permission

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInSafeCommandsTest {

    private fun safe(command: String): Boolean =
        BuiltInSafeCommands.isSafe(ShellCommandParser.analyze(command).segments.first())

    @Test
    fun readOnlyInspection_isSafe() {
        assertTrue(safe("ls"))
        assertTrue(safe("ls -la"))
        assertTrue(safe("pwd"))
        assertTrue(safe("cat README.md"))
        assertTrue(safe("grep -n foo src/Main.kt"))
        assertTrue(safe("rg pattern"))
        assertTrue(safe("wc -l file.txt"))
        assertTrue(safe("stat ."))
        assertTrue(safe("du -sh ."))
        assertTrue(safe("echo hello"))
        assertTrue(safe("which node"))
        assertTrue(safe("top -n 1"))
        assertTrue(safe("free -m"))
        assertTrue(safe("htop"))
        assertTrue(safe("clear"))
    }

    @Test
    fun gitReadOnlySubcommands_areSafe() {
        // 纯元数据 log 与不触发 config 命令键的子命令仍自动放行。
        assertTrue(safe("git log --oneline -5"))
        assertTrue(safe("git log --graph --decorate -10"))
        assertTrue(safe("git log --since=2026-01-01 --author=alice -3"))
        assertTrue(safe("git log -a --oneline -5"))
        assertTrue(safe("git rev-parse HEAD"))
        assertTrue(safe("git ls-files"))
        assertTrue(safe("git config --get user.name"))
        assertTrue(safe("git stash list"))
    }

    @Test
    fun gitConfigExecutableForms_areNotSafe() {
        // status/diff/show 与 log diff 形态可被仓库 config 通配族命令键
        // （filter clean / textconv / diff driver）触发无审批执行，
        // 不再自动放行；--show-signature 触发 gpg 程序同样弹窗。
        assertFalse(safe("git status"))
        assertFalse(safe("git status -s"))
        assertFalse(safe("git diff --stat"))
        assertFalse(safe("git diff --name-only HEAD~1"))
        assertFalse(safe("git show --stat abc1234"))
        assertFalse(safe("git show --name-only abc1234"))
        assertFalse(safe("git log --stat -3"))
        assertFalse(safe("git log --numstat -3"))
        assertFalse(safe("git log --show-signature -1"))
        assertFalse(safe("git stash list --stat"))
    }

    @Test
    fun gitLogImplicitDiffForms_areNotSafe() {
        // 隐含 diff 形态走 diff 机器，可触发 textconv/external diff
        // 等仓库 config 命令键，无审批不得自动放行。此前
        // --remerge-diff/--compact-summary/--stat-width/--name-only
        // 等不在拦截表内被放行。
        for (command in listOf(
            "git log --remerge-diff -3",
            "git log --compact-summary -3",
            "git log --stat-width=80 -3",
            "git log --stat-name-width=20 -3",
            "git log --stat-graph-width=10 -3",
            "git log --stat-count=5 -3",
            "git log --name-only -3",
            "git log --name-status -3",
            "git log --raw -3",
            "git log --summary -3",
            "git log --shortstat -3",
            "git log --check -3",
            "git log --dirstat -3",
            "git log --dirstat-by-file -3",
            "git log --cumulative -3",
            "git log --cc -3",
            "git log -c -3",
            "git log -m -3",
            "git log -mp -3",
            "git log --diff-merges=on -3",
            "git log --diff-merges=first-parent -3",
            "git log --combined-all-paths -c -3",
            "git log -Ssecret -3",
            "git log -Gsecret -3",
            "git log --pickaxe-regex -Ssecret -3",
            "git log --pickaxe-all -Ssecret -3",
            "git log -L1,5:src/Main.kt",
            "git log --follow -- src/Main.kt",
            "git log -M90% -3",
            "git log -C -3",
            "git log --find-renames -3",
            "git log --diff-filter=M -3",
            "git log --textconv -3",
            "git log --ext-diff -3",
            // 长选项缩写 git 照样执行，不能靠缩写绕过。
            "git log --stat-w=80 -3",
            "git log --compact -3",
            "git log --remerge -3",
            "git log --name-o -3",
            "git log --textc -3",
            "git log --ext-d -3",
            "git log --show-sig -3",
            "git stash list --name-only",
            "git stash show",
            "git describe --dirty",
            "git describe --broken"
        )) {
            assertFalse(command, safe(command))
        }
        // 纯元数据 log 与否定形态仍自动放行；-- 后是 pathspec 不是选项。
        assertTrue(safe("git log --oneline --graph -5"))
        assertTrue(safe("git log --no-patch --oneline -5"))
        assertTrue(safe("git log --no-textconv --oneline -5"))
        assertTrue(safe("git log --oneline -- --stat"))
        assertTrue(safe("git describe --tags"))
        assertTrue(safe("git ls-tree --name-only HEAD"))
    }

    @Test
    fun gitLogImplicitDiffForms_blockRememberedRules() {
        // 记忆规则与内置白名单同口径：存量 Bash(git log) 记忆复用
        // isGitConfigExecutableForm，-m/-S/-G 等形态同样拦截，
        // textconv 不能借记忆规则无审批执行。
        fun configExecutable(command: String): Boolean =
            BuiltInSafeCommands.isGitConfigExecutableForm(
                ShellCommandParser.analyze(command).segments.first()
            )
        for (command in listOf(
            "git log -m", "git log -Ssecret", "git log -Gsecret",
            "git log --remerge-diff", "git log --compact-summary",
            "git log --stat-width=80", "git log --name-only",
            "git log --textconv --stat", "git log --textc",
            "git stash show", "git stash list -m"
        )) {
            assertTrue(command, configExecutable(command))
        }
        assertFalse(configExecutable("git log --oneline -5"))
        assertFalse(configExecutable("git stash list"))
    }

    @Test
    fun gitWriteSubcommands_areNotSafe() {
        // 写操作子命令不在白名单，必须弹窗——与「git pull/clone 单独授权」一致。
        assertFalse(safe("git pull"))
        assertFalse(safe("git clone https://x/y"))
        assertFalse(safe("git push"))
        assertFalse(safe("git commit -m msg"))
        assertFalse(safe("git add ."))
        assertFalse(safe("git reset --hard"))
        assertFalse(safe("git checkout main"))
        assertFalse(safe("git branch -D feature"))
        assertFalse(safe("git tag v1.0"))
        assertFalse(safe("git merge feature"))
    }

    @Test
    fun mutatingOrExecutingCommands_areNotSafe() {
        // 派生执行/可写/网络命令一律不放行，避免 env rm -rf / 之类被前缀规则误放。
        assertFalse(safe("rm -rf /"))
        assertFalse(safe("env rm -rf /"))   // env 可派生子进程，绝不收
        assertFalse(safe("command rm"))      // command 可派生
        assertFalse(safe("xargs rm"))
        assertFalse(safe("find . -exec rm {} \\;"))
        assertFalse(safe("sed -i s/a/b/ f"))
        assertFalse(safe("tee /etc/hosts"))
        assertFalse(safe("cp a b"))
        assertFalse(safe("mv a b"))
        assertFalse(safe("chmod 777 ."))
        assertFalse(safe("curl http://x"))
        assertFalse(safe("wget http://x"))
        assertFalse(safe("node -e code"))
        assertFalse(safe("python script.py"))
        assertFalse(safe("dd if=/dev/zero of=x"))
    }

    @Test
    fun hiddenRecursiveAndGlobSensitiveReads_areNotSafe() {
        // 第四轮 P1-4：隐藏文件搜索、递归 grep、通配敏感名不得自动放行。
        assertFalse(safe("rg --hidden secret"))
        assertFalse(safe("rg --no-ignore secret"))
        assertFalse(safe("rg -uu secret"))
        assertFalse(safe("grep -r ."))
        assertFalse(safe("grep -R token src/"))
        assertFalse(safe("grep --recursive token ."))
        assertFalse(safe("cat .en*"))
        assertFalse(safe("cat .s*/id_*"))
        assertFalse(safe("cat *"))
        assertTrue(safe("cat *.md"))
        assertTrue(safe("rg pattern src/"))
    }

    @Test
    fun sensitiveInfoAndDynamicReads_areNotSafe() {
        // 进程命令行/历史/远程 URL/blob 内容常带令牌，不自动放行。
        assertFalse(safe("ps aux"))
        assertFalse(safe("history"))
        assertFalse(safe("git remote -v"))
        assertFalse(safe("git cat-file -p abc1234"))
        assertFalse(safe("git config --get remote.origin.url"))
        assertFalse(safe("git log -p"))
        assertFalse(safe("git log --patch -1"))
        assertTrue(safe("git log --oneline -5"))
        // 动态展开与 brace 拼接读敏感文件。
        assertFalse(safe("echo \$TOKEN"))
        assertFalse(safe("cat \$FILE"))
        assertFalse(safe("cat \${FILE}"))
        assertFalse(safe("cat {.,x}env"))
        assertFalse(safe("cat \$'\\x2eenv'"))
        // 搜索组合 flag 与跟随符号链接、diff 递归。
        assertFalse(safe("rg -nu secret"))
        assertFalse(safe("rg -L secret"))
        assertFalse(safe("rg --follow secret"))
        assertFalse(safe("diff -r . backup"))
    }

    @Test
    fun combinedFlagBypasses_areNotSafe() {
        assertFalse(safe("rg -nz secret"))
        assertFalse(safe("ack -la secret"))
        assertFalse(safe("grep -d recurse secret ."))
        assertFalse(safe("grep --directories=recurse secret ."))
        assertFalse(safe("git stash list -p"))
        assertTrue(safe("git stash list"))
    }

    @Test
    fun leadingFlagOnGit_isNotSafe() {
        // git --version 不匹配任何只读子命令前缀 → 不内置放行（无害但不在白名单，弹窗一次）。
        assertFalse(safe("git --version"))
    }

    @Test
    fun gitHistoryContentForms_areNotSafe() {
        // 历史内容形态可读曾提交又删除的密钥，一律弹窗。
        assertFalse(safe("git diff"))
        assertFalse(safe("git diff HEAD~1"))
        assertFalse(safe("git diff --cached"))
        assertFalse(safe("git show"))
        assertFalse(safe("git show abc1234"))
        assertFalse(safe("git show HEAD:.env"))
        assertFalse(safe("git show abc1234:config.txt"))
        assertFalse(safe("git blame src/Main.kt"))
        assertFalse(safe("git log --patch-with-stat"))
        assertFalse(safe("git log --patch-with-raw -1"))
        assertFalse(safe("git log -U3"))
        assertFalse(safe("git log --word-diff"))
        assertFalse(safe("git log -Ssecret"))
        assertFalse(safe("git log --grep=password"))
        assertFalse(safe("git diff --stat -p"))
        assertFalse(safe("git config --get http.https://example.com.extraheader"))
        // 元数据 log 仍自动放行；diff/show 元数据形态也弹窗（config 执行面）。
        assertTrue(safe("git log --oneline -5"))
        assertFalse(safe("git diff --name-status"))
        assertFalse(safe("git show --name-only abc1234"))
    }
}
