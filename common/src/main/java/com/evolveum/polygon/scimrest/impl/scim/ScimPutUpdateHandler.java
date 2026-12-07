/*
 * Copyright (c) 2025 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.scim;

import com.evolveum.polygon.conndev.build.api.UpdateOperationBuilder.UpdateRequest;
import com.evolveum.polygon.scimrest.schema.RestAttributeDefinition;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import com.evolveum.polygon.scimrest.impl.rest.HttpExceptionMapper;
import com.unboundid.scim2.common.GenericScimResource;
import com.unboundid.scim2.common.exceptions.ScimException;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.objects.*;

import java.net.URI;
import java.util.Set;

/**
 * SCIM update via a full {@code PUT} (replacement): each delta is applied on top of the original
 * state and the resulting attributes are sent as a single {@code PUT} request.
 */
public class ScimPutUpdateHandler extends AbstractScimUpdateHandler {

    public ScimPutUpdateHandler(ObjectClass objectClass, ScimContext context, Set<String> supportedAttributes) {
        super(objectClass, context, supportedAttributes);
    }

    @Override
    public boolean requiresOriginalState() {
        return true;
    }

    @Override
    protected void doUpdate(UpdateRequest request, Set<AttributeDelta> deltas,
                            RestObjectClassDefinition objectClassDef, URI resourceUri) {
        GenericScimResource scimResource = buildScimResource(deltas, objectClassDef, request.before());
        scimResource.setId(request.uid().getUidValue());
        try {
            context.scimClient().replaceRequest(resourceUri, scimResource).invoke(GenericScimResource.class);
        } catch (ScimException e) {
            // Normally the error filter maps the HTTP error first; this covers the rare
            // case where the SDK still produces its own typed exception.
            throw new ConnectorException(
                    "SCIM PUT update of object with UID " + request.uid().getUidValue() + " at " + resourceUri
                            + " failed: " + HttpExceptionMapper.causeMessage(e), e);
        }
    }

    private GenericScimResource buildScimResource(Set<AttributeDelta> deltas, RestObjectClassDefinition objectClass, ConnectorObject before) {
        GenericScimResource scimResource = new GenericScimResource();
        var root = scimResource.getObjectNode();

        for (AttributeDelta delta : deltas) {
            RestAttributeDefinition definition = objectClass.attributeFromConnIdName(delta.getName());
            if (definition == null) {
                continue;
            }
            var mapping = definition.scim();
            if (mapping == null) {
                continue;
            }
            Attribute beforeAttr = before != null ? before.getAttributeByName(delta.getName()) : null;
            Attribute base = beforeAttr != null ? beforeAttr : AttributeBuilder.build(delta.getName());
            Attribute updated = delta.applyTo(base);
            // Write through the same mapping as create: the SCIM path may carry a value filter
            // (e.g. emails[primary eq true].value), and only the mapping knows how to write the
            // value into the selected array entry with the filter's discriminator keys.
            mapping.toJsonNode(updated, root);
        }

        // RFC 7643/7644 requires the schemas attribute on a PUT (full replacement) body; it is not
        // part of the object-class schema, so it is determined here from the endpoint (primary
        // schema) and the attributes being written (the extensions their SCIM paths reference).
        // (this.objectClass is the ObjectClass field — the objectClass parameter above is the
        // RestObjectClassDefinition and shadows the field name.)
        var resource = context.resourceForObjectClass(this.objectClass);
        scimResource.setSchemaUrns(ScimSchemas.determine(resource,
                deltas.stream().map(AttributeDelta::getName).toList(), objectClass));

        return scimResource;
    }
}
