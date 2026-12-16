package com.evpnc.consent.testkit;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Acceptance smoke test verifying CON-6 walking-skeleton criteria for EV_PnC_Consent_testkit:
 * README squad ownership, run/test commands, DORA baseline, and end-to-end shippability scoring CLI.
 */
class WalkingSkeletonAcceptanceTest {

    @Test
    void readmeDocumentsOwnershipRunTestAndDoraBaseline() throws Exception {
        String readme = Files.readString(Path.of("README.md"), StandardCharsets.UTF_8);
        assertThat(readme).contains("CON Consent");
        assertThat(readme).contains("./gradlew clean check --no-daemon");
        assertThat(readme).contains("./gradlew score --no-daemon");
        assertThat(readme).contains("## DORA Baseline");
        assertThat(readme).contains("2026-10-27T20:44:16Z");
    }

    @Test
    void shippabilityScorerSmokeProducesByPhaseOutputs(@TempDir Path tempDir) throws Exception {
        Path cucumberJson = tempDir.resolve("cucumber.json");
        Files.writeString(cucumberJson, """
                [
                  {
                    "tags": [{"name": "@mvp"}, {"name": "@evpnc"}],
                    "elements": [
                      {
                        "type": "scenario",
                        "name": "CON-6 walking skeleton smoke scenario",
                        "tags": [{"name": "@p0"}, {"name": "@mvp-v0.1"}, {"name": "@adm-g"}],
                        "steps": [{"result": {"status": "passed"}}]
                      }
                    ]
                  }
                ]
                """, StandardCharsets.UTF_8);

        Path mdOut = tempDir.resolve("score.md");
        Path jsonOut = tempDir.resolve("score.json");
        ShippabilityScoreCalculator.main(new String[] {
            "--gates", "gates.json",
            "--md", mdOut.toString(),
            "--json", jsonOut.toString(),
            "--by-phase",
            cucumberJson.toString()
        });

        String md = Files.readString(mdOut, StandardCharsets.UTF_8);
        assertThat(md).contains("EVPNC");
        assertThat(md).contains("Score by TOGAF ADM phase");
        assertThat(Files.readString(jsonOut, StandardCharsets.UTF_8)).contains("evpnc");
    }
}
