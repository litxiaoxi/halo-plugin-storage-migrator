package cn.litx.storagemigrator.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class UploadFileNamesTest {

    @Test
    void takesBasenameForBothSeparators() {
        assertThat(UploadFileNames.sanitize("folder/sub/cover.png")).isEqualTo("cover.png");
        assertThat(UploadFileNames.sanitize("C:\\Users\\admin\\cover.png")).isEqualTo("cover.png");
    }

    @Test
    void removesControlCharactersAndNullBytes() {
        assertThat(UploadFileNames.sanitize("co\u0000ver\u0007\n.png")).isEqualTo("cover.png");
        assertThat(UploadFileNames.sanitize("\u001b[31mred\u007f.png")).isEqualTo("[31mred.png");
    }

    @Test
    void replacesTraversalAndIllegalCharacters() {
        assertThat(UploadFileNames.sanitize("../../etc/passwd")).isEqualTo("passwd");
        assertThat(UploadFileNames.sanitize("a..b..c.png")).isEqualTo("a_b_c.png");
        assertThat(UploadFileNames.sanitize("bad:name*?.txt")).isEqualTo("bad_name__.txt");
        assertThat(UploadFileNames.sanitize("clip #1 100%.mp4")).isEqualTo("clip _1 100_.mp4");
        assertThat(UploadFileNames.sanitize("...")).isEqualTo("attachment-file");
        assertThat(UploadFileNames.sanitize("..")).isEqualTo("attachment-file");
    }

    @Test
    void trimsSurroundingWhitespace() {
        assertThat(UploadFileNames.sanitize("  cover.png  ")).isEqualTo("cover.png");
    }

    @Test
    void emptyNameFallsBackToAttachmentNameWithInferredExtension() {
        assertThat(UploadFileNames.sanitize("", "image/png", "att-01ABC")).isEqualTo("attachment-att-01ABC.png");
        assertThat(UploadFileNames.sanitize(null, "image/jpeg; charset=binary", "att-1"))
            .isEqualTo("attachment-att-1.jpg");
        assertThat(UploadFileNames.sanitize("///", "application/octet-stream", "att-1"))
            .isEqualTo("attachment-att-1");
        assertThat(UploadFileNames.sanitize("", null, null)).isEqualTo("attachment-file");
        assertThat(UploadFileNames.sanitize("   ", "text/plain",  "att-2")).isEqualTo("attachment-att-2.txt");
    }

    @Test
    void fallbackTokenIsSanitized() {
        assertThat(UploadFileNames.sanitize("", "image/gif", "../bad:name"))
            .isEqualTo("attachment-bad_name.gif");
    }

    @Test
    void keepsUnicodeNamesAndLengthChecksUseUtf8Bytes() {
        assertThat(UploadFileNames.sanitize("封面 图.png")).isEqualTo("封面 图.png");
        assertThat(UploadFileNames.fitsUploadNameLimit("a".repeat(255))).isTrue();
        assertThat(UploadFileNames.fitsUploadNameLimit("a".repeat(256))).isFalse();
        assertThat(UploadFileNames.fitsUploadNameLimit("中".repeat(85))).isTrue();
        assertThat(UploadFileNames.fitsUploadNameLimit("中".repeat(86))).isFalse();
    }

    @Test
    void infersExtensionsAndMediaTypes() {
        assertThat(UploadFileNames.inferExtension("image/png")).isEqualTo(".png");
        assertThat(UploadFileNames.inferExtension("IMAGE/JPEG")).isEqualTo(".jpg");
        assertThat(UploadFileNames.inferExtension(null)).isEmpty();
        assertThat(UploadFileNames.inferMediaType("photo.PNG")).contains("image/png");
        assertThat(UploadFileNames.inferMediaType("archive.tar.gz")).contains("application/gzip");
        assertThat(UploadFileNames.inferMediaType("unknown.xyz")).isEmpty();
    }
}
