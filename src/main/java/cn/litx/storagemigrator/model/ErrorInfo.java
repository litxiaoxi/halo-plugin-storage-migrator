package cn.litx.storagemigrator.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Structured error record persisted on jobs, items and rewrite items.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ErrorInfo {

    private String code;

    private String message;

    public static ErrorInfo of(String code, String message) {
        return new ErrorInfo(code, message);
    }
}
