/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.rest;

import com.evolveum.polygon.conndev.json.JsonAttributeMapping;
import com.evolveum.polygon.scimrest.JacksonBodyHandler;
import com.evolveum.polygon.scimrest.impl.rest.mapping.MappedRest;
import com.evolveum.polygon.scimrest.groovy.api.HttpMethod;
import com.evolveum.polygon.scimrest.groovy.api.RestSearchOptions.*;
import com.evolveum.polygon.scimrest.groovy.search.RestSearchOperationHandler;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.objects.Uid;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URLDecoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Compiled endpoint policy. Only fetch-local state is allowed to change between requests. */
public record SearchResponsePlan(Continuation continuation, String offsetParameter, String sizeParameter,
                                 Binding binding, Projection projection, Readback readback, boolean numericPaging,
                                 Map<String, Object> responseMapping, List<ReferenceProjection> references) {
    public static final SearchResponsePlan DEFAULT = new SearchResponsePlan(null, null, null, null, null, null, false, null, List.of());

    boolean streamCollection() {
        return binding != null || continuation != null || projection != null && projection.selectRows() != null;
    }

    boolean empty404(HttpResponse<?> response) {
        if (binding == null || binding.emptyOn404() == null || !(response.body() instanceof byte[] bytes)) { return false; }
        try {
            var marker = JsonMapper.builder().build().readTree(bytes).at(binding.emptyOn404());
            return marker.isArray() && marker.isEmpty();
        } catch (tools.jackson.core.JacksonException ignored) {
            return false;
        }
    }

    /** Keep all rows until continuation has been computed from the raw response. */
    <B> Iterable<?> extract(HttpResponse<B> response, RestSearchOperationHandler<B, ?> spec) {
        var rows = extractRows(response, spec);
        if (references.isEmpty()) { return rows; }
        var result = new ArrayList<ObjectNode>();
        for (var item : rows) {
            if (!(item instanceof ObjectNode row)) { throw new ConnectorException("Expected an object for reference projection"); }
            var copy = row.deepCopy();
            for (var ref : references) { project(copy, ref, response); }
            result.add(copy);
        }
        return result;
    }

    private static void project(ObjectNode row, ReferenceProjection ref, HttpResponse<?> response) {
        var source = row.at(ref.path());
        if ("array".equals(ref.kind())) {
            var target = row.putArray(ref.field());
            if (source.isMissingNode() || source.isNull()) { return; }
            if (!source.isArray()) { throw new ConnectorException("Expected a reference array at " + ref.path()); }
            for (var entry : source) {
                var item = entry.get(ref.field());
                if (item == null || item.isNull()) { continue; }
                if (ref.optionalUid() != null) {
                    var uid = item.get(ref.optionalUid());
                    if (uid == null || uid.isNull() || uid.isString() && uid.asString().isBlank()) { continue; }
                }
                target.add(item);
            }
            return;
        }
        if (source.isMissingNode() || source.isNull()) { return; }
        boolean segment = "segment".equals(ref.kind());
        var values = segment ? source.deepCopy() : source;
        Iterable<JsonNode> entries = values.isArray() ? values : List.of(values);
        for (var item : entries) {
            if (!(item instanceof ObjectNode object)) { continue; }
            var value = object.get(ref.uid());
            if (value == null || !value.isString()) { continue; }
            var href = value.asString();
            if (segment) {
                object.put(ref.uid(), href.substring(href.lastIndexOf('/') + 1));
            } else if (href.startsWith("/")) {
                object.put(ref.uid(), response.request().uri().resolve(href).toString());
            }
        }
        if (segment) { row.set(ref.field(), values); }
    }

    private <B> Iterable<?> extractRows(HttpResponse<B> response, RestSearchOperationHandler<B, ?> spec) {
        if (responseMapping != null) { return MappedRest.extract(response, responseMapping); }
        String pointer = projection != null ? projection.pointer() : binding == null ? null : binding.responsePointer();
        if (pointer == null) { return spec.extractRemoteObject(response); }
        if (!(response.body() instanceof JsonNode body)) { throw new ConnectorException("Expected a JSON response"); }
        var result = body.at(pointer);
        var identity = projection == null ? null : projection.requestPathIdentity();
        if (identity == null) {
            if (!result.isArray()) { throw new ConnectorException("Expected a collection at " + pointer); }
            return result;
        }
        if (!(result instanceof ObjectNode object)) { throw new ConnectorException("Expected an object at " + pointer); }
        String path = response.request().uri().getRawPath();
        String id = URLDecoder.decode(path.substring(path.lastIndexOf('/') + 1).replace("+", "%2B"), StandardCharsets.UTF_8);
        if (id.isEmpty()) { throw new ConnectorException("Missing request identity"); }
        return List.of(object.deepCopy().put(identity.field(), "lowercase".equals(identity.casing()) ? id.toLowerCase(Locale.ROOT) : id));
    }

    public boolean accepts(Object row) {
        if (projection == null || projection.selectRows() == null) { return true; }
        var select = projection.selectRows();
        if (!(row instanceof ObjectNode object)) { throw new ConnectorException("Expected a projected object"); }
        var field = object.at(select.pointer());
        return !field.isMissingNode() && !field.isNull() && select.equals().equals(field.asText());
    }

    /** Resolve authoritative fields before converting the wire row, even when it contains stale values. */
    ObjectNode refresh(RestContext context, RestObjectClassDefinition schema, ObjectNode row) {
        if (readback == null) { return row; }
        var id = schema.attributeFromConnIdName(Uid.NAME);
        var mapping = id == null ? null : id.mapping(JsonAttributeMapping.class);
        var key = mapping == null ? null : mapping.attributeFromObject(row);
        if (key == null || key.isNull() || key.asText().isBlank()) {
            throw new ConnectorException("Attribute readback requires an object UID");
        }
        var request = context.newRequest().httpMethod(readback.method()).apiEndpoint(readback.path()).pathParameter("id", key.asText());
        if (readback.method() == HttpMethod.POST) {
            request.header("Content-Type", "application/json").body("{}");
        }
        try {
            var response = context.executeRequest(request, new JacksonBodyHandler<>(ObjectNode.class, readback.path()));
            if (response.statusCode() != 200) {
                throw HttpStatusMapper.map(response.statusCode(), HttpStatusMapper.OperationKind.SEARCH,
                        readback.path(), key.asText(), ErrorDetail.extract(response.body()));
            }
            if (!(response.body() instanceof ObjectNode fresh)) { throw new ConnectorException("Empty readback response"); }
            var copy = row.deepCopy();
            readback.fields().forEach((field, pointer) -> {
                var value = fresh.at(pointer);
                if (value.isMissingNode()) { throw new ConnectorException("Readback response has no field " + field); }
                copy.set(field, value);
            });
            return copy;
        } catch (InterruptedException e) {
            throw HttpExceptionMapper.map(e, readback.path());
        } catch (IOException e) {
            var cause = HttpExceptionMapper.unwrapIcf(e);
            throw cause != null ? cause : HttpExceptionMapper.map(e, readback.path());
        }
    }
}
