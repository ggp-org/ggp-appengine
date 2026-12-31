package org.ggp.cloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ToolsInvariantsTest {
    private static final Path SCRIPT = Path.of("tools/check-invariants.sh").toAbsolutePath().normalize();

    private static ProcessResult runCheck(Path repoDir, boolean ci) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", SCRIPT.toString(), "--repo", repoDir.toString());
        pb.redirectErrorStream(true);
        if (ci) {
            pb.environment().put("CI", "true");
        } else {
            pb.environment().remove("CI");
        }
        pb.environment().remove("GGP_INVARIANT_BASE_REF");
        pb.environment().remove("GITHUB_BASE_REF");
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        return new ProcessResult(code, output);
    }

    private record ProcessResult(int exitCode, String output) {}

    @Test
    void failsWhenSecurityHeadersFileIsMissing(@TempDir Path tempDir) throws Exception {
        Path fakeAppengine = tempDir.resolve("ggp-appengine");
        Files.createDirectories(fakeAppengine);
        ProcessResult res = runCheck(fakeAppengine, false);
        assertNotEquals(0, res.exitCode(), "Expected failure when SecurityHeaders.java is missing: " + res.output());
        assertTrue(res.output().contains("missing SecurityHeaders.java"), res.output());
    }

    @Test
    void failsWhenSecurityHeadersContainsHsts(@TempDir Path tempDir) throws Exception {
        Path fakeAppengine = tempDir.resolve("ggp-appengine");
        Path secHeaders = fakeAppengine.resolve("src/main/java/org/ggp/cloud/web/SecurityHeaders.java");
        Files.createDirectories(secHeaders.getParent());
        Files.writeString(secHeaders, "class SecurityHeaders { String h = \"Strict-Transport-Security\"; }\n");
        ProcessResult res = runCheck(fakeAppengine, false);
        assertNotEquals(0, res.exitCode(), "Expected failure when HSTS header is present: " + res.output());
        assertTrue(res.output().contains("Strict-Transport-Security"), res.output());
    }

    @Test
    void failsClosedInCiWhenNoGitBaselineExists(@TempDir Path tempDir) throws Exception {
        Path fakeRepo = tempDir.resolve("ggp-repository");
        Files.createDirectories(fakeRepo.resolve("war/root/games"));
        Files.writeString(fakeRepo.resolve("app.yaml"), "secure: optional\n");
        Files.writeString(fakeRepo.resolve("published-gdl-sha256.manifest"), "# empty\n");
        Process gitInit = new ProcessBuilder("git", "-C", fakeRepo.toString(), "init", "-q").start();
        assertEquals(0, gitInit.waitFor());
        Process gitAdd = new ProcessBuilder("git", "-C", fakeRepo.toString(), "add", ".").start();
        assertEquals(0, gitAdd.waitFor());
        Process gitCommit = new ProcessBuilder(
            "git", "-C", fakeRepo.toString(),
            "-c", "user.email=test@example.com",
            "-c", "user.name=Test",
            "commit", "-q", "-m", "init"
        ).start();
        assertEquals(0, gitCommit.waitFor());

        ProcessResult res = runCheck(fakeRepo, true);
        assertNotEquals(0, res.exitCode(), "Expected fail-closed in CI without baseline: " + res.output());
        assertTrue(res.output().contains("Could not resolve a non-HEAD git baseline"), res.output());
    }
}
