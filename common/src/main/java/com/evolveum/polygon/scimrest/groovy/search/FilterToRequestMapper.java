/*
 * Copyright (c) 2025 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.groovy.search;

import com.evolveum.polygon.scimrest.api.HttpRequestSpecification;
import com.evolveum.polygon.conndev.api.FilterSpecification;
import org.identityconnectors.framework.common.objects.filter.Filter;

import java.util.function.BiConsumer;

public interface FilterToRequestMapper {

    FilterSpecification filterSpecification();

    default boolean canHandle(Filter filter) {
        return filterSpecification().matches(filter);
    }

    /** A declared condition can prove there are no results before making a request. */
    default boolean emptyResult(Filter filter) { return false; }

    void mapToRequest(HttpRequestSpecification builder, Filter filter);

    static FilterToRequestMapper from(FilterSpecification specification, BiConsumer<HttpRequestSpecification, Filter> mapper) {
        return new FilterToRequestMapper() {
            @Override
            public FilterSpecification filterSpecification() {
                return specification;
            }

            @Override
            public void mapToRequest(HttpRequestSpecification builder, Filter filter) {
                mapper.accept(builder, filter);
            }
        };
    }
}
