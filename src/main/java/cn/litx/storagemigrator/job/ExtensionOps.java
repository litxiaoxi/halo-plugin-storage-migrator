package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.support.Texts;
import java.util.List;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.index.query.Queries;

/**
 * Optimistic-lock aware extension update/delete helpers and job-scoped
 * queries shared by job services.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ExtensionOps {

    public static final int MAX_ATTEMPTS = 5;

    private final ReactiveExtensionClient client;

    /**
     * Re-reads the record, applies the mutation and updates it with the
     * fetched version; retries on optimistic lock conflicts by re-reading.
     */
    public <T extends Extension> Mono<T> update(Class<T> type, String name,
        Consumer<T> mutation, Consumer<T> validator) {
        return Mono.defer(() -> client.fetch(type, name)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException(
                    type.getSimpleName() + " not found: " + name)))
                .flatMap(current -> {
                    mutation.accept(current);
                    if (validator != null) {
                        validator.accept(current);
                    }
                    return client.update(current);
                }))
            .retryWhen(Retry.max(MAX_ATTEMPTS - 1)
                .filter(ErrorClassification::isOptimisticConflict));
    }

    /** Best-effort conditional delete by fetched version. */
    public <T extends Extension> Mono<Boolean> deleteIfExists(Class<T> type, String name) {
        return Mono.defer(() -> client.fetch(type, name)
                .flatMap(current -> client.delete(current).thenReturn(true))
                .switchIfEmpty(Mono.just(false)))
            .retryWhen(Retry.max(2).filter(error -> ErrorClassification.isOptimisticConflict(error)
                || ErrorClassification.isNotFound(error)))
            .onErrorResume(error -> {
                log.warn("Failed to delete {} {}: {}", type.getSimpleName(), name,
                    ErrorClassification.safeReason(error));
                return Mono.just(false);
            });
    }

    /**
     * Lists migration items of a job ordered by name. Queries the plugin's
     * {@code spec.jobName} index instead of reading every item of every job;
     * matched records are still fetched from the extension store, so freshly
     * persisted item states are observed consistently.
     */
    public Mono<List<MigrationItem>> listItems(String jobName) {
        if (Texts.isBlank(jobName)) {
            return Mono.just(List.of());
        }
        var options = ListOptions.builder()
            .fieldQuery(Queries.equal("spec.jobName", jobName))
            .build();
        return client.listAll(MigrationItem.class, options, BY_NAME)
            .filter(item -> item.getSpec() != null && jobName.equals(item.getSpec().getJobName()))
            .collectList();
    }

    /** Lists rewrite items of a job ordered by name ({@code spec.jobName} index). */
    public Mono<List<RewriteItem>> listRewriteItems(String jobName) {
        if (Texts.isBlank(jobName)) {
            return Mono.just(List.of());
        }
        var options = ListOptions.builder()
            .fieldQuery(Queries.equal("spec.jobName", jobName))
            .build();
        return client.listAll(RewriteItem.class, options, BY_NAME)
            .filter(item -> item.getSpec() != null && jobName.equals(item.getSpec().getJobName()))
            .collectList();
    }

    /**
     * One database page of migration items for a job, optionally filtered by
     * upload state. Names of newly created items encode selection order, so
     * ordering by name keeps the original order without reading the whole job.
     */
    public Mono<run.halo.app.extension.ListResult<MigrationItem>> pageItems(String jobName,
        String uploadState, int page, int size) {
        if (Texts.isBlank(jobName)) {
            return Mono.just(run.halo.app.extension.ListResult.emptyResult());
        }
        var options = itemOptions(jobName, uploadState);
        return client.listBy(MigrationItem.class, options,
            run.halo.app.extension.PageRequestImpl.of(page + 1, size, BY_NAME));
    }

    /**
     * Name of the first item (ordered by name, without a state filter) of a
     * job. Used to detect legacy {@code item-*} naming, whose name order does
     * not match selection order.
     */
    public Mono<java.util.Optional<String>> firstItemName(String jobName) {
        if (Texts.isBlank(jobName)) {
            return Mono.just(java.util.Optional.empty());
        }
        var options = ListOptions.builder()
            .fieldQuery(Queries.equal("spec.jobName", jobName))
            .build();
        return client.listBy(MigrationItem.class, options,
                run.halo.app.extension.PageRequestImpl.of(1, 1, BY_NAME))
            .map(result -> result.getItems().isEmpty()
                ? java.util.Optional.<String>empty()
                : java.util.Optional.ofNullable(result.getItems().get(0).getMetadata())
                    .map(metadata -> metadata.getName()));
    }

    /** One database page of rewrite items for a job, optionally filtered by state. */
    public Mono<run.halo.app.extension.ListResult<RewriteItem>> pageRewriteItems(
        String jobName, String state, int page, int size) {
        if (Texts.isBlank(jobName)) {
            return Mono.just(run.halo.app.extension.ListResult.emptyResult());
        }
        var condition = Texts.isBlank(state)
            ? Queries.equal("spec.jobName", jobName)
            : Queries.and(Queries.equal("spec.jobName", jobName),
                Queries.equal("status.state", state));
        var options = ListOptions.builder().fieldQuery(condition).build();
        return client.listBy(RewriteItem.class, options,
            run.halo.app.extension.PageRequestImpl.of(page + 1, size, BY_NAME));
    }

    private static ListOptions itemOptions(String jobName, String uploadState) {
        var condition = Texts.isBlank(uploadState)
            ? Queries.equal("spec.jobName", jobName)
            : Queries.and(Queries.equal("spec.jobName", jobName),
                Queries.equal("status.uploadState", uploadState));
        return ListOptions.builder().fieldQuery(condition).build();
    }

    /** Lists all migration jobs ordered by name. */
    public Mono<List<MigrationJob>> listJobs() {
        return client.listAll(MigrationJob.class, ListOptions.builder().build(), BY_NAME)
            .collectList();
    }

    /** Lists all rewrite items ordered by name. */
    public Mono<List<RewriteItem>> listAllRewriteItems() {
        return client.listAll(RewriteItem.class, ListOptions.builder().build(), BY_NAME)
            .collectList();
    }

    private static final Sort BY_NAME = Sort.by(Sort.Order.asc("metadata.name"));
}
