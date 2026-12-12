/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.scimrest.impl.rest.mapping;

import com.evolveum.polygon.conndev.api.ContextLookup;
import com.evolveum.polygon.conndev.spi.UncertainOperationException;
import com.evolveum.polygon.scimrest.api.HttpRequestSpecification;
import com.evolveum.polygon.scimrest.groovy.api.HttpMethod;
import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper.OperationKind;
import com.evolveum.polygon.scimrest.impl.rest.SearchWindow;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import org.identityconnectors.framework.common.exceptions.*;
import org.identityconnectors.framework.common.objects.*;
import org.identityconnectors.framework.common.objects.filter.EqualsFilter;
import org.identityconnectors.framework.common.objects.filter.Filter;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.util.*;
import java.util.function.Predicate;

/** A numbered child collection scoped by a numbered parent. UIDs have the form parent:child. */
public final class ScopedResource extends MappingSupport {
    private final JsonNode parent;
    private final JsonNode member;
    private final JsonNode write;

    public ScopedResource(RestConnectorContext context, RestObjectClassDefinition schema, Map<String, ?> declaration) {
        super(context, schema, declaration);
        parent = spec.path("parent");
        member = spec.path("member");
        write = spec.path("write");
        if (!required(spec, "collectionPath").contains("{parent}")) throw new ConfigurationException("Expected a parent placeholder");
        for (var binding : List.of(parent, member, write)) {
            required(binding, "attribute");
            required(binding, "pointer");
        }
    }

    private static String number(String value) {
        if (value == null || !value.matches("[1-9][0-9]*")) {
            throw new InvalidAttributeValueException("Expected a positive numeric identifier");
        }
        return value;
    }

    private static String number(JsonNode node) {
        return number(node.asString(null));
    }

    static String[] identity(String uid) {
        var parts = uid.split(":", -1);
        if (parts.length != 2) throw new InvalidAttributeValueException("Expected a scoped identifier");
        return new String[]{number(parts[0]), number(parts[1])};
    }

    private int bounded(Object value) {
        if (!(value instanceof Integer n) || n < write.path("minimum").asInt() || n > write.path("maximum").asInt()) {
            throw new InvalidAttributeValueException("Expected an integer within the configured range");
        }
        return n;
    }

    private String collection(String key) {
        return required(spec, "collectionPath").replace("{parent}", key);
    }

    private HttpRequestSpecification endpoint(String path) {
        return context.rest().newRequest().apiEndpoint(path.replaceFirst("^/", ""));
    }

    private static ConnectorObjectReference ref(JsonNode binding, String uid) {
        return new ConnectorObjectReference(new ConnectorObjectIdentification(
                new ObjectClass(required(binding, "objectType")), Set.of(new Uid(uid))));
    }

    private JsonNode target(JsonNode binding, String id) {
        String path = required(binding, "readPath").replace("{uid}", id);
        var row = body(execute(endpoint(path), OperationKind.GET, 200));
        if (!id.equals(number(row.at(required(binding, "idPointer"))))) throw new ConnectorException("Mismatched reference identity");
        return row;
    }

    private ConnectorObject object(String key, JsonNode row) {
        if (!row.isObject()) throw new ConnectorException("Expected a scoped object");
        if (spec.has("rowKind")) {
            var kind = spec.get("rowKind");
            var value = row.at(required(kind, "pointer"));
            if (!value.equals(kind.get("value")) && !((value.isMissingNode() || value.isNull())
                    && kind.path("allowMissing").asBoolean(false))) return null;
        }
        if (!key.equals(number(row.at(required(parent, "pointer"))))) throw new ConnectorException("Incorrect parent");
        String name = spec.path("namePointers").valueStream().map(n -> row.at(n.asString()))
                .filter(n -> n.isString() && !n.asString().isBlank()).findFirst()
                .orElseThrow(() -> new ConnectorException("Missing scoped resource name")).asString();
        var value = row.at(required(write, "pointer"));
        if (!value.isIntegralNumber() || !value.canConvertToInt()) throw new ConnectorException("Missing integer field");
        var builder = schema.newObjectBuilder().setUid(key + ":" + number(row.at(required(spec, "idPointer")))).setName(name);
        builder.addAttribute(required(write, "attribute"), value.asInt());
        builder.addAttribute(required(parent, "attribute"), ref(parent, key));
        var target = row.at(required(member, "pointer"));
        if (!target.isMissingNode() && !target.isNull()) builder.addAttribute(required(member, "attribute"), ref(member, number(target)));
        return builder.build();
    }

    private ConnectorObject read(String[] id) {
        var row = body(execute(endpoint(collection(id[0]) + "/" + id[1]), OperationKind.GET, 200));
        if (!number(row.at(required(spec, "idPointer"))).equals(id[1])) throw new ConnectorException("Unexpected local identifier");
        var result = object(id[0], row);
        if (result == null) throw new UnknownUidException("Resource has an incompatible type");
        return result;
    }

    private boolean pages(String path, JsonNode paging, boolean optional, Predicate<JsonNode> visit) {
        JsonNode previous = null;
        int size = paging.path("pageSize").asInt(0);
        if (size <= 0) throw new ConfigurationException("Expected positive page size");
        for (int page = 1; page <= 10_000; page++) {
            var req = endpoint(path).queryParameter(required(paging, "positionParameter"), page)
                    .queryParameter(required(paging, "sizeParameter"), size);
            var response = send(req, OperationKind.GET);
            if (response.statusCode() == 404 && optional) return true;
            if (response.statusCode() != 200) throw HttpStatusMapper.map(response.statusCode(), OperationKind.GET, path, null, null);
            var rows = body(response);
            if (!rows.isArray() || rows.size() > size || rows.equals(previous)) throw new ConnectorException("Invalid or repeated page");
            for (var row : rows) if (!visit.test(row)) return false;
            if (rows.size() < size) return true;
            previous = rows;
        }
        throw new ConnectorException("Scoped search exceeded page limit");
    }

