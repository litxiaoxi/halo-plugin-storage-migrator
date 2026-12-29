package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;

import cn.litx.storagemigrator.http.LinkCheck;
import cn.litx.storagemigrator.http.Reachability;
import org.junit.jupiter.api.Test;

class VerifyClassifierTest {

    @Test
    void verifiedWhenReachableAndMatching() {
        var check = new LinkCheck(Reachability.REACHABLE, 200, null, "text/plain; charset=utf-8", 5L);
        var decision = VerifyClassifier.classify(check, 5L, "text/plain");
        assertThat(decision.outcome()).isEqualTo(VerifyClassifier.Outcome.VERIFIED);
    }

    @Test
    void explicitFailureOnLengthMismatch() {
        var check = new LinkCheck(Reachability.REACHABLE, 200, null, "text/plain", 4L);
        var decision = VerifyClassifier.classify(check, 5L, "text/plain");
        assertThat(decision.outcome()).isEqualTo(VerifyClassifier.Outcome.EXPLICIT_FAILURE);
        assertThat(decision.reason()).isEqualTo(VerifyClassifier.LENGTH_MISMATCH);
        assertThat(VerifyClassifier.failureMessage(decision.reason())).contains("长度");
    }

    @Test
    void contentTypeToleranceRules() {
        assertThat(VerifyClassifier.mediaTypeCompatible("image/jpeg", "image/jpg")).isTrue();
        assertThat(VerifyClassifier.mediaTypeCompatible("image/png", "application/octet-stream"))
            .isTrue();
        assertThat(VerifyClassifier.mediaTypeCompatible("image/png", "binary/octet-stream"))
            .isTrue();
        assertThat(VerifyClassifier.mediaTypeCompatible("image/png", "image/png; charset=binary"))
            .isTrue();
        assertThat(VerifyClassifier.mediaTypeCompatible("image/png", "text/html")).isFalse();
        assertThat(VerifyClassifier.mediaTypeCompatible(null, "text/html")).isTrue();
        var decision = VerifyClassifier.classify(
            new LinkCheck(Reachability.REACHABLE, 200, null, "text/html", 5L),
            5L, "image/png");
        assertThat(decision.outcome()).isEqualTo(VerifyClassifier.Outcome.EXPLICIT_FAILURE);
        assertThat(decision.reason()).isEqualTo(VerifyClassifier.CONTENT_TYPE_MISMATCH);
    }

    @Test
    void unreachableIsExplicitFailureAndUnverifiableIsNot() {
        var notFound = VerifyClassifier.classify(
            new LinkCheck(Reachability.UNREACHABLE, 404, "http_404", null, null), 5L, "text/plain");
        assertThat(notFound.outcome()).isEqualTo(VerifyClassifier.Outcome.EXPLICIT_FAILURE);
        assertThat(notFound.reason()).isEqualTo("http_404");

        var forbidden = VerifyClassifier.classify(
            new LinkCheck(Reachability.UNVERIFIABLE, 403, "http_403", null, null), 5L, "text/plain");
        assertThat(forbidden.outcome()).isEqualTo(VerifyClassifier.Outcome.UNVERIFIABLE);
        assertThat(forbidden.reason()).isEqualTo("http_403");
        assertThat(VerifyClassifier.unverifiableMessage("http_403")).contains("http_403");
    }

    @Test
    void unknownSizeSkipsLengthComparison() {
        var check = new LinkCheck(Reachability.REACHABLE, 200, null, "text/plain", 999L);
        var decision = VerifyClassifier.classify(check, null, "text/plain");
        assertThat(decision.outcome()).isEqualTo(VerifyClassifier.Outcome.VERIFIED);
    }
}
