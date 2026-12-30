package cn.litx.storagemigrator.web;

import cn.litx.storagemigrator.analysis.AnalysisDtos;
import cn.litx.storagemigrator.analysis.AnalysisService;
import cn.litx.storagemigrator.confirm.ConfirmControlService;
import cn.litx.storagemigrator.confirm.ForceFinalizeService;
import cn.litx.storagemigrator.job.CleanupRetryService;
import cn.litx.storagemigrator.job.JobCancellationService;
import cn.litx.storagemigrator.job.JobControlService;
import cn.litx.storagemigrator.job.JobCreationService;
import cn.litx.storagemigrator.job.JobForceAbortService;
import cn.litx.storagemigrator.job.JobProgressService;
import cn.litx.storagemigrator.job.JobQueryService;
import cn.litx.storagemigrator.policy.PolicyService;
import cn.litx.storagemigrator.rewrite.RewriteControlService;
import cn.litx.storagemigrator.rewrite.RewriteDecisionService;
import cn.litx.storagemigrator.rollback.RollbackControlService;
import cn.litx.storagemigrator.rollback.RollbackWarningService;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.web.dto.AbandonRequest;
import cn.litx.storagemigrator.web.dto.ActiveJobResponse;
import cn.litx.storagemigrator.web.dto.AttachmentGroupListResponse;
import cn.litx.storagemigrator.web.dto.AttachmentReferenceStatsRequest;
import cn.litx.storagemigrator.web.dto.AttachmentSummary;
import cn.litx.storagemigrator.web.dto.CancelRequest;
import cn.litx.storagemigrator.web.dto.CleanupRetryRequest;
import cn.litx.storagemigrator.web.dto.ConfirmRequest;
import cn.litx.storagemigrator.web.dto.ForceAbortRequest;
import cn.litx.storagemigrator.web.dto.ForceFinalizeRequest;
import cn.litx.storagemigrator.web.dto.JobCreateRequest;
import cn.litx.storagemigrator.model.HealthCheckResult;
import cn.litx.storagemigrator.web.dto.ItemDetail;
import cn.litx.storagemigrator.web.dto.JobDetail;
import cn.litx.storagemigrator.web.dto.JobSummary;
import cn.litx.storagemigrator.web.dto.NetworkSpeedSnapshot;
import cn.litx.storagemigrator.web.dto.PolicyListResponse;
import cn.litx.storagemigrator.web.dto.PrecheckResponse;
import cn.litx.storagemigrator.web.dto.PrecheckRequest;
import cn.litx.storagemigrator.web.dto.PreviewRequest;
import cn.litx.storagemigrator.web.dto.PreviewResponse;
import cn.litx.storagemigrator.web.dto.ProgressSnapshot;
import cn.litx.storagemigrator.web.dto.ReferenceStatsMap;
import cn.litx.storagemigrator.web.dto.RetryRequest;
import cn.litx.storagemigrator.web.dto.RewriteItemDetail;
import cn.litx.storagemigrator.web.dto.RewriteDecisionRequest;
import cn.litx.storagemigrator.web.dto.RewriteItemRollbackRequest;
import cn.litx.storagemigrator.web.dto.RollbackDispositionRequest;
import cn.litx.storagemigrator.web.dto.RollbackWarningsResult;
import cn.litx.storagemigrator.web.dto.RollbackResolveRequest;
import cn.litx.storagemigrator.web.dto.SameLineageLiveAttachmentView;
import static org.springdoc.core.fn.builders.apiresponse.Builder.responseBuilder;
import static org.springdoc.core.fn.builders.content.Builder.contentBuilder;
import static org.springdoc.core.fn.builders.parameter.Builder.parameterBuilder;
import static org.springdoc.core.fn.builders.requestbody.Builder.requestBodyBuilder;
import static org.springdoc.core.fn.builders.schema.Builder.schemaBuilder;
import static run.halo.app.extension.ListResult.generateGenericClass;

import io.swagger.v3.oas.annotations.enums.ParameterIn;
import java.security.Principal;
import lombok.RequiredArgsConstructor;
import org.springdoc.core.fn.builders.operation.Builder;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.HandlerFunction;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

/**
 * Console API endpoints under
 * {@code /apis/console.api.storage-migrator.litx.cn/v1alpha1}.
 */
