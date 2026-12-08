/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.crud;

import com.evolveum.polygon.conndev.groovy.BaseGroovyConnectorConfiguration;
import com.evolveum.polygon.conndev.groovy.GroovyScriptLoader;
import com.evolveum.polygon.conndev.groovy.GroovySchemaLoader;
import com.evolveum.polygon.scimrest.config.ScimClientConfiguration;
import com.evolveum.polygon.scimrest.groovy.connector.AbstractGroovyRestConnector;
import com.evolveum.polygon.scimrest.groovy.handler.GroovyRestHandlerBuilder;
import com.evolveum.polygon.scimrest.support.AbstractScimTest;
import com.unboundid.scim2.common.types.SchemaResource;
import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

/**
 * Fallback behavior when a provider's discovery response cannot be used, even after the lenient
 * normalization (work package 13625):
 * <ul>
 *   <li>{@code /Schemas} or {@code /ResourceTypes} fails to parse &rarr; the connector falls back
 *       to the standard RFC 7643 core schemas (User, Group) with the standard {@code /Users} and
 *       {@code /Groups} resource types, and the error is logged;</li>
 *   <li>{@code /ResourceTypes} is missing (404) &rarr; the parsed {@code /Schemas} is kept and
 *       only the resource types fall back to the standard ones (warning logged);</li>
 *   <li>{@code /Schemas} is missing (404) &rarr; still a hard {@link ConfigurationException} —
 *       a misconfigured base URL must fail fast, not degrade silently.</li>
 * </ul>
 */
public class ScimStandardSchemaFallbackTest extends AbstractScimTest {

    private static final String USER_URN = "urn:ietf:params:scim:schemas:core:2.0:User";
    private static final String GROUP_URN = "urn:ietf:params:scim:schemas:core:2.0:Group";

    /** A valid /Schemas document with a single minimal User schema. */
    private static final String VALID_SCHEMAS_RESPONSE = """
            {
              "schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
              "totalResults": 1,
              "Resources": [
                {
                  "schemas": ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
                  "id": "urn:ietf:params:scim:schemas:core:2.0:User",
                  "name": "User",
                  "attributes": [
                    { "name": "userName", "type": "string", "mutability": "readWrite", "required": true, "multiValued": false },
                    { "name": "active",   "type": "boolean", "mutability": "readWrite", "required": false, "multiValued": false }
                  ]
                }
              ]
            }
            """;

    /** Survives the lenient normalization, but the SDK's strict binding rejects it: the second
     *  schema has no {@code attributes} (a required creator property). */
    private static final String UNPARSEABLE_SCHEMAS_RESPONSE = """
            {
              "schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
              "totalResults": 2,
              "Resources": [
                {
                  "schemas": ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
                  "id": "urn:ietf:params:scim:schemas:core:2.0:User",
                  "name": "User",
                  "attributes": [
                    { "name": "userName", "type": "string", "mutability": "readWrite", "required": true, "multiValued": false }
                  ]
                },
                {
                  "schemas": ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
                  "id": "urn:ietf:params:scim:schemas:core:2.0:Broken",
                  "name": "Broken"
                }
              ]
            }
            """;

    /** A /ResourceTypes document whose resource lacks the required {@code schema} property. */
    private static final String UNPARSEABLE_RESOURCE_TYPES_RESPONSE = """
            {
              "schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
              "totalResults": 1,
              "Resources": [
                {
                  "schemas": ["urn:ietf:params:scim:schemas:core:2.0:ResourceType"],
                  "id": "User",
                  "name": "User",
                  "endpoint": "/Users"
                }
              ]
            }
            """;

    private static class TestConfiguration extends BaseGroovyConnectorConfiguration
            implements ScimClientConfiguration.BearerTokenAuthorization {
        private final int port;

        TestConfiguration(int port) {
            this.port = port;
        }

        @Override
        public String getScimBaseUrl() {
            return "http://localhost:" + port + SCIM_BASE_PATH;
        }

        @Override
        public GuardedString getScimTokenValue() {
            return new GuardedString("test-token".toCharArray());
        }
    }

    private static class ScriptConnector extends AbstractGroovyRestConnector {
        @Override
        protected void initializeSchema(GroovySchemaLoader loader) {
        }

        @Override
        protected void initializeAuthorizationHandler(GroovyRestHandlerBuilder builder) {
        }

        @Override
        protected void initializeObjectClassHandler(GroovyScriptLoader builder) {
        }
    }

    @BeforeMethod
    public void setUp() {
        setUpWireMock();
    }

