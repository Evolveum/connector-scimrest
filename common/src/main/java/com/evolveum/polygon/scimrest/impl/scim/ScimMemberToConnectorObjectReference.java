/*
 * Copyright (c) 2025 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.scim;

import com.evolveum.polygon.conndev.json.JsonValueMapping;
import com.evolveum.polygon.conndev.api.ContextLookup;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import org.identityconnectors.framework.common.objects.AttributeUtil;
import org.identityconnectors.framework.common.objects.ConnectorObjectBuilder;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.identityconnectors.framework.common.objects.ObjectClass;

import java.util.Set;

public class ScimMemberToConnectorObjectReference implements JsonValueMapping {

    private static final JsonNodeFactory FACTORY = new JsonNodeFactory();

    private final ContextLookup contextLookup;
    private final ObjectClass defaultObjectClass;

    public ScimMemberToConnectorObjectReference(ContextLookup contextLookup, ObjectClass defaultObjectClass) {
        this.contextLookup = contextLookup;
        this.defaultObjectClass = defaultObjectClass;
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
        // The SCIM reference value on the wire: {"value": "<uid>"} — the form a Group's
        // 'members' list carries (RFC 7644; the write side of bug #12963). '$ref' is
        // deliberately omitted: servers key members by 'value', and a synthesized $ref URL
        // would only add server-specific interpretation.
        if (value instanceof ConnectorObjectReference reference) {
            var referenced = reference.getValue();
            var uid = AttributeUtil.getUidAttribute(referenced.getAttributes());
            if (uid == null) {
                throw new IllegalArgumentException("Member reference requires a UID: " + referenced);
            }
            var node = FACTORY.objectNode();
            node.put("value", uid.getUidValue());
            return node;
        }
        throw new IllegalArgumentException(
                "Expected a ConnectorObjectReference for the SCIM member value, got: "
                        + (value == null ? "null" : value.getClass().getSimpleName()));
    }

    @Override
    public ConnectorObjectReference toConnIdValue(JsonNode value) throws IllegalArgumentException {
        if (value instanceof ObjectNode remote) {
            var builder = new ConnectorObjectBuilder();
            builder.setObjectClass(resolveObjectClass(remote));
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

    /**
     * Determines the object class a member references. Non-standard SCIM servers commonly omit the
     * {@code $ref} field (it is not part of the core reference schema), so the object class cannot
     * always be derived from the reference URL. When {@code $ref} is present and resolves to a known
     * object class, it is used (preserving the existing behavior); otherwise the object class the
     * membership attribute is declared to reference is used as the fallback (e.g. {@code User} for a
     * Group's {@code members}).
     */
    private ObjectClass resolveObjectClass(ObjectNode member) {
        var ref = member.get("$ref");
        if (ref != null && !ref.isNull()) {
            var resolved = contextLookup.get(ScimContext.class).objectClassFromUri(ref.asText());
            if (resolved != null) {
                return resolved;
            }
        }
        return defaultObjectClass;
    }
}
