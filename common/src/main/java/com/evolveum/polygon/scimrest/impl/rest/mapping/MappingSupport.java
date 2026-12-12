/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.scimrest.impl.rest.mapping;

import com.evolveum.polygon.conndev.spi.PartialOperationException;
import com.evolveum.polygon.conndev.spi.UncertainOperationException;
import com.evolveum.polygon.scimrest.api.HttpRequestSpecification;
import com.evolveum.polygon.scimrest.groovy.api.HttpMethod;
import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;
import com.evolveum.polygon.scimrest.impl.rest.HttpExceptionMapper;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper.OperationKind;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import org.identityconnectors.framework.common.exceptions.*;
import org.identityconnectors.framework.common.objects.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Shared transport and JSON projection for declarative operations. All request state is local to one invocation. */
abstract class MappingSupport {
    static final JsonMapper JSON = JsonMapper.builder().build();
    final RestConnectorContext context;
    final RestObjectClassDefinition schema;
    final JsonNode spec;

    MappingSupport(RestConnectorContext context, RestObjectClassDefinition schema, Map<String, ?> declaration) {
        this.context = context;
        this.schema = schema;
        this.spec = JSON.valueToTree(declaration);
    }

    static String required(JsonNode node, String key) {
        var value = node.path(key);
        if (!value.isString() || value.asString().isBlank()) {
            throw new ConfigurationException("Expected a nonblank value for " + key);
        }
        return value.asString();
    }

