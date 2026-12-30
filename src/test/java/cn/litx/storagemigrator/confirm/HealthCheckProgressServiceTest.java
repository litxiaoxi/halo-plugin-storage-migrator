package cn.litx.storagemigrator.confirm;

import static org.assertj.core.api.Assertions.assertThat;

import cn.litx.storagemigrator.model.HealthCheckStage;
import org.junit.jupiter.api.Test;

class HealthCheckProgressServiceTest {

    @Test
    void reportsStageCountsPercentAndCompletion() {
        var service = new HealthCheckProgressService();
        assertThat(service.snapshot("job-1").isAvailable()).isFalse();

        var run = service.begin("job-1");
        run.startStage(HealthCheckStage.CHECKING_NEW_ATTACHMENTS, 10);
        run.progress(3);
        var running = service.snapshot("job-1");
        assertThat(running.isAvailable()).isTrue();
        assertThat(running.isRunning()).isTrue();
        assertThat(running.getStage()).isEqualTo("CHECKING_NEW_ATTACHMENTS");
        assertThat(running.getStageLabel()).contains("新附件");
        assertThat(running.getProcessed()).isEqualTo(3);
        assertThat(running.getTotal()).isEqualTo(10);
        assertThat(running.getPercent()).isEqualTo(30.0);

        run.startStage(HealthCheckStage.SCANNING_REFERENCES, 0);
        var scanning = service.snapshot("job-1");
        assertThat(scanning.getProcessed()).isZero();
        assertThat(scanning.getTotal()).isZero();
        assertThat(scanning.getPercent()).isNull();

        run.advance();
        run.complete();
        var completed = service.snapshot("job-1");
        assertThat(completed.isRunning()).isFalse();
        assertThat(completed.getStage()).isEqualTo("COMPLETED");
        assertThat(completed.getCompletedAt()).isNotBlank();
        assertThat(completed.getError()).isNull();
    }

    @Test
    void failedRunKeepsErrorForProgressPolling() {
        var service = new HealthCheckProgressService();
        var run = service.begin("job-2");
        run.startStage(HealthCheckStage.CHECKING_OLD_ATTACHMENTS, 5);
        run.progress(2);
        run.fail(new IllegalStateException("probe failed"));

        var failed = service.snapshot("job-2");
        assertThat(failed.isRunning()).isFalse();
        assertThat(failed.getStage()).isEqualTo("FAILED");
        assertThat(failed.getError()).isEqualTo("probe failed");
        assertThat(failed.getProcessed()).isEqualTo(2);
    }
}
