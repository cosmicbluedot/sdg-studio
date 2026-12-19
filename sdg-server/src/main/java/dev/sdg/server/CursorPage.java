package dev.sdg.server;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

/**
 * Standard opaque cursor-pagination envelope returned by list endpoints whenever {@code cursor}
 * or pagination options are supplied.
 */
public record CursorPage<T>(
        List<T> data,
        String nextCursor,
        boolean hasMore,
        int total
) {
    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 500;

    public static <T> CursorPage<T> slice(List<T> all, String cursor, Integer requestedLimit) {
        int limit = requestedLimit == null ? DEFAULT_LIMIT : Math.clamp(requestedLimit, 1, MAX_LIMIT);
        int offset = decodeOffset(cursor);
        int total = all.size();
        if (offset >= total) {
            return new CursorPage<>(List.of(), null, false, total);
        }
        int end = Math.min(total, offset + limit);
        List<T> page = List.copyOf(all.subList(offset, end));
        boolean hasMore = end < total;
        String next = hasMore ? encodeOffset(end) : null;
        return new CursorPage<>(page, next, hasMore, total);
    }

    public static String encodeOffset(int offset) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("o:" + Math.max(0, offset)).getBytes(StandardCharsets.UTF_8));
    }

    public static int decodeOffset(String cursor) {
        if (cursor == null || cursor.isBlank()) return 0;
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor.trim()), StandardCharsets.UTF_8);
            if (!raw.startsWith("o:")) {
                throw new IllegalArgumentException("Invalid pagination cursor");
            }
            int offset = Integer.parseInt(raw.substring(2));
            if (offset < 0) {
                throw new IllegalArgumentException("Invalid pagination cursor");
            }
            return offset;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid pagination cursor");
        }
    }
}
