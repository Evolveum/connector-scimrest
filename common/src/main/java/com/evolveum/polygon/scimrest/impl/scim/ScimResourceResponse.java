/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.scim;

import com.unboundid.scim2.common.GenericScimResource;
import com.unboundid.scim2.common.utils.JsonUtils;
import org.identityconnectors.framework.common.exceptions.ConnectorException;

/** Use the SDK reader for both application/json and application/scim+json. The default
 * Jersey reader for application/json drops the resource's dynamic attributes. */
final class ScimResourceResponse {
    private ScimResourceResponse() {
    }

    static GenericScimResource decode(String body) {
        if (body == null || body.isBlank()) {
            throw new ConnectorException("Expected a SCIM resource in the response");
        }
        var result = JsonUtils.getObjectReader().forType(GenericScimResource.class).readValue(body);
        if (!(result instanceof GenericScimResource resource)) {
            throw new ConnectorException("Invalid SCIM resource response");
        }
        return resource;
    }
}
