package com.evpnc.consent.testkit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Lightweight Gherkin {@code .feature} parser extracting feature titles, {@code @RC-*} tags,
 * scenarios, and step lines.
 */
public final class FeatureParser {

    private FeatureParser() {
    }

    public static FeatureDocument parse(Path featurePath) throws IOException {
        List<String> lines = Files.readAllLines(featurePath, StandardCharsets.UTF_8);
        String featureName = featurePath.getFileName().toString();
        List<String> pendingTags = new ArrayList<>();
        List<ScenarioSpec> scenarios = new ArrayList<>();

        String currentScenarioTitle = null;
        List<String> currentTags = List.of();
        List<String> currentSteps = new ArrayList<>();

        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("Feature:")) {
                featureName = line.substring("Feature:".length()).trim();
            } else if (line.startsWith("@")) {
                for (String token : line.split("\\s+")) {
                    if (token.startsWith("@") && token.length() > 1) {
                        pendingTags.add(token.substring(1));
                    }
                }
            } else if (line.startsWith("Scenario:")) {
                if (currentScenarioTitle != null) {
                    scenarios.add(new ScenarioSpec(currentScenarioTitle, currentTags, List.copyOf(currentSteps)));
                }
                currentScenarioTitle = line.substring("Scenario:".length()).trim();
                currentTags = List.copyOf(pendingTags);
                pendingTags.clear();
                currentSteps = new ArrayList<>();
            } else if (isStepLine(line)) {
                currentSteps.add(stripStepKeyword(line));
            }
        }

        if (currentScenarioTitle != null) {
            scenarios.add(new ScenarioSpec(currentScenarioTitle, currentTags, List.copyOf(currentSteps)));
        }

        return new FeatureDocument(featurePath.getFileName().toString(), featureName, List.copyOf(scenarios));
    }

    private static boolean isStepLine(String line) {
        return line.startsWith("Given ")
                || line.startsWith("When ")
                || line.startsWith("Then ")
                || line.startsWith("And ")
                || line.startsWith("But ");
    }

    private static String stripStepKeyword(String line) {
        int space = line.indexOf(' ');
        return space > 0 ? line.substring(space + 1).trim() : line;
    }

    /**
     * Parsed Gherkin feature file.
     */
    public record FeatureDocument(String fileName, String title, List<ScenarioSpec> scenarios) {
    }

    /**
     * Parsed Gherkin scenario with invariant tags and ordered steps.
     */
    public record ScenarioSpec(String name, List<String> tags, List<String> steps) {
    }
}
