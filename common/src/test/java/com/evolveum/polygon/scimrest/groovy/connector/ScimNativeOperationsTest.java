/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.groovy.connector;

import com.evolveum.polygon.conndev.concepts.RetrievableContext;
import com.evolveum.polygon.conndev.groovy.GroovySchemaLoader;
import com.evolveum.polygon.conndev.groovy.GroovyScriptLoader;
import com.evolveum.polygon.scimrest.api.AuthorizationCustomizer;
import com.evolveum.polygon.scimrest.config.ScimClientConfiguration;
import com.evolveum.polygon.scimrest.groovy.handler.GroovyRestHandlerBuilder;
import com.evolveum.polygon.conndev.groovy.BaseGroovyConnectorConfiguration;
import com.evolveum.polygon.scimrest.groovy.schema.SchemaDefinitionLoader;
import com.evolveum.polygon.scimrest.impl.scim.ScimContext;
import com.evolveum.polygon.scimrest.yaml.YamlRestHandlerLoader;
import com.unboundid.scim2.client.ScimService;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientRequestFilter;
import jakarta.ws.rs.core.Response;
import org.identityconnectors.framework.api.operations.CreateApiOp;
import org.identityconnectors.framework.api.operations.DeleteApiOp;
import org.identityconnectors.framework.api.operations.SearchApiOp;
import org.identityconnectors.framework.api.operations.UpdateDeltaApiOp;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.objects.*;
import org.identityconnectors.framework.common.objects.filter.FilterBuilder;
import org.testng.annotations.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.testng.Assert.*;

/** Exercise discovery, declaration binding and SDK request/response handling without a server. */
public class ScimNativeOperationsTest {
    private static final ObjectClass USER = new ObjectClass("User");
    private static final String SCHEMA = """
            objectClasses:
              User:
                scim: {name: User, onlyExplicitlyListed: true}
                attributes:
                  id: {connId: {name: UID, type: String}, scim: {path: id, type: string}}
                  userName: {connId: {name: NAME, type: String}, scim: {path: userName, type: string}}
                  active: {connId: {name: ENABLE, type: Boolean}, scim: {path: active, type: boolean}}
                  emails: {connId: {name: addresses, type: String}, scim: {path: emails.value, type: string}, multiValued: true}
            """;
    private static final String OPERATIONS = """
            objectClasses:
              User:
                search:
                  scim:
                    pageSize: 2
                    limitations: {emptyFilterSupported: true, supportedFilters: ['id eq ?', 'userName co ?']}
                create: {scim: {}}
                update: {scim: {patch: {supportedAttributes: [emails, active, userName]}}}
                delete: {scim: {}}
            """;
    private static final String URN = "urn:ietf:params:scim:schemas:core:2.0:User";

    private static String list(int total, int start, String rows) {
        return """
                {"schemas":["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
                "totalResults":%d,"startIndex":%d,"Resources":[%s]}
                """.formatted(total, start, rows);
    }

    private static String row(int i) {
        return """
                {"schemas":["%s"],"id":"%d","userName":"name%d","active":true,
                "emails":[{"value":"work"},{"value":"home"}]}
                """.formatted(URN, i, i);
    }

    private static class ScimOnly extends BaseGroovyConnectorConfiguration implements ScimClientConfiguration {
        @Override public String getScimBaseUrl() { return "https://example.invalid/scim"; }
    }

    private static class Fixture extends AbstractGroovyRestConnector implements AutoCloseable {
        private final List<String> queries = new ArrayList<>();
        private final String schemaDeclaration;
        private final String operations;
        private String patch;
        private String post;
        private int probes;

        Fixture(String operations) {
            this(SCHEMA, operations);
        }

