/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.groovy.api;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import tools.jackson.core.JsonPointer;

import java.util.Map;

/** Immutable declarations shared by the search DSL and YAML bindings. */
public final class RestSearchOptions {
    private RestSearchOptions() {}

    public record Continuation(String header, String relation, int maxPages) {
        public Continuation {
            require(nonBlank(header) && nonBlank(relation) && maxPages > 0, "Invalid response link configuration");
        }
    }

    public record Cursor(String parameter, String sizeParameter, int pageSize, String nextPointer, Integer maxPages) {
        public Cursor {
            if (maxPages == null) { maxPages = 10_000; }
            require(nonBlank(parameter) && nonBlank(sizeParameter) && !parameter.equals(sizeParameter)
                    && pageSize > 0 && maxPages > 0, "Invalid cursor paging parameters");
            pointer(nextPointer);
        }
    }

    /** One-response collection and cursor paging are mutually exclusive. */
    public record Binding(Boolean unpaged, Cursor cursor, String responsePointer, Boolean identifierList,
                          String emptyOn404, String uidQueryParameter, String exactUidPointer) {
        public Binding {
            unpaged = Boolean.TRUE.equals(unpaged);
            identifierList = Boolean.TRUE.equals(identifierList);
            require(unpaged != (cursor != null), "Declare either unpaged: true or a cursor");
            // The empty pointer denotes the document root. A custom extractor still sees that root.
            if ("".equals(responsePointer)) { responsePointer = null; }
            if (responsePointer != null) { pointer(responsePointer); }
            if (emptyOn404 != null) { pointer(emptyOn404); }
            require(unpaged || !identifierList && emptyOn404 == null && uidQueryParameter == null,
                    "Identifier lists, emptyOn404 and collection UID reads require an unpaged endpoint");
            require(exactUidPointer == null || uidQueryParameter != null, "exactUidPointer requires uidQueryParameter");
            if (uidQueryParameter != null) {
                require(nonBlank(uidQueryParameter) && !identifierList, "Invalid collection UID binding");
                if (exactUidPointer == null) { exactUidPointer = "/id"; }
                pointer(exactUidPointer);
            }
        }
    }

    public record SelectRows(String pointer, String equals) {
        public SelectRows {
            RestSearchOptions.pointer(pointer);
            require(equals != null, "Row selection requires an equality value");
        }
    }

    public record RequestPathIdentity(String field, @JsonProperty("case") String casing) {
        public RequestPathIdentity {
            require(nonBlank(field) && (casing == null || "lowercase".equals(casing) || "preserve".equals(casing)),
                    "Declare an identity field and optional lowercase or preserve case");
        }
    }

    public record Projection(String pointer, SelectRows selectRows, RequestPathIdentity requestPathIdentity) {
        public Projection {
            if (pointer == null) { pointer = ""; }
            if (!pointer.isEmpty()) { RestSearchOptions.pointer(pointer); }
            require((selectRows == null) != (requestPathIdentity == null),
                    "Declare either a row selector or a request identity");
        }
    }

    /** Project references from heterogeneous arrays, URL path segments or relative links. */
    public record ReferenceProjection(String field, String kind, String path, String uid, String optionalUid) {
        public ReferenceProjection {
            require(nonBlank(field) && nonBlank(kind), "A reference projection needs a field and kind");
            pointer(path);
            switch (kind) {
                case "array" -> require(uid == null && (optionalUid == null || nonBlank(optionalUid)),
                        "An array projection accepts only optionalUid");
                case "segment", "link" -> require(nonBlank(uid) && optionalUid == null,
                        "A link or segment projection requires a uid field");
                default -> throw new ConfigurationException("Unknown reference projection kind: " + kind);
            }
        }
    }

    /** Fields are wire names and pointers into the authoritative response, before attribute conversion. */
    public record Readback(HttpMethod method, String path, Map<String, String> fields) {
        public Readback {
            if (method == null) { method = HttpMethod.GET; }
            require((method == HttpMethod.GET || method == HttpMethod.POST) && nonBlank(path)
                    && path.contains("{id}") && fields != null && !fields.isEmpty(), "Invalid search attribute readback");
            fields = Map.copyOf(fields);
            fields.values().forEach(RestSearchOptions::pointer);
        }
    }

    private static void pointer(String value) {
        require(nonBlank(value) && value.startsWith("/"), "Expected a JSON pointer");
        JsonPointer.compile(value);
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static void require(boolean valid, String message) {
        if (!valid) { throw new ConfigurationException(message); }
    }
}
