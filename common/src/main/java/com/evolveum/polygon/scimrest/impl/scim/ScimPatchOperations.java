/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.scim;

import com.evolveum.polygon.scimrest.schema.RestAttributeDefinition;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import com.evolveum.polygon.scimrest.schema.ScimAttributeMapping;
import com.unboundid.scim2.common.messages.PatchOpType;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.objects.AttributeDelta;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Translates ConnId {@link AttributeDelta}s into SCIM 2.0 PATCH operations (RFC 7644 section 3.5.2)
 * and renders them into the {@code Operations} JSON body of a {@code PATCH} request.
 *
 * <p>The SCIM SDK's {@code RemoveOperation} cannot represent a standard remove of specific values
 * (it only allows a value on the {@code members} path), so the request body is rendered directly
 * instead of going through the SDK's {@code PatchOperation}/{@code PatchRequest} types.</p>
 */
public final class ScimPatchOperations {

    private static final JsonNodeFactory FACTORY = new JsonNodeFactory();
    private static final String PATCH_OP_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:PatchOp";

    private ScimPatchOperations() {
    }

    /**
     * A single SCIM PATCH operation.
     *
     * @param op    the operation type ({@code add}, {@code replace}, {@code remove})
     * @param path  the SCIM attribute path
     * @param value the value to add/replace/remove, or {@code null} for a remove-all (clear) operation
     */
    public record PatchOp(PatchOpType op, String path, JsonNode value) {
    }

    /**
     * Per-attribute PATCH limitations.
     *
     * @param operations     the SCIM PATCH operations the attribute supports ({@code null} = all)
     * @param maxPerRequest  the maximum number of values of the attribute accepted in a single request
     * @param pinnedValues   values to pin the attribute to ({@code null} = not pinned)
     */
    public record PatchAttrConfig(Set<PatchOpType> operations, int maxPerRequest, List<Object> pinnedValues) {

        /** Unlimited by default; a value is only chunked when the user sets a smaller {@code maxPerRequest}. */
        public static final int UNLIMITED = Integer.MAX_VALUE;

        public static PatchAttrConfig defaults() {
            return new PatchAttrConfig(null, UNLIMITED, null);
        }

        public boolean allows(PatchOpType op) {
            return operations == null || operations.contains(op);
        }

        public boolean isPinned() {
            return pinnedValues != null && !pinnedValues.isEmpty();
        }
    }

    /**
     * Builds the list of SCIM PATCH requests (each a list of operations) from the given deltas.
     *
     * <p>When a single operation would carry more values than the attribute's
     * {@code maxPerRequest} allows, it is split across multiple requests. A {@code replace}
     * overflow is split as a clear ({@code remove} without value) followed by chunked
     * {@code add} requests.</p>
     *
     * @param deltas      the attribute deltas to translate
     * @param objectClass the object class definition (for attribute / SCIM path resolution)
     * @param config      per-attribute limitations keyed by ConnId attribute name ({@code null} = none)
     * @return one or more PATCH requests; empty when there is nothing to do
     * @throws ConnectorException if an attribute has no SCIM mapping or an operation is not allowed
     */
    public static List<List<PatchOp>> build(Collection<AttributeDelta> deltas, RestObjectClassDefinition objectClass,
                                            Map<String, PatchAttrConfig> config) {
        var requests = new ArrayList<List<PatchOp>>();
        var cfg = config != null ? config : Map.<String, PatchAttrConfig>of();
        for (var delta : deltas) {
            var mapping = resolveMapping(objectClass, delta.getName());
            var shape = attributeShape(objectClass, delta.getName());
            var attrConfig = cfg.getOrDefault(delta.getName(), PatchAttrConfig.defaults());
            for (var op : computeOps(delta, mapping, attrConfig, shape)) {
                var n = Math.max(1, attrConfig.maxPerRequest());
                if (op.op() == PatchOpType.REPLACE && valueCount(op.value()) > n) {
                    requests.add(List.of(new PatchOp(PatchOpType.REMOVE, op.path(), null)));
                    for (var chunk : chunkValues(op.value(), n)) {
                        requests.add(List.of(new PatchOp(PatchOpType.ADD, op.path(), chunk)));
                    }
                } else if (valueCount(op.value()) > n) {
                    for (var chunk : chunkValues(op.value(), n)) {
                        requests.add(List.of(new PatchOp(op.op(), op.path(), chunk)));
                    }
                } else {
                    requests.add(List.of(op));
                }
            }
        }
        return requests;
    }

