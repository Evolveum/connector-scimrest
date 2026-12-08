/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.unit.scim;

import com.evolveum.polygon.scimrest.impl.scim.ScimSchemaDefaultsFilter;
import com.unboundid.scim2.common.utils.JsonUtils;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientResponseContext;
import org.testng.annotations.Test;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.URI;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * Direct unit tests of {@link ScimSchemaDefaultsFilter} — the lenient normalization of
 * non-conformant SCIM discovery responses (work package 13625): object-valued list fields,
 * the optional {@code totalResults} and the RFC-optional attribute characteristics.
 */
public class ScimSchemaDefaultsFilterTest {

    private static final String SCHEMAS_BODY = """
            {
              "schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
              "Resources": [
                {
                  "id": "urn:ietf:params:scim:schemas:core:2.0:User",
                  "name": "User",
                  "attributes": [
                    {
                      "name": "userName",
                      "type": "string",
                      "multiValued": false,
                      "mutability": "readWrite",
                      "returned": "default",
                      "uniqueness": "server",
                      "required": true,
                      "caseExact": false
                    },
                    {
                      "name": "looseAttribute",
                      "type": "string"
                    },
                    {
                      "name": "manager",
                      "type": "complex",
                      "multiValued": false,
                      "mutability": "readWrite",
                      "returned": "default",
                      "uniqueness": "none",
                      "required": false,
                      "caseExact": false,
                      "subAttributes": {
                        "name": "managerId",
                        "type": "string",
                        "multiValued": false,
                        "mutability": "readWrite",
                        "returned": "default",
                        "uniqueness": "none",
                        "required": false,
                        "caseExact": false
                      }
                    }
                  ]
                }
              ]
            }
            """;

    @Test
    public void objectValuedSubAttributesBecomesSingleElementArray() throws Exception {
        var patched = runFilter("/scim/v2/Schemas", SCHEMAS_BODY);
        var root = JsonUtils.getObjectReader().readTree(new String(patched));

        var manager = root.at("/Resources/0/attributes/2");
        var subAttributes = manager.get("subAttributes");
        assertTrue(subAttributes.isArray(), "subAttributes must be an array, was: " + subAttributes.getClass().getSimpleName());
        assertEquals(subAttributes.size(), 1);
        assertEquals(subAttributes.get(0).get("name").asText(), "managerId");
    }

    @Test
    public void missingTotalResultsIsFilledFromResourcesSize() throws Exception {
        var patched = runFilter("/scim/v2/Schemas", SCHEMAS_BODY);
        var root = JsonUtils.getObjectReader().readTree(new String(patched));

        assertTrue(root.has("totalResults"), "totalResults must be filled in");
        assertEquals(root.get("totalResults").asInt(), 1);
    }

    @Test
    public void missingAttributeCharacteristicsAreRestored() throws Exception {
        var patched = runFilter("/scim/v2/Schemas", SCHEMAS_BODY);
        var root = JsonUtils.getObjectReader().readTree(new String(patched));

        var loose = root.at("/Resources/0/attributes/1");
        assertEquals(loose.get("multiValued").asBoolean(), false);
        assertEquals(loose.get("required").asBoolean(), false);
        assertEquals(loose.get("mutability").asText(), "readWrite");
        assertEquals(loose.get("returned").asText(), "default");
    }

    @Test
    public void resourceTypesResponseGetsEnvelopeDefaults() throws Exception {
        var body = """
                {
                  "schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
                  "Resources": [
                    {
                      "name": "User",
                      "endpoint": "/Users",
                      "schema": "urn:ietf:params:scim:schemas:core:2.0:User"
                    },
                    {
                      "name": "Group",
                      "endpoint": "/Groups",
                      "schema": "urn:ietf:params:scim:schemas:core:2.0:Group"
                    }
                  ]
                }
                """;
        var patched = runFilter("/scim/v2/ResourceTypes", body);
        var root = JsonUtils.getObjectReader().readTree(new String(patched));

        assertTrue(root.has("totalResults"), "totalResults must be filled in for /ResourceTypes");
        assertEquals(root.get("totalResults").asInt(), 2);
    }

    @Test
    public void conformantResponseIsRestoredByteForByte() throws Exception {
        var body = """
                {
                  "totalResults": 1,
                  "Resources": [
                    {
                      "id": "urn:ietf:params:scim:schemas:core:2.0:User",
                      "name": "User",
                      "attributes": [
                        {
                          "name": "id",
                          "type": "string",
                          "multiValued": false,
                          "mutability": "readOnly",
                          "returned": "always",
                          "uniqueness": "global",
                          "required": true,
                          "caseExact": false
                        }
                      ]
                    }
                  ]
                }
                """;
        // The entity stream is one-shot, so the filter must restore it even when the content
        // does not change — a conformant body comes back byte-for-byte identical.
        var restored = runFilter("/scim/v2/Schemas", body);
        assertEquals(new String(restored, java.nio.charset.StandardCharsets.UTF_8), body,
                "a conformant body must come back byte-for-byte identical");
    }

    @Test
    public void nonDiscoveryPathIsLeftUntouched() throws Exception {
        var patched = runFilter("/scim/v2/Users", SCHEMAS_BODY);
        assertNull(patched, "requests to other endpoints must not be rewritten");
    }

    @Test
    public void unparseableBodyIsRestoredUntouched() throws Exception {
        var restored = runFilter("/scim/v2/Schemas", "this is not json");
        assertEquals(new String(restored, java.nio.charset.StandardCharsets.UTF_8), "this is not json",
                "a syntactically invalid body must be restored verbatim so the typed parse reports it");
    }

    /**
     * Runs the filter against the given path and body; returns the rewritten entity bytes,
     * or {@code null} when the filter left the response untouched.
     */
    private static byte[] runFilter(String path, String body) throws Exception {
        var uri = URI.create("http://localhost" + path);
        final byte[] original = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        final byte[][] out = new byte[1][];

        InvocationHandler request = (proxy, method, args) -> switch (method.getName()) {
            case "getUri" -> uri;
            case "toString" -> "mock request";
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == args[0];
            default -> defaultValue(method.getReturnType());
        };
        InvocationHandler response = (proxy, method, args) -> switch (method.getName()) {
            case "getStatus" -> 200;
            case "hasEntity" -> true;
            case "getEntityStream" -> (InputStream) new ByteArrayInputStream(original);
            case "getHeaders" -> new jakarta.ws.rs.core.MultivaluedHashMap<>();
            case "setEntityStream" -> {
                out[0] = ((InputStream) args[0]).readAllBytes();
                yield null;
            }
            case "toString" -> "mock response";
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == args[0];
            default -> defaultValue(method.getReturnType());
        };

        var requestContext = (ClientRequestContext) Proxy.newProxyInstance(
                ScimSchemaDefaultsFilterTest.class.getClassLoader(), new Class<?>[]{ClientRequestContext.class}, request);
        var responseContext = (ClientResponseContext) Proxy.newProxyInstance(
                ScimSchemaDefaultsFilterTest.class.getClassLoader(), new Class<?>[]{ClientResponseContext.class}, response);

        new ScimSchemaDefaultsFilter().filter(requestContext, responseContext);
        return out[0];
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        return null;
    }
}
