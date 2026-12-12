/*
 * Copyright (c) 2026 Evolveum and contributors
 * 
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 * 
 */
package com.evolveum.polygon.scimrest.groovy.operation;

import com.evolveum.polygon.conndev.annotations.Yaml;
import com.evolveum.polygon.scimrest.yaml.binding.YamlData;
import com.evolveum.polygon.conndev.spi.ObjectUpdateOperation;
import com.evolveum.polygon.scimrest.impl.rest.mapping.JsonWrites;
import com.evolveum.polygon.scimrest.impl.rest.mapping.MappedRest;
import com.evolveum.polygon.scimrest.impl.rest.mapping.Memberships;
import com.evolveum.polygon.scimrest.groovy.endpoint.DeclarativeResponseBuilder;
import com.evolveum.polygon.scimrest.groovy.endpoint.DeclarativeRequestBuilder;
import com.evolveum.polygon.scimrest.groovy.endpoint.AbstractSingleObjectEndpointBuilder;
import com.evolveum.polygon.scimrest.groovy.schema.BaseOperationSupportBuilder;
import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;

import com.evolveum.polygon.conndev.concepts.GroovyClosures;

import com.evolveum.polygon.conndev.api.AttributeSupport;
import com.evolveum.polygon.conndev.api.ContextLookup;
import com.evolveum.polygon.conndev.build.api.UpdateOperationBuilder;
import com.evolveum.polygon.conndev.build.api.UpdateOperationBuilder.UpdateRequest;
import com.evolveum.polygon.conndev.groovy.AbstractUpdateOperationBuilder;
import com.evolveum.polygon.scimrest.JacksonBodyHandler;
import com.evolveum.polygon.scimrest.groovy.api.EndpointBuilder;
import com.evolveum.polygon.scimrest.groovy.api.GroovyContentTypeMixin;
import com.evolveum.polygon.scimrest.groovy.api.HttpMethod;
import com.evolveum.polygon.scimrest.groovy.api.RestUpdateOperationBuilder;
import com.evolveum.polygon.scimrest.groovy.api.scim.ScimUpdateBuilder;
import com.evolveum.polygon.conndev.spi.UpdateOperationHandler;
import com.evolveum.polygon.scimrest.impl.scim.ScimPatchOperations;
import com.evolveum.polygon.scimrest.impl.scim.ScimPatchUpdateHandler;
import com.evolveum.polygon.scimrest.impl.scim.ScimPutUpdateHandler;
import com.evolveum.polygon.scimrest.lookup.LookupValueConverter;
import com.evolveum.polygon.scimrest.schema.RestAttributeDefinition;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import com.unboundid.scim2.common.messages.PatchOpType;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import com.evolveum.polygon.scimrest.impl.rest.ErrorDetail;
import com.evolveum.polygon.scimrest.impl.rest.HttpExceptionMapper;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper;
import groovy.lang.Closure;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.objects.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;

