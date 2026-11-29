package com.minekube.connect.bedrock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.protobuf.ByteString;
import com.minekube.connect.api.player.principal.PrincipalError;
import com.minekube.connect.config.ConnectConfig;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import minekube.connect.v1alpha1.WatchServiceOuterClass.Authentication;
import minekube.connect.v1alpha1.WatchServiceOuterClass.GameProfile;
import minekube.connect.v1alpha1.WatchServiceOuterClass.Player;
import minekube.connect.v1alpha1.WatchServiceOuterClass.Session;
import minekube.connect.v1alpha1.WatchServiceOuterClass.SessionProtocol;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;

/**
 * Zero-config generation-2 consumer: no {@code public-keys} pins, verifier keys fetched from the
 * frozen metadata document at runtime.
 */
class BedrockPrincipalMetadataKeysTest {
    private static final String ISSUER = "minekube-connect-test";
    private static final String TRUST_DOMAIN = "urn:minekube:connect:test:corpus-v2";
    private static final String AUDIENCE = "urn:minekube:connect:test:bedrock-principal:v2";
    private static final String KID = "connect-v2-test";
    private static final String KEY = "diQm8c6MI-Zwn1nie8hq4wqf3mYLuI96uJBC6NHCTDg";
    private static final String METADATA_PATH =
            "/.well-known/minekube-connect/bedrock-principal-v2.json";

    @Test
    void verifiesSignedProposalUsingFetchedMetadataKeysWithoutPins() throws Exception {
        JsonObject vector = vector("valid-linked");
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setHeader("ETag", "\"v1\"")
                    .setBody(metadata(ISSUER, KID, KEY, 300, "current")));
            Instant verificationTime = verificationTime(vector);
            BedrockPrincipalKeySource keys = keys(server, vector, verificationTime);
            BedrockPrincipalConsumer consumer = new BedrockPrincipalConsumer(
                    config(Map.of()), fixedClock(verificationTime), keys);

            var principal = consumer.verify(session(vector)).orElseThrow();

            assertEquals(UUID.fromString("123e4567-e89b-12d3-a456-426614174000"),
                    principal.effectiveGameProfile().uuid());
            assertEquals("JavaOne", principal.effectiveGameProfile().name());
            assertEquals(METADATA_PATH, server.takeRequest().getPath());

