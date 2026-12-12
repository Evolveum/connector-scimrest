/*
 * Copyright (c) 2025 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.rest;

import com.evolveum.polygon.conndev.json.JsonAttributeMapping;
import com.evolveum.polygon.conndev.spi.BatchAwareResultHandler;
import com.evolveum.polygon.scimrest.api.HttpRequestSpecification;
import com.evolveum.polygon.conndev.api.ContextLookup;
import com.evolveum.polygon.scimrest.JacksonBodyHandler;
import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import groovy.lang.GroovyRuntimeException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import java.util.HashSet;
import org.identityconnectors.framework.common.objects.filter.AttributeFilter;
import tools.jackson.databind.node.ObjectNode;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import com.evolveum.polygon.scimrest.groovy.search.RestSearchOperationHandler;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.ResultsHandler;
import org.identityconnectors.framework.common.objects.filter.Filter;

import java.io.IOException;
import java.net.http.HttpResponse;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import java.util.ArrayList;
import java.util.List;
import org.identityconnectors.framework.common.exceptions.ConnectorException;

// FIXME: Consider making this JSON agnostic and format / parsing handling will be injected.
public class RestPagingAwareObjectRetriever {

    private final RestSearchOperationHandler specification;
    private final RestObjectClassDefinition objectClass;
    private final SearchResponsePlan responsePlan;

    public RestPagingAwareObjectRetriever(RestObjectClassDefinition objectClass, RestSearchOperationHandler<?,?> specification) {
        this(objectClass, specification, SearchResponsePlan.DEFAULT);
    }

    public RestPagingAwareObjectRetriever(RestObjectClassDefinition objectClass, RestSearchOperationHandler<?, ?> specification,
                                          SearchResponsePlan responsePlan) {
        this.responsePlan = responsePlan;
        this.objectClass = objectClass;
        this.specification = specification;
    }

    public void fetch(ContextLookup lookup, Filter query, ResultsHandler handler, OperationOptions options) {
        var context = lookup.get(RestContext.class);
        var converter = lookup.get(RestConnectorContext.class).lookupConverter();
        ResultsHandler effectiveHandler = converter == null
                ? handler
                : obj -> handler.handle(converter.toUserFacing(objectClass.objectClass(), obj));

        if (responsePlan.streamCollection()) {
            fetchCollection(context, query, handler, effectiveHandler, options);
            return;
        }

        var shouldContinue = true;
        var totalProcessed = 0;
        var currentPage = 1;
        var pageLimit = specification.pageLimit();
        var responsePageLimit = specification.responsePageLimit();

        // When the operation options carry a full window (ConnId 1-based record offset + size), fetch
        // exactly that window, assembling it from one or more real pages. Otherwise fall back to
        // scanning the result set page by page until it is exhausted (empty page, total count
        // reached, or a short page).
        Integer pagedOffset = options != null ? options.getPagedResultsOffset() : null;
        Integer pagedSize = options != null ? options.getPageSize() : null;
        var windowRequested = pagedOffset != null && pagedOffset >= 1 && pagedSize != null && pagedSize >= 1;
        long windowStart = windowRequested ? (long) pagedOffset - 1 : 0;
        long windowEnd = windowRequested ? windowStart + pagedSize : 0;
        List<PageRequestInfo> pageRequestInfos = windowRequested
                ? planPages(windowStart, windowEnd, responsePageLimit)
                : List.of();
        var pageRequestInfoIterator = pageRequestInfos.iterator();
        var fullScan = pageRequestInfos.isEmpty();
        // A scan page must not ask for more than the remote returns per real page: a page that is
        // short only because of the server-side cap would be mistaken for the last page.
        var scanPageLimit = responsePageLimit != null
                ? Math.min(pageLimit, responsePageLimit)
                : pageLimit;

        while (shouldContinue) {
            HttpRequestSpecification requestBuilder = context.newRequest();
            PageRequestInfo pageRequestInfo = pageRequestInfoIterator.hasNext()
                    ? pageRequestInfoIterator.next()
                    : null;

            if (pageRequestInfo != null) {
                specification.addUriAndPaging(requestBuilder,
                        pageRequestInfo.getPageRequest().pageOffset(),
                        pageRequestInfo.getPageRequest().pageSize());
                currentPage = pageRequestInfo.getPageRequest().pageOffset();
            } else if (fullScan) {
                specification.addUriAndPaging(requestBuilder, currentPage, scanPageLimit);
            } else {
                // The planned real pages cover the requested logical window.
                break;
            }

            var page = fetchPage(context, requestBuilder, currentPage);
            var remoteObject = page.objects();

            if (pageRequestInfo != null) {
                remoteObject = assembleLogicalPage(windowStart, windowEnd, page.objects(), pageRequestInfo);
            }

            var batchProcessed = 0;
            for (var remoteObj : remoteObject) {
                ConnectorObject obj = deserializeFromRemote(context, remoteObj, page.endpoint(), currentPage);
                if (obj != null) {
                    shouldContinue = effectiveHandler.handle(obj);
                    if (!shouldContinue) {
                        break;
                    }
                    batchProcessed++;
                }
            }

            BatchAwareResultHandler.batchFinished(handler);
            if (handler instanceof BatchAwareResultHandler batch && batch.isCancelled()) { break; }
            totalProcessed += batchProcessed;

            if (batchProcessed == 0) {
                break;
            }
            var totalCount = page.totalCount();
            if (totalCount != null && totalProcessed >= totalCount) {
                break;
            } else if (pageRequestInfo != null) {
                if (pageRequestInfo.isResultSetExhausted()) {
                    break;
                }
                // Honor a ResultsHandler that asked to stop: do not fetch the remaining real
                // pages of the logical window.
                shouldContinue = shouldContinue && pageRequestInfoIterator.hasNext();
            } else {
                // Full scan: a short page means the result set is exhausted.
                if (batchProcessed < scanPageLimit) {
                    break;
                }
                currentPage++;
            }
        }
    }

    /**
     * Link and cursor continuations depend on the response, not the number of visible rows.
     * Keep each invocation's continuation state local. The numeric fast path above remains
     * available when a caller window can be translated directly into remote page numbers.
     */
    private void fetchCollection(RestContext context, Filter query, ResultsHandler handler,
                                 ResultsHandler effectiveHandler, OperationOptions options) {
        var binding = responsePlan.binding();
        var cursor = binding == null ? null : binding.cursor();
        var link = responsePlan.continuation();
        int maxPages = cursor != null ? cursor.maxPages() : link != null ? link.maxPages() : Integer.MAX_VALUE;
        var window = new SearchWindow(options, cursor != null);
        var seen = new HashSet<String>();
        String token = cursor != null && options != null ? options.getPagedResultsCookie() : null;
        long offset = 0;
        int limit = specification.pageLimit();
        if (specification.responsePageLimit() != null) { limit = Math.min(limit, specification.responsePageLimit()); }

        for (int page = 1; page <= maxPages; page++) {
            var request = context.newRequest();
            int size = cursor == null ? limit : window.requestSize(cursor.pageSize());
            if (link != null) {
                specification.addUriOnly(request);
                request.queryParameter(responsePlan.offsetParameter(), offset).queryParameter(responsePlan.sizeParameter(), size);
            } else if (cursor != null) {
                specification.addUriOnly(request);
                request.queryParameter(cursor.sizeParameter(), size);
                if (token != null) {
                    seen.add(token);
                    request.queryParameter(cursor.parameter(), token);
                }
            } else if (binding != null || !responsePlan.numericPaging()) {
                specification.addUriOnly(request);
            } else {
                specification.addUriAndPaging(request, page, size);
            }
            var result = fetchPage(context, request, page);
            if (result.response() == null) { SearchWindow.finish(handler, null, false); return; }
            var rows = new ArrayList<Object>();
            result.objects().forEach(rows::add);
            boolean more;
            if (cursor != null) {
                var next = ((JsonNode) result.response().body()).at(cursor.nextPointer());
                if (rows.size() > size || !(next.isMissingNode() || next.isNull() || next.isTextual())) {
                    throw new ConnectorException("Invalid cursor response");
                }
                token = next.isTextual() && !next.asText().isEmpty() ? next.asText() : null;
                if (token != null && seen.contains(token)) { throw new ConnectorException("Repeated search continuation token"); }
                more = token != null;
            } else if (link != null) {
                var next = ResponseLinks.next(result.response(), link, responsePlan.offsetParameter(), offset);
                more = next != null;
                if (more) { offset = next; }
            } else {
                more = binding == null && responsePlan.numericPaging() && rows.size() >= size;
            }
            rows.removeIf(row -> !responsePlan.accepts(row));
            if (binding != null && binding.uidQueryParameter() != null) {
                if (!(query instanceof AttributeFilter attribute) || attribute.getAttribute().getValue().size() != 1) {
                    throw new ConfigurationException("Expected a single UID for a collection read");
                }
                var uid = attribute.getAttribute().getValue().getFirst().toString();
                if (!uid.equals(request.getQueryParameters().get(binding.uidQueryParameter()))) {
                    throw new ConfigurationException("UID filter is missing its declared query parameter");
                }
                rows.removeIf(item -> !(item instanceof ObjectNode row)
                        || !row.at(binding.exactUidPointer()).isValueNode() || row.at(binding.exactUidPointer()).isNull()
                        || !uid.equals(row.at(binding.exactUidPointer()).asText()));
                if (rows.size() > 1) { throw new ConnectorException("Collection returned duplicate entries for UID"); }
            }
            var iterator = rows.iterator();
            while (iterator.hasNext()) {
                var row = iterator.next();
                if (!window.include()) { continue; }
                var object = deserializeFromRemote(context, row, result.endpoint(), page);
                if (object == null) { throw new ConnectorException("Empty collection item"); }
                if (!effectiveHandler.handle(object)) { SearchWindow.finish(handler, null, true); return; }
                if (window.complete()) { break; }
            }
            BatchAwareResultHandler.batchFinished(handler);
            if (handler instanceof BatchAwareResultHandler batch && batch.isCancelled()) {
                SearchWindow.finish(handler, null, true);
                return;
            }
            if (!more || window.complete()) {
                String cookie = cursor != null ? token : more || iterator.hasNext() ? window.cookie() : null;
                SearchWindow.finish(handler, cookie, false);
                return;
            }
        }
        throw new ConnectorException("Search continuation limit exceeded. Results are incomplete");
    }

    private record Page(Iterable<?> objects, Integer totalCount, String endpoint, HttpResponse<?> response) {
    }

    private Page fetchPage(RestContext context, HttpRequestSpecification requestBuilder, int page) {
        try {
            var bodyHandler = bodyHandlerFrom(specification,
                    "endpoint " + endpointOf(requestBuilder) + ", page " + page);
            var response = context.executeRequest(requestBuilder, bodyHandler);
            if (response.statusCode() == 404 && (specification.notFoundIsNoResult() || responsePlan.empty404(response))) {
                // The endpoint declares a 404 as "no result" (e.g. a by-id lookup of a
                // nonexistent object): the search is simply empty, not an error.
                return new Page(List.of(), 0, endpointOf(requestBuilder), null);
            }
            // Mapped endpoints classify failures using both the application code and HTTP status.
            if (responsePlan.responseMapping() == null) { checkResponseStatus(response); }
            var objects = responsePlan.extract(response, specification);
            var totalCount = specification.extractTotalResultCount(response);
            return new Page(objects, totalCount, endpointOf(requestBuilder), response);
        } catch (ConnectorException e) {
            // ICF type (parse error, config error, auth error, ...) was already set at the
            // boundary — never re-wrap or relabel it.
            throw e;
        } catch (InterruptedException e) {
            throw HttpExceptionMapper.map(e, endpointOf(requestBuilder));
        } catch (IOException e) {
            // The JDK wraps body-handler errors (e.g. a JSON parse error) into an IOException —
            // surface the original ICF type instead of relabeling it a transient I/O failure.
            var icf = HttpExceptionMapper.unwrapIcf(e);
            if (icf != null) {
                throw icf;
            }
            throw HttpExceptionMapper.map(e, endpointOf(requestBuilder));
        } catch (Exception e) {
            String where = "REST search failed at endpoint " + endpointOf(requestBuilder) + ", page " + page;
            if (e instanceof GroovyRuntimeException) {
                // A typo in the connector's paging/extractor script is a configuration problem.
                throw new ConfigurationException(where + " (search script failed): " + HttpExceptionMapper.causeMessage(e), e);
            }
            throw new ConnectorException(where + ": " + HttpExceptionMapper.causeMessage(e), e);
        }
    }

    /**
     * A non-2xx response from the search endpoint is an error, not an empty result: without this
     * check a 404/500 would silently terminate the scan as a successful zero-result search.
     *
     * <p>An exception: a 404 from an endpoint that declares {@code notFoundIsNoResult} is
     * handled by {@link #fetchPage} as an empty result set and never reaches this check.</p>
     */
    private static void checkResponseStatus(HttpResponse<?> response) {
        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            return;
        }
        String uri = String.valueOf(response.request().uri());
        throw HttpStatusMapper.map(status, HttpStatusMapper.OperationKind.SEARCH, uri, null, ErrorDetail.extract(response.body()));
    }

    private static String endpointOf(HttpRequestSpecification spec) {
        String endpoint = spec.getApiEndpoint();
        return endpoint != null && !endpoint.isBlank() ? endpoint : spec.getBaseUri();
    }

    private HttpResponse.BodyHandler<Object> bodyHandlerFrom(RestSearchOperationHandler spec, String context) {
        if (ArrayNode.class.equals(spec.responseType()) || ObjectNode.class.equals(spec.responseType())) {
            return new JacksonBodyHandler<>(spec.responseType(), context);
        }
        throw new ConfigurationException("Unsupported search response type: " + spec.responseType());
    }

    private ConnectorObject deserializeFromRemote(RestContext context, Object obj, String endpoint, int page) {
        if (responsePlan.binding() != null && responsePlan.binding().identifierList()) {
            if (!(obj instanceof JsonNode node) || !node.isTextual() || node.asText().isBlank()) {
                throw new ConnectorException("Expected a nonempty string identifier");
            }
            return objectClass.newObjectBuilder().setUid(node.asText()).setName(node.asText()).build();
        }
        if (obj instanceof ObjectNode remoteObj) {
            if (remoteObj.isEmpty()) {
                return null;
            }
            remoteObj = responsePlan.refresh(context, objectClass, remoteObj);
            var builder = objectClass.newObjectBuilder();
            for (var attributeDef : objectClass.attributes()) {
                var valueMapping = attributeDef.mapping(JsonAttributeMapping.class);
                if (valueMapping != null) {
                    Object connIdValues = valueMapping.valuesFromObject(remoteObj);
                    if (connIdValues != null) {
                        builder.addAttribute(attributeDef.attributeOf(connIdValues));
                    }
                }
            }
            return builder.build();
        }
        throw new ConnectorException(
                "Search response at endpoint " + endpoint + " page " + page
                        + " contains an unexpected JSON type: " + (obj == null ? "null" : obj.getClass().getName()));
    }

    public static List<PageRequestInfo> planPages(long windowStart, long windowEnd, Integer maxPageSize) {
        long windowSize = windowEnd - windowStart;
        int realPageSize = maxPageSize == null || maxPageSize < 1
                ? (int) windowSize
                : (int) Math.min(windowSize, maxPageSize);

        int firstRealPage = (int) (windowStart / realPageSize) + 1;
        int lastRealPage = (int) ((windowEnd - 1) / realPageSize) + 1;

        List<PageRequestInfo> plan = new ArrayList<>();
        for (int rp = firstRealPage; rp <= lastRealPage; rp++) {
            plan.add(new PageRequestInfo(rp, realPageSize));
        }
        return plan;
    }

    public static List<?> assembleLogicalPage(
            long windowStart, long windowEnd,
            Iterable<?> realPageItems, PageRequestInfo pageRequestInfo) {

        List<Object> concatenated = new ArrayList<>();
        for (var item : realPageItems) {
            concatenated.add(item);
        }
        var pageRequest = pageRequestInfo.getPageRequest();
        if (concatenated.size() < pageRequest.pageSize()) {
            pageRequestInfo.setRecordSetExhausted(true);
        }

        long currentRealPageStartIndex = (long) (pageRequest.pageOffset() - 1) * pageRequest.pageSize();
        int fromInclusive = (int) Math.max(0, windowStart - currentRealPageStartIndex);
        int toExclusive = (int) Math.min(windowEnd - currentRealPageStartIndex, concatenated.size());

        if (fromInclusive >= toExclusive) {
            return List.of();
        }
        return concatenated.subList(fromInclusive, toExclusive);
    }

    private static class PageRequestInfo {
        private final PageRequest pageRequests;
        private boolean recordSetExhausted = false;

        public PageRequestInfo(Integer pageOffset, Integer pageSize) {
            this.pageRequests = new PageRequest(pageOffset, pageSize);
        }

        public PageRequest getPageRequest() {
            return pageRequests;
        }

        public boolean isResultSetExhausted() {
            return recordSetExhausted;
        }

        public void setRecordSetExhausted(boolean recordSetExhausted) {
            this.recordSetExhausted = recordSetExhausted;
        }

        private record PageRequest(int pageOffset, int pageSize) {
        }
    }


}
