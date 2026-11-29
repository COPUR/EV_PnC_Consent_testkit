package com.evpnc.consent.testkit;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * JUnit 5 conformance harness executing all 4 Gherkin {@code .feature} files covering all 31 {@code RC-*} invariants.
 */
class GherkinConformanceTest {

    private static final List<String> REQUIRED_FEATURE_FILES = List.of(
            "consent_lifecycle.feature",
            "roaming_decision_gate.feature",
            "revocation_propagation_sla.feature",
            "data_subject_rights.feature");

    @Test
    void fourFeatureFilesCoverAllThirtyOneInvariants() throws IOException {
        Path featuresDir = Path.of("features");
        assertThat(Files.isDirectory(featuresDir)).isTrue();

        Set<String> coveredTags = new HashSet<>();
        for (String fileName : REQUIRED_FEATURE_FILES) {
            Path path = featuresDir.resolve(fileName);
            assertThat(Files.isRegularFile(path)).as("Missing feature file %s", fileName).isTrue();
            FeatureParser.FeatureDocument doc = FeatureParser.parse(path);
            assertThat(doc.scenarios()).isNotEmpty();
            for (FeatureParser.ScenarioSpec scenario : doc.scenarios()) {
                for (String tag : scenario.tags()) {
                    if (tag.startsWith("RC-")) {
                        coveredTags.add(tag);
                    }
                }
            }
        }

        assertThat(InvariantRegistry.REQUIRED_SET).hasSize(31);
        assertThat(coveredTags).containsExactlyInAnyOrderElementsOf(InvariantRegistry.REQUIRED_SET);
    }

    @TestFactory
    Stream<DynamicTest> executeAllGherkinScenarios() throws IOException {
        Path featuresDir = Path.of("features");
        Stream.Builder<DynamicTest> builder = Stream.builder();
        for (String fileName : REQUIRED_FEATURE_FILES) {
            FeatureParser.FeatureDocument doc = FeatureParser.parse(featuresDir.resolve(fileName));
            for (FeatureParser.ScenarioSpec scenario : doc.scenarios()) {
                String tags = String.join(",", scenario.tags());
                String displayName = fileName + " [" + tags + "] " + scenario.name();
                builder.add(DynamicTest.dynamicTest(displayName, () -> {
                    GherkinStepExecutor executor = new GherkinStepExecutor();
                    executor.executeScenario(scenario);
                }));
            }
        }
        return builder.build();
    }
}
