/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.scimrest.impl.rest.mapping;

import com.evolveum.polygon.conndev.spi.PartialOperationException;
import com.evolveum.polygon.conndev.spi.UncertainOperationException;
import com.evolveum.polygon.scimrest.groovy.api.HttpMethod;
import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper.OperationKind;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import org.identityconnectors.framework.common.exceptions.*;
import org.identityconnectors.framework.common.objects.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;

/** Reconcile direct memberships and join records against a complete paged snapshot. */
public final class Memberships extends MappingSupport {
    public Memberships(RestConnectorContext context, RestObjectClassDefinition schema, Map<String, ?> declaration) {
        super(context, schema, declaration);
    }

    public Set<AttributeDelta> direct(Uid identifier, Set<AttributeDelta> changes, OperationOptions options) {
        for (var delta : changes) {
            if (!spec.has(delta.getName())) throw new InvalidAttributeValueException("Unknown relationship");
            desired(delta, required(spec.get(delta.getName()), "targetType"), Set.of());
        }
        var writes = new ArrayList<Runnable>();
        for (var delta : changes) plan(spec.get(delta.getName()), identifier.getUidValue(), delta, writes, false);
        apply(writes, false);
        return Set.of();
    }

    private static String identifier(JsonNode value) {
        if (!(value.isString() || value.isIntegralNumber()) || value.asString().isBlank()) {
            throw new ConnectorException("Invalid relationship identifier");
        }
        return value.asString();
    }

    private Map<String, List<String>> read(JsonNode mapping, String uid, boolean join) {
        var lookup = mapping.path("lookup");
        var paging = lookup.path("paging");
        int size = paging.path("pageSize").asInt(0);
        int limit = lookup.path("maxPages").asInt(1000);
        boolean untilEmpty = lookup.path("completeAfterEmptyPage").asBoolean(false);
        boolean page = "page".equals(paging.path("strategy").asString());
        int position = page ? 1 : 0;
        var current = new TreeMap<String, List<String>>();
        var seen = new HashSet<String>();
        for (int count = 0; count <= limit; count++) {
            var req = request(lookup, uid);
            for (var param : lookup.path("query").properties()) {
                var template = param.getValue().asString();
                if (template.contains("{uid}") && !"{uid}".equals(template) && !uid.matches("[A-Za-z0-9_.-]+")) {
                    throw new InvalidAttributeValueException("Unsupported lookup identifier");
                }
                req.queryParameter(param.getKey(), template.replace("{uid}", uid));
            }
            if (size > 0) {
                req.queryParameter(required(paging, "sizeParameter"), size);
                req.queryParameter(required(paging, "positionParameter"), position);
            }
            var records = body(execute(req, OperationKind.GET, 200)).at(lookup.path("responsePointer").asString(""));
            if (!records.isArray() || size > 0 && !untilEmpty && records.size() > size) {
                throw new ConnectorException("Expected a complete relationship page");
            }
            if (records.isEmpty()) return current;
            if (count == limit) break;
            for (var row : records) {
                if (lookup.has("sourcePointer") && !uid.equals(identifier(row.at(required(lookup, "sourcePointer"))))) continue;
                if (join && !uid.equals(identifier(row.path(required(mapping, "sourceField"))))) {
                    throw new ConnectorException("Join row belongs to another object");
                }
                String id = identifier(join ? row.path(required(mapping, "idField")) : row.at(required(lookup, "valuePointer")));
                if (!seen.add(id)) {
                    if (untilEmpty) continue;
                    throw new ConnectorException("Duplicate relationship identifier");
                }
                String target = join ? identifier(row.path(required(mapping, "targetField"))) : id;
                current.computeIfAbsent(target, key -> new ArrayList<>()).add(id);
            }
            if (size == 0 || !untilEmpty && records.size() < size) return current;
            position += page ? 1 : records.size();
        }
        throw new ConnectorException("Incomplete relationship lookup at page limit");
    }

