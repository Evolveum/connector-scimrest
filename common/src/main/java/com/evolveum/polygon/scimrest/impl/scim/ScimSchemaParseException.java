/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.scim;

import com.evolveum.polygon.scimrest.impl.rest.HttpExceptionMapper;
import org.identityconnectors.framework.common.exceptions.ConnectorException;

/**
 * A SCIM discovery response ({@code /Schemas} or {@code /ResourceTypes}) was fetched
 * successfully but could not be parsed into the SCIM SDK model, even after the lenient
 * normalization performed by {@link ScimSchemaDefaultsFilter} — the provider's document is
 * non-conformant beyond what can be salvaged (e.g. an attribute without a {@code type}).
 *
 * <p>This is a data problem, not a transport problem: the caller ({@link ScimContext#initialize})
 * catches it and falls back to the standard RFC 7643 core schemas (see
 * <a href="https://support.evolveum.com/projects/scimrest-connector/work_packages/13625">#13625</a>),
 * so a non-conformant discovery document degrades the connector instead of breaking it.
 */
final class ScimSchemaParseException extends ConnectorException {

    private final String requestUri;

    ScimSchemaParseException(String requestUri, Throwable cause) {
        super("Failed to parse the SCIM discovery response from " + requestUri + ": "
                + HttpExceptionMapper.causeMessage(cause), cause);
        this.requestUri = requestUri;
    }

    String requestUri() {
        return requestUri;
    }
}
