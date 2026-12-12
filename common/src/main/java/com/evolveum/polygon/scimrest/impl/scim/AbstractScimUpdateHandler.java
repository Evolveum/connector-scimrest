/*
 * Copyright (c) 2025 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.scim;

import com.evolveum.polygon.conndev.api.AttributePath;
import com.evolveum.polygon.conndev.api.ContextLookup;
import com.evolveum.polygon.conndev.build.api.UpdateOperationBuilder.UpdateRequest;
import com.evolveum.polygon.conndev.spi.PartialOperationException;
import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;
import com.evolveum.polygon.conndev.spi.UpdateOperationHandler;
import com.evolveum.polygon.scimrest.impl.rest.HttpExceptionMapper;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import com.unboundid.scim2.common.types.AttributeDefinition;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.objects.AttributeDelta;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptions;

import java.net.URI;
import java.util.*;

/**
 * Base for the SCIM update handlers.
 *
 * <p>Both the {@code PUT} (full replacement, {@link ScimPutUpdateHandler}) and {@code PATCH} (partial
 * update, {@link ScimPatchUpdateHandler}) strategies resolve the SCIM resource, the object-class
 * definition and the per-resource URI the same way and share the {@link #canHandle} attribute
 * filtering; they differ only in whether the original state is required and in how the request is
 * built and sent, which is delegated to {@link #doUpdate}.</p>
 */
public abstract class AbstractScimUpdateHandler implements UpdateOperationHandler {

    protected final ObjectClass objectClass;
    protected final ScimContext context;
    protected final Set<String> supportedAttributes;

    protected AbstractScimUpdateHandler(ObjectClass objectClass, ScimContext context, Set<String> supportedAttributes) {
        this.objectClass = objectClass;
        this.context = context;
        this.supportedAttributes = supportedAttributes;
    }

    @Override
    public UpdateOperationHandler.UpdateResponse update(UpdateRequest request, OperationOptions options, ContextLookup operationContext) {
        ScimResourceContext resource = context.resourceForObjectClass(objectClass);
        if (resource == null) {
            throw new ConfigurationException("No SCIM resource mapping for object class: " + objectClass.getObjectClassValue());
        }

        RestConnectorContext connectorContext = context.contextLookup().get(RestConnectorContext.class);
        RestObjectClassDefinition objectClassDef = connectorContext.schema().objectClass(objectClass.getObjectClassValue());

        String uid = request.uid().getUidValue();
        URI resourceUri;
        try {
            resourceUri = relativeEndpoint(resource.relativeEndpoint(), uid);
        } catch (Exception e) {
            // An unrenderable endpoint/UID is a data/configuration error, not a runtime one.
            throw new ConfigurationException(
                    "Cannot build SCIM resource URI '" + resource.relativeEndpoint() + "/" + uid + "': "
                            + HttpExceptionMapper.causeMessage(e), e);
        }

        Set<AttributeDelta> deltas = toDeltaSet(request);
        try {
            doUpdate(request, deltas, objectClassDef, resourceUri);
        } catch (PartialOperationException e) {
            throw e;
        } catch (Exception e) {
            // Jersey wraps the ScimHttpErrorException thrown by ScimHttpErrorFilter in a
            // ProcessingException, so the typed error must be recovered from the cause chain.
            var httpError = ScimExceptionMapper.findHttpError(e);
            if (httpError != null) {
                // HTTP 404 is a read-then-write race (object gone on the resource) ->
                // UnknownUidException, 409 is a version/state conflict; the server's detail
                // is carried into the message.
                throw ScimExceptionMapper.map(httpError, HttpStatusMapper.OperationKind.UPDATE, uid);
            }
            if (e instanceof ConnectorException) {
                // ICF type was already set at the boundary (e.g. mapped network failure or a
                // deterministic PATCH build error) — never re-wrap.
                throw (ConnectorException) e;
            }
            throw new ConnectorException(
                    "Failed to update SCIM resource with UID " + uid + " at " + resource.relativeEndpoint()
                            + ": " + HttpExceptionMapper.causeMessage(e), e);
        }
        // SCIM either applies exactly the sent changes or answers with an error (200 with an
        // empty body for PATCH per RFC 7644), so the sent deltas are the applied changes.
        return new UpdateOperationHandler.UpdateResponse(request.uid(), deltas);
    }

    @Override
    public Capability<AttributeDelta, UpdateOperationHandler> canHandle(Collection<AttributeDelta> request, OperationOptions options) {
        ScimResourceContext resource = context.resourceForObjectClass(objectClass);
        if (resource == null) {
            return new Capability<>(null, Collections.emptyList());
        }

        List<AttributeDelta> supported = new ArrayList<>();
        for (AttributeDelta delta : request) {
            if (findScimDefinition(resource, delta.getName()) == null) {
                continue;
            }
            if (supportedAttributes != null && !supportedAttributes.contains(delta.getName())) {
                continue;
            }
            supported.add(delta);
        }
        return new Capability<>(this, supported);
    }

    /**
     * Resolve the SCIM attribute definition for a ConnId attribute name. Attributes that
     * are mapped by a plain SCIM name are found directly; attributes mapped by a deeper SCIM
     * path (e.g. flattened {@code name_formatted} &rarr; {@code name.formatted}) are resolved
     * through the object class definition's SCIM mapping path.
     */
    private AttributeDefinition findScimDefinition(
            ScimResourceContext resource, String connIdAttributeName) {
        var direct = resource.findAttributeDefinition(AttributePath.of(connIdAttributeName));
        if (direct != null) {
            return direct;
        }
        var connectorContext = context.contextLookup().get(RestConnectorContext.class);
        var definition = connectorContext.schema().objectClass(objectClass.getObjectClassValue())
                .attributeFromConnIdName(connIdAttributeName);
        if (definition == null) {
            return null;
        }
        var scim = definition.scim();
        if (scim == null || scim.path() == null) {
            return null;
        }
        return resource.findAttributeDefinition(scim.path());
    }

    /**
     * Builds and sends the SCIM request for the given deltas.
     *
     * @param request        the update request (carries the UID and, when present, the original state)
     * @param deltas         the attribute deltas to apply
     * @param objectClassDef the SCIM object-class definition (attribute / path resolution)
     * @param resourceUri    the (relative) URI of the target SCIM resource
     */
    protected abstract void doUpdate(UpdateRequest request, Set<AttributeDelta> deltas,
                                      RestObjectClassDefinition objectClassDef, URI resourceUri);

    private static Set<AttributeDelta> toDeltaSet(UpdateRequest request) {
        return request.attributeDeltaSet() instanceof Set set
                ? set
                : new HashSet<>(request.attributeDeltaSet());
    }

    /** Builds the resource URI ({@code endpoint}/{id}) from the SCIM relative endpoint and the object UID. */
    private static URI relativeEndpoint(String endpoint, String id) {
        URI endpointUri = URI.create(endpoint);
        String path = endpointUri.getPath();
        if (!path.endsWith("/")) {
            path = path + "/";
        }
        try {
            return new URI(endpointUri.getScheme(), endpointUri.getAuthority(), path + id, endpointUri.getQuery(), endpointUri.getFragment());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to build resource URI from endpoint '" + endpoint + "' and id '" + id + "'", e);
        }
    }
}
