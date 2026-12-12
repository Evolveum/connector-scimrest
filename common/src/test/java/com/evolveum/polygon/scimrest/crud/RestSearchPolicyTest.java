/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.crud;

import com.evolveum.polygon.scimrest.groovy.search.QueryValueBinding;
import com.evolveum.polygon.scimrest.impl.rest.JdkHttpRequestConverter;
import com.evolveum.polygon.scimrest.support.YamlOperationsConnector;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException;
import org.identityconnectors.framework.common.exceptions.PermissionDeniedException;
import org.identityconnectors.framework.common.objects.*;
import org.identityconnectors.framework.common.objects.filter.FilterBuilder;
import org.identityconnectors.framework.spi.SearchResultsHandler;
import org.testng.annotations.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.testng.Assert.*;

/** Native YAML-to-HTTP coverage. No generated connector code or custom search scripts. */
public class RestSearchPolicyTest extends ScriptedRestTest {
    private static final ObjectClass ACCOUNT = new ObjectClass("Account");

    private YamlOperationsConnector connector(String search) {
        return connector("""
                objectClass("Account") {
                    attribute("id") { jsonType "string" }
                    attribute("name") { jsonType "string" }
                    attribute("description") { jsonType "string" }
                }
                """, CONNID_SCHEMA_SCRIPT, "objectClasses:\n  Account:\n    search:\n" + search.indent(6));
    }

    private static final class Results implements SearchResultsHandler {
        final List<ConnectorObject> rows = new ArrayList<>();
        SearchResult result;
        public boolean handle(ConnectorObject row) { rows.add(row); return true; }
        public void handleResult(SearchResult value) { result = value; }
        List<String> ids() { return rows.stream().map(row -> row.getUid().getUidValue()).toList(); }
    }

    private static final String LINK = """
            endpoints:
              - path: accounts
                objectsPath: {type: JSON_POINTER, value: /items}
                request: {headers: {X-Scope: all}}
                supportedFilters:
                  - spec: {attribute: name, operator: eq}
                    request: {queryParameter: q}
                pagingSupport:
                  pageSize: 2
                  parameters:
                    offset: {in: query, name: start}
                    pageSize: {in: query, name: size}
                continuation: {header: Link, relation: next, maxPages: 4}
            """;
    private static final String CURSOR = """
            endpoints:
              - path: accounts
                binding:
                  responsePointer: /items
                  cursor: {parameter: after, nextPointer: /next, pageSize: 2, sizeParameter: limit}
            """;

    @Test
    public void shortAndEmptyPagesContinueAndCancellationStopsTransport() {
        var connector = connector(LINK);
        for (int start : List.of(0, 0, 3, 5, 0)) {
            var body = start == 3 ? "{\"items\":[]}" : "{\"items\":[{\"id\":\"" + start + "\",\"name\":\"a\"}]}";
            var link = start == 5 ? null : "</accounts?q=a&size=2&start=" + (start == 0 ? 3 : 5)
                    + ">; title=\"sparse, collection\"; rel=\"next\"";
            replies.add(new Reply(body, 200, link));
        }
        var filter = FilterBuilder.equalTo(new Name("a"));
        var result = new Results();
        connector.executeQuery(ACCOUNT, filter, result, new OperationOptionsBuilder().setPageSize(1).build());
        assertEquals(result.ids(), List.of("0"));
        assertEquals(result.result.getPagedResultsCookie(), "1");
        assertEquals(sent.size(), 1);
        connector.executeQuery(ACCOUNT, filter, result,
                new OperationOptionsBuilder().setPageSize(1).setPagedResultsCookie("1").build());
        assertEquals(result.ids(), List.of("0", "5"));
        assertNull(result.result.getPagedResultsCookie());
        connector.executeQuery(ACCOUNT, filter, row -> false, new OperationOptionsBuilder().build());
        assertEquals(sent.stream().map(r -> r.getQueryParameters().get("start")).toList(), List.of("0", "0", "3", "5", "0"));
        for (var request : sent) {
            assertEquals(request.getQueryParameters().get("q"), "a");
            assertEquals(request.getHeaders().get("X-Scope"), List.of("all"));
        }
    }

