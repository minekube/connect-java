package com.minekube.connect.bedrock;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.protobuf.ByteString;
import com.minekube.connect.api.player.bedrock.BedrockIdentityProfiles;
import com.minekube.connect.api.player.principal.BedrockPrincipalVerifier;
import com.minekube.connect.api.player.principal.BedrockPrincipalVerifierFactory;
import com.minekube.connect.api.player.principal.PrincipalError;
import com.minekube.connect.api.player.principal.PrincipalVerificationException;
import com.minekube.connect.api.player.principal.SignedPrincipalEnvelope;
import com.minekube.connect.api.player.principal.TrustedProposalContext;
import com.minekube.connect.api.player.principal.VerifiedBedrockPrincipal;
import com.minekube.connect.api.player.principal.VerifierConfiguration;
import com.minekube.connect.config.ConfigHolder;
import com.minekube.connect.config.ConnectConfig;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import minekube.connect.v1alpha1.WatchServiceOuterClass.Session;
import minekube.connect.v1alpha1.WatchServiceOuterClass.SessionProtocol;

/** Consumes the frozen opaque Watch/libp2p v2 fields before host profile application. */
@Singleton
public final class BedrockPrincipalConsumer {
    private static final int MAX_ENVELOPE_BYTES = 16 * 1024;
    private final Supplier<ConnectConfig> config;
    private final Clock clock;
    private final BedrockPrincipalKeySource keySource;
    private volatile BedrockPrincipalVerifier verifier;
    private volatile boolean remoteKeys;

    @Inject
    public BedrockPrincipalConsumer(
            ConfigHolder configHolder, BedrockPrincipalKeySource keySource) {
        this(Objects.requireNonNull(configHolder, "configHolder")::get, Clock.systemUTC(),
                keySource);
    }

    BedrockPrincipalConsumer(ConnectConfig config, Clock clock) {
        this(config, clock, null);
    }

    BedrockPrincipalConsumer(
            ConnectConfig config, Clock clock, BedrockPrincipalKeySource keySource) {
        this(() -> Objects.requireNonNull(config, "config"), clock, keySource);
    }

    private BedrockPrincipalConsumer(
            Supplier<ConnectConfig> config, Clock clock, BedrockPrincipalKeySource keySource) {
        this.config = Objects.requireNonNull(config, "config");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.keySource = keySource;
    }

    public Optional<VerifiedBedrockPrincipal> verify(Session session) {
        Objects.requireNonNull(session, "session");
        if (hasInjectedProperty(session)) {
            throw new BedrockPrincipalAdmissionException(PrincipalError.BINDING_MISMATCH);
        }
        // Bedrock v2 enforcement is protocol-scoped. Java and legacy unmarked sessions do not
        // carry a Bedrock principal envelope and must continue through ordinary admission.
        if (session.getProtocol() != SessionProtocol.SESSION_PROTOCOL_BEDROCK
                && session.getSignedBedrockPrincipalV2().isEmpty()) {
            return Optional.empty();
        }
        ConnectConfig currentConfig;
        BedrockPrincipalConfiguration principalConfiguration;
        try {
            currentConfig = config();
            principalConfiguration = BedrockPrincipalConfiguration.from(
                    currentConfig.getBedrockPrincipal());
        } catch (RuntimeException ignored) {
            throw new BedrockPrincipalAdmissionException(PrincipalError.READINESS);
        }
        if (session.getSignedBedrockPrincipalV2().isEmpty()) {
            if (principalConfiguration.isRequired()) {
                throw new BedrockPrincipalAdmissionException(PrincipalError.READINESS);
            }
            return Optional.empty();
        }
        if (!principalConfiguration.isCapable()) {
            throw new BedrockPrincipalAdmissionException(PrincipalError.READINESS);
        }
        if (session.getProtocol() != SessionProtocol.SESSION_PROTOCOL_BEDROCK
                || session.getConnectSessionNonce().size() != 16
                || session.getSourceProtocolVersion() < 1
                || session.getPolicyRevision() <= 0
                || session.getEndpointId().isEmpty()
                || session.getOrganizationId().isEmpty()
                || session.getId().isEmpty()) {
            throw new BedrockPrincipalAdmissionException(PrincipalError.BINDING_MISMATCH);
        }
        ConnectConfig.BedrockPrincipalConfig principalConfig = currentConfig.getBedrockPrincipal();
        TrustedProposalContext expected = new TrustedProposalContext(
                principalConfig.getIssuer(), principalConfig.getTrustDomain(), principalConfig.getAudience(),
                session.getEndpointId(), session.getOrganizationId(), session.getId(),
                session.getConnectSessionNonce().toByteArray(), "bedrock",
                session.getSourceProtocolVersion(), session.getPolicyRevision());
        try {
            ByteString envelope = session.getSignedBedrockPrincipalV2();
            if (envelope.size() > MAX_ENVELOPE_BYTES) {
                throw new BedrockPrincipalAdmissionException(PrincipalError.MALFORMED);
            }
            BedrockPrincipalVerifier active = verifier();
            requireTrustMaterial();
            return Optional.of(active.verifyAndConsume(
                    SignedPrincipalEnvelope.of(strictUtf8(envelope.toByteArray())),
                    expected));
        } catch (PrincipalVerificationException error) {
            throw new BedrockPrincipalAdmissionException(error.error());
        } catch (IllegalArgumentException | CharacterCodingException ignored) {
            throw new BedrockPrincipalAdmissionException(PrincipalError.MALFORMED);
        }
    }

