package cn.litx.storagemigrator.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import org.junit.jupiter.api.Test;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;

class AttachmentPermalinksTest {

    @Test
    void normalizesRawHashAndPercentInRelativePath() {
        assertThat(AttachmentPermalinks.normalize("/upload/a#b.mp4"))
            .isEqualTo("/upload/a%23b.mp4");
        assertThat(AttachmentPermalinks.normalize("/upload/a?b.mp4"))
            .isEqualTo("/upload/a%3Fb.mp4");
        assertThat(AttachmentPermalinks.normalize("/upload/a b%20c.mp4"))
            .isEqualTo("/upload/a%20b%20c.mp4");
        assertThat(AttachmentPermalinks.normalize("/upload/a%2Fb.mp4"))
            .isEqualTo("/upload/a%2Fb.mp4");
        assertThat(AttachmentPermalinks.normalize("/upload/100% off.mp4"))
            .isEqualTo("/upload/100%25%20off.mp4");
    }

    @Test
    void leavesAbsoluteUrlsUnchanged() {
        var url = "https://cdn.example.com/2025-08-31%20video%23tag.mp4?sig=1";
        assertThat(AttachmentPermalinks.normalize(url)).isEqualTo(url);
    }

    @Test
    void prefersEncodedUriAnnotationOverBrokenStatusPermalink() {
        var attachment = attachment(
            "/upload/2025-08-31%2020.15.53-%E8%A7%86%E9%A2%91%23tag.mp4",
            "/upload/2025-08-31%2020.15.53-%E8%A7%86%E9%A2%91#tag.mp4");
        assertThat(AttachmentPermalinks.resolvePermalink(attachment))
            .isEqualTo("/upload/2025-08-31%2020.15.53-%E8%A7%86%E9%A2%91%23tag.mp4");
    }

    @Test
    void fallsBackToNormalizedStatusPermalinkWhenAnnotationIsNotAWebPath() {
        var withOtherScheme = attachment("s3://bucket/key.mp4", "/upload/a#b.mp4");
        assertThat(AttachmentPermalinks.resolvePermalink(withOtherScheme))
            .isEqualTo("/upload/a%23b.mp4");

        var withoutAnnotation = attachment(null, "/upload/a#b.mp4");
        assertThat(AttachmentPermalinks.resolvePermalink(withoutAnnotation))
            .isEqualTo("/upload/a%23b.mp4");

        assertThat(AttachmentPermalinks.resolvePermalink(attachment(null, null))).isNull();
        assertThat(AttachmentPermalinks.resolvePermalink(null)).isNull();
    }

    private static Attachment attachment(String uriAnnotation, String statusPermalink) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName("att-1");
        if (uriAnnotation != null) {
            var annotations = new LinkedHashMap<String, String>();
            annotations.put(AttachmentPermalinks.ANNOTATION_URI, uriAnnotation);
            metadata.setAnnotations(annotations);
        }
        attachment.setMetadata(metadata);
        if (statusPermalink != null) {
            var status = new Attachment.AttachmentStatus();
            status.setPermalink(statusPermalink);
            status.setThumbnails(new LinkedHashMap<>());
            attachment.setStatus(status);
        }
        return attachment;
    }
}