            // A second, different envelope inside cache_max_age must reuse the cached document.
            assertTrue(consumer.verify(session(vector("valid-unlinked"))).isPresent());
            assertEquals(1, server.getRequestCount());
            assertEquals(BedrockPrincipalKeySource.Source.METADATA, keys.state().source());
            assertEquals(java.util.Set.of(KID), keys.state().kids());
            assertNotNull(keys.state().lastSuccess());
        }
    }

    @Test
    void failsClosedWithNamedErrorWhenMetadataIsUnreachable() throws Exception {
        JsonObject vector = vector("valid-linked");
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(503));
            Instant verificationTime = verificationTime(vector);
            BedrockPrincipalKeySource keys = keys(server, vector, verificationTime);
            BedrockPrincipalConsumer consumer = new BedrockPrincipalConsumer(
                    config(Map.of()), fixedClock(verificationTime), keys);

            BedrockPrincipalAdmissionException error = assertThrows(
                    BedrockPrincipalAdmissionException.class,
                    () -> consumer.verify(session(vector)));

            assertEquals(PrincipalError.METADATA_UNAVAILABLE, error.error());
            assertEquals(1, server.getRequestCount());
            assertEquals(BedrockPrincipalKeySource.Source.NONE, keys.state().source());
        }
    }

    @Test
    void refreshesWhenEnvelopeAdvertisesAnUncachedKid() throws Exception {
        JsonObject vector = vector("valid-linked");
        try (MockWebServer server = new MockWebServer()) {
            // The first document is valid and fresh but describes a key id the envelope does not
            // use; the envelope's kid is the rotation signal that forces one bounded refresh.
            server.enqueue(new MockResponse().setBody(metadata(ISSUER, "retired-kid", KEY, 300, "previous")));
            server.enqueue(new MockResponse().setBody(metadata(ISSUER, KID, KEY, 300, "current")));
            Instant verificationTime = verificationTime(vector);
            BedrockPrincipalKeySource keys = keys(server, vector, verificationTime);
            BedrockPrincipalConsumer consumer = new BedrockPrincipalConsumer(
                    config(Map.of()), fixedClock(verificationTime), keys);

            assertTrue(consumer.verify(session(vector)).isPresent());

            assertEquals(2, server.getRequestCount());
            assertEquals(java.util.Set.of(KID), keys.state().kids());
        }
    }

    @Test
    void revalidatesWithIfNoneMatchAfterCacheMaxAge() throws Exception {
        JsonObject linked = vector("valid-linked");
        JsonObject unlinked = vector("valid-unlinked");
        Instant verificationTime = verificationTime(linked);
        AtomicReference<Instant> now = new AtomicReference<>(verificationTime);
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                    .setHeader("ETag", "\"abc\"")
                    .setBody(metadata(ISSUER, KID, KEY, 1, "current")));
            server.enqueue(new MockResponse().setResponseCode(304).setHeader("ETag", "\"abc\""));
            BedrockPrincipalKeySource keys = new BedrockPrincipalKeySource(
                    config(Map.of()), httpsClient(server), now::get);
            BedrockPrincipalConsumer consumer = new BedrockPrincipalConsumer(
                    config(Map.of()), fixedClock(verificationTime), keys);

            assertTrue(consumer.verify(session(linked)).isPresent());
            assertEquals(1, server.getRequestCount());

            now.set(now.get().plusSeconds(2));
            assertTrue(consumer.verify(session(unlinked)).isPresent());

            server.takeRequest();
            RecordedRequest revalidation = server.takeRequest();
            assertEquals("\"abc\"", revalidation.getHeader("If-None-Match"));
            assertEquals(2, server.getRequestCount());
        }
    }

    @Test
    void staticPinsRemainAuthoritativeAndNeverFetch() throws Exception {
        JsonObject vector = vector("valid-linked");
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(metadata(ISSUER, KID, KEY, 300, "current")));
            Instant verificationTime = verificationTime(vector);
            ConnectConfig pinned = config(Map.of(KID, KEY));
            BedrockPrincipalKeySource keys = keys(server, pinned, verificationTime);
            BedrockPrincipalConsumer consumer = new BedrockPrincipalConsumer(
                    config(Map.of(KID, KEY)), fixedClock(verificationTime), keys);

            assertTrue(consumer.verify(session(vector)).isPresent());

            assertEquals(0, server.getRequestCount());
            assertEquals(BedrockPrincipalKeySource.Source.STATIC_PINS, keys.state().source());
        }
    }

    @Test
    void rejectsMetadataWhoseTrustScopeDisagreesWithConfiguration() throws Exception {
        JsonObject vector = vector("valid-linked");
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(metadata("other-issuer", KID, KEY, 300, "current")));
            Instant verificationTime = verificationTime(vector);
            BedrockPrincipalConsumer consumer = new BedrockPrincipalConsumer(
                    config(Map.of()), fixedClock(verificationTime),
                    keys(server, vector, verificationTime));

            BedrockPrincipalAdmissionException error = assertThrows(
                    BedrockPrincipalAdmissionException.class,
                    () -> consumer.verify(session(vector)));
            assertEquals(PrincipalError.METADATA_UNAVAILABLE, error.error());
        }
    }

    @Test
    void revokedMetadataKeyIsNeverInstalled() throws Exception {
        JsonObject vector = vector("valid-linked");
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(metadata(ISSUER, KID, KEY, 300, "revoked")));
            Instant verificationTime = verificationTime(vector);
            BedrockPrincipalConsumer consumer = new BedrockPrincipalConsumer(
                    config(Map.of()), fixedClock(verificationTime),
                    keys(server, vector, verificationTime));

            BedrockPrincipalAdmissionException error = assertThrows(
                    BedrockPrincipalAdmissionException.class,
                    () -> consumer.verify(session(vector)));
            assertEquals(PrincipalError.METADATA_UNAVAILABLE, error.error());
        }
    }

    @Test
    void metadataFetchIsBoundedToFiveSeconds() throws Exception {
        JsonObject vector = vector("valid-linked");
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                    .setBody(metadata(ISSUER, KID, KEY, 300, "current"))
                    .setHeadersDelay(6, TimeUnit.SECONDS));
            Instant verificationTime = verificationTime(vector);
            BedrockPrincipalConsumer consumer = new BedrockPrincipalConsumer(
                    config(Map.of()), fixedClock(verificationTime),
                    keys(server, vector, verificationTime));

            assertTimeoutPreemptively(Duration.ofMillis(5_500), () -> {
                BedrockPrincipalAdmissionException error = assertThrows(
                        BedrockPrincipalAdmissionException.class,
                        () -> consumer.verify(session(vector)));
                assertEquals(PrincipalError.METADATA_UNAVAILABLE, error.error());
            });
        }
    }

    @Test
    void readinessBecomesReadyFromMetadataAndReportsFetchState() throws Exception {
        JsonObject vector = vector("valid-linked");
        Instant verificationTime = verificationTime(vector);
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(metadata(ISSUER, KID, KEY, 300, "current")));
            BedrockPrincipalKeySource keys = keys(server, vector, verificationTime);
            BedrockPrincipalReadiness readiness = new BedrockPrincipalReadiness(
                    config(Map.of()), fixedClock(verificationTime), keys);

            assertTrue(readiness.isReady());
            assertEquals(32, readiness.revision().length);
            assertEquals(BedrockPrincipalKeySource.Source.METADATA, readiness.trustState().source());
            assertTrue(readiness.trustState().fresh());
            assertEquals(java.util.Set.of(KID), readiness.trustState().kids());
            assertNotNull(readiness.trustState().lastSuccess());
        }

        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(503));
            BedrockPrincipalReadiness readiness = new BedrockPrincipalReadiness(
                    config(Map.of()), fixedClock(verificationTime),
                    keys(server, vector, verificationTime));

            assertFalse(readiness.isReady());
            assertEquals(BedrockPrincipalKeySource.Source.NONE, readiness.trustState().source());
            assertTrue(readiness.trustState().kids().isEmpty());
        }
    }

    @Test
    void capabilityStillRequiresGenerationTwoRequire() throws Exception {
        JsonObject vector = vector("valid-linked");
        Instant verificationTime = verificationTime(vector);
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(metadata(ISSUER, KID, KEY, 300, "current")));
            ConnectConfig config = config(Map.of());
            set(config.getBedrockPrincipal(), "mode", "warn");
            BedrockPrincipalReadiness readiness = new BedrockPrincipalReadiness(
                    config, fixedClock(verificationTime), keys(server, vector, verificationTime));

            assertFalse(readiness.isReady());
        }
    }

    private BedrockPrincipalKeySource keys(
            MockWebServer server, JsonObject vector, Instant verificationTime) {
        return keys(server, config(Map.of()), verificationTime);
    }

    private BedrockPrincipalKeySource keys(
            MockWebServer server, ConnectConfig config, Instant verificationTime) {
        return new BedrockPrincipalKeySource(
                config, httpsClient(server), () -> verificationTime);
    }

    private static Clock fixedClock(Instant instant) {
        return Clock.fixed(instant, ZoneOffset.UTC);
    }

    private static Instant verificationTime(JsonObject vector) {
        return Instant.ofEpochSecond(vector.get("verification_time_unix").getAsLong());
    }

    private static ConnectConfig config(Map<String, String> pins) {
        ConnectConfig config = new ConnectConfig();
        Object principal = config.getBedrockPrincipal();
        set(principal, "configGeneration", 2);
        set(principal, "mode", "require");
        set(principal, "issuer", ISSUER);
        set(principal, "trustDomain", TRUST_DOMAIN);
        set(principal, "audience", AUDIENCE);
        set(principal, "metadataOrigin", "https://metadata.example");
        set(principal, "publicKeys", pins);
        return config;
    }

    private static String metadata(
            String issuer, String kid, String x, int cacheSeconds, String state) {
        return "{"
                + "\"issuer\":\"" + issuer + "\","
                + "\"trust_domain\":\"" + TRUST_DOMAIN + "\","
                + "\"audience\":\"" + AUDIENCE + "\","
                + "\"cache_max_age_seconds\":" + cacheSeconds + ","
                + "\"keys\":[{"
                + "\"kid\":\"" + kid + "\","
                + "\"kty\":\"OKP\","
                + "\"crv\":\"Ed25519\","
                + "\"alg\":\"EdDSA\","
                + "\"use\":\"sig\","
                + "\"x\":\"" + x + "\","
                + "\"state\":\"" + state + "\""
                + "}]"
                + "}";
    }

    private static Session session(JsonObject vector) {
        JsonObject context = vector.getAsJsonObject("trusted_context");
        return Session.newBuilder()
                .setId(context.get("connect_session_id").getAsString())
                .setPlayer(Player.newBuilder()
                        .setAddr("127.0.0.1")
                        .setProfile(GameProfile.newBuilder()
                                .setId("00000000-0000-0000-0000-000000000099")
                                .setName("UntrustedCarrier")))
                .setAuth(Authentication.newBuilder().setPassthrough(false))
                .setProtocol(SessionProtocol.SESSION_PROTOCOL_BEDROCK)
                .setEndpointId(context.get("endpoint_id").getAsString())
                .setOrganizationId(context.get("organization_id").getAsString())
                .setConnectSessionNonce(ByteString.copyFrom(Base64.getUrlDecoder()
                        .decode(context.get("connect_session_nonce").getAsString())))
                .setSourceProtocolVersion(context.get("source_protocol_version").getAsInt())
                .setPolicyRevision(context.get("policy_revision").getAsLong())
                .setSignedBedrockPrincipalV2(ByteString.copyFromUtf8(
                        vector.get("compact_jws").getAsString()))
                .build();
    }

    private static JsonObject vector(String name) {
        try (var reader = new InputStreamReader(Objects.requireNonNull(
                BedrockPrincipalMetadataKeysTest.class.getResourceAsStream(
                        "/bedrock-principal-v2/core-vectors.json")), StandardCharsets.UTF_8)) {
            for (var value : JsonParser.parseReader(reader).getAsJsonArray()) {
                if (name.equals(value.getAsJsonObject().get("name").getAsString())) {
                    return value.getAsJsonObject();
                }
            }
            throw new AssertionError("missing vector " + name);
        } catch (java.io.IOException error) {
            throw new AssertionError(error);
        }
    }

    private static OkHttpClient httpsClient(MockWebServer server) {
        return new OkHttpClient.Builder().addInterceptor(chain -> {
            Request request = chain.request();
            String path = request.url().encodedPath();
            if (request.url().encodedQuery() != null) {
                path += "?" + request.url().encodedQuery();
            }
            return new OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS)
                    .followRedirects(false).build()
                    .newCall(request.newBuilder().url(server.url(path)).build()).execute();
        }).build();
    }

    private static void set(Object target, String name, Object value) {
        try {
            var field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }
}
