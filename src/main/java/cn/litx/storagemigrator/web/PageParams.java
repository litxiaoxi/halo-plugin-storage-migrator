package cn.litx.storagemigrator.web;

import org.springframework.web.reactive.function.server.ServerRequest;
import run.halo.app.extension.ListResult;

/**
 * Validated pagination parameters. {@code page} starts from 1; {@code page=0}
 * means no pagination and {@code size} is ignored. {@code size} must be within
 * 1..100 by default when paginating; attachment listings allow up to 200.
 */
public record PageParams(int page, int size) {

    public static final int DEFAULT_PAGE = 1;
    public static final int DEFAULT_SIZE = 10;
    public static final int MAX_SIZE = 100;
    public static final int ATTACHMENT_MAX_SIZE = 200;

    public PageParams {
        if (page < 0) {
            throw MigrationException.requestInvalid("page", "must be greater than or equal to 0");
        }
        if (page > 0 && (size < 1 || size > ATTACHMENT_MAX_SIZE)) {
            throw MigrationException.requestInvalid("size",
                "must be between 1 and " + ATTACHMENT_MAX_SIZE);
        }
        if (page == 0) {
            size = 0;
        }
    }

    public static PageParams defaults() {
        return new PageParams(DEFAULT_PAGE, DEFAULT_SIZE);
    }

    public boolean isPaged() {
        return page > 0;
    }

    /** Parses and validates {@code page} and {@code size} (max 100). */
    public static PageParams from(ServerRequest request) {
        return from(request, MAX_SIZE);
    }

    /** Parses and validates {@code page} and {@code size} with a custom max size. */
    public static PageParams from(ServerRequest request, int maxSize) {
        int page = parseIntQuery(request, "page", DEFAULT_PAGE);
        if (page == 0) {
            return new PageParams(0, 0);
        }
        int size = parseIntQuery(request, "size", DEFAULT_SIZE);
        if (size < 1 || size > maxSize) {
            throw MigrationException.requestInvalid("size",
                "must be between 1 and " + maxSize);
        }
        return new PageParams(page, size);
    }

    private static int parseIntQuery(ServerRequest request, String name, int fallback) {
        var raw = request.queryParam(name).orElse(null);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException error) {
            throw MigrationException.requestInvalid(name, "must be an integer");
        }
    }

    /**
     * Slices all items into a Halo {@link ListResult}. When {@code page=0} all
     * items are returned without pagination metadata.
     */
    public <T> ListResult<T> slice(java.util.List<T> all) {
        var total = all.size();
        if (page == 0) {
            return new ListResult<>(0, 0, total, java.util.List.copyOf(all));
        }
        long startLong = (long) (page - 1) * size;
        if (startLong >= total) {
            return new ListResult<>(page, size, total, java.util.List.of());
        }
        int start = (int) startLong;
        int end = (int) Math.min(total, startLong + size);
        return new ListResult<>(page, size, total, java.util.List.copyOf(all.subList(start, end)));
    }
}
