package com.minekube.connect.bedrock;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.protobuf.ByteString;
import com.minekube.connect.api.logger.ConnectLogger;
import com.minekube.connect.api.player.principal.PrincipalError;
import com.minekube.connect.config.ConnectConfig;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import minekube.connect.v1alpha1.WatchServiceOuterClass.Authentication;
import minekube.connect.v1alpha1.WatchServiceOuterClass.GameProfile;
import minekube.connect.v1alpha1.WatchServiceOuterClass.Player;
import minekube.connect.v1alpha1.WatchServiceOuterClass.Session;
import minekube.connect.v1alpha1.WatchServiceOuterClass.SessionProtocol;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Zero-config generation-2 consumer: no {@code public-keys} pins, verifier keys fetched from the
 * frozen metadata document by a background refresh that the join path never waits for.
 */
class BedrockPrincipalMetadataKeysTest {
    private static final String ISSUER = "minekube-connect-test";
    private static final String TRUST_DOMAIN = "urn:minekube:connect:test:corpus-v2";
    private static final String AUDIENCE = "urn:minekube:connect:test:bedrock-principal:v2";
    private static final String KID = "connect-v2-test";
    private static final String KEY = "diQm8c6MI-Zwn1nie8hq4wqf3mYLuI96uJBC6NHCTDg";
    private static final String OTHER_KEY = key((byte) 7);
    private static final String METADATA_PATH =
            "/.well-known/minekube-connect/bedrock-principal-v2.json";
    private static final Duration PROMPT = Duration.ofMillis(500);

    private final JsonObject linked = vector("valid-linked");
    private final JsonObject unlinked = vector("valid-unlinked");
    private final Instant verificationTime = verificationTime(linked);
    private final AtomicReference<Instant> now = new AtomicReference<>(verificationTime);
    private final ConnectLogger logger = mock(ConnectLogger.class);
    private final List<BedrockPrincipalKeySource> sources = new ArrayList<>();

    @AfterEach
    void closeSources() {
        sources.forEach(BedrockPrincipalKeySource::close);
    }

