package com.minekube.connect.bedrock;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.minekube.connect.config.ConfigHolder;
import com.minekube.connect.config.ConnectConfig;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
 * <p>When {@code bedrock-principal.public-keys} is populated it is the only trust source, exactly as
 * before this class existed: nothing is fetched and the pins win. When the map is absent the frozen
 * metadata document at {@code metadata-origin + metadata-path} is fetched over HTTPS, cached for the
 * advertised {@code cache_max_age_seconds}, revalidated with its {@code ETag}, and refreshed on its
 * own when an envelope advertises a {@code kid} the cached document does not contain.
 *
 * <p>The join path never waits longer than {@link #METADATA_CALL_TIMEOUT_SECONDS}. A failed refresh
 * keeps the last good key set for a bounded stale window; once that window closes the connector has
 * no usable trust material and fails closed instead of trusting an unbounded stale document.
 */
@Singleton
public final class BedrockPrincipalKeySource {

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

    private static final Gson GSON = new Gson();
    private static final int METADATA_CALL_TIMEOUT_SECONDS = 5;
    private static final int METADATA_BODY_LIMIT_BYTES = 64 * 1024;
    private static final int METADATA_MAX_KEYS = 16;
    private static final int METADATA_DEFAULT_CACHE_SECONDS = 300;
    private static final int METADATA_MAX_CACHE_SECONDS = 300;
    private static final int METADATA_MAX_STALE_SECONDS = 600;
    private static final int REFRESH_INTERVAL_SECONDS = 5;

    private final Supplier<ConnectConfig> config;
    private final OkHttpClient httpClient;
    private final Supplier<Instant> now;
    private RemoteKeys cached;
    private Instant forcedRefreshNotBefore = Instant.MIN;
    private Instant failureNotBefore = Instant.MIN;

    /**
     * Injection seam used by the plugin. The config is resolved lazily from {@link ConfigHolder} so
     * this source can be constructed by the (config-agnostic) parent injector before
     * {@code ConnectPlatform.init()} loads the configuration.
     */
    @Inject
    public BedrockPrincipalKeySource(
            ConfigHolder configHolder,
            @Named("defaultHttpClient") OkHttpClient httpClient) {
        this(Objects.requireNonNull(configHolder, "configHolder")::get, httpClient, Instant::now);
    }

    public BedrockPrincipalKeySource(ConnectConfig config, OkHttpClient httpClient) {
        this(constant(config), httpClient, Instant::now);
    }

    BedrockPrincipalKeySource(ConnectConfig config, OkHttpClient httpClient, Supplier<Instant> now) {
        this(constant(config), httpClient, now);
    }

    private BedrockPrincipalKeySource(
            Supplier<ConnectConfig> config, OkHttpClient httpClient, Supplier<Instant> now) {
        this.config = Objects.requireNonNull(config, "config");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient").newBuilder()
                .callTimeout(METADATA_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
        this.now = Objects.requireNonNull(now, "now");
    }

    private static Supplier<ConnectConfig> constant(ConnectConfig config) {
        Objects.requireNonNull(config, "config");
        return () -> config;
    }

    /** Resolver hook for the verifier: static pins first, then the cached metadata key set. */
    synchronized byte[] resolve(String kid) {
        if (kid == null) return null;
        Instant current = now.get();
        BedrockPrincipalConfigView principal = principal();
        if (principal == null) return null;
        if (principal.hasPins()) {
            return decodePin(principal.pins.get(kid));
        }
        if (principal.metadataUrl() == null) {
            return null;
        }
        if (cached == null || refreshDue(current, cached)) {
            cached = refresh(current, false);
        }
        byte[] key = usableKey(current, kid);
        if (key != null) return key;
        if (cached == null) return null;
        // The envelope advertises a kid the cached document does not contain: key rotation. A
        // bounded, rate-limited refresh is the only way to learn the new key.
        cached = refresh(current, true);
        return usableKey(current, kid);
    }

    /** True when this connector currently holds usable trust material (pins or a fresh-enough document). */
    synchronized boolean usable() {
        BedrockPrincipalConfigView principal = principal();
        if (principal == null) return false;
        if (principal.hasPins()) return principal.pinsAreUsable();
        if (principal.metadataUrl() == null) return false;
        Instant current = now.get();
        if (cached == null || refreshDue(current, cached)) {
            cached = refresh(current, false);
        }
        return cached != null && !cached.keys.isEmpty() && !staleExpired(current, cached);
    }

    /** Accepted verifier keys by kid. Used to keep the readiness revision honest across rotations. */
    synchronized Map<String, byte[]> trustedKeys() {
        BedrockPrincipalConfigView principal = principal();
        if (principal == null) return Map.of();
        Map<String, byte[]> keys = new LinkedHashMap<>();
        if (principal.hasPins()) {
            principal.pins.forEach((kid, encoded) -> {
                byte[] decoded = decodePin(encoded);
                if (decoded != null) keys.put(kid, decoded);
            });
            return Collections.unmodifiableMap(keys);
        }
        if (cached == null || staleExpired(now.get(), cached)) return Map.of();
        cached.keys.forEach((kid, key) -> keys.put(kid, key.clone()));
        return Collections.unmodifiableMap(keys);
    }

    /** Diagnostics snapshot. Never performs a fetch. */
    synchronized TrustState state() {
        BedrockPrincipalConfigView principal = principal();
        if (principal == null) return TrustState.none();
        if (principal.hasPins()) {
            return new TrustState(Source.STATIC_PINS, null, true, principal.pins.keySet());
        }
        if (cached == null) return TrustState.none();
        Instant current = now.get();
        return new TrustState(
                Source.METADATA, cached.lastSuccess, current.isBefore(cached.expiresAt),
                cached.keys.keySet());
    }

    private byte[] usableKey(Instant current, String kid) {
        if (cached == null || staleExpired(current, cached)) return null;
        byte[] key = cached.keys.get(kid);
        return key == null ? null : key.clone();
    }

    private RemoteKeys refresh(Instant current, boolean force) {
        if (current.isBefore(failureNotBefore)) {
            return cached;
        }
        if (force) {
            if (current.isBefore(forcedRefreshNotBefore)) return cached;
        } else if (cached != null && current.isBefore(cached.expiresAt)) {
            return cached;
        }
        HttpUrl url = metadataUrl();
        if (url == null) return cached;
        boolean conditional = cached != null && cached.etag != null;
        Request.Builder request = new Request.Builder().url(url).get()
                .header("Accept", "application/json");
        if (conditional) request.header("If-None-Match", cached.etag);
        if (force) forcedRefreshNotBefore = current.plusSeconds(REFRESH_INTERVAL_SECONDS);
        try (Response response = httpClient.newCall(request.build()).execute()) {
            if (conditional && response.code() == 304) {
                cached = cached.revalidated(current);
                return cached;
            }
            if (!response.isSuccessful()) {
                throw new IOException("metadata status " + response.code());
            }
            ResponseBody body = response.body();
            if (body == null) throw new IOException("metadata body is empty");
            V2Metadata metadata = GSON.fromJson(readBody(body), V2Metadata.class);
            cached = validated(metadata, response.header("ETag"), current);
            return cached;
        } catch (IOException | JsonParseException | IllegalArgumentException ignored) {
            // Stale-while-error: keep the last good document for its bounded stale window.
            failureNotBefore = current.plusSeconds(REFRESH_INTERVAL_SECONDS);
            return cached;
        }
    }

    private RemoteKeys validated(V2Metadata metadata, String etag, Instant current)
            throws IOException {
        BedrockPrincipalConfigView principal = principal();
        if (principal == null) throw new IOException("bedrock principal is not configured");
        if (metadata == null
                || !principal.issuer.equals(metadata.issuer)
                || !principal.trustDomain.equals(metadata.trust_domain)
                || !principal.audience.equals(metadata.audience)) {
            throw new IOException("metadata scope is invalid");
        }
        if (metadata.keys == null || metadata.keys.size() > METADATA_MAX_KEYS) {
            throw new IOException("metadata key set is invalid");
        }
        Map<String, byte[]> keys = new LinkedHashMap<>();
        for (V2PublicKey key : metadata.keys) {
            if (key == null || key.kid == null || key.kid.isEmpty()
                    || key.kid.getBytes(StandardCharsets.UTF_8).length > 128
                    || keys.containsKey(key.kid)) {
                throw new IOException("metadata kid is invalid");
            }
            if (!"OKP".equals(key.kty) || !"Ed25519".equals(key.crv)
                    || !"EdDSA".equals(key.alg) || !"sig".equals(key.use)) {
                throw new IOException("metadata key type is invalid");
            }
            byte[] raw = decodeKey(key.x);
            if (usableState(key.state)) keys.put(key.kid, raw);
            // Revoked and disabled keys stay in the document to explain the rotation, but they are
            // never installed as verifier keys.
        }
        int cacheSeconds = metadata.cache_max_age_seconds;
        if (cacheSeconds <= 0) cacheSeconds = METADATA_DEFAULT_CACHE_SECONDS;
        cacheSeconds = Math.min(cacheSeconds, METADATA_MAX_CACHE_SECONDS);
        return new RemoteKeys(
                Collections.unmodifiableMap(keys), cacheSeconds, etag, current, current);
    }

    private static boolean usableState(String state) {
        if (state == null) throw new IllegalArgumentException("metadata key state is missing");
        switch (state) {
            case "current":
            case "next":
            case "previous":
                return true;
            case "revoked":
            case "disabled":
                return false;
            default:
                throw new IllegalArgumentException("metadata key state is invalid");
        }
    }

    private HttpUrl metadataUrl() {
        BedrockPrincipalConfigView principal = principal();
        return principal == null ? null : principal.metadataUrl();
    }

    private BedrockPrincipalConfigView principal() {
        try {
            return BedrockPrincipalConfigView.from(config().getBedrockPrincipal());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private ConnectConfig config() {
        return Objects.requireNonNull(config.get(), "config");
    }

    private static byte[] decodeKey(String encoded) {
        if (encoded == null || encoded.isEmpty() || encoded.indexOf('=') >= 0) {
            throw new IllegalArgumentException("metadata key is not canonical base64url");
        }
        byte[] decoded = Base64.getUrlDecoder().decode(encoded);
        if (decoded.length != 32
                || !Base64.getUrlEncoder().withoutPadding().encodeToString(decoded).equals(encoded)) {
            throw new IllegalArgumentException("metadata key is not a 32-byte Ed25519 key");
        }
        return decoded;
    }

    /** Local pins use the same canonical unpadded base64url form as the v2 verifier keys. */
    private static byte[] decodePin(String encoded) {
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

    private String readBody(ResponseBody body) throws IOException {
        try (InputStream input = body.byteStream();
                ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > METADATA_BODY_LIMIT_BYTES) {
                    throw new IOException("metadata body exceeds limit");
                }
                output.write(buffer, 0, read);
            }
            return output.toString(StandardCharsets.UTF_8);
        }
    }

    /** The advertised {@code cache_max_age_seconds} has elapsed: revalidation is due. */
    private static boolean refreshDue(Instant current, RemoteKeys keys) {
        return !current.isBefore(keys.expiresAt);
    }

    /** The bounded stale-while-error window has elapsed: the cached document is unusable. */
    private static boolean staleExpired(Instant current, RemoteKeys keys) {
        return !current.isBefore(keys.staleUntil);
    }

    /**
     * Closed local view of the generation-2 configuration, mirroring
     * {@link BedrockPrincipalConfiguration}'s capability gate for the URL.
     */
    private static final class BedrockPrincipalConfigView {
        private final String issuer;
        private final String trustDomain;
        private final String audience;
        private final String origin;
        private final String path;
        private final Map<String, String> pins;

        private BedrockPrincipalConfigView(
                String issuer, String trustDomain, String audience, String origin, String path,
                Map<String, String> pins) {
            this.issuer = issuer == null ? "" : issuer;
            this.trustDomain = trustDomain == null ? "" : trustDomain;
            this.audience = audience == null ? "" : audience;
            this.origin = origin;
            this.path = path;
            this.pins = pins == null ? Map.of() : pins;
        }

        private static BedrockPrincipalConfigView from(
                ConnectConfig.BedrockPrincipalConfig config) {
            if (config == null) return null;
            return new BedrockPrincipalConfigView(
                    config.getIssuer(), config.getTrustDomain(), config.getAudience(),
                    config.getMetadataOrigin(), config.getMetadataPath(), config.getPublicKeys());
        }

        private boolean hasPins() {
            return !pins.isEmpty();
        }

        private boolean pinsAreUsable() {
            for (String encoded : pins.values()) {
                if (decodePin(encoded) == null) return false;
            }
            return true;
        }

        private HttpUrl metadataUrl() {
            if (!BedrockPrincipalConfiguration.METADATA_PATH.equals(path)) return null;
            if (origin == null) return null;
            try {
                URI parsed = URI.create(origin);
                if (!"https".equals(parsed.getScheme())
                        || parsed.getHost() == null
                        || parsed.getRawUserInfo() != null
                        || parsed.getPort() != -1
                        || (parsed.getRawPath() != null && !parsed.getRawPath().isEmpty())
                        || parsed.getRawQuery() != null
                        || parsed.getRawFragment() != null) {
                    return null;
                }
                return HttpUrl.parse(origin + path);
            } catch (RuntimeException ignored) {
                return null;
            }
        }
    }

    private static final class RemoteKeys {
        private final Map<String, byte[]> keys;
        private final int cacheSeconds;
        private final String etag;
        private final Instant lastSuccess;
        private final Instant expiresAt;
        private final Instant staleUntil;

        private RemoteKeys(
                Map<String, byte[]> keys, int cacheSeconds, String etag, Instant lastSuccess,
                Instant fetchedAt) {
            this.keys = keys;
            this.cacheSeconds = cacheSeconds;
            this.etag = etag;
            this.lastSuccess = lastSuccess;
            this.expiresAt = fetchedAt.plusSeconds(cacheSeconds);
            this.staleUntil = this.expiresAt.plusSeconds(METADATA_MAX_STALE_SECONDS);
        }

        /** A 304 proves the cached document is still authoritative at {@code current}. */
        private RemoteKeys revalidated(Instant current) {
            return new RemoteKeys(keys, cacheSeconds, etag, current, current);
        }
    }

    private static final class V2Metadata {
        String issuer;
        String trust_domain;
        String audience;
        int cache_max_age_seconds;
        java.util.List<V2PublicKey> keys;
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
