package cn.litx.storagemigrator.policy;

import static org.assertj.core.api.Assertions.assertThat;

import cn.litx.storagemigrator.model.PolicyConstraints;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import run.halo.app.core.extension.attachment.Attachment;

class PolicyCompatibilityTest {

    private final LocalPolicyValidator localValidator = new LocalPolicyValidator();

    private static Attachment attachment(String name, String displayName, String mediaType,
        Long size) {
        var attachment = new Attachment();
        var metadata = new run.halo.app.extension.Metadata();
        metadata.setName(name);
        attachment.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setDisplayName(displayName);
        spec.setMediaType(mediaType);
        spec.setSize(size);
        spec.setTags(Set.of());
        attachment.setSpec(spec);
        return attachment;
    }

    private ResolvedPolicy resolved(String templateName, ParsedPolicyConfig config) {
        var policy = new run.halo.app.core.extension.attachment.Policy();
        var metadata = new run.halo.app.extension.Metadata();
        metadata.setName("target");
        policy.setMetadata(metadata);
        var spec = new run.halo.app.core.extension.attachment.Policy.PolicySpec();
        spec.setDisplayName("Target");
        spec.setTemplateName(templateName);
        spec.setConfigMapName("config");
        policy.setSpec(spec);
        var summary = new PolicySummary("target", "Target", templateName, "config",
            PolicyService.validatorSource(templateName, config),
            PolicyService.hasRestrictions(templateName, config), config.constraints());
        return new ResolvedPolicy(policy, summary, config);
    }

    @Test
    void compatibleWhenNoRestrictions() {
        var target = resolved("local", ParsedPolicyConfig.valid(new PolicyConstraints()));
        var reasons = localValidator.validate(
            attachment("a", "photo.png", "image/png", 1024L), target.config());
        assertThat(reasons).isEmpty();
    }

    @Test
    void detectsTooLargeTypeAndExtension() {
        var constraints = new PolicyConstraints(1000L, List.of("IMAGE", "DOCUMENT"), List.of(".pdf"));
        var target = resolved("local", ParsedPolicyConfig.valid(constraints));
        var reasons = localValidator.validate(
            attachment("a", "clip.gif", "image/gif", 2000L), target.config());
        assertThat(reasons).extracting(PrecheckReason::getCode)
            .contains(PrecheckReason.FILE_TOO_LARGE, PrecheckReason.TYPE_NOT_ALLOWED);
        assertThat(reasons).anyMatch(reason -> reason.getMessage().contains("扩展名"));
    }

    @Test
    void detectsFilenameTooLongForLocalHandler() {
        var target = resolved("local", ParsedPolicyConfig.valid(new PolicyConstraints()));
        var longName = "a".repeat(260) + ".png";
        var reasons = localValidator.validate(
            attachment("a", longName, "image/png", 10L), target.config());
        assertThat(reasons).extracting(PrecheckReason::getCode)
            .containsExactly(PrecheckReason.FILENAME_TOO_LONG);
    }

    @Test
    void invalidConfigMakesEverythingIncompatible() {
        var target = resolved("local", ParsedPolicyConfig.invalid());
        var reasons = localValidator.validate(
            attachment("a", "photo.png", "image/png", 10L), target.config());
        assertThat(reasons).extracting(PrecheckReason::getCode)
            .containsExactly(PrecheckReason.POLICY_CONFIG_INVALID);
    }

    @Test
    void genericInferredValidationAppliesForUnknownTemplate() {
        var constraints = new PolicyConstraints(500L, null, null);
        var target = resolved("s3", ParsedPolicyConfig.valid(constraints));
        var compatibility = new PolicyCompatibilityService(List.of(localValidator));
        var reasons = compatibility.check(
            attachment("a", "photo.png", "image/png", 1024L), target);
        assertThat(reasons).extracting(PrecheckReason::getCode)
            .containsExactly(PrecheckReason.FILE_TOO_LARGE);
    }

    @Test
    void mediaTypeInferredFromFilenameWhenMissing() {
        var attachment = attachment("a", "report.pdf", null, 10L);
        assertThat(ConstraintChecks.resolveMediaType(attachment)).isEqualTo("application/pdf");
    }

    @Test
    void validatorSourceClassification() {
        var unrestricted = ParsedPolicyConfig.valid(new PolicyConstraints());
        var restricted = ParsedPolicyConfig.valid(new PolicyConstraints(10L, null, null));
        assertThat(PolicyService.validatorSource("local", unrestricted))
            .isEqualTo(PolicySummary.VALIDATOR_LOCAL);
        assertThat(PolicyService.validatorSource("s3", unrestricted))
            .isEqualTo(PolicySummary.VALIDATOR_NONE);
        assertThat(PolicyService.validatorSource("s3", restricted))
            .isEqualTo(PolicySummary.VALIDATOR_INFERRED);
        assertThat(PolicyService.validatorSource("local", ParsedPolicyConfig.invalid()))
            .isEqualTo(PolicySummary.VALIDATOR_NONE);
        assertThat(PolicyService.hasRestrictions("local", unrestricted)).isTrue();
        assertThat(PolicyService.hasRestrictions("s3", unrestricted)).isFalse();
    }
}
