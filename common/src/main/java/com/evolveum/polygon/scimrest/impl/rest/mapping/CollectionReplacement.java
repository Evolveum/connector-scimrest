/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.scimrest.impl.rest.mapping;

import com.evolveum.polygon.conndev.spi.ObjectCreateOperation;
import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper.OperationKind;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import org.identityconnectors.framework.common.exceptions.*;
import org.identityconnectors.framework.common.objects.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;

/** Read, reconcile and replace an entire collection. Serialize competing replacements on this handler. */
public final class CollectionReplacement extends MappingSupport {
    public CollectionReplacement(RestConnectorContext context, RestObjectClassDefinition schema, Map<String, ?> declaration) {
        super(context, schema, declaration);
        required(spec, "attribute");
        required(spec, "targetType");
        required(spec.path("read"), "collection");
        required(spec.path("write"), "collection");
    }

    /** Apply the collection minimum on the source field used by the native create operation. */
    public ObjectCreateOperation guardCreate(ObjectCreateOperation create) {
        int minimum = spec.path("minItems").asInt(0);
        if (!spec.path("create").isObject() || minimum == 0) return create;
        if (create == null) throw new ConfigurationException("Collection initialization requires a create operation");
        var field = schema.requireAttribute(required(spec.get("create"), "attribute"), "for initial collection").connId();
        return (attributes, options) -> {
            var value = AttributeUtil.find(field.getName(), attributes);
            if ((field.isRequired() || value != null)
                    && (value == null || value.getValue() == null || value.getValue().size() < minimum)) {
                throw new InvalidAttributeValueException("Too few initial values for " + field.getName());
            }
            return create.create(attributes, options);
        };
    }

    private ObjectNode read(String id) {
        var read = spec.path("read");
        var selected = body(execute(request(read, id), OperationKind.GET, 200)).at(read.path("pointer").asString(""));
        if (read.has("match")) {
            if (!selected.isArray()) throw new ConnectorException("Expected a collection response");
            var matches = selected.valueStream().filter(row -> row.isObject()
                    && read.get("match").properties().stream().allMatch(entry -> row.path(entry.getKey()).equals(
                    "{id}".equals(entry.getValue().asString()) ? JSON.valueToTree(id) : entry.getValue()))).toList();
            if (matches.isEmpty()) throw new UnknownUidException("Account does not exist");
            if (matches.size() != 1) throw new ConnectorException("Ambiguous account identifier");
            selected = matches.getFirst();
        }
        if (!(selected instanceof ObjectNode account)) throw new ConnectorException("Expected an account");
        if (read.has("readOnlyField") && account.path(required(read, "readOnlyField")).asBoolean(false)) {
            throw new PermissionDeniedException("Account is read-only");
        }
        for (var field : read.path("requiredStrings")) {
            if (!account.path(field.asString()).isString()) throw new ConnectorException("Incomplete account");
        }
        return account;
    }

    private static void validateId(String value) {
        if (value.indexOf('/') >= 0 || value.indexOf('\\') >= 0 || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new InvalidAttributeValueException("Expected a single resource identifier");
        }
        segment(value);
    }

    private void check(String target) {
        validateId(target);
        for (var blocked : spec.path("forbiddenTargets")) {
            if (target.equals(blocked.asString())) throw new InvalidAttributeValueException("Target cannot be assigned");
        }
        if (spec.has("validateAdded")) {
            var validation = spec.get("validateAdded");
            try {
                var response = execute(request(validation, target), OperationKind.GET, 200);
                if (!target.equals(body(response).at(required(validation, "identityPointer")).asString(null))) {
                    throw new InvalidAttributeValueException("Noncanonical target");
                }
            } catch (UnknownUidException e) {
                throw new InvalidAttributeValueException("Unknown target", e);
            }
        }
    }

    public synchronized Set<AttributeDelta> update(Uid uid, Set<AttributeDelta> changes, OperationOptions options) {
        if (changes.size() != 1 || !changes.iterator().next().getName().equals(required(spec, "attribute"))) {
            throw new InvalidAttributeValueException("Only the configured collection can be updated");
        }
        var delta = changes.iterator().next();
        var id = uid.getUidValue();
        validateId(id);
        if ("lowercase".equals(spec.path("canonicalId").asString()) && !id.equals(id.toLowerCase(Locale.ROOT))) {
            throw new InvalidAttributeValueException("Use a lowercase identifier");
        }
        String type = required(spec, "targetType");
        desired(delta, type, Set.of());
        var account = read(id);
        var before = identifiers(account.path(required(spec.get("read"), "collection")));
        var after = desired(delta, type, before);
        if (after.size() < spec.path("minItems").asInt(0)) throw new InvalidAttributeValueException("Too few values");
        if (before.equals(after)) return Set.of();
        after.stream().filter(target -> !before.contains(target)).forEach(this::check);
        var write = spec.get("write");
        var payload = write.path("preserveObject").asBoolean(false) ? account.deepCopy() : JSON.createObjectNode();
        payload.set(required(write, "collection"), JSON.valueToTree(after));
        var request = json(request(write, id), payload);
        var response = send(request, OperationKind.UPDATE);
        int status = response.statusCode();
        if (status < 200 || status >= 300 || write.has("statuses")
                && write.get("statuses").valueStream().noneMatch(n -> n.asInt() == status)) {
            throw HttpStatusMapper.map(status, OperationKind.UPDATE, request.getApiEndpoint(), id, null);
        }
        return Set.of();
    }
}
