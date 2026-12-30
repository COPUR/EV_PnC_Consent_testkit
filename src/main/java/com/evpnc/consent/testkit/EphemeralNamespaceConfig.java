package com.evpnc.consent.testkit;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Validated Twelve-Factor configuration for running CON-33 (TK-5) Gherkin conformance
 * scenarios against deployed {@code registry}, {@code decision}, Kafka, and
 * {@code EV_PNC_simulator} hub mocks inside an ephemeral Kubernetes staging namespace.
 */
public record EphemeralNamespaceConfig(
        String namespace,
        String registryUrl,
        String decisionUrl,
        String kafkaBootstrapServers,
        String simulatorHubjectUrl,
        String simulatorGireveUrl,
        String tenantId,
        String bearerToken,
        String idempotencyKey,
        Duration requestTimeout) {

    private static final Pattern EPHEMERAL_NS_PATTERN =
            Pattern.compile("^(con-e2e|evpnc-e2e)-[a-z0-9][a-z0-9-]{1,48}[a-z0-9]$");
    private static final Pattern HOST_PORT_PATTERN =
            Pattern.compile("^[a-zA-Z0-9._-]+:[0-9]{1,5}$");
    private static final Set<String> FORBIDDEN_NAMESPACES = Set.of(
            "default", "prod", "production", "kube-system", "kube-public", "kube-node-lease", "staging");
    private static final String DEFAULT_TENANT_ID = "tr-evpnc-emsp-01";
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    public EphemeralNamespaceConfig {
        validateNamespace(namespace);
        registryUrl = validateHttpUrl("E2E_REGISTRY_URL", registryUrl);
        decisionUrl = validateHttpUrl("E2E_DECISION_URL", decisionUrl);
        kafkaBootstrapServers = validateKafkaBootstrap(kafkaBootstrapServers);
        simulatorHubjectUrl = validateHttpUrl("E2E_SIMULATOR_HUBJECT_URL", simulatorHubjectUrl);
        simulatorGireveUrl = validateHttpUrl("E2E_SIMULATOR_GIREVE_URL", simulatorGireveUrl);
        tenantId = requireNonBlank("E2E_TENANT_ID", tenantId);
        idempotencyKey = requireNonBlank("E2E_IDEMPOTENCY_KEY", idempotencyKey);
        bearerToken = bearerToken == null ? "" : bearerToken.trim();
        requestTimeout = requestTimeout == null ? DEFAULT_TIMEOUT : requestTimeout;
    }

    public static EphemeralNamespaceConfig fromEnv(Map<String, String> env) {
        if (env == null) {
            throw new IllegalArgumentException("Environment map must not be null");
        }
        String namespace = env.get("E2E_K8S_NAMESPACE");
        String registryUrl = env.get("E2E_REGISTRY_URL");
        String decisionUrl = env.get("E2E_DECISION_URL");
        String kafkaBootstrap = env.get("E2E_KAFKA_BOOTSTRAP_SERVERS");
        String hubjectUrl = env.get("E2E_SIMULATOR_HUBJECT_URL");
        String gireveUrl = env.get("E2E_SIMULATOR_GIREVE_URL");
        String tenantId = nonBlankOrDefault(env.get("E2E_TENANT_ID"), DEFAULT_TENANT_ID);
        String bearerToken = env.getOrDefault("E2E_BEARER_TOKEN", "");
        String idempotencyKey = nonBlankOrDefault(
                env.get("E2E_IDEMPOTENCY_KEY"),
                "con-e2e-" + UUID.randomUUID().toString().substring(0, 8));
        Duration timeout = parseTimeout(env.get("E2E_REQUEST_TIMEOUT_SECONDS"));

        return new EphemeralNamespaceConfig(
                namespace,
                registryUrl,
                decisionUrl,
                kafkaBootstrap,
                hubjectUrl,
                gireveUrl,
                tenantId,
                bearerToken,
                idempotencyKey,
                timeout);
    }

    private static void validateNamespace(String ns) {
        if (ns == null || ns.isBlank()) {
            throw new IllegalArgumentException(
                    "E2E_K8S_NAMESPACE is required and must be an ephemeral namespace (con-e2e-* or evpnc-e2e-*)");
        }
        String normalized = ns.trim().toLowerCase(Locale.ROOT);
        if (FORBIDDEN_NAMESPACES.contains(normalized) || !EPHEMERAL_NS_PATTERN.matcher(normalized).matches()) {
            throw new IllegalArgumentException(
                    "E2E_K8S_NAMESPACE must be an ephemeral namespace matching con-e2e-* or evpnc-e2e-*, got: " + ns);
        }
    }

    private static String validateHttpUrl(String envKey, String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(envKey + " is required and must be a valid HTTP(S) URL");
        }
        String trimmed = raw.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(envKey + " is not a valid URI: " + trimmed, ex);
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException(envKey + " must use http or https scheme with a host: " + trimmed);
        }
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    private static String validateKafkaBootstrap(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("E2E_KAFKA_BOOTSTRAP_SERVERS is required (host:port list)");
        }
        String[] brokers = raw.split(",");
        for (String broker : brokers) {
            String trimmed = broker.trim();
            if (!HOST_PORT_PATTERN.matcher(trimmed).matches()) {
                throw new IllegalArgumentException(
                        "E2E_KAFKA_BOOTSTRAP_SERVERS entry must be host:port, got: " + trimmed);
            }
        }
        return raw.trim();
    }

    private static String requireNonBlank(String key, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(key + " must not be blank");
        }
        return value.trim();
    }

    private static String nonBlankOrDefault(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private static Duration parseTimeout(String rawSeconds) {
        if (rawSeconds == null || rawSeconds.isBlank()) {
            return DEFAULT_TIMEOUT;
        }
        long seconds = Long.parseLong(rawSeconds.trim());
        if (seconds <= 0 || seconds > 120) {
            throw new IllegalArgumentException("E2E_REQUEST_TIMEOUT_SECONDS must be between 1 and 120");
        }
        return Duration.ofSeconds(seconds);
    }
}
