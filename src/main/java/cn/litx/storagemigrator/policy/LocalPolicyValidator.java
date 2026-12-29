package cn.litx.storagemigrator.policy;

import cn.litx.storagemigrator.support.UploadFileNames;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;
import run.halo.app.core.extension.attachment.Attachment;

/**
 * Built-in compatibility validator approximating Halo's local attachment
 * handler: size limit, allowed file categories, extension whitelist and the
 * hard-coded 255-byte upload file name limit.
 */
@Component
public class LocalPolicyValidator implements StoragePolicyValidator {

    @Override
    public boolean supports(ResolvedPolicy targetPolicy) {
        return targetPolicy != null && targetPolicy.isLocalTemplate();
    }

    @Override
    public List<PrecheckReason> validate(Attachment attachment, ParsedPolicyConfig config) {
        var reasons = new ArrayList<PrecheckReason>();
        if (config == null || !config.valid()) {
            reasons.add(PrecheckReason.of(PrecheckReason.POLICY_CONFIG_INVALID,
                "目标存储策略配置缺失或无法解析"));
            return reasons;
        }
        reasons.addAll(ConstraintChecks.check(attachment, config.constraints()));
        var uploadFileName = ConstraintChecks.uploadFileName(attachment);
        if (uploadFileName.getBytes(StandardCharsets.UTF_8).length > UploadFileNames.MAX_UPLOAD_NAME_BYTES) {
            reasons.add(PrecheckReason.of(PrecheckReason.FILENAME_TOO_LONG,
                "上传文件名超过 255 字节限制"));
        }
        return reasons;
    }
}
