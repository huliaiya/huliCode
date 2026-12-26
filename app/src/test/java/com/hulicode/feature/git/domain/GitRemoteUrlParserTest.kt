package com.hulicode.feature.git.domain

import com.hulicode.feature.git.domain.model.GitPlatform
import com.hulicode.feature.git.domain.model.GitRemoteUrlParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitRemoteUrlParserTest {

    @Test
    fun parsesHttpsAndSshForms() {
        val https = GitRemoteUrlParser.parse("https://gitee.com/alice/demo.git")
        assertNotNull(https)
        assertEquals(GitPlatform.GITEE, https!!.platform)
        assertEquals("alice", https.owner)
        assertEquals("demo", https.repoName)

        val ssh = GitRemoteUrlParser.parse("git@gitee.com:alice/demo.git")
        assertNotNull(ssh)
        assertEquals(GitPlatform.GITEE, ssh!!.platform)
        assertEquals("ssh", ssh.scheme)
        assertEquals("gitee.com", ssh.host)
        assertEquals("alice/demo", ssh.path)

        val noSuffix = GitRemoteUrlParser.parse("https://gitee.com/alice/demo")
        assertEquals("demo", noSuffix!!.repoName)
    }

    @Test
    fun supportsPortsAndSubgroups() {
        val custom = GitRemoteUrlParser.parse("http://192.168.1.10:3000/team/app.git")
        assertNotNull(custom)
        assertEquals("192.168.1.10", custom!!.host)
        assertEquals(3000, custom.port)
        assertEquals("http://192.168.1.10:3000", custom.webBaseUrl)
        assertEquals(GitPlatform.GENERIC, custom.platform)

        val gitlab = GitRemoteUrlParser.parse("https://gitlab.com/group/sub/repo.git")
        assertEquals(GitPlatform.GITLAB, gitlab!!.platform)
        assertEquals("group/sub", gitlab.owner)
        assertEquals("repo", gitlab.repoName)
    }

    @Test
    fun detectsAllPresetPlatformsAndGenericFallback() {
        assertEquals(GitPlatform.GITHUB, GitRemoteUrlParser.parse("https://github.com/a/b")!!.platform)
        assertEquals(GitPlatform.GITEE, GitRemoteUrlParser.parse("https://gitee.com/a/b")!!.platform)
        assertEquals(GitPlatform.GITLAB, GitRemoteUrlParser.parse("https://gitlab.com/a/b")!!.platform)
        assertEquals(GitPlatform.GITCODE, GitRemoteUrlParser.parse("https://gitcode.com/a/b")!!.platform)
        assertEquals(GitPlatform.BITBUCKET, GitRemoteUrlParser.parse("https://bitbucket.org/a/b")!!.platform)
        assertEquals(GitPlatform.CODING, GitRemoteUrlParser.parse("https://e.coding.net/a/b")!!.platform)
        assertEquals(GitPlatform.GITEA, GitRemoteUrlParser.parse("https://my-gitea.example.com/a/b")!!.platform)
        val generic = GitRemoteUrlParser.parse("https://git.mycorp.example/team/repo.git")!!
        assertEquals(GitPlatform.GENERIC, generic.platform)
        assertNull(generic.mergeRequestUrl("feat", "main"))
    }

    @Test
    fun manualPlatformOverrideWins() {
        val gitea = GitRemoteUrlParser.parse("https://git.example.com/team/repo.git", GitPlatform.GITEA)!!
        assertEquals(GitPlatform.GITEA, gitea.platform)
    }

    @Test
    fun buildsWebLinksPerPlatformAndHidesUnsupported() {
        val github = GitRemoteUrlParser.parse("https://github.com/alice/demo.git")!!
        assertEquals("https://github.com/alice/demo", github.repositoryUrl)
        assertEquals("https://github.com/alice/demo/commit/abc123", github.commitUrl("abc123"))
        assertEquals("https://github.com/alice/demo/tree/feat", github.branchUrl("feat"))
        assertEquals("https://github.com/alice/demo/compare/main...feat", github.mergeRequestUrl("feat", "main"))
        assertEquals("https://github.com/settings/tokens/new?scopes=repo,workflow,read:org&description=HuliCode", github.tokenCreateUrl())

        val gitee = GitRemoteUrlParser.parse("git@gitee.com:alice/demo.git")!!
        assertEquals("https://gitee.com/alice/demo/compare/main...feat", gitee.mergeRequestUrl("feat", "main"))

        val gitlab = GitRemoteUrlParser.parse("https://gitlab.com/group/repo.git")!!
        val mr = gitlab.mergeRequestUrl("feat", "main")!!
        assertTrue(mr.contains("/-/merge_requests/new"))
        assertTrue(gitlab.commitUrl("abc")!!.contains("/-/commit/abc"))

        val coding = GitRemoteUrlParser.parse("https://e.coding.net/team/repo.git")!!
        assertNull(coding.commitUrl("abc"))
        assertNull(coding.branchUrl("main"))
    }

    @Test
    fun embeddedCredentialsAreNotEchoedInWebUrls() {
        val ref = GitRemoteUrlParser.parse("https://user:secret@github.com/alice/demo.git")!!
        assertEquals("alice", ref.owner)
        assertEquals("demo", ref.repoName)
        assertTrue(!ref.repositoryUrl.contains("secret"))
    }

    @Test
    fun buildsHttpsUrlFromPlatformFields() {
        assertEquals(
            "https://gitee.com/alice/demo.git",
            GitRemoteUrlParser.buildHttpsUrl(GitPlatform.GITEE, "gitee.com", null, "alice", "demo")
        )
        assertEquals(
            "https://git.example.com:3000/team/demo.git",
            GitRemoteUrlParser.buildHttpsUrl(GitPlatform.GITEA, "git.example.com", 3000, "team", "demo")
        )
        assertNull(GitRemoteUrlParser.buildHttpsUrl(GitPlatform.GENERIC, "", null, "a", "b"))
    }

    @Test
    fun invalidInputReturnsNull() {
        assertNull(GitRemoteUrlParser.parse(""))
        assertNull(GitRemoteUrlParser.parse("not a url"))
        assertNull(GitRemoteUrlParser.parse("https://github.com/only-owner"))
    }
}