        Fixture(String schemaDeclaration, String operations) {
            super(false);
            this.schemaDeclaration = schemaDeclaration;
            this.operations = operations;
            var config = new ScimOnly();
            init(config);
            context = new RestConnectorContext(config) {
                private ScimContext client;

                @Override public void initializeScim(AuthorizationCustomizer<ScimClientConfiguration> auth) {
                    client = new ScimContext(this, config, false, auth) {
                        @Override public ScimService scimClient() {
                            return new ScimService(httpClient().target(scimBaseUrl()));
                        }
                    };
                    client.httpClient().register((ClientRequestFilter) Fixture.this::respond);
                }

                @Override public ScimContext scim() { return client; }
                @Override boolean isScimEnabled() { return client != null; }
                @Override public <T extends RetrievableContext> T getUnchecked(Class<T> type) {
                    return type == ScimContext.class ? type.cast(client) : super.getUnchecked(type);
                }
            };
        }

        private void respond(ClientRequestContext request) {
            String path = request.getUri().getPath();
            String body;
            if (path.endsWith("/Schemas")) {
                probes++;
                body = list(2, 1, """
                        {"schemas":["urn:ietf:params:scim:schemas:core:2.0:Schema"],"id":"%s","name":"User",
                         "attributes":[{"name":"userName","type":"string","required":true},
                         {"name":"groups","type":"complex","multiValued":true,"subAttributes":[{"name":"value","type":"string"}]},
                         {"name":"active","type":"string"},{"name":"emails","type":"complex","multiValued":true,
                         "subAttributes":[{"name":"value","type":"string"}]}]},
                        {"schemas":["urn:ietf:params:scim:schemas:core:2.0:Schema"],
                         "id":"urn:ietf:params:scim:schemas:core:2.0:Group","name":"Group",
                         "attributes":[{"name":"displayName","type":"string","required":true}]}
                        """.formatted(URN));
            } else if (path.endsWith("/ResourceTypes")) {
                body = list(2, 1, """
                        {"schemas":["urn:ietf:params:scim:schemas:core:2.0:ResourceType"],"id":"User",
                         "name":"User","endpoint":"/Users","schema":"%s"},
                        {"schemas":["urn:ietf:params:scim:schemas:core:2.0:ResourceType"],"id":"Group",
                         "name":"Group","endpoint":"/Groups","schema":"urn:ietf:params:scim:schemas:core:2.0:Group"}
                        """.formatted(URN));
            } else if (request.getMethod().equals("PATCH")) {
                patch = request.getEntity().toString();
                request.abortWith(Response.noContent().build());
                return;
            } else if (request.getMethod().equals("POST")) {
                post = request.getEntity().toString();
                body = row(9);
            } else if (path.endsWith("/Users")) {
                String query = request.getUri().getQuery();
                queries.add(query);
                body = query.contains("startIndex=1") ? list(3, 1, row(1) + "," + row(2)) : list(3, 3, row(3));
            } else {
                assertTrue(path.endsWith("/Users/1"), path);
                body = row(1);
            }
            request.abortWith(Response.ok(body, "application/json").build());
        }

        @Override protected void initializeSchema(GroovySchemaLoader loader) {
            if (schemaDeclaration != null) {
                ((SchemaDefinitionLoader) loader).loadFromString("schema.yaml", schemaDeclaration);
            }
        }

        @Override protected void initializeAuthorizationHandler(GroovyRestHandlerBuilder builder) { }

        @Override protected void initializeObjectClassHandler(GroovyScriptLoader loader) {
            if (operations == null) return;
            new YamlRestHandlerLoader((GroovyRestHandlerBuilder) loader, getConfiguration().groovyContext())
                    .loadFromString(operations);
        }

        @Override public void close() {
            if (context.scim() != null) {
                context.scim().httpClient().close();
            }
            dispose();
        }
    }

