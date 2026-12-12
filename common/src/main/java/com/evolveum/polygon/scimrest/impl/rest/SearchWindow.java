/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.rest;

import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.ResultsHandler;
import org.identityconnectors.framework.common.objects.SearchResult;
import org.identityconnectors.framework.spi.SearchResultsHandler;

/** One-based window over visible rows. Local cookies resume by replaying the same ordered search. */
public final class SearchWindow {
    private final long skip;
    private final long end;
    private long position;

    public SearchWindow(OperationOptions options, boolean remoteCursor) {
        String cookie = options == null ? null : options.getPagedResultsCookie();
        int size = options == null || options.getPageSize() == null ? 0 : options.getPageSize();
        long offset = options == null || options.getPagedResultsOffset() == null ? 1 : options.getPagedResultsOffset();
        try {
            skip = cookie == null ? Math.max(0, offset - 1) : remoteCursor ? 0 : Long.parseLong(cookie);
            if (size < 0 || skip < 0 || skip == Long.MAX_VALUE) { throw new IllegalArgumentException(); }
            end = size == 0 ? Long.MAX_VALUE : Math.addExact(skip, size);
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new ConnectorException("Invalid search window or cookie", e);
        }
    }

    public boolean include() { return ++position > skip; }
    public boolean complete() { return position == end; }
    int requestSize(int limit) { return (int) Math.min(limit, end - position); }
    public String cookie() { return Long.toString(position); }

    public static void finish(ResultsHandler handler, String cookie, boolean stopped) {
        if (handler instanceof SearchResultsHandler results) {
            boolean complete = cookie == null && !stopped;
            results.handleResult(new SearchResult(cookie, complete ? 0 : -1, complete));
        }
    }
}
