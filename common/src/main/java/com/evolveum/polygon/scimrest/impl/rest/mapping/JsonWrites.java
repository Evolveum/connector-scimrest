/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.scimrest.impl.rest.mapping;

import com.evolveum.polygon.conndev.json.JsonAttributeMapping;
import com.evolveum.polygon.conndev.spi.PartialOperationException;
import com.evolveum.polygon.conndev.spi.UncertainOperationException;
import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper.OperationKind;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import org.identityconnectors.framework.common.exceptions.*;
import org.identityconnectors.framework.common.objects.*;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.*;

/** Schema-driven JSON writes, including partial create responses and post-create relationships. */
public final class JsonWrites extends MappingSupport {
    public JsonWrites(RestConnectorContext context, RestObjectClassDefinition schema, Map<String, ?> declaration) {
        super(context, schema, declaration);
        required(spec, "path");
        required(spec, "method");
    }

    public ConnectorObject project(Set<Attribute> attributes, OperationOptions options) {
        var converter = context.lookupConverter();
        var effective = converter == null ? attributes : converter.toNative(schema.objectClass(), attributes);
        var body = JSON.createObjectNode();
        spec.path("constants").properties().forEach(e -> put(body, e.getKey(), e.getValue()));
        for (var attribute : effective) {
            var key = attribute.getName();
            var values = attribute.getValue();
            var supported = spec.path("supportedAttributes");
            if (!spec.path("fields").has(key) || values != null && values.size() > 1
                    || !supported.isEmpty() && supported.valueStream().noneMatch(n -> key.equals(n.asString()))) {
                throw new InvalidAttributeValueException("Unsupported JSON request attribute " + key);
            }
            put(body, required(spec.get("fields"), key),
                    values == null || values.isEmpty() ? JSON.nullNode() : JSON.valueToTree(one(values)));
        }
        return mutate(body, null, attributes);
    }

    private ConnectorObject mutate(ObjectNode payload, String uid, Set<Attribute> submitted) {
        var kind = uid == null ? OperationKind.CREATE : OperationKind.UPDATE;
        var response = execute(json(request(spec, uid), payload), kind, 0);
        try {
            var builder = schema.newObjectBuilder();
            if (submitted != null && (response.body() == null || response.body() instanceof byte[] bytes && bytes.length == 0)) {
                String location = response.headers().firstValue("Location").orElseThrow();
                String path = URI.create(location).getPath().replaceFirst("/+$", "");
                String id = path.substring(path.lastIndexOf('/') + 1);
                if (id.isBlank()) throw new ConnectorException("Location has no identifier");
                submitted.forEach(builder::addAttribute);
                return builder.setUid(id).build();
            }
            var selected = body(response).at(spec.path("responsePointer").asString(""));
            if (!(selected instanceof ObjectNode object)) throw new ConnectorException("Expected a JSON object");
            boolean hasName = false;
            boolean hasUid = false;
            for (var definition : schema.attributes()) {
                var mapping = definition.mapping(JsonAttributeMapping.class);
                String name = definition.connId().getName();
                boolean identity = Name.NAME.equals(name) || Uid.NAME.equals(name);
                if (mapping == null || !identity && !definition.connId().isReadable()) continue;
                var raw = mapping.attributeFromObject(object);
                if (raw == null || raw.isMissingNode()) continue;
                var values = mapping.valuesFromObject(object);
                if (identity && (values == null || values.size() != 1
                        || !(values.getFirst() instanceof String text) || text.isBlank())) {
                    throw new ConnectorException("Invalid response identity");
                }
                if (values != null) builder.addAttribute(definition.attributeOf(values));
                hasUid |= Uid.NAME.equals(name);
                hasName |= Name.NAME.equals(name);
            }
            if (!hasUid) throw new ConnectorException("No response UID");
            if (!hasName) {
                var name = submitted == null ? null : AttributeUtil.getNameFromAttributes(submitted);
                if (name == null || name.getNameValue().isBlank()) throw new ConnectorException("No response name");
                builder.addAttribute(name);
            }
            var created = builder.build();
            if (uid != null && !uid.equals(created.getUid().getUidValue())) {
                throw new ConnectorException("Response UID differs from updated UID");
            }
            return created;
        } catch (RuntimeException failure) {
            throw new UncertainOperationException("Write succeeded with an invalid response, reconcile before retrying", failure);
        }
    }

    private void encode(ObjectNode body, Attribute attribute, boolean creating) {
        var definition = schema.attributeFromConnIdName(attribute.getName());
        var info = definition == null ? null : definition.connId();
        var values = attribute.getValue() == null ? List.of() : attribute.getValue();
        var fields = spec.path("attributes");
        if (info == null || !fields.has(attribute.getName()) || !(creating ? info.isCreateable() : info.isUpdateable())
                || !info.isMultiValued() && values.size() > 1 || info.isRequired() && values.isEmpty()
                || !values.stream().allMatch(info.getType()::isInstance)) {
            throw new InvalidAttributeValueException("Unsupported JSON write attribute or value");
        }
        String pointer = required(fields, attribute.getName());
        if (!body.at(pointer).isMissingNode()) throw new ConfigurationException("Overlapping JSON write fields");
        definition.json().toJsonNode(attribute, body, !creating && values.isEmpty());
        if (body.at(pointer).isMissingNode()) throw new ConfigurationException("Incorrect JSON pointer for " + attribute.getName());
    }

    public ConnectorObject create(Set<Attribute> attributes, OperationOptions options) {
        var body = JSON.createObjectNode();
        var deferred = new ArrayList<AttributeDelta>();
        for (var attr : attributes) {
            if (spec.path("memberships").has(attr.getName())) {
                var delta = AttributeDeltaBuilder.build(attr.getName(), attr.getValue() == null ? List.of() : attr.getValue());
                desired(delta, required(spec.get("memberships").get(attr.getName()), "targetType"), Set.of());
                deferred.add(delta);
            } else {
                encode(body, attr, true);
            }
        }
        var result = mutate(body, null, null);
        try {
            apply(joins(result.getUid().getUidValue(), deferred), false);
        } catch (RuntimeException e) {
            throw new PartialOperationException("Object created, membership assignment failed", e);
        }
        return result;
    }

    private List<Runnable> joins(String uid, Collection<AttributeDelta> changes) {
        var writes = new ArrayList<Runnable>();
        for (var change : changes) {
            var relationships = new Memberships(context, schema, Map.of());
            relationships.plan(spec.path("memberships").get(change.getName()), uid, change, writes, true);
        }
        return writes;
    }

    public Set<AttributeDelta> update(Uid uid, Set<AttributeDelta> changes, OperationOptions options) {
        var body = JSON.createObjectNode();
        var deferred = new ArrayList<AttributeDelta>();
        for (var delta : changes) {
            if (spec.path("memberships").has(delta.getName())) {
                desired(delta, required(spec.get("memberships").get(delta.getName()), "targetType"), Set.of());
                deferred.add(delta);
            } else {
                if (delta.getValuesToReplace() == null) throw new InvalidAttributeValueException("Expected replacement");
                encode(body, AttributeBuilder.build(delta.getName(), delta.getValuesToReplace()), false);
            }
        }
        var writes = joins(uid.getUidValue(), deferred);
        if (!body.isEmpty()) mutate(body, uid.getUidValue(), null);
        apply(writes, !body.isEmpty());
        return Set.of();
    }
}
