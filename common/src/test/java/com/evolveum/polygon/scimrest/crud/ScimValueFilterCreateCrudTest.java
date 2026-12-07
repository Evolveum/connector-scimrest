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
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * End-to-end regression test of a flat attribute mapped to a SCIM path that carries a value
 * filter on a boolean property ({@code email -> emails[primary eq true].value}, bug #13667): on
 * create the flat attribute is deflattened into the multivalued {@code emails} array and the
 * filter's discriminator keys are stamped onto the created entry — {@code primary} must be a
 * JSON boolean, not the string {@code "true"} (the target rejected the create as "invalid
 * attribute type").
 */
public class ScimValueFilterCreateCrudTest extends AbstractScimTest {

    /** Discovery: the User resource with a multivalued complex {@code emails} attribute whose
     *  {@code primary} sub-attribute is a SCIM boolean. */
    private static final String SCHEMAS_RESPONSE = """
            {
              "schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
              "totalResults": 1,
              "Resources": [
                {
                  "schemas": ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
                  "id": "urn:ietf:params:scim:schemas:core:2.0:User",
                  "name": "User",
                  "attributes": [
                    {
                      "name": "userName",
                      "type": "string",
                      "mutability": "readWrite",
                      "returned": "default",
                      "uniqueness": "server",
                      "required": true,
                      "multiValued": false,
                      "caseExact": false
                    },
                    {
                      "name": "emails",
                      "type": "complex",
                      "mutability": "readWrite",
                      "returned": "default",
                      "required": false,
                      "multiValued": true,
                      "subAttributes": [
                        {
                          "name": "value",
                          "type": "string",
                          "mutability": "readWrite",
                          "returned": "default",
                          "required": false,
                          "multiValued": false
                        },
                        {
                          "name": "primary",
                          "type": "boolean",
                          "mutability": "readWrite",
                          "returned": "default",
                          "required": false,
                          "multiValued": false
                        }
                      ]
                    }
                  ]
                }
              ]
            }
            """;

    private static final String CREATED_USER = """
            {
              "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"],
              "id": "1",
              "userName": "jaydooo",
              "emails": [
                { "primary": true, "value": "jaydooo@example.com" }
              ]
            }
            """;

    private static final String NATIVE_SCHEMA_SCRIPT = """
            objectClass("User") {
                attribute("userName") {
                    scim { path attribute("userName") }
                }
                attribute("email") {
                    scim { path "emails[primary eq true].value" }
                }
            }
            """;

    private static final String CONNID_SCHEMA_SCRIPT = """
            objectClass("User") {
                connIdAttribute("UID", "id");
                connIdAttribute("NAME", "userName");
            }
            """;

    private static final JsonMapper MAPPER = new JsonMapper();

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
            loader.load(NATIVE_SCHEMA_SCRIPT);
            loader.load(CONNID_SCHEMA_SCRIPT);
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
    public void createDeflattensFlatAttributeWithBooleanFilterValueAsJsonBoolean() {
        stubUserDiscovery(SCHEMAS_RESPONSE);
        wireMockServer.stubFor(post(urlEqualTo(USERS_ENDPOINT))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(CREATED_USER)));

        var connector = new ScriptConnector();
        connector.init(new TestConfiguration(wireMockServer.port()));

        var uid = connector.create(new ObjectClass("User"),
                Set.of(
                        AttributeBuilder.build(Name.NAME, "jaydooo"),
                        AttributeBuilder.build("email", "jaydooo@example.com")
                ),
                new OperationOptionsBuilder().build());

        assertEquals(uid.getUidValue(), "1");

        var requests = wireMockServer.findAll(postRequestedFor(urlEqualTo(USERS_ENDPOINT)));
        assertEquals(requests.size(), 1, "exactly one create request expected");
        var body = parse(requests.getFirst());

        // the flat attribute is deflattened into a self-describing emails entry
        assertEquals(body.get("userName").asText(), "jaydooo");
        assertEquals(body.at("/emails/0/value").asText(), "jaydooo@example.com");
        assertFalse(body.has("email"), "the flat attribute name must not leak into the SCIM payload");

        // the filter discriminator must keep the JSON type of the filter value (#13667):
        // 'primary eq true' is a boolean, not the string "true"
        var primary = body.at("/emails/0/primary");
        assertTrue(primary.isBoolean(), "the 'primary' discriminator must be a JSON boolean, got: " + primary);
        assertTrue(primary.asBoolean());
    }

    private static ObjectNode parse(LoggedRequest request) {
        return (ObjectNode) MAPPER.readTree(request.getBody());
    }
}
