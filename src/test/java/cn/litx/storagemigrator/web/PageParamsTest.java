package cn.litx.storagemigrator.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.litx.storagemigrator.support.HaloJson;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.server.HandlerStrategies;
import org.springframework.web.reactive.function.server.ServerRequest;

class PageParamsTest {

    @Test
    void defaultsArePageOneSizeTen() {
        var params = PageParams.defaults();
        assertThat(params.page()).isEqualTo(1);
        assertThat(params.size()).isEqualTo(10);
        assertThat(params.isPaged()).isTrue();
    }

    @Test
    void pageZeroMeansNoPaginationAndIgnoresSize() {
        var params = PageParams.from(request("?page=0&size=999"));
        assertThat(params.page()).isZero();
        assertThat(params.size()).isZero();
        assertThat(params.isPaged()).isFalse();

        var all = IntStream.range(0, 25).boxed().map(String::valueOf).toList();
        var result = params.slice(all);
        assertThat(result.getPage()).isZero();
        assertThat(result.getSize()).isZero();
        assertThat(result.getTotal()).isEqualTo(25);
        assertThat(result.getItems()).hasSize(25);
        assertThat(result.isFirst()).isTrue();
        assertThat(result.isLast()).isTrue();
        assertThat(result.hasNext()).isFalse();
    }

    @Test
    void parsesValidQueryParameters() {
        var params = PageParams.from(request("?page=2&size=5"));
        assertThat(params.page()).isEqualTo(2);
        assertThat(params.size()).isEqualTo(5);

        var defaulted = PageParams.from(request(""));
        assertThat(defaulted.page()).isEqualTo(1);
        assertThat(defaulted.size()).isEqualTo(10);
    }

    @Test
    void rejectsInvalidQueryParameters() {
        assertBadRequest(() -> PageParams.from(request("?page=-1")), "page");
        assertBadRequest(() -> PageParams.from(request("?page=abc")), "page");
        assertBadRequest(() -> PageParams.from(request("?page=1&size=0")), "size");
        assertBadRequest(() -> PageParams.from(request("?page=1&size=101")), "size");
        assertBadRequest(() -> PageParams.from(request("?page=1&size=xyz")), "size");
        assertBadRequest(() -> new PageParams(1, 201), "size");
        assertBadRequest(() -> new PageParams(-1, 20), "page");
    }

    @Test
    void attachmentListingsAllowPageSizeUpToTwoHundred() {
        var params = PageParams.from(request("?page=1&size=200"), PageParams.ATTACHMENT_MAX_SIZE);
        assertThat(params.page()).isEqualTo(1);
        assertThat(params.size()).isEqualTo(200);

        assertBadRequest(
            () -> PageParams.from(request("?page=1&size=201"), PageParams.ATTACHMENT_MAX_SIZE),
            "size");
        assertBadRequest(
            () -> PageParams.from(request("?page=1&size=150"), PageParams.MAX_SIZE), "size");
    }

    @Test
    void slicesItemsWithHaloListResultShape() {
        var all = IntStream.range(0, 25).boxed().toList();

        var page2 = new PageParams(2, 10).slice(all);
        assertThat(page2.getItems()).containsExactly(10, 11, 12, 13, 14, 15, 16, 17, 18, 19);
        assertThat(page2.getTotal()).isEqualTo(25);
        assertThat(page2.getTotalPages()).isEqualTo(3);
        assertThat(page2.isFirst()).isFalse();
        assertThat(page2.isLast()).isFalse();
        assertThat(page2.hasNext()).isTrue();
        assertThat(page2.hasPrevious()).isTrue();

        var lastPage = new PageParams(3, 10).slice(all);
        assertThat(lastPage.getItems()).hasSize(5);
        assertThat(lastPage.isLast()).isTrue();
        assertThat(lastPage.hasNext()).isFalse();

        var beyond = new PageParams(9, 10).slice(all);
        assertThat(beyond.getItems()).isEmpty();
        assertThat(beyond.getTotal()).isEqualTo(25);
        assertThat(beyond.isLast()).isTrue();
    }

    @Test
    void listResultSerializesContractFields() {
        var result = new PageParams(2, 10).slice(IntStream.range(0, 25).boxed().toList());
        var map = HaloJson.toMap(result);
        assertThat(map.keySet()).contains(
            "page", "size", "total", "items", "first", "last", "hasNext", "hasPrevious", "totalPages");
        assertThat(map.get("page")).isEqualTo(2);
        assertThat(map.get("total")).isEqualTo(25L);
        assertThat(map.get("hasNext")).isEqualTo(true);
    }

    private static ServerRequest request(String uri) {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get(uri).build());
        return ServerRequest.create(exchange, HandlerStrategies.withDefaults().messageReaders());
    }

    private static void assertBadRequest(Runnable action, String field) {
        assertThatThrownBy(action::run)
            .isInstanceOfSatisfying(MigrationException.class, error -> {
                assertThat(error.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(error.code()).isEqualTo(ErrorCodes.REQUEST_INVALID);
                assertThat(error.details()).containsEntry("field", field);
            });
    }
}
