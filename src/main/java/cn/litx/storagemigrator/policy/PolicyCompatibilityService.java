package cn.litx.storagemigrator.policy;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import run.halo.app.core.extension.attachment.Attachment;

/**
 * Evaluates attachment compatibility against a resolved target policy. A
 * missing/unparseable policy configuration makes every attachment
 * incompatible with {@code POLICY_CONFIG_INVALID}.
 */
@Service
@RequiredArgsConstructor
public class PolicyCompatibilityService {

    private final List<StoragePolicyValidator> validators;

    public List<PrecheckReason> check(Attachment attachment, ResolvedPolicy targetPolicy) {
        if (targetPolicy == null || !targetPolicy.config().valid()) {
            return List.of(PrecheckReason.of(PrecheckReason.POLICY_CONFIG_INVALID,
                "目标存储策略配置缺失或无法解析"));
        }
        return validators.stream()
            .filter(validator -> validator.supports(targetPolicy))
            .findFirst()
            .map(validator -> validator.validate(attachment, targetPolicy.config()))
            .orElseGet(() -> ConstraintChecks.check(
                attachment, targetPolicy.config().constraints()));
    }

    public boolean compatible(Attachment attachment, ResolvedPolicy targetPolicy) {
        return check(attachment, targetPolicy).isEmpty();
    }
}