    @Test
    public void changedContinuationParametersFailBeforeRequest() {
        replies.add(new Reply("{\"items\":[]}", 200, "</accounts?q=changed&size=2&start=2>; rel=next"));
        expectThrows(ConnectorException.class, () -> search(connector(LINK), FilterBuilder.equalTo(new Name("a"))));
        assertEquals(sent.size(), 1);
    }

    @Test
    public void cursorHonorsRequestLimitAndCarriesOpaqueCookie() {
        var connector = connector(CURSOR);
        json("{\"items\":[{\"id\":\"a\",\"name\":\"A\"}],\"next\":\"a+/=\"}");
        json("{\"items\":[{\"id\":\"b\",\"name\":\"B\"}],\"next\":null}");
        var result = new Results();
        var options = new OperationOptionsBuilder().setPageSize(1);
        connector.executeQuery(ACCOUNT, null, result, options.build());
        assertEquals(result.result.getPagedResultsCookie(), "a+/=");
        connector.executeQuery(ACCOUNT, null, result, options.setPagedResultsCookie(result.result.getPagedResultsCookie()).build());
        assertEquals(result.ids(), List.of("a", "b"));
        assertEquals(sent.getFirst().getQueryParameters(), Map.of("limit", "1"));
        assertEquals(sent.getLast().getQueryParameters(), Map.of("limit", "1", "after", "a+/="));
        assertNull(result.result.getPagedResultsCookie());
    }

    @Test
    public void repeatedCursorIsAnIncompleteSearch() {
        json("{\"items\":[],\"next\":\"repeat\"}");
        json("{\"items\":[],\"next\":\"repeat\"}");
        expectThrows(ConnectorException.class, () -> search(connector(CURSOR), null));
        assertEquals(sent.size(), 2);
    }

    @Test
    public void oneResponseSupportsIdentifierListsAndLocalWindows() {
        var connector = connector("""
                endpoints:
                  - path: accounts
                    objectsPath: {type: JSON_POINTER, value: /keys}
                    binding: {unpaged: true, identifierList: true, emptyOn404: /errors}
                """);
        var body = "{\"keys\":[\"a\",\"b\",\"c\",\"d\"]}";
        json(body);
        json(body);
        var result = new Results();
        connector.executeQuery(ACCOUNT, null, result, new OperationOptionsBuilder().setPagedResultsOffset(2).setPageSize(2).build());
        assertEquals(result.ids(), List.of("b", "c"));
        assertEquals(result.result.getPagedResultsCookie(), "3");
        connector.executeQuery(ACCOUNT, null, result, new OperationOptionsBuilder().setPagedResultsCookie("3").setPageSize(2).build());
        assertEquals(result.ids(), List.of("b", "c", "d"));
        assertNull(result.result.getPagedResultsCookie());
        assertEquals(sent.size(), 2);
        assertTrue(sent.stream().allMatch(r -> r.getQueryParameters().isEmpty()));
        replies.add(new Reply("{\"errors\":[]}", 404, null));
        assertTrue(search(connector, null).isEmpty());
        replies.add(new Reply("{\"errors\":[\"wrong path\"]}", 404, null));
        expectThrows(ConnectorException.class, () -> search(connector, null));
    }

