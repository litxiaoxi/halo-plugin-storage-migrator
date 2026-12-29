package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.MigrationItem;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class ExtensionOpsTest {

    @Test
    void listItemsQueriesSpecJobNameIndexAndFiltersByJob() {
        var client = mock(ReactiveExtensionClient.class);
        var ops = new ExtensionOps(client);
        var mine = item("item-1", "job-1");
        var other = item("item-2", "job-2");
        when(client.listAll(eq(MigrationItem.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(mine, other));

        var result = ops.listItems("job-1").block();

        assertThat(result).containsExactly(mine);
        var captor = ArgumentCaptor.forClass(ListOptions.class);
        verify(client).listAll(eq(MigrationItem.class), captor.capture(), any(Sort.class));
        assertThat(captor.getValue().toString()).isEqualTo("spec.jobName = job-1");
    }

    @Test
    void listItemsWithBlankJobNameReturnsEmptyWithoutQuery() {
        var client = mock(ReactiveExtensionClient.class);
        var ops = new ExtensionOps(client);

        assertThat(ops.listItems(" ").block()).isEmpty();
        assertThat(ops.listRewriteItems(null).block()).isEmpty();
    }

    private static MigrationItem item(String name, String jobName) {
        var item = new MigrationItem();
        var metadata = new Metadata();
        metadata.setName(name);
        item.setMetadata(metadata);
        item.ensureSpec().setJobName(jobName);
        return item;
    }
}
