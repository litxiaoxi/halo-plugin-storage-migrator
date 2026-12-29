package cn.litx.storagemigrator.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;
import lombok.Getter;

/**
 * Unified error response body: {@code code}, user-facing Chinese
 * {@code message} and optional structured {@code details}.
 */
@Getter
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ApiError {

    private final String code;

    private final String message;

    private final Map<String, Object> details;

    public ApiError(String code, String message, Map<String, Object> details) {
        this.code = code;
        this.message = message;
        this.details = details;
    }
}
