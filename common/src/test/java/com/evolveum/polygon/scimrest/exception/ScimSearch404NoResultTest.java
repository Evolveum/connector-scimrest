/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.exception;

import com.evolveum.polygon.conndev.groovy.BaseGroovyConnectorConfiguration;
import com.evolveum.polygon.conndev.groovy.GroovyScriptLoader;
import com.evolveum.polygon.conndev.groovy.GroovySchemaLoader;
import com.evolveum.polygon.scimrest.config.ScimClientConfiguration;
import com.evolveum.polygon.scimrest.groovy.connector.AbstractGroovyRestConnector;
import com.evolveum.polygon.scimrest.groovy.handler.GroovyRestHandlerBuilder;
import com.evolveum.polygon.scimrest.support.AbstractScimTest;
import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.exceptions.ConnectionFailedException;
import org.identityconnectors.framework.common.exceptions.InvalidCredentialException;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.identityconnectors.framework.common.objects.Uid;
import org.identityconnectors.framework.common.objects.filter.Filter;
import org.identityconnectors.framework.common.objects.filter.FilterBuilder;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.expectThrows;
import static org.testng.Assert.assertTrue;

/**
 * Bug #13723: a SCIM search by ID ({@code GET /Users/{id}}) that receives HTTP 404 — the
 * server's normal "no such object" answer (RFC 7644) — must report an empty result set, not a
 * {@code ConnectorException}. In midPoint's connector wizard this is the post-delete
 * verification: the object was just deleted, and the 404 confirms it is gone.
 *
 * <p>Only 404 is affected — every other error status on the by-id path is still reported
 * (401/403 credential errors, 5xx server errors).</p>
 */