    private synchronized BedrockPrincipalVerifier verifier() {
        if (verifier != null) return verifier;
        ConnectConfig.BedrockPrincipalConfig principalConfig;
        try {
            principalConfig = config().getBedrockPrincipal();
        } catch (RuntimeException ignored) {
            throw new BedrockPrincipalAdmissionException(PrincipalError.READINESS);
        }
        if (principalConfig == null) {
            throw new BedrockPrincipalAdmissionException(PrincipalError.READINESS);
        }
        Map<String, String> pins = principalConfig.getPublicKeys();
        boolean hasPins = pins != null && !pins.isEmpty();
        if (!hasPins && (keySource == null || !keySource.usable())) {
            // Zero-config means absent pins are filled from the metadata document. Unreachable
            // metadata is a named, fail-closed condition rather than an ordinary trust failure.
            throw new BedrockPrincipalAdmissionException(PrincipalError.METADATA_UNAVAILABLE);
        }
        VerifierConfiguration.Builder configuration = VerifierConfiguration.builder().clock(clock);
        try {
            if (hasPins) {
                pins.forEach((kid, encoded) -> {
                    byte[] decoded = Base64.getUrlDecoder().decode(encoded);
                    if (!Base64.getUrlEncoder().withoutPadding().encodeToString(decoded).equals(encoded)) {
                        throw new IllegalArgumentException();
                    }
                    configuration.publicKey(kid, decoded);
                });
            } else {
                // Static pins always win. The resolver is only the fallback for a rotating key set
                // published by the metadata document; the verifier (and its replay cache) stays one
                // instance across rotations.
                configuration.keyResolver(keySource::resolve);
            }
            BedrockPrincipalVerifier created = BedrockPrincipalVerifierFactory.create(
                    configuration.build());
            remoteKeys = !hasPins;
            verifier = created;
            return created;
        } catch (RuntimeException ignored) {
            throw new BedrockPrincipalAdmissionException(PrincipalError.TRUST);
        }
    }

    private void requireTrustMaterial() {
        if (remoteKeys && (keySource == null || !keySource.usable())) {
            throw new BedrockPrincipalAdmissionException(PrincipalError.METADATA_UNAVAILABLE);
        }
    }

    private ConnectConfig config() {
        return Objects.requireNonNull(config.get(), "config");
    }

    private static boolean hasInjectedProperty(Session session) {
        return session.hasPlayer() && session.getPlayer().hasProfile()
                && session.getPlayer().getProfile().getPropertiesList().stream()
                .anyMatch(property -> BedrockIdentityProfiles.PRINCIPAL_V2_PROPERTY_NAME
                        .equals(property.getName()));
    }

    private static String strictUtf8(byte[] value) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(value)).toString();
    }
}