    /**
     * Renders a list of operations into the JSON body of a SCIM PATCH request.
     *
     * @param ops the operations for a single PATCH request
     * @return the request body with {@code schemas} and {@code Operations}
     */
    public static ObjectNode toPatchBody(List<PatchOp> ops) {
        var body = FACTORY.objectNode();
        var schemas = FACTORY.arrayNode();
        schemas.add(FACTORY.stringNode(PATCH_OP_SCHEMA));
        body.set("schemas", schemas);
        var operations = FACTORY.arrayNode();
        for (var op : ops) {
            var opNode = FACTORY.objectNode();
            opNode.put("op", op.op().getStringValue());
            opNode.put("path", op.path());
            if (op.value() != null) {
                opNode.set("value", op.value());
            }
            operations.add(opNode);
        }
        body.set("Operations", operations);
        return body;
    }

    private static List<PatchOp> computeOps(AttributeDelta delta, ScimAttributeMapping mapping,
                                             PatchAttrConfig attrConfig, AttributeShape shape) {
        var path = mapping.scimPath();
        var ops = new ArrayList<PatchOp>();
        if (attrConfig.isPinned()) {
            ops.add(new PatchOp(PatchOpType.REPLACE, path, toValueNode(mapping.wireValues(attrConfig.pinnedValues()))));
        } else if (delta.getValuesToReplace() != null) {
            var replaceValues = delta.getValuesToReplace();
            if (replaceValues.isEmpty()) {
                ops.add(new PatchOp(PatchOpType.REMOVE, path, null));
            } else {
                ops.add(new PatchOp(PatchOpType.REPLACE, path, toValueNode(mapping.wireValues(replaceValues))));
            }
        } else {
            var toRemove = delta.getValuesToRemove();
            if (toRemove != null) {
                ops.addAll(removeOps(path, toRemove, mapping, shape));
            }
            var toAdd = delta.getValuesToAdd();
            if (toAdd != null && !toAdd.isEmpty()) {
                ops.add(new PatchOp(PatchOpType.ADD, path, addValue(mapping.wireValues(toAdd), shape)));
            }
        }
        for (var op : ops) {
            if (!attrConfig.allows(op.op())) {
                // A deterministic limitation of the configured PATCH support — retries will not
                // change it, so it is a configuration error, not a transient one.
                throw new ConfigurationException("SCIM PATCH operation '" + op.op().getStringValue()
                        + "' is not supported for attribute '" + delta.getName() + "'");
            }
        }
        return ops;
    }

    /**
     * Builds the REMOVE operations for the values to remove. For a reference-typed attribute
     * whose values serialize to reference-shaped wire values, the canonical RFC 7644
     * filter-path form is rendered ({@code members[value eq "<id>"]}, one operation per
     * value) — the form servers use to match individual members (bug #12963); anything else
     * (empty removals = clear, non-reference values) falls back to the value-list removal.
     */
    private static List<PatchOp> removeOps(String path, List<Object> toRemove, ScimAttributeMapping mapping,
                                           AttributeShape shape) {
        if (toRemove.isEmpty()) {
            return List.of(new PatchOp(PatchOpType.REMOVE, path, null));
        }
        var wire = mapping.wireValues(toRemove);
        if (shape.referenceTyped()) {
            var filtered = referenceRemoveOps(path, wire);
            if (filtered != null) {
                return filtered;
            }
        }
        return List.of(new PatchOp(PatchOpType.REMOVE, path, toValueNode(wire)));
    }

