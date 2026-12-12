/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.scimrest.yaml.binding;

import com.evolveum.polygon.conndev.concepts.SourceLocation;
import com.evolveum.polygon.conndev.yaml.decl.DeclYamlValueParser;
import com.evolveum.polygon.conndev.yaml.decl.LocatedNode;

import java.util.List;
import java.util.Map;

/** Data-only structured values for the same operation builders used by the Java API. */
public final class YamlData implements DeclYamlValueParser {
    public static Object value(LocatedNode node) {
        return node.toJavaValue();
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(LocatedNode node) {
        if (node == null || node.kind() != LocatedNode.Kind.OBJECT) {
            throw new IllegalArgumentException("Expected a mapping"
                    + (node == null ? "" : " at " + node.line() + ":" + node.col()));
        }
        return (Map<String, Object>) value(node);
    }

    @Override
    public Object coerce(LocatedNode node, SourceLocation location, Class<?> targetType) {
        if (targetType == List.class) {
            if (node.kind() != LocatedNode.Kind.ARRAY) {
                throw new IllegalArgumentException("Expected a sequence at " + location);
            }
            return value(node);
        }
        if (targetType != Map.class || node.kind() != LocatedNode.Kind.OBJECT) {
            throw new IllegalArgumentException("Expected a mapping at " + location);
        }
        return map(node);
    }
}
