/*
 * Copyright (c) 2026 Evolveum and contributors
 * 
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 * 
 */
package com.evolveum.polygon.scimrest.groovy.operation;

import com.evolveum.polygon.conndev.annotations.Yaml;
import com.evolveum.polygon.scimrest.yaml.binding.YamlData;
import com.evolveum.polygon.conndev.spi.ObjectDeleteOperation;
import com.evolveum.polygon.scimrest.impl.rest.mapping.MappedRest;
import com.evolveum.polygon.conndev.api.ContextLookup;
import com.evolveum.polygon.scimrest.groovy.endpoint.DeclarativeResponseBuilder;
import com.evolveum.polygon.scimrest.groovy.endpoint.DeclarativeRequestBuilder;
import com.evolveum.polygon.scimrest.groovy.endpoint.AbstractSingleObjectEndpointBuilder;
import com.evolveum.polygon.scimrest.groovy.schema.BaseOperationSupportBuilder;
import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;

import com.evolveum.polygon.conndev.groovy.AbstractDeleteOperationBuilder;
import com.evolveum.polygon.scimrest.groovy.api.EndpointBuilder;
import com.evolveum.polygon.scimrest.groovy.api.HttpMethod;
import com.evolveum.polygon.scimrest.groovy.api.RestDeleteOperationBuilder;
import com.evolveum.polygon.conndev.spi.DeleteOperationHandler;
import com.evolveum.polygon.scimrest.impl.scim.ScimDeleteHandler;
import com.evolveum.polygon.scimrest.impl.rest.ErrorDetail;
import com.evolveum.polygon.scimrest.impl.rest.HttpExceptionMapper;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import groovy.lang.Closure;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.Uid;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