    /**
     * Renders the value of an ADD operation. For a reference-typed multi-valued attribute
     * (a SCIM membership list) even a single value is carried as an array: RFC 7644 keeps
     * multi-valued attribute values in arrays
     * ({@code {"op":"add","path":"members","value":[{"value":"..."}]}}, bug #12963).
     */
    private static JsonNode addValue(List<JsonNode> wire, AttributeShape shape) {
        var value = toValueNode(wire);
        if (shape.referenceTyped() && shape.multiValued() && !value.isArray()) {
            var array = FACTORY.arrayNode();
            array.add(value);
            return array;
        }
        return value;
    }

    /**
     * Renders one filter-path REMOVE operation per reference value, or {@code null} when any
     * value is not reference-shaped (a scalar/object value the {@code value eq} filter cannot
     * match) — the caller then falls back to the value-list removal.
     */
    private static List<PatchOp> referenceRemoveOps(String path, List<JsonNode> wireValues) {
        var ops = new ArrayList<PatchOp>();
        for (var wire : wireValues) {
            var id = referenceValueText(wire);
            if (id == null) {
                return null;
            }
            ops.add(new PatchOp(PatchOpType.REMOVE, path + "[value eq \"" + escapeFilterValue(id) + "\"]", null));
        }
        return ops;
    }

    /** The text of the reference value's {@code value} field — the member identifier a filter matches on — or {@code null} when not reference-shaped. */
    private static String referenceValueText(JsonNode wire) {
        if (wire instanceof ObjectNode object) {
            var value = object.get("value");
            if (value != null && value.isValueNode()) {
                return value.asText();
            }
        }
        return null;
    }

    /** Escapes a filter value for the {@code [value eq "..."]} path syntax (quote and backslash). */
    private static String escapeFilterValue(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** The reference/multiplicity shape of an attribute, driving the PATCH value rendering. */
    private record AttributeShape(boolean referenceTyped, boolean multiValued) {
        static final AttributeShape PLAIN = new AttributeShape(false, false);
    }

    /** Whether the ConnId attribute is a reference attribute (its AttributeInfo carries reference metadata), and whether it is multi-valued. */
    private static AttributeShape attributeShape(RestObjectClassDefinition objectClass, String connIdName) {
        var definition = objectClass.attributeFromConnIdName(connIdName);
        if (definition == null) {
            return AttributeShape.PLAIN;
        }
        var info = definition.connId();
        var referenceTyped = info.getReferencedObjectClassName() != null || info.getRoleInReference() != null;
        return new AttributeShape(referenceTyped, info.isMultiValued());
    }

    private static ScimAttributeMapping resolveMapping(RestObjectClassDefinition objectClass, String connIdName) {
        RestAttributeDefinition definition = objectClass.attributeFromConnIdName(connIdName);
        if (definition == null) {
            throw new ConfigurationException("Unknown attribute in SCIM PATCH update: " + connIdName);
        }
        var mapping = definition.scim();
        if (mapping == null) {
            throw new ConfigurationException("Attribute '" + connIdName + "' has no SCIM mapping");
        }
        return mapping;
    }

    private static int valueCount(JsonNode value) {
        if (value == null) {
            return 0;
        }
        return value.isArray() ? value.size() : 1;
    }

    /** Wraps wired values into the SCIM JSON value: a scalar for a single value, an array for several. */
    public static JsonNode toValueNode(List<JsonNode> values) {
        if (values.size() == 1) {
            return values.getFirst();
        }
        var array = FACTORY.arrayNode();
        values.forEach(array::add);
        return array;
    }

    private static List<JsonNode> chunkValues(JsonNode value, int n) {
        var chunks = new ArrayList<JsonNode>();
        if (value != null && value.isArray()) {
            for (int i = 0; i < value.size(); i += n) {
                var end = Math.min(n, value.size() - i);
                var chunk = FACTORY.arrayNode();
                for (int j = 0; j < end; j++) {
                    chunk.add(value.get(i + j));
                }
                chunks.add(chunk);
            }
        } else if (value != null) {
            chunks.add(value);
        }
        return chunks;
    }
}
