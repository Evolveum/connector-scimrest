/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.yaml.binding;

import com.evolveum.polygon.conndev.yaml.decl.CustomYamlHandler;
import com.evolveum.polygon.conndev.yaml.decl.DeclYamlBinder;
import com.evolveum.polygon.conndev.yaml.decl.LocatedNode;
import com.evolveum.polygon.scimrest.groovy.api.scim.ScimSearchBuilder;

import java.util.regex.Pattern;

/** Search limitations use protocol attribute names and a single value placeholder. */
public final class ScimSupportedFiltersHandler implements CustomYamlHandler {
    private static final Pattern SPEC = Pattern.compile("([A-Za-z_][A-Za-z0-9_.-]*)\\s+(eq|co)\\s+\\?");

    @Override
    public void apply(DeclYamlBinder binder, Object target, LocatedNode value) {
        var limits = (ScimSearchBuilder.Limitations) target;
        if (value.kind() != LocatedNode.Kind.ARRAY || value.elements().isEmpty()) {
            throw new IllegalArgumentException("Expected a non-empty list of SCIM filter specifications");
        }
        for (var item : value.elements()) {
            var match = SPEC.matcher(item.isValue() ? item.text().trim() : "");
            if (!match.matches()) {
                throw new IllegalArgumentException("Expected '<attribute> eq ?' or '<attribute> co ?' at "
                        + item.line() + ":" + item.col());
            }
            var attribute = limits.attribute(match.group(1));
            var operation = match.group(2).equals("eq") ? attribute.eq() : attribute.contains();
            limits.supportedFilter(operation.anySingleValue());
        }
    }
}
