/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.scim;

import com.unboundid.scim2.common.utils.JsonUtils;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientResponseContext;
import jakarta.ws.rs.client.ClientResponseFilter;
import org.identityconnectors.common.logging.Log;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;

/**
 * Normalizes non-conformant SCIM discovery responses ({@code /Schemas}, {@code /ResourceTypes})
 * before the SCIM2 SDK's strict Jackson binding rejects them:
 * <ul>
 *   <li>restores the RFC 7643 §7 default values ({@code multiValued=false}, {@code
 *       required=false}, {@code mutability=readWrite}, {@code returned=default}). A SCIM server
 *       may correctly omit these attribute characteristics when they hold their default value,
 *       but the SDK's {@code AttributeDefinition} Jackson creator incorrectly marks all four as
 *       required, throwing {@code MismatchedInputException} instead of applying the RFC-defined
 *       default (<a href="https://github.com/pingidentity/scim2/issues/309">pingidentity/scim2#309</a>);</li>
 *   <li>wraps a list-typed field ({@code attributes}, {@code subAttributes}, {@code Resources})
 *       that a server serialized as a bare JSON object (a single-valued list serialized as an
 *       object body) into a single-element array — real-world servers (e.g. Slack) do this, and
 *       the SDK's typed binding cannot accept it
 *       (<a href="https://support.evolveum.com/projects/scimrest-connector/work_packages/13625">#13625</a>);</li>
 *   <li>fills in the {@code totalResults} of the {@code ListResponse} envelope when the server
 *       omits it — optional per RFC 7644, but required by the SDK's {@code ListResponse} creator.</li>
 * </ul>
 *
 * <p>The entity stream is one-shot, so the filter always restores it after reading; the body is
 * re-serialized only when something actually changed. A syntactically invalid body is passed
 * through untouched — the typed parse in {@code ScimContext} then reports it as a parse failure,
 * which triggers the fallback to the standard core schemas.
 */
public class ScimSchemaDefaultsFilter implements ClientResponseFilter {

    private static final Log LOG = Log.getLog(ScimSchemaDefaultsFilter.class);

    /** The fields that must hold JSON arrays per SCIM — wrapped when a server sends a bare object. */
    private static final String[] LIST_FIELDS = {"attributes", "subAttributes", "Resources"};

    @Override
    public void filter(ClientRequestContext requestContext, ClientResponseContext responseContext) throws IOException {
        var path = requestContext.getUri().getPath();
        if ((!path.endsWith("/Schemas") && !path.endsWith("/ResourceTypes"))
                || responseContext.getStatus() >= 300 || !responseContext.hasEntity()) {
            return;
        }

        // The entity stream is one-shot: reading it consumes it, so it must be restored no
        // matter what — otherwise the typed parse downstream sees an empty body.
        var original = responseContext.getEntityStream().readAllBytes();
        JsonNode root;
        try {
            root = JsonUtils.getObjectReader().readTree(original);
        } catch (Exception e) {
            // Not a parseable JSON document — restore the untouched body so the typed parse
            // downstream reports it (and the standard-schema fallback kicks in).
            responseContext.setEntityStream(new ByteArrayInputStream(original));
            return;
        }

        if (patch(root)) {
            var patched = JsonUtils.getObjectWriter().writeValueAsBytes(root);
            responseContext.getHeaders().putSingle("Content-Length", String.valueOf(patched.length));
            responseContext.setEntityStream(new ByteArrayInputStream(patched));
            LOG.info("Normalized non-conformant SCIM discovery response from {0}", requestContext.getUri());
        } else {
            responseContext.setEntityStream(new ByteArrayInputStream(original));
        }
    }

    /** Patches the document in place; {@code true} when the document was changed. */
    private boolean patch(JsonNode node) {
        if (node == null) {
            return false;
        }
        boolean changed = false;
        if (node.isObject()) {
            var object = (ObjectNode) node;
            changed |= applyDefaults(object, "attributes");
            changed |= applyDefaults(object, "subAttributes");
            for (var field : LIST_FIELDS) {
                changed |= wrapObjectList(object, field);
            }
            // ListResponse envelope: totalResults is RFC-optional but required by the SDK creator
            var resources = object.get("Resources");
            if (resources != null && resources.isArray() && !object.has("totalResults")) {
                object.put("totalResults", resources.size());
                changed = true;
            }
        }
        for (var child : node) {
            if (patch(child)) {
                changed = true;
            }
        }
        return changed;
    }

    /** A list-typed field serialized as a bare object body becomes a single-element array. */
    private static boolean wrapObjectList(ObjectNode parent, String field) {
        var value = parent.get(field);
        if (value == null || !value.isObject()) {
            return false;
        }
        parent.putArray(field).add(value);
        return true;
    }

    /** Fills the RFC-optional characteristics the SDK creator wrongly requires; {@code true} when changed. */
    private static boolean applyDefaults(ObjectNode parent, String fieldName) {
        var attributes = parent.get(fieldName);
        if (attributes == null || !attributes.isArray()) {
            return false;
        }
        var changed = false;
        for (var attribute : attributes) {
            if (!attribute.isObject()) {
                continue;
            }
            var a = (ObjectNode) attribute;
            if (!a.has("multiValued")) {
                a.put("multiValued", false);
                changed = true;
            }
            if (!a.has("required")) {
                a.put("required", false);
                changed = true;
            }
            if (!a.has("mutability")) {
                a.put("mutability", "readWrite");
                changed = true;
            }
            if (!a.has("returned")) {
                a.put("returned", "default");
                changed = true;
            }
        }
        return changed;
    }
}
