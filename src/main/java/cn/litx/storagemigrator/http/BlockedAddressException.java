package cn.litx.storagemigrator.http;

/**
 * Raised by the validating DNS resolver when a host resolves to an address
 * forbidden by the outbound policy.
 */
public class BlockedAddressException extends RuntimeException {

    public BlockedAddressException(String message) {
        super(message);
    }
}
