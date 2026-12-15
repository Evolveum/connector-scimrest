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
import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.AttributeDelta;
import org.identityconnectors.framework.common.objects.AttributeDeltaBuilder;
import org.identityconnectors.framework.common.objects.ConnectorObjectIdentification;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.identityconnectors.framework.common.objects.Uid;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Set;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * End-to-end coverage for bug #12963: with a standards-compliant SCIM server (User {@code groups}
 * is {@code readOnly}, membership is stored on {@code Group.members}), changes applied to
 * {@code User.groups} must be written to the groups — not to the user resource:
 *
 * <ul>
 *   <li>an added membership becomes {@code PATCH /Groups/{id}} with
 *       {@code {"op":"add","path":"members","value":[{"value":"<user>"}]}} (RFC 7644 §3.5.2);</li>
 *   <li>a removed membership becomes {@code {"op":"remove","path":"members[value eq \"<user>\"]"};}</li>
 *   <li>a membership-only update never touches {@code /Users};</li>
 *   <li>a {@code REPLACE} delta is diffed against the server state (removals/additions per group);</li>
 *   <li>memberships present at user creation are assigned after the {@code POST /Users}, and the
 *       create body never carries the read-only {@code groups}.</li>
 * </ul>
 *
 * <p>The relationship storage owner is the framework default for the built-in
 * {@code _User_Group_Membership} mapping — no schema script declares it.</p>
 */
public class ScimMembershipOwnerRoutingTest extends AbstractScimTest {

