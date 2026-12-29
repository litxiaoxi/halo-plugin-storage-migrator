package cn.litx.storagemigrator.web.dto;

import java.util.List;
import lombok.Data;

/**
 * Request body of {@code POST /jobs/{name}/abandon}. When {@code itemNames}
 * is omitted or empty all currently FAILED items are abandoned.
 */
@Data
public class AbandonRequest {

    private List<String> itemNames;
}
