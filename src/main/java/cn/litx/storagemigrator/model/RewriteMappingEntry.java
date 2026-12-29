package cn.litx.storagemigrator.model;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One old URL to new URL mapping entry fixed when entering the rewriting phase.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RewriteMappingEntry {

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private String oldUrl;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private String newUrl;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private String attachmentName;

    /**
     * New attachment created for {@link #attachmentName}; used to migrate
     * records that reference the attachment by name (for example Halo User
     * avatar annotations).
     */
    private String newAttachmentName;

    public RewriteMappingEntry(String oldUrl, String newUrl, String attachmentName) {
        this(oldUrl, newUrl, attachmentName, null);
    }
}
