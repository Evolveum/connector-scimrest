/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.groovy.search;

import com.evolveum.polygon.conndev.api.FilterSpecification;
import com.evolveum.polygon.scimrest.api.HttpRequestSpecification;
import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.identityconnectors.framework.common.objects.Uid;
import org.identityconnectors.framework.common.objects.filter.AttributeFilter;
import org.identityconnectors.framework.common.objects.filter.Filter;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/** A filter with a declared path/query destination. URI escaping belongs to the HTTP layer. */
public record QueryValueBinding(FilterSpecification filterSpecification, Parameter parameter,
                                boolean path, Condition emptyWhenReference) implements FilterToRequestMapper {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Map<String, Boolean> SLOT = Map.of("$value", true);

    public QueryValueBinding {
        if (emptyWhenReference != null && !"reference-uid".equals(parameter.from())) {
            throw new IllegalArgumentException("emptyWhenReference requires a reference UID binding");
        }
    }

    public record Condition(String attribute, String equals) {
        public Condition {
            Objects.requireNonNull(attribute);
            Objects.requireNonNull(equals);
        }
    }

    public record Encoding(List<String> rejectCaseInsensitive, Set<Integer> rejectCodePoints, Map<String, String> escape) {
        public Encoding {
            rejectCaseInsensitive = rejectCaseInsensitive == null ? List.of() : List.copyOf(rejectCaseInsensitive);
            rejectCodePoints = rejectCodePoints == null ? Set.of() : Set.copyOf(rejectCodePoints);
            escape = escape == null ? Map.of() : Map.copyOf(escape);
        }

        String apply(String input) {
            var folded = input.toLowerCase(Locale.ROOT);
            if (rejectCaseInsensitive.stream().anyMatch(part -> folded.contains(part.toLowerCase(Locale.ROOT)))
                    || input.codePoints().anyMatch(rejectCodePoints::contains)) {
                throw new InvalidAttributeValueException("Unsupported query literal");
            }
            var output = new StringBuilder();
            input.codePoints().mapToObj(Character::toString).forEach(c -> output.append(escape.getOrDefault(c, c)));
            return output.toString();
        }
    }

    public record Text(String prefix, String suffix, Encoding encoding) {
        public Text {
            Objects.requireNonNull(prefix);
            Objects.requireNonNull(suffix);
            Objects.requireNonNull(encoding);
        }
    }

    public record Parameter(String name, String from, Object json, Text text) {
        public Parameter {
            if (name == null || name.isBlank() || from != null && !"reference-uid".equals(from)
                    || json != null && (text != null || slots(json) != 1)) {
                throw new IllegalArgumentException("Invalid query binding. JSON requires a single {$value: true} insertion");
            }
        }

        public String encode(Object value) {
            if (from != null) {
                var uid = value instanceof ConnectorObjectReference ref && ref.getValue() != null
                        ? ref.getValue().getAttributeByName(Uid.NAME) : null;
                if (uid == null || uid.getValue() == null || uid.getValue().size() != 1
                        || !(uid.getValue().getFirst() instanceof String id) || id.isEmpty()) {
                    throw new InvalidAttributeValueException("Expected a reference with a single UID");
                }
                value = id;
            }
            if (value == null) { throw new InvalidAttributeValueException("Missing filter value"); }
            var input = value.toString();
            if (json != null) { return JSON.writeValueAsString(insert(json, input)); }
            return text == null ? input : text.prefix + text.encoding.apply(input) + text.suffix;
        }

        private static int slots(Object node) {
            if (node instanceof Map<?, ?> map) {
                if (map.containsKey("$value")) {
                    if (!SLOT.equals(map)) { throw new IllegalArgumentException("Invalid JSON insertion"); }
                    return 1;
                }
                return map.values().stream().mapToInt(Parameter::slots).sum();
            }
            return node instanceof List<?> list ? list.stream().mapToInt(Parameter::slots).sum() : 0;
        }

        private static Object insert(Object node, String input) {
            if (SLOT.equals(node)) { return input; }
            if (node instanceof List<?> list) { return list.stream().map(v -> insert(v, input)).toList(); }
            if (node instanceof Map<?, ?> map) {
                var copy = new LinkedHashMap<>();
                map.forEach((key, value) -> copy.put(key, insert(value, input)));
                return copy;
            }
            return node;
        }
    }

    @Override
    public boolean emptyResult(Filter filter) {
        if (emptyWhenReference == null || !(operand(filter) instanceof ConnectorObjectReference ref)
                || ref.getValue() == null) { return false; }
        var attribute = ref.getValue().getAttributeByName(emptyWhenReference.attribute);
        return attribute != null && attribute.getValue() != null && attribute.getValue().contains(emptyWhenReference.equals);
    }

    @Override
    public void mapToRequest(HttpRequestSpecification request, Filter filter) {
        var encoded = parameter.encode(operand(filter));
        if (path) { request.pathParameter(parameter.name(), encoded); }
        else { request.queryParameter(parameter.name(), encoded); }
    }

    private static Object operand(Filter filter) {
        if (!(filter instanceof AttributeFilter attribute) || attribute.getAttribute().getValue() == null
                || attribute.getAttribute().getValue().size() != 1) {
            throw new InvalidAttributeValueException("Expected a single filter value");
        }
        return attribute.getAttribute().getValue().getFirst();
    }
}
