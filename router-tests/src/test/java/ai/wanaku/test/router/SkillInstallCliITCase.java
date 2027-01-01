package ai.wanaku.test.router;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import ai.wanaku.test.client.CLIExecutor;
import ai.wanaku.test.client.CLIResult;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

/**
 * Exercises {@code wanaku skill install --to} and the version-aware links that it installs (wanaku-barn#177).
 * The tests run the CLI only; no server is needed. {@code --claude} and {@code --codex} are deliberately not
 * exercised: they target the real home directory, which a native CLI cannot be redirected away from.
 */
@Timeout(120)
class SkillInstallCliITCase {
    // "Wanaku CLI version 0.4.0" for a release, "Wanaku CLI version 0.4.0-SNAPSHOT (a5a7461)" for a snapshot.
    private static final Pattern VERSION_LINE = Pattern.compile("(?m)^Wanaku CLI version (?<version>\\S+)");
    // A link to a file of the wanaku-barn repository, in any of the GitHub URL forms, without any #fragment.
    // The ref is captured without the optional refs/heads/ prefix, so that refs/heads/main counts as main.
    private static final Pattern REPOSITORY_LINK =
            Pattern.compile("https://(?:github\\.com/wanaku-ai/wanaku-barn/(?:blob|tree|raw)"
                    + "|raw\\.githubusercontent\\.com/wanaku-ai/wanaku-barn)"
                    + "/(?:refs/heads/)?(?<ref>[^/\\s)#]+)/[^\\s)#]*");
    // Links between skills such as ](../wanaku-operator/SKILL.md#section), captured without the fragment.
    // The test checks that the target file exists. It does not check that the fragment names a heading.
    private static final Pattern CROSS_SKILL_LINK = Pattern.compile("\\]\\((?<target>\\.\\./(?!\\.\\./)[^\\s)#]+)");

    @TempDir
    Path tempDir;

    private CLIExecutor cli;

    @BeforeEach
    void setupCli() {
        cli = CLIExecutor.createDefault();
        assumeThat(cli.isAvailable()).as("Wanaku CLI must be available").isTrue();
    }

    @Test
    void shouldInstallLinksToTheDocumentationOfTheCliVersion() throws IOException {
        String expectedRef = expectedRefFromCliVersion();
        // No part of this path exists yet: the CLI must create the missing parent directories.
        Path destination = tempDir.resolve("nested/custom/skills");

        assertSuccess(install(destination));

        assertThat(destination.resolve("wanaku-mcp-basics/SKILL.md")).isRegularFile();
        assertThat(destination.resolve("wanaku-operator/SKILL.md")).isRegularFile();
        assertThat(destination.resolve("wanaku-service-catalogs/SKILL.md")).isRegularFile();
        assertThat(destination.resolve("index.txt")).doesNotExist();

        List<String> repositoryLinks = new ArrayList<>();
        List<String> linksToAnotherRef = new ArrayList<>();
        for (Path skillFile : installedSkillFiles(destination)) {
            String content = Files.readString(skillFile);
            // A path relative to the repository stops resolving once the skill is installed.
            assertThat(content).as("Repository-relative links in %s", skillFile).doesNotContain("](../../");
            Matcher link = REPOSITORY_LINK.matcher(content);
            while (link.find()) {
                repositoryLinks.add(link.group());
                if (!link.group("ref").equals(expectedRef)) {
                    linksToAnotherRef.add(skillFile.getFileName() + " in "
                            + skillFile.getParent().getFileName() + ": " + link.group());
                }
            }
        }
        assertThat(repositoryLinks)
                .as("Links to the wanaku-barn repository in the installed skills")
                .isNotEmpty();
        assertThat(linksToAnotherRef)
                .as("Repository links that do not use the ref %s", expectedRef)
                .isEmpty();
    }

    @Test
    void shouldKeepCrossSkillLinksResolvable() throws IOException {
        Path destination = tempDir.resolve("skills");
        assertSuccess(install(destination));

        List<String> crossSkillLinks = new ArrayList<>();
        for (Path skillFile : installedSkillFiles(destination)) {
            Matcher link = CROSS_SKILL_LINK.matcher(Files.readString(skillFile));
            while (link.find()) {
                String target = link.group("target");
                crossSkillLinks.add(target);
                assertThat(skillFile.getParent().resolve(target).normalize())
                        .as("Link %s in %s", target, skillFile)
                        .isRegularFile()
                        .startsWith(destination);
            }
        }
        assertThat(crossSkillLinks)
                .as("Cross-skill links in the installed skills")
                .isNotEmpty();
    }

    @Test
    void shouldRefuseInstallWhenASkillAlreadyExists() throws IOException {
        Path destination = tempDir.resolve("skills");
        Path existingSkill = destination.resolve("wanaku-service-catalogs");
        Files.createDirectories(existingSkill);
        Files.writeString(existingSkill.resolve("SKILL.md"), "Local skill");

        CLIResult result = install(destination);

        assertThat(result.getExitCode())
                .as("CLI output: %s", result.getCombinedOutput())
                .isEqualTo(1);
        // wanaku-barn#452: the message names each existing skill directory and tells how to continue.
        assertThat(result.getCombinedOutput())
                .contains(
                        "Skills already installed in: '" + existingSkill + "'", "Remove each listed directory", "--to");
        // Every skill is checked before any is copied, so a refused install must leave nothing behind,
        // at any depth: not next to the existing skill, and not inside it.
        try (Stream<Path> entries = Files.walk(destination)) {
            assertThat(entries)
                    .containsExactlyInAnyOrder(destination, existingSkill, existingSkill.resolve("SKILL.md"));
        }
        assertThat(existingSkill.resolve("SKILL.md")).hasContent("Local skill");
    }

    // Mirrors the rule of the CLI: a plain numeric release links to its release tag, any qualified build to main.
    private String expectedRefFromCliVersion() {
        CLIResult result = cli.execute("--version");
        assertSuccess(result);
        Matcher versionLine = VERSION_LINE.matcher(result.getCombinedOutput());
        assertThat(versionLine.find())
                .as("CLI version output: %s", result.getCombinedOutput())
                .isTrue();
        String version = versionLine.group("version");
        return version.matches("\\d+(\\.\\d+)*") ? "wanaku-" + version : "main";
    }

    private CLIResult install(Path destination) {
        // A relative --to resolves against the CLI's working directory, so always pass an absolute path.
        return cli.execute(
                "skill", "install", "--to", destination.toAbsolutePath().toString());
    }

    private static List<Path> installedSkillFiles(Path destination) throws IOException {
        try (Stream<Path> files = Files.walk(destination)) {
            return files.filter(file -> file.getFileName().toString().equals("SKILL.md"))
                    .sorted()
                    .toList();
        }
    }

    private static void assertSuccess(CLIResult result) {
        assertThat(result.getExitCode())
                .as("CLI output: %s", result.getCombinedOutput())
                .isZero();
    }
}