public class RestUpdateOperationBuilderImpl extends AbstractUpdateOperationBuilder<RestObjectClassDefinition>
        implements RestUpdateOperationBuilder {

    private final List<EndpointImpl> endpoints = new ArrayList<>();
    private ScimUpdateBuilderImpl scim;

    public RestUpdateOperationBuilderImpl(BaseOperationSupportBuilder parent) {
        super(parent);
    }

    private ObjectUpdateOperation mappedOperation;

    public void operation(ObjectUpdateOperation value) {
        if (mappedOperation != null) throw new IllegalArgumentException("Only one mapped update operation may be defined");
        mappedOperation = value;
    }

    @Override
    public ObjectUpdateOperation build() {
        if (mappedOperation == null) return super.build();
        if (!endpoints.isEmpty() || scim != null) {
            throw new IllegalArgumentException("Mapped update cannot be combined with another handler");
        }
        return mappedOperation;
    }

    @Yaml.Key
    @Yaml.ValueParser(YamlData.class)
    public void mapped(Map<String, Object> declaration) {
        operation(new MappedRest((RestConnectorContext) parent.context, parent.getObjectClass(), declaration)::update);
    }

    @Yaml.Key
    @Yaml.ValueParser(YamlData.class)
    public void relationshipWrite(Map<String, Object> declaration) {
        operation(new JsonWrites((RestConnectorContext) parent.context, parent.getObjectClass(), declaration)::update);
    }

    @Yaml.Key
    @Yaml.ValueParser(YamlData.class)
    public void directMemberships(Map<String, Object> declaration) {
        operation(new Memberships((RestConnectorContext) parent.context, parent.getObjectClass(), declaration)::direct);
    }

    @Override
    public Endpoint endpoint(HttpMethod method, String path) {
        for (var endpoint : endpoints) {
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
    public ScimUpdateBuilder scim() {
        if (this.scim == null) {
            this.scim = new ScimUpdateBuilderImpl((RestConnectorContext) parent.context);
        }
        return scim;
    }

    @Override
    protected boolean isEmpty() {
        return endpoints.isEmpty() && scimNotUsed();
    }

    @Override
    protected Collection<UpdateOperationHandler> collectHandlers() {
        var handlers = new ArrayList<UpdateOperationHandler>();
        handlers.addAll(endpoints.stream().map(EndpointImpl::build).toList());

        // Add SCIM handler if configured
        if (scim != null && scim.isEnabled()) {
            var scimHandler = scim.build();
            if (scimHandler != null) {
                handlers.add(scimHandler);
            }
        }

        return handlers;
    }

    private boolean scimNotUsed() {
        // SCIM update is active by default (PATCH); it is only skipped when the SCIM block is
        // not present (REST-only object class) or explicitly disabled.
        return scim == null || !scim.isEnabled();
    }

    private RestAttributeDefinition resolveAttribute(String key, String endpointPath) {
        return parent.getObjectClass().requireAttribute(
                key, "when defining supported attributes for update endpoint '" + endpointPath + "'");
    }

    class EndpointImpl extends AbstractSingleObjectEndpointBuilder<UpdateRequest, ConnectorObject, EndpointImpl> implements Endpoint  {

        private final RequestBuilderImpl request = new RequestBuilderImpl();
        private final ResponseBuilderImpl response = new ResponseBuilderImpl();
        protected final AttributeSupport.SupportBuilder<Endpoint> supportedAttributes = new AttributeSupport.SupportBuilder<>(this);

        private boolean readMerge;

        @Override
        public void updateMode(String value) {
            if (!"readMerge".equals(value)) {
                throw new IllegalArgumentException("Unknown update mode: " + value);
            }
            readMerge = true;
        }

        public EndpointImpl(String path) {
            super(path);
        }

        @Override
        public EndpointImpl self() {
            return this;
        }

        @Override
        public UpdateOperationBuilder.AttributeValueFilter supportedAttribute(String attributeName) {
            // Fail fast at configuration time when the name does not reference a defined attribute
            resolveAttribute(attributeName, path);
            return supportedAttributes.supportedAttribute(attributeName);
        }

        @Override
        public UpdateOperationBuilder.AttributeValueFilter supportedAttribute(String attributeName, Closure<?> closure) {
            var attr = supportedAttribute(attributeName);
            return GroovyClosures.callAndReturnDelegate(closure, attr);
        }

        @Override
        public Endpoint supportedAttributes(String... attributes) {
            for (String attribute: attributes){

                supportedAttribute(attribute);
            }
            return this;
        }

        @Override
        public RequestBuilder<UpdateRequest> request() {
            return request;
        }

        @Override
        public ResponseBuilder<Set<AttributeDelta>> response() {
            return response;
        }

        UpdateOperationHandler build() {
            var supportedAttrs = new HashMap<String, AttributeSupport>();

            for (var supported : supportedAttributes.entries()) {
                var attr = resolveAttribute(supported.getKey(), path);
                supportedAttrs.put(attr.connId().getName(), supported.getValue().build(attr));
            }

            if (readMerge) {
                if (httpMethod != HttpMethod.PUT || !GroovyContentTypeMixin.APPLICATION_JSON.equals(request.contentType)
                        || request.bodyTransformer != null || supportedAttrs.isEmpty()) {
                    throw new IllegalArgumentException("readMerge needs a JSON PUT with named writable attributes");
                }
                for (var field : parent.getObjectClass().attributes()) {
                    var info = field.connId();
                    boolean selected = supportedAttrs.containsKey(info.getName());
                    if ((info.isUpdateable() && !Uid.NAME.equals(info.getName())) != selected || selected && (!info.isReadable()
                            || !info.isReturnedByDefault() || info.isMultiValued() || field.json() == null)) {
                        throw new IllegalArgumentException("readMerge needs all readable writable scalar fields: " + info.getName());
                    }
                }
            }
            if (GroovyContentTypeMixin.APPLICATION_JSON.equals(request.contentType) && request.bodyTransformer == null) {
                request.bodyTransformer = new DefaultSerializationTransformer(
                        parent.getObjectClass(), supportedAttrs, readMerge,
                        ((RestConnectorContext) parent.context).lookupConverter());
            }

            if (request.contentType != null && request.bodyTransformer == null) {
                throw new ConnectorException("Content type was specified, but missing implementation of body method");
            }

            return new EndpointHandler((RestConnectorContext) parent.context,
                    path,
                    request.contentType,
                    httpMethod,
                    request.bodyTransformer,
                    parent.getObjectClass(),
                    supportedAttrs,
                    true,
                    request.queryParameters,
                    request.headers,
                    response.buildObjectExtractor(path)
            );
        }
    }

    private static class RequestBuilderImpl extends DeclarativeRequestBuilder<UpdateRequest> implements EndpointBuilder.RequestBuilder<UpdateRequest> {

        @Override
        public EndpointBuilder.RequestBuilder<UpdateRequest> body(Closure<byte[]> bodyTransformer) {
            throw new UnsupportedOperationException(
                    "Custom request bodies are not supported for update endpoints — the body is built from the supported attributes");
        }
    }

    private static class ResponseBuilderImpl extends DeclarativeResponseBuilder<Set<AttributeDelta>> implements EndpointBuilder.ResponseBuilder<Set<AttributeDelta>> {

    }

    record EndpointHandler(RestConnectorContext context, String path, String contentType,
                           HttpMethod method,
                           Function<? super UpdateRequest, byte[]> requestBody,
                           RestObjectClassDefinition objectClass,
                           Map<String, AttributeSupport> supportedAttributes,
                            boolean requiresOriginalState,
                            Map<String, Object> queryParameters,
                            Map<String, String> headers,
                            Function<Object, ObjectNode> responseObject) implements UpdateOperationHandler {

        @Override
        public UpdateOperationHandler.UpdateResponse update(
                UpdateRequest updateRequest, OperationOptions options, ContextLookup operationContext) {
            var request = context.rest().newRequest();
            request.apiEndpoint(path);
            request.httpMethod(method);
            // FIXME: Use proper path parameter computation
            request.pathParameter("id", updateRequest.uid().getUidValue());
            queryParameters.forEach(request::queryParameter);
            headers.forEach(request::header);

            if (contentType != null) {
                request.header("Content-Type", contentType);
                request.body(requestBody.apply(updateRequest));
            }
            var uid = updateRequest.uid();
            try {
                var response = context.rest().executeRequest(request, new JacksonBodyHandler<>(ObjectNode.class, "endpoint " + path));
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    // A 2xx without a JSON object body (204 No Content, or a 200/201 without a
                    // response body) confirms exactly the changes that were sent — report them
                    // as applied. When the body carries the updated object, the values the
                    // remote actually holds replace the sent ones.
                    var body = responseObject.apply(response.body());
                    return new UpdateOperationHandler.UpdateResponse(
                            uid, AppliedChangeResolver.resolve(objectClass, updateRequest.attributeDeltaSet(), body));
                }
                throw HttpStatusMapper.map(status, HttpStatusMapper.OperationKind.UPDATE,
                        String.valueOf(response.request().uri()), uid.getUidValue(),
                        ErrorDetail.extract(response.body()));
            } catch (ConnectorException e) {
                // ICF type was already set at the boundary (mapped status error, parse error,
                // mapped network failure) — never re-wrap or relabel it.
                throw e;
            } catch (InterruptedException e) {
                throw HttpExceptionMapper.map(e, request.getBaseUri() + path);
            } catch (IOException e) {
                // The JDK wraps body-handler errors (e.g. a JSON parse error) into an IOException —
                // surface the original ICF type instead of relabeling it a transient I/O failure.
                var icf = HttpExceptionMapper.unwrapIcf(e);
                if (icf != null) {
                    throw icf;
                }
                throw HttpExceptionMapper.map(e, request.getBaseUri() + path);
            } catch (Exception e) {
                throw new ConnectorException(
                        "Cannot update object with UID " + uid.getUidValue() + " at endpoint " + path
                                + ": " + HttpExceptionMapper.causeMessage(e), e);
            }
        }

        @Override
        public Capability<AttributeDelta, UpdateOperationHandler> canHandle(Collection<AttributeDelta> request, OperationOptions options) {
            if (supportedAttributes.isEmpty()) {
                return new Capability<>(this, request);
            }
            var handled = new ArrayList<AttributeDelta>();
            for (var attr : request) {
                var support = supportedAttributes.get(attr.getName());
                if (support != null && support.isSupported(attr)) {
                    handled.add(attr);
                }
            }
            return new Capability<>(this, handled);
        }
    }

    /**
     * Computes the set of changes an endpoint confirmed as applied.
     *
     * <p>Without a response body (HTTP 204, or a 200/201 without a body) the remote system
     * accepted exactly the changes that were sent, so the sent deltas are reported as applied.
     * When the body carries the updated object, each sent delta is replaced by the value the
     * remote actually holds (resolved through the attribute's JSON mapping); attributes the
     * body does not carry are reported with the sent delta unchanged.</p>
     */
    private static final class AppliedChangeResolver {

        private AppliedChangeResolver() {
        }

        static Set<AttributeDelta> resolve(RestObjectClassDefinition objectClass,
                                           Collection<AttributeDelta> sent, ObjectNode body) {
            if (body == null) {
                return Set.copyOf(sent);
            }
            var applied = new LinkedHashSet<AttributeDelta>();
            for (var delta : sent) {
                var definition = objectClass.attributeFromConnIdName(delta.getName());
                var values = (definition != null && definition.json() != null)
                        ? definition.json().valuesFromObject(body) : null;
                if (values != null) {
                    var nonNull = values.stream().filter(Objects::nonNull).toList();
                    if (!nonNull.isEmpty()) {
                        var appliedDelta = new AttributeDeltaBuilder().setName(delta.getName());
                        for (var value : nonNull) {
                            appliedDelta.addValueToReplace(value);
                        }
                        applied.add(appliedDelta.build());
                        continue;
                    }
                }
                applied.add(delta);
            }
            return applied;
        }
    }

    private record DefaultSerializationTransformer(RestObjectClassDefinition schema,
                                                   HashMap<String, AttributeSupport> supportedAttrs,
                                                   boolean readMerge,
                                                   LookupValueConverter lookupConverter) implements Function<UpdateRequest, byte[]> {

        public static final JsonNodeFactory FACTORY = new JsonNodeFactory();

        @Override
        public byte[] apply(UpdateRequest request) {
            var obj = FACTORY.objectNode();
            Map<String, AttributeDelta> changes = new LinkedHashMap<>();
            for (var delta : request.attributeDeltaSet()) {
                if (changes.put(delta.getName(), delta) != null) {
                    throw new IllegalArgumentException("Duplicate delta: " + delta.getName());
                }
            }
            if (readMerge && (request.before() == null || !request.uid().equals(request.before().getUid())
                    || !supportedAttrs.keySet().containsAll(changes.keySet()))) {
                throw new ConnectorException("Replacement needs the matching original object and supported changes");
            }
            for (String name : readMerge ? supportedAttrs.keySet() : changes.keySet()) {
                var delta = changes.get(name);
                var definition = schema.attributeFromConnIdName(name);
                if (definition == null) {
                    throw new IllegalArgumentException("Unknown attribute: " + name);
                }
                Attribute attr = null;
                if (request.before() != null) {
                    attr = request.before().getAttributeByName(name);
                }
                if (readMerge && (attr == null && definition.connId().isRequired()
                        || attr != null && attr.getAttributeValueCompleteness() == AttributeValueCompleteness.INCOMPLETE)) {
                    throw new ConnectorException("Incomplete pre-read for replacement field " + name);
                }
                if (attr == null && delta == null) {
                    continue;
                }
                var updated = delta == null ? attr : applyDelta(delta, attr);
                if (lookupConverter != null) {
                    var converted = lookupConverter.toNative(request.clazz(), Set.of(updated));
                    if (!converted.isEmpty()) {
                        updated = converted.iterator().next();
                    }
                }
                boolean clear = delta != null && delta.getValuesToReplace() != null
                        && delta.getValuesToReplace().isEmpty();
                definition.json().toJsonNode(updated, obj, clear);
            }
            return obj.toPrettyString().getBytes(StandardCharsets.UTF_8);
        }

        private static Attribute applyDelta(AttributeDelta delta, Attribute original) {
            if (delta.getValuesToReplace() != null) {
                return AttributeBuilder.build(delta.getName(), delta.getValuesToReplace());
            }
            if (original == null || original.getAttributeValueCompleteness() != AttributeValueCompleteness.COMPLETE) {
                throw new ConnectorException("Original object omitted or incompletely returned update attribute: " + delta.getName());
            }
            var values = new ArrayList<>(original.getValue() != null
                    ? original.getValue() : List.of());
            if (delta.getValuesToRemove() != null) {
                for (var removed : delta.getValuesToRemove()) {
                    values.removeIf(existing -> sameValue(existing, removed));
                }
            }
            if (delta.getValuesToAdd() != null) {
                for (var added : delta.getValuesToAdd()) {
                    if (values.stream().noneMatch(existing -> sameValue(existing, added))) {
                        values.add(added);
                    }
                }
            }
            return AttributeBuilder.build(delta.getName(), values);
        }

        private static boolean sameValue(Object left, Object right) {
            if (left instanceof ConnectorObjectReference a && right instanceof ConnectorObjectReference b) {
                var aUid = AttributeUtil.getUidAttribute(a.getValue().getAttributes());
                var bUid = AttributeUtil.getUidAttribute(b.getValue().getAttributes());
                if (aUid == null || bUid == null) {
                    throw new ConnectorException("Reference updates require UIDs");
                }
                return Objects.equals(a.getValue().getObjectClass(), b.getValue().getObjectClass())
                        && aUid.equals(bUid);
            }
            return Objects.equals(left, right);
        }
    }

    private class ScimUpdateBuilderImpl implements ScimUpdateBuilder {

        private ScimPutBuilder put;
        private ScimPatchBuilder patch;
        private boolean enabled = true;
        private final RestConnectorContext context;

        public ScimUpdateBuilderImpl(RestConnectorContext context) {
            this.context = context;
        }

        @Override
        public ScimUpdateBuilder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        @Override
        public boolean isEnabled() {
            return enabled;
        }

        @Override
        public Limitations limitations() {
            return null;
        }

        @Override
        public Limitations limitations(Closure<?> closure) {
            return null;
        }

        @Override
        public Put put() {
            if (put == null) {
                put = new ScimPutBuilder();
            }
            return put;
        }

        @Override
        public Patch patch() {
            if (patch == null) {
                patch = new ScimPatchBuilder();
            }
            return patch;
        }

        protected UpdateOperationHandler build() {
            if (!enabled) {
                return null;
            }
            var objectClass = parent.getObjectClass().objectClass();
            var scimContext = ((RestConnectorContext) parent.context).scim();
            if (put != null && patch != null) {
                throw new IllegalArgumentException("Select either SCIM PATCH or PUT for " + objectClass);
            }
            if (put != null) {
                var supported = put.supportedAttributes;
                return new ScimPutUpdateHandler(objectClass, scimContext,
                        supported.isEmpty() ? null : supported);
            }
            Set<String> supported = null;
            Map<String, ScimPatchOperations.PatchAttrConfig> patchConfig = null;
            if (patch != null) {
                supported = patch.supportedAttributes;
                patchConfig = buildPatchConfig(patch.perAttribute);
            }
            return new ScimPatchUpdateHandler(objectClass, scimContext,
                    supported != null && supported.isEmpty() ? null : supported, patchConfig);
        }

        private Map<String, ScimPatchOperations.PatchAttrConfig> buildPatchConfig(Map<String, AttrData> perAttribute) {
            if (perAttribute == null || perAttribute.isEmpty()) {
                return null;
            }
            var config = new HashMap<String, ScimPatchOperations.PatchAttrConfig>();
            for (var entry : perAttribute.entrySet()) {
                var data = entry.getValue();
                config.put(entry.getKey(), new ScimPatchOperations.PatchAttrConfig(
                        toPatchOpTypes(data.operations), data.maxPerRequest, data.pinnedValues));
            }
            return config;
        }

        private static Set<PatchOpType> toPatchOpTypes(Set<String> operations) {
            if (operations == null) {
                return null;
            }
            var result = new HashSet<PatchOpType>();
            for (var op : operations) {
                result.add(PatchOpType.valueOf(op.toUpperCase(Locale.ROOT)));
            }
            return result;
        }
    }

    /** Per-attribute SCIM update configuration collected from the {@code supportedAttribute} DSL. */
    private static final class AttrData {
        List<Object> pinnedValues;
        Set<String> operations;
        int maxPerRequest = ScimPatchOperations.PatchAttrConfig.UNLIMITED;
    }

    /**
     * The {@code supportedAttribute(name) { ... }} filter for the SCIM put/patch builders. Records a
     * pinned value ({@code value}) and per-attribute limitations ({@code operations},
     * {@code maxPerRequest}) into the owning attribute's {@link AttrData}.
     */
    private static final class ScimUpdateFilter implements ScimUpdateBuilder.AttributeValueFilter {

        private final AttrData data;
        private final LimitationsImpl limitations;

        ScimUpdateFilter(AttrData data) {
            this.data = data;
            this.limitations = new LimitationsImpl(data);
        }

        @Override
        public UpdateOperationBuilder.AttributeValueFilter value(Object value) {
            if (data.pinnedValues == null) {
                data.pinnedValues = new ArrayList<>();
            }
            data.pinnedValues.add(value);
            return this;
        }

        @Override
        public UpdateOperationBuilder.AttributeValueFilter transition(Object oldValue, Object newValue) {
            return this;
        }

        @Override
        public ScimUpdateBuilder.AttributeLimitations limitations() {
            return limitations;
        }

        @Override
        public ScimUpdateBuilder.AttributeLimitations limitations(Closure<?> definition) {
            return GroovyClosures.callAndReturnDelegate(definition, limitations());
        }

        private static final class LimitationsImpl implements ScimUpdateBuilder.AttributeLimitations {
            private final AttrData data;

            LimitationsImpl(AttrData data) {
                this.data = data;
            }

            @Override
            public ScimUpdateBuilder.AttributeLimitations maxPerRequest(int maximum) {
                data.maxPerRequest = maximum;
                return this;
            }

            @Override
            public ScimUpdateBuilder.AttributeLimitations operations(String... operations) {
                data.operations = new HashSet<>(List.of(operations));
                return this;
            }
        }
    }

    private String scimAttributeName(String name) {
        // Groovy scripts may already use ConnId names, while YAML uses protocol-side aliases.
        var schema = parent.getObjectClass();
        var attr = schema.attributeFromConnIdName(name);
        return (attr != null ? attr : schema.requireAttribute(name, "in SCIM update"))
                .connId().getName();
    }

    private class ScimPatchBuilder implements ScimUpdateBuilder.Patch {

        final Set<String> supportedAttributes = new LinkedHashSet<>();
        final Map<String, AttrData> perAttribute = new HashMap<>();

        @Override
        public ScimUpdateBuilder.AttributeValueFilter supportedAttribute(String attribute) {
            var name = scimAttributeName(attribute);
            supportedAttributes.add(name);
            return new ScimUpdateFilter(perAttribute.computeIfAbsent(name, k -> new AttrData()));
        }
    }

    private class ScimPutBuilder implements ScimUpdateBuilder.Put {

        final Set<String> supportedAttributes = new LinkedHashSet<>();
        final Map<String, AttrData> perAttribute = new HashMap<>();

        @Override
        public ScimUpdateBuilder.AttributeValueFilter supportedAttribute(String attribute) {
            var name = scimAttributeName(attribute);
            supportedAttributes.add(name);
            return new ScimUpdateFilter(perAttribute.computeIfAbsent(name, k -> new AttrData()));
        }
    }

}
