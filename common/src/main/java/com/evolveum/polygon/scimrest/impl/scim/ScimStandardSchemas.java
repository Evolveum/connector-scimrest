/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.scim;

import com.unboundid.scim2.common.messages.ListResponse;
import com.unboundid.scim2.common.types.ResourceTypeResource;
import com.unboundid.scim2.common.types.SchemaResource;
import com.unboundid.scim2.common.utils.JsonUtils;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The standard RFC 7643 §4 core schemas ({@code User}, {@code Group}) and the resource types
 * they define — the fallback used when a provider's discovery response cannot be parsed even
 * after the lenient normalization in {@link ScimSchemaDefaultsFilter}
 * (see <a href="https://support.evolveum.com/projects/scimrest-connector/work_packages/13625">#13625</a>).
 *
 * <p>The document is the RFC 7643 §8.7.1 canonical representation of the User and Group
 * schemas; {@code id} — a core schema attribute the example omits — is included explicitly,
 * since every conformant {@code /Schemas} document carries it and the framework maps it to
 * the Connector Framework UID. It is parsed with the same SDK reader the live discovery uses,
 * so the fallback data goes through exactly the same model as a compliant server response.
 */
final class ScimStandardSchemas {

    private static final String RESOURCE = "/scim/core-schemas.json";

    private static volatile Map<String, SchemaResource> cache;

    private ScimStandardSchemas() {
    }

    /** All standard schemas, keyed by schema URN. */
    static Map<String, SchemaResource> all() {
        var schemas = cache;
        if (schemas == null) {
            schemas = parse();
            cache = schemas;
        }
        return Collections.unmodifiableMap(schemas);
    }

    static SchemaResource user() {
        return all().get(ScimCoreSchemaUrns.USER_SCHEMA_URN);
    }

    static SchemaResource group() {
        return all().get(ScimCoreSchemaUrns.GROUP_SCHEMA_URN);
    }

    /** The standard {@code User → /Users} and {@code Group → /Groups} resource types. */
    static List<ResourceTypeResource> resourceTypes() {
        return List.of(
                new ResourceTypeResource(null, "User", "User resource", URI.create("/Users"),
                        URI.create(ScimCoreSchemaUrns.USER_SCHEMA_URN), null),
                new ResourceTypeResource(null, "Group", "Group resource", URI.create("/Groups"),
                        URI.create(ScimCoreSchemaUrns.GROUP_SCHEMA_URN), null));
    }

    private static Map<String, SchemaResource> parse() {
        try (var in = ScimStandardSchemas.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new ConfigurationException(
                        "Standard SCIM core schemas are missing from the framework resources: " + RESOURCE);
            }
            var json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            var reader = JsonUtils.getObjectReader();
            var listType = reader.typeFactory().constructParametricType(ListResponse.class, SchemaResource.class);
            ListResponse<SchemaResource> list = reader.forType(listType).readValue(json);
            var schemas = new HashMap<String, SchemaResource>();
            for (var schema : list) {
                schemas.put(schema.getId(), schema);
            }
            return schemas;
        } catch (IOException e) {
            throw new ConfigurationException("Failed to load the standard SCIM core schemas from " + RESOURCE, e);
        }
    }
}