    @Test
    public void searchPagesUseOffsetsAndHonorCancellation() {
        try (var connector = new Fixture(OPERATIONS)) {
            connector.test();
            connector.test();
            assertEquals(connector.probes, 2);
            var results = new ArrayList<ConnectorObject>();
            connector.executeQuery(USER, null, results::add, null);
            assertEquals(results.stream().map(x -> x.getUid().getUidValue()).toList(), List.of("1", "2", "3"));
            assertEquals(connector.queries.size(), 2);
            assertTrue(connector.queries.get(0).contains("count=2"));
            assertTrue(connector.queries.get(1).contains("startIndex=3"));
            assertEquals(results.getFirst().getAttributeByName("addresses").getValue(), List.of("work", "home"));
            assertEquals(results.getFirst().getAttributeByName(OperationalAttributes.ENABLE_NAME).getValue(), List.of(true));
            connector.queries.clear();
            results.clear();
            connector.executeQuery(USER, null, obj -> { results.add(obj); return false; }, null);
            assertEquals(results.size(), 1);
            assertEquals(connector.queries.size(), 1);
        }
    }

    @Test
    public void resourceReadsAndWritesKeepDynamicFieldsAndArrayShape() {
        try (var connector = new Fixture(OPERATIONS)) {
            var results = new ArrayList<ConnectorObject>();
            connector.executeQuery(USER, FilterBuilder.equalTo(new Uid("1")), results::add, null);
            assertEquals(results.getFirst().getName().getNameValue(), "name1");
            var uid = connector.create(USER, Set.of(new Name("name9"), AttributeBuilder.build("addresses", "home")), null);
            assertEquals(uid.getUidValue(), "9");
            var mapper = JsonMapper.builder().build();
            assertEquals(mapper.readTree(connector.post).at("/emails/0/value").asString(), "home");
            var change = new AttributeDeltaBuilder().setName("addresses").addValueToRemove("o\"ld").addValueToAdd("new").build();
            var effects = connector.updateDelta(USER, uid, Set.of(change), null);
            assertTrue(effects.isEmpty());
            var patch = mapper.readTree(connector.patch).get("Operations");
            assertEquals(patch.size(), 2);
            assertEquals(patch.get(0).get("path").asString(), "emails[value eq \"o\\\"ld\"]");
            assertFalse(patch.get(0).has("value"));
            assertEquals(patch.get(1).at("/value/0/value").asString(), "new");
        }
    }

    @Test
    public void projectedReplacementAlwaysUsesAnArray() {
        try (var connector = new Fixture(OPERATIONS)) {
            var mapper = JsonMapper.builder().build();
            for (var values : List.of(List.of("one"), List.of("one", "two"), List.of())) {
                var delta = AttributeDeltaBuilder.build("addresses", values);
                assertTrue(connector.updateDelta(USER, new Uid("1"), Set.of(delta), null).isEmpty());
                var operation = mapper.readTree(connector.patch).at("/Operations/0");
                assertEquals(operation.get("op").asString(), "replace");
                assertEquals(operation.get("path").asString(), "emails");
                var items = operation.get("value");
                assertTrue(items.isArray());
                assertEquals(items.size(), values.size());
                for (int i = 0; i < items.size(); i++) {
                    assertEquals(items.get(i).get("value").asString(), values.get(i));
                }
            }
        }
    }

    @Test
    public void disabledOperationDoesNotAppearInSchema() {
        try (var connector = new Fixture(OPERATIONS.replace("create: {scim: {}}", "create: {scim: {enabled: false}}"))) {
            var schema = connector.schema();
            assertEquals(schema.getSupportedObjectClassesByOperation().get(CreateApiOp.class).stream()
                    .map(ObjectClassInfo::getType).toList(), List.of("Group"));
            assertTrue(schema.getSupportedObjectClassesByOperation().containsKey(SearchApiOp.class));
        }
    }

