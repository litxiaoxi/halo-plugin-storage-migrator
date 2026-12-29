package cn.litx.storagemigrator.policy;

import cn.litx.storagemigrator.support.Texts;
import run.halo.app.core.extension.attachment.Policy;

/**
 * A storage policy with its sanitized summary and parsed configuration.
 */
public record ResolvedPolicy(Policy policy, PolicySummary summary, ParsedPolicyConfig config) {

    public String name() {
        return policy != null && policy.getMetadata() != null ? policy.getMetadata().getName() : null;
    }

    public String templateName() {
        return policy != null && policy.getSpec() != null ? policy.getSpec().getTemplateName() : null;
    }

    public String configMapName() {
        return policy != null && policy.getSpec() != null ? policy.getSpec().getConfigMapName() : null;
    }

    public Long policyVersion() {
        return policy != null && policy.getMetadata() != null ? policy.getMetadata().getVersion() : null;
    }

    public boolean isLocalTemplate() {
        return "local".equalsIgnoreCase(Texts.trimToNull(templateName()));
    }
}
