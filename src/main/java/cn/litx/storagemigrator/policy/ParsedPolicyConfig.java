package cn.litx.storagemigrator.policy;

import cn.litx.storagemigrator.model.PolicyConstraints;

/**
 * Result of parsing a storage policy configuration. Only recognized
 * restriction fields are extracted; raw configuration JSON and credentials
 * are never retained.
 *
 * @param valid       whether the policy references an existing ConfigMap whose
 *                    {@code data["default"]} is a parseable JSON object
 * @param constraints parsed restrictions; empty when {@code valid} is false
 */
public record ParsedPolicyConfig(boolean valid, PolicyConstraints constraints) {

    public static ParsedPolicyConfig invalid() {
        return new ParsedPolicyConfig(false, new PolicyConstraints());
    }

    public static ParsedPolicyConfig valid(PolicyConstraints constraints) {
        return new ParsedPolicyConfig(true,
            constraints == null ? new PolicyConstraints() : constraints);
    }

    public boolean hasRestrictions() {
        return valid && constraints != null && constraints.hasRestrictions();
    }
}
