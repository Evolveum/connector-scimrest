/*
 * Copyright (c) 2025 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.scim;

import com.evolveum.polygon.conndev.json.JsonValueMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import org.identityconnectors.framework.common.objects.ConnectorObjectBuilder;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.identityconnectors.framework.common.objects.ObjectClass;

import java.util.Set;

public class ScimGroupToConnectorObjectReference implements JsonValueMapping {

    private final ObjectClass referencedObjectClass;

    public ScimGroupToConnectorObjectReference(ObjectClass targetObjectClass) {
        this.referencedObjectClass = targetObjectClass;
    }

    @Override
    public Class<ConnectorObjectReference> connIdType() {
        return  ConnectorObjectReference.class;
    }

    @Override
    public Class<? extends JsonNode> primaryWireType() {
        return ObjectNode.class;
    }

    @Override
    public Set<Class<? extends JsonNode>> supportedWireTypes() {
        return Set.of(ObjectNode.class);
    }

    @Override
    public JsonNode toWireValue(Object value) throws IllegalArgumentException {
        return null;
    }

    @Override
    public ConnectorObjectReference toConnIdValue(JsonNode value) throws IllegalArgumentException {
        if (value instanceof ObjectNode remote) {
            var builder = new ConnectorObjectBuilder();
            builder.setObjectClass(referencedObjectClass);
            var uid = ScimReferenceValues.textOf(remote, "value", true);
            // A ConnectorObject requires a Name; when the server omits 'display', fall back to the
            // uid so the reference is still valid (and its name is at least an identifier).
            var name = ScimReferenceValues.textOf(remote, "display", false);
            builder.setUid(uid);
            builder.setName(name != null ? name : uid);
            return new ConnectorObjectReference(builder.build());
        }
        throw new IllegalArgumentException(
                "Expected a JSON object reference for the SCIM reference value, got: "
                        + (value == null ? "null" : value.getClass().getSimpleName()));
    }
}