    @Test
    public void rowSelectionPrecedesWindowAndIdentityComesFromRequest() {
        var connector = connector("""
                endpoints:
                  - path: accounts
                    responseFormat: JSON_ARRAY
                    responseProjection: {selectRows: {pointer: /type, equals: human}}
                    binding: {unpaged: true}
                  - path: accounts/{id}
                    singleResult: true
                    supportedFilters:
                      - spec: {attribute: id, operator: eq}
                        request: {pathParameter: id}
                    responseProjection: {pointer: /account, requestPathIdentity: {field: id, case: lowercase}}
                """);
        json("""
                [{"id":"a","name":"A","type":"bot"},{"id":"b","name":"B","type":"human"},
                 {"id":"c","name":"C","type":"human"}]
                """);
        var result = new Results();
        connector.executeQuery(ACCOUNT, null, result, new OperationOptionsBuilder().build());
        assertEquals(result.ids(), List.of("b", "c"));
        json("{\"account\":{\"name\":\"A\"}}");
        var point = search(connector, FilterBuilder.equalTo(new Uid("A+B")));
        assertEquals(point.getFirst().getUid().getUidValue(), "a+b");
    }

    private static final String CLIENT_FILTER = """
            clientFilters: [{attribute: description, operator: eq}]
            endpoints:
              - path: accounts
                responseFormat: JSON_ARRAY
                binding: {unpaged: true}
            """;

    @Test
    public void clientFilterPreservesRequestedAttributeRegardlessOfCase() {
        var connector = connector(CLIENT_FILTER);
        json("""
                [{"id":"1","name":"A","description":"yes"},{"id":"2","name":"B","description":"no"}]
                """);
        var result = new Results();
        var filter = FilterBuilder.equalTo(AttributeBuilder.build("description", "yes"));
        var options = new OperationOptionsBuilder().setAttributesToGet("DESCRIPTION").setReturnDefaultAttributes(false);
        connector.executeQuery(ACCOUNT, filter, result, options.build());
        assertEquals(result.ids(), List.of("1"));
        assertEquals(result.rows.getFirst().getAttributeByName("description"), AttributeBuilder.build("description", "yes"));
    }

    @Test
    public void clientFilterCountsMatchesAndHidesInternalField() {
        var connector = connector(CLIENT_FILTER);
        json("""
                [{"id":"1","name":"A","description":"yes"},{"id":"2","name":"B","description":"no"},
                 {"id":"3","name":"C","description":"yes"},{"id":"4","name":"D","description":"yes"}]
                """);
        replies.add(replies.getFirst());
        var result = new Results();
        var filter = FilterBuilder.equalTo(AttributeBuilder.build("description", "yes"));
        var options = new OperationOptionsBuilder().setPageSize(1).setPagedResultsOffset(2).setAttributesToGet(Name.NAME);
        connector.executeQuery(ACCOUNT, filter, result, options.build());
        assertEquals(result.result.getPagedResultsCookie(), "2");
        connector.executeQuery(ACCOUNT, filter, result, options.setPagedResultsCookie("2").build());
        assertEquals(result.ids(), List.of("3", "4"));
        assertTrue(result.rows.stream().allMatch(row -> row.getAttributeByName("description") == null));
    }

    @Test
    public void authoritativeReadbackOverwritesStaleFieldsAndRejectsMissingFields() {
        var connector = connector("""
                attributeReadback:
                  method: POST
                  path: accounts/{id}/preview
                  fields: {description: /data/fresh}
                endpoints:
                  - path: accounts
                    responseFormat: JSON_ARRAY
                    binding: {unpaged: true}
                  - path: accounts/{id}
                    singleResult: true
                    supportedFilters:
                      - spec: {attribute: id, operator: eq}
                        request: {pathParameter: id}
                """);
        var row = "{\"id\":\"one\",\"name\":\"A\",\"description\":\"old\"}";
        for (var payload : List.of("[" + row + "]", row)) {
            json(payload);
            json("{\"data\":{\"fresh\":\"new\"}}");
        }
        for (var results : List.of(search(connector, null), search(connector, FilterBuilder.equalTo(new Uid("one"))))) {
            var record = results.getFirst();
            assertEquals(record.getName().getNameValue(), "A");
            assertEquals(record.getAttributeByName("description").getValue(), List.of("new"));
        }
        var request = sent.getLast();
        assertEquals(new JdkHttpRequestConverter().convert(request).uri().getPath(), "/accounts/one/preview");
        assertEquals(request.getHttpMethod().name(), "POST");
        assertEquals(new String(request.getBody(), StandardCharsets.UTF_8), "{}");
        json("[" + row + "]");
        json("{}");
        expectThrows(ConnectorException.class, () -> search(connector, null));
    }

