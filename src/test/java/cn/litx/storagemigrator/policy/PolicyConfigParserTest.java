package cn.litx.storagemigrator.policy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;

class PolicyConfigParserTest {

    private static ConfigMap configMap(String defaultJson) {
        var configMap = new ConfigMap();
        var metadata = new Metadata();
        metadata.setName("p-config");
        configMap.setMetadata(metadata);
        if (defaultJson != null) {
            configMap.setData(Map.of("default", defaultJson));
        } else {
            configMap.setData(Map.of());
        }
        return configMap;
    }

    @Test
    void parsesAllRecognizedFields() {
        var parsed = PolicyConfigParser.parse("p-config", configMap("""
            {
              "maxFileSize": 10485760,
              "allowedFileTypes": ["image", "Video", "bogus"],
              "extensions": ["jpg", ".Png"],
              "unknown": {"secret": "value"}
            }
            """));
        assertThat(parsed.valid()).isTrue();
        assertThat(parsed.constraints().getMaxFileSize()).isEqualTo(10485760L);
        assertThat(parsed.constraints().getAllowedFileTypes())
            .containsExactly("IMAGE", "VIDEO");
        assertThat(parsed.constraints().getExtensions())
            .containsExactly(".jpg", ".png");
    }

    @Test
    void parsesDataSizeStringsAndMegabyteField() {
        var fromString = PolicyConfigParser.parse("p-config",
            configMap("{\"maxFileSize\": \"10MB\"}"));
        assertThat(fromString.constraints().getMaxFileSize()).isEqualTo(10L * 1024 * 1024);

        var fromMb = PolicyConfigParser.parse("p-config",
            configMap("{\"maxFileSizeMb\": 5}"));
        assertThat(fromMb.constraints().getMaxFileSize()).isEqualTo(5L * 1024 * 1024);
    }

    @Test
    void missingOrEmptyFieldsMeanUnlimited() {
        var parsed = PolicyConfigParser.parse("p-config", configMap("{}"));
        assertThat(parsed.valid()).isTrue();
        assertThat(parsed.hasRestrictions()).isFalse();
        assertThat(parsed.constraints().getMaxFileSize()).isNull();
        assertThat(parsed.constraints().getAllowedFileTypes()).isNull();
        assertThat(parsed.constraints().getExtensions()).isNull();
    }

    @Test
    void malformedFieldsAreIgnoredIndividually() {
        var parsed = PolicyConfigParser.parse("p-config", configMap("""
            {
              "maxFileSize": "not-a-size",
              "allowedFileTypes": 42,
              "extensions": ["jpg"]
            }
            """));
        assertThat(parsed.valid()).isTrue();
        assertThat(parsed.constraints().getMaxFileSize()).isNull();
        assertThat(parsed.constraints().getAllowedFileTypes()).isNull();
        assertThat(parsed.constraints().getExtensions()).containsExactly(".jpg");
    }

    @Test
    void commaSeparatedStringsAreAccepted() {
        var parsed = PolicyConfigParser.parse("p-config", configMap("""
            {
              "allowedFileTypes": "IMAGE, SVG",
              "extensions": "jpg, png"
            }
            """));
        assertThat(parsed.constraints().getAllowedFileTypes())
            .containsExactly("IMAGE", "SVG");
        assertThat(parsed.constraints().getExtensions())
            .containsExactly(".jpg", ".png");
    }

    @Test
    void invalidConfigurationsReturnInvalid() {
        assertThat(PolicyConfigParser.parse("", configMap("{}")).valid()).isFalse();
        assertThat(PolicyConfigParser.parse("p-config", null).valid()).isFalse();
        assertThat(PolicyConfigParser.parse("p-config", configMap(null)).valid()).isFalse();
        assertThat(PolicyConfigParser.parse("p-config", configMap("not-json")).valid()).isFalse();
        assertThat(PolicyConfigParser.parse("p-config", configMap("[1,2]")).valid()).isFalse();
    }
}
