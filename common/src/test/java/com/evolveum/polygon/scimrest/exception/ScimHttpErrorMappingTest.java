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
import org.identityconnectors.framework.common.exceptions.AlreadyExistsException;
import org.identityconnectors.framework.common.exceptions.ConnectionFailedException;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.exceptions.UnknownUidException;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.AttributeDeltaBuilder;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.identityconnectors.framework.common.objects.Uid;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Set;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.patch;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.expectThrows;
import static org.testng.Assert.assertTrue;

/**
 * Verifies that the SCIM write operations (delete, create, update) surface typed HTTP errors as
 * the ICF exception types midPoint reacts to — end to end through the Jersey client. The client
 * response filter ({@code ScimHttpErrorFilter}) throws inside Jersey's response processing,
 * which Jersey wraps in a {@code ProcessingException}: these tests prove the typed error is
 * recovered from the cause chain and mapped per operation kind — 404 on delete/update is
 * {@code UnknownUidException} (idempotent delete / read-then-write race), 409 on create is
 * {@code AlreadyExistsException} (conflicting-object discovery), and 5xx stays a transient
 * server error.
 */
public class ScimHttpErrorMappingTest extends AbstractScimTest {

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
                    }
                  ]
                }
              ]
            }
            """;

    private static final String USER_BY_ID_PATH = USERS_ENDPOINT + "/123";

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

    /** A 404 on delete means the object is already gone — midPoint treats the delete as idempotent. */
    @Test
    public void delete404ThrowsUnknownUid() {
        wireMockServer.stubFor(delete(urlEqualTo(USER_BY_ID_PATH))
                .willReturn(aResponse().withStatus(404)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(NOT_FOUND_BODY)));

        var e = expectThrows(UnknownUidException.class,
                () -> newConnector().delete(new ObjectClass("User"), new Uid("123"), new OperationOptionsBuilder().build()));
        assertTrue(e.getMessage().contains("HTTP 404"),
                "Error should carry the HTTP status: " + e.getMessage());
        assertTrue(e.getMessage().contains("User not found"),
                "Error should carry the server-provided detail: " + e.getMessage());
        assertEquals(wireMockServer.findAll(deleteRequestedFor(urlEqualTo(USER_BY_ID_PATH))).size(), 1);
    }

    /** A 5xx on delete stays a transient server error. */
    @Test
    public void delete500ThrowsConnectionFailed() {
        wireMockServer.stubFor(delete(urlEqualTo(USER_BY_ID_PATH))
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
                () -> newConnector().delete(new ObjectClass("User"), new Uid("123"), new OperationOptionsBuilder().build()));
        assertTrue(e.getMessage().contains("HTTP 500"),
                "Error should carry the HTTP status: " + e.getMessage());
    }

    /** A 409 on create is a duplicate — midPoint discovers the conflicting object. */
    @Test
    public void create409ThrowsAlreadyExists() {
        wireMockServer.stubFor(post(urlEqualTo(USERS_ENDPOINT))
                .willReturn(aResponse().withStatus(409)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody("""
                                {
                                  "schemas": ["urn:ietf:params:scim:api:messages:2.0:Error"],
                                  "detail": "Duplicate userName",
                                  "status": "409"
                                }
                                """)));

        var e = expectThrows(AlreadyExistsException.class,
                () -> newConnector().create(new ObjectClass("User"),
                        Set.of(AttributeBuilder.build(Name.NAME, "new.user")),
                        new OperationOptionsBuilder().build()));
        assertTrue(e.getMessage().contains("HTTP 409"),
                "Error should carry the HTTP status: " + e.getMessage());
        assertTrue(e.getMessage().contains("Duplicate userName"),
                "Error should carry the server-provided detail: " + e.getMessage());
    }

    /** A 404 on update is a read-then-write race (the object disappeared) — UnknownUidException. */
    @Test
    public void update404ThrowsUnknownUid() {
        wireMockServer.stubFor(patch(urlEqualTo(USER_BY_ID_PATH))
                .willReturn(aResponse().withStatus(404)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(NOT_FOUND_BODY)));

        var e = expectThrows(UnknownUidException.class,
                () -> newConnector().updateDelta(new ObjectClass("User"), new Uid("123"),
                        Set.of(AttributeDeltaBuilder.build("active", List.of(true))),
                        new OperationOptionsBuilder().build()));
        assertTrue(e.getMessage().contains("HTTP 404"),
                "Error should carry the HTTP status: " + e.getMessage());
    }

    /** A 409 on update is a version/state conflict — a plain ConnectorException, not a duplicate. */
    @Test
    public void update409ThrowsConnectorException() {
        wireMockServer.stubFor(patch(urlEqualTo(USER_BY_ID_PATH))
                .willReturn(aResponse().withStatus(409)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody("""
                                {
                                  "schemas": ["urn:ietf:params:scim:api:messages:2.0:Error"],
                                  "detail": "Version mismatch",
                                  "status": "409"
                                }
                                """)));

        var e = expectThrows(ConnectorException.class,
                () -> newConnector().updateDelta(new ObjectClass("User"), new Uid("123"),
                        Set.of(AttributeDeltaBuilder.build("active", List.of(true))),
                        new OperationOptionsBuilder().build()));
        assertTrue(e.getMessage().contains("Conflicting modification"),
                "A 409 on update is a state conflict, not a duplicate: " + e.getMessage());
        assertTrue(e.getMessage().contains("HTTP 409"),
                "Error should carry the HTTP status: " + e.getMessage());
    }

    private ScriptConnector newConnector() {
        var connector = new ScriptConnector();
        connector.init(new TestConfiguration(wireMockServer.port()));
        return connector;
    }
}