    @Test
    public void queryEncodingUsesLiteralsAndTypedReferences() {
        var connector = connector("""
                endpoints:
                  - path: accounts
                    responseFormat: JSON_ARRAY
                    supportedFilters:
                      - spec: {attribute: name, operator: eq}
                        request: {queryParameter: {name: filters, json: [{value: {$value: true}}]}}
                      - spec: {attribute: name, operator: contains}
                        request:
                          queryParameter:
                            name: search
                            text: {prefix: 'name=', suffix: '^order', encoding: {escape: {'^': '^^'}, rejectCodePoints: [10]}}
                """);
        json("[]");
        search(connector, FilterBuilder.equalTo(new Name("a\"b")));
        assertEquals(sent.getLast().getQueryParameters().get("filters"), "[{\"value\":\"a\\\"b\"}]");
        json("[]");
        search(connector, FilterBuilder.contains(new Name("a^b")));
        assertEquals(sent.getLast().getQueryParameters().get("search"), "name=a^^b^order");
        expectThrows(InvalidAttributeValueException.class, () -> search(connector, FilterBuilder.contains(new Name("a\nb"))));
        var param = new QueryValueBinding.Parameter("q", "reference-uid", Map.of("id", Map.of("$value", true)), null);
        var ref = new ConnectorObjectReference(new ConnectorObjectBuilder().setObjectClass(ACCOUNT).setUid("a+b").buildIdentification());
        assertEquals(param.encode(ref), "{\"id\":\"a+b\"}");
        expectThrows(InvalidAttributeValueException.class, () -> param.encode("a+b"));
    }

    @Test
    public void exactUidReadAndFullListCanShareAPath() {
        var connector = connector("""
                endpoints:
                  - path: accounts
                    emptyFilterSupported: true
                    responseFormat: JSON_ARRAY
                    binding: {unpaged: true}
                  - path: accounts
                    emptyFilterSupported: false
                    responseFormat: JSON_ARRAY
                    binding: {unpaged: true, uidQueryParameter: userId, exactUidPointer: /id, responsePointer: ''}
                    supportedFilters:
                      - spec: {attribute: id, operator: eq}
                        request: {queryParameter: userId}
                    responseProjection: {selectRows: {pointer: /source, equals: default}}
                """);
        json("[{\"id\":\"a\",\"name\":\"A\"}]");
        assertEquals(search(connector, null).size(), 1);
        assertTrue(sent.getFirst().getQueryParameters().isEmpty());
        json("""
                [{"id":"a","name":"wrong domain","source":"external"},
                 {"id":"ab","name":"wrong id","source":"default"},
                 {"id":"a","name":"A","source":"default"}]
                """);
        var filter = FilterBuilder.equalTo(new Uid("a"));
        var result = search(connector, filter);
        assertEquals(result.size(), 1);
        assertEquals(result.getFirst().getName().getNameValue(), "A");
        assertEquals(sent.getLast().getQueryParameters(), Map.of("userId", "a"));
        json("""
                [{"id":"a","name":"A","source":"default"},{"id":"a","name":"duplicate","source":"default"}]
                """);
        expectThrows(ConnectorException.class, () -> search(connector, filter));
    }