    public void search(ContextLookup lookup, Filter filter, ResultsHandler handler, OperationOptions options) {
        if (filter != null && !(filter instanceof EqualsFilter)) throw new InvalidAttributeValueException("Expected equality filter");
        var attr = filter instanceof EqualsFilter equals ? equals.getAttribute() : null;
        String key = null;
        String memberId = null;
        if (attr != null) {
            var value = one(attr.getValue());
            if (Uid.NAME.equals(attr.getName())) {
                ConnectorObject object;
                try {
                    object = read(identity(value.toString()));
                } catch (UnknownUidException absent) {
                    object = null;
                }
                boolean stopped = object != null && !handler.handle(object);
                SearchWindow.finish(handler, null, stopped);
                return;
            }
            if (required(parent, "attribute").equals(attr.getName())) {
                key = number(reference(value, required(parent, "objectType")));
                try {
                    target(parent, key);
                } catch (UnknownUidException absent) {
                    SearchWindow.finish(handler, null, false);
                    return;
                }
            } else if (required(member, "attribute").equals(attr.getName())) {
                memberId = number(reference(value, required(member, "objectType")));
            } else {
                throw new InvalidAttributeValueException("Unsupported scoped filter");
            }
        }
        final String expected = memberId;
        var window = new SearchWindow(options, false);
        class Visitor {
            boolean more;
            boolean parent(String id) {
                return pages(collection(id), spec.path("paging"), true, row -> {
                    var object = object(id, row);
                    if (object == null || expected != null && !expected.equals(row.at(required(member, "pointer")).asString(null))) return true;
                    if (window.complete()) {
                        more = true;
                        return false;
                    }
                    return !window.include() || handler.handle(object);
                });
            }
        }
        var visitor = new Visitor();
        boolean finished = key != null ? visitor.parent(key)
                : pages(required(parent, "listPath"), parent.path("paging"), false,
                row -> visitor.parent(number(row.at(required(parent, "idPointer")))));
        SearchWindow.finish(handler, visitor.more ? window.cookie() : null, !finished && !visitor.more);
    }

    public ConnectorObject create(Set<Attribute> attributes, OperationOptions options) {
        var fields = new HashMap<String, Object>();
        for (var attribute : attributes) fields.put(attribute.getName(), one(attribute.getValue()));
        String parentKey = required(parent, "attribute");
        String memberKey = required(member, "attribute");
        String writeKey = required(write, "attribute");
        if (fields.size() != attributes.size() || !Set.of(Name.NAME, parentKey, memberKey, writeKey).containsAll(fields.keySet())
                || !(fields.get(Name.NAME) instanceof String name) || name.isBlank()) {
            throw new InvalidAttributeValueException("Invalid scoped attributes");
        }
        int value = bounded(fields.get(writeKey));
        String key = number(reference(fields.get(parentKey), required(parent, "objectType")));
        target(parent, key);
        if (fields.containsKey(memberKey)) {
            String id = number(reference(fields.get(memberKey), required(member, "objectType")));
            if (!name.equals(target(member, id).at(required(member, "namePointer")).asString(null))) {
                throw new InvalidAttributeValueException("Member name differs from reference");
            }
        }
        var payload = JSON.createObjectNode();
        put(payload, required(spec, "namePointer"), JSON.valueToTree(name));
        put(payload, required(write, "pointer"), JSON.valueToTree(value));
        var response = execute(json(endpoint(collection(key)).httpMethod(HttpMethod.POST), payload), OperationKind.CREATE, 201);
        try {
            var local = response.headers().firstValue("Location").map(location -> {
                String path = URI.create(location).getPath().replaceFirst("/+$", "");
                return number(path.substring(path.lastIndexOf('/') + 1));
            }).orElseGet(() -> number(body(response).at(required(spec, "idPointer"))));
            return schema.newObjectBuilder().setUid(key + ":" + local).setName(name).build();
        } catch (RuntimeException e) {
            throw new UncertainOperationException("No valid local identifier after creating scoped resource", e);
        }
    }

    public Set<AttributeDelta> update(Uid uid, Set<AttributeDelta> changes, OperationOptions options) {
        if (changes.size() != 1 || !changes.iterator().next().getName().equals(required(write, "attribute"))) {
            throw new InvalidAttributeValueException("Only a single scoped value can be changed");
        }
        var delta = changes.iterator().next();
        int value = bounded(one(delta.getValuesToReplace()));
        var id = identity(uid.getUidValue());
        if (!List.of(value).equals(read(id).getAttributeByName(delta.getName()).getValue())) {
            var body = JSON.createObjectNode();
            put(body, required(write, "pointer"), JSON.valueToTree(value));
            mutate(json(endpoint(collection(id[0]) + "/" + id[1]).httpMethod(HttpMethod.PUT), body), OperationKind.UPDATE);
        }
        return Set.of();
    }

    public void delete(Uid uid, OperationOptions options) {
        var id = identity(uid.getUidValue());
        read(id);
        mutate(endpoint(collection(id[0]) + "/" + id[1]).httpMethod(HttpMethod.DELETE), OperationKind.DELETE);
    }

    private void mutate(HttpRequestSpecification req, OperationKind kind) {
        var result = execute(req, kind, 0);
        if (result.statusCode() != 200 && result.statusCode() != 204) throw new UncertainOperationException("Unexpected mutation status");
    }
}
