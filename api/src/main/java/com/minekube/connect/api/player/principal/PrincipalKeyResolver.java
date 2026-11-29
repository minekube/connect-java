package com.minekube.connect.api.player.principal;

/**
 * Resolves the raw Ed25519 verifier key for a compact-envelope {@code kid} that is not among the
 * statically configured keys.
 *
 * <p>Configured {@link VerifierConfiguration.Builder#publicKey(String, byte[])} pins are always
 * consulted first; this resolver is only a fallback for a kid the static set does not contain. It
 * exists so a consumer can follow a metadata-published key rotation without replacing (and thereby
 * resetting the replay cache of) its verifier instance.
 *
 * <p>Implementations must validate the material they return and must be safe for concurrent use.
 * Returning {@code null} means this kid is not trusted; the verifier then rejects the envelope
 * with {@link PrincipalError#TRUST}.
 */
@FunctionalInterface
public interface PrincipalKeyResolver {
    /**
     * @param kid the non-secret JWS key id from the envelope header
     * @return the raw 32-byte Ed25519 public key, or {@code null} when this kid is not trusted
     */
    byte[] resolve(String kid);

    /** A resolver that never supplies a key. */
    static PrincipalKeyResolver none() {
        return kid -> null;
    }
}
