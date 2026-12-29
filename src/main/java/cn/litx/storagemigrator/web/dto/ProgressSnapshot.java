package cn.litx.storagemigrator.web.dto;

import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.UploadState;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.ArrayList;
import java.util.List;
import lombok.Data;

/**
 * Real-time transfer progress snapshot returned by
 * {@code GET /jobs/{name}/progress}. Read from the in-memory collector; never
 * persisted.
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ProgressSnapshot {

    private boolean available;

    private JobPhase phase;

    private boolean paused;

    private boolean pauseRequested;

    private String computedAt;

    private ItemCounts items;

    private Bytes bytes;

    private long speedBytesPerSecond;

    private Long etaSeconds;

    private List<ActiveItem> activeItems = new ArrayList<>();

    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ItemCounts {

        private int total;

        private int completed;

        private int succeeded;

        private int failed;

        private int abandoned;

        private int inProgress;
    }

    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Bytes {

        private Long totalBytes;

        private long transferredBytes;

        private double percent;

        private String percentBasis;
    }

    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ActiveItem {

        private String itemName;

        private UploadState state;

        private long bytesTransferred;

        private Long totalBytes;

        private long speedBytesPerSecond;

        private Double percent;
    }
}
