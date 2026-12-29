package cn.litx.storagemigrator.web.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.LinkedHashMap;

/**
 * Response shape of {@code POST /attachments/-/reference-stats}: attachment
 * metadata.name to its reference statistics. Used for OpenAPI schema
 * generation; the handler serializes the same JSON object.
 */
public class ReferenceStatsMap extends LinkedHashMap<String, ReferenceStats> {

    /**
     * Hidden from the schema so the map does not expose a bogus {@code empty}
     * boolean property through Map's {@code isEmpty()} getter.
     */
    @Override
    @Schema(hidden = true)
    public boolean isEmpty() {
        return super.isEmpty();
    }
}