    void plan(JsonNode mapping, String uid, AttributeDelta delta, List<Runnable> writes, boolean join) {
        var current = read(mapping, uid, join);
        var desired = desired(delta, required(mapping, "targetType"), current.keySet());
        var changes = new ArrayList<Mutation>();
        for (var entry : current.entrySet()) {
            if (desired.contains(entry.getKey())) continue;
            if (join) {
                for (String id : entry.getValue()) {
                    changes.add(new Mutation("DELETE", required(mapping.path("lookup"), "path") + "/" + segment(id), null));
                }
            } else {
                writes.add(direct(mapping.get("remove"), uid, entry.getKey(), OperationKind.DELETE));
            }
        }
        for (String target : desired) {
            if (current.containsKey(target)) continue;
            if (join) {
                var payload = JSON.createObjectNode().put(required(mapping, "sourceField"), uid)
                        .put(required(mapping, "targetField"), target);
                changes.add(new Mutation("POST", required(mapping.path("lookup"), "path"), payload));
            } else {
                writes.add(direct(mapping.get("add"), uid, target, OperationKind.CREATE));
            }
        }
        if (mapping.path("batch").isObject()) {
            var batch = mapping.get("batch");
            int max = batch.path("maxRequests").asInt(0);
            if (max < 1) throw new ConfigurationException("Expected a positive batch size");
            for (int start = 0; start < changes.size(); start += max) {
                var chunk = changes.subList(start, Math.min(start + max, changes.size()));
                writes.add(() -> batch(batch, chunk));
            }
        } else {
            for (var item : changes) {
                var request = context.rest().newRequest().apiEndpoint(item.path.replaceFirst("^/", ""))
                        .httpMethod(HttpMethod.valueOf(item.method));
                if (item.body != null) json(request, item.body);
                writes.add(() -> execute(request, item.kind(), 0));
            }
        }
    }

    private Runnable direct(JsonNode endpoint, String uid, String target, OperationKind kind) {
        var request = request(endpoint, uid);
        var key = required(endpoint, "parameter");
        if ("json".equals(endpoint.path("parameterLocation").asString())) {
            json(request, JSON.createObjectNode().put(key, target));
        } else {
            request.queryParameter(key, target);
        }
        return () -> execute(request, kind, endpoint.path("successStatus").asInt(0));
    }

    private record Mutation(String method, String path, ObjectNode body) {
        OperationKind kind() {
            return "POST".equals(method) ? OperationKind.CREATE : OperationKind.DELETE;
        }
    }

    private void batch(JsonNode config, List<Mutation> changes) {
        var input = config.path("request");
        var output = config.path("response");
        String correlation = UUID.randomUUID().toString();
        var body = JSON.createObjectNode();
        var requests = body.putArray(required(input, "items"));
        var expected = new HashMap<String, Mutation>();
        for (var item : changes) {
            String id = Integer.toString(expected.size());
            expected.put(id, item);
            var row = requests.addObject().put(required(input, "id"), id)
                    .put(required(input, "method"), item.method)
                    .put(required(input, "url"), "/" + item.path.replaceFirst("^/", ""));
            if (input.has("headers")) {
                var headers = row.putArray(required(input, "headers"));
                for (String name : List.of("Content-Type", "Accept")) headers.addObject().put("name", name).put("value", "application/json");
            }
            if (item.body != null) {
                if ("base64".equals(config.path("bodyEncoding").asString())) {
                    row.put(required(input, "body"), Base64.getEncoder().encodeToString(JSON.writeValueAsBytes(item.body)));
                } else {
                    row.set(required(input, "body"), item.body);
                }
            }
        }
        if (output.has("correlation")) body.put(required(output, "correlation"), correlation);
        var response = send(json(request(config, null).httpMethod(HttpMethod.POST), body), OperationKind.UPDATE);
        int status = response.statusCode();
        if (status >= 500) throw new UncertainOperationException("Batch outcome unknown, reconcile before retrying");
        if (status < 200 || status >= 300) throw HttpStatusMapper.map(status, OperationKind.UPDATE, "batch", null, null);
        RuntimeException failure = null;
        int completed = 0;
        boolean uncertain = false;
        try {
            var root = body(response);
            var rows = root.path(required(output, "items"));
            if (!rows.isArray() || output.has("correlation") && !correlation.equals(root.path(required(output, "correlation")).asString())) {
                throw new ConnectorException("Incorrect batch response");
            }
            for (var field : output.path("empty")) {
                var value = root.path(field.asString());
                if (!value.isArray() || !value.isEmpty()) throw new ConnectorException("Batch contains unprocessed items");
            }
            for (var row : rows) {
                var id = row.path(required(output, "id"));
                var code = row.path(required(output, "status"));
                var item = expected.remove(id.asString());
                if (item == null || !id.isString() || !code.isIntegralNumber() || !code.canConvertToInt()
                        || code.asInt() < 100 || code.asInt() > 599) throw new ConnectorException("Invalid batch item");
                if (code.asInt() >= 200 && code.asInt() < 300) {
                    completed++;
                } else {
                    uncertain |= code.asInt() >= 500 || code.asInt() < 200;
                    if (failure == null) failure = HttpStatusMapper.map(code.asInt(), item.kind(), "batch item", null, null);
                }
            }
            if (!expected.isEmpty()) throw new ConnectorException("Incomplete batch");
        } catch (RuntimeException e) {
            throw new UncertainOperationException("Invalid batch response, reconcile before retrying", e);
        }
        if (failure != null) {
            if (completed > 0) throw new PartialOperationException("Batch partly applied, reconcile before retrying", failure);
            if (uncertain) throw new UncertainOperationException("Batch outcome unknown, reconcile before retrying", failure);
            throw failure;
        }
    }
}
