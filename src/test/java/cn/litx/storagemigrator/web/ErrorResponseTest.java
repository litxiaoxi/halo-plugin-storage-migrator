package cn.litx.storagemigrator.web;

import static org.assertj.core.api.Assertions.assertThat;

import cn.litx.storagemigrator.support.HaloJson;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.server.EntityResponse;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ServerWebInputException;

class ErrorResponseTest {

    @Test
    void businessErrorsCarryStatusAndStructuredDetails() {
        var notFound = MigrationException.jobNotFound("job-1");
        assertThat(notFound.status()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(notFound.code()).isEqualTo("migration.job.notFound");
        assertThat(notFound.getMessage()).isEqualTo("迁移任务不存在");
        assertThat(notFound.details()).containsEntry("jobName", "job-1");

        var active = MigrationException.taskAlreadyActive("job-1", "RUNNING", "MIGRATION");
        assertThat(active.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(active.code()).isEqualTo("migration.task.alreadyActive");
        assertThat(active.details()).containsEntry("activeJobName", "job-1")
            .containsEntry("phase", "RUNNING")
            .containsEntry("purpose", "MIGRATION");

        var failed = MigrationException.confirmHealthCheckFailed(List.of("failure"), List.of("issue"), List.of("warn"));
        assertThat(failed.status()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
        assertThat(failed.code()).isEqualTo("migration.confirm.healthCheckFailed");
        assertThat(failed.details()).containsKeys("failures", "unverifiable", "warnings");

        var disposition = MigrationException.dispositionRequired(
            "oldAttachmentDisposition", List.of("KEEP_OLD", "DELETE_OLD"));
        assertThat(disposition.status()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(disposition.code()).isEqualTo("migration.job.dispositionRequired");
        assertThat(disposition.details()).containsEntry("field", "oldAttachmentDisposition")
            .containsEntry("allowedValues", List.of("KEEP_OLD", "DELETE_OLD"));

        var invalid = MigrationException.requestInvalid("attachmentNames", "must_not_be_empty");
        assertThat(invalid.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(invalid.code()).isEqualTo("migration.request.invalid");
        assertThat(invalid.details()).containsEntry("field", "attachmentNames")
            .containsEntry("reason", "must_not_be_empty");

        var internal = MigrationException.internal("trace-1");
        assertThat(internal.status()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(internal.code()).isEqualTo("migration.internal");
        assertThat(internal.details()).containsEntry("traceId", "trace-1");
    }

    @Test
    void apiErrorJsonOmitsNullDetails() {
        var withDetails = HaloJson.toMap(new ApiError("migration.job.notFound", "迁移任务不存在",
            Map.of("jobName", "job-1")));
        assertThat(withDetails).containsEntry("code", "migration.job.notFound")
            .containsEntry("message", "迁移任务不存在");
        assertThat(detailsMap(withDetails)).containsEntry("jobName", "job-1");

        var withoutDetails = HaloJson.toMap(new ApiError("migration.internal", "服务端内部错误", null));
        assertThat(withoutDetails).containsOnlyKeys("code", "message");
    }

    @Test
    void errorResponderMapsBusinessInputAndUnexpectedErrors() {
        var conflict = MigrationException.taskAlreadyActive("job-1", "RUNNING", "MIGRATION");
        var response = ApiErrorResponder.error(new CompletionException(conflict)).block();
        assertThat(response.statusCode()).isEqualTo(HttpStatus.CONFLICT);
        var body = entityMap(response);
        assertThat(body).containsEntry("code", "migration.task.alreadyActive");
        assertThat(detailsMap(body)).containsEntry("activeJobName", "job-1");

        var badInput = ApiErrorResponder.error(new ServerWebInputException("bad")).block();
        assertThat(badInput.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        var badBody = entityMap(badInput);
        assertThat(badBody).containsEntry("code", "migration.request.invalid");
        assertThat(detailsMap(badBody)).containsEntry("field", "body");

        var unexpected = ApiErrorResponder.error(new IllegalStateException("boom")).block();
        assertThat(unexpected.statusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        var unexpectedBody = entityMap(unexpected);
        assertThat(unexpectedBody).containsEntry("code", "migration.internal");
        var details = detailsMap(unexpectedBody);
        assertThat(details.get("traceId")).isInstanceOf(String.class);
        assertThat((String) details.get("traceId")).isNotBlank();
    }

    @Test
    void unwrapFindsNestedKnownException() {
        var migration = MigrationException.jobNotFound("job-1");
        assertThat(ApiErrorResponder.unwrap(new CompletionException(migration))).isSameAs(migration);
        var plain = new IllegalStateException("plain");
        assertThat(ApiErrorResponder.unwrap(plain)).isSameAs(plain);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> detailsMap(Map<String, Object> body) {
        return (Map<String, Object>) body.get("details");
    }

    private static Map<String, Object> entityMap(ServerResponse response) {
        assertThat(response).isInstanceOf(EntityResponse.class);
        var entity = ((EntityResponse<?>) response).entity();
        return HaloJson.toMap(entity);
    }
}
