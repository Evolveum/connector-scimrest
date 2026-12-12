/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.scimrest.impl.rest.mapping;

import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper.OperationKind;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.common.exceptions.*;
import org.identityconnectors.framework.common.objects.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URLDecoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Application-level result codes, keyed responses, form projections and named actions. */
public final class MappedRest extends MappingSupport {
    public MappedRest(RestConnectorContext context, RestObjectClassDefinition schema, Map<String, ?> declaration) {
        super(context, schema, declaration);
    }

    private static boolean contains(JsonNode values, JsonNode expected) {
        for (var candidate : values) {
            if (candidate.equals(expected)) return true;
        }
        return false;
    }

    static JsonNode validate(HttpResponse<?> response, JsonNode mapping) {
        int http = response.statusCode();
        if (http == 401) throw new InvalidCredentialException("Authentication rejected");
        if (http == 403) throw new PermissionDeniedException("Operation forbidden");
        var root = body(response);
        var code = root.at(required(mapping, "codePointer"));
        boolean hasStatus = mapping.path("statusPointer").isString();
        var status = hasStatus ? root.at(required(mapping, "statusPointer")) : null;
        if (code.isIntegralNumber() && code.canConvertToInt()) {
            if (http >= 200 && http < 300 && contains(mapping.path("successCodes"), code)
                    && (!hasStatus || status.equals(mapping.path("successStatus")))) return root;
            if (!hasStatus || status.equals(mapping.path("failureStatus"))) {
                for (var error : mapping.path("errors").properties()) {
                    if (contains(error.getValue(), code)) {
                        throw switch (error.getKey()) {
                            case "unknownUid" -> new UnknownUidException("Object does not exist");
                            case "alreadyExists" -> new AlreadyExistsException("Object already exists");
                            case "invalidCredential" -> new InvalidCredentialException("Authentication rejected");
                            case "permissionDenied" -> new PermissionDeniedException("Operation forbidden");
                            case "invalidAttributeValue" -> new InvalidAttributeValueException("Attribute value rejected");
                            default -> new ConfigurationException("Unknown application error mapping");
                        };
                    }
                }
            }
        }
        if (http == 404) throw new UnknownUidException("Object does not exist");
        throw new ConnectorException("Invalid application response for HTTP " + http);
    }

    public static List<ObjectNode> extract(HttpResponse<?> response, Map<String, ?> declaration) {
        JsonNode mapping = JSON.valueToTree(declaration);
        var data = validate(response, mapping).at(mapping.path("pointer").asString(""));
        var rows = new ArrayList<ObjectNode>();
        if (mapping.path("single").asBoolean(false)) {
            if (!(data instanceof ObjectNode object)) throw new ConnectorException("Expected an object");
            var row = object.deepCopy();
            if (mapping.path("identityFromRequest").asBoolean(false)) {
                String path = response.request().uri().getRawPath();
                String uid = URLDecoder.decode(path.substring(path.lastIndexOf('/') + 1).replace("+", "%2B"), StandardCharsets.UTF_8);
                identity(row, required(mapping, "uidPointer"), uid);
                identity(row, required(mapping, "namePointer"), uid);
            }
            return List.of(row);
        }
        String shape = mapping.path("shape").asString("objects");
        if ("objectMap".equals(shape)) {
            if (!data.isObject()) throw new ConnectorException("Expected an identifier-keyed object");
            for (var entry : data.properties()) {
                if (!(entry.getValue() instanceof ObjectNode object)) throw new ConnectorException("Expected an object per identifier");
                var row = object.deepCopy();
                identity(row, required(mapping, "uidPointer"), entry.getKey());
                rows.add(row);
            }
            return rows;
        }
        if (!data.isArray()) throw new ConnectorException("Expected a result array");
        for (var item : data) {
            if ("identifiers".equals(shape)) {
                if (!item.isString()) throw new ConnectorException("Expected a string identifier");
                var row = JSON.createObjectNode();
                identity(row, required(mapping, "uidPointer"), item.asString());
                identity(row, required(mapping, "namePointer"), item.asString());
                rows.add(row);
            } else if (item instanceof ObjectNode object) {
                rows.add(object);
            } else {
                throw new ConnectorException("Expected an array of objects");
            }
        }
        return rows;
    }

    private static void identity(ObjectNode row, String pointer, String uid) {
        var existing = row.at(pointer);
        if (uid.isBlank() || !existing.isMissingNode() && (!existing.isString() || !uid.equals(existing.asString()))) {
            throw new ConnectorException("Empty or conflicting response identity");
        }
        if (existing.isMissingNode()) put(row, pointer, JSON.valueToTree(uid));
    }

