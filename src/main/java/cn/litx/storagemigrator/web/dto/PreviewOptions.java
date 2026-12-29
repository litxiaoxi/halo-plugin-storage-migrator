package cn.litx.storagemigrator.web.dto;

import lombok.Data;

/**
 * Options of {@code POST /preview}.
 */
@Data
public class PreviewOptions {

    private Boolean rewriteReferences;
}
