package cn.litx.storagemigrator.policy;

import cn.litx.storagemigrator.model.PolicyConstraints;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Sanitized storage policy summary returned by {@code GET /policies} and
 * {@code POST /precheck}. Never contains raw configuration JSON or secrets.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class PolicySummary {

    public static final String VALIDATOR_LOCAL = "LOCAL_VALIDATOR";
    public static final String VALIDATOR_INFERRED = "INFERRED";
    public static final String VALIDATOR_NONE = "NONE";

    private String name;

    private String displayName;

    private String templateName;

    private String configMapName;

    private String validatorSource;

    private boolean hasRestrictions;

    private PolicyConstraints constraints;
}
