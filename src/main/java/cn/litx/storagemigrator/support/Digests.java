package cn.litx.storagemigrator.support;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * SHA-256 digest helpers used for rewrite field digests.
 */
public final class Digests {

    private Digests() {
    }

    /** Returns the lowercase SHA-256 hex digest of the UTF-8 string. */
    public static String sha256Hex(String value) {
        if (value == null) {
            return null;
        }
        return sha256Hex(value.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is not available", error);
        }
    }
}