    @AfterMethod
    public void tearDown() {
        tearDownWireMock();
    }

    @Test
    public void unparseableSchemasFallsBackToStandardCoreSchemas() {
        stubSchemas(UNPARSEABLE_SCHEMAS_RESPONSE);

        var connector = connector();
        var schema = connector.schema();

        // The standard core schemas replace the unfetchable ones
        var schemas = connector.context().scim().getSchemas();
        assertStandardCoreSchema(schemas.get(USER_URN), 22);
        assertStandardCoreSchema(schemas.get(GROUP_URN), 3);

        var userObjectClass = schema.findObjectClassInfo("User");
        assertNotNull(userObjectClass, "the standard User object class must be installed");
        // userName is mapped to the ConnId NAME attribute by the built-in rules
        assertTrue(hasAttribute(userObjectClass, org.identityconnectors.framework.common.objects.Name.NAME));
        assertTrue(hasAttribute(userObjectClass, org.identityconnectors.framework.common.objects.Uid.NAME));
        var groupObjectClass = schema.findObjectClassInfo("Group");
        assertNotNull(groupObjectClass, "the standard Group object class must be installed");
        assertTrue(hasAttribute(groupObjectClass, "members"));
    }

    @Test
    public void unparseableResourceTypesFallsBackToStandardCoreSchemas() {
        stubSchemas(VALID_SCHEMAS_RESPONSE);
        wireMockServer.stubFor(get(urlEqualTo(RESOURCE_TYPES_ENDPOINT))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(UNPARSEABLE_RESOURCE_TYPES_RESPONSE)));

        var connector = connector();
        var schema = connector.schema();

        // Full fallback: standard core schemas, standard resource types
        assertStandardCoreSchema(connector.context().scim().getSchemas().get(USER_URN), 22);
        assertStandardCoreSchema(connector.context().scim().getSchemas().get(GROUP_URN), 3);
        assertNotNull(schema.findObjectClassInfo("User"), "the standard User object class must be installed");
        assertNotNull(schema.findObjectClassInfo("Group"), "the standard Group object class must be installed");
    }

    @Test
    public void missingResourceTypesAssumesStandardCoreResources() {
        stubSchemas(VALID_SCHEMAS_RESPONSE);
        wireMockServer.stubFor(get(urlEqualTo(RESOURCE_TYPES_ENDPOINT))
                .willReturn(aResponse().withStatus(404)));

        var connector = connector();
        var schema = connector.schema();

        // The parsed /Schemas is kept ...
        var schemas = connector.context().scim().getSchemas();
        assertNotNull(schemas.get(USER_URN), "the parsed User schema must be kept");
        assertEquals(schemas.get(USER_URN).getAttributes().size(), 2,
                "the User schema must be the parsed one, not the standard one");
        // ... and the missing core Group schema is completed by the standard one
        assertStandardCoreSchema(schemas.get(GROUP_URN), 3);
        assertNotNull(schema.findObjectClassInfo("User"), "User must come from the parsed schemas");
        assertNotNull(schema.findObjectClassInfo("Group"), "Group must come from the standard schemas");
    }

    @Test
    public void missingSchemasEndpointStillFailsFast() {
        wireMockServer.stubFor(get(urlEqualTo(SCHEMAS_ENDPOINT))
                .willReturn(aResponse().withStatus(404)));

        var connector = connector();

        ConfigurationException exception = null;
        try {
            connector.schema();
        } catch (ConfigurationException e) {
            exception = e;
        }
        assertNotNull(exception, "a missing /Schemas endpoint must remain a configuration error");
        assertTrue(exception.getMessage().contains("check the SCIM base URL"),
                "a missing /Schemas endpoint must remain a configuration error, but was: " + exception.getMessage());
    }

    private ScriptConnector connector() {
        var connector = new ScriptConnector();
        connector.init(new TestConfiguration(wireMockServer.port()));
        return connector;
    }

    private void stubSchemas(String body) {
        wireMockServer.stubFor(get(urlEqualTo(SCHEMAS_ENDPOINT))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(body)));
    }

    private static void assertStandardCoreSchema(SchemaResource schema, int expectedAttributeCount) {
        assertNotNull(schema, "the standard core schema must be installed");
        assertEquals(schema.getAttributes().size(), expectedAttributeCount);
    }

    private static boolean hasAttribute(org.identityconnectors.framework.common.objects.ObjectClassInfo objectClass,
                                        String name) {
        return objectClass.getAttributeInfo().stream().anyMatch(a -> name.equals(a.getName()));
    }
}
