package com.evpnc.consent.testkit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * ADR-0021 zero-Python Gherkin quality and tag-hygiene analyzer matching {@code tools/analyze.py}
 * and {@code .gherkin-lintrc} rules across {@code features/evpnc} and {@code features/evpnc/adm}.
 */
public final class GherkinQualityAnalyzer {

    private static final Set<String> PRIORITIES = Set.of("p0", "p1", "p2");
    private static final Set<String> KINDS = Set.of("e2e", "regression", "smoke");
    private static final Pattern VERSION_TAG = Pattern.compile("^mvp-v\\d+\\.\\d+$");
    private static final Pattern ADM_TAG = Pattern.compile("^adm-(prelim|a|b|c|d|e|f|g|h)$");
    private static final Pattern UC_TAG = Pattern.compile("^UC-[A-Z]+-\\d+$");
    private static final Pattern UI_WORDS = Pattern.compile(
            "\\b(click|clicks|button|fills? in|scrolls?|checkbox|dropdown|navigates? to|presses|selects? from)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NEGATIVE_WORDS = Pattern.compile(
            "(status (is )?4\\d\\d|no (wallet|e-Arsiv|event|secret|undocumented|breaking|call leaves|charging)|"
                    + "declined|declines|rejected|refused|forbidden|conflict|BLOCKED|REVOKED|expired)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern COMPENSATION_WORDS = Pattern.compile(
            "(compensat|released|RELEASED|refund)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TEMPLATE_QUOTED = Pattern.compile("\"[^\"]*\"");
    private static final Pattern TEMPLATE_CURRENCY = Pattern.compile("\\b(AED|TRY)\\b");
    private static final Pattern TEMPLATE_NUMBER = Pattern.compile("(?<![\\w{])-?\\d+(\\.\\d+)?x?(?![\\w}])");

    private GherkinQualityAnalyzer() {
    }

