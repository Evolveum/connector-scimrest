/*
 * Copyright (c) 2025 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.groovy.search;

import com.evolveum.polygon.scimrest.groovy.endpoint.PathBasedObjectExtractor;
import com.evolveum.polygon.scimrest.groovy.endpoint.ResponseObjectExtractor;
import com.evolveum.polygon.scimrest.groovy.endpoint.QueryRequestBuilderImpl;

import com.evolveum.polygon.conndev.annotations.Script;
import com.evolveum.polygon.conndev.api.AttributePathDeclaration;
import com.evolveum.polygon.conndev.api.FilterSpecification;
import com.evolveum.polygon.conndev.concepts.GroovyClosures;
import com.evolveum.polygon.conndev.groovy.FilterAwareSearchProcessorBuilder;

import com.evolveum.polygon.scimrest.api.HttpRequestSpecification;
import com.evolveum.polygon.scimrest.groovy.api.HttpMethod;
import com.evolveum.polygon.scimrest.groovy.api.RestSearchOptions.*;
import com.evolveum.polygon.scimrest.impl.rest.SearchResponsePlan;
import com.evolveum.polygon.scimrest.groovy.api.PagingInfo;
import com.evolveum.polygon.scimrest.groovy.api.ResponseWrapper;
import com.evolveum.polygon.scimrest.groovy.api.RestSearchEndpointBuilder;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import com.evolveum.polygon.scimrest.spi.TotalCountExtractor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import groovy.lang.Closure;
import groovy.lang.DelegatesTo;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.objects.filter.AttributeFilter;
import org.identityconnectors.framework.common.objects.filter.Filter;

import java.net.http.HttpResponse;
import java.util.*;

public class EndpointBasedSearchBuilder<BF, OF> implements FilterAwareSearchProcessorBuilder, RestSearchEndpointBuilder {

    final RestObjectClassDefinition objectClass;
    private Continuation continuation;
    private Binding binding;
    private Projection projection;
    private Readback readback;
    private boolean single;
    private boolean explicitExtractor;
    private final List<ReferenceProjection> references = new ArrayList<>();
    private Map<String, Object> responseMapping;

    @Override public RestSearchEndpointBuilder continuation(Continuation value) { continuation = value; return this; }
    @Override public RestSearchEndpointBuilder binding(Binding value) { binding = value; return this; }
    @Override public RestSearchEndpointBuilder responseProjection(Projection value) { projection = value; return this; }
    public void attributeReadback(Readback value) { readback = value; }

    @Override
    public RestSearchEndpointBuilder referenceProjection(ReferenceProjection declaration) {
        references.add(declaration);
        return this;
    }

    @Override
    public RestSearchEndpointBuilder responseMapping(Map<String, Object> declaration) {
        if (explicitExtractor) { throw new ConfigurationException("Multiple response extractors at " + path); }
        explicitExtractor = true;
        responseMapping = Collections.unmodifiableMap(new LinkedHashMap<>(declaration));
        return this;
    }

    @Override
    public RestSearchEndpointBuilder filterMapper(FilterToRequestMapper mapper) {
        filterMappers.add(mapper);
        if (emptyFilterSupported == null) { emptyFilterSupported = false; }
        return this;
    }

    SearchResponsePlan responsePlan() {
        if (binding != null && (continuation != null || single || pagingHandler != null || httpMethod != HttpMethod.GET)) {
            throw new ConfigurationException("A cursor or unpaged binding requires a GET collection without other paging: " + path);
        }
        if (projection != null && (explicitExtractor || single != (projection.requestPathIdentity() != null))) {
            throw new ConfigurationException("Incompatible response projection for " + path);
        }
        if (binding != null && binding.responsePointer() != null && explicitExtractor) {
            throw new ConfigurationException("Multiple response extractors at " + path);
        }
        if (binding != null && binding.cursor() != null && (queryRequest.queryParameters.containsKey(binding.cursor().parameter())
                || queryRequest.queryParameters.containsKey(binding.cursor().sizeParameter()))) {
            throw new ConfigurationException("Cursor parameters overlap fixed query parameters at " + path);
        }
        String offset = null;
        String size = null;
        if (continuation != null) {
            DeclarativePagingHandler.validateOffset(declarativePagingParameters, path, null, true, "continuation");
            if (single || httpMethod != HttpMethod.GET || declarativePagingParameters.stream().anyMatch(p ->
                    !p.location().equals("query") || queryRequest.queryParameters.containsKey(p.name()))) {
                throw new ConfigurationException("Link paging requires GET with distinct offset and size query parameters: " + path);
            }
            for (var p : declarativePagingParameters) {
                if (p.token().equals("offset")) { offset = p.name(); } else { size = p.name(); }
            }
        }
        return new SearchResponsePlan(continuation, offset, size, binding, projection, readback,
                pagingHandler != null, responseMapping, List.copyOf(references));
    }

    AttributePathDeclaration<?, ?> objectExtractorPath;
    ResponseObjectExtractor<BF, OF> objectExtractor = r -> {
        if (r.body() instanceof ArrayNode array) {
            var ret = new ArrayList<OF>();
            array.elements().forEach(i -> ret.add((OF) i));
            return ret;
        }
        if (binding != null || continuation != null) {
            throw new ConnectorException("Expected a result array");
        }
        if (r.body() instanceof ObjectNode object) {
            return List.of((OF) object);
        }
        return List.of();
    };
    PagingHandler pagingHandler;
    Integer maxPageSize;
    Integer declarativePageSize;
    List<PagingParameter> declarativePagingParameters = new ArrayList<>();
    Boolean emptyFilterSupported = null;
    boolean notFoundIsNoResult = false;
    final String path;
    Set<FilterToRequestMapper> filterMappers = new HashSet<>();
    Class<?> responseFormat = JSON_OBJECT;
    TotalCountExtractor<BF> totalCountExtractor = TotalCountExtractor.unsupported();
    QueryRequestBuilderImpl queryRequest = new QueryRequestBuilderImpl();
    HttpMethod httpMethod = HttpMethod.GET;

    public EndpointBasedSearchBuilder(String path, RestObjectClassDefinition objectClass) {
        this.path = path;
        this.objectClass = objectClass;
    }

    @Override
    public EndpointBasedSearchBuilder<BF, OF> objectExtractor(@DelegatesTo(value = ResponseWrapper.class, strategy = Closure.DELEGATE_FIRST) @Script.Runtime Closure<?> closure) {
        if (responseMapping != null) { throw new ConfigurationException("Multiple response extractors at " + path); }
        explicitExtractor = true;
        this.objectExtractor  = new GroovyObjectExtractor<>(closure);
        this.objectExtractorPath = null;
        return this;
    }

    @Override
    public EndpointBasedSearchBuilder<BF, OF> objectExtractor(AttributePathDeclaration<?, ?> declaration) {
        if (responseMapping != null) { throw new ConfigurationException("Multiple response extractors at " + path); }
        explicitExtractor = true;
        this.objectExtractorPath = declaration;
        this.objectExtractor = new PathBasedObjectExtractor<>(declaration);
        return this;
    }

    @Override
    public EndpointBasedSearchBuilder<BF, OF> pagingSupport(@DelegatesTo(value = PagingSupportBase.class, strategy = Closure.DELEGATE_FIRST) @Script.Runtime Closure<?> closure) {
        this.pagingHandler = new GroovyPagingSupport(closure);
        return this;
    }

    @Override
    public EndpointBasedSearchBuilder<BF, OF> maxPageSize(int maxPageSize) {
        this.maxPageSize = maxPageSize;
        return this;
    }

    @Override
    public EndpointBasedSearchBuilder<BF, OF> pageSize(int size) {
        if (size < 1) {
            throw new IllegalArgumentException(
                    "Page size of search endpoint '" + path + "' must be at least 1, got " + size);
        }
        this.declarativePageSize = size;
        return this;
    }

    @Override
    public EndpointBasedSearchBuilder<BF, OF> pagingParameter(String token, String location, String name) {
        this.declarativePagingParameters.add(new PagingParameter(token, location, name));
        return this;
    }

    int pageLimit() {
        return declarativePageSize != null ? declarativePageSize : RestSearchOperationHandler.DEFAULT_PAGE_SIZE;
    }

    @Override
    public void responseFormat(Class<?> responseFormat) {
        this.responseFormat = responseFormat;
    }

    @Override
    public EndpointBasedSearchBuilder<BF, OF>  singleResult() {
        single = true;
        this.totalCountExtractor = TotalCountExtractor.singleObject();
        return this;
    }

    @Override
    public EndpointBasedSearchBuilder<BF, OF>  notFoundIsNoResult() {
        this.notFoundIsNoResult = true;
        return this;
    }

    @Override
    public EndpointBasedSearchBuilder<BF, OF>  emptyFilterSupported(boolean emptyFilterSupported) {
        this.emptyFilterSupported = emptyFilterSupported;
        return this;
    }

    @Override
    public void httpOperation(HttpMethod method) {
        if (method != HttpMethod.GET && method != HttpMethod.POST) {
            throw new UnsupportedOperationException(
                    "Search endpoint '" + path + "' supports only GET and POST, got " + method);
        }
        this.httpMethod = method;
    }

    HttpMethod httpMethod() {
        return httpMethod;
    }

    @Override
    public boolean emptyFilterSupported() {
        return emptyFilterSupported;
    }

    @Override
    public FilterSpecification.Attribute attribute(String name) {
        // FIXME: Create deffered search here
        return objectClass.filterAttribute(name, "when defining a search filter for endpoint '" + path + "'");
    }

    @Override
    public EndpointBasedSearchBuilder<BF, OF> supportedFilter(FilterSpecification filterSpec) {
        // A concrete-value filter without a mapping closure: the endpoint itself is the filter
        // (e.g. users/disabled returns only the disabled users), so the matching search is
        // routed here as-is and the request is left untouched.
        filterMappers.add(FilterToRequestMapper.from(filterSpec, (request, filter) -> { }));
        if (emptyFilterSupported == null) {
            // If empty filter support was not specified explicitly, we assume that it is not supported
            // when adding explicit filtering
            emptyFilterSupported = false;
        }
        return this;
    }

    @Override
    public EndpointBasedSearchBuilder<BF, OF> supportedFilter(FilterSpecification filterSpec, @DelegatesTo(FilterSupportBase.class) @Script.Runtime Closure<?> closure) {
        filterMappers.add(new GroovyBasedFilterHandler(filterSpec,closure));
        if (emptyFilterSupported == null) {
            // If empty filter support was not specified explicitly, we assume that it is not supported
            // when adding explicit filtering
            emptyFilterSupported = false;
        }
        return this;
    }

    @Override
    public QueryRequestBuilderImpl request() {
        return queryRequest;
    }

    public record GroovyObjectExtractor<BF, OF>(Closure<?> prototype) implements ResponseObjectExtractor<BF, OF> {

        @SuppressWarnings("unchecked")
        @Override
        public Iterable<OF> extractObjects(HttpResponse<BF> response) {
            var objects =  GroovyClosures.copyAndCall(prototype, new ResponseWrapper<BF>(response));
            // The extractor (a Groovy closure or a plain function) is not contractually
            // limited to returning an Iterable: it may also return null or a single
            // object. Coalesce every shape into an Iterable so the caller can always
            // iterate it. A single (non-array) JSON node is handled explicitly because
            // JsonNode itself is Iterable — iterating a single ObjectNode would yield
            // its field values instead of the object itself.
            if (objects == null) {
                return List.of();
            }
            if (objects instanceof ArrayNode array) {
                return (Iterable<OF>) array;
            }
            if (objects instanceof JsonNode json) {
                return List.of((OF) json);
            }
            if (objects instanceof Iterable<?> iterable) {
               return (Iterable<OF>) iterable;
            }
            return List.of((OF) objects);
        }
    }

    /**
     * A declarative paging parameter: a paging token ({@code pageSize}, {@code page}, or
     * {@code offset}) mapped onto the request at the given location (query / header / body)
     * under the given name (which defaults to the token).
     */
    public record PagingParameter(String token, String location, String name) {
    }

    public record GroovyPagingSupport(Closure<?> prototype) implements PagingHandler {
        @Override
        public void handlePaging(HttpRequestSpecification request, PagingInfo pagingInfo) {
            GroovyClosures.copyAndCall(prototype, new PagingSupportBase(request, pagingInfo));
        }
    }

    private record GroovyBasedFilterHandler(FilterSpecification filterSpecification, Closure<?> prototype) implements FilterToRequestMapper {

        @Override
        public void mapToRequest(HttpRequestSpecification builder, Filter filter) {
            Object value = null;
            List<Object> values = List.of();
            if (filter instanceof AttributeFilter attrFilter && !attrFilter.getAttribute().getValue().isEmpty()) {
                values = attrFilter.getAttribute().getValue();
                value = values.getFirst();

            }
            GroovyClosures.copyAndCall(prototype, new FilterSupportBase(builder, filter, value, values));
        }
    }

    @Override
    public boolean isEnabled() {
        // Maybe do this also configurable?
        return true;
    }

    public EndpointBasedSearchHandler<BF, OF> build() {
        if (objectExtractorPath != null) {
            // Fail fast at configuration time: an invalid path expression must surface with the
            // declared source location, not on the first search request.
            objectExtractorPath.actual();
            if (binding != null || continuation != null) {
                objectExtractor = new PathBasedObjectExtractor<BF, OF>(objectExtractorPath)::extractCollection;
            }
        }
        if (!declarativePagingParameters.isEmpty() && pagingHandler != null) {
            throw new ConfigurationException(
                    "Search endpoint '" + path + "' declares both a pagingSupport closure and declarative paging parameters");
        }
        // Note: pageSize alone composes with a pagingSupport closure (it feeds the closure's
        // paging.pageSize); only the declarative parameters list is an alternative to the closure.
        if (!declarativePagingParameters.isEmpty()) {
            DeclarativePagingHandler.validate(declarativePagingParameters, httpMethod, path);
            if (pagingHandler == null) {
                pagingHandler = new DeclarativePagingHandler(declarativePagingParameters);
            }
        }
        if (emptyFilterSupported == null && filterMappers.isEmpty()) {
            // No specific filter mappers were specified and empty filter support was not specified explicitly
            // so we assume that empty filter is supported
            emptyFilterSupported = true;
        }
        if (Boolean.TRUE.equals(emptyFilterSupported)) {
            filterMappers.add(FilterToRequestMapper.from(Objects::isNull, (r, f) -> {}));
        }
        return new EndpointBasedSearchHandler<>(this, filterMappers);
    }
}