    @Test
    public void mappedResponseUsesApplicationCodeOnHttpFailures() {
        var connector = connector("""
                endpoints:
                  - path: accounts
                    responseMapping:
                      codePointer: /code
                      successCodes: [100]
                      errors: {permissionDenied: [997]}
                      pointer: /items
                """);
        replies.add(new Reply("{\"code\":997}", 400, null));
        expectThrows(PermissionDeniedException.class, () -> search(connector, null));
        json("{\"code\":100,\"items\":[{\"id\":\"one\",\"name\":\"A\"}]}");
        assertEquals(search(connector, null).getFirst().getUid().getUidValue(), "one");
    }

    @Test
    public void emptyRootPointerPreservesAnExplicitExtractor() {
        var connector = connector("""
                endpoints:
                  - path: accounts
                    responseFormat: JSON_ARRAY
                    binding: {unpaged: true, responsePointer: ''}
                    objectExtractor: |
                      def rows = response.body().deepCopy()
                      rows.each { it.put("name", "projected") }
                      return rows
                """);
        json("[{\"id\":\"a\",\"name\":\"before\"}]");
        assertEquals(search(connector, null).getFirst().getName().getNameValue(), "projected");
    }

    @Test
    public void collectionMustBeAnArrayAndCursorBudgetIsEnforced() {
        var connector = connector("""
                endpoints:
                  - path: accounts
                    objectsPath: {type: JSON_POINTER, value: /items}
                    binding:
                      cursor: {parameter: after, nextPointer: /next, pageSize: 2, sizeParameter: limit, maxPages: 1}
                """);
        json("{}");
        expectThrows(ConnectorException.class, () -> search(connector, null));
        json("{\"items\":{\"id\":\"a\",\"name\":\"A\"}}");
        expectThrows(ConnectorException.class, () -> search(connector, null));
        json("{\"items\":[],\"next\":\"second\"}");
        expectThrows(ConnectorException.class, () -> search(connector, null));
        assertEquals(sent.size(), 3);
    }

    @Test
    public void referenceProjectionShapesArraySegmentsAndRelativeLinksBeforeUidMapping() {
        var connector = connector("""
                objectClass("Account") {
                    attribute("id") { jsonType "string" }
                    attribute("name") { jsonType "string" }
                    reference("groups") {
                        objectClass "Group"
                        multiValued true
                        json {
                            path attribute("groups")
                            referenceBy { uidFrom "href" }
                        }
                    }
                    reference("owner") {
                        objectClass "Group"
                        json {
                            path attribute("owner")
                            referenceBy { uidFrom "href" }
                        }
                    }
                }
                objectClass("Group") { attribute("id") { jsonType "string" } }
                """, CONNID_SCHEMA_SCRIPT, """
                objectClasses:
                  Account:
                    search:
                      endpoints:
                        - path: accounts
                          objectsPath: {type: JSON_POINTER, value: /items}
                          binding: {unpaged: true}
                          referenceProjections:
                            - {field: groups, kind: array, path: /actors, optionalUid: href}
                            - {field: groups, kind: segment, path: /groups, uid: href}
                            - {field: owner, kind: link, path: /owner, uid: href}
                """);
        json("""
                {"items":[{"id":"a","name":"A","owner":{"href":"/groups/admin"},
                  "actors":[{"groups":{"href":"/groups/one"}},{"users":{"href":"/users/two"}},
                            {"groups":{}},{"groups":{"href":" "}},{"groups":{"href":"/groups/three"}}]}]}
                """);
        var result = search(connector, null).getFirst();
        assertEquals(referenceUids(result, "groups"), List.of("one", "three"));
        assertEquals(referenceUids(result, "owner"), List.of("http://localhost:1/groups/admin"));
        json("{\"items\":[{\"id\":\"a\",\"name\":\"A\",\"actors\":{}}]}");
        expectThrows(ConnectorException.class, () -> search(connector, null));
    }

    private static List<String> referenceUids(ConnectorObject row, String name) {
        return row.getAttributeByName(name).getValue().stream()
                .map(ConnectorObjectReference.class::cast)
                .map(ref -> AttributeUtil.getUidAttribute(ref.getValue().getAttributes()).getUidValue())
                .toList();
    }
}
