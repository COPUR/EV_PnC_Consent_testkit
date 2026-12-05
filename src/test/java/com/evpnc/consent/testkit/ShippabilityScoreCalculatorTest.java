package com.evpnc.consent.testkit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link ShippabilityScoreCalculator} and {@link FeatureParser} outline/background expansion.
 */
class ShippabilityScoreCalculatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void computesCumulativeP0AndWeightedScores() throws Exception {
        String cucumberJson = """
                [
                  {
                    "tags": [{"name": "@mvp"}, {"name": "@evpnc"}],
                    "elements": [
                      {
                        "type": "scenario",
                        "name": "Authorised session is captured and invoiced",
                        "tags": [{"name": "@p0"}, {"name": "@mvp-v0.1"}],
                        "steps": [{"result": {"status": "passed"}}]
                      },
                      {
                        "type": "scenario",
                        "name": "Grant produces a signed receipt",
                        "tags": [{"name": "@p0"}, {"name": "@mvp-v0.1"}],
                        "steps": [{"result": {"status": "passed"}}]
                      },
                      {
                        "type": "scenario",
                        "name": "Session refused on revoked consent",
                        "tags": [{"name": "@p0"}, {"name": "@mvp-v0.2"}],
                        "steps": [{"result": {"status": "skipped"}}]
                      }
                    ]
                  }
                ]
                """;
        String gatesJson = """
                {
                  "evpnc": {
                    "ci_green": true,
                    "coverage_85": true,
                    "no_critical_dependabot": true
                  }
                }
                """;

        Path tmpDir = Files.createTempDirectory("score-test");
        Path cucFile = tmpDir.resolve("cucumber.json");
        Path gatesFile = tmpDir.resolve("gates.json");
        Path mdOut = tmpDir.resolve("score.md");
        Path jsonOut = tmpDir.resolve("score.json");
        Files.writeString(cucFile, cucumberJson);
        Files.writeString(gatesFile, gatesJson);

        ShippabilityScoreCalculator.main(new String[] {
            "--gates", gatesFile.toString(),
            "--md", mdOut.toString(),
            "--json", jsonOut.toString(),
            cucFile.toString()
        });

        List<ShippabilityScoreCalculator.ScenarioResult> parsed =
                ShippabilityScoreCalculator.parseCucumberJson(cucFile);
        Map<String, List<ShippabilityScoreCalculator.VersionScore>> scores =
                ShippabilityScoreCalculator.compute(parsed, MAPPER.readTree(gatesJson));

        List<ShippabilityScoreCalculator.VersionScore> evpnc = scores.get("evpnc");
        assertThat(evpnc).hasSize(2);
        assertThat(evpnc.get(0).version()).isEqualTo("v0.1");
        assertThat(evpnc.get(0).p0PassPct()).isEqualTo(100.0);
        assertThat(evpnc.get(0).weightedScorePct()).isEqualTo(100.0);
        assertThat(evpnc.get(0).shippable()).isTrue();

        assertThat(evpnc.get(1).version()).isEqualTo("v0.2");
        assertThat(evpnc.get(1).p0PassPct()).isEqualTo(66.7);
        assertThat(evpnc.get(1).shippable()).isFalse();
        assertThat(Files.readString(mdOut)).contains("| EVPNC | v0.1 | 2 | 2 | 2 | 100.0% | 100.0% | ok | YES |");
        assertThat(Files.isRegularFile(jsonOut)).isTrue();
    }

    @Test
    void doesNotMarkShippableWhenUnroundedP0OrWeightedScoreIsBelowThreshold() throws Exception {
        String gatesJson = """
                {
                  "evpnc": {
                    "ci_green": true,
                    "coverage_85": true,
                    "no_critical_dependabot": true
                  }
                }
                """;
        var gatesNode = MAPPER.readTree(gatesJson);

        // 1799 / 2000 weighted (@p2 weight = 1) -> 89.95% rounds to 90.0%, but must NOT be shippable.
        List<ShippabilityScoreCalculator.ScenarioResult> weightedBoundary = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            weightedBoundary.add(new ShippabilityScoreCalculator.ScenarioResult(
                    "w-" + i,
                    Set.of("@evpnc", "@p2", "@mvp-v0.1"),
                    i < 1799 ? "passed" : "failed"));
        }
        ShippabilityScoreCalculator.VersionScore weightedScore =
                ShippabilityScoreCalculator.compute(weightedBoundary, gatesNode).get("evpnc").get(0);
        assertThat(weightedScore.weightedScorePct()).isEqualTo(90.0);
        assertThat(weightedScore.shippable()).isFalse();

        // 1999 / 2000 @p0 -> 99.95% rounds to 100.0%, but must NOT be shippable.
        List<ShippabilityScoreCalculator.ScenarioResult> p0Boundary = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            p0Boundary.add(new ShippabilityScoreCalculator.ScenarioResult(
                    "p0-" + i,
                    Set.of("@evpnc", "@p0", "@mvp-v0.1"),
                    i < 1999 ? "passed" : "failed"));
        }
        ShippabilityScoreCalculator.VersionScore p0Score =
                ShippabilityScoreCalculator.compute(p0Boundary, gatesNode).get("evpnc").get(0);
        assertThat(p0Score.p0PassPct()).isEqualTo(100.0);
        assertThat(p0Score.shippable()).isFalse();
    }
}
