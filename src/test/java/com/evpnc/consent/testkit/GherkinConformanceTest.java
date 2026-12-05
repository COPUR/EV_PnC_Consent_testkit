package com.evpnc.consent.testkit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * Single JUnit 5 conformance harness executing all 4 {@code features/*.feature} files (31 {@code RC-*} invariants)
 * and the verbatim {@code features/evpnc/*.feature} MVP scenarios through {@link GherkinStepExecutor}.
 */
class GherkinConformanceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private static final List<String> REQUIRED_FEATURE_FILES = List.of(
            "consent_lifecycle.feature",
            "roaming_decision_gate.feature",
            "revocation_propagation_sla.feature",
            "data_subject_rights.feature");

    private static final List<String> MVP_EVPNC_FEATURE_FILES = List.of(
            "01_consented_charging_session.feature",
            "02_consent_grant_revoke_propagation.feature",
            "03_contract_onboarding_pnc.feature",
            "04_guest_adhoc_charge_afir.feature",
            "adm/01_adm_b_c_business_and_information.feature",
            "adm/02_adm_d_g_h_technology_governance_change.feature");

    private static final Map<String, Map<String, Object>> CUCUMBER_FEATURES =
            Collections.synchronizedMap(new LinkedHashMap<>());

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

    @Test
    void evpncMvpFeaturesParseCleanlyWithExpectedV01AndTotalCounts() throws IOException {
        Path evpncDir = Path.of("features/evpnc");
        assertThat(Files.isDirectory(evpncDir)).isTrue();

        int expandedTotal = 0;
        int v01Count = 0;
        int v01P0Count = 0;
        int v01AdmGCount = 0;
        for (String relPath : MVP_EVPNC_FEATURE_FILES) {
            Path path = evpncDir.resolve(relPath);
            assertThat(Files.isRegularFile(path)).as("Missing EV PnC feature %s", relPath).isTrue();
            FeatureParser.FeatureDocument doc = FeatureParser.parse(path);
            assertThat(doc.featureTags()).contains("mvp", "evpnc");
            for (FeatureParser.ScenarioSpec sc : doc.scenarios()) {
                expandedTotal++;
                assertThat(sc.tags()).anyMatch(t -> t.matches("^(p0|p1|p2)$"));
                assertThat(sc.tags()).anyMatch(t -> t.matches("^mvp-v\\d+\\.\\d+$"));
                if (relPath.startsWith("adm/")) {
                    assertThat(sc.tags()).anyMatch(t -> t.matches("^adm-(prelim|a|b|c|d|e|f|g|h)$"));
                }
                if (sc.tags().contains("mvp-v0.1")) {
                    v01Count++;
                    if (sc.tags().contains("p0")) {
                        v01P0Count++;
                    }
                    if (sc.tags().contains("adm-g")) {
                        v01AdmGCount++;
                    }
                }
            }
        }
        assertThat(expandedTotal).isEqualTo(25);
        assertThat(v01Count).isEqualTo(3);
        assertThat(v01P0Count).isEqualTo(2);
        assertThat(v01AdmGCount).isEqualTo(1);

        GherkinQualityAnalyzer.AnalysisReport report = GherkinQualityAnalyzer.analyzeDirectory(evpncDir);
        assertThat(report.issues()).isEmpty();
        assertThat(report.features()).isEqualTo(6);
        assertThat(report.expandedScenarios()).isEqualTo(25);
        assertThat(report.reuseRatio()).isGreaterThan(0.0);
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

        String targetMvpVersion = System.getProperty("evpnc.mvp.version", "0.1");
        int targetVersionKey = versionKey(targetMvpVersion);
        Path evpncDir = featuresDir.resolve("evpnc");
        for (String relPath : MVP_EVPNC_FEATURE_FILES) {
            FeatureParser.FeatureDocument doc = FeatureParser.parse(evpncDir.resolve(relPath));
            Map<String, Object> featEntry = registerCucumberFeature("features/evpnc/" + relPath, doc);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> elements = (List<Map<String, Object>>) featEntry.get("elements");

            for (FeatureParser.ScenarioSpec scenario : doc.scenarios()) {
                String scVersion = scenario.tags().stream()
                        .filter(t -> t.startsWith("mvp-v"))
                        .map(t -> t.substring("mvp-v".length()))
                        .findFirst()
                        .orElse("99.0");
                if (versionKey(scVersion) <= targetVersionKey) {
                    String tags = String.join(",", scenario.tags());
                    String displayName = "evpnc/" + relPath + " [" + tags + "] " + scenario.name();
                    boolean isGap = scenario.tags().contains("gap");
                    builder.add(DynamicTest.dynamicTest(displayName, () -> {
                        String status = "failed";
                        try {
                            GherkinStepExecutor executor = new GherkinStepExecutor();
                            executor.executeScenario(scenario);
                            status = "passed";
                        } catch (EvPncAcceptanceStack.CrossRepoUnavailableException ex) {
                            status = "skipped";
                            Assumptions.abort(ex.getMessage());
                        } catch (AssertionError ex) {
                            if (isGap) {
                                status = "failed";
                                Assumptions.abort("Known @gap check failed cleanly: " + ex.getMessage());
                            }
                            throw ex;
                        } finally {
                            elements.add(toCucumberElement(scenario, status));
                        }
                    }));
                } else {
                    elements.add(toCucumberElement(scenario, "skipped"));
                }
            }
        }
        return builder.build();
    }

    @AfterAll
    static void writeCucumberJsonReport() throws IOException {
        if (CUCUMBER_FEATURES.isEmpty()) {
            return;
        }
        Path out = Path.of("build/reports/cucumber/cucumber.json");
        Files.createDirectories(out.getParent());
        MAPPER.writeValue(out.toFile(), new ArrayList<>(CUCUMBER_FEATURES.values()));
    }

    private static Map<String, Object> registerCucumberFeature(
            String featureUri,
            FeatureParser.FeatureDocument doc) {
        return CUCUMBER_FEATURES.computeIfAbsent(featureUri, uri -> {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("id", featureUri);
            f.put("uri", uri);
            f.put("name", doc.title());
            f.put("keyword", "Feature");
            f.put("tags", doc.featureTags().stream().map(t -> Map.of("name", "@" + t)).toList());
            f.put("elements", Collections.synchronizedList(new ArrayList<>()));
            return f;
        });
    }

    private static Map<String, Object> toCucumberElement(FeatureParser.ScenarioSpec sc, String stepStatus) {
        Map<String, Object> el = new LinkedHashMap<>();
        el.put("type", "scenario");
        el.put("keyword", "Scenario");
        el.put("name", sc.name());
        el.put("tags", sc.tags().stream().map(t -> Map.of("name", "@" + t)).toList());
        List<Map<String, Object>> steps = new ArrayList<>();
        for (String step : sc.steps()) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("name", step);
            s.put("result", Map.of("status", stepStatus));
            steps.add(s);
        }
        el.put("steps", steps);
        return el;
    }

    private static int versionKey(String v) {
        String[] parts = v.split("\\.");
        int major = parts.length > 0 ? Integer.parseInt(parts[0]) : 0;
        int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
        return major * 1000 + minor;
    }
}