@Component
@RequiredArgsConstructor
public class StorageMigratorEndpoint implements CustomEndpoint {

    public static final String API_GROUP = "console.api.storage-migrator.litx.cn";
    public static final String API_VERSION = "v1alpha1";
    public static final String API_PREFIX = "/apis/" + API_GROUP + "/" + API_VERSION;

    private final PolicyService policyService;
    private final AttachmentQueryService attachmentQueryService;
    private final PrecheckService precheckService;
    private final PreviewService previewService;
    private final JobCreationService jobCreationService;
    private final JobQueryService jobQueryService;
    private final JobProgressService jobProgressService;
    private final JobControlService jobControlService;
    private final JobCancellationService jobCancellationService;
    private final CleanupRetryService cleanupRetryService;
    private final JobForceAbortService jobForceAbortService;
    private final RewriteControlService rewriteControlService;
    private final RewriteDecisionService rewriteDecisionService;
    private final RollbackControlService rollbackControlService;
    private final RollbackWarningService rollbackWarningService;
    private final ConfirmControlService confirmControlService;
    private final ForceFinalizeService forceFinalizeService;
    private final NetworkSpeedService networkSpeedService;
    private final AttachmentMigrationStatusService attachmentStatusService;
    private final AnalysisService analysisService;

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion(API_GROUP, API_VERSION);
    }

    private static final String TAG = "StorageMigratorV1alpha1Console";

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return SpringdocRouteBuilder.route()
            .GET("policies", this::listPolicies,
                op("ListStoragePolicies", "List storage policies with masked summaries.",
                    PolicyListResponse.class))
            .GET("attachments", this::listAttachments, builder -> {
                base(builder, "ListStorageAttachments",
                    "List attachments of a storage policy with migration status.",
                    generateGenericClass(AttachmentSummary.class));
                query(builder, "policy", "Storage policy metadata.name.", true, String.class);
                query(builder, "keyword", "Filter by attachment name or display name.", false,
                    String.class);
                query(builder, "mediaType", "Filter by media type.", false, String.class);
                query(builder, "groupName", "Filter by attachment group.", false, String.class);
                query(builder, "status", "Filter by migration status.", false, String.class);
                query(builder, "page", "Page number starting from 1.",
                    false, Integer.class);
                query(builder, "size", "Page size, 1..200.", false, Integer.class);
            })
            .POST("attachments/-/reference-stats", this::attachmentReferenceStats, builder -> {
                base(builder, "GetAttachmentReferenceStats",
                    "Count records referencing the selected attachments.",
                    ReferenceStatsMap.class);
                body(builder, AttachmentReferenceStatsRequest.class, true);
            })
            .GET("attachment-groups", this::listAttachmentGroups,
                op("ListAttachmentGroups", "List attachment groups.",
                    AttachmentGroupListResponse.class))
            .GET("network-speed", this::networkSpeed,
                op("GetNetworkSpeed", "Sample aggregate host network speed.",
                    NetworkSpeedSnapshot.class))
            .POST("selections", this::createSelection,
                op("CreateSelection", "Create an empty attachment selection snapshot.",
                    AnalysisDtos.SelectionView.class))
            .POST("selections/{name}/names", this::appendSelectionNames,
                op("AppendSelectionNames", "Append one bounded page to a selection.",
                    AnalysisDtos.SelectionView.class))
            .POST("selections/{name}/finalize", this::finalizeSelection,
                op("FinalizeSelection", "Freeze a selection before starting an analysis.",
                    AnalysisDtos.SelectionView.class))
            .GET("selections/{name}", this::getSelection,
                op("GetSelection", "Read selection progress and total.",
                    AnalysisDtos.SelectionView.class))
            .POST("analyses", this::createAnalysis,
                op("CreateAnalysis", "Queue a batched precheck or impact analysis.",
                    AnalysisDtos.AnalysisView.class))
            .GET("analyses/{name}", this::getAnalysis,
                op("GetAnalysis", "Read analysis progress.", AnalysisDtos.AnalysisView.class))
            .POST("analyses/{name}/cancel", this::cancelAnalysis,
                op("CancelAnalysis", "Stop an analysis after its current batch.",
                    AnalysisDtos.AnalysisView.class))
            .POST("analyses/{name}/retry", this::retryAnalysis,
                op("RetryAnalysis", "Retry the failed batch of an analysis.",
                    AnalysisDtos.AnalysisView.class))
            .GET("analyses/{name}/precheck", this::precheckPage,
                op("GetPrecheckPage", "Read one page of precheck results.",
                    AnalysisDtos.PrecheckPage.class))
            .GET("analyses/{name}/records", this::previewRecordPage,
                op("GetPreviewRecordPage", "Read one page of merged impact records.",
                    AnalysisDtos.PreviewRecordPage.class))
            .GET("analyses/{name}/impacts", this::impactPage,
                op("GetImpactPage", "Read one page of per-attachment impact counts.",
                    AnalysisDtos.ImpactPage.class))
            .GET("analyses/{name}/errors", this::previewErrorsPage,
                op("GetPreviewErrorPage", "Read one page of reference scan errors.",
                    AnalysisDtos.ErrorPage.class))
            .GET("analyses/{name}/summary", this::previewSummary,
                op("GetPreviewSummary", "Read the completed impact summary.",
                    AnalysisDtos.PreviewFinal.class))
            .POST("precheck", this::precheck, builder -> {
                base(builder, "PrecheckMigration",
                    "Run target policy compatibility and source reachability precheck.",
                    PrecheckResponse.class);
                body(builder, PrecheckRequest.class, true);
            })
            .POST("preview", this::preview, builder -> {
                base(builder, "PreviewMigration",
                    "Preview the impact of rewriting references to the selected attachments.",
                    PreviewResponse.class);
                body(builder, PreviewRequest.class, true);
            })
            .GET("active-job", this::activeJob,
                op("GetActiveJob", "Get the current active migration job and lock.",
                    ActiveJobResponse.class))
            .POST("jobs", afterMutation(this::createJob), builder -> {
                builder.operationId("CreateMigrationJob")
                    .description("Create a migration job for the selected attachments.")
                    .tag(TAG)
                    .requestBody(requestBodyBuilder().required(true)
                        .content(contentBuilder()
                            .mediaType(MediaType.APPLICATION_JSON_VALUE)
                            .schema(schemaBuilder()
                                .implementation(JobCreateRequest.class))))
                    .response(responseBuilder().responseCode("201")
                        .implementation(JobDetail.class));
            })
            .GET("jobs", this::listJobs, builder -> {
                base(builder, "ListMigrationJobs", "List migration jobs.",
                    generateGenericClass(JobSummary.class));
                query(builder, "page", "Page number starting from 1; 0 disables pagination.",
                    false, Integer.class);
                query(builder, "size", "Page size, 1..100.", false, Integer.class);
            })
            .GET("jobs/{name}", this::jobDetail, builder -> {
                base(builder, "GetMigrationJob", "Get migration job detail.", JobDetail.class);
                path(builder, "name", "Migration job metadata.name.");
                query(builder, "includeLists",
                    "Whether to embed item and rewrite item lists; defaults to true.", false,
                    Boolean.class);
            })
            .GET("jobs/{name}/same-lineage-attachments", this::jobSameLineageAttachments,
                builder -> {
                    builder.operationId("ListJobSameLineageAttachments")
                        .description("List live attachments of the same lineage as the job.")
                        .tag(TAG)
                        .parameter(parameterBuilder().name("name")
                            .description("Migration job metadata.name.")
                            .in(ParameterIn.PATH).required(true)
                            .implementation(String.class))
                        .response(responseBuilder()
                            .implementationArray(SameLineageLiveAttachmentView.class));
                })
            .GET("jobs/{name}/items", this::jobItems, builder -> {
                base(builder, "ListJobItems", "List migration items of a job.",
                    generateGenericClass(ItemDetail.class));
                path(builder, "name", "Migration job metadata.name.");
                query(builder, "state", "Filter by item upload state.", false, String.class);
                query(builder, "page", "Page number starting from 1; 0 disables pagination.",
                    false, Integer.class);
                query(builder, "size", "Page size, 1..100.", false, Integer.class);
            })
            .GET("jobs/{name}/rewrite-items", this::jobRewriteItems, builder -> {
                base(builder, "ListJobRewriteItems", "List rewrite items of a job.",
                    generateGenericClass(RewriteItemDetail.class));
                path(builder, "name", "Migration job metadata.name.");
                query(builder, "state", "Filter by rewrite item state.", false, String.class);
                query(builder, "page", "Page number starting from 1; 0 disables pagination.",
                    false, Integer.class);
                query(builder, "size", "Page size, 1..100.", false, Integer.class);
            })
            .GET("jobs/{name}/progress", this::jobProgress, builder -> {
                base(builder, "GetJobProgress", "Get real-time progress of a migration job.",
                    ProgressSnapshot.class);
                path(builder, "name", "Migration job metadata.name.");
            })
            .POST("jobs/{name}/pause", afterMutation(this::pauseJob), builder -> {
                base(builder, "PauseJob", "Request pausing a running migration job.",
                    JobDetail.class);
                path(builder, "name", "Migration job metadata.name.");
            })
            .POST("jobs/{name}/resume", afterMutation(this::resumeJob), builder -> {
                base(builder, "ResumeJob", "Resume a paused migration job.", JobDetail.class);
                path(builder, "name", "Migration job metadata.name.");
            })
            .POST("jobs/{name}/retry", afterMutation(this::retryJob), builder -> {
                base(builder, "RetryJob", "Retry failed items of a migration job.",
                    JobDetail.class);
                path(builder, "name", "Migration job metadata.name.");
                body(builder, RetryRequest.class, false);
            })
            .POST("jobs/{name}/abandon", afterMutation(this::abandonJob), builder -> {
                base(builder, "AbandonJob", "Abandon failed items of a migration job.",
                    JobDetail.class);
                path(builder, "name", "Migration job metadata.name.");
                body(builder, AbandonRequest.class, false);
            })
            .POST("jobs/{name}/cancel", afterMutation(this::cancelJob), builder -> {
                base(builder, "CancelJob", "Cancel a migration job.", JobDetail.class);
                path(builder, "name", "Migration job metadata.name.");
                body(builder, CancelRequest.class, false);
            })
            .POST("jobs/{name}/rewrite-decision", afterMutation(this::rewriteDecision), builder -> {
                base(builder, "DecideRewrite",
                    "Decide whether to rewrite references after all attachments transferred.",
                    JobDetail.class);
                path(builder, "name", "Migration job metadata.name.");
                body(builder, RewriteDecisionRequest.class, false);
            })
            .POST("jobs/{name}/rewrite-items/{rewriteItemName}/exclude",
                afterMutation(this::excludeRewriteItem), builder -> {
                    base(builder, "ExcludeRewriteItem",
                        "Exclude a rewrite item from reference rewriting.", JobDetail.class);
                    path(builder, "name", "Migration job metadata.name.");
                    path(builder, "rewriteItemName", "Rewrite item metadata.name.");
                })
            .POST("jobs/{name}/rewrite-items/{rewriteItemName}/rollback",
                afterMutation(this::rollbackRewriteItem), builder -> {
                    base(builder, "RollbackRewriteItem",
                        "Roll back a single rewritten record.", RewriteItemDetail.class);
                    path(builder, "name", "Migration job metadata.name.");
                    path(builder, "rewriteItemName", "Rewrite item metadata.name.");
                    body(builder, RewriteItemRollbackRequest.class, false);
                })
            .GET("jobs/{name}/rollback-warnings", this::rollbackWarnings, builder -> {
                base(builder, "GetRollbackWarnings", "Preview rollback warnings of a job.",
                    RollbackWarningsResult.class);
                path(builder, "name", "Migration job metadata.name.");
            })
            .POST("jobs/{name}/rollback", afterMutation(this::rollbackJob), builder -> {
                base(builder, "RollbackJob", "Start a whole-job rollback.", JobDetail.class);
                path(builder, "name", "Migration job metadata.name.");
            })
            .POST("jobs/{name}/rollback-resolve", afterMutation(this::rollbackResolve), builder -> {
                base(builder, "ResolveRollbackConflict",
                    "Resolve a rollback conflict for one rewrite item.", JobDetail.class);
                path(builder, "name", "Migration job metadata.name.");
                body(builder, RollbackResolveRequest.class, true);
            })
            .POST("jobs/{name}/rollback-disposition",
                afterMutation(this::rollbackDisposition), builder -> {
                    base(builder, "SetRollbackDisposition",
                        "Choose whether to keep or delete new attachments after rollback.",
                        JobDetail.class);
                    path(builder, "name", "Migration job metadata.name.");
                    body(builder, RollbackDispositionRequest.class, true);
                })
            .POST("jobs/{name}/health-check", afterMutation(this::healthCheckJob), builder -> {
                base(builder, "HealthCheckJob",
                    "Verify new attachments and references before confirmation.",
                    HealthCheckResult.class);
                path(builder, "name", "Migration job metadata.name.");
            })
            .GET("jobs/{name}/health-check/progress", this::healthCheckProgressJob, builder -> {
                base(builder, "GetHealthCheckProgress",
                    "Read real-time progress of the confirmation health check.",
                    cn.litx.storagemigrator.web.dto.HealthCheckProgressView.class);
                path(builder, "name", "Migration job metadata.name.");
            })
            .POST("jobs/{name}/confirm", afterMutation(this::confirmJob), builder -> {
                base(builder, "ConfirmJob",
                    "Confirm the migration result and choose old attachment disposition.",
                    JobDetail.class);
                path(builder, "name", "Migration job metadata.name.");
                body(builder, ConfirmRequest.class, false);
            })
            .POST("jobs/{name}/cleanup-items/{itemName}/force-finalize",
                afterMutation(this::forceFinalizeCleanupItem), builder -> {
                    base(builder, "ForceFinalizeCleanupItem",
                        "Force-finalize a cleanup item as an administrator.", JobDetail.class);
                    path(builder, "name", "Migration job metadata.name.");
                    path(builder, "itemName", "Migration item metadata.name.");
                    body(builder, ForceFinalizeRequest.class, false);
                })
            .POST("jobs/{name}/cleanup-retry", afterMutation(this::cleanupRetryJob), builder -> {
                base(builder, "CleanupRetryJob", "Retry pending cleanup of a terminal job.",
                    JobDetail.class);
                path(builder, "name", "Migration job metadata.name.");
                body(builder, CleanupRetryRequest.class, true);
            })
            .POST("jobs/{name}/force-abort", afterMutation(this::forceAbortJob), builder -> {
                base(builder, "ForceAbortJob", "Force-abort an active migration job.",
                    JobDetail.class);
                path(builder, "name", "Migration job metadata.name.");
                body(builder, ForceAbortRequest.class, true);
            })
            .build();
    }

    private static java.util.function.Consumer<Builder> op(String operationId,
        String description, Class<?> responseType) {
        return builder -> base(builder, operationId, description, responseType);
    }

    private static void base(Builder builder, String operationId, String description,
        Class<?> responseType) {
        builder.operationId(operationId)
            .description(description)
            .tag(TAG)
            .response(responseBuilder().implementation(responseType));
    }

    private static void path(Builder builder, String name, String description) {
        builder.parameter(parameterBuilder().name(name).description(description)
            .in(ParameterIn.PATH).required(true).implementation(String.class));
    }

    private static void query(Builder builder, String name, String description,
        boolean required, Class<?> type) {
        builder.parameter(parameterBuilder().name(name).description(description)
            .in(ParameterIn.QUERY).required(required).implementation(type));
    }

    private static void body(Builder builder, Class<?> bodyType, boolean required) {
        builder.requestBody(requestBodyBuilder().required(required)
            .content(contentBuilder().mediaType(MediaType.APPLICATION_JSON_VALUE)
                .schema(schemaBuilder().implementation(bodyType))));
    }

    private HandlerFunction<ServerResponse> afterMutation(
        HandlerFunction<ServerResponse> handler) {
        return request -> handler.handle(request)
            .doFinally(signal -> attachmentStatusService.invalidateScanCache());
    }

    private Mono<ServerResponse> listPolicies(ServerRequest request) {
        return ApiErrorResponder.ok(
            policyService.listSummaries().map(PolicyListResponse::new));
    }

    private Mono<ServerResponse> listAttachments(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.defer(() -> {
            var policy = Texts.trimToNull(request.queryParam("policy").orElse(null));
            if (policy == null) {
                return Mono.error(MigrationException.requestInvalid("policy", "required"));
            }
            var pageParams = PageParams.from(request, PageParams.ATTACHMENT_MAX_SIZE);
            var keyword = request.queryParam("keyword").orElse(null);
            var mediaType = request.queryParam("mediaType").orElse(null);
            var groupName = request.queryParam("groupName").orElse(null);
            var status = request.queryParam("status").orElse(null);
            return attachmentQueryService.list(policy, keyword, mediaType, groupName, status,
                pageParams);
        }));
    }

    private Mono<ServerResponse> listAttachmentGroups(ServerRequest request) {
        return ApiErrorResponder.ok(attachmentQueryService.listGroups()
            .map(AttachmentGroupListResponse::new));
    }

    private Mono<ServerResponse> attachmentReferenceStats(ServerRequest request) {
        return ApiErrorResponder.ok(request.bodyToMono(AttachmentReferenceStatsRequest.class)
            .switchIfEmpty(Mono.error(MigrationException.requestInvalid("body", "required")))
            .flatMap(body -> attachmentQueryService.referenceStats(body.getAttachmentNames(),
                body.isRefresh())));
    }

    private Mono<ServerResponse> jobSameLineageAttachments(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.defer(
            () -> jobQueryService.sameLineageAttachments(request.pathVariable("name"))));
    }

    private Mono<ServerResponse> networkSpeed(ServerRequest request) {
        return ApiErrorResponder.ok(
            Mono.fromCallable(networkSpeedService::sample)
                .subscribeOn(Schedulers.boundedElastic()));
    }

    private Mono<ServerResponse> createSelection(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(AnalysisDtos.SelectionCreateRequest.class)
                .switchIfEmpty(Mono.error(
                    MigrationException.requestInvalid("body", "required")))
                .flatMap(body -> currentOperator(request)
                    .flatMap(operator -> Mono.fromCallable(() ->
                        analysisService.createSelection(body, operator))
                        .subscribeOn(Schedulers.boundedElastic()))));
    }

    private Mono<ServerResponse> appendSelectionNames(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(AnalysisDtos.SelectionNamesRequest.class)
                .switchIfEmpty(Mono.error(
                    MigrationException.requestInvalid("body", "required")))
                .flatMap(body -> Mono.fromCallable(() ->
                    analysisService.appendNames(request.pathVariable("name"), body))
                    .subscribeOn(Schedulers.boundedElastic())));
    }

    private Mono<ServerResponse> finalizeSelection(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.fromCallable(() ->
            analysisService.finalizeSelection(request.pathVariable("name"), false))
            .subscribeOn(Schedulers.boundedElastic()));
    }

    private Mono<ServerResponse> getSelection(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.fromCallable(() ->
            analysisService.selection(request.pathVariable("name")))
            .subscribeOn(Schedulers.boundedElastic()));
    }

    private Mono<ServerResponse> createAnalysis(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(AnalysisDtos.AnalysisCreateRequest.class)
                .switchIfEmpty(Mono.error(
                    MigrationException.requestInvalid("body", "required")))
                .flatMap(body -> currentOperator(request)
                    .flatMap(operator -> Mono.fromCallable(() ->
                        analysisService.createTask(body, operator))
                        .subscribeOn(Schedulers.boundedElastic()))));
    }

    private Mono<ServerResponse> getAnalysis(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.fromCallable(() ->
            analysisService.task(request.pathVariable("name")))
            .subscribeOn(Schedulers.boundedElastic()));
    }

    private Mono<ServerResponse> cancelAnalysis(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.fromCallable(() ->
            analysisService.cancel(request.pathVariable("name")))
            .subscribeOn(Schedulers.boundedElastic()));
    }

    private Mono<ServerResponse> retryAnalysis(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.fromCallable(() ->
            analysisService.retry(request.pathVariable("name")))
            .subscribeOn(Schedulers.boundedElastic()));
    }

    private Mono<ServerResponse> precheckPage(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.fromCallable(() ->
            analysisService.precheckPage(request.pathVariable("name"),
                page(request), 20))
            .subscribeOn(Schedulers.boundedElastic()));
    }

    private Mono<ServerResponse> previewRecordPage(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.fromCallable(() ->
            analysisService.previewPage(request.pathVariable("name"),
                page(request), 50))
            .subscribeOn(Schedulers.boundedElastic()));
    }

    private Mono<ServerResponse> impactPage(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.fromCallable(() ->
            analysisService.impactPage(request.pathVariable("name"),
                page(request), 50))
            .subscribeOn(Schedulers.boundedElastic()));
    }

    private Mono<ServerResponse> previewErrorsPage(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.fromCallable(() ->
            analysisService.errorsPage(request.pathVariable("name"),
                page(request), 50))
            .subscribeOn(Schedulers.boundedElastic()));
    }

    private Mono<ServerResponse> previewSummary(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.fromCallable(() ->
            analysisService.previewFinal(request.pathVariable("name")))
            .subscribeOn(Schedulers.boundedElastic()));
    }

    private static int page(ServerRequest request) {
        return request.queryParam("page").map(value -> {
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException ignored) {
                throw MigrationException.requestInvalid("page", "must_be_positive");
            }
        }).orElse(1);
    }

    private Mono<ServerResponse> precheck(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(PrecheckRequest.class)
                .switchIfEmpty(Mono.error(
                    MigrationException.requestInvalid("body", "required")))
                .flatMap(precheckService::precheck));
    }

    private Mono<ServerResponse> preview(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(PreviewRequest.class)
                .switchIfEmpty(Mono.error(
                    MigrationException.requestInvalid("body", "required")))
                .flatMap(previewService::preview));
    }

    private Mono<ServerResponse> activeJob(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.defer(jobQueryService::activeJob));
    }

    private Mono<ServerResponse> createJob(ServerRequest request) {
        return ApiErrorResponder.createdWithLocation(
            detail -> API_PREFIX + "/jobs/" + ((JobDetail) detail).getName(),
            request.bodyToMono(JobCreateRequest.class)
                .switchIfEmpty(Mono.error(
                    MigrationException.requestInvalid("body", "required")))
                .flatMap(body -> currentOperator(request)
                    .flatMap(operator -> jobCreationService.create(body, operator))));
    }

    private Mono<ServerResponse> listJobs(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.defer(
            () -> jobQueryService.list(PageParams.from(request))));
    }

    private Mono<ServerResponse> jobDetail(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.defer(() -> {
            var includeListsRaw = Texts.trimToNull(
                request.queryParam("includeLists").orElse(null));
            var includeLists = !"false".equalsIgnoreCase(includeListsRaw);
            return jobQueryService.detail(request.pathVariable("name"), includeLists);
        }));
    }

    private Mono<ServerResponse> jobItems(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.defer(() -> jobQueryService.listItems(
            request.pathVariable("name"),
            request.queryParam("state").orElse(null),
            PageParams.from(request))));
    }

    private Mono<ServerResponse> jobRewriteItems(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.defer(() -> jobQueryService.listRewriteItems(
            request.pathVariable("name"),
            request.queryParam("state").orElse(null),
            PageParams.from(request))));
    }

    private Mono<ServerResponse> jobProgress(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.defer(
            () -> jobProgressService.progress(request.pathVariable("name"))));
    }

    private Mono<ServerResponse> pauseJob(ServerRequest request) {
        return ApiErrorResponder.ok(currentOperator(request).flatMap(operator ->
            jobControlService.pause(request.pathVariable("name"), operator)));
    }

    private Mono<ServerResponse> resumeJob(ServerRequest request) {
        return ApiErrorResponder.ok(currentOperator(request).flatMap(operator ->
            jobControlService.resume(request.pathVariable("name"), operator)));
    }

    private Mono<ServerResponse> retryJob(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(RetryRequest.class)
                .switchIfEmpty(Mono.just(new RetryRequest()))
                .flatMap(body -> currentOperator(request).flatMap(operator ->
                    jobControlService.retry(request.pathVariable("name"), body, operator))));
    }

    private Mono<ServerResponse> abandonJob(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(AbandonRequest.class)
                .switchIfEmpty(Mono.just(new AbandonRequest()))
                .flatMap(body -> currentOperator(request).flatMap(operator ->
                    jobControlService.abandon(request.pathVariable("name"), body, operator))));
    }

    private Mono<ServerResponse> cancelJob(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(CancelRequest.class)
                .switchIfEmpty(Mono.just(new CancelRequest()))
                .flatMap(body -> currentOperator(request).flatMap(operator ->
                    jobCancellationService.cancel(request.pathVariable("name"), body, operator))));
    }

    private Mono<ServerResponse> rewriteDecision(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(RewriteDecisionRequest.class)
                .switchIfEmpty(Mono.just(new RewriteDecisionRequest()))
                .flatMap(body -> currentOperator(request).flatMap(operator ->
                    rewriteDecisionService.decide(request.pathVariable("name"), body,
                        operator))));
    }

    private Mono<ServerResponse> excludeRewriteItem(ServerRequest request) {
        return ApiErrorResponder.ok(currentOperator(request).flatMap(operator ->
            rewriteControlService.exclude(request.pathVariable("name"),
                request.pathVariable("rewriteItemName"), operator)));
    }

    private Mono<ServerResponse> rollbackRewriteItem(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(RewriteItemRollbackRequest.class)
                .switchIfEmpty(Mono.just(new RewriteItemRollbackRequest()))
                .flatMap(body -> currentOperator(request).flatMap(operator ->
                    rollbackControlService.rollbackRewriteItem(request.pathVariable("name"),
                        request.pathVariable("rewriteItemName"), body.getConflictAction(),
                        operator))));
    }

    private Mono<ServerResponse> rollbackWarnings(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.defer(
            () -> rollbackWarningService.preview(request.pathVariable("name"))));
    }

    private Mono<ServerResponse> rollbackJob(ServerRequest request) {
        return ApiErrorResponder.ok(currentOperator(request).flatMap(operator ->
            rollbackControlService.rollback(request.pathVariable("name"), operator)));
    }

    private Mono<ServerResponse> rollbackResolve(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(RollbackResolveRequest.class)
                .switchIfEmpty(Mono.error(
                    MigrationException.requestInvalid("body", "required")))
                .flatMap(body -> currentOperator(request).flatMap(operator ->
                    rollbackControlService.resolveConflict(request.pathVariable("name"),
                        body.getRewriteItemName(), body.getAction(), operator))));
    }

    private Mono<ServerResponse> rollbackDisposition(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(RollbackDispositionRequest.class)
                .switchIfEmpty(Mono.error(
                    MigrationException.requestInvalid("body", "required")))
                .flatMap(body -> currentOperator(request).flatMap(operator ->
                    rollbackControlService.setRollbackDisposition(
                        request.pathVariable("name"), body.getNewAttachmentDisposition(),
                        operator))));
    }

    private Mono<ServerResponse> healthCheckJob(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.defer(
            () -> confirmControlService.healthCheck(request.pathVariable("name"))));
    }

    private Mono<ServerResponse> healthCheckProgressJob(ServerRequest request) {
        return ApiErrorResponder.ok(Mono.defer(
            () -> confirmControlService.healthCheckProgress(request.pathVariable("name"))));
    }

    private Mono<ServerResponse> confirmJob(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(ConfirmRequest.class)
                .switchIfEmpty(Mono.just(new ConfirmRequest()))
                .flatMap(body -> currentOperator(request).flatMap(operator ->
                    confirmControlService.confirm(request.pathVariable("name"), body, operator))));
    }

    private Mono<ServerResponse> forceFinalizeCleanupItem(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(ForceFinalizeRequest.class)
                .switchIfEmpty(Mono.just(new ForceFinalizeRequest()))
                .flatMap(body -> currentOperator(request).flatMap(operator ->
                    forceFinalizeService.forceFinalize(request.pathVariable("name"),
                        request.pathVariable("itemName"), body, operator))));
    }

    private Mono<ServerResponse> cleanupRetryJob(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(CleanupRetryRequest.class)
                .switchIfEmpty(Mono.error(
                    MigrationException.requestInvalid("body", "required")))
                .flatMap(body -> currentOperator(request).flatMap(operator ->
                    cleanupRetryService.retry(request.pathVariable("name"), body, operator))));
    }

    private Mono<ServerResponse> forceAbortJob(ServerRequest request) {
        return ApiErrorResponder.ok(
            request.bodyToMono(ForceAbortRequest.class)
                .switchIfEmpty(Mono.error(
                    MigrationException.requestInvalid("body", "required")))
                .flatMap(body -> currentOperator(request).flatMap(operator ->
                    jobForceAbortService.forceAbort(request.pathVariable("name"), body,
                        operator))));
    }

    private static Mono<String> currentOperator(ServerRequest request) {
        return request.principal()
            .map(Principal::getName)
            .filter(Texts::isNotBlank)
            .defaultIfEmpty("system");
    }
}