    private String scalar(String key, List<?> values) {
        Object value = one(values);
        if (contains(spec.path("passwordFields"), JSON.valueToTree(key))) {
            if (value instanceof GuardedString password) {
                String[] result = new String[1];
                password.access(chars -> result[0] = new String(chars));
                return result[0];
            }
        } else if (value instanceof String text) {
            return text;
        }
        throw new InvalidAttributeValueException("Unexpected form attribute type");
    }

    private void write(JsonNode endpoint, String uid, Map<String, String> fields, OperationKind kind) {
        var request = request(endpoint, uid);
        if (!fields.isEmpty()) {
            request.header("Content-Type", "application/x-www-form-urlencoded");
            fields.forEach(request::formParam);
        }
        validate(send(request, kind), endpoint.path("response"));
    }

    public ConnectorObject create(Set<Attribute> attributes, OperationOptions options) {
        var form = new TreeMap<String, String>();
        for (var attr : attributes) {
            if (!spec.path("fields").has(attr.getName())) {
                throw new InvalidAttributeValueException("Unsupported mapped create attribute " + attr.getName());
            }
            form.put(required(spec.path("fields"), attr.getName()), scalar(attr.getName(), attr.getValue()));
        }
        String id = form.get(required(spec.path("fields"), required(spec, "identity")));
        if (id == null || id.isBlank()) throw new InvalidAttributeValueException("A name is required");
        write(spec, null, form, OperationKind.CREATE);
        return schema.newObjectBuilder().setUid(id).setName(id).build();
    }

    public void delete(Uid uid, OperationOptions options) {
        write(spec, uid.getUidValue(), Map.of(), OperationKind.DELETE);
    }

    public Set<AttributeDelta> update(Uid identifier, Set<AttributeDelta> changes, OperationOptions options) {
        String uid = identifier.getUidValue();
        var fields = new TreeMap<String, String>();
        var actions = new ArrayList<Runnable>();
        var relationships = new ArrayList<AttributeDelta>();
        for (var delta : changes) {
            String name = delta.getName();
            if (spec.path("memberships").has(name)) {
                desired(delta, required(spec.path("memberships").get(name), "targetType"), Set.of());
                relationships.add(delta);
            } else if (spec.path("fields").has(name)) {
                fields.put(required(spec.get("fields"), name), scalar(name, delta.getValuesToReplace()));
            } else {
                JsonNode value = JSON.valueToTree(one(delta.getValuesToReplace()));
                var action = spec.path("actions").valueStream()
                        .filter(a -> name.equals(a.path("attribute").asString()) && value.equals(a.path("value")))
                        .findFirst().orElseThrow(() -> new InvalidAttributeValueException("Unsupported action"));
                actions.add(() -> write(action, uid, Map.of(), OperationKind.UPDATE));
            }
        }
        var writes = new ArrayList<Runnable>();
        if ("keyValue".equals(spec.path("mode").asString())) {
            fields.forEach((key, value) -> writes.add(() -> write(spec, uid,
                    Map.of(required(spec, "keyParameter"), key, required(spec, "valueParameter"), value), OperationKind.UPDATE)));
        } else if (!fields.isEmpty()) {
            writes.add(() -> write(spec, uid, fields, OperationKind.UPDATE));
        }
        writes.addAll(actions);
        if (!relationships.isEmpty()) {
            var read = spec.path("membershipRead");
            var source = validate(send(request(read, uid), OperationKind.GET), read.path("response"))
                    .at(read.path("pointer").asString(""));
            for (var delta : relationships) {
                var mapping = spec.path("memberships").get(delta.getName());
                var current = identifiers(source.at(required(mapping, "pointer")));
                var desired = desired(delta, required(mapping, "targetType"), current);
                for (String op : List.of("remove", "add")) {
                    boolean add = op.equals("add");
                    var route = mapping.path(op);
                    for (String target : add ? desired : current) {
                        if ((add ? current : desired).contains(target)) continue;
                        String parameter = required(route, "parameter");
                        if ("query".equals(route.path("parameterLocation").asString())) {
                            writes.add(() -> validate(send(request(route, uid).queryParameter(parameter, target),
                                    OperationKind.UPDATE), route.path("response")));
                        } else {
                            writes.add(() -> write(route, uid, Map.of(parameter, target), OperationKind.UPDATE));
                        }
                    }
                }
            }
        }
        apply(writes, false);
        return Set.of();
    }
}
