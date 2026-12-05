package com.evpnc.consent.testkit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lightweight Gherkin {@code .feature} parser extracting feature tags, background steps,
 * {@code Scenario:} and expanded {@code Scenario Outline:} specifications, and step keywords.
 */
public final class FeatureParser {

    private FeatureParser() {
    }

    public static FeatureDocument parse(Path featurePath) throws IOException {
        List<String> lines = Files.readAllLines(featurePath, StandardCharsets.UTF_8);
        String featureName = featurePath.getFileName().toString();
        List<String> featureTags = List.of();
        List<String> pendingTags = new ArrayList<>();
        List<String> backgroundSteps = new ArrayList<>();
        List<ScenarioSpec> scenarios = new ArrayList<>();

        boolean inBackground = false;
        boolean inOutline = false;
        boolean readingExamplesHeader = false;
        boolean readingExamplesRows = false;
        String currentScenarioTitle = null;
        List<String> currentTags = List.of();
        List<String> currentSteps = new ArrayList<>();
        List<String> exampleHeaders = List.of();
        List<String> outlineTags = List.of();
        int exampleRowIndex = 0;

        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("@")) {
                if (inOutline && currentScenarioTitle != null && !readingExamplesRows) {
                    inOutline = false;
                    currentScenarioTitle = null;
                }
                for (String token : line.split("\\s+")) {
                    if (token.startsWith("@") && token.length() > 1) {
                        pendingTags.add(token.substring(1));
                    }
                }
                continue;
            }
            if (line.startsWith("Feature:")) {
                featureName = line.substring("Feature:".length()).trim();
                featureTags = List.copyOf(pendingTags);
                pendingTags.clear();
                inBackground = false;
                continue;
            }
            if (line.startsWith("Background:")) {
                inBackground = true;
                inOutline = false;
                readingExamplesHeader = false;
                readingExamplesRows = false;
                continue;
            }
            if (line.startsWith("Scenario Outline:") || line.startsWith("Scenario Template:")) {
                if (currentScenarioTitle != null && !inOutline) {
                    scenarios.add(buildScenario(
                            currentScenarioTitle, currentTags, backgroundSteps, currentSteps));
                }
                inBackground = false;
                inOutline = true;
                readingExamplesHeader = false;
                readingExamplesRows = false;
                int colon = line.indexOf(':');
                currentScenarioTitle = line.substring(colon + 1).trim();
                outlineTags = combineTags(featureTags, pendingTags);
                pendingTags.clear();
                currentSteps = new ArrayList<>();
                exampleHeaders = List.of();
                exampleRowIndex = 0;
                continue;
            }
            if (line.startsWith("Scenario:") || line.startsWith("Example:")) {
                if (currentScenarioTitle != null && !inOutline) {
                    scenarios.add(buildScenario(
                            currentScenarioTitle, currentTags, backgroundSteps, currentSteps));
                }
                inBackground = false;
                inOutline = false;
                readingExamplesHeader = false;
                readingExamplesRows = false;
                int colon = line.indexOf(':');
                currentScenarioTitle = line.substring(colon + 1).trim();
                currentTags = combineTags(featureTags, pendingTags);
                pendingTags.clear();
                currentSteps = new ArrayList<>();
                continue;
            }
            if (line.startsWith("Examples:")) {
                readingExamplesHeader = true;
                readingExamplesRows = false;
                exampleHeaders = List.of();
                continue;
            }
            if (line.startsWith("|") && inOutline) {
                List<String> cells = parseTableRow(line);
                if (readingExamplesHeader) {
                    exampleHeaders = cells;
                    readingExamplesHeader = false;
                    readingExamplesRows = true;
                } else if (readingExamplesRows && !exampleHeaders.isEmpty()) {
                    exampleRowIndex++;
                    Map<String, String> row = new LinkedHashMap<>();
                    for (int i = 0; i < Math.min(exampleHeaders.size(), cells.size()); i++) {
                        row.put(exampleHeaders.get(i), cells.get(i));
                    }
                    List<String> expandedSteps = new ArrayList<>();
                    for (String templateStep : currentSteps) {
                        expandedSteps.add(substitutePlaceholders(templateStep, row));
                    }
                    List<String> rowTags = combineTags(outlineTags, pendingTags);
                    scenarios.add(buildScenario(
                            currentScenarioTitle + " #" + exampleRowIndex,
                            rowTags,
                            backgroundSteps,
                            expandedSteps));
                }
                continue;
            }
            if (isStepLine(line)) {
                String step = stripStepKeyword(line);
                if (inBackground) {
                    backgroundSteps.add(step);
                } else if (currentScenarioTitle != null) {
                    currentSteps.add(step);
                }
            }
        }

        if (currentScenarioTitle != null && !inOutline) {
            scenarios.add(buildScenario(currentScenarioTitle, currentTags, backgroundSteps, currentSteps));
        }

        return new FeatureDocument(
                featurePath.getFileName().toString(),
                featureName,
                featureTags,
                List.copyOf(scenarios));
    }

    private static ScenarioSpec buildScenario(
            String title,
            List<String> tags,
            List<String> backgroundSteps,
            List<String> scenarioSteps) {
        List<String> allSteps = new ArrayList<>(backgroundSteps.size() + scenarioSteps.size());
        allSteps.addAll(backgroundSteps);
        allSteps.addAll(scenarioSteps);
        return new ScenarioSpec(title, tags, List.copyOf(allSteps));
    }

    private static List<String> combineTags(List<String> base, List<String> extra) {
        List<String> combined = new ArrayList<>(base.size() + extra.size());
        combined.addAll(base);
        for (String tag : extra) {
            if (!combined.contains(tag)) {
                combined.add(tag);
            }
        }
        return List.copyOf(combined);
    }

    private static List<String> parseTableRow(String line) {
        String trimmed = line;
        if (trimmed.startsWith("|")) {
            trimmed = trimmed.substring(1);
        }
        if (trimmed.endsWith("|")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        String[] parts = trimmed.split("\\|", -1);
        List<String> out = new ArrayList<>(parts.length);
        for (String part : parts) {
            out.add(part.trim());
        }
        return out;
    }

    private static String substitutePlaceholders(String text, Map<String, String> row) {
        String out = text;
        for (Map.Entry<String, String> e : row.entrySet()) {
            out = out.replace("<" + e.getKey() + ">", e.getValue());
        }
        return out;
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
    public record FeatureDocument(
            String fileName,
            String title,
            List<String> featureTags,
            List<ScenarioSpec> scenarios) {
    }

    /**
     * Parsed Gherkin scenario with tags and ordered steps.
     */
    public record ScenarioSpec(String name, List<String> tags, List<String> steps) {
    }
}
