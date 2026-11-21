package io.xlite.daemon.app.coinconfig;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class ConfigSourceResolverTest {

    private static final String UPSTREAM =
            "https://raw.githubusercontent.com/blocknetdx/blockchain-configuration-files/master";

    @Test
    void testFlagWinsOverEnvOverDefault() {
        assertEquals(
                "/opt/bcf",
                new ConfigSourceResolver("/opt/bcf", "/env/bcf").resolve(),
                "the flag wins over the env var");
        assertEquals(
                "/env/bcf",
                new ConfigSourceResolver(null, "/env/bcf").resolve(),
                "with no flag the env var is used");
        assertEquals(
                UPSTREAM,
                new ConfigSourceResolver(null, null).resolve(),
                "with neither the upstream default is used");
        assertEquals(
                UPSTREAM,
                new ConfigSourceResolver("   ", "").resolve(),
                "blank values are the same as absent ones");
    }

    @Test
    void testBlankValuesFallThrough() {
        assertEquals(
                "/env/bcf",
                new ConfigSourceResolver("", "  /env/bcf ").resolve(),
                "a blank flag falls through to the trimmed env value");
    }

    @Test
    void testTrailingSlashesTrimmed() {
        assertEquals(
                "/opt/bcf",
                new ConfigSourceResolver("/opt/bcf///", null).resolve(),
                "trailing slashes are trimmed off a directory");
        assertEquals(
                UPSTREAM,
                new ConfigSourceResolver(UPSTREAM + "/", null).resolve(),
                "and off the upstream URL");
    }

    @Test
    void testGithubRepoUrlNormalizedToRawMaster() {
        assertEquals(
                UPSTREAM,
                new ConfigSourceResolver(
                                "https://github.com/blocknetdx/blockchain-configuration-files",
                                null)
                        .resolve(),
                "a repo URL points at the raw master tree");
    }

    @Test
    void testGithubTreeUrlNormalizedToRawBranch() {
        assertEquals(
                "https://raw.githubusercontent.com/blocknetdx/blockchain-configuration-files/develop",
                new ConfigSourceResolver(
                                "https://github.com/blocknetdx/blockchain-configuration-files/tree/develop",
                                null)
                        .resolve(),
                "a tree URL keeps its branch in the raw form");
    }

    @Test
    void testGithubDotGitSuffixStripped() {
        assertEquals(
                UPSTREAM,
                new ConfigSourceResolver(
                                "https://github.com/blocknetdx/blockchain-configuration-files.git",
                                null)
                        .resolve(),
                "the .git suffix is stripped");
    }

    @Test
    void testGithubBlobUrlNormalized() {
        assertEquals(
                "https://raw.githubusercontent.com/blocknetdx/blockchain-configuration-files/master",
                new ConfigSourceResolver(
                                "https://github.com/blocknetdx/blockchain-configuration-files/blob/master",
                                null)
                        .resolve(),
                "a blob URL points at the raw master tree");
    }

    @Test
    void testUppercaseSchemeNormalized() {
        assertEquals(
                UPSTREAM,
                new ConfigSourceResolver(
                                "HTTPS://GitHub.com/blocknetdx/blockchain-configuration-files",
                                null)
                        .resolve(),
                "the scheme and host are matched ignoring case");
    }

    @Test
    void testDeepGithubPathFailsHard() {
        IllegalArgumentException e =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                new ConfigSourceResolver(
                                                "https://github.com/blocknetdx/blockchain-configuration-files/tree/develop/src",
                                                null)
                                        .resolve());
        assertTrue(
                e.getMessage().contains("unsupported github URL form"),
                "the failure names the bad form, got: " + e.getMessage());
    }

    @Test
    void testUppercaseSchemeIsRemoteNotLocalDir() {
        assertFalse(
                ConfigSourceResolver.isLocalDirectory("HTTP://127.0.0.1:8080/bcf"),
                "an upper-case scheme is still a URL");
    }

    @Test
    void testPlainHttpKept() {
        assertEquals(
                "http://127.0.0.1:8080/bcf",
                new ConfigSourceResolver("http://127.0.0.1:8080/bcf", null).resolve(),
                "a plain http source is kept as given");
    }

    @Test
    void testLocalDirectoryDetectedAsNonUrl() {
        assertTrue(
                ConfigSourceResolver.isLocalDirectory("/opt/bcf"),
                "an absolute path is a local directory");
        assertFalse(ConfigSourceResolver.isLocalDirectory(UPSTREAM), "the upstream URL is not one");
    }
}