    private static final String GROUPS_ENDPOINT = SCIM_BASE_PATH + "/Groups";
    private static final String PATCH_OP_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:PatchOp";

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
                    { "name": "userName", "type": "string",  "mutability": "readWrite", "required": true,  "multiValued": false },
                    { "name": "active",   "type": "boolean", "mutability": "readWrite", "required": false, "multiValued": false },
                    { "name": "groups",   "type": "reference", "mutability": "readOnly", "required": false, "multiValued": true }
                  ]
                },
                {
                  "schemas": ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
                  "id": "urn:ietf:params:scim:schemas:core:2.0:Group",
                  "name": "Group",
                  "attributes": [
                    { "name": "displayName", "type": "string",    "mutability": "readWrite", "required": false, "multiValued": false },
                    { "name": "members",     "type": "reference", "mutability": "readWrite", "required": false, "multiValued": true }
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

    private static final String USER_WITH_MEMBERSHIPS = """
            {
              "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"],
              "id": "user-1",
              "userName": "jdoe",
              "active": true,
              "groups": [
                { "value": "grp-1" },
                { "value": "grp-2" }
              ]
            }
            """;

    private static final String USER_LIST_RESPONSE = """
            {
              "schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
              "totalResults": 1,
              "Resources": [
            """
            + USER_WITH_MEMBERSHIPS
            + """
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
        @Override
        protected void initializeSchema(GroovySchemaLoader loader) {
        }

        @Override
        protected void initializeAuthorizationHandler(GroovyRestHandlerBuilder builder) {
        }

        @Override
        protected void initializeObjectClassHandler(GroovyScriptLoader builder) {
            builder.loadFromString(OPERATION_SCRIPT);
        }
    }

    @BeforeMethod
    public void setUp() {
        setUpWireMock();
        stubDiscoveryResponses();
    }

    @AfterMethod
    public void tearDown() {
        tearDownWireMock();
    }

    @Test
    public void membershipAddIsWrittenToGroupMembersNotToUser() {
        stubPatchGroup("grp-1", 204);

        var connector = initConnector();
        var applied = connector.updateDelta(new ObjectClass("User"), new Uid("user-1"),
                Set.of(addGroups(groupReference("grp-1"))),
                new OperationOptionsBuilder().build());

        // The membership change is reported as applied on the user ...
        assertTrue(applied.stream().anyMatch(delta -> "groups".equals(delta.getName())),
                "the groups delta must be reported as applied: " + applied);
        // ... and written to the group — never to the user resource.
        wireMockServer.verify(1, patchRequestedFor(urlEqualTo(GROUPS_ENDPOINT + "/grp-1"))
                .withHeader("Content-Type", containing("scim+json"))
                .withRequestBody(equalToJson("""
                        {
                          "schemas": ["%s"],
                          "Operations": [
                            { "op": "add", "path": "members", "value": [ { "value": "user-1" } ] }
                          ]
                        }
                        """.formatted(PATCH_OP_SCHEMA))));
        assertNoUserRequests();
    }

    @Test
    public void membershipRemoveUsesTheRfcFilterPath() {
        stubPatchGroup("grp-1", 204);

        var connector = initConnector();
        connector.updateDelta(new ObjectClass("User"), new Uid("user-1"),
                Set.of(removeGroups(groupReference("grp-1"))),
                new OperationOptionsBuilder().build());

        wireMockServer.verify(1, patchRequestedFor(urlEqualTo(GROUPS_ENDPOINT + "/grp-1"))
                .withRequestBody(equalToJson("""
                        {
                          "schemas": ["%s"],
                          "Operations": [
                            { "op": "remove", "path": "members[value eq \\"user-1\\"]" }
                          ]
                        }
                        """.formatted(PATCH_OP_SCHEMA))));
        assertNoUserRequests();
    }

    @Test
    public void mixedDeltaTouchesTheUserResourceOnlyForDirectAttributes() {
        stubPatchGroup("grp-1", 204);
        wireMockServer.stubFor(patch(urlEqualTo(SCIM_BASE_PATH + "/Users/user-1"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(USER_WITH_MEMBERSHIPS)));

        var connector = initConnector();
        var activeDelta = new AttributeDeltaBuilder().setName("active").addValueToReplace(true).build();
        var groupsDelta = addGroups(groupReference("grp-1"));
        var applied = connector.updateDelta(new ObjectClass("User"), new Uid("user-1"),
                Set.of(activeDelta, groupsDelta), new OperationOptionsBuilder().build());

        // The user PATCH carries only the directly-stored attribute.
        wireMockServer.verify(1, patchRequestedFor(urlEqualTo(SCIM_BASE_PATH + "/Users/user-1"))
                .withRequestBody(equalToJson("""
                        {
                          "schemas": ["%s"],
                          "Operations": [
                            { "op": "replace", "path": "active", "value": true }
                          ]
                        }
                        """.formatted(PATCH_OP_SCHEMA))));
        // The membership change went to the group.
        wireMockServer.verify(1, patchRequestedFor(urlEqualTo(GROUPS_ENDPOINT + "/grp-1"))
                .withRequestBody(matchingJsonPath("$.Operations[0].op", equalTo("add"))));
        // Both changes are reported as applied on the user.
        assertTrue(applied.stream().anyMatch(delta -> "active".equals(delta.getName())), "missing active: " + applied);
        assertTrue(applied.stream().anyMatch(delta -> "groups".equals(delta.getName())), "missing groups: " + applied);
    }

    @Test
    public void createAssignsMembershipsAfterTheUserIsCreated() {
        stubPatchGroup("grp-1", 204);
        stubPatchGroup("grp-2", 204);
        wireMockServer.stubFor(post(urlEqualTo(SCIM_BASE_PATH + "/Users"))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody("""
                                {
                                  "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"],
                                  "id": "user-9",
                                  "userName": "jdoe",
                                  "active": true
                                }
                                """)));

        var connector = initConnector();
        // userName is mapped to the ConnId NAME attribute by the built-in discovery rule.
        var createAttributes = Set.of(
                AttributeBuilder.build(Name.NAME, "jdoe"),
                AttributeBuilder.build("groups", List.of(groupReference("grp-1"), groupReference("grp-2"))));
        var uid = connector.create(new ObjectClass("User"), createAttributes,
                new OperationOptionsBuilder().build());

        assertEquals(uid.getUidValue(), "user-9");

        // The create body carries the writable attributes only — never the read-only 'groups'.
        var created = wireMockServer.findAll(postRequestedFor(urlEqualTo(SCIM_BASE_PATH + "/Users")));
        assertEquals(created.size(), 1);
        var body = created.getFirst().getBodyAsString();
        assertTrue(body.contains("userName"), "create body must carry userName: " + body);
        assertFalse(body.contains("groups"), "create body must not carry the routed 'groups' attribute: " + body);

        // ... and each referenced group gained the new user as a member.
        for (var group : List.of("grp-1", "grp-2")) {
            wireMockServer.verify(1, patchRequestedFor(urlEqualTo(GROUPS_ENDPOINT + "/" + group))
                    .withRequestBody(matchingJsonPath("$.Operations[0].op", equalTo("add")))
                    .withRequestBody(matchingJsonPath("$.Operations[0].path", equalTo("members")))
                    .withRequestBody(matchingJsonPath("$.Operations[0].value[0].value", equalTo("user-9"))));
        }
    }

    @Test
    public void replaceMembershipDiffsAgainstTheCurrentState() {
        // The server currently reports memberships {grp-1, grp-2}; the replacement set is {grp-2}.
        wireMockServer.stubFor(get(urlEqualTo(SCIM_BASE_PATH + "/Users/user-1"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(USER_WITH_MEMBERSHIPS)));
        wireMockServer.stubFor(get(urlPathEqualTo(SCIM_BASE_PATH + "/Users"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(USER_LIST_RESPONSE)));
        stubPatchGroup("grp-1", 204);

        var connector = initConnector();
        var applied = connector.updateDelta(new ObjectClass("User"), new Uid("user-1"),
                Set.of(replaceGroups(groupReference("grp-2"))),
                new OperationOptionsBuilder().build());

        // grp-1 dropped out of the membership set — the user is removed only from grp-1;
        // grp-2 stays a member and is not touched.
        wireMockServer.verify(1, patchRequestedFor(urlEqualTo(GROUPS_ENDPOINT + "/grp-1"))
                .withRequestBody(matchingJsonPath("$.Operations[0].op", equalTo("remove")))
                .withRequestBody(matchingJsonPath("$.Operations[0].path",
                        equalTo("members[value eq \"user-1\"]"))));
        wireMockServer.verify(0, patchRequestedFor(urlEqualTo(GROUPS_ENDPOINT + "/grp-2")));
        assertTrue(applied.stream().anyMatch(delta -> "groups".equals(delta.getName())),
                "the groups delta must be reported as applied: " + applied);
        // Only the read-back GET may touch the user resource — never a write.
        assertNoUserWrites();
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private ScriptConnector initConnector() {
        var connector = new ScriptConnector();
        connector.init(new TestConfiguration(wireMockServer.port()));
        return connector;
    }

    private void stubDiscoveryResponses() {
        wireMockServer.stubFor(get(urlEqualTo(SCHEMAS_ENDPOINT))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(SCHEMAS_RESPONSE)));
        wireMockServer.stubFor(get(urlEqualTo(RESOURCE_TYPES_ENDPOINT))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/scim+json")
                        .withBody(RESOURCE_TYPES_RESPONSE)));
    }

    private void stubPatchGroup(String groupId, int status) {
        wireMockServer.stubFor(patch(urlEqualTo(GROUPS_ENDPOINT + "/" + groupId))
                .willReturn(aResponse().withStatus(status)));
    }

    private static ConnectorObjectReference groupReference(String groupId) {
        return new ConnectorObjectReference(new ConnectorObjectIdentification(
                new ObjectClass("Group"), Set.of(new Uid(groupId))));
    }

    private static AttributeDelta addGroups(Object... references) {
        return new AttributeDeltaBuilder().setName("groups").addValueToAdd(references).build();
    }

    private static AttributeDelta removeGroups(Object... references) {
        return new AttributeDeltaBuilder().setName("groups").addValueToRemove(references).build();
    }

    private static AttributeDelta replaceGroups(Object... references) {
        return new AttributeDeltaBuilder().setName("groups").addValueToReplace(references).build();
    }

    /** No request writing to the user resource must happen for membership-only changes. */
    private void assertNoUserRequests() {
        assertNoUserWrites();
        var reads = wireMockServer.findAll(getRequestedFor(urlPathMatching(SCIM_BASE_PATH + "/Users.*")));
        assertTrue(reads.isEmpty(), "the user resource must not even be read: " + reads);
    }

    /**
     * No PATCH/POST to the user resource. GET reads are allowed here: the REPLACE translation
     * legitimately reads the source object to diff the current memberships.
     */
    private void assertNoUserWrites() {
        var writes = wireMockServer.findAll(patchRequestedFor(urlPathMatching(SCIM_BASE_PATH + "/Users.*")));
        writes.addAll(wireMockServer.findAll(postRequestedFor(urlPathMatching(SCIM_BASE_PATH + "/Users.*"))));
        assertTrue(writes.isEmpty(), "the user resource must not be written: " + writes);
    }
}
