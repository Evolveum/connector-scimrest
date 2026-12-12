/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.yaml.binding;

import com.evolveum.polygon.conndev.yaml.decl.CustomYamlHandler;
import com.evolveum.polygon.conndev.yaml.decl.DeclYamlBinder;
import com.evolveum.polygon.conndev.yaml.decl.LocatedNode;
import com.evolveum.polygon.scimrest.groovy.api.RestSearchEndpointBuilder;
import com.evolveum.polygon.scimrest.groovy.api.RestSearchOperationBuilder;
import com.evolveum.polygon.scimrest.groovy.api.RestSearchOptions;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Bind data only. Do not evaluate declaration contents as expressions. */
public final class SearchOptionsHandler {
    private SearchOptionsHandler() {}

    static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    static <T> T read(LocatedNode value, Class<T> type) {
        return JSON.convertValue(YamlData.map(value), type);
    }

    public static final class Continuation implements CustomYamlHandler {
        public void apply(DeclYamlBinder binder, Object target, LocatedNode value) {
            ((RestSearchEndpointBuilder) target).continuation(read(value, RestSearchOptions.Continuation.class));
        }
    }

    public static final class Binding implements CustomYamlHandler {
        public void apply(DeclYamlBinder binder, Object target, LocatedNode value) {
            ((RestSearchEndpointBuilder) target).binding(read(value, RestSearchOptions.Binding.class));
        }
    }

    public static final class Projection implements CustomYamlHandler {
        public void apply(DeclYamlBinder binder, Object target, LocatedNode value) {
            ((RestSearchEndpointBuilder) target).responseProjection(read(value, RestSearchOptions.Projection.class));
        }
    }

    public static final class References implements CustomYamlHandler {
        public void apply(DeclYamlBinder binder, Object target, LocatedNode value) {
            if (value.elements().isEmpty()) { throw new IllegalArgumentException("Expected a list of reference projections"); }
            for (var entry : value.elements()) {
                ((RestSearchEndpointBuilder) target).referenceProjection(read(entry, RestSearchOptions.ReferenceProjection.class));
            }
        }
    }

    public static final class Mapping implements CustomYamlHandler {
        public void apply(DeclYamlBinder binder, Object target, LocatedNode value) {
            ((RestSearchEndpointBuilder) target).responseMapping(YamlData.map(value));
        }
    }

    public static final class Readback implements CustomYamlHandler {
        public void apply(DeclYamlBinder binder, Object target, LocatedNode value) {
            ((RestSearchOperationBuilder) target).attributeReadback(read(value, RestSearchOptions.Readback.class));
        }
    }

    public static final class ClientFilters implements CustomYamlHandler {
        public void apply(DeclYamlBinder binder, Object target, LocatedNode value) {
            if (value.elements().isEmpty()) { throw new IllegalArgumentException("Expected a list of client filters"); }
            for (var entry : value.elements()) {
                var filter = read(entry, SupportedFiltersHandler.Predicate.class);
                ((RestSearchOperationBuilder) target).clientFilter(filter.attribute(), filter.operator());
            }
        }
    }
}