    public static AnalysisReport analyzeDirectory(Path evpncRoot) throws IOException {
        if (!Files.isDirectory(evpncRoot)) {
            throw new IllegalArgumentException("Missing features directory: " + evpncRoot);
        }
        List<Path> featureFiles;
        try (Stream<Path> walk = Files.walk(evpncRoot)) {
            featureFiles = walk
                    .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".feature"))
                    .sorted(Comparator.comparing(p -> evpncRoot.relativize(p).toString()))
                    .toList();
        }
        if (featureFiles.isEmpty()) {
            throw new IllegalStateException("No .feature files found under " + evpncRoot);
        }

        List<String> issues = new ArrayList<>();
        int expandedScenarios = 0;
        int totalStepInstances = 0;
        Map<String, Integer> templateCounts = new LinkedHashMap<>();
        boolean familyHasNegative = false;
        boolean familyHasCompensation = false;

        for (Path featurePath : featureFiles) {
            String rel = evpncRoot.relativize(featurePath).toString().replace('\\', '/');
            boolean isAdm = rel.startsWith("adm/");
            String raw = Files.readString(featurePath, StandardCharsets.UTF_8);
            if (!raw.endsWith("\n")) {
                issues.add(rel + ": missing newline at EOF");
            }

            List<String> lines = List.of(raw.split("\n", -1));
            checkLineFormatting(rel, lines, issues);
            FeatureParseInfo info = inspectRawStructure(rel, lines, isAdm, issues);
            FeatureParser.FeatureDocument doc = FeatureParser.parse(featurePath);

            familyHasNegative |= info.hasNegative();
            familyHasCompensation |= info.hasCompensation();

            for (FeatureParser.ScenarioSpec scenario : doc.scenarios()) {
                expandedScenarios++;
                Set<String> tags = new LinkedHashSet<>(scenario.tags());
                validateScenarioTags(rel, scenario.name(), tags, isAdm, issues);
                for (String step : scenario.steps()) {
                    totalStepInstances++;
                    String tmpl = normalizeTemplate(step);
                    templateCounts.merge(tmpl, 1, Integer::sum);
                    if (UI_WORDS.matcher(step).find()) {
                        issues.add(rel + ": imperative UI wording in step '" + step + "'");
                    }
                    if (NEGATIVE_WORDS.matcher(step).find()) {
                        familyHasNegative = true;
                    }
                    if (COMPENSATION_WORDS.matcher(step).find()) {
                        familyHasCompensation = true;
                    }
                }
            }
        }

        if (!familyHasNegative) {
            issues.add("evpnc: missing negative business-rule failure scenario");
        }
        if (!familyHasCompensation) {
            issues.add("evpnc: missing compensation scenario");
        }

        int uniqueTemplates = templateCounts.size();
        double reuseRatio = totalStepInstances == 0
                ? 0.0
                : Math.round((1.0 - ((double) uniqueTemplates / totalStepInstances)) * 1000.0) / 1000.0;

        return new AnalysisReport(
                featureFiles.size(),
                expandedScenarios,
                totalStepInstances,
                uniqueTemplates,
                reuseRatio,
                List.copyOf(issues));
    }

    private static void checkLineFormatting(String rel, List<String> lines, List<String> issues) {
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (!line.isEmpty() && Character.isWhitespace(line.charAt(line.length() - 1))) {
                issues.add(rel + ":" + (i + 1) + ": trailing whitespace");
            }
        }
    }

    private static FeatureParseInfo inspectRawStructure(
            String rel,
            List<String> lines,
            boolean isAdm,
            List<String> issues) {
        boolean seenFeature = false;
        boolean inFeatureNarrative = false;
        boolean hasBackground = false;
        boolean inBackground = false;
        int backgroundSteps = 0;
        String activeScenario = null;
        int scenarioSteps = 0;
        List<String> featureTags = new ArrayList<>();
        List<String> pendingTags = new ArrayList<>();
        StringBuilder narrative = new StringBuilder();
        boolean hasNeg = false;
        boolean hasComp = false;

        for (String raw : lines) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (trimmed.startsWith("@")) {
                if (activeScenario != null) {
                    if (scenarioSteps > 8) {
                        issues.add(rel + ": scenario '" + activeScenario + "' exceeds 8 steps (" + scenarioSteps + ")");
                    }
                    activeScenario = null;
                    scenarioSteps = 0;
                }
                for (String tok : trimmed.split("\\s+")) {
                    if (tok.startsWith("@") && tok.length() > 1) {
                        pendingTags.add(tok.substring(1));
                    }
                }
                continue;
            }
            if (trimmed.startsWith("Feature:")) {
                seenFeature = true;
                inFeatureNarrative = true;
                featureTags.addAll(pendingTags);
                pendingTags.clear();
                continue;
            }
            if (trimmed.startsWith("Background:")) {
                inFeatureNarrative = false;
                hasBackground = true;
                inBackground = true;
                backgroundSteps = 0;
                continue;
            }
            if (trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:")
                    || trimmed.startsWith("Scenario Template:") || trimmed.startsWith("Example:")) {
                inFeatureNarrative = false;
                inBackground = false;
                if (activeScenario != null && scenarioSteps > 8) {
                    issues.add(rel + ": scenario '" + activeScenario + "' exceeds 8 steps (" + scenarioSteps + ")");
                }
                activeScenario = trimmed.substring(trimmed.indexOf(':') + 1).trim();
                scenarioSteps = 0;
                pendingTags.clear();
                if (NEGATIVE_WORDS.matcher(activeScenario).find()) {
                    hasNeg = true;
                }
                if (COMPENSATION_WORDS.matcher(activeScenario).find()) {
                    hasComp = true;
                }
                continue;
            }
            if (trimmed.startsWith("Examples:") || trimmed.startsWith("|")) {
                continue;
            }
            if (isStepLine(trimmed)) {
                inFeatureNarrative = false;
                if (inBackground) {
                    backgroundSteps++;
                } else if (activeScenario != null) {
                    scenarioSteps++;
                }
                continue;
            }
            if (inFeatureNarrative) {
                narrative.append(trimmed).append('\n');
            }
        }

        if (activeScenario != null && scenarioSteps > 8) {
            issues.add(rel + ": scenario '" + activeScenario + "' exceeds 8 steps (" + scenarioSteps + ")");
        }
        if (!seenFeature) {
            issues.add(rel + ": missing Feature declaration");
        }
        if (!featureTags.contains("mvp") || !featureTags.contains("evpnc")) {
            issues.add(rel + ": feature must carry @mvp and @evpnc");
        }
        String narrativeText = narrative.toString();
        if (!narrativeText.contains("As ") || !narrativeText.contains("I want")
                || !narrativeText.contains("So that")) {
            issues.add(rel + ": missing As a/an/the / I want / So that narrative");
        }
        if (!hasBackground) {
            issues.add(rel + ": missing Background block");
        } else if (backgroundSteps > 4) {
            issues.add(rel + ": Background exceeds 4 steps (" + backgroundSteps + ")");
        }
        if (isAdm && featureTags.stream().anyMatch(t -> ADM_TAG.matcher(t).matches())) {
            // Optional feature-level ADM tag already validated at scenario level below.
            hasNeg = true;
        }
        return new FeatureParseInfo(hasNeg, hasComp);
    }

    private static void validateScenarioTags(
            String rel,
            String name,
            Set<String> tags,
            boolean isAdm,
            List<String> issues) {
        long prioCount = tags.stream().filter(PRIORITIES::contains).count();
        if (prioCount != 1) {
            issues.add(rel + ": '" + name + "' must have exactly one of @p0/@p1/@p2");
        }
        if (tags.stream().noneMatch(KINDS::contains)) {
            issues.add(rel + ": '" + name + "' must carry @e2e/@regression/@smoke");
        }
        if (tags.stream().noneMatch(t -> VERSION_TAG.matcher(t).matches())) {
            issues.add(rel + ": '" + name + "' must carry @mvp-vX.Y");
        }
        if (isAdm) {
            long admCount = tags.stream().filter(t -> ADM_TAG.matcher(t).matches()).count();
            if (admCount != 1) {
                issues.add(rel + ": ADM scenario '" + name + "' must carry exactly one @adm-<phase>");
            }
            if (tags.stream().noneMatch(t -> UC_TAG.matcher(t).matches())) {
                issues.add(rel + ": ADM scenario '" + name + "' must carry @UC-*-*");
            }
        }
    }

    private static String normalizeTemplate(String stepText) {
        String t = TEMPLATE_QUOTED.matcher(stepText).replaceAll("\"{p}\"");
        t = TEMPLATE_CURRENCY.matcher(t).replaceAll("{n}");
        t = TEMPLATE_NUMBER.matcher(t).replaceAll("{n}");
        return t;
    }

    private static boolean isStepLine(String line) {
        return line.startsWith("Given ")
                || line.startsWith("When ")
                || line.startsWith("Then ")
                || line.startsWith("And ")
                || line.startsWith("But ");
    }

    private record FeatureParseInfo(boolean hasNegative, boolean hasCompensation) {
    }

    /**
     * Aggregated quality report matching {@code reports/analysis.json} metrics.
     */
    public record AnalysisReport(
            int features,
            int expandedScenarios,
            int stepInstances,
            int uniqueTemplates,
            double reuseRatio,
            List<String> issues) {
    }
}
