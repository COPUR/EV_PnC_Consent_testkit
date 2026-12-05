package com.evpnc.consent.testkit;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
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
import java.util.TreeSet;

/**
 * Java 26 shippability scorer (ADR-0021 zero-Python compliant parity with {@code tools/score.py}).
 * Computes cumulative per-version P0 pass rate, weighted score (P0=3, P1=2, P2=1),
 * and gate checks from Cucumber JSON results and {@code gates.json}.
 */
public final class ShippabilityScoreCalculator {

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final List<String> FAMILIES = List.of("opf", "cbdc", "lend", "evpnc", "den", "msf");
    private static final List<String> ADM_PHASES = List.of("prelim", "a", "b", "c", "d", "e", "f", "g", "h");

    private ShippabilityScoreCalculator() {
    }

    public static void main(String[] args) throws IOException {
        Path gatesPath = Path.of("gates.json");
        Path mdOut = null;
        Path jsonOut = null;
        boolean byPhase = false;
        List<Path> inputs = new ArrayList<>();

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--gates".equals(arg) && i + 1 < args.length) {
                gatesPath = Path.of(args[++i]);
            } else if ("--md".equals(arg) && i + 1 < args.length) {
                mdOut = Path.of(args[++i]);
            } else if ("--json".equals(arg) && i + 1 < args.length) {
                jsonOut = Path.of(args[++i]);
            } else if ("--by-phase".equals(arg)) {
                byPhase = true;
            } else if (!arg.startsWith("--")) {
                inputs.add(Path.of(arg));
            }
        }
        if (inputs.isEmpty()) {
            throw new IllegalArgumentException("At least one Cucumber JSON result path is required");
        }

        List<ScenarioResult> results = new ArrayList<>();
        for (Path input : inputs) {
            results.addAll(parseCucumberJson(input));
        }

        JsonNode gatesNode = Files.isRegularFile(gatesPath)
                ? MAPPER.readTree(Files.readString(gatesPath, StandardCharsets.UTF_8))
                : MAPPER.createObjectNode();

        Map<String, List<VersionScore>> report = compute(results, gatesNode);
        Map<String, List<PhaseScore>> phaseReport = byPhase ? computeByPhase(results) : Map.of();
        String markdown = renderMarkdown(report, phaseReport, byPhase);
        System.out.println(markdown);

        if (mdOut != null) {
            if (mdOut.getParent() != null) {
                Files.createDirectories(mdOut.getParent());
            }
            Files.writeString(mdOut, markdown, StandardCharsets.UTF_8);
        }
        if (jsonOut != null) {
            if (jsonOut.getParent() != null) {
                Files.createDirectories(jsonOut.getParent());
            }
            MAPPER.writeValue(jsonOut.toFile(), report);
        }
    }

    public static List<ScenarioResult> parseCucumberJson(Path path) throws IOException {
        JsonNode root = MAPPER.readTree(Files.readString(path, StandardCharsets.UTF_8));
        List<ScenarioResult> out = new ArrayList<>();
        for (JsonNode feat : root) {
            Set<String> ftags = extractTags(feat.get("tags"));
            JsonNode elements = feat.get("elements");
            if (elements == null || !elements.isArray()) {
                continue;
            }
            for (JsonNode el : elements) {
                String type = el.path("type").asText("");
                if (type.toLowerCase(java.util.Locale.ROOT).startsWith("background")) {
                    continue;
                }
                Set<String> tags = new LinkedHashSet<>(ftags);
                tags.addAll(extractTags(el.get("tags")));
                List<String> stepStatuses = new ArrayList<>();
                for (JsonNode step : el.path("steps")) {
                    stepStatuses.add(step.path("result").path("status").asText("untested"));
                }
                String status;
                if (!stepStatuses.isEmpty() && stepStatuses.stream().allMatch("passed"::equals)) {
                    status = "passed";
                } else if (stepStatuses.stream().anyMatch(s ->
                        Set.of("failed", "undefined", "pending", "ambiguous", "error").contains(s))) {
                    status = "failed";
                } else {
                    status = "not_run";
                }
                out.add(new ScenarioResult(el.path("name").asText(""), Set.copyOf(tags), status));
            }
        }
        return out;
    }

    public static Map<String, List<VersionScore>> compute(List<ScenarioResult> results, JsonNode gatesRoot) {
        Map<String, List<TaggedScenario>> byFamily = new LinkedHashMap<>();
        for (String fam : FAMILIES) {
            byFamily.put(fam, new ArrayList<>());
        }
        for (ScenarioResult sr : results) {
            String fam = FAMILIES.stream().filter(f -> sr.tags().contains("@" + f)).findFirst().orElse(null);
            String ver = sr.tags().stream()
                    .filter(t -> t.startsWith("@mvp-v"))
                    .map(t -> t.substring("@mvp-v".length()))
                    .findFirst()
                    .orElse(null);
            String priority = sr.tags().contains("@p0") ? "@p0" : (sr.tags().contains("@p1") ? "@p1" : "@p2");
            if (fam != null && ver != null) {
                byFamily.get(fam).add(new TaggedScenario(ver, priority, sr.status(), sr.name()));
            }
        }

        Map<String, List<VersionScore>> report = new LinkedHashMap<>();
        for (String fam : FAMILIES) {
            List<TaggedScenario> list = byFamily.get(fam);
            Set<String> versions = new TreeSet<>(Comparator.comparingInt(ShippabilityScoreCalculator::versionKey));
            for (TaggedScenario ts : list) {
                versions.add(ts.version());
            }
            JsonNode famGates = gatesRoot.path(fam);
            boolean gatesOk = famGates.path("ci_green").asBoolean(false)
                    && famGates.path("coverage_85").asBoolean(false)
                    && famGates.path("no_critical_dependabot").asBoolean(false);

            List<VersionScore> famReport = new ArrayList<>();
            for (String v : versions) {
                int vKey = versionKey(v);
                List<TaggedScenario> sc = list.stream().filter(ts -> versionKey(ts.version()) <= vKey).toList();
                long totalWeight = sc.stream().mapToLong(ts -> weight(ts.priority())).sum();
                long passedWeight = sc.stream()
                        .filter(ts -> "passed".equals(ts.status()))
                        .mapToLong(ts -> weight(ts.priority()))
                        .sum();
                List<TaggedScenario> p0 = sc.stream().filter(ts -> "@p0".equals(ts.priority())).toList();
                long p0Passed = p0.stream().filter(ts -> "passed".equals(ts.status())).count();
                long executed = sc.stream().filter(ts -> !"not_run".equals(ts.status())).count();

                boolean p0Ok = p0.isEmpty() || p0Passed == p0.size();
                boolean scoreOk = totalWeight > 0L && (passedWeight * 100L) >= (90L * totalWeight);
                boolean shippable = p0Ok && scoreOk && gatesOk;

                double scorePct = totalWeight == 0L ? 0.0 : round1(100.0 * passedWeight / totalWeight);
                double p0Pct = p0.isEmpty() ? 100.0 : round1(100.0 * p0Passed / p0.size());

                famReport.add(new VersionScore(
                        "v" + v, sc.size(), (int) executed, p0.size(), p0Pct, scorePct, gatesOk, shippable));
            }
            report.put(fam, famReport);
        }
        return report;
    }

    public static Map<String, List<PhaseScore>> computeByPhase(List<ScenarioResult> results) {
        Map<String, Map<String, long[]>> agg = new LinkedHashMap<>();
        for (String fam : FAMILIES) {
            agg.put(fam, new LinkedHashMap<>());
        }
        for (ScenarioResult sr : results) {
            String fam = FAMILIES.stream().filter(f -> sr.tags().contains("@" + f)).findFirst().orElse(null);
            if (fam == null) {
                continue;
            }
            String phase = sr.tags().stream()
                    .filter(t -> t.startsWith("@adm-"))
                    .map(t -> t.substring("@adm-".length()))
                    .findFirst()
                    .orElse("mvp");
            String priority = sr.tags().contains("@p0") ? "@p0" : (sr.tags().contains("@p1") ? "@p1" : "@p2");
            long w = weight(priority);
            long[] bucket = agg.get(fam).computeIfAbsent(phase, ignored -> new long[4]);
            bucket[0] += 1L;
            bucket[2] += w;
            if ("passed".equals(sr.status())) {
                bucket[1] += 1L;
                bucket[3] += w;
            }
        }

        Map<String, List<PhaseScore>> out = new LinkedHashMap<>();
        List<String> phaseOrder = new ArrayList<>();
        phaseOrder.add("mvp");
        phaseOrder.addAll(ADM_PHASES);
        for (String fam : FAMILIES) {
            Map<String, long[]> famMap = agg.get(fam);
            if (famMap.isEmpty()) {
                continue;
            }
            List<PhaseScore> rows = new ArrayList<>();
            for (String phase : phaseOrder) {
                long[] b = famMap.get(phase);
                if (b != null) {
                    double pct = b[2] == 0L ? 0.0 : round1(100.0 * b[3] / b[2]);
                    rows.add(new PhaseScore(phase, (int) b[0], (int) b[1], pct));
                }
            }
            out.put(fam, List.copyOf(rows));
        }
        return out;
    }

    public static String renderMarkdown(Map<String, List<VersionScore>> report) {
        return renderMarkdown(report, Map.of(), false);
    }

    public static String renderMarkdown(
            Map<String, List<VersionScore>> report,
            Map<String, List<PhaseScore>> phaseReport,
            boolean includeByPhase) {
        StringBuilder sb = new StringBuilder();
        sb.append("| Family | Version | Scenarios (cum.) | Executed | P0 | P0 pass | Weighted score | Gates | "
                + "Shippable |\n");
        sb.append("|---|---|---|---|---|---|---|---|---|\n");
        List<String> workOrder = new ArrayList<>();
        for (Map.Entry<String, List<VersionScore>> e : report.entrySet()) {
            String firstNonShippable = null;
            for (VersionScore r : e.getValue()) {
                if (firstNonShippable == null && !r.shippable()) {
                    firstNonShippable = r.version();
                }
                sb.append(String.format(
                        java.util.Locale.ROOT,
                        "| %s | %s | %d | %d | %d | %.1f%% | %.1f%% | %s | %s |\n",
                        e.getKey().toUpperCase(java.util.Locale.ROOT),
                        r.version(),
                        r.scenarios(),
                        r.executed(),
                        r.p0(),
                        r.p0PassPct(),
                        r.weightedScorePct(),
                        r.gatesOk() ? "ok" : "NOT MET",
                        r.shippable() ? "YES" : "no"));
            }
            if (!e.getValue().isEmpty()) {
                workOrder.add("- " + e.getKey().toUpperCase(java.util.Locale.ROOT)
                        + ": lowest non-shippable version = "
                        + (firstNonShippable != null ? firstNonShippable : "none (all shippable)"));
            }
        }
        if (!workOrder.isEmpty()) {
            sb.append("\nWork order (lowest version to shippable first):\n");
            for (String line : workOrder) {
                sb.append(line).append('\n');
            }
        }
        if (includeByPhase) {
            sb.append("\nScore by TOGAF ADM phase (all versions):\n\n");
            sb.append("| Family | ADM phase | Scenarios | Passed | Weighted score |\n");
            sb.append("|---|---|---|---|---|\n");
            for (Map.Entry<String, List<PhaseScore>> e : phaseReport.entrySet()) {
                for (PhaseScore p : e.getValue()) {
                    sb.append(String.format(
                            java.util.Locale.ROOT,
                            "| %s | %s | %d | %d | %.1f%% |\n",
                            e.getKey().toUpperCase(java.util.Locale.ROOT),
                            p.phase(),
                            p.scenarios(),
                            p.passed(),
                            p.weightedScorePct()));
                }
            }
        }
        return sb.toString();
    }

    private static Set<String> extractTags(JsonNode tagsNode) {
        Set<String> out = new LinkedHashSet<>();
        if (tagsNode != null && tagsNode.isArray()) {
            for (JsonNode t : tagsNode) {
                String raw = t.isObject() ? t.path("name").asText("") : t.asText("");
                if (!raw.isEmpty()) {
                    out.add(raw.startsWith("@") ? raw : "@" + raw);
                }
            }
        }
        return out;
    }

    private static int weight(String priority) {
        if ("@p0".equals(priority)) {
            return 3;
        }
        if ("@p1".equals(priority)) {
            return 2;
        }
        return 1;
    }

    private static int versionKey(String v) {
        String[] parts = v.split("\\.");
        int major = parts.length > 0 ? Integer.parseInt(parts[0]) : 0;
        int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
        return major * 1000 + minor;
    }

    private static double round1(double val) {
        return Math.round(val * 10.0) / 10.0;
    }

    public record ScenarioResult(String name, Set<String> tags, String status) {
    }

    private record TaggedScenario(String version, String priority, String status, String name) {
    }

    public record VersionScore(
            String version,
            int scenarios,
            int executed,
            int p0,
            @JsonProperty("p0_pass_pct") double p0PassPct,
            @JsonProperty("weighted_score_pct") double weightedScorePct,
            @JsonProperty("gates_ok") boolean gatesOk,
            boolean shippable) {
    }

    public record PhaseScore(
            @JsonProperty("adm_phase") String phase,
            int scenarios,
            int passed,
            @JsonProperty("weighted_score_pct") double weightedScorePct) {
    }
}
