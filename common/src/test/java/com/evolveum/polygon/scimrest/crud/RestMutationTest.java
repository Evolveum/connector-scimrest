/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.scimrest.crud;

import com.evolveum.polygon.conndev.spi.PartialOperationException;
import com.evolveum.polygon.conndev.spi.UncertainOperationException;
import com.evolveum.polygon.scimrest.groovy.api.HttpMethod;
import com.evolveum.polygon.scimrest.support.YamlOperationsConnector;
import org.identityconnectors.framework.common.exceptions.*;
import org.identityconnectors.framework.common.objects.*;
import org.identityconnectors.framework.common.objects.filter.FilterBuilder;
import org.testng.annotations.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.testng.Assert.*;

/** Exercises binding, routing, serialization and recovery semantics with scripted HTTP replies. */
public class RestMutationTest extends ScriptedRestTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ObjectClass ACCOUNT = new ObjectClass("Account");
    private static final OperationOptions OPTIONS = new OperationOptionsBuilder().build();
    private static final String SCHEMA = """
            objectClass("Account") {
                attribute("id") { jsonType "string" }
                attribute("name") { jsonType "string" }
                attribute("description") { jsonType "string" }
                attribute("comment") { jsonType "string"; json { clearValue "" } }
            }
            """;

    private YamlOperationsConnector fixture(String operations) {
        return connector(SCHEMA, CONNID_SCHEMA_SCRIPT, "objectClasses:\n  Account:\n" + operations.indent(4));
    }

    private static ConnectorObjectReference ref(String type, String uid) {
        return new ConnectorObjectReference(new ConnectorObjectIdentification(new ObjectClass(type), Set.of(new Uid(uid))));
    }

    @Test
    public void namedCreateAndDynamicQueryUid() {
        var connector = fixture("""
                create:
                  endpoints:
                    - method: POST
                      path: users/{id}
                      namePathCreate: lowercase
                      request: {contentType: application/json}
                delete:
                  endpoints:
                    - method: DELETE
                      path: users
                      request: {queryParameters: {accountId: '{id}', active: 'true'}}
                      uidQueryParameter: accountId
                """);
        replies.add(new Reply("", 404, null));
        replies.add(new Reply("", 204, null));
        assertEquals(connector.create(ACCOUNT, Set.of(new Name("one two")), OPTIONS).getUidValue(), "one two");
        assertEquals(sent.getFirst().getHttpMethod(), HttpMethod.GET);
        assertEquals(sent.get(1).getApiEndpoint(), "users/one%20two");
        expectThrows(InvalidAttributeValueException.class, () -> connector.create(ACCOUNT, Set.of(new Name("Mixed")), OPTIONS));
        replies.add(new Reply("", 204, null));
        connector.delete(ACCOUNT, new Uid("a/b +"), OPTIONS);
        assertEquals(sent.getLast().getQueryParameters(), Map.of("accountId", "a/b +", "active", "true"));
        assertEquals(sent.size(), 3);
    }

    @Test
    public void readMergePreservesUnchangedFieldsAndDistinguishesClears() {
        var connector = fixture("""
                search:
                  endpoints:
                    - path: accounts/{id}
                      singleResult: true
                      supportedFilters:
                        - spec: {attribute: id, operator: eq}
                          request: {pathParameter: id}
                update:
                  endpoints:
                    - method: PUT
                      path: accounts/{id}
                      updateMode: readMerge
                      supportedAttributes: [name, description, comment]
                      request: {contentType: application/json}
                """);
        json("""
                {"id":"1","name":"kept","description":"old","comment":"text"}
                """);
        json("""
                {"id":"1","name":"kept"}
                """);
        connector.updateDelta(ACCOUNT, new Uid("1"), Set.of(AttributeDeltaBuilder.build("description", List.of()),
                AttributeDeltaBuilder.build("comment", List.of())), OPTIONS);
        assertTrue(JSON.readTree(sent.getLast().getBody()).equals(JSON.readTree("""
                {"name":"kept","description":null,"comment":""}
                """)), new String(sent.getLast().getBody(), StandardCharsets.UTF_8));
    }

    @Test
    public void projectNestedFieldsAndRetainSubmittedNameOnlyIfOmitted() {
        var connector = fixture("""
                create:
                  jsonMapping:
                    path: accounts
                    method: POST
                    fields: {__NAME__: /account/user}
                    constants: {/account/enabled: true}
                    responsePointer: /result
                """);
        json("""
                {"result":{"id":"99"}}
                """);
        assertEquals(connector.create(ACCOUNT, Set.of(new Name("alice")), OPTIONS).getUidValue(), "99");
        assertTrue(JSON.readTree(sent.getLast().getBody()).equals(JSON.readTree("""
                {"account":{"user":"alice","enabled":true}}
                """)), new String(sent.getLast().getBody(), StandardCharsets.UTF_8));
        json("""
                {"result":{"id":"99","name":""}}
                """);
        expectThrows(UncertainOperationException.class, () -> connector.create(ACCOUNT, Set.of(new Name("alice")), OPTIONS));
    }

    @Test
    public void mappedFormAndApplicationStatus() {
        var connector = fixture("""
                create:
                  mapped:
                    path: accounts
                    method: POST
                    identity: __NAME__
                    fields: {__NAME__: user}
                    response: {codePointer: /meta/code, successCodes: [100], errors: {alreadyExists: [102]}}
                delete:
                  mapped:
                    path: accounts/{id}
                    method: DELETE
                    response: {codePointer: /meta/code, successCodes: [100], errors: {unknownUid: [103]}}
                """);
        json("""
                {"meta":{"code":100}}
                """);
        assertEquals(connector.create(ACCOUNT, Set.of(new Name("a+b")), OPTIONS).getUidValue(), "a+b");
        assertEquals(new String(sent.getFirst().getBody(), StandardCharsets.UTF_8), "user=a%2Bb");
        json("""
                {"meta":{"code":102}}
                """);
        expectThrows(AlreadyExistsException.class, () -> connector.create(ACCOUNT, Set.of(new Name("a+b")), OPTIONS));
        replies.add(new Reply("{\"meta\":{\"code\":103}}", 400, null));
        expectThrows(UnknownUidException.class, () -> connector.delete(ACCOUNT, new Uid("a+b"), OPTIONS));
        assertEquals(sent.getLast().getApiEndpoint(), "accounts/a%2Bb");
    }

    @Test
    public void replaceCollectionAfterExactLookupAndSkipUnchanged() {
        var connector = fixture("""
                collectionReplacement:
                  attribute: roles
                  targetType: Role
                  minItems: 1
                  read: {path: users, query: {userId: '{id}'}, match: {userId: '{id}'}, collection: roles}
                  write: {path: 'users/{id}', method: PUT, collection: roles, preserveObject: true, statuses: [204]}
                """);
        json("""
                [{"userId":"1","roles":["x"]},{"userId":"2","roles":["y"],"enabled":true}]
                """);
        replies.add(new Reply("", 204, null));
        var delta = AttributeDeltaBuilder.build("roles", List.of(ref("Role", "x")));
        connector.updateDelta(ACCOUNT, new Uid("2"), Set.of(delta), OPTIONS);
        assertEquals(sent.getFirst().getQueryParameters(), Map.of("userId", "2"));
        assertTrue(JSON.readTree(sent.getLast().getBody()).equals(JSON.readTree("""
                {"userId":"2","roles":["x"],"enabled":true}
                """)), new String(sent.getLast().getBody(), StandardCharsets.UTF_8));
        json("""
                [{"userId":"2","roles":["x"]}]
                """);
        connector.updateDelta(ACCOUNT, new Uid("2"), Set.of(delta), OPTIONS);
        assertEquals(sent.size(), 3);
        expectThrows(InvalidAttributeValueException.class, () -> connector.updateDelta(ACCOUNT, new Uid("2"),
                Set.of(AttributeDeltaBuilder.build("roles", List.of(ref("Wrong", "x")))), OPTIONS));
        assertEquals(sent.size(), 3);
    }

    @Test
    public void directMembershipsReadToCompletionBeforeWriting() {
        var connector = fixture("""
                update:
                  directMemberships:
                    members:
                      targetType: User
                      lookup:
                        path: /members
                        query: {owner: '{uid}'}
                        valuePointer: /user
                        paging: {strategy: offset, sizeParameter: limit, positionParameter: offset, pageSize: 1}
                      remove: {path: /member, method: DELETE, uidQueryParameter: owner, parameter: user, parameterLocation: query, successStatus: 204}
                      add: {path: /member, method: POST, uidQueryParameter: owner, parameter: user, parameterLocation: json, successStatus: 201}
                """);
        json("""
                [{"user":"a"}]
                """);
        json("[]");
        replies.add(new Reply("", 204, null));
        replies.add(new Reply("", 500, null));
        var delta = AttributeDeltaBuilder.build("members", List.of(ref("User", "b")));
        expectThrows(PartialOperationException.class, () -> connector.updateDelta(ACCOUNT, new Uid("2"), Set.of(delta), OPTIONS));
        assertEquals(sent.get(1).getQueryParameters().get("offset"), "1");
        assertEquals(sent.get(2).getQueryParameters(), Map.of("owner", "2", "user", "a"));
        assertEquals(JSON.readTree(sent.getLast().getBody()).path("user").asString(), "b");
    }

    @Test
    public void scopedSearchAndUpdateCheckParentAndLocalId() {
        var connector = fixture("""
                scopedResource:
                  collectionPath: 'projects/{parent}/members'
                  idPointer: /id
                  namePointer: /name
                  namePointers: [/name]
                  parent: {attribute: project, objectType: Project, pointer: /project}
                  member: {attribute: user, objectType: User, pointer: /user}
                  write: {attribute: role, pointer: /role, minimum: 1, maximum: 3}
                """);
        var uid = new Uid("14:8");
        String row = """
                {"id":8,"name":"alice","project":14,"user":32,"role":1}
                """;
        json(row);
        var results = new ArrayList<ConnectorObject>();
        connector.executeQuery(ACCOUNT, FilterBuilder.equalTo(uid), results::add, OPTIONS);
        assertEquals(results.getFirst().getUid(), uid);
        json(row);
        replies.add(new Reply("", 204, null));
        connector.updateDelta(ACCOUNT, uid, Set.of(AttributeDeltaBuilder.build("role", List.of(2))), OPTIONS);
        assertEquals(sent.getLast().getApiEndpoint(), "projects/14/members/8");
        assertEquals(JSON.readTree(sent.getLast().getBody()).path("role").asInt(), 2);
        json(row);
        expectThrows(ConnectorException.class, () -> connector.delete(ACCOUNT, new Uid("15:8"), OPTIONS));
        assertEquals(sent.getLast().getHttpMethod(), HttpMethod.GET);
    }

    @Test
    public void nestedResponseMappingPreservesEnvelopeValidationAndEscapedIdentity() {
        var connector = fixture("""
                search:
                  endpoints:
                    - path: accounts
                      responseFormat: JSON_OBJECT
                      emptyFilterSupported: true
                      responseMapping:
                        pointer: /data
                        codePointer: /meta/code
                        successCodes: [100]
                        shape: identifiers
                        uidPointer: /id
                        namePointer: /name
                    - path: accounts/{id}
                      responseFormat: JSON_OBJECT
                      singleResult: true
                      supportedFilters:
                        - spec: {attribute: id, operator: eq}
                          request: {pathParameter: id}
                      responseMapping:
                        pointer: /data
                        codePointer: /meta/code
                        successCodes: [100]
                        statusPointer: /meta/status
                        successStatus: ok
                        failureStatus: failure
                        single: true
                        identityFromRequest: true
                        uidPointer: /id
                        namePointer: /name
                """);
        json("""
                {"meta":{"code":100},"data":["alice","bob"]}
                """);
        var rows = new ArrayList<ConnectorObject>();
        connector.executeQuery(ACCOUNT, null, rows::add, OPTIONS);
        assertEquals(rows.stream().map(row -> row.getName().getNameValue()).toList(), List.of("alice", "bob"));
        json("""
                {"meta":{"code":100,"status":"ok"},"data":{}}
                """);
        var byUid = FilterBuilder.equalTo(new Uid("a+b"));
        connector.executeQuery(ACCOUNT, byUid, rows::add, OPTIONS);
        assertEquals(rows.getLast().getUid().getUidValue(), "a+b");
        json("""
                {"meta":{"code":100,"status":"ok"},"data":{"id":"other"}}
                """);
        expectThrows(ConnectorException.class, () -> connector.executeQuery(ACCOUNT, byUid, rows::add, OPTIONS));
        json("""
                {"meta":{"code":100,"status":"failure"},"data":{}}
                """);
        expectThrows(ConnectorException.class, () -> connector.executeQuery(ACCOUNT, byUid, rows::add, OPTIONS));
        assertEquals(rows.size(), 3);
    }

    @Test
    public void mixedMappedUpdatesSendScalarThenActionAndReportPartialFailure() {
        var connector = fixture("""
                update:
                  mapped:
                    path: accounts/{id}
                    method: PUT
                    mode: keyValue
                    keyParameter: key
                    valueParameter: value
                    fields: {description: profile}
                    response: {codePointer: /code, successCodes: [100]}
                    actions:
                      - attribute: active
                        value: true
                        path: accounts/{id}/enable
                        method: PUT
                        response: {codePointer: /code, successCodes: [100]}
                """);
        json("{\"code\":100}");
        json("{\"code\":400}");
        var changes = Set.of(AttributeDeltaBuilder.build("description", List.of("a+b")),
                AttributeDeltaBuilder.build("active", List.of(true)));
        expectThrows(PartialOperationException.class, () -> connector.updateDelta(ACCOUNT, new Uid("1"), changes, OPTIONS));
        String form = new String(sent.getFirst().getBody(), StandardCharsets.UTF_8);
        assertEquals(Set.of(form.split("&")), Set.of("key=profile", "value=a%2Bb"));
        assertEquals(sent.getLast().getApiEndpoint(), "accounts/1/enable");
        assertEquals(sent.size(), 2);
    }

    @Test
    public void rejectUndersizedCreateBeforeTransport() {
        var connector = fixture("""
                collectionReplacement:
                  create: {attribute: description}
                  attribute: roles
                  targetType: Role
                  minItems: 2
                  read: {path: 'users/{id}', collection: roles}
                  write: {path: 'users/{id}', method: PUT, collection: roles}
                create:
                  endpoints:
                    - path: accounts
                      method: POST
                      request: {contentType: application/json}
                """);
        expectThrows(InvalidAttributeValueException.class, () -> connector.create(ACCOUNT,
                Set.of(new Name("one"), AttributeBuilder.build("description", "one")), OPTIONS));
        assertTrue(sent.isEmpty());
    }

    private static final String JOINS = """
            update:
              relationshipWrite:
                path: accounts/{id}
                method: PATCH
                attributes: {description: /description}
                memberships:
                  groups:
                    targetType: Group
                    idField: link
                    sourceField: user
                    targetField: group
                    lookup: {path: /links, query: {filter: 'user={uid}'}, responsePointer: /result}
                    batch:
                      path: /batch
                      maxRequests: 2
                      bodyEncoding: base64
                      request: {items: requests, id: id, method: method, url: url, body: body}
                      response: {items: serviced, id: id, status: status, empty: [pending]}
            """;

    @Test
    public void joinsHandleUnorderedBatchAndNeverReplayIncompleteResponses() {
        var connector = fixture(JOINS);
        var delta = AttributeDeltaBuilder.build("groups", List.of(ref("Group", "b")));
        json("""
                {"result":[{"link":"old/id","user":"1","group":"a"}]}
                """);
        json("""
                {"serviced":[{"id":"1","status":201},{"id":"0","status":204}],"pending":[]}
                """);
        connector.updateDelta(ACCOUNT, new Uid("1"), Set.of(delta), OPTIONS);
        assertEquals(sent.getFirst().getQueryParameters(), Map.of("filter", "user=1"));
        var batch = JSON.readTree(sent.getLast().getBody()).path("requests");
        assertEquals(batch.at("/0/url").asString(), "/links/old%2Fid");
        assertEquals(JSON.readTree(Base64.getDecoder().decode(batch.at("/1/body").asString())).path("group").asString(), "b");
        json("""
                {"result":[]}
                """);
        json("""
                {"serviced":[],"pending":[]}
                """);
        expectThrows(UncertainOperationException.class, () -> connector.updateDelta(ACCOUNT, new Uid("1"), Set.of(delta), OPTIONS));
        assertEquals(sent.size(), 4);
    }

    @Test
    public void mismatchedScalarResponsePreventsDeferredMembershipWrites() {
        var connector = fixture(JOINS);
        var changes = Set.of(AttributeDeltaBuilder.build("groups", List.of(ref("Group", "b"))),
                AttributeDeltaBuilder.build("description", List.of("changed")));
        json("{\"result\":[]}");
        json("{\"id\":\"other\",\"name\":\"a\"}");
        expectThrows(UncertainOperationException.class, () -> connector.updateDelta(ACCOUNT, new Uid("1"), changes, OPTIONS));
        assertEquals(sent.size(), 2);
        assertEquals(sent.getLast().getHttpMethod(), HttpMethod.PATCH);
    }
}
