package com.minekube.connect.bedrock;

import com.google.gson.Gson;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.minekube.connect.api.logger.ConnectLogger;
import com.minekube.connect.config.ConfigHolder;
import com.minekube.connect.config.ConnectConfig;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Runtime source of generation-2 verifier keys.
 *
 * <p>When {@code bedrock-principal.public-keys} is populated it is the only trust source: nothing
 * is fetched and the pins win. When the map is empty the frozen metadata document at
 * {@code metadata-origin + metadata-path} is fetched over HTTPS by one background daemon thread,
 * cached for the advertised {@code cache_max_age_seconds}, revalidated with its {@code ETag}, and
 * refreshed periodically so an idle connector keeps its keys.
 *
 * <p>The join path ({@link #resolve}, {@link #usable}) only reads the published immutable
 * {@link Snapshot}; it never performs or waits for network I/O. A due or missing document, or an
 * envelope {@code kid} the snapshot does not contain, only schedules a rate-limited background
 * refresh. A failed refresh keeps the last good key set for a bounded stale window; once that
 * window closes the connector has no usable trust material and fails closed. Only
 * {@link #awaitUsable} blocks, and only off the join path before a capability advertisement.
 */
@Singleton
public final class BedrockPrincipalKeySource implements AutoCloseable {

    /** Where the keys currently accepted by the connector came from. */
    public enum Source {
        /** Locally configured {@code public-keys} pins. */
        STATIC_PINS,
        /** The generation-2 metadata document. */
        METADATA,
        /** No usable trust source has been configured or fetched. */
        NONE
    }

    /** Privacy-safe diagnostics view: source, last successful validation, and the trusted kid set. */
    public record TrustState(Source source, Instant lastSuccess, boolean fresh, Set<String> kids) {
        private static final TrustState NONE = new TrustState(Source.NONE, null, false, Set.of());

        public TrustState {
            Objects.requireNonNull(source, "source");
            kids = Collections.unmodifiableSet(new LinkedHashSet<>(Objects.requireNonNull(kids, "kids")));
        }

        static TrustState none() {
            return NONE;
        }
    }

    /** Upper bound for the blocking warm-up before a capability advertisement. */
    static final Duration MAX_WARM_UP = Duration.ofSeconds(5);

    private static final Gson GSON = new Gson();
    private static final int METADATA_CALL_TIMEOUT_SECONDS = 5;
    private static final int METADATA_BODY_LIMIT_BYTES = 64 * 1024;
    private static final int METADATA_MAX_KEYS = 16;
    private static final int METADATA_DEFAULT_CACHE_SECONDS = 300;
    private static final int METADATA_MAX_CACHE_SECONDS = 300;
    private static final int METADATA_MAX_STALE_SECONDS = 600;
    /** Minimum spacing of fetches triggered by an unknown kid, and the first failure retry. */
    private static final int REFRESH_INTERVAL_SECONDS = 5;
    private static final int MAX_RETRY_SECONDS = 60;
    private static final Duration WARNING_INTERVAL = Duration.ofMinutes(5);

    private final Supplier<ConnectConfig> config;
    private final OkHttpClient httpClient;
    private final ConnectLogger logger;
    private final Supplier<Instant> now;
    private final Supplier<ScheduledExecutorService> schedulerFactory;

    /** The only state the join path reads. Replaced atomically, never mutated. */
    private volatile Snapshot snapshot;

    // Background refresh bookkeeping, guarded by this. No I/O ever runs under this monitor.
    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> pending;
    private boolean inFlight;
    private long completedAttempts;
    private long generation;
    private int failures;
    private Instant retryNotBefore = Instant.MIN;
    private Instant forcedNotBefore = Instant.MIN;
    private Instant lastWarning;
    private Set<String> announcedKids = Set.of();
    private final Set<BedrockPrincipalReadiness.Transport> capabilityWithheld =
            EnumSet.noneOf(BedrockPrincipalReadiness.Transport.class);

    /**
     * Injection seam used by the plugin. The config is resolved lazily from {@link ConfigHolder} so
     * this source can be constructed by the (config-agnostic) parent injector before
     * {@code ConnectPlatform.init()} loads the configuration.
     */
    @Inject
    public BedrockPrincipalKeySource(
            ConfigHolder configHolder,
            @Named("defaultHttpClient") OkHttpClient httpClient,
            ConnectLogger logger) {
        this(Objects.requireNonNull(configHolder, "configHolder")::get, httpClient, logger,
                Instant::now, BedrockPrincipalKeySource::newRefreshExecutor);
    }

    BedrockPrincipalKeySource(
            Supplier<ConnectConfig> config,
            OkHttpClient httpClient,
            ConnectLogger logger,
            Supplier<Instant> now,
            Supplier<ScheduledExecutorService> schedulerFactory) {
        this.config = Objects.requireNonNull(config, "config");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient").newBuilder()
                .callTimeout(METADATA_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
        this.logger = Objects.requireNonNull(logger, "logger");
        this.now = Objects.requireNonNull(now, "now");
        this.schedulerFactory = Objects.requireNonNull(schedulerFactory, "schedulerFactory");
    }

    /**
     * Resolver hook for the verifier: static pins first, then the published metadata snapshot.
     * Never blocks; an unknown kid schedules a rate-limited refresh and is untrusted for this join.
     */
    byte[] resolve(String kid) {
        if (kid == null) return null;
        ConfigView view = view();
        if (view == null) return null;
        if (view.hasPins()) return decodeKey(view.pins.get(kid));
        Snapshot current = current(view);
        if (current == null) return null;
        byte[] key = current.keys.get(kid);
        if (key != null) return key.clone();
        // The envelope advertises a kid the snapshot does not contain: possibly a rotation. Learn
        // it in the background; this join fails TRUST rather than waiting.
        requestRefresh(view.scope, true);
        return null;
    }

    /** True when usable trust material is held now (pins or a document inside its stale window). */
    boolean usable() {
        ConfigView view = view();
        if (view == null) return false;
        if (view.hasPins()) return view.pinsAreUsable();
        return current(view) != null;
    }

    /**
     * Bounded warm-up for a capability advertisement: waits for an in-flight fetch to complete, at
     * most {@link #MAX_WARM_UP}. Never call this on the join path.
     */
    boolean awaitUsable(Duration timeout) {
        ConfigView view = view();
        if (view == null) return false;
        if (view.hasPins()) return view.pinsAreUsable();
        if (current(view) != null) return true;
        long deadline = System.nanoTime() + Math.min(
                Objects.requireNonNull(timeout, "timeout").toNanos(), MAX_WARM_UP.toNanos());
        synchronized (this) {
            long attempts = completedAttempts;
            while (inFlight && completedAttempts == attempts) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                try {
                    TimeUnit.NANOSECONDS.timedWait(this, remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return current(view) != null;
    }

    /**
     * Records whether the latest advertisement on {@code transport} included v2. While one did not,
     * the first refresh that obtains keys logs once that v2 is advertised only after a reconnect.
     */
    synchronized void capabilityAdvertised(
            BedrockPrincipalReadiness.Transport transport, boolean advertised) {
        if (advertised) {
            capabilityWithheld.remove(transport);
        } else {
            capabilityWithheld.add(transport);
        }
    }

    /** Diagnostics snapshot. Never performs a fetch. */
    TrustState state() {
        ConfigView view = view();
        if (view == null) return TrustState.none();
        if (view.hasPins()) {
            return new TrustState(Source.STATIC_PINS, null, true, view.pins.keySet());
        }
        Snapshot current = snapshot;
        if (current == null || !current.scope.equals(view.scope)) return TrustState.none();
        return new TrustState(
                Source.METADATA, current.fetchedAt, !current.due(now.get()), current.keys.keySet());
    }

    /** Stops background refresh and drops the cached document. The next use starts it again. */
    @Override
    public synchronized void close() {
        generation++;
        if (pending != null) pending.cancel(false);
        pending = null;
        if (scheduler != null) scheduler.shutdownNow();
        scheduler = null;
        snapshot = null;
        inFlight = false;
        failures = 0;
        retryNotBefore = Instant.MIN;
        forcedNotBefore = Instant.MIN;
        announcedKids = Set.of();
        capabilityWithheld.clear();
        notifyAll();
    }

    /** The snapshot for the configured scope when still inside its stale window; schedules refreshes. */
    private Snapshot current(ConfigView view) {
        if (view.scope == null) return null;
        Snapshot current = snapshot;
        if (current == null || !current.scope.equals(view.scope)) {
            requestRefresh(view.scope, false);
            return null;
        }
        Instant time = now.get();
        if (current.due(time)) requestRefresh(view.scope, false);
        return current.usable(time) ? current : null;
    }

    private synchronized void requestRefresh(Scope scope, boolean force) {
        if (inFlight) return;
        Instant time = now.get();
        if (time.isBefore(retryNotBefore)) return;
        Snapshot current = snapshot;
        boolean matching = current != null && current.scope.equals(scope);
        if (force) {
            if (time.isBefore(forcedNotBefore)) return;
            // A document fetched moments ago already is the newest view of the rotation.
            if (matching && time.isBefore(current.fetchedAt.plusSeconds(REFRESH_INTERVAL_SECONDS))) {
                return;
            }
            forcedNotBefore = time.plusSeconds(REFRESH_INTERVAL_SECONDS);
        } else if (matching && !current.due(time)) {
            return;
        }
        schedule(0);
    }

    private synchronized void schedule(long delaySeconds) {
        if (pending != null) pending.cancel(false);
        if (scheduler == null) scheduler = schedulerFactory.get();
        if (delaySeconds == 0) inFlight = true;
        pending = scheduler.schedule(this::refresh, delaySeconds, TimeUnit.SECONDS);
    }

    /** Background task: the only code path that performs network I/O. */
    private void refresh() {
        long startedGeneration;
        Scope scope;
        Snapshot previous;
        synchronized (this) {
            inFlight = true;
            pending = null;
            startedGeneration = generation;
            ConfigView view = view();
            scope = view == null || view.hasPins() ? null : view.scope;
            previous = snapshot != null && snapshot.scope.equals(scope) ? snapshot : null;
            if (scope == null) {
                // Pins or a non-capable configuration: nothing to fetch, so the loop stops.
                finishAttempt();
                return;
            }
        }
        Snapshot fetched = null;
        String failure = null;
        try {
            fetched = fetch(scope, previous);
        } catch (MetadataException rejected) {
            failure = rejected.getMessage();
        } catch (IOException error) {
            failure = "metadata fetch failed (" + error.getClass().getSimpleName() + ")";
        } catch (RuntimeException error) {
            failure = "metadata document rejected (malformed)";
        }
        synchronized (this) {
            if (startedGeneration != generation) {
                // close() ran meanwhile: discard the result and leave the new cycle's state alone.
                return;
            }
            Instant time = now.get();
            if (fetched != null) {
                snapshot = fetched;
                failures = 0;
                retryNotBefore = Instant.MIN;
                announce(fetched, time);
                finishAttempt();
                schedule(fetched.cacheSeconds);
                return;
            }
            failures++;
            long retry = Math.min(MAX_RETRY_SECONDS,
                    (long) REFRESH_INTERVAL_SECONDS << Math.min(failures - 1, 4));
            retryNotBefore = time.plusSeconds(retry);
            warn(failure, time);
            finishAttempt();
            schedule(retry);
        }
    }

    private void finishAttempt() {
        inFlight = false;
        completedAttempts++;
        notifyAll();
    }

    private void announce(Snapshot fetched, Instant time) {
        Set<String> kids = fetched.keys.keySet();
        if (kids.isEmpty()) {
            // A well-formed document with no installable key: trust nothing, including the keys
            // of the previous document, so a revoke-all document takes effect at once.
            warn("metadata document rejected (no usable key)", time);
            announcedKids = Set.of();
            return;
        }
        if (!kids.equals(announcedKids)) {
            announcedKids = Set.copyOf(kids);
            logger.info("Bedrock principal v2 verifier keys obtained from the metadata document"
                    + " (kids: {})", String.join(", ", kids));
        }
        if (!capabilityWithheld.isEmpty()) {
            logger.warn("Bedrock principal v2 keys are now available, but the current Connect"
                    + " registration ({}) did not advertise " + BedrockPrincipalReadiness.CAPABILITY
                    + " because the key metadata was unavailable when it connected; it is"
                    + " advertised after the next reconnect", capabilityWithheld.toString());
            capabilityWithheld.clear();
        }
    }

    private void warn(String reason, Instant time) {
        if (lastWarning != null && time.isBefore(lastWarning.plus(WARNING_INTERVAL))) return;
        lastWarning = time;
        Snapshot current = snapshot;
        String fallback = current != null && current.usable(time)
                ? "keeping the last good keys until their stale window closes"
                : "Bedrock principal v2 joins fail closed with METADATA_UNAVAILABLE";
        logger.warn("Bedrock principal v2 key {}; {}", reason, fallback);
    }

    private Snapshot fetch(Scope scope, Snapshot previous) throws IOException {
        Request.Builder request = new Request.Builder().url(scope.url).get()
                .header("Accept", "application/json");
        boolean conditional = previous != null && previous.etag != null;
        if (conditional) request.header("If-None-Match", previous.etag);
        try (Response response = httpClient.newCall(request.build()).execute()) {
            Instant time = now.get();
            if (conditional && response.code() == 304) {
                return new Snapshot(scope, previous.keys, previous.etag, time, previous.cacheSeconds);
            }
            if (!response.isSuccessful()) {
                throw new MetadataException("metadata fetch failed (HTTP " + response.code() + ")");
            }
            ResponseBody body = response.body();
            if (body == null) throw new MetadataException("metadata fetch failed (empty body)");
            V2Metadata metadata = GSON.fromJson(readBody(body), V2Metadata.class);
            return validated(scope, metadata, response.header("ETag"), time);
        }
    }

    private static Snapshot validated(Scope scope, V2Metadata metadata, String etag, Instant time)
            throws MetadataException {
        if (metadata == null
                || !scope.issuer.equals(metadata.issuer)
                || !scope.trustDomain.equals(metadata.trust_domain)
                || !scope.audience.equals(metadata.audience)) {
            throw new MetadataException("metadata document rejected (scope mismatch)");
        }
        if (metadata.keys == null || metadata.keys.size() > METADATA_MAX_KEYS) {
            throw new MetadataException("metadata document rejected (key set size)");
        }
        Set<String> seen = new HashSet<>();
        Map<String, byte[]> keys = new LinkedHashMap<>();
        for (V2PublicKey key : metadata.keys) {
            // Duplicates are checked across every entry, revoked and skipped ones included, so an
            // entry can never shadow or resurrect another with the same kid.
            if (key == null || key.kid == null || key.kid.isEmpty()
                    || key.kid.getBytes(StandardCharsets.UTF_8).length > 128
                    || !seen.add(key.kid)) {
                throw new MetadataException("metadata document rejected (invalid or duplicate kid)");
            }
            Boolean installable = installable(key.state);
            // Forward compatibility: an entry of a key type or state this connector does not know
            // is skipped, never installed, and does not invalidate the other entries.
            if (installable == null || !supportedType(key)) continue;
            byte[] raw = decodeKey(key.x);
            if (raw == null) {
                throw new MetadataException("metadata document rejected (non-canonical key)");
            }
            // Revoked and disabled keys stay in the document to explain the rotation, but they are
            // never installed as verifier keys.
            if (installable) keys.put(key.kid, raw);
        }
        int cacheSeconds = metadata.cache_max_age_seconds;
        if (cacheSeconds <= 0) cacheSeconds = METADATA_DEFAULT_CACHE_SECONDS;
        cacheSeconds = Math.min(cacheSeconds, METADATA_MAX_CACHE_SECONDS);
        return new Snapshot(scope, Collections.unmodifiableMap(keys), etag, time, cacheSeconds);
    }

    /** {@code TRUE} installable, {@code FALSE} known but never installed, {@code null} unknown. */
    private static Boolean installable(String state) {
        if (state == null) return null;
        switch (state) {
            case "current":
            case "next":
            case "previous":
                return Boolean.TRUE;
            case "revoked":
            case "disabled":
                return Boolean.FALSE;
            default:
                return null;
        }
    }

    private static boolean supportedType(V2PublicKey key) {
        return "OKP".equals(key.kty) && "Ed25519".equals(key.crv)
                && "EdDSA".equals(key.alg) && "sig".equals(key.use);
    }

    private ConfigView view() {
        try {
            return ConfigView.from(Objects.requireNonNull(config.get(), "config")
                    .getBedrockPrincipal());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** Canonical unpadded base64url raw Ed25519 key, shared by pins and metadata keys. */
    private static byte[] decodeKey(String encoded) {
        if (encoded == null || encoded.isEmpty() || encoded.indexOf('=') >= 0) return null;
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(encoded);
            if (decoded.length != 32
                    || !Base64.getUrlEncoder().withoutPadding().encodeToString(decoded)
                    .equals(encoded)) {
                return null;
            }
            return decoded;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String readBody(ResponseBody body) throws IOException {
        try (InputStream input = body.byteStream();
                ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > METADATA_BODY_LIMIT_BYTES) {
                    throw new MetadataException("metadata document rejected (body exceeds limit)");
                }
                output.write(buffer, 0, read);
            }
            return output.toString(StandardCharsets.UTF_8);
        }
    }

    private static ScheduledExecutorService newRefreshExecutor() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "connect-bedrock-principal-keys");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        return executor;
    }

    /** A privacy-safe, operator-facing failure category. */
    private static final class MetadataException extends IOException {
        private MetadataException(String reason) {
            super(reason);
        }
    }

    /** The configured trust scope a document is fetched and validated for. */
    private record Scope(HttpUrl url, String issuer, String trustDomain, String audience) {
    }

    /** Closed local view of the generation-2 configuration. */
    private static final class ConfigView {
        private final Map<String, String> pins;
        private final Scope scope;

        private ConfigView(Map<String, String> pins, Scope scope) {
            this.pins = pins;
            this.scope = scope;
        }

        private static ConfigView from(ConnectConfig.BedrockPrincipalConfig config) {
            if (config == null) return null;
            Map<String, String> pins = config.getPublicKeys() == null
                    ? Map.of()
                    : config.getPublicKeys();
            // Only an exact generation-2 require configuration with a valid HTTPS origin fetches.
            HttpUrl url = BedrockPrincipalConfiguration.from(config).isCapable()
                    ? HttpUrl.parse(config.getMetadataOrigin() + config.getMetadataPath())
                    : null;
            Scope scope = url == null ? null : new Scope(
                    url, config.getIssuer(), config.getTrustDomain(), config.getAudience());
            return new ConfigView(pins, scope);
        }

        private boolean hasPins() {
            return !pins.isEmpty();
        }

        private boolean pinsAreUsable() {
            for (String encoded : pins.values()) {
                if (decodeKey(encoded) == null) return false;
            }
            return true;
        }
    }

    /** Immutable published key set; the join path reads nothing else. */
    private static final class Snapshot {
        private final Scope scope;
        private final Map<String, byte[]> keys;
        private final String etag;
        private final Instant fetchedAt;
        private final int cacheSeconds;

        private Snapshot(
                Scope scope, Map<String, byte[]> keys, String etag, Instant fetchedAt,
                int cacheSeconds) {
            this.scope = scope;
            this.keys = keys;
            this.etag = etag;
            this.fetchedAt = fetchedAt;
            this.cacheSeconds = cacheSeconds;
        }

        /** The advertised {@code cache_max_age_seconds} has elapsed: revalidation is due. */
        private boolean due(Instant time) {
            return !time.isBefore(fetchedAt.plusSeconds(cacheSeconds));
        }

        /** Keys present and the bounded stale-while-error window still open. */
        private boolean usable(Instant time) {
            return !keys.isEmpty() && time.isBefore(
                    fetchedAt.plusSeconds((long) cacheSeconds + METADATA_MAX_STALE_SECONDS));
        }
    }

    private static final class V2Metadata {
        String issuer;
        String trust_domain;
        String audience;
        int cache_max_age_seconds;
        List<V2PublicKey> keys;
    }

    private static final class V2PublicKey {
        String kid;
        String kty;
        String crv;
        String alg;
        String use;
        String x;
        String state;
    }
}
