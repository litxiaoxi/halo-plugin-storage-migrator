package cn.litx.storagemigrator.policy;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Compatibility precheck reason of a single attachment.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PrecheckReason {

    public static final String FILE_TOO_LARGE = "FILE_TOO_LARGE";
    public static final String TYPE_NOT_ALLOWED = "TYPE_NOT_ALLOWED";
    public static final String FILENAME_TOO_LONG = "FILENAME_TOO_LONG";
    public static final String POLICY_CONFIG_INVALID = "POLICY_CONFIG_INVALID";

    private String code;

    private String message;

    public static PrecheckReason of(String code, String message) {
        return new PrecheckReason(code, message);
    }
}
