/*
 * Copyright (c) 2025 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.groovy.api;

import com.evolveum.polygon.conndev.annotations.Script;
import com.evolveum.polygon.conndev.api.AttributePathDeclaration;
import com.evolveum.polygon.conndev.api.BasicJsonPathFormat;
import com.evolveum.polygon.conndev.api.FilterSpecification;
import com.evolveum.polygon.conndev.build.api.SearchHandlerBuilder;
import com.evolveum.polygon.conndev.annotations.Yaml;
import com.evolveum.polygon.scimrest.yaml.binding.SearchOptionsHandler;
import com.evolveum.polygon.scimrest.api.HttpRequestSpecification;
import com.evolveum.polygon.scimrest.groovy.search.RestSearchOperationHandler;
import com.evolveum.polygon.scimrest.yaml.binding.NotFoundIsNoResultHandler;
import com.evolveum.polygon.scimrest.yaml.binding.ObjectExtractorHandler;
import com.evolveum.polygon.scimrest.yaml.binding.PagingSupportHandler;
import com.evolveum.polygon.scimrest.yaml.binding.SingleResultHandler;
import com.evolveum.polygon.scimrest.yaml.binding.SupportedFiltersHandler;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import groovy.lang.Closure;
import groovy.lang.DelegatesTo;
import org.identityconnectors.framework.common.objects.filter.AttributeFilter;
import org.identityconnectors.framework.common.objects.filter.Filter;

import java.util.List;
import java.util.Map;
import com.evolveum.polygon.scimrest.groovy.search.FilterToRequestMapper;

public interface RestSearchEndpointBuilder extends EndpointBuilder, SearchHandlerBuilder<RestSearchEndpointBuilder>,
        EndpointBuilder.QueryEndpoint, PagingSupportBuilder<RestSearchEndpointBuilder> {

    RestSearchEndpointBuilder continuation(RestSearchOptions.Continuation declaration);
    RestSearchEndpointBuilder binding(RestSearchOptions.Binding declaration);
    RestSearchEndpointBuilder responseProjection(RestSearchOptions.Projection declaration);
    RestSearchEndpointBuilder referenceProjection(RestSearchOptions.ReferenceProjection declaration);
    RestSearchEndpointBuilder responseMapping(Map<String, Object> declaration);
    RestSearchEndpointBuilder filterMapper(FilterToRequestMapper mapper);

    @Yaml.Custom(SearchOptionsHandler.Continuation.class)
    default void continuation() {}

    @Yaml.Custom(SearchOptionsHandler.Binding.class)
    default void binding() {}

    @Yaml.Custom(SearchOptionsHandler.Projection.class)
    default void responseProjection() {}

    @Yaml.Custom(SearchOptionsHandler.References.class)
    default void referenceProjections() {}

    @Yaml.Custom(SearchOptionsHandler.Mapping.class)
    default void responseMapping() {}


    Class<ArrayNode> JSON_ARRAY = ArrayNode.class;
    Class<ObjectNode> JSON_OBJECT = ObjectNode.class;


    /**
     * Sets the response format class for the search endpoint.
     *
     * The built-in supported response formats are {@link #JSON_ARRAY}, {@link #JSON_OBJECT}
     *
     * @param responseFormat The Class object representing the desired response format.
     */
    @Yaml.Key
    @Yaml.Shortcut({"JSON_ARRAY", "JSON_OBJECT"})
    void responseFormat(Class<?> responseFormat);



    /**
     * Configures the paging support for the search endpoint using Groovy Closure.
     *
     * @param closure A closure that modifies request to include paging information.
     * @return This builder instance, allowing method chaining.
     */
     RestSearchEndpointBuilder pagingSupport(@Script.Runtime @DelegatesTo(value = PagingSupportBase.class, strategy = Closure.DELEGATE_FIRST) Closure<?> closure);

    /**
     * Marker for the YAML front-end: the {@code pagingSupport:} key is bound by
     * {@link PagingSupportHandler} — a mapping with {@code pageSize} and/or a {@code parameters}
     * mapping of paging tokens to {@code {in, name}} entries yields a declarative paging handler,
     * a string/block scalar keeps the Groovy form. The method body is unused.
     */
    @Yaml.Custom(PagingSupportHandler.class)
    default void pagingSupport() {
    }

    /**
     * Sets the number of remote objects requested per page when paging through the results
     * (the value the {@code pageSize} and {@code offset} paging tokens resolve with, and the
     * page size the retriever uses for its last-page detection). Defaults to
     * {@link RestSearchOperationHandler#DEFAULT_PAGE_SIZE}.
     */
    RestSearchEndpointBuilder pageSize(int size);

    /**
     * Sets the maximum number of objects the remote returns per real page. Unlike
     * {@link #pageSize(int)}, which controls how many objects are *requested* per page, this cap
     * tells the retriever that larger logical pages must be assembled from several real pages
     * (each real page being requested with at most this many objects).
     */
    RestSearchEndpointBuilder maxPageSize(int maxPageSize);

    /**
     * Adds a declarative paging parameter mapped onto the request for every page, with the
     * request parameter named after the token.
     *
     * @param token the paging token: {@code pageSize} (the requested page size), {@code page}
     *              (the page number, starting with 1), or {@code offset} (the zero-based object
     *              offset, {@code (page - 1) * pageSize})
     * @param location where the parameter goes: {@code query}, {@code header}, or {@code body}
     *                 (a request body; requires the endpoint's {@code httpOperation} to be POST)
     */
    default RestSearchEndpointBuilder pagingParameter(String token, String location) {
        return pagingParameter(token, location, token);
    }

    /**
     * Like {@link #pagingParameter(String, String)}, with an explicit request parameter name.
     */
    RestSearchEndpointBuilder pagingParameter(String token, String location, String name);

    @Yaml.Custom(SingleResultHandler.class)
    RestSearchEndpointBuilder singleResult();

    /**
     * Declares that an HTTP 404 from this endpoint means "no matching objects" — the search
     * completes with an empty result set instead of reporting a
     * {@code ConfigurationException} ("Search endpoint returned 404 (check the endpoint path)").
     *
     * <p>Use it for by-id endpoints (e.g. {@code users/{id}}) whose remote answers 404 when the
     * object does not exist. A 404 from an unflagged endpoint is still reported as a
     * misconfiguration, which catches a wrong endpoint path.</p>
     */
    @Yaml.Custom(NotFoundIsNoResultHandler.class)
    RestSearchEndpointBuilder notFoundIsNoResult();


    RestSearchEndpointBuilder objectExtractor(@Script.Runtime @DelegatesTo(value = ResponseWrapper.class, strategy = Closure.DELEGATE_ONLY) Closure<?> closure);

    /**
     * Marker for the YAML front-end: the {@code objectExtractor:} key is bound by
     * {@link ObjectExtractorHandler} — a {@code {type, value}} path mapping (JSON Pointer or basic
     * JSONPath) yields a declarative path-based extractor, a string/block scalar keeps the Groovy
     * form. The method body is unused.
     */
    @Yaml.Custom(ObjectExtractorHandler.class)
    default void objectExtractor() {
    }

    /**
     * Sets a declarative object extractor: an attribute path (JSON Pointer or basic JSONPath,
     * the same formats as the attribute {@code path} keys) resolved against the response body.
     * A resolved array yields its elements, a resolved object yields the single object, a missing
     * path yields no objects.
     */
    RestSearchEndpointBuilder objectExtractor(AttributePathDeclaration<?, ?> declaration);

    /**
     * Like {@link #objectExtractor(AttributePathDeclaration)}, with the expression written in the
     * default (basic JSONPath) format, e.g. {@code objectExtractor("$._embedded.elements")}.
     */
    default RestSearchEndpointBuilder objectExtractor(String pathExpression) {
        return objectExtractor(AttributePathDeclaration.of(BasicJsonPathFormat.INSTANCE, pathExpression));
    }

    /**
     * Sets the declarative objects path: the location of the list of objects in the response, as
     * an attribute path (JSON Pointer or basic JSONPath, the same formats as the attribute
     * {@code path} keys) resolved against the response body. A resolved array yields its
     * elements, a resolved object yields the single object, a missing path yields no objects.
     *
     * <p>Unlike {@code objectExtractor}, this accepts the path form only — a YAML scalar or
     * {@code { type, value }} mapping is always a path expression, never Groovy code.
     */
    @Yaml.Path
    default RestSearchEndpointBuilder objectsPath(AttributePathDeclaration<?, ?> declaration) {
        return objectExtractor(declaration);
    }

    /**
     * Like {@link #objectsPath(AttributePathDeclaration)}, with the expression written in the
     * default (basic JSONPath) format, e.g. {@code objectsPath("$._embedded.elements")}.
     */
    default RestSearchEndpointBuilder objectsPath(String pathExpression) {
        return objectsPath(AttributePathDeclaration.of(BasicJsonPathFormat.INSTANCE, pathExpression));
    }

    /**
     * Declares a concrete-value filter that this endpoint serves on its own, without a mapping
     * closure. When a search carries a filter matching {@code filterSpec} (e.g.
     * {@code attribute("enabled").eq(false)}), the search is routed to this endpoint and the
     * request is sent unmodified — the endpoint path itself carries the filter (e.g.
     * {@code users/disabled} already returns only the disabled users).
     */
    RestSearchEndpointBuilder supportedFilter(FilterSpecification filterSpec);

    RestSearchEndpointBuilder supportedFilter(FilterSpecification filterSpec, @DelegatesTo(value = FilterSupportBase.class, strategy = Closure.DELEGATE_ONLY) Closure<?> closure);

    /**
     * Marker for the YAML front-end: the {@code supportedFilters:} block is bound by
     * {@link SupportedFiltersHandler}; the method body is unused.
     */
    @Yaml.Custom(SupportedFiltersHandler.class)
    default void supportedFilters() {
    }


    record PagingSupportBase(HttpRequestSpecification request, PagingInfo paging) {
        public PagingInfo getPaging() {
            return paging;
        }

        public HttpRequestSpecification getRequest() {
            return request;
        }
    }

    record FilterSupportBase(HttpRequestSpecification request, Filter filter, Object value, List<Object> values) {

        public HttpRequestSpecification getRequest() {
            return request;
        }

        public Object getValue() {
            if (filter instanceof AttributeFilter attrFilter) {
                return attrFilter.getAttribute().getValue().getFirst();
            }
            return null;
        }

        public List<Object> getValues() {
            if (filter instanceof AttributeFilter attrFilter) {
                return attrFilter.getAttribute().getValue();
            }
            return null;
        }
    }
}
