package cn.litx.storagemigrator.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Job options. {@code rewriteReferences} is the only accepted option at
 * creation; disposition fields are captured only so requests trying to choose
 * old/new attachment disposition during creation can be rejected.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class JobOptions {

    private Boolean rewriteReferences;

    private Object oldAttachmentDisposition;

    private Object newAttachmentDisposition;

    public JobOptions(Boolean rewriteReferences) {
        this.rewriteReferences = rewriteReferences;
    }
}
