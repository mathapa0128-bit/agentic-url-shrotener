package com.manoj.urlshortener.orchestration.model;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * An immutable piece of content produced by a workflow node, content-addressed by a
 * SHA-256 hash of {@code content} so downstream consumers can detect changes.
 */
public record Artifact(String id, int version, String contentHash, String producedByNodeId, String content) {

    public Artifact {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("id must not be blank");
        }
        if (version < 1) {
            throw new IllegalArgumentException("version must be >= 1, was " + version);
        }
        if (contentHash == null || contentHash.isBlank()) {
            throw new IllegalArgumentException("contentHash must not be blank");
        }
        if (producedByNodeId == null || producedByNodeId.isBlank()) {
            throw new IllegalArgumentException("producedByNodeId must not be blank");
        }
        if (content == null) {
            throw new IllegalArgumentException("content must not be null");
        }
        if (!contentHash.equals(sha256Hex(content))) {
            throw new IllegalArgumentException("contentHash does not match the SHA-256 of content");
        }
    }

    /**
     * Creates an {@link Artifact}, computing {@code contentHash} as the SHA-256 digest
     * of {@code content} (UTF-8), encoded as lowercase hex.
     */
    public static Artifact of(String id, int version, String producedByNodeId, String content) {
        return new Artifact(id, version, sha256Hex(content), producedByNodeId, content);
    }

    private static String sha256Hex(String content) {
        if (content == null) {
            throw new IllegalArgumentException("content must not be null");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }
}
