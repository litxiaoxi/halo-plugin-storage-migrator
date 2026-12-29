package cn.litx.storagemigrator.web.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Non-blocking source reachability warning.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SourceWarning {

    private String attachmentName;

    private String code;

    private String message;
}