    @Test
    public void explicitScopeFiltersResourcesAndDoesNotInventMissingWrites() {
        var schemaYaml = SCHEMA.replace("User:", "__ACCOUNT__:")
                .replace("name: User,", "name: User, discoveredOperations: [search],");
        try (var connector = new Fixture(schemaYaml, """
                objectClasses:
                  __ACCOUNT__:
                    update: {scim: {patch: {supportedAttributes: [active]}}}
                """)) {
            var schema = connector.schema();
            assertEquals(schema.getObjectClassInfo().stream().map(ObjectClassInfo::getType).toList(), List.of("__ACCOUNT__"));
            var capabilities = schema.getSupportedObjectClassesByOperation();
            assertTrue(capabilities.containsKey(SearchApiOp.class));
            assertTrue(capabilities.containsKey(UpdateDeltaApiOp.class));
            assertFalse(capabilities.containsKey(CreateApiOp.class));
            assertFalse(capabilities.containsKey(DeleteApiOp.class));
            expectThrows(UnsupportedOperationException.class, () -> connector.handlerFor(new ObjectClass("Group")));
        }
    }

    @Test
    public void emptyDiscoveryListUsesOnlyExplicitHandlers() {
        var schemaYaml = SCHEMA.replace("name: User,", "name: User, discoveredOperations: [],");
        try (var connector = new Fixture(schemaYaml, """
                objectClasses:
                  User:
                    search: {scim: {pageSize: 2, limitations: {emptyFilterSupported: true}}}
                """)) {
            var operations = connector.schema().getSupportedObjectClassesByOperation();
            assertTrue(operations.containsKey(SearchApiOp.class));
            assertFalse(operations.containsKey(CreateApiOp.class));
            assertFalse(operations.containsKey(UpdateDeltaApiOp.class));
            assertFalse(operations.containsKey(DeleteApiOp.class));
        }
    }

    @Test
    public void discoveryAppliesOperationsPerClass() {
        var schemaYaml = SCHEMA.replace("name: User,", "name: User, discoveredOperations: [search, create, delete],")
                + """
                    __GROUP__:
                      scim: {name: Group, discoveredOperations: [search, update]}
                  """;
        try (var connector = new Fixture(schemaYaml, null)) {
            var operations = connector.schema().getSupportedObjectClassesByOperation();
            assertEquals(operations.get(SearchApiOp.class).size(), 2);
            assertEquals(operations.get(CreateApiOp.class).stream().map(ObjectClassInfo::getType).toList(), List.of("User"));
            assertEquals(operations.get(DeleteApiOp.class).stream().map(ObjectClassInfo::getType).toList(), List.of("User"));
            assertEquals(operations.get(UpdateDeltaApiOp.class).stream().map(ObjectClassInfo::getType).toList(), List.of("__GROUP__"));
        }
    }

    @Test
    public void genericDiscoveryStillExposesEveryDiscoveredResource() {
        try (var connector = new Fixture(null, null)) {
            var schema = connector.schema();
            for (var operation : List.of(SearchApiOp.class, CreateApiOp.class, UpdateDeltaApiOp.class, DeleteApiOp.class)) {
                assertEquals(schema.getSupportedObjectClassesByOperation().get(operation).stream()
                        .map(ObjectClassInfo::getType).sorted().toList(), List.of("Group", "User"));
            }
        }
    }

    @Test
    public void missingResourceAndInvalidOperationFailClosed() {
        for (String mapping : List.of("name: Missing, discoveredOperations: [search]",
                "name: User, schemaUri: 'urn:other', discoveredOperations: [search]",
                "name: User, discoveredOperations: [unsupported]",
                "name: User, discoveredOperations: [search, search]")) {
            try (var connector = new Fixture(SCHEMA.replace("name: User", mapping), null)) {
                expectThrows(ConfigurationException.class, connector::schema);
            }
        }
    }

    @Test
    public void malformedSearchSettingsAreRejected() {
        for (String invalid : List.of(OPERATIONS.replace("pageSize: 2", "pageSize: 0"),
                OPERATIONS.replace("id eq ?", "id invalid ?"))) {
            try (var connector = new Fixture(invalid)) {
                expectThrows(ConfigurationException.class, connector::schema);
            }
        }
    }
}
