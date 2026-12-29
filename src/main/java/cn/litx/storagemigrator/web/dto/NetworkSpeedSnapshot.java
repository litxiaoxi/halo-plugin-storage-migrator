package cn.litx.storagemigrator.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Current host network throughput of the Halo instance returned by
 * {@code GET /network-speed}. Rates are aggregated over the sampling window.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class NetworkSpeedSnapshot {

    private boolean available;

    private long uploadBytesPerSecond;

    private long downloadBytesPerSecond;

    private String sampledAt;
}
