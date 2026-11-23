/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.crud;

import com.evolveum.polygon.conndev.groovy.BaseGroovyConnectorConfiguration;
import com.evolveum.polygon.scimrest.config.ScimClientConfiguration;
import com.evolveum.polygon.scimrest.groovy.connector.AbstractGroovyRestConnector;
import com.evolveum.polygon.scimrest.groovy.handler.GroovyRestHandlerBuilder;
import com.evolveum.polygon.conndev.groovy.GroovySchemaLoader;
import com.evolveum.polygon.conndev.groovy.GroovyScriptLoader;
import com.evolveum.polygon.scimrest.support.AbstractScimTest;
import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.ArrayList;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.testng.Assert.assertEquals;

/**
 * End-to-end coverage for support bug #13478: a non-standard SCIM server whose Group
 * {@code members} entries carry only {@code value} (no {@code $ref}, no {@code display}) used to
 * make any {@code Group} search fail with a {@code NullPointerException} inside
 * {@code ScimMemberToConnectorObjectReference}. This drives a real two-resource
 * (User + Group) discovery and a {@code /Groups} search through WireMock and verifies the search
 * succeeds and the members are resolved to {@code User} references.
 */
public class ScimGroupMembersWithoutRefTest extends AbstractScimTest {

    private static final String SCHEMAS_RESPONSE = """
            {
              "schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
              "totalResults": 2,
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
                    }
                  ]
                },
                {
                  "schemas": ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
                  "id": "urn:ietf:params:scim:schemas:core:2.0:Group",
                  "name": "Group",
                  "attributes": [
                    {
                      "name": "displayName",
                      "type": "string",
                      "mutability": "readWrite",
                      "returned": "default",
                      "required": false,
                      "multiValued": false,
                      "caseExact": false
                    },
                    {
                      "name": "members",
                      "type": "reference",
                      "mutability": "readWrite",
                      "returned": "default",
                      "required": false,
                      "multiValued": true,
                      "caseExact": false
                    }
                  ]
                }
              ]
            }
            """;

    private static final String RESOURCE_TYPES_RESPONSE = """
            {
              "schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
              "totalResults": 2,
              "Resources": [
                {
                  "schemas": ["urn:ietf:params:scim:schemas:core:2.0:ResourceType"],
                  "id": "User",
                  "name": "User",
                  "endpoint": "/Users",
                  "schema": "urn:ietf:params:scim:schemas:core:2.0:User"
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
            """;

    // Members carry only 'value' - no '$ref' and no 'display' (the reported non-standard case).
    private static final String GROUP_SEARCH_RESPONSE = """
            {
              "schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
              "totalResults": 1,
              "startIndex": 1,
              "itemsPerPage": 1,
              "Resources": [
                {
                  "schemas": ["urn:ietf:params:scim:schemas:core:2.0:Group"],
                  "id": "grp-1",
                  "displayName": "Engineering",
                  "members": [
                    { "value": "b6012e02dc37453aa40cc7acc0043c36" },
                    { "value": "3892c26a540f4e48a4c547e02ce322a1" }
                  ]
                }
              ]
            }
            """;

    private static final String OPERATION_SCRIPT = """
            objectClass("User") {
                search { scim { emptyFilterSupported true } }
            }
            objectClass("Group") {
                search { scim { emptyFilterSupported true } }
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
        private final String operationScript;

        ScriptConnector(String operationScript) {
            this.operationScript = operationScript;
        }

        @Override
        protected void initializeSchema(GroovySchemaLoader loader) {
        }

        @Override
        protected void initializeAuthorizationHandler(GroovyRestHandlerBuilder builder) {
        }

        @Override
        protected void initializeObjectClassHandler(GroovyScriptLoader builder) {
            builder.loadFromString(operationScript);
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
    public void groupSearchWithMembersOmittingRefAndDisplaySucceeds() {
        wireMockServer.stubFor(get(urlEqualTo(SCHEMAS_ENDPOINT))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(SCHEMAS_RESPONSE)));
        wireMockServer.stubFor(get(urlEqualTo(RESOURCE_TYPES_ENDPOINT))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(RESOURCE_TYPES_RESPONSE)));
        wireMockServer.stubFor(get(urlPathEqualTo(SCIM_BASE_PATH + "/Groups"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(GROUP_SEARCH_RESPONSE)));

        var connector = new ScriptConnector(OPERATION_SCRIPT);
        connector.init(new TestConfiguration(wireMockServer.port()));

        var results = new ArrayList<ConnectorObject>();
        connector.executeQuery(new ObjectClass("Group"), null,
                o -> { results.add(o); return true; },
                new OperationOptionsBuilder().build());

        // Before the fix this blew up with an NPE while deserializing the Group's 'members'.
        assertEquals(results.size(), 1);
        var group = results.getFirst();
        assertEquals(group.getObjectClass().getObjectClassValue(), "Group");

        var members = referenceAttribute(group);
        assertEquals(members.getValue().size(), 2);
        var first = (ConnectorObjectReference) members.getValue().get(0);
        var firstUser = (ConnectorObject) first.getValue();
        assertEquals(firstUser.getObjectClass().getObjectClassValue(), "User");
        assertEquals(firstUser.getUid().getUidValue(), "b6012e02dc37453aa40cc7acc0043c36");

        var second = (ConnectorObjectReference) members.getValue().get(1);
        assertEquals(((ConnectorObject) second.getValue()).getUid().getUidValue(), "3892c26a540f4e48a4c547e02ce322a1");
    }

    /** Finds the (reference-valued) {@code members} attribute without assuming its ConnId name. */
    private static Attribute referenceAttribute(ConnectorObject group) {
        return group.getAttributes().stream()
                .filter(attr -> {
                    var values = attr.getValue();
                    return !values.isEmpty() && values.get(0) instanceof ConnectorObjectReference;
                })
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected a reference-valued attribute (members) on the Group"));
    }
}
