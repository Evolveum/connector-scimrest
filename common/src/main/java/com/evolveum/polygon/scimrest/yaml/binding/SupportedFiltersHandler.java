/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.yaml.binding;

import com.evolveum.polygon.conndev.api.FilterSpecification;
import com.evolveum.polygon.scimrest.groovy.search.QueryValueBinding;
import org.identityconnectors.framework.common.objects.filter.ContainsAllValuesFilter;
import com.evolveum.polygon.conndev.yaml.decl.GroovySyntaxChecker;
import com.evolveum.polygon.conndev.yaml.decl.LocatedNode;
import com.evolveum.polygon.conndev.yaml.decl.CustomYamlHandler;
import com.evolveum.polygon.conndev.yaml.decl.DeclYamlBinder;
import com.evolveum.polygon.scimrest.groovy.api.RestSearchEndpointBuilder;

/**
 * Binds a search endpoint's {@code supportedFilters:} block. A structured spec and request bind without scripts. Alternatively each entry's {@code spec} is a build-time
 * Groovy expression (evaluated against the endpoint, yielding a {@link FilterSpecification}); its
 * {@code request} (a runtime Groovy block compiled to a closure that maps the filter onto the HTTP
 * request) is optional — without it the entry declares a concrete-value filter the endpoint serves
 * on its own, so a matching search is routed to the endpoint with the request left unmodified.
 */
public class SupportedFiltersHandler implements CustomYamlHandler {

    @Override
    public void apply(DeclYamlBinder binder, Object target, LocatedNode value) {
        if (!(target instanceof RestSearchEndpointBuilder endpoint)) {
            throw new IllegalArgumentException("The 'supportedFilters' block requires a search endpoint, got: "
                    + target.getClass().getName());
        }
        for (var item : value.elements()) {
            var spec = item.get("spec");
            var request = item.get("request");
            var condition = item.get("emptyWhenReference");
            var filterSpec = spec != null && spec.kind() == LocatedNode.Kind.OBJECT
                    ? SearchOptionsHandler.read(spec, Predicate.class).compile(endpoint)
                    : (FilterSpecification) binder.evaluate(requireScalar(item, "spec"), endpoint);
            if (request != null && request.kind() == LocatedNode.Kind.OBJECT) {
                boolean path = request.get("pathParameter") != null;
                var parameter = request.get(path ? "pathParameter" : "queryParameter");
                if (parameter == null || request.entries().size() != 1 || path && !parameter.isValue()) {
                    throw new IllegalArgumentException("Expected a single queryParameter or pathParameter binding");
                }
                var binding = parameter.isValue() ? new QueryValueBinding.Parameter(parameter.text(), null, null, null)
                        : SearchOptionsHandler.read(parameter, QueryValueBinding.Parameter.class);
                endpoint.filterMapper(new QueryValueBinding(filterSpec, binding, path, condition == null ? null
                        : SearchOptionsHandler.read(condition, QueryValueBinding.Condition.class)));
            } else if (condition != null) {
                throw new IllegalArgumentException("emptyWhenReference requires a structured request");
            } else if (request == null) {
                endpoint.supportedFilter(filterSpec);
            } else {
                endpoint.supportedFilter(filterSpec, binder.compileClosure(requireScalar(item, "request")));
            }
        }
    }

    public record Predicate(String attribute, String operator) {
        FilterSpecification compile(RestSearchEndpointBuilder endpoint) {
            var base = endpoint.attribute(attribute);
            return switch (operator) {
                case "eq" -> base.eq().anySingleValue();
                case "contains" -> base.contains().anySingleValue();
                case "containsAllValues" -> base.chain(ContainsAllValuesFilter.class::isInstance).anySingleValue();
                default -> throw new IllegalArgumentException("Unknown search filter operator: " + operator);
            };
        }
    }

    @Override
    public void checkGroovySyntax(LocatedNode value, String path, GroovySyntaxChecker checker) {
        if (value == null || value.isNull()) {
            return;
        }
        int i = 0;
        for (var item : value.elements()) {
            var itemPath = path + "[" + i + "]";
            checkOptionalField(item, "spec", itemPath, checker);
            checkOptionalField(item, "request", itemPath, checker);
            i++;
        }
    }

    private static void checkOptionalField(LocatedNode item, String key, String itemPath, GroovySyntaxChecker checker) {
        var node = item.get(key);
        if (node != null && node.isValue()) {
            checker.checkFragment(node, itemPath + "." + key);
        }
    }

    private static String requireScalar(LocatedNode map, String key) {
        var node = map.get(key);
        if (node == null || !node.isValue()) {
            throw new IllegalArgumentException("Missing required key '" + key + "' in supportedFilter at "
                    + map.line() + ":" + map.col());
        }
        return node.text();
    }
}