public class RestDeleteOperationBuilderImpl extends AbstractDeleteOperationBuilder<RestObjectClassDefinition>
        implements RestDeleteOperationBuilder {

    private final List<EndpointImpl> endpoints = new ArrayList<>();
    private ScimImpl scim;

    public RestDeleteOperationBuilderImpl(BaseOperationSupportBuilder parent) {
        super(parent);
    }

    private ObjectDeleteOperation mappedOperation;

    public void operation(ObjectDeleteOperation value) {
        if (mappedOperation != null) throw new IllegalArgumentException("Only one mapped delete operation may be defined");
        mappedOperation = value;
    }

    @Override
    public ObjectDeleteOperation build() {
        if (mappedOperation == null) return super.build();
        if (!endpoints.isEmpty() || scim != null) {
            throw new IllegalArgumentException("Mapped delete cannot be combined with another handler");
        }
        return mappedOperation;
    }

    @Yaml.Key
    @Yaml.ValueParser(YamlData.class)
    public void mapped(Map<String, Object> declaration) {
        operation(new MappedRest((RestConnectorContext) parent.context, parent.getObjectClass(), declaration)::delete);
    }

    @Override
    public Endpoint endpoint(HttpMethod method, String path) {
        for (EndpointImpl endpoint : endpoints) {
            if (endpoint.matches(method, path)) {
                return endpoint;
            }
        }
        var endpoint = new EndpointImpl(path);
        endpoint.httpOperation(method);
        endpoints.add(endpoint);
        return endpoint;
    }

    @Override
    public Scim scim() {
        if (scim == null) {
            scim = new ScimImpl();
        }
        return scim;
    }

    @Override
    protected Collection<DeleteOperationHandler> collectHandlers() {
        var handlers = new ArrayList<DeleteOperationHandler>();
        if (scim != null && scim.isEnabled()) {
            handlers.add(new ScimDeleteHandler(parent.getObjectClass().objectClass(), ((RestConnectorContext) parent.context).scim()));
        }
        for (EndpointImpl endpoint : endpoints) {
            handlers.add(endpoint.build());
        }
        return handlers;
    }

    private class ScimImpl implements Scim {
        private boolean enabled = true;

        @Override
        public Scim enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public boolean isEnabled() {
            return enabled;
        }
    }

    private class EndpointImpl extends AbstractSingleObjectEndpointBuilder<Uid, Void, EndpointImpl> implements Endpoint {

        private final RequestBuilderImpl request = new RequestBuilderImpl();
        private final ResponseBuilderImpl response = new ResponseBuilderImpl();

        private String uidQueryParameter;

        @Override
        public void uidQueryParameter(String value) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("Expected a UID query parameter name");
            }
            uidQueryParameter = value;
        }

        EndpointImpl(String path) {
            super(path);
        }

        @Override
        public EndpointImpl self() {
            return this;
        }

        @Override
        public RequestBuilderImpl request() {
            return request;
        }

        @Override
        public ResponseBuilderImpl response() {
            return response;
        }

        DeleteOperationHandler build() {
            if (uidQueryParameter != null && request.queryParameters.containsKey(uidQueryParameter)
                    && !"{id}".equals(request.queryParameters.get(uidQueryParameter))) {
                throw new IllegalArgumentException("UID parameter conflicts with a static query parameter");
            }
            return new EndpointHandler((RestConnectorContext) parent.context, path, httpMethod, uidQueryParameter,
                    request.queryParameters, request.headers);
        }
    }

    private static class RequestBuilderImpl extends DeclarativeRequestBuilder<Uid> implements EndpointBuilder.RequestBuilder<Uid> {
        @Override
        public EndpointBuilder.RequestBuilder<Uid> body(Closure<byte[]> bodyTransformer) {
            throw new UnsupportedOperationException(
                    "Custom request bodies are not supported for delete endpoints");
        }
    }

    private static class ResponseBuilderImpl extends DeclarativeResponseBuilder<Void> implements EndpointBuilder.ResponseBuilder<Void> {
    }

    record EndpointHandler(RestConnectorContext context, String path, HttpMethod method, String uidQueryParameter,
                           Map<String, Object> queryParameters,
                           Map<String, String> headers) implements DeleteOperationHandler {
        @Override
        public void delete(Uid uid, OperationOptions options, ContextLookup operationContext) {
            var request = context.rest().newRequest();
            request.apiEndpoint(path);
            request.httpMethod(method != null ? method : HttpMethod.DELETE);
            request.pathParameter("id", uid.getUidValue());
            queryParameters.forEach(request::queryParameter);
            if (uidQueryParameter != null) {
                request.queryParameter(uidQueryParameter, uid.getUidValue());
            }
            headers.forEach(request::header);
            try {
                var response = context.rest().executeRequest(request, HttpResponse.BodyHandlers.ofByteArray());
                int status = response.statusCode();
                if (status < 200 || status >= 300) {
                    // A 404 becomes UnknownUidException, so deleting an already-deleted object
                    // is idempotent; the full URI (including the UID) is in the message.
                    throw HttpStatusMapper.map(status, HttpStatusMapper.OperationKind.DELETE,
                            String.valueOf(response.request().uri()), uid.getUidValue(), ErrorDetail.extract(response.body()));
                }
            } catch (ConnectorException e) {
                // ICF type was already set at the boundary (mapped status error, mapped
                // network failure) — never re-wrap it (that used to strip the 404 type).
                throw e;
            } catch (InterruptedException e) {
                throw HttpExceptionMapper.map(e, request.getBaseUri() + path);
            } catch (IOException e) {
                // Preserve any original ICF exception wrapped by the HTTP client.
                var icf = HttpExceptionMapper.unwrapIcf(e);
                if (icf != null) {
                    throw icf;
                }
                throw HttpExceptionMapper.map(e, request.getBaseUri() + path);
            } catch (Exception e) {
                throw new ConnectorException(
                        "Cannot delete object with UID " + uid.getUidValue() + " at endpoint " + path
                                + ": " + HttpExceptionMapper.causeMessage(e), e);
            }
        }
    }
}
