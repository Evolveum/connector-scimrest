/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.unit.groovy;

import com.evolveum.polygon.conndev.groovy.BaseGroovyConnectorConfiguration;
import com.evolveum.polygon.conndev.groovy.GroovySchemaLoader;
import com.evolveum.polygon.conndev.groovy.GroovyScriptLoader;
import com.evolveum.polygon.conndev.schema.RelationshipStorage;
import com.evolveum.polygon.scimrest.config.RestClientConfiguration;
import com.evolveum.polygon.scimrest.groovy.connector.AbstractGroovyRestConnector;
import com.evolveum.polygon.scimrest.groovy.handler.GroovyRestHandlerBuilder;
import com.evolveum.polygon.scimrest.schema.RestSchema;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.expectThrows;

/**
 * Schema wiring of the {@code owner(...)} relationship marker (bug #12963): the participant
 * marked as the owner stores the relationship data; the wiring records that storage on the
 * <em>other</em> side's reference attribute, so the connector framework can transform writes
 * applied to it into owner-side updates of each referenced object. At most one participant may
 * be the owner; without any declaration both sides stay unrouted (legacy direct writes).
 */
public class RelationshipOwnerWiringTest {

    private static final String OWNER_ON_OBJECT_SIDE = """
            relationship("TeamMembership") {
                subject("User") {
                    attribute("teams")
                }
                object("Team") {
                    attribute("members")
                    owner(true)
                }
            }
            """;

    private static final String OWNER_ON_SUBJECT_SIDE = """
            relationship("TeamMembership") {
                subject("User") {
                    attribute("teams")
                    owner(true)
                }
                object("Team") {
                    attribute("members")
                }
            }
            """;

    private static final String NO_OWNER_DECLARED = """
            relationship("TeamMembership") {
                subject("User") {
                    attribute("teams")
                }
                object("Team") {
                    attribute("members")
                }
            }
            """;

    private static final String BOTH_OWNERS = """
            relationship("TeamMembership") {
                subject("User") {
                    attribute("teams")
                    owner(true)
                }
                object("Team") {
                    attribute("members")
                    owner(true)
                }
            }
            """;

    public static class TestConfiguration extends BaseGroovyConnectorConfiguration implements RestClientConfiguration {
        @Override public String getBaseAddress()      { return "http://localhost"; }
        @Override public String getRestTestEndpoint() { return null; }
        @Override public Boolean getTrustAllCertificates() { return true; }
    }

    public static class TestConnector extends AbstractGroovyRestConnector {

        private final String schemaScript;

        TestConnector(String schemaScript) {
            this.schemaScript = schemaScript;
        }

        @Override
        protected void initializeSchema(GroovySchemaLoader loader) {
            loader.load(schemaScript);
        }

        @Override
        protected void initializeAuthorizationHandler(GroovyRestHandlerBuilder builder) {}

        @Override
        protected void initializeObjectClassHandler(GroovyScriptLoader builder) {}
    }

    @Test
    public void ownerOnObjectSide_recordsStorageOnTheSubjectAttribute() {
        var schema = schemaOf(OWNER_ON_OBJECT_SIDE);

        var teams = attribute(schema, "User", "teams");
        var storage = teams.relationshipStorage();
        assertNotNull(storage, "the non-owner side must record where the relationship data is stored");
        assertEquals(storage.objectClass(), new ObjectClass("Team"));
        assertEquals(storage.attributeName(), "members");

        // The owner side itself stores locally — no descriptor there.
        assertNull(attribute(schema, "Team", "members").relationshipStorage());
    }

    @Test
    public void ownerOnSubjectSide_recordsStorageOnTheObjectAttribute() {
        var schema = schemaOf(OWNER_ON_SUBJECT_SIDE);

        var members = attribute(schema, "Team", "members");
        var storage = members.relationshipStorage();
        assertNotNull(storage, "the non-owner side must record where the relationship data is stored");
        assertEquals(storage.objectClass(), new ObjectClass("User"));
        assertEquals(storage.attributeName(), "teams");

        assertNull(attribute(schema, "User", "teams").relationshipStorage());
    }

    @Test
    public void noOwnerDeclaration_leavesBothSidesUnrouted() {
        // Legacy behavior: without an owner() declaration the writes go to the updated resource.
        var schema = schemaOf(NO_OWNER_DECLARED);

        assertNull(attribute(schema, "User", "teams").relationshipStorage());
        assertNull(attribute(schema, "Team", "members").relationshipStorage());
    }

    @Test
    public void bothOwners_rejectedAsAmbiguousConfiguration() {
        var exception = expectThrows(ConfigurationException.class, () -> schemaOf(BOTH_OWNERS));
        assertEquals(exception.getMessage().contains("both participants are marked as the owner"), true,
                "Unexpected message: " + exception.getMessage());
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private static RestSchema schemaOf(String script) {
        var configuration = new TestConfiguration();
        var connector = new TestConnector(script);
        connector.init(configuration);
        // Building the ConnId schema also initializes the connector context (and its schema).
        connector.schema();
        return connector.context().schema();
    }

    private static com.evolveum.polygon.scimrest.schema.RestAttributeDefinition attribute(
            RestSchema schema, String objectClass, String attributeName) {
        var oc = schema.objectClass(objectClass);
        assertNotNull(oc, "object class " + objectClass + " must be defined");
        var definition = oc.attributeFromConnIdName(attributeName);
        assertNotNull(definition, "attribute " + attributeName + " must be defined on " + objectClass);
        return definition;
    }
}