    static String segment(String value) {
        if (value == null || value.isBlank() || ".".equals(value) || "..".equals(value)) {
            throw new InvalidAttributeValueException("Invalid path identifier");
        }
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    HttpRequestSpecification request(JsonNode endpoint, String uid) {
        String path = required(endpoint, "path");
        if (uid != null && path.contains("{")) {
            path = path.replace("{id}", segment(uid)).replace("{uid}", segment(uid));
        }
        for (var parameter : endpoint.path("pathParameters").properties()) {
            String key = parameter.getValue().asString();
            var config = context.configuration();
            try {
                var value = config.getClass().getMethod("get" + Character.toUpperCase(key.charAt(0)) + key.substring(1)).invoke(config);
                if (!(value instanceof String text)) {
                    throw new ConfigurationException("Expected a path parameter " + key);
                }
                path = path.replace("{" + parameter.getKey() + "}", segment(text));
            } catch (ReflectiveOperationException e) {
                throw new ConfigurationException("Unknown path parameter " + key, e);
            }
        }
        if (path.contains("{") || path.contains("}")) {
            throw new ConfigurationException("Unresolved path parameter");
        }
        var result = context.rest().newRequest().apiEndpoint(path.replaceFirst("^/", ""))
                .httpMethod(HttpMethod.valueOf(endpoint.path("method").asString("GET")));
        endpoint.path("headers").properties().forEach(e -> result.header(e.getKey(), e.getValue().asString()));
        endpoint.path("query").properties().forEach(e -> result.queryParameter(e.getKey(),
                "{id}".equals(e.getValue().asString()) ? uid : e.getValue().asString()));
        if (uid != null && endpoint.has("uidQueryParameter")) {
            result.queryParameter(required(endpoint, "uidQueryParameter"), uid);
        }
        return result;
    }

    static HttpRequestSpecification json(HttpRequestSpecification req, JsonNode body) {
        return req.header("Content-Type", "application/json").body(JSON.writeValueAsBytes(body));
    }

    HttpResponse<?> send(HttpRequestSpecification req, OperationKind kind) {
        try {
            return context.rest().executeRequest(req, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (kind != OperationKind.GET) throw new UncertainOperationException("Write interrupted, reconcile before retrying", e);
            throw HttpExceptionMapper.map(e, req.getApiEndpoint());
        } catch (IOException e) {
            if (kind != OperationKind.GET) throw new UncertainOperationException("Write outcome unknown, reconcile before retrying", e);
            throw HttpExceptionMapper.map(e, req.getApiEndpoint());
        }
    }

    HttpResponse<?> execute(HttpRequestSpecification request, OperationKind kind, int expected) {
        var response = send(request, kind);
        var status = response.statusCode();
        if (expected > 0 ? status != expected : status < 200 || status >= 300) {
            throw HttpStatusMapper.map(status, kind, request.getApiEndpoint(), null, null);
        }
        return response;
    }

    static JsonNode body(HttpResponse<?> response) {
        if (response.body() instanceof JsonNode node) return node;
        if (response.body() instanceof byte[] bytes && bytes.length > 0) {
            try {
                return JSON.readTree(bytes);
            } catch (tools.jackson.core.JacksonException e) {
                if (response.statusCode() < 300) throw new ConnectorException("Invalid JSON response", e);
            }
        }
        return JSON.nullNode();
    }

    static void put(ObjectNode root, String pointer, JsonNode value) {
        if (!pointer.startsWith("/")) throw new ConfigurationException("Expected a JSON pointer");
        var parts = pointer.substring(1).split("/", -1);
        for (int i = 0; i < parts.length; i++) {
            var key = parts[i].replace("~1", "/").replace("~0", "~");
            if (i == parts.length - 1) {
                if (root.has(key)) throw new ConfigurationException("Overlapping JSON fields");
                root.set(key, value);
            } else if (!root.has(key)) {
                root = root.putObject(key);
            } else if (root.get(key) instanceof ObjectNode child) {
                root = child;
            } else {
                throw new ConfigurationException("Invalid JSON path");
            }
        }
    }

    static void apply(List<Runnable> writes, boolean alreadyApplied) {
        for (var write : writes) {
            try {
                write.run();
                alreadyApplied = true;
            } catch (RuntimeException failure) {
                if (alreadyApplied) throw new PartialOperationException("Some operations succeeded, reconcile before retrying", failure);
                throw failure;
            }
        }
    }

    static Object one(List<?> values) {
        if (values == null || values.size() != 1) throw new InvalidAttributeValueException("Expected one value");
        return values.getFirst();
    }

    static String reference(Object value, String type) {
        if (value instanceof ConnectorObjectReference ref && ref.getValue() != null
                && new ObjectClass(type).equals(ref.getValue().getObjectClass())) {
            var uid = AttributeUtil.getUidAttribute(ref.getValue().getAttributes());
            if (uid != null && !uid.getUidValue().isBlank()) return uid.getUidValue();
        }
        throw new InvalidAttributeValueException("Expected a UID reference to " + type);
    }

    static Set<String> desired(AttributeDelta delta, String targetType, Collection<String> current) {
        if (delta.getValuesToReplace() != null && (delta.getValuesToAdd() != null && !delta.getValuesToAdd().isEmpty()
                || delta.getValuesToRemove() != null && !delta.getValuesToRemove().isEmpty())) {
            throw new InvalidAttributeValueException("Incompatible reference changes");
        }
        var result = new TreeSet<>(current);
        if (delta.getValuesToReplace() != null) {
            result.clear();
            delta.getValuesToReplace().forEach(v -> result.add(reference(v, targetType)));
        }
        var removed = new HashSet<String>();
        if (delta.getValuesToRemove() != null) {
            for (var value : delta.getValuesToRemove()) {
                String id = reference(value, targetType);
                removed.add(id);
                result.remove(id);
            }
        }
        if (delta.getValuesToAdd() != null) {
            for (var value : delta.getValuesToAdd()) {
                String id = reference(value, targetType);
                if (removed.contains(id)) throw new InvalidAttributeValueException("A reference cannot be added and removed");
                result.add(id);
            }
        }
        return result;
    }

    static Set<String> identifiers(JsonNode array) {
        var values = new TreeSet<String>();
        if (!array.isArray()) throw new ConnectorException("Expected a complete array of identifiers");
        for (var value : array) {
            if (!value.isString() || value.asString().isBlank()) throw new ConnectorException("Invalid identifier");
            values.add(value.asString());
        }
        return values;
    }
}
