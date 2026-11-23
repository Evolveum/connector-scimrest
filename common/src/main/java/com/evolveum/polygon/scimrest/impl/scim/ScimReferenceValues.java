/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.scim;

import tools.jackson.databind.node.ObjectNode;

/**
 * Shared helpers for the SCIM reference value mappings
 * ({@link ScimMemberToConnectorObjectReference} and {@link ScimGroupToConnectorObjectReference}).
 */
final class ScimReferenceValues {

    private ScimReferenceValues() {
    }

    /**
     * Returns the text of {@code field} in {@code node}. A {@code required} field that is absent or
     * JSON {@code null} throws a clear {@link IllegalArgumentException} instead of failing with a
     * {@code NullPointerException}; an optional field returns {@code null} when absent or JSON
     * {@code null}.
     */
    static String textOf(ObjectNode node, String field, boolean required) {
        var value = node.get(field);
        if (value == null || value.isNull()) {
            if (required) {
                throw new IllegalArgumentException(
                        "SCIM reference value is missing the required '" + field + "' field: " + node);
            }
            return null;
        }
        return value.asText();
    }
}
