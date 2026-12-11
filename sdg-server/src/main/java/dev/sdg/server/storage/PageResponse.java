package dev.sdg.server.storage;

import java.util.List;

/**
 * Standard server-side pagination envelope returned by scalable Admin Portal endpoints.
 */
public record PageResponse<T>(
        List<T> items,
        int page,
        int size,
        long totalElements,
        int totalPages
) {
    public static <T> PageResponse<T> of(List<T> items, int page, int size, long totalElements) {
        int safeSize = Math.max(1, size);
        int safePage = Math.max(0, page);
        int totalPages = totalElements == 0 ? 1 : (int) Math.ceil((double) totalElements / safeSize);
        return new PageResponse<>(List.copyOf(items), safePage, safeSize, totalElements, totalPages);
    }

    public static <T> PageResponse<T> sliceList(List<T> all, int page, int size) {
        int safeSize = Math.max(1, Math.min(size, 200));
        int safePage = Math.max(0, page);
        long total = all.size();
        int totalPages = total == 0 ? 1 : (int) Math.ceil((double) total / safeSize);
        int clampedPage = Math.min(safePage, Math.max(0, totalPages - 1));
        int from = clampedPage * safeSize;
        int to = Math.min(all.size(), from + safeSize);
        List<T> slice = from >= all.size() ? List.of() : all.subList(from, to);
        return new PageResponse<>(List.copyOf(slice), clampedPage, safeSize, total, totalPages);
    }

    /**
     * Returns dialect-appropriate SQL pagination suffix using named bind parameters {@code :limit} and {@code :offset}.
     * Uses ANSI {@code OFFSET ... FETCH NEXT} for SQL Server, DB2, and Oracle; {@code LIMIT ... OFFSET}
     * for PostgreSQL, MySQL, MariaDB, and H2.
     */
    public static String sqlLimitOffsetClause(boolean useAnsiFetchSyntax) {
        return useAnsiFetchSyntax
                ? " OFFSET :offset ROWS FETCH NEXT :limit ROWS ONLY"
                : " LIMIT :limit OFFSET :offset";
    }
}
