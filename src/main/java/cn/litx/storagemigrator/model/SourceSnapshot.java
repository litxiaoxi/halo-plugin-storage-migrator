package cn.litx.storagemigrator.model;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Whitelisted key fields of the old attachment. Old attachment annotations
 * are intentionally not copied here to avoid leaking sensitive information.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SourceSnapshot {

    private String displayName;

    private String groupName;

    private String ownerName;

    private String mediaType;

    @Schema(minimum = "0")
    private Long size;

    private List<String> tags;

    private String permalink;

    private Map<String, String> thumbnails;
}
