package cn.litx.storagemigrator.policy;

import java.util.List;
import run.halo.app.core.extension.attachment.Attachment;

/**
 * Extension point for storage-template-specific compatibility checks.
 * Implementations must not perform probe uploads or any storage side effect.
 */
public interface StoragePolicyValidator {

    /** Whether this validator handles the target policy template. */
    boolean supports(ResolvedPolicy targetPolicy);

    /** Validates one old attachment against the target policy configuration. */
    List<PrecheckReason> validate(Attachment attachment, ParsedPolicyConfig config);
}
