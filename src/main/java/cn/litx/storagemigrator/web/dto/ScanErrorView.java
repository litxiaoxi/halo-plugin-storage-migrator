package cn.litx.storagemigrator.web.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Single record read failure during preview scanning.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ScanErrorView {

    private String group;

    private String version;

    private String kind;

    private String name;

    private String message;
}
