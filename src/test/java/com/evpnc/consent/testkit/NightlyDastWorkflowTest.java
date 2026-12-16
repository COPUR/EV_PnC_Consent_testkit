package com.evpnc.consent.testkit;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Verifies CON-34 (TK-6) nightly OWASP ZAP baseline DAST and dependency vulnerability scan
 * CI workflow configuration and SHA pinning without executing containers locally.
 */
class NightlyDastWorkflowTest {

    private static final Pattern USES_PATTERN = Pattern.compile("uses:\\s+([^\\s#]+)");
    private static final Pattern SHA_PIN_PATTERN = Pattern.compile("^[^@]+@[0-9a-f]{40}$");

    @Test
    void nightlyWorkflowConfiguresZapBaselineAndDependencyScan() throws Exception {
        Path workflowPath = Path.of(".github/workflows/nightly-dast.yml");
        assertThat(Files.isRegularFile(workflowPath)).isTrue();
        String yaml = Files.readString(workflowPath, StandardCharsets.UTF_8);

        assertThat(yaml).contains("schedule:");
        assertThat(yaml).contains("cron:");
        assertThat(yaml).contains("workflow_dispatch:");
        assertThat(yaml).contains("dependency-scan:");
        assertThat(yaml).contains("zap-baseline-dast:");
        assertThat(yaml).contains("aquasecurity/trivy-action@");
        assertThat(yaml).contains("zaproxy/action-baseline@");
        assertThat(yaml).contains(".zap/rules.tsv");
        assertThat(yaml).contains("java-version: \"25\"");
        assertThat(yaml).contains("vars.CI_RUNNER_LABELS");
        assertThat(yaml).contains("./gradlew --no-daemon bootRun");
        assertThat(yaml).doesNotContain("java -jar");
        assertThat(yaml).doesNotContain("java-version: \"26\"");
        assertThat(yaml).doesNotContain("runs-on: ubuntu-latest");
        assertThat(yaml).doesNotContain(":latest");
        assertThat(yaml).doesNotContain(":stable");
        assertThat(yaml).doesNotContain("python3");
    }

    @Test
    void nightlyWorkflowPinsAllActionsToFullCommitShaAndHasZapRules() throws Exception {
        String yaml = Files.readString(Path.of(".github/workflows/nightly-dast.yml"), StandardCharsets.UTF_8);
        Matcher matcher = USES_PATTERN.matcher(yaml);
        int count = 0;
        while (matcher.find()) {
            count++;
            String ref = matcher.group(1);
            assertThat(SHA_PIN_PATTERN.matcher(ref).matches())
                    .as("Action reference must pin full 40-char commit SHA: %s", ref)
                    .isTrue();
        }
        assertThat(count).isGreaterThanOrEqualTo(6);

        Path rulesPath = Path.of(".zap/rules.tsv");
        assertThat(Files.isRegularFile(rulesPath)).isTrue();
        assertThat(Files.readString(rulesPath, StandardCharsets.UTF_8)).isNotBlank();
    }
}