public class ScimSearch404NoResultTest extends AbstractScimTest {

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
                      "name": "id",
                      "type": "string",
                      "mutability": "readOnly",
                      "returned": "always",
                      "required": true,
                      "multiValued": false
                    },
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
                      "name": "active",
                      "type": "boolean",
                      "mutability": "readWrite",
                      "returned": "default"
                    },
                    {
                      "name": "age",
                      "type": "integer",
                      "mutability": "readWrite",
                      "returned": "default"
                    }
                  ]
                }
              ]
            }
            """;

    private static final String RETRIEVE_RESPONSE = """
            {
              "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"],
              "id": "1",
              "userName": "jdoe",
              "active": true,
              "age": 42
            }
            """;

    private static final String MISSING_ID = "6b1aaf7f78ff4dc90d794a28";
    private static final String MISSING_ID_PATH = USERS_ENDPOINT + "/" + MISSING_ID;

    /** An RFC 7644 error document; {@code ErrorDetail} picks the {@code detail} field. */
    private static final String NOT_FOUND_BODY = """
            {
              "schemas": ["urn:ietf:params:scim:api:messages:2.0:Error"],
              "detail": "User not found",
              "status": "404"
            }
            """;

    private static class TestConfiguration extends BaseGroovyConnectorConfiguration implements ScimClientConfiguration.BearerTokenAuthorization {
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
        stubUserDiscovery(SCHEMAS_RESPONSE);
    }

    @AfterMethod
    public void tearDown() {
        tearDownWireMock();
    }

    /**
     * Reproduction (bug #13723): a search for a nonexistent UID is routed to the by-id
     * retrieve endpoint, receives a 404 and completes with an empty result set.
     */
    @Test
    public void searchById404ReturnsEmptyResult() {
        wireMockServer.stubFor(get(urlEqualTo(MISSING_ID_PATH))
                .willReturn(aResponse().withStatus(404)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(NOT_FOUND_BODY)));

        var results = search(newConnector(), FilterBuilder.equalTo(AttributeBuilder.build(Uid.NAME, MISSING_ID)));

        assertEquals(results.size(), 0, "A 404 on the by-id retrieve is an empty result set, not an error");
        // The request went to the by-id endpoint — not the list endpoint.
        assertEquals(wireMockServer.findAll(getRequestedFor(urlEqualTo(MISSING_ID_PATH))).size(), 1);
        assertEquals(wireMockServer.findAll(getRequestedFor(urlEqualTo(USERS_ENDPOINT))).size(), 0);
    }

    /** The same 404 with no error body (some servers answer 404 with an empty body). */
    @Test
    public void searchById404EmptyBodyReturnsEmptyResult() {
        wireMockServer.stubFor(get(urlEqualTo(MISSING_ID_PATH))
                .willReturn(aResponse().withStatus(404)));

        var results = search(newConnector(), FilterBuilder.equalTo(AttributeBuilder.build(Uid.NAME, MISSING_ID)));

        assertEquals(results.size(), 0);
    }

    /** Sanity: a 200 with the object on the by-id path still returns it. */
    @Test
    public void searchById200StillReturnsObject() {
        wireMockServer.stubFor(get(urlEqualTo(USERS_ENDPOINT + "/1"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(RETRIEVE_RESPONSE)));

        var results = search(newConnector(), FilterBuilder.equalTo(AttributeBuilder.build(Uid.NAME, "1")));

        assertEquals(results.size(), 1);
        assertEquals(results.getFirst().getUid().getUidValue(), "1");
    }

    /** The 404 rule only affects 404 — a 5xx on the by-id path stays a server error. */
    @Test
    public void searchById500StillThrowsConnectionFailed() {
        wireMockServer.stubFor(get(urlEqualTo(MISSING_ID_PATH))
                .willReturn(aResponse().withStatus(500)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody("""
                                {
                                  "schemas": ["urn:ietf:params:scim:api:messages:2.0:Error"],
                                  "detail": "Internal error",
                                  "status": "500"
                                }
                                """)));

        var e = expectThrows(ConnectionFailedException.class,
                () -> search(newConnector(), FilterBuilder.equalTo(AttributeBuilder.build(Uid.NAME, MISSING_ID))));
        assertTrue(e.getMessage().contains("HTTP 500"),
                "Error should carry the HTTP status: " + e.getMessage());
        assertTrue(e.getMessage().contains("Internal error"),
                "Error should carry the server-provided detail: " + e.getMessage());
    }

    /** And a 401 stays a credential error — the 404 rule does not swallow other statuses. */
    @Test
    public void searchById401StillThrowsInvalidCredential() {
        wireMockServer.stubFor(get(urlEqualTo(MISSING_ID_PATH))
                .willReturn(aResponse().withStatus(401)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody("""
                                {
                                  "schemas": ["urn:ietf:params:scim:api:messages:2.0:Error"],
                                  "detail": "Invalid token",
                                  "status": "401"
                                }
                                """)));

        var e = expectThrows(InvalidCredentialException.class,
                () -> search(newConnector(), FilterBuilder.equalTo(AttributeBuilder.build(Uid.NAME, MISSING_ID))));
        assertTrue(e.getMessage().contains("HTTP 401"),
                "Error should carry the HTTP status: " + e.getMessage());
    }

    /**
     * Known follow-up — the same Jersey-wrapping root cause on the <i>list</i> search path is
     * not fixed yet: a 404 from the list endpoint currently surfaces as a generic
     * {@code ConnectorException} instead of the designed
     * {@code ConfigurationException} ("Search endpoint returned 404 (check the endpoint
     * path)"). Enabled once that path's catch is fixed the same way.
     */
    @Test(enabled = false)
    public void listSearch404ReportsConfigurationException() {
        wireMockServer.stubFor(get(urlEqualTo(USERS_ENDPOINT))
                .willReturn(aResponse().withStatus(404)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(NOT_FOUND_BODY)));

        var e = expectThrows(ConfigurationException.class,
                () -> search(newConnector(), FilterBuilder.equalTo(AttributeBuilder.build(Name.NAME, "jdoe"))));
        assertTrue(e.getMessage().contains("Search endpoint returned 404"),
                "The list-endpoint 404 keeps the misconfiguration signal: " + e.getMessage());
    }

    private ScriptConnector newConnector() {
        var connector = new ScriptConnector();
        connector.init(new TestConfiguration(wireMockServer.port()));
        return connector;
    }

    private static List<ConnectorObject> search(AbstractGroovyRestConnector connector, Filter filter) {
        var results = new ArrayList<ConnectorObject>();
        connector.executeQuery(new ObjectClass("User"), filter, o -> {
            results.add((ConnectorObject) o);
            return true;
        }, new OperationOptionsBuilder().build());
        return results;
    }
}
