package com.evpnc.consent.testkit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Executable EV-J1 user journey test: OIDC sign-in, consent grant + signed receipt,
 * and Plug&amp;Charge decision evaluation against the live compose stack or an in-process
 * WireMock contract server for offline CI parity.
 */
class EvJ1ConsentToPncJourneyTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path FEATURE_PATH = Path.of("features/journeys/ev_j1_consent_to_pnc.feature");
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final String DEFAULT_TENANT_ID = "tr-evpnc-emsp-01";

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

        if (isLiveJourneyMode()) {
            String oidcUrl = stripTrailingSlash(envOrDefault("CON_OIDC_URL", "http://127.0.0.1:18100"));
            String registryUrl = stripTrailingSlash(envOrDefault("CON_REGISTRY_URL", "http://127.0.0.1:18101"));
            String decisionUrl = stripTrailingSlash(envOrDefault("CON_DECISION_URL", "http://127.0.0.1:18100"));
            Credentials creds = resolveLiveCredentials();
            executeEvJ1Journey(
                    oidcUrl,
                    registryUrl,
                    decisionUrl,
                    creds.username(),
                    creds.password(),
                    creds.tenantId());
            return;
        }

        WireMockServer server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        server.start();
        try {
            String baseUrl = "http://localhost:" + server.port();
            stubEvJ1Contract(server, baseUrl);
            executeEvJ1Journey(baseUrl, baseUrl, baseUrl, "operator", "stub-pass", DEFAULT_TENANT_ID);
        } finally {
            server.stop();
        }
    }

    private static void executeEvJ1Journey(
            String oidcUrl,
            String registryUrl,
            String decisionUrl,
            String username,
            String password,
            String tenantId) throws IOException, InterruptedException {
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
        String jwt = obtainBearerJwt(client, oidcUrl, username, password, tenantId);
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

        // 4. Retrieve signed ES256 consent receipt for the grant.
        HttpRequest receiptRequest = HttpRequest.newBuilder()
                .uri(URI.create(registryUrl + "/v1/grants/" + grantId + "/receipt"))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + jwt)
                .header("X-Tenant-Id", tenantId)
                .GET()
                .build();
        HttpResponse<String> receiptResponse = client.send(receiptRequest, HttpResponse.BodyHandlers.ofString());
        assertThat(receiptResponse.statusCode())
                .as("GET /v1/grants/%s/receipt must return 200: %s", grantId, receiptResponse.body())
                .isEqualTo(200);
        JsonNode receiptJson = MAPPER.readTree(receiptResponse.body());
        assertThat(hasSignedReceipt(receiptJson))
                .as("Signed receipt payload must be present in %s", receiptResponse.body())
                .isTrue();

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

        // 6. Also evaluate via colon alias endpoint /v1/decisions:evaluate and assert ALLOW.
        HttpResponse<String> aliasResponse = postJson(
                client, decisionUrl + "/v1/decisions:evaluate", jwt, tenantId, null, evaluatePayload);
        assertThat(aliasResponse.statusCode())
                .as("Authenticated POST /v1/decisions:evaluate must return 200: %s", aliasResponse.body())
                .isEqualTo(200);
        JsonNode aliasJson = MAPPER.readTree(aliasResponse.body());
        assertThat(aliasJson.path("outcome").asText(""))
                .as("Decision outcome on /v1/decisions:evaluate for consented driver")
                .isEqualTo("ALLOW");
    }

    private static void stubEvJ1Contract(WireMockServer server, String baseUrl) {
        String grantId = UUID.randomUUID().toString();
        String discoveryBody = "{\"issuer\":\"" + baseUrl
                + "\",\"token_endpoint\":\"" + baseUrl + "/oauth/token\"}";
        String receiptBody = "{\"schema\":\"ISO/IEC TS 27560\",\"grantId\":\"" + grantId
                + "\",\"jws\":{\"alg\":\"ES256\",\"signature\":\"stub-es256-signature\"}}";

        server.stubFor(get(urlEqualTo("/.well-known/openid-configuration"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(discoveryBody)));
        server.stubFor(post(urlEqualTo("/oauth/token"))
                .withRequestBody(containing("\"username\":\"operator\""))
                .withRequestBody(containing("\"password\":\"stub-pass\""))
                .withRequestBody(containing("\"tenant_id\":\"" + DEFAULT_TENANT_ID + "\""))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"access_token\":\"stub.jwt.token\",\"token_type\":\"Bearer\"}")));
        server.stubFor(post(urlEqualTo("/v1/grants"))
                .withHeader("Authorization", matching("Bearer .+"))
                .withHeader("X-Tenant-Id", equalTo(DEFAULT_TENANT_ID))
                .withHeader("Idempotency-Key", matching(".+"))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"grantId\":\"" + grantId + "\",\"status\":\"ACTIVE\"}")));
        server.stubFor(get(urlPathMatching("/v1/grants/.+/receipt"))
                .withHeader("Authorization", matching("Bearer .+"))
                .withHeader("X-Tenant-Id", equalTo(DEFAULT_TENANT_ID))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(receiptBody)));
        server.stubFor(post(urlEqualTo("/v1/decisions/evaluate"))
                .atPriority(2)
                .willReturn(aResponse().withStatus(401).withHeader("WWW-Authenticate", "Bearer")));
        server.stubFor(post(urlEqualTo("/v1/decisions/evaluate"))
                .atPriority(1)
                .withHeader("Authorization", matching("Bearer .+"))
                .withHeader("X-Tenant-Id", equalTo(DEFAULT_TENANT_ID))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"outcome\":\"ALLOW\",\"failClosed\":false}")));
        server.stubFor(post(urlEqualTo("/v1/decisions:evaluate"))
                .withHeader("Authorization", matching("Bearer .+"))
                .withHeader("X-Tenant-Id", equalTo(DEFAULT_TENANT_ID))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"outcome\":\"ALLOW\",\"failClosed\":false}")));
    }

    private static boolean isLiveJourneyMode() {
        String liveFlag = System.getenv("CON_LIVE_JOURNEY");
        if (liveFlag != null && "true".equalsIgnoreCase(liveFlag.trim())) {
            return true;
        }
        return isNonBlank(System.getenv("CON_REGISTRY_URL"))
                || isNonBlank(System.getenv("CON_DECISION_URL"));
    }

    private static Credentials resolveLiveCredentials() throws IOException {
        String envUser = System.getenv("CON_OIDC_USERNAME");
        String envPass = System.getenv("CON_OIDC_PASSWORD");
        String authUserFile = System.getenv("AUTH_USER_FILE");
        boolean hasExplicitEnvCreds = isNonBlank(envUser) || isNonBlank(envPass);
        if (!hasExplicitEnvCreds && isNonBlank(authUserFile)) {
            String credJson = Files.readString(Path.of(authUserFile.trim()));
            JsonNode node = MAPPER.readTree(credJson);
            String fileUser = nonBlankOrDefault(node.path("username").asText(""), "operator");
            String filePass = node.path("password").asText("");
            String fileTenant = nonBlankOrDefault(node.path("tenantId").asText(""), DEFAULT_TENANT_ID);
            String tenantId = envOrDefault("CON_TENANT_ID", fileTenant);
            return new Credentials(fileUser, filePass, tenantId);
        }
        String username = envOrDefault("CON_OIDC_USERNAME", "operator");
        String password = envOrDefault("CON_OIDC_PASSWORD", "");
        String tenantId = envOrDefault("CON_TENANT_ID", DEFAULT_TENANT_ID);
        return new Credentials(username, password, tenantId);
    }

    private static String obtainBearerJwt(
            HttpClient client,
            String oidcUrl,
            String username,
            String password,
            String tenantId) throws IOException, InterruptedException {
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
        String tokenEndpoint = resolveTokenEndpoint(oidcUrl, discoveryJson.path("token_endpoint").asText(""));

        String body = MAPPER.writeValueAsString(Map.of(
                "username", username,
                "password", password,
                "tenant_id", tenantId));
        HttpRequest tokenReq = HttpRequest.newBuilder()
                .uri(URI.create(tokenEndpoint))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> tokenResp = client.send(tokenReq, HttpResponse.BodyHandlers.ofString());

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

    private static String resolveTokenEndpoint(String oidcUrl, String rawTokenEndpoint) {
        if (rawTokenEndpoint == null || rawTokenEndpoint.isBlank()) {
            return oidcUrl + "/oauth/token";
        }
        if (rawTokenEndpoint.startsWith("/")) {
            return oidcUrl + rawTokenEndpoint;
        }
        return rawTokenEndpoint;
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
        return !json.path("jws").path("signature").asText("").isBlank()
                || !json.path("receiptJws").asText("").isBlank()
                || !json.path("jws").asText("").isBlank()
                || !json.path("signedReceipt").asText("").isBlank()
                || !json.path("signature").asText("").isBlank()
                || !json.path("receipt").path("jws").path("signature").asText("").isBlank()
                || !json.path("receipt").path("jws").asText("").isBlank()
                || !json.path("receipt").path("signature").asText("").isBlank()
                || !json.path("receipt").asText("").isBlank();
    }

    private static boolean isNonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String nonBlankOrDefault(String value, String fallback) {
        return isNonBlank(value) ? value : fallback;
    }

    private static String envOrDefault(String key, String fallback) {
        String value = System.getenv(key);
        return isNonBlank(value) ? value : fallback;
    }

    private static String stripTrailingSlash(String url) {
        if (url.endsWith("/")) {
            return url.substring(0, url.length() - 1);
        }
        return url;
    }

    private record Credentials(String username, String password, String tenantId) {
    }
}
