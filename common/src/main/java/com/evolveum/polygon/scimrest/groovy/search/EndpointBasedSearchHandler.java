/*
 * Copyright (c) 2025 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.groovy.search;

import com.evolveum.polygon.scimrest.api.HttpRequestSpecification;
import com.evolveum.polygon.scimrest.groovy.endpoint.ResponseObjectExtractor;
import com.evolveum.polygon.scimrest.groovy.endpoint.QueryRequestBuilderImpl;

import com.evolveum.polygon.conndev.api.ContextLookup;
import com.evolveum.polygon.conndev.spi.FilterAwareExecuteQueryProcessor;
import com.evolveum.polygon.scimrest.groovy.api.HttpMethod;
import com.evolveum.polygon.scimrest.impl.rest.RestPagingAwareObjectRetriever;
import com.evolveum.polygon.scimrest.impl.rest.SearchResponsePlan;
import org.identityconnectors.framework.common.objects.SearchResult;
import org.identityconnectors.framework.spi.SearchResultsHandler;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import com.evolveum.polygon.scimrest.spi.SearchEndpointHandler;
import com.evolveum.polygon.scimrest.spi.TotalCountExtractor;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.ResultsHandler;
import org.identityconnectors.framework.common.objects.filter.Filter;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class EndpointBasedSearchHandler<BF, OF> implements SearchEndpointHandler<BF, OF>, FilterAwareExecuteQueryProcessor {

    private final RestObjectClassDefinition objectClass;
    private final ResponseObjectExtractor<BF,OF> objectExtractor;
    private final PagingHandler pagingHandler;
    private final SearchResponsePlan responsePlan;
    private final String apiEndpoint;
    private final HttpMethod httpMethod;
    private final Set<FilterToRequestMapper> filterMappers;
    private final Class<?> responseFormat;
    private final TotalCountExtractor<BF> totalCountExtractor;
    private final QueryRequestBuilderImpl queryRequestBuilder;
    private final Integer maxPageSize;
    private final int pageLimit;
    private final boolean notFoundIsNoResult;

    public EndpointBasedSearchHandler(EndpointBasedSearchBuilder<BF, OF> builder, Set<FilterToRequestMapper> filterMappers) {
        this.objectClass = builder.objectClass;
        this.responsePlan = builder.responsePlan();
        this.apiEndpoint = builder.path;
        this.objectExtractor = builder.objectExtractor;
        this.pagingHandler = builder.pagingHandler;
        this.httpMethod = builder.httpMethod();
        this.filterMappers = new HashSet<>(filterMappers);
        this.responseFormat = builder.responseFormat;
        this.totalCountExtractor = builder.totalCountExtractor;
        this.queryRequestBuilder = builder.queryRequest;
        this.maxPageSize = builder.maxPageSize;
        this.pageLimit = builder.pageLimit();
        this.notFoundIsNoResult = builder.notFoundIsNoResult;
    }

    @Override
    public boolean supports(Filter filter) {
        return filterMappers.stream().anyMatch(m -> m.canHandle(filter));
    }

    @Override
    public RestSearchOperationHandler process(Filter filter) {
        var maybeMapper = filterMappers.stream().filter(m -> m.canHandle(filter)).findFirst();
        List<String> acceptContentTypes = queryRequestBuilder.acceptContentTypes;
        if  (maybeMapper.isEmpty()) {
            return null;
        }
        var mapper = maybeMapper.get();
        return RestSearchOperationHandler.<BF,OF>builder()
                .addRequestUri((request, paging) -> {
                    handleRequest(request, acceptContentTypes, mapper, filter);
                    if (pagingHandler != null) {
                        pagingHandler.handlePaging(request, paging);
                    }
                })
                .addRequestUri((request) ->{
                    handleRequest(request, acceptContentTypes, mapper, filter);
                })
                .remoteObjectExtractor(objectExtractor::extractObjects)
                .totalCountExtractor(this.totalCountExtractor)
                .responseFormat(responseFormat)
                .responsePageLimit(maxPageSize)
                .pageLimit(pageLimit)
                .notFoundIsNoResult(notFoundIsNoResult)
                .build();
    }

    public void handleRequest(HttpRequestSpecification request, List<String> acceptContentTypes,
                              FilterToRequestMapper mapper, Filter filter){
        request.apiEndpoint(apiEndpoint);
        request.httpMethod(httpMethod);
        queryRequestBuilder.headers.forEach(request::header);
        acceptContentTypes.forEach(x->request.header("Accept", x));
        if (queryRequestBuilder.contentType != null) {
            request.header("Content-Type", queryRequestBuilder.contentType);
        }
        queryRequestBuilder.bodyParameters.forEach(request::bodyParameter);
        queryRequestBuilder.queryParameters.forEach(request::queryParameter);
        mapper.mapToRequest(request, filter);
    }

    @Override
    public void executeQuery(ContextLookup context, Filter filter, ResultsHandler resultsHandler, OperationOptions operationOptions) {
        if (filterMappers.stream().anyMatch(mapper -> mapper.canHandle(filter) && mapper.emptyResult(filter))) {
            if (resultsHandler instanceof SearchResultsHandler results) { results.handleResult(new SearchResult(null, 0)); }
            return;
        }
        var spec = process(filter);
        if (spec != null) {
            new RestPagingAwareObjectRetriever(objectClass, spec, responsePlan).fetch(context, filter, resultsHandler, operationOptions);

        } else {
            throw new ConfigurationException(
                    "Cannot execute query: no search endpoint supports the filter " + filter + " at endpoint " + apiEndpoint);
        }
    }
}
