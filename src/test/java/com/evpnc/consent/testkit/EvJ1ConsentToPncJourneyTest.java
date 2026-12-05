package com.evpnc.consent.testkit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Executable EV-J1 user journey test: OIDC sign-in, consent grant + signed receipt,
 * and Plug&amp;Charge decision evaluation against the running local compose stack.
 */
class EvJ1ConsentToPncJourneyTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path FEATURE_PATH = Path.of("features/journeys/ev_j1_consent_to_pnc.feature");
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    @Test
    void driverGrantsConsentAndPlugAndChargeSessionIsAllowed() throws IOException, InterruptedException {
        FeatureParser.FeatureDocument doc = FeatureParser.parse(FEATURE_PATH);
        assertThat(doc.featureTags()).containsExactlyInAnyOrder("mvp", "evpnc", "EV-J1");
        assertThat(doc.scenarios()).hasSize(1);

        FeatureParser.ScenarioSpec scenario = doc.scenarios().get(0);
        assertThat(scenario.name()).isEqualTo("Driver grants consent and Plug&Charge session is allowed");
        assertThat(scenario.tags()).containsExactlyInAnyOrder(
                "mvp", "evpnc", "EV-J1", "p0", "e2e", "smoke", "mvp-v0.1");
        assertThat(scenario.steps()).hasSize(7);

        String oidcUrl = stripTrailingSlash(envOrDefault("CON_OIDC_URL", "http://127.0.0.1:18100"));
        String registryUrl = stripTrailingSlash(envOrDefault("CON_REGISTRY_URL", "http://127.0.0.1:18101"));
        String decisionUrl = stripTrailingSlash(envOrDefault("CON_DECISION_URL", "http://127.0.0.1:18100"));
        String tenantId = envOrDefault("CON_TENANT_ID", "tr-evpnc-emsp-01");
        String username = envOrDefault("CON_OIDC_USERNAME", "evpnc-operator");
        String password = envOrDefault("CON_OIDC_PASSWORD", "evpnc-local-pass");

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .build();

        String evaluatePayload = buildEvaluatePayload();

        // 1. Unauthenticated evaluate call must be rejected with HTTP 401.
        HttpResponse<String> unauthResponse = postJson(
                client, decisionUrl + "/v1/decisions/evaluate", null, tenantId, null, evaluatePayload);
        assertThat(unauthResponse.statusCode())
                .as("Unauthenticated POST /v1/decisions/evaluate must return 401")
                .isEqualTo(401);

        // 2. Discover OIDC token endpoint and obtain Bearer JWT for the driver/operator.
        String jwt = obtainBearerJwt(client, oidcUrl, username, password);
        assertThat(jwt).as("OIDC access token must be a non-blank JWT").isNotBlank();
        assertThat(jwt.split("\\.")).hasSize(3);

        // 3. Grant consent in registry and assert 201 with grantId.
        String grantPayload = buildGrantPayload();
        HttpResponse<String> grantResponse = postJson(
                client,
                registryUrl + "/v1/grants",
                jwt,
                tenantId,
                "evj1-" + UUID.randomUUID(),
                grantPayload);
        assertThat(grantResponse.statusCode())
                .as("POST /v1/grants must return 201: %s", grantResponse.body())
                .isEqualTo(201);
        JsonNode grantJson = MAPPER.readTree(grantResponse.body());
        String grantId = grantJson.path("grantId").asText("");
        assertThat(grantId).as("grantId in POST /v1/grants response").isNotBlank();

        // 4. Retrieve signed consent receipt for the grant.
        HttpRequest receiptRequest = HttpRequest.newBuilder()
                .uri(URI.create(registryUrl + "/v1/grants/" + grantId + "/receipt"))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + jwt)
                .header("X-Tenant-Id", tenantId)
                .GET()
                .build();
        HttpResponse<String> receiptResponse = client.send(receiptRequest, HttpResponse.BodyHandlers.ofString());
        if (receiptResponse.statusCode() == 200) {
            JsonNode receiptJson = MAPPER.readTree(receiptResponse.body());
            assertThat(hasSignedReceipt(receiptJson))
                    .as("Signed receipt payload must be present in %s", receiptResponse.body())
                    .isTrue();
        } else {
            assertThat(hasSignedReceipt(grantJson))
                    .as("GET /v1/grants/%s/receipt returned %s and grant response had no signed receipt: %s",
                            grantId, receiptResponse.statusCode(), grantResponse.body())
                    .isTrue();
        }

        // 5. Evaluate consent in decision service and assert ALLOW.
        HttpResponse<String> decisionResponse = postJson(
                client, decisionUrl + "/v1/decisions/evaluate", jwt, tenantId, null, evaluatePayload);
        assertThat(decisionResponse.statusCode())
                .as("Authenticated POST /v1/decisions/evaluate must return 200: %s", decisionResponse.body())
                .isEqualTo(200);
        JsonNode decisionJson = MAPPER.readTree(decisionResponse.body());
        assertThat(decisionJson.path("outcome").asText(""))
                .as("Decision outcome for consented driver")
                .isEqualTo("ALLOW");
    }

    private static String obtainBearerJwt(
            HttpClient client, String oidcUrl, String username, String password)
            throws IOException, InterruptedException {
        HttpRequest discoveryReq = HttpRequest.newBuilder()
                .uri(URI.create(oidcUrl + "/.well-known/openid-configuration"))
                .timeout(REQUEST_TIMEOUT)
                .GET()
                .build();
        HttpResponse<String> discoveryResp = client.send(discoveryReq, HttpResponse.BodyHandlers.ofString());
        assertThat(discoveryResp.statusCode())
                .as("GET /.well-known/openid-configuration must return 200: %s", discoveryResp.body())
                .isEqualTo(200);
        JsonNode discoveryJson = MAPPER.readTree(discoveryResp.body());
        String tokenEndpoint = discoveryJson.path("token_endpoint").asText("");
        if (tokenEndpoint.isBlank()) {
            tokenEndpoint = oidcUrl + "/oauth/token";
        }

        HttpResponse<String> tokenResp;
        if (tokenEndpoint.endsWith("/api/authenticate")) {
            String body = MAPPER.writeValueAsString(Map.of("username", username, "password", password));
            HttpRequest tokenReq = HttpRequest.newBuilder()
                    .uri(URI.create(tokenEndpoint))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            tokenResp = client.send(tokenReq, HttpResponse.BodyHandlers.ofString());
        } else {
            String form = "grant_type=password"
                    + "&username=" + urlEncode(username)
                    + "&password=" + urlEncode(password);
            HttpRequest tokenReq = HttpRequest.newBuilder()
                    .uri(URI.create(tokenEndpoint))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build();
            tokenResp = client.send(tokenReq, HttpResponse.BodyHandlers.ofString());
        }

        assertThat(tokenResp.statusCode())
                .as("Token endpoint %s must return 200: %s", tokenEndpoint, tokenResp.body())
                .isEqualTo(200);
        JsonNode tokenJson = MAPPER.readTree(tokenResp.body());
        String accessToken = tokenJson.path("access_token").asText("");
        if (accessToken.isBlank()) {
            accessToken = tokenJson.path("id_token").asText("");
        }
        return accessToken;
    }

    private static HttpResponse<String> postJson(
            HttpClient client,
            String url,
            String bearerToken,
            String tenantId,
            String idempotencyKey,
            String jsonBody) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("X-Tenant-Id", tenantId)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody));
        if (bearerToken != null && !bearerToken.isBlank()) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String buildGrantPayload() throws IOException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("driverRef", "driver-evj1-1");
        payload.put("hubId", "hubject");
        payload.put("purposeCode", "charging-authorisation");
        payload.put("dataCategories", List.of("emaid", "session_cdr"));
        payload.put("source", "MOBILE_APP");
        payload.put("collectionMethod", "IN_APP_EXPLICIT");
        payload.put("language", "en");
        payload.put("noticeVersion", "v1");
        payload.put("noticeContentHash", "sha256-evj1");
        return MAPPER.writeValueAsString(payload);
    }

    private static String buildEvaluatePayload() throws IOException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("driverRef", "driver-evj1-1");
        payload.put("hubId", "hubject");
        payload.put("purposeCode", "charging-authorisation");
        payload.put("requestedDataCategories", List.of("emaid"));
        return MAPPER.writeValueAsString(payload);
    }

    private static boolean hasSignedReceipt(JsonNode json) {
        return !json.path("jws").asText("").isBlank()
                || !json.path("receiptJws").asText("").isBlank()
                || !json.path("signedReceipt").asText("").isBlank()
                || !json.path("signature").asText("").isBlank()
                || !json.path("receipt").path("jws").asText("").isBlank()
                || !json.path("receipt").path("signature").asText("").isBlank()
                || !json.path("receipt").asText("").isBlank();
    }

    private static String envOrDefault(String key, String fallback) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? fallback : value;
    }

    private static String stripTrailingSlash(String url) {
        if (url.endsWith("/")) {
            return url.substring(0, url.length() - 1);
        }
        return url;
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
