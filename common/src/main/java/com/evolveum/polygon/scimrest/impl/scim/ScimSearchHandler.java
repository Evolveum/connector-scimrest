/*
 * Copyright (c) 2025 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.scim;

import com.evolveum.polygon.conndev.api.ContextLookup;
import com.evolveum.polygon.conndev.build.api.SearchHandlerBuilder;
import com.evolveum.polygon.scimrest.groovy.api.scim.ScimSearchBuilder;
import com.evolveum.polygon.conndev.spi.BatchAwareResultHandler;
import com.evolveum.polygon.conndev.spi.FilterAwareExecuteQueryProcessor;
import com.evolveum.polygon.conndev.groovy.FilterAwareSearchProcessorBuilder;
import com.evolveum.polygon.conndev.api.FilterSpecification;
import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;
import com.evolveum.polygon.scimrest.impl.rest.HttpExceptionMapper;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import com.unboundid.scim2.common.GenericScimResource;
import groovy.lang.Closure;
import org.identityconnectors.common.logging.Log;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.ResultsHandler;
import org.identityconnectors.framework.common.objects.filter.Filter;
import org.identityconnectors.framework.common.exceptions.ConnectorException;

import java.util.HashSet;
import java.util.Set;
public class ScimSearchHandler implements FilterAwareExecuteQueryProcessor {

    private static final Log LOG = Log.getLog(ScimSearchHandler.class);

    private final RestObjectClassDefinition objectClass;
    private final Set<FilterSpecification> supportedFilters;
    private final ScimFilterTranslator filterTranslator;

    private static final int DEFAULT_PAGE_SIZE = 25;
    private final int pageSize;
    private final boolean supportsEmptyFilter;
    private final boolean supportsAnyFilter;

    public ScimSearchHandler(RestObjectClassDefinition objectClass, boolean emptySupported, boolean anyFilterSupported, Set<FilterSpecification> supportedFilters) {
        this(objectClass, emptySupported, anyFilterSupported, supportedFilters, DEFAULT_PAGE_SIZE);
    }

    private ScimSearchHandler(RestObjectClassDefinition objectClass, boolean emptySupported,
                              boolean anyFilterSupported, Set<FilterSpecification> supportedFilters, int pageSize) {
        this.pageSize = pageSize;
        this.objectClass = objectClass;
        this.supportsEmptyFilter = emptySupported;
        this.supportsAnyFilter = anyFilterSupported;
        this.supportedFilters = supportedFilters;
        this.filterTranslator = ScimFilterTranslator.fromObjectClass(objectClass);
    }

    public void performSearch(ScimContext context, Filter query, ResultsHandler handler, OperationOptions options) {
        var converter = context.contextLookup().get(RestConnectorContext.class).lookupConverter();
        ResultsHandler effectiveHandler = converter == null
                ? handler
                : obj -> handler.handle(converter.toUserFacing(objectClass.objectClass(), obj));
        int startIndex = 1;
        var scim = context.scimClient();
        var resource = context.resourceForObjectClass(objectClass.objectClass());
        var scimFilter = query == null ? null : filterTranslator.translate(query);
        try {
            while (true) {
                var response = scim.searchRequest(resource.relativeEndpoint())
                        .filter(scimFilter)
                        .page(startIndex, pageSize)
                        .invoke(GenericScimResource.class);
                var rows = response.getResources();
                if (!rows.isEmpty() && response.getStartIndex() != null && response.getStartIndex() != startIndex) {
                    throw new ConnectorException("SCIM search returned startIndex " + response.getStartIndex()
                            + " when requesting " + startIndex);
                }
                for (var remoteObj : rows) {
                    if (!effectiveHandler.handle(deserializeFromRemote(remoteObj))) {
                        BatchAwareResultHandler.batchFinished(handler);
                        return;
                    }
                }
                BatchAwareResultHandler.batchFinished(handler);
                // RFC 7644 startIndex is one-based. A server may cap count below our request.
                startIndex = Math.addExact(startIndex, rows.size());
                int total = response.getTotalResults();
                if (rows.isEmpty() || (total >= 0 && startIndex > total)
                        || (total < 0 && rows.size() < pageSize)) {
                    return;
                }
            }
        } catch (Exception e) {
            // Jersey wraps the ScimHttpErrorException thrown by ScimHttpErrorFilter in a
            // ProcessingException, so the typed error must be recovered from the cause chain.
            var httpError = ScimExceptionMapper.findHttpError(e);
            if (httpError != null) {
                // 404 on the list endpoint is a misconfigured base URL/endpoint — the by-id
                // retrieve's 404 ("no such object") is an empty result, handled in performGet;
                // 5xx is transient, 401/403 are credential errors. The server's RFC 7644
                // detail is carried into the resulting message.
                throw ScimExceptionMapper.map(httpError, HttpStatusMapper.OperationKind.SEARCH, null);
            }
            if (e instanceof ConnectorException) {
                // ICF type was already set at the boundary (e.g. mapped network failure) — never re-wrap.
                throw (ConnectorException) e;
            }
            throw new ConnectorException(
                    "SCIM search failed at " + resource.relativeEndpoint() + ", startIndex " + startIndex
                            + ": " + HttpExceptionMapper.causeMessage(e), e);
        }
    }

    private ConnectorObject deserializeFromRemote(GenericScimResource remoteObj) {
        var builder = objectClass.newObjectBuilder();
        for (var attributeDef : objectClass.attributes()) {
            var mapping = attributeDef.scim();
            if (mapping != null) {
                var value = mapping.valuesFromObject(remoteObj.getObjectNode());
                if (value != null) {
                    builder.addAttribute(attributeDef.attributeOf(value));
                }
            }
        }
        return builder.build();

    }

    @Override
    public boolean supports(Filter filter) {
        if (filter == null) {
            return supportsEmptyFilter;
        }
        if (!filterTranslator.isTranslatable(filter)) {
            return false;
        }
        if (supportsAnyFilter) {
            return true;
        }
        return supportedFilters.stream().anyMatch(a -> a.matches(filter));
    }

    @Override
    public void executeQuery(ContextLookup context, Filter filter, ResultsHandler resultsHandler, OperationOptions operationOptions) {
        var uid = FilterSpecification.UID_EQUALS_SINGLE_VALUE.checkOnlyValue(filter);
        if (uid != null) {
            performGet(context.get(ScimContext.class), uid, resultsHandler, operationOptions);
        } else {
            performSearch(context.get(ScimContext.class), filter, resultsHandler, operationOptions);
        }
    }

    private void performGet(ScimContext context, Object uid, ResultsHandler handler, OperationOptions operationOptions) {
        var scim = context.scimClient();
        var resource = context.resourceForObjectClass(objectClass.objectClass());

        try {
            var body = scim.retrieveRequest(resource.relativeEndpoint(), uid.toString()).invoke(String.class);
            var obj = deserializeFromRemote(ScimResourceResponse.decode(body));
            var converter = context.contextLookup().get(RestConnectorContext.class).lookupConverter();
            handler.handle(converter == null ? obj : converter.toUserFacing(objectClass.objectClass(), obj));
            BatchAwareResultHandler.batchFinished(handler);
        } catch (Exception e) {
            // Jersey wraps the ScimHttpErrorException thrown by ScimHttpErrorFilter in a
            // ProcessingException, so the typed error must be recovered from the cause chain.
            var httpError = ScimExceptionMapper.findHttpError(e);
            if (httpError != null) {
                if (httpError.status() == 404) {
                    // A 404 on the by-id retrieve is the server's normal "no such object" answer
                    // (RFC 7644 §3.12): the object was never there, or was deleted on the
                    // resource. A search reports that as an empty result set, not an error — so
                    // e.g. midPoint's post-delete verification sees "the object is gone" instead
                    // of a ConnectorException (work package 13723).
                    // OK is the finest level in this ICF Log API (the debug equivalent).
                    LOG.ok("SCIM retrieve of object with UID {0} at {1} returned 404 — reporting an empty result",
                            uid, resource.relativeEndpoint());
                    BatchAwareResultHandler.batchFinished(handler);
                    return;
                }
                // Every other HTTP error (401/403 credential errors, 429 rate limit, 5xx
                // transient) maps to the ICF type midPoint reacts to; the server's RFC 7644
                // detail is carried into the message.
                throw ScimExceptionMapper.map(httpError, HttpStatusMapper.OperationKind.GET, uid.toString());
            }
            if (e instanceof ConnectorException) {
                // ICF type was already set at the boundary (e.g. mapped network failure) — never re-wrap.
                throw (ConnectorException) e;
            }
            throw new ConnectorException(
                    "SCIM retrieve of object with UID " + uid + " failed at " + resource.relativeEndpoint()
                            + ": " + HttpExceptionMapper.causeMessage(e), e);
        }
    }

    public static class Builder implements ScimSearchBuilder, FilterAwareSearchProcessorBuilder {

        private boolean enabled = true;
        private int pageSize = DEFAULT_PAGE_SIZE;
        private Boolean emptySupported;
        private boolean anyFilterSupported  = true;
        private final Set<FilterSpecification> supportedFilters = new HashSet<>();
        private final RestObjectClassDefinition objectClass;
        private Limitations limitations;

        public Builder(RestObjectClassDefinition objectClass) {
            this.objectClass = objectClass;
        }

        /**
         * Limitations of the SCIM search delegate every setting back onto the enclosing
         * {@link Builder} - {@code scim { limitations { emptyFilterSupported true } } } and
         * {@code scim { emptyFilterSupported true } } configure the same state.
         */
        private class LimitationsImpl implements Limitations {

            @Override
            public Limitations emptyFilterSupported(boolean emptyFilterSupported) {
                Builder.this.emptyFilterSupported(emptyFilterSupported);
                return this;
            }

            @Override
            public FilterSpecification.Attribute attribute(String name) {
                return objectClass.filterAttribute(name, "when defining a SCIM search limitation");
            }

            @Override
            public Limitations supportedFilter(FilterSpecification filterSpec) {
                Builder.this.supportedFilters(filterSpec);
                return this;
            }

            /**
             * Declares the filter as supported. Unlike REST endpoints, SCIM search has no
             * per-filter mapping hook - filters are translated to SCIM filter expressions
             * automatically - so the closure carries no mapping behavior. It is evaluated
             * against the (currently empty) {@link SearchHandlerBuilder.FilterSupportImplementation}
             * delegate purely so that declarative {@code supportedFilter(spec) { ... } }
             * blocks are accepted; the specification itself is what limits which filters
             * the search handler - and thus the {@code FilterBasedSearchDispatcher} - applies.
             */
            @Override
            public Limitations supportedFilter(FilterSpecification filterSpec, Closure<?> closure) {
                var delegate = new SearchHandlerBuilder.FilterSupportImplementation() {
                };
                closure.setDelegate(delegate);
                closure.setResolveStrategy(Closure.DELEGATE_ONLY);
                closure.call();
                Builder.this.supportedFilters(filterSpec);
                return this;
            }
        }

        public boolean isEnabled() {
            return enabled;
        }

        @Override
        public Builder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        @Override
        public boolean emptyFilterSupported() {
            return emptySupported != null ? emptySupported : anyFilterSupported;
        }

        @Override
        public Builder pageSize(int count) {
            if (count <= 0) {
                throw new IllegalArgumentException("SCIM pageSize must be positive");
            }
            this.pageSize = count;
            return this;
        }

        public Builder emptyFilterSupported(boolean emptySupported) {
            this.emptySupported = emptySupported;
            return this;
        }

        public Builder anyFilterSupported(boolean anyFilterSupported) {
            this.anyFilterSupported = anyFilterSupported;
            return this;
        }

        public Builder supportedFilters(FilterSpecification filterSpecification) {
            supportedFilters.add(filterSpecification);
            this.anyFilterSupported = false;
            return this;
        }

        @Override
        public Limitations limitations() {
            if (limitations == null) {
                limitations = new LimitationsImpl();
            }
            return limitations;
        }

        @Override
        public boolean anyFilterSupported() {
            return anyFilterSupported;
        }

        @Override
        public FilterAwareExecuteQueryProcessor build() {
            return new ScimSearchHandler(objectClass, emptyFilterSupported(), anyFilterSupported, Set.copyOf(supportedFilters), pageSize);
        }
    }
}
