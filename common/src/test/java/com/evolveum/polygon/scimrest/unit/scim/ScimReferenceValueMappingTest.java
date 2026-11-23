/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.unit.scim;

import com.evolveum.polygon.conndev.api.ContextLookup;
import com.evolveum.polygon.scimrest.impl.scim.ScimGroupToConnectorObjectReference;
import com.evolveum.polygon.scimrest.impl.scim.ScimMemberToConnectorObjectReference;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.testng.annotations.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.testng.Assert.assertEquals;

/**
 * Unit coverage for the SCIM reference value mappings, focused on non-standard SCIM servers that
 * omit optional reference fields ({@code $ref} and {@code display}). Reproduces support bug #13478,
 * where a Group's {@code members} entry carrying only {@code value} caused a
 * {@code NullPointerException} in {@link ScimMemberToConnectorObjectReference}.
 */
public class ScimReferenceValueMappingTest {

    private static final JsonMapper MAPPER = new JsonMapper();

    private static JsonNode parse(String json) {
        return MAPPER.readTree(json);
    }

    private static ConnectorObject asConnectorObject(ConnectorObjectReference ref) {
        return (ConnectorObject) ref.getValue();
    }

    /**
     * The {@code members} mapping (Group -> User). These cases carry no {@code $ref}, so the
     * {@link ContextLookup} (and thus the {@code ScimContext} it would resolve) is never consulted —
     * a no-op lookup is enough to prove the code path does not depend on it.
     */
    private static ScimMemberToConnectorObjectReference memberMapping() {
        return new ScimMemberToConnectorObjectReference(ContextLookup.none(), new ObjectClass("User"));
    }

    /** The reported bug: a member with only {@code value} (no {@code $ref}, no {@code display}) must not NPE. */
    @Test
    public void memberWithoutRefOrDisplayResolvesToObjectClassFromContext() {
        var ref = memberMapping().toConnIdValue(parse(
                "{ \"value\": \"b6012e02dc37453aa40cc7acc0043c36\" }"));

        var obj = asConnectorObject(ref);
        assertEquals(obj.getObjectClass().getObjectClassValue(), "User");
        assertEquals(obj.getUid().getUidValue(), "b6012e02dc37453aa40cc7acc0043c36");
        // No 'display' -> the name falls back to the uid (a ConnectorObject requires a Name).
        assertEquals(obj.getName().getNameValue(), "b6012e02dc37453aa40cc7acc0043c36");
    }

    @Test
    public void memberWithoutRefButWithDisplayKeepsTheName() {
        var ref = memberMapping().toConnIdValue(parse(
                "{ \"value\": \"u1\", \"display\": \"Alice\" }"));

        var obj = asConnectorObject(ref);
        assertEquals(obj.getObjectClass().getObjectClassValue(), "User");
        assertEquals(obj.getUid().getUidValue(), "u1");
        assertEquals(obj.getName().getNameValue(), "Alice");
    }

    @Test(expectedExceptions = IllegalArgumentException.class)
    public void memberWithoutValueFailsWithClearError() {
        memberMapping().toConnIdValue(parse("{ \"display\": \"Alice\" }"));
    }

    @Test(expectedExceptions = IllegalArgumentException.class)
    public void nonObjectMemberFails() {
        memberMapping().toConnIdValue(parse("\"just-a-string\""));
    }

    /** The sibling mapping (User.groups -> Group) shared the same latent NPE when {@code display} is absent. */
    @Test
    public void groupReferenceWithoutDisplayFallsBackToUid() {
        var mapping = new ScimGroupToConnectorObjectReference(new ObjectClass("Group"));
        var obj = asConnectorObject(mapping.toConnIdValue(parse("{ \"value\": \"g1\" }")));

        assertEquals(obj.getObjectClass().getObjectClassValue(), "Group");
        assertEquals(obj.getUid().getUidValue(), "g1");
        assertEquals(obj.getName().getNameValue(), "g1");
    }
}
