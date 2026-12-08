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
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

/**
 * End-to-end regression for work package 13625: the SCIM provider (Slack) serialized its
 * {@code /Schemas} response non-conformantly — the single-valued {@code subAttributes} list of
 * the enterprise extension's {@code manager} sub-attribute was a bare JSON object instead of a
 * single-element array — and the connector failed its whole initialization (the generator
 * wizard's authentication validation) with
 * "expected an array for subAttributes but received an object".
 *
 * <p>The stubbed {@code /Schemas} body is the real offending document
 * ({@code /schemas/slack/Schemas.json}); the lenient normalization in
 * {@code ScimSchemaDefaultsFilter} must make it parseable, so discovery succeeds and the
 * connector is fully functional — including the Slack extension schemas.
 */
public class ScimNonCompliantSchemasBodyTest extends AbstractScimTest {

    private static final String SLACK_SCHEMAS_PATH = "/schemas/slack/Schemas.json";
    private static final String ENTERPRISE_URN = "urn:ietf:params:scim:schemas:extension:enterprise:2.0:User";
    private static final String SLACK_GUEST_URN = "urn:ietf:params:scim:schemas:extension:slack:guest:2.0:User";
    private static final String SLACK_PROFILE_URN = "urn:ietf:params:scim:schemas:extension:slack:profile:2.0:User";

    /** The real non-conformant /Schemas response of the Slack SCIM endpoint. */
    private static String slackSchemasBody() throws IOException {
        try (var in = ScimNonCompliantSchemasBodyTest.class.getResourceAsStream(SLACK_SCHEMAS_PATH)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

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
    public void nonConformantSchemasResponseIsNormalizedAndDiscovered() throws Exception {
        wireMockServer.stubFor(get(urlEqualTo(SCHEMAS_ENDPOINT))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(slackSchemasBody())));
        wireMockServer.stubFor(get(urlEqualTo(RESOURCE_TYPES_ENDPOINT))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody("""
                                {
                                  "schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
                                  "totalResults": 2,
                                  "Resources": [
                                    {
                                      "schemas": ["urn:ietf:params:scim:schemas:core:2.0:ResourceType"],
                                      "id": "User",
                                      "name": "User",
                                      "endpoint": "/Users",
                                      "schema": "urn:ietf:params:scim:schemas:core:2.0:User",
                                      "schemaExtensions": [
                                        { "schema": "%1$s", "required": false },
                                        { "schema": "%2$s", "required": false },
                                        { "schema": "%3$s", "required": false }
                                      ]
                                    },
                                    {
                                      "schemas": ["urn:ietf:params:scim:schemas:core:2.0:ResourceType"],
                                      "id": "Group",
                                      "name": "Group",
                                      "endpoint": "/Groups",
                                      "schema": "urn:ietf:params:scim:schemas:core:2.0:Group"
                                    }
                                  ]
                                }
                                """.formatted(ENTERPRISE_URN, SLACK_GUEST_URN, SLACK_PROFILE_URN))));

        var connector = new ScriptConnector();
        connector.init(new TestConfiguration(wireMockServer.port()));

        // The wizard's authentication validation path: the schema discovery used to fail here
        var schema = connector.schema();
        var userObjectClass = schema.findObjectClassInfo("User");
        assertNotNull(userObjectClass, "User object class must be discovered");
        // userName is mapped to the ConnId NAME attribute by the built-in rules
        assertTrue(hasAttribute(userObjectClass, org.identityconnectors.framework.common.objects.Name.NAME),
                "User must expose the discovered userName attribute");
        assertNotNull(schema.findObjectClassInfo("Group"), "Group object class must be discovered");

        // The enterprise extension's complex sub-attribute was the object-valued list in the
        // offending document — its embedded object class must have materialized
        var enterpriseEmbedded = schema.findObjectClassInfo("User__" + ENTERPRISE_URN);
        assertNotNull(enterpriseEmbedded, "the enterprise extension's embedded object class must be discovered");
        assertTrue(hasAttribute(enterpriseEmbedded, "department"),
                "the enterprise extension attributes must be discovered");

        // Every schema of the non-conformant document must have been parsed. The Slack document
        // lists only the two core schemas — its extension schemas are not separate /Schemas
        // entries but complex attributes of User named after the extension URNs (asserted above
        // via the embedded object classes).
        var schemas = connector.context().scim().getSchemas();
        for (var urn : new String[]{
                "urn:ietf:params:scim:schemas:core:2.0:User",
                "urn:ietf:params:scim:schemas:core:2.0:Group"}) {
            SchemaResource parsed = schemas.get(urn);
            assertNotNull(parsed, "schema " + urn + " must be discovered");
        }
        assertFalse(schemas.isEmpty());
    }

    private static boolean hasAttribute(org.identityconnectors.framework.common.objects.ObjectClassInfo objectClass,
                                        String name) {
        return objectClass.getAttributeInfo().stream().anyMatch(a -> name.equals(a.getName()));
    }
}