    @Test
    void verifiesSignedProposalUsingFetchedMetadataKeysWithoutPins() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setHeader("ETag", "\"v1\"")
                    .setBody(metadata(300, entry(KID, KEY, "current"))));
            BedrockPrincipalKeySource keys = backgroundKeys(server, config(Map.of()));
            assertTrue(keys.awaitUsable(Duration.ofSeconds(5)));
            BedrockPrincipalConsumer consumer = consumer(keys);

            var principal = consumer.verify(session(linked)).orElseThrow();

            assertEquals(UUID.fromString("123e4567-e89b-12d3-a456-426614174000"),
                    principal.effectiveGameProfile().uuid());
            assertEquals("JavaOne", principal.effectiveGameProfile().name());
            assertEquals(METADATA_PATH, server.takeRequest().getPath());

            // A second, different envelope inside cache_max_age reuses the cached document.
            assertTrue(consumer.verify(session(unlinked)).isPresent());
            assertEquals(1, server.getRequestCount());
            assertEquals(BedrockPrincipalKeySource.Source.METADATA, keys.state().source());
            assertEquals(Set.of(KID), keys.state().kids());
            assertNotNull(keys.state().lastSuccess());
            verify(logger, times(1)).info(contains("verifier keys obtained"), any(Object[].class));
        }
    }

    @Test
    void failsClosedWithNamedErrorAndRateLimitedWarningWhenMetadataIsUnreachable()
            throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(503));
            server.enqueue(new MockResponse().setResponseCode(503));
            ManualScheduler scheduler = new ManualScheduler();
            BedrockPrincipalKeySource keys = keys(server, config(Map.of()), scheduler);
            BedrockPrincipalConsumer consumer = consumer(keys);

            assertEquals(PrincipalError.METADATA_UNAVAILABLE, rejection(consumer, linked));
            scheduler.runImmediate();

            assertEquals(PrincipalError.METADATA_UNAVAILABLE, rejection(consumer, linked));
            assertEquals(1, server.getRequestCount());
            assertEquals(BedrockPrincipalKeySource.Source.NONE, keys.state().source());
            verify(logger, times(1)).warn(anyString(), contains("HTTP 503"), anyString());

            // The retry is backed off, and a second failure inside the warning interval is silent.
            now.set(now.get().plusSeconds(6));
            assertFalse(keys.usable());
            scheduler.runImmediate();
            assertEquals(2, server.getRequestCount());
            verify(logger, times(1)).warn(anyString(), any(Object[].class));
            verify(logger, never()).info(anyString(), any(Object[].class));
        }
    }

    @Test
    void joinPathNeverWaitsForTheNetwork() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            // Cold: the only response is slow. The join fails fast instead of waiting for it.
            server.enqueue(new MockResponse()
                    .setBody(metadata(1, entry(KID, KEY, "current")))
                    .setHeadersDelay(2, TimeUnit.SECONDS));
            BedrockPrincipalKeySource cold = backgroundKeys(server, config(Map.of()));
            BedrockPrincipalConsumer coldConsumer = consumer(cold);
            assertTimeoutPreemptively(PROMPT, () -> assertEquals(
                    PrincipalError.METADATA_UNAVAILABLE, rejection(coldConsumer, linked)));
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS),
                    "the cold join must still schedule a background fetch");
        }

        try (MockWebServer server = new MockWebServer()) {
            // Warm: a due refresh is slow, yet joins keep verifying from the snapshot meanwhile.
            server.enqueue(new MockResponse().setBody(metadata(1, entry(KID, KEY, "current"))));
            server.enqueue(new MockResponse()
                    .setBody(metadata(1, entry(KID, KEY, "current")))
                    .setHeadersDelay(2, TimeUnit.SECONDS));
            BedrockPrincipalKeySource warm = backgroundKeys(server, config(Map.of()));
            assertTrue(warm.awaitUsable(Duration.ofSeconds(5)));
            now.set(now.get().plusSeconds(2));
            BedrockPrincipalConsumer consumer = consumer(warm);

            assertTimeoutPreemptively(PROMPT,
                    () -> assertTrue(consumer.verify(session(linked)).isPresent()));
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS));
            assertNotNull(server.takeRequest(1, TimeUnit.SECONDS),
                    "the due document is refreshed in the background");
            assertTimeoutPreemptively(PROMPT,
                    () -> assertTrue(consumer.verify(session(unlinked)).isPresent()));
        }
    }

    @Test
    void unknownKidRefreshesInTheBackgroundAndIsRateLimited() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            // The first document is valid but lacks the envelope's kid; the kid is the rotation
            // signal for one bounded background refresh.
            server.enqueue(new MockResponse()
                    .setBody(metadata(300, entry("retired-kid", OTHER_KEY, "previous"))));
            server.enqueue(new MockResponse()
                    .setBody(metadata(300, entry(KID, KEY, "current"))));
            server.enqueue(new MockResponse()
                    .setBody(metadata(300, entry(KID, KEY, "current"))));
            ManualScheduler scheduler = new ManualScheduler();
            BedrockPrincipalKeySource keys = keys(server, config(Map.of()), scheduler);
            assertFalse(keys.usable());
            scheduler.runImmediate();

            // Fetched moments ago: no second fetch is forced yet, and this join fails TRUST.
            assertEquals(PrincipalError.TRUST, rejection(consumer(keys), linked));
            assertEquals(0, scheduler.immediateCount());

            now.set(now.get().plusSeconds(6));
            assertEquals(PrincipalError.TRUST, rejection(consumer(keys), linked));
            assertEquals(1, scheduler.immediateCount());
            scheduler.runImmediate();
            assertEquals(2, server.getRequestCount());

            assertTrue(consumer(keys).verify(session(linked)).isPresent());
            assertEquals(Set.of(KID), keys.state().kids());

            // A further unknown kid right after a forced refresh does not fetch again.
            now.set(now.get().plusSeconds(6));
            assertNull(keys.resolve("unknown-kid"));
            scheduler.runImmediate();
            assertEquals(3, server.getRequestCount());
            now.set(now.get().plusSeconds(1));
            assertNull(keys.resolve("unknown-kid"));
            assertEquals(0, scheduler.immediateCount());
        }
    }

    @Test
    void revalidatesWithIfNoneMatchAfterCacheMaxAgeWhileStillServingTheSnapshot()
            throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                    .setHeader("ETag", "\"abc\"")
                    .setBody(metadata(1, entry(KID, KEY, "current"))));
            server.enqueue(new MockResponse().setResponseCode(304).setHeader("ETag", "\"abc\""));
            ManualScheduler scheduler = new ManualScheduler();
            BedrockPrincipalKeySource keys = keys(server, config(Map.of()), scheduler);
            BedrockPrincipalConsumer consumer = consumer(keys);
            assertFalse(keys.usable());
            scheduler.runImmediate();
            assertTrue(consumer.verify(session(linked)).isPresent());
            assertEquals(Duration.ofSeconds(1), scheduler.lastDelay(),
                    "the background refresh is scheduled at cache expiry");

            now.set(now.get().plusSeconds(2));
            assertTrue(consumer.verify(session(unlinked)).isPresent());
            scheduler.runImmediate();

            server.takeRequest();
            RecordedRequest revalidation = server.takeRequest();
            assertEquals("\"abc\"", revalidation.getHeader("If-None-Match"));
            assertEquals(2, server.getRequestCount());
            assertTrue(keys.state().fresh());
        }
    }

    @Test
    void keepsLastGoodKeysOnlyForTheBoundedStaleWindow() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(metadata(300, entry(KID, KEY, "current"))));
            for (int i = 0; i < 4; i++) server.enqueue(new MockResponse().setResponseCode(503));
            ManualScheduler scheduler = new ManualScheduler();
            BedrockPrincipalKeySource keys = keys(server, config(Map.of()), scheduler);
            assertFalse(keys.usable());
            scheduler.runImmediate();

            now.set(verificationTime.plusSeconds(300 + 600 - 1));
            assertTrue(keys.usable(), "a due document stays usable inside the stale window");
            scheduler.runImmediate();
            assertTrue(keys.usable(), "a failed refresh keeps the last good keys");
            verify(logger).warn(anyString(), contains("HTTP 503"), contains("last good keys"));

            now.set(verificationTime.plusSeconds(300 + 600));
            assertFalse(keys.usable());
            assertEquals(PrincipalError.METADATA_UNAVAILABLE, rejection(consumer(keys), linked));
        }
    }

    @Test
    void staticPinsRemainAuthoritativeAndNeverFetch() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(metadata(300, entry(KID, KEY, "current"))));
            ManualScheduler scheduler = new ManualScheduler();
            ConnectConfig pinned = config(Map.of(KID, KEY));
            BedrockPrincipalKeySource keys = keys(server, pinned, scheduler);
            BedrockPrincipalConsumer consumer = new BedrockPrincipalConsumer(
                    pinned, fixedClock(verificationTime), keys);

            assertTrue(consumer.verify(session(linked)).isPresent());
            assertTrue(keys.awaitUsable(Duration.ofSeconds(5)));

            assertEquals(0, scheduler.scheduled.size());
            assertEquals(0, server.getRequestCount());
            assertEquals(BedrockPrincipalKeySource.Source.STATIC_PINS, keys.state().source());
        }
    }

    @Test
    void rejectsMetadataWhoseTrustScopeDisagreesWithConfiguration() throws Exception {
        assertDocumentRejected(metadata("other-issuer", 300, entry(KID, KEY, "current")),
                "scope mismatch");
    }

    @Test
    void rejectsDuplicateKidsAcrossAllEntries() throws Exception {
        assertDocumentRejected(metadata(300,
                entry(KID, KEY, "current"), entry(KID, OTHER_KEY, "revoked")),
                "duplicate kid");
        assertDocumentRejected(metadata(300,
                entry("other-kid", OTHER_KEY, "current"),
                entry(KID, KEY, "revoked"), entry(KID, KEY, "retired-in-a-future-version")),
                "duplicate kid");
    }

    @Test
    void revokedMetadataKeyIsNeverInstalled() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(metadata(300, entry(KID, KEY, "revoked"))));
            ManualScheduler scheduler = new ManualScheduler();
            BedrockPrincipalKeySource keys = keys(server, config(Map.of()), scheduler);
            assertFalse(keys.usable());
            scheduler.runImmediate();

            assertEquals(PrincipalError.METADATA_UNAVAILABLE, rejection(consumer(keys), linked));
            verify(logger).warn(anyString(), contains("no usable key"), anyString());
        }
    }

    @Test
    void revokedKeyFailsTrustWhileAnotherKeyIsCurrent() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(metadata(300,
                    entry("k1", OTHER_KEY, "current"), entry(KID, KEY, "revoked"))));
            ManualScheduler scheduler = new ManualScheduler();
            BedrockPrincipalKeySource keys = keys(server, config(Map.of()), scheduler);
            assertFalse(keys.usable());
            scheduler.runImmediate();
            assertTrue(keys.usable());

            // The envelope is signed with the revoked key: TRUST, never verified.
            assertEquals(PrincipalError.TRUST, rejection(consumer(keys), linked));
            assertEquals(Set.of("k1"), keys.state().kids());
        }
    }

    @Test
    void skipsEntriesOfUnknownStateOrKeyTypeWithoutRejectingTheDocument() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(metadata(300,
                    entry("future-state", OTHER_KEY, "staged"),
                    "{\"kid\":\"future-type\",\"kty\":\"EC\",\"crv\":\"P-256\",\"alg\":\"ES256\","
                            + "\"use\":\"sig\",\"x\":\"not-an-ed25519-key\",\"state\":\"current\"}",
                    entry(KID, KEY, "current"))));
            server.enqueue(new MockResponse().setBody(metadata(300,
                    entry("future-state", OTHER_KEY, "staged"))));
            ManualScheduler scheduler = new ManualScheduler();
            BedrockPrincipalKeySource keys = keys(server, config(Map.of()), scheduler);
            assertFalse(keys.usable());
            scheduler.runImmediate();

            assertTrue(consumer(keys).verify(session(linked)).isPresent());
            assertEquals(Set.of(KID), keys.state().kids());

            // A document left with no installable key is not a usable trust source.
            now.set(now.get().plusSeconds(301));
            keys.usable();
            scheduler.runImmediate();
            assertFalse(keys.usable());
        }
    }

    @Test
    void metadataFetchIsBoundedToFiveSecondsByTheProductionClient() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                    .setBody(metadata(300, entry(KID, KEY, "current")))
                    .setHeadersDelay(6, TimeUnit.SECONDS));
            ManualScheduler scheduler = new ManualScheduler();
            BedrockPrincipalKeySource keys = keys(server, config(Map.of()), scheduler);
            assertFalse(keys.usable());

            assertTimeoutPreemptively(Duration.ofMillis(5_500), scheduler::runImmediate);

            assertFalse(keys.usable());
            verify(logger).warn(anyString(), contains("fetch failed"), anyString());
        }
    }

    @Test
    void redirectsAreNeverFollowed() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(302)
                    .setHeader("Location", "/elsewhere.json"));
            server.enqueue(new MockResponse().setBody(metadata(300, entry(KID, KEY, "current"))));
            ManualScheduler scheduler = new ManualScheduler();
            BedrockPrincipalKeySource keys = keys(server, config(Map.of()), scheduler);
            assertFalse(keys.usable());
            scheduler.runImmediate();

            assertFalse(keys.usable());
            assertEquals(1, server.getRequestCount());
            verify(logger).warn(anyString(), contains("HTTP 302"), anyString());
        }
    }

    @Test
    void readinessRevisionIsStableAcrossAKeyRotation() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(metadata(300, entry(KID, KEY, "current"))));
            server.enqueue(new MockResponse().setBody(metadata(300,
                    entry("rotated", OTHER_KEY, "current"), entry(KID, KEY, "previous"))));
            server.enqueue(new MockResponse().setBody(metadata(300,
                    entry("rotated", OTHER_KEY, "current"))));
            ManualScheduler scheduler = new ManualScheduler();
            BedrockPrincipalKeySource keys = keys(server, config(Map.of()), scheduler);
            BedrockPrincipalReadiness readiness = new BedrockPrincipalReadiness(
                    config(Map.of()), fixedClock(verificationTime), keys);
            assertFalse(readiness.isReady());
            scheduler.runImmediate();
            byte[] before = readiness.revision();
            assertEquals(32, before.length);

            for (int rotation = 0; rotation < 2; rotation++) {
                now.set(now.get().plusSeconds(301));
                assertTrue(readiness.isReady());
                scheduler.runImmediate();
                assertArrayEquals(before, readiness.revision());
            }
            assertEquals(Set.of("rotated"), keys.state().kids());

            BedrockPrincipalReadiness pinned = new BedrockPrincipalReadiness(
                    config(Map.of(KID, KEY)), fixedClock(verificationTime), keys);
            assertFalse(Arrays.equals(before, pinned.revision()),
                    "static-pin revisions keep hashing the pins");
        }
    }

    @Test
    void readinessAdvertisesAfterBoundedWarmUpAndReportsFetchState() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(metadata(300, entry(KID, KEY, "current"))));
            BedrockPrincipalKeySource keys = backgroundKeys(server, config(Map.of()));
            BedrockPrincipalReadiness readiness = new BedrockPrincipalReadiness(
                    config(Map.of()), fixedClock(verificationTime), keys);

            assertTrue(readiness.advertise(BedrockPrincipalReadiness.Transport.WATCH));
            assertTrue(readiness.isReady());
            assertEquals(32, readiness.revision().length);
            assertEquals(BedrockPrincipalKeySource.Source.METADATA, readiness.trustState().source());
            assertTrue(readiness.trustState().fresh());
            assertEquals(Set.of(KID), readiness.trustState().kids());
            assertNotNull(readiness.trustState().lastSuccess());
        }
    }

    @Test
    void withheldCapabilityWarnsOnceWhenKeysArriveLater() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(503));
            server.enqueue(new MockResponse().setBody(metadata(300, entry(KID, KEY, "current"))));
            BedrockPrincipalKeySource keys = backgroundKeys(server, config(Map.of()));
            BedrockPrincipalReadiness readiness = new BedrockPrincipalReadiness(
                    config(Map.of()), fixedClock(verificationTime), keys);

            assertFalse(readiness.advertise(BedrockPrincipalReadiness.Transport.LIBP2P));
            assertEquals(BedrockPrincipalKeySource.Source.NONE, readiness.trustState().source());

            now.set(now.get().plusSeconds(6));
            assertTrue(keys.awaitUsable(Duration.ofSeconds(5)));
            verify(logger, times(1)).warn(
                    contains("advertised after the next reconnect"), eq("[LIBP2P]"));
            assertTrue(readiness.advertise(BedrockPrincipalReadiness.Transport.LIBP2P));
        }
    }

    @Test
    void withheldCapabilityIsTrackedPerTransport() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(503));
            server.enqueue(new MockResponse().setBody(metadata(300, entry(KID, KEY, "current"))));
            BedrockPrincipalKeySource keys = backgroundKeys(server, config(Map.of()));
            BedrockPrincipalReadiness readiness = new BedrockPrincipalReadiness(
                    config(Map.of()), fixedClock(verificationTime), keys);

            assertFalse(readiness.advertise(BedrockPrincipalReadiness.Transport.WATCH));
            // A libp2p registration that advertised must not clear the Watch's withheld state.
            keys.capabilityAdvertised(BedrockPrincipalReadiness.Transport.LIBP2P, true);

            now.set(now.get().plusSeconds(6));
            assertTrue(keys.awaitUsable(Duration.ofSeconds(5)));
            verify(logger, times(1)).warn(
                    contains("advertised after the next reconnect"), eq("[WATCH]"));
        }
    }

    @Test
    void readinessRefreshFlagsAdvertisementsThatNoLongerMatchKeyAvailability() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(503));
            server.enqueue(new MockResponse().setBody(metadata(300, entry(KID, KEY, "current"))));
            for (int i = 0; i < 4; i++) server.enqueue(new MockResponse().setResponseCode(503));
            BedrockPrincipalKeySource keys = backgroundKeys(server, config(Map.of()));
            BedrockPrincipalReadiness readiness = new BedrockPrincipalReadiness(
                    config(Map.of()), fixedClock(verificationTime), keys);
            BedrockPrincipalReadiness.Transport watch = BedrockPrincipalReadiness.Transport.WATCH;

            assertFalse(readiness.refresh(watch), "nothing advertised yet: nothing to redo");
            assertFalse(readiness.advertise(watch));
            assertFalse(readiness.refresh(watch));

            // Keys arrive after the registration withheld v2: up-flip.
            now.set(now.get().plusSeconds(6));
            assertTrue(keys.awaitUsable(Duration.ofSeconds(5)));
            assertTrue(readiness.refresh(watch));
            assertTrue(readiness.advertise(watch));
            assertFalse(readiness.refresh(watch));
            assertFalse(readiness.refresh(BedrockPrincipalReadiness.Transport.LIBP2P));

            // Refreshes keep failing until the stale window closes: down-flip.
            now.set(now.get().plusSeconds(300 + 600));
            assertTrue(readiness.refresh(watch));
        }
    }

    @Test
    void closeStopsBackgroundRefreshAndTheNextUseRestartsIt() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(metadata(300, entry(KID, KEY, "current"))));
            server.enqueue(new MockResponse().setBody(metadata(300, entry(KID, KEY, "current"))));
            List<ScheduledExecutorService> created = new ArrayList<>();
            BedrockPrincipalKeySource keys = keys(server, config(Map.of()), () -> {
                ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1);
                created.add(executor);
                return executor;
            });
            assertTrue(keys.awaitUsable(Duration.ofSeconds(5)));

            keys.close();

            assertTrue(created.get(0).isShutdown());
            assertEquals(BedrockPrincipalKeySource.Source.NONE, keys.state().source());
            assertTrue(keys.awaitUsable(Duration.ofSeconds(5)));
            assertEquals(2, created.size());
            assertEquals(2, server.getRequestCount());
        }
    }

    @Test
    void capabilityStillRequiresGenerationTwoRequire() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(metadata(300, entry(KID, KEY, "current"))));
            ConnectConfig config = config(Map.of());
            set(config.getBedrockPrincipal(), "mode", "warn");
            ManualScheduler scheduler = new ManualScheduler();
            BedrockPrincipalReadiness readiness = new BedrockPrincipalReadiness(
                    config, fixedClock(verificationTime), keys(server, config, scheduler));

            assertFalse(readiness.advertise(BedrockPrincipalReadiness.Transport.WATCH));
            assertEquals(0, scheduler.scheduled.size(), "a non-require config never fetches");
            assertEquals(0, server.getRequestCount());
        }
    }

    private void assertDocumentRejected(String document, String reason) throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(document));
            ManualScheduler scheduler = new ManualScheduler();
            BedrockPrincipalKeySource keys = keys(server, config(Map.of()), scheduler);
            assertFalse(keys.usable());
            scheduler.runImmediate();

            assertFalse(keys.usable());
            assertEquals(PrincipalError.METADATA_UNAVAILABLE, rejection(consumer(keys), linked));
            verify(logger).warn(anyString(), contains(reason), anyString());
            org.mockito.Mockito.clearInvocations(logger);
        }
    }

    private PrincipalError rejection(BedrockPrincipalConsumer consumer, JsonObject vector) {
        return assertThrows(BedrockPrincipalAdmissionException.class,
                () -> consumer.verify(session(vector))).error();
    }

    private BedrockPrincipalConsumer consumer(BedrockPrincipalKeySource keys) {
        return new BedrockPrincipalConsumer(config(Map.of()), fixedClock(verificationTime), keys);
    }

    /** Production refresh thread; only the clock is controlled. */
    private BedrockPrincipalKeySource backgroundKeys(MockWebServer server, ConnectConfig config) {
        return keys(server, config, () -> new ScheduledThreadPoolExecutor(1));
    }

    private BedrockPrincipalKeySource keys(
            MockWebServer server, ConnectConfig config, ManualScheduler scheduler) {
        return keys(server, config, () -> scheduler);
    }

    private BedrockPrincipalKeySource keys(
            MockWebServer server, ConnectConfig config,
            java.util.function.Supplier<ScheduledExecutorService> scheduler) {
        BedrockPrincipalKeySource keys = new BedrockPrincipalKeySource(
                () -> config, routedTo(server), logger, now::get, scheduler);
        sources.add(keys);
        return keys;
    }

    /**
     * Routes the configured HTTPS origin to the mock server with an application interceptor only.
     * The source derives its production client (call timeout, no redirects) from this one, so the
     * tests exercise exactly those settings.
     */
    private static OkHttpClient routedTo(MockWebServer server) {
        return new OkHttpClient.Builder().addInterceptor(chain -> chain.proceed(
                chain.request().newBuilder()
                        .url(server.url(chain.request().url().encodedPath()))
                        .build())).build();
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

    private static String metadata(int cacheSeconds, String... entries) {
        return metadata(ISSUER, cacheSeconds, entries);
    }

    private static String metadata(String issuer, int cacheSeconds, String... entries) {
        return "{"
                + "\"issuer\":\"" + issuer + "\","
                + "\"trust_domain\":\"" + TRUST_DOMAIN + "\","
                + "\"audience\":\"" + AUDIENCE + "\","
                + "\"cache_max_age_seconds\":" + cacheSeconds + ","
                + "\"keys\":[" + String.join(",", entries) + "]"
                + "}";
    }

    private static String entry(String kid, String x, String state) {
        return "{"
                + "\"kid\":\"" + kid + "\","
                + "\"kty\":\"OKP\","
                + "\"crv\":\"Ed25519\","
                + "\"alg\":\"EdDSA\","
                + "\"use\":\"sig\","
                + "\"x\":\"" + x + "\","
                + "\"state\":\"" + state + "\""
                + "}";
    }

    private static String key(byte fill) {
        byte[] raw = new byte[32];
        Arrays.fill(raw, fill);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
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

    private static void set(Object target, String name, Object value) {
        try {
            var field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    /**
     * Deterministic refresh scheduler: records every scheduled refresh and runs the immediate ones
     * only when the test asks, on the test thread.
     */
    private static final class ManualScheduler extends ScheduledThreadPoolExecutor {
        private final List<Task> scheduled = new ArrayList<>();

        private ManualScheduler() {
            super(1);
        }

        @Override
        public synchronized ScheduledFuture<?> schedule(
                Runnable command, long delay, TimeUnit unit) {
            Task task = new Task(command, Duration.ofNanos(unit.toNanos(delay)));
            scheduled.add(task);
            return task;
        }

        synchronized long immediateCount() {
            return scheduled.stream().filter(Task::runnableNow).count();
        }

        Duration lastDelay() {
            synchronized (this) {
                return scheduled.get(scheduled.size() - 1).delay;
            }
        }

        void runImmediate() {
            List<Task> due;
            synchronized (this) {
                due = scheduled.stream().filter(Task::runnableNow).toList();
                scheduled.removeAll(due);
            }
            due.forEach(task -> {
                task.done = true;
                task.command.run();
            });
        }
    }

    private static final class Task implements ScheduledFuture<Object> {
        private final Runnable command;
        private final Duration delay;
        private volatile boolean cancelled;
        private volatile boolean done;

        private Task(Runnable command, Duration delay) {
            this.command = command;
            this.delay = delay;
        }

        private boolean runnableNow() {
            return !cancelled && !done && delay.isZero();
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert(delay);
        }

        @Override
        public int compareTo(Delayed other) {
            return Long.compare(getDelay(TimeUnit.NANOSECONDS),
                    other.getDelay(TimeUnit.NANOSECONDS));
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            cancelled = true;
            return !done;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public boolean isDone() {
            return done || cancelled;
        }

        @Override
        public Object get() {
            return null;
        }

        @Override
        public Object get(long timeout, TimeUnit unit) {
            return null;
        }
    }
}
