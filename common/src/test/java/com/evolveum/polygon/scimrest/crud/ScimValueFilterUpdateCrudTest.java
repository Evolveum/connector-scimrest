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
import org.identityconnectors.framework.common.objects.AttributeDeltaBuilder;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.identityconnectors.framework.common.objects.Uid;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Set;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.patch;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * End-to-end test of the update operations for a flat attribute mapped to a SCIM path that
 * carries a value filter on a boolean property ({@code email -> emails[primary eq true].value}):
 * <ul>
 *   <li>{@code PUT} (full replacement) deflattens the updated flat attribute into the
 *       {@code emails} array with the filter's discriminator keys typed correctly —
 *       {@code primary} is a JSON boolean, not the string {@code "true"} (bug #13667 also
 *       affected this path: the PUT handler split the SCIM path on dots and did not understand
 *       the value-filter bracket);</li>
 *   <li>{@code PATCH} (the default strategy) sends the filter path as the SCIM PATCH
 *       {@code path} parameter, which the target applies to the multivalued attribute.</li>
 * </ul>
 */
public class ScimValueFilterUpdateCrudTest extends AbstractScimTest {

    private static final String USER_BY_ID_ENDPOINT = SCIM_BASE_PATH + "/Users/1";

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

    private static final String USER_RESOURCE = """
            {
              "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"],
              "id": "1",
              "userName": "jaydooo",
              "emails": [
                { "primary": true, "value": "old@example.com" }
              ]
            }
            """;

    private static final String UPDATED_USER = """
            {
              "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"],
              "id": "1",
              "userName": "jaydooo",
              "emails": [
                { "primary": true, "value": "new@example.com" }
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

    /** Switches the update to the {@code PUT} (full replace) strategy; the default is {@code PATCH}. */
    private static final String PUT_OPERATION_SCRIPT = """
            objectClass("User") {
                update {
                    scim {
                        put {}
                    }
                }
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

    private abstract static class TestConnector extends AbstractGroovyRestConnector {
        @Override
        protected void initializeSchema(GroovySchemaLoader loader) {
            loader.load(NATIVE_SCHEMA_SCRIPT);
            loader.load(CONNID_SCHEMA_SCRIPT);
        }

        @Override
        protected void initializeAuthorizationHandler(GroovyRestHandlerBuilder builder) {
        }
    }

    private static class PutConnector extends TestConnector {
        @Override
        protected void initializeObjectClassHandler(GroovyScriptLoader builder) {
            builder.loadFromString(PUT_OPERATION_SCRIPT);
        }
    }

    private static class PatchConnector extends TestConnector {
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

    /*----------------------------------------------------------------------*/
    /* PUT (full replacement)
    /*----------------------------------------------------------------------*/

    @Test
    public void putUpdateDeflattensFlatAttributeWithBooleanFilterValueAsJsonBoolean() {
        stubUserDiscovery(SCHEMAS_RESPONSE);
        wireMockServer.stubFor(get(urlEqualTo(USER_BY_ID_ENDPOINT))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(USER_RESOURCE)));
        wireMockServer.stubFor(put(urlEqualTo(USER_BY_ID_ENDPOINT))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(UPDATED_USER)));

        var connector = new PutConnector();
        connector.init(new TestConfiguration(wireMockServer.port()));

        connector.updateDelta(new ObjectClass("User"),
                new Uid("1"),
                Set.of(AttributeDeltaBuilder.build("email", List.of("new@example.com"))),
                new OperationOptionsBuilder().build());

        // the original state is read via the retrieve endpoint before the PUT
        assertEquals(wireMockServer.findAll(getRequestedFor(urlEqualTo(USER_BY_ID_ENDPOINT))).size(), 1);

        var requests = wireMockServer.findAll(putRequestedFor(urlEqualTo(USER_BY_ID_ENDPOINT)));
        assertEquals(requests.size(), 1, "exactly one update request expected");
        var body = parse(requests.getFirst());

        // the flat attribute is deflattened into a self-describing emails entry
        assertEquals(body.get("id").asText(), "1");
        assertEquals(body.at("/emails/0/value").asText(), "new@example.com");
        assertFalse(body.has("email"), "the flat attribute name must not leak into the SCIM payload");

        // the filter discriminator must keep the JSON type of the filter value (#13667):
        // 'primary eq true' is a boolean, not the string "true"
        var primary = body.at("/emails/0/primary");
        assertTrue(primary.isBoolean(), "the 'primary' discriminator must be a JSON boolean, got: " + primary);
        assertTrue(primary.asBoolean());
    }

    /*----------------------------------------------------------------------*/
    /* PATCH (default)
    /*----------------------------------------------------------------------*/

    @Test
    public void patchUpdateSendsTheValueFilterPathAsTheScimPatchPath() {
        stubUserDiscovery(SCHEMAS_RESPONSE);
        wireMockServer.stubFor(patch(urlEqualTo(USER_BY_ID_ENDPOINT))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(UPDATED_USER)));

        var connector = new PatchConnector();
        connector.init(new TestConfiguration(wireMockServer.port()));

        connector.updateDelta(new ObjectClass("User"),
                new Uid("1"),
                Set.of(AttributeDeltaBuilder.build("email", List.of("new@example.com"))),
                new OperationOptionsBuilder().build());

        // the value filter stays in the SCIM PATCH 'path' parameter (RFC 7644 section 3.12.2);
        // the target applies it to the multivalued attribute
        assertEquals(wireMockServer.findAll(patchRequestedFor(urlEqualTo(USER_BY_ID_ENDPOINT))
                        .withRequestBody(matchingJsonPath("$.Operations[0].op", equalTo("replace")))
                        .withRequestBody(matchingJsonPath("$.Operations[0].path", equalTo("emails[primary eq true].value")))
                        .withRequestBody(matchingJsonPath("$.Operations[0].value", equalTo("new@example.com"))))
                .size(), 1);
        // and the original state is not read (PATCH is a partial update)
        assertEquals(wireMockServer.findAll(getRequestedFor(urlEqualTo(USER_BY_ID_ENDPOINT))).size(), 0);
    }

    private static ObjectNode parse(LoggedRequest request) {
        return (ObjectNode) MAPPER.readTree(request.getBody());
    }
}
