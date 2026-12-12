/*
 * Copyright (c) 2025 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.groovy.connector;

import com.evolveum.polygon.scimrest.groovy.api.AuthenticationCustomizationBuilder;
import com.evolveum.polygon.scimrest.groovy.api.RestObjectClassSchemaBuilder;
import com.evolveum.polygon.scimrest.groovy.handler.GroovyRestHandlerBuilder;
import com.evolveum.polygon.scimrest.groovy.handler.RestHandlerBuilder;
import com.evolveum.polygon.scimrest.groovy.schema.BaseOperationSupportBuilder;
import com.evolveum.polygon.scimrest.groovy.schema.SchemaDefinitionLoader;
import com.evolveum.polygon.scimrest.lookup.LookupValueConverter;
import com.evolveum.polygon.scimrest.yaml.YamlRestHandlerLoader;

import com.evolveum.polygon.conndev.spi.ClassHandlerConnectorBase;
import com.evolveum.polygon.conndev.groovy.BaseGroovyConnectorConfiguration;
import com.evolveum.polygon.conndev.groovy.GroovyExceptionSanitizer;
import com.evolveum.polygon.conndev.groovy.GroovyScriptValidator;
import com.evolveum.polygon.conndev.groovy.ScriptError;
import com.evolveum.polygon.conndev.groovy.ScriptValidationRequest;
import com.evolveum.polygon.conndev.groovy.ScriptValidationResult;
import com.evolveum.polygon.conndev.spi.ObjectClassHandler;
import com.evolveum.polygon.conndev.yaml.GroovyScriptCompiler;
import com.evolveum.polygon.conndev.yaml.ScriptResources;
import com.evolveum.polygon.conndev.yaml.YamlSchemaLoader;
import com.evolveum.polygon.conndev.yaml.decl.GroovySyntaxChecker;
import com.evolveum.polygon.conndev.yaml.decl.YamlScriptValidator;
import com.evolveum.polygon.scimrest.api.AuthorizationCustomizer;
import com.evolveum.polygon.scimrest.config.RestClientConfiguration;
import com.evolveum.polygon.scimrest.config.ScimClientConfiguration;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper;
import com.evolveum.polygon.scimrest.impl.rest.ConnectionTestEndpoint;
import com.evolveum.polygon.scimrest.impl.rest.HttpExceptionMapper;
import com.evolveum.polygon.scimrest.impl.scim.ScimExceptionMapper;
import com.evolveum.polygon.scimrest.impl.scim.ScimHttpErrorException;
import com.evolveum.polygon.scimrest.schema.RestSchema;
import com.evolveum.polygon.scimrest.schema.RestSchemaBuilderImpl;
import java.io.InputStreamReader;

import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.exceptions.ConnectionBrokenException;
import org.identityconnectors.framework.common.exceptions.ConnectionFailedException;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.exceptions.InvalidCredentialException;
import org.identityconnectors.framework.common.objects.*;
import org.identityconnectors.framework.common.objects.filter.Filter;
import org.identityconnectors.framework.spi.Configuration;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

public abstract class AbstractGroovyRestConnector extends ClassHandlerConnectorBase<RestConnectorContext> {

    private GroovyRestHandlerBuilder handlersBuilder;

    @Deprecated
    protected AbstractGroovyRestConnector() {
        this(true);
    }

    protected AbstractGroovyRestConnector(boolean reinitializeOnEachCall) {
        super(reinitializeOnEachCall);
    }

    @Override
    public BaseGroovyConnectorConfiguration getConfiguration() {
        return context.configuration();
    }

    @Override
    public RestConnectorContext context() {
        return context;
    }

    @Override
    public ObjectClassHandler handlerFor(ObjectClass objectClass) throws UnsupportedOperationException {
        initializeCore();
        initializeHandlers();
        var handler =  context.handlerFor(objectClass);
        if (handler == null) {
            throw new UnsupportedOperationException("Cannot find handler for " + objectClass);
        }
        return handler;
    }

    @Override
    public void init(Configuration cfg) {
        if (cfg instanceof BaseGroovyConnectorConfiguration groovyConf) {
            context = new RestConnectorContext(groovyConf);
            coreInitialized = false;
            fullyInitialized = false;
            disposed.set(false);
        } else {
            throw new ConfigurationException(
                    "Configuration must be an instance of AbstractGroovyConnectorConfiguration, got: "
                            + (cfg == null ? "null" : cfg.getClass().getName()));
        }
    }

    @Override
    public void test() {
        getConfiguration().validate();
        boolean reused = coreInitialized && !shouldReinitialize();
        initializeCore();
        // A SCIM-only configuration need not implement the optional REST mixin.
        var endpoint = getConfiguration() instanceof RestClientConfiguration cfg ? cfg.getRestTestEndpoint() : null;
        if (endpoint == null) {
            // Initial discovery already contacted /Schemas. A pooled connector must still
            // verify connectivity on subsequent calls without changing its cached schema.
            if (reused && context.isScimEnabled()) {
                probeScim("Schemas");
            }
            return;
        }

        if (context.rest() != null && context.rest().isPreferenceActive()) {
            context.rest().runProbe();
        } else if (context.isScimEnabled() && context.rest() == null) {
            probeScim(endpoint);
        } else if (context.rest() != null) {
            var testUrl = ((RestClientConfiguration) getConfiguration()).getBaseAddress() + endpoint;
            var request = context.rest().newRequest();
            ConnectionTestEndpoint.apply(request, endpoint);
            try {
                var response = context.rest().executeRequest(request, HttpResponse.BodyHandlers.discarding());
                if (!isSuccess(response.statusCode())) {
                    throw testEndpointStatusException(response.statusCode(), null, testUrl, null);
                }
            } catch (IOException e) {
                // Timeouts and connection problems become the ICF types midPoint retries
                // (OperationTimeoutException / ConnectionFailedException) instead of a
                // generic wrap.
                throw HttpExceptionMapper.map(e, testUrl);
            } catch (IllegalArgumentException e) {
                // A bad base address is misconfiguration, not a connection problem.
                throw new ConfigurationException("DNS or URI configuration error: " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ConnectionBrokenException("Test request to " + testUrl + " was interrupted", e);
            }
        } else {
            // Neither REST nor SCIM could be initialized (missing base URL/SCIM base URL, or
            // missing credentials) - there is nothing to probe, so this must fail loudly
            // instead of silently reporting success.
            throw new ConfigurationException(
                    "Cannot test connectivity: neither a REST nor a SCIM client could be initialized. "
                            + "Check that the base URL/SCIM base URL and the required authentication "
                            + "credentials are configured.");
        }
    }

    private void probeScim(String endpoint) {
        var relative = ConnectionTestEndpoint.parse(endpoint);
        var base = context.scim().scimBaseUrl();
        var testUrl = (base.endsWith("/") ? base : base + "/")
                + (endpoint.startsWith("/") ? relative.toString().substring(1) : relative);
        try (var response = context.scim().httpClient().target(testUrl).request().get()) {
            if (!isSuccess(response.getStatus())) {
                throw testEndpointStatusException(response.getStatus(), null, testUrl, null);
            }
        } catch (ConnectorException e) {
            throw e;
        } catch (Exception e) {
            var httpError = ScimExceptionMapper.findHttpError(e);
            if (httpError != null) {
                throw testEndpointStatusException(httpError.status(), httpError.detail(), testUrl, e);
            }
            throw ScimExceptionMapper.mapFailure(e, testUrl);
        }
    }

    @Override
    public Uid create(ObjectClass objectClass, Set<Attribute> createAttributes, OperationOptions options) {
        return withStandardIcfBoundary(() -> super.create(objectClass, createAttributes, options));
    }

    @Override
    public void delete(ObjectClass objectClass, Uid uid, OperationOptions options) {
        withStandardIcfBoundary(() -> {
            super.delete(objectClass, uid, options);
            return null;
        });
    }

    @Override
    public void executeQuery(ObjectClass objectClass, Filter query, ResultsHandler handler, OperationOptions options) {
        withStandardIcfBoundary(() -> {
            super.executeQuery(objectClass, query, handler, options);
            return null;
        });
    }

    @Override
    public Set<AttributeDelta> updateDelta(ObjectClass objclass, Uid uid, Set<AttributeDelta> modifications, OperationOptions options) {
        return withStandardIcfBoundary(() -> super.updateDelta(objclass, uid, modifications, options));
    }

    @Override
    public void sync(ObjectClass objectClass, SyncToken token, SyncResultsHandler handler, OperationOptions options) {
        withStandardIcfBoundary(() -> {
            super.sync(objectClass, token, handler, options);
            return null;
        });
    }

    @Override
    public SyncToken getLatestSyncToken(ObjectClass objectClass) {
        return withStandardIcfBoundary(() -> super.getLatestSyncToken(objectClass));
    }

    @Override
    public Schema schema() {
        initializeCore();
        initializeHandlers();
        return operationSchema();
    }

    @Override
    public void dispose() {
        disposed.set(true);
    }

    protected abstract void initializeAuthorizationHandler(GroovyRestHandlerBuilder builder);

    protected AuthorizationCustomizer<RestClientConfiguration> authorizationCustomizer() {
        return (c,v) -> {};
    }

    /**
     * Validates the candidate script against a throwaway target seeded with all currently
     * deployed sibling scripts (via {@link #schemaResources} / {@link #operationResources}, minus
     * {@code filename} itself), so cross-references to them (e.g. a schema attribute's {@code
     * referencedObjectClass}) resolve during evaluation and build, and so the candidate replaces
     * rather than merges with its own old content. For a schema candidate that builds
     * successfully, also re-checks every deployed operation script against the candidate schema
     * (not the currently deployed one), since a schema change can break an operation script that
     * references the changed definitions. A YAML candidate ({@link
     * ScriptValidationRequest#isYaml()}) goes through {@link #validateYamlSchema}/{@link
     * #validateYamlOperations} instead, under the same contract.
     */
    @Override
    protected ScriptValidationResult validateScript(ScriptValidationRequest request) throws Exception {
        return switch (request.artifactKind()) {
            case ScriptValidationRequest.ARTIFACT_KIND_SCHEMA -> validateSchema(request);
            case ScriptValidationRequest.ARTIFACT_KIND_AUTHENTICATION -> validateAuthentication(request);
            case ScriptValidationRequest.ARTIFACT_KIND_OPERATION -> validateOperations(request);
            case null, default -> throw new IllegalArgumentException(
                    "Unsupported artifactKind: " + request.artifactKind());
        };
    }

    private ScriptValidationResult validateSchema(ScriptValidationRequest request) {
        if (request.isYaml()) {
            return validateYamlSchema(request);
        }
        var builder = new RestSchemaBuilderImpl(getClass(), context);
        var loader = new SchemaDefinitionLoader(context.configuration().groovyContext(), builder);
        var siblingsResult = loadSchemaSiblings(loader, request);
        RestSchema[] candidateSchema = new RestSchema[1];
        var schemaResult = GroovyScriptValidator.validate(
                loader::parse, () -> {
                    builder.applyStructuralRules();
                    candidateSchema[0] = builder.build();
                }, request.scriptText(), request.operation());
        var combinedSchemaResult = combine(siblingsResult, schemaResult);
        if (combinedSchemaResult.status() != ScriptValidationResult.Status.OK
                || !ScriptValidationRequest.SCRIPT_OPERATION_BUILD.equals(request.operation())) {
            return combinedSchemaResult;
        }
        return validateOperationsAgainstCandidateSchema(candidateSchema[0]);
    }

    private ScriptValidationResult validateOperations(ScriptValidationRequest request) {
        if (request.isYaml()) {
            return validateYamlOperations(request);
        }
        initializeCore();
        var builder = new GroovyRestHandlerBuilder(context.configuration().groovyContext(), context);
        var siblingsResult = loadOperationSiblings(builder, request);
        var primaryResult = GroovyScriptValidator.validate(builder::parse, builder::build, request.scriptText(), request.operation());
        return combine(siblingsResult, primaryResult);
    }

    /**
     * Validates an authentication script on its own, without initializing the connector: it runs
     * before credentials exist, when SCIM discovery would be rejected, and it needs neither the
     * discovered schema nor the deployed operation scripts.
     */
    private ScriptValidationResult validateAuthentication(ScriptValidationRequest request) {
        var builder = new GroovyRestHandlerBuilder(context.configuration().groovyContext(), context);
        var result = request.isYaml()
                ? YamlScriptValidator.validate(
                        request,
                        document -> GroovySyntaxChecker.checkOperations(document, BaseOperationSupportBuilder.class,
                                AuthenticationCustomizationBuilder.class, new GroovyScriptCompiler(context.configuration().groovyContext())),
                        () -> new YamlRestHandlerLoader(builder, context.configuration().groovyContext()).loadFromString(request.scriptText()),
                        builder::build)
                : GroovyScriptValidator.validate(builder::parse, builder::build, request.scriptText(), request.operation());
        return ScriptValidationResult.combined(result.errors());
    }

    /**
     * Loads every currently deployed schema sibling (minus {@link ScriptValidationRequest#allOverrides}),
     * then each {@link ScriptValidationRequest#overrides} entry as in-memory candidate content instead of
     * its still-deployed (possibly broken) version — attributing any override's own load failure to its
     * {@code source} filename, and collecting one per broken override instead of aborting on the first.
     */
    private ScriptValidationResult loadSchemaSiblings(SchemaDefinitionLoader loader, ScriptValidationRequest request) {
        schemaResources(request.allOverrides().keySet()).forEach(loader::loadFromResource);
        var errors = new ArrayList<ScriptError>();
        request.overrides().forEach((resource, content) -> {
            try {
                loader.loadFromString(resource, content);
            } catch (Exception e) {
                errors.add(overrideLoadError(resource, e));
            }
        });
        return ScriptValidationResult.combined(errors);
    }

    /** Same as {@link #loadSchemaSiblings}, for operation/handler scripts. */
    private ScriptValidationResult loadOperationSiblings(RestHandlerBuilder builder, ScriptValidationRequest request) {
        for (String resource : operationResources(request.allOverrides().keySet())) {
            loadOperationSibling(builder, resource);
        }
        var errors = new ArrayList<ScriptError>();
        request.overrides().forEach((resource, content) -> {
            try {
                loadOperationSiblingFromString(builder, resource, content);
            } catch (Exception e) {
                errors.add(overrideLoadError(resource, e));
            }
        });
        return ScriptValidationResult.combined(errors);
    }

    /** Merges the leaf errors of two validation results into one combined-shape result. */
    private static ScriptValidationResult combine(ScriptValidationResult first, ScriptValidationResult second) {
        var errors = new ArrayList<ScriptError>(first.errors());
        errors.addAll(second.errors());
        return ScriptValidationResult.combined(errors);
    }

    /**
     * Formats an override's load failure, re-attributing {@code source} to its real filename —
     * Groovy's own stack-frame-based detection ({@link GroovyScriptValidator#error}) can't identify
     * an unnamed/synthetic script, since the override content was never loaded from a named resource.
     */
    private static ScriptError overrideLoadError(String resource, Exception e) {
        var detected = GroovyScriptValidator.error(ScriptError.Phase.EVALUATE, GroovyExceptionSanitizer.sanitize(e)).errors().getFirst();
        return new ScriptError(detected.phase(), detected.message(), detected.line(), detected.column(), resource);
    }

    private void initializeCore() {
        if (disposed.get()) {
            return;
        }
        if (shouldReinitialize() || !coreInitialized) {
            initializeCore0();
            coreInitialized = true;
            fullyInitialized = false;
        }
    }

    private void initializeHandlers() {
        if (disposed.get()) {
            return;
        }
        if (shouldReinitialize() || !fullyInitialized) {
            initializeHandlers0();
            fullyInitialized = true;
        }
    }

    private void initializeCore0() {
        try {
            var schemaBuilder = new RestSchemaBuilderImpl(getClass(), context);
            var schemaLoader = new SchemaDefinitionLoader(context.configuration().groovyContext(), schemaBuilder);
            initializeSchema(schemaLoader);

            handlersBuilder = context.handlerBuilder(context.configuration().groovyContext());
            initializeAuthorizationHandler(handlersBuilder);

            context.initializeRest(handlersBuilder.restCustomizer());
            context.initializeScim(handlersBuilder.scimCustomizer());
            if (context.isScimEnabled()) {
                context.scim().initialize();
                context.scim().contributeToSchema(schemaBuilder).applyRules();
            }

            schemaBuilder.applyStructuralRules();
            context.schema(schemaBuilder.build());
            context.lookupConverter(new LookupValueConverter(context.schema(), this::searchAllCachedClass));
        } catch (ConnectorException e) {
            // ICF type was already set at the boundary (network failure, bad credentials,
            // SCIM discovery) — never re-wrap or relabel it.
            throw e;
        } catch (Exception e) {
            // A broken Groovy schema script, a missing script resource or an inconsistent
            // schema definition all make the connector unusable by configuration.
            throw new ConfigurationException(
                    "Failed to initialize the connector configuration: " + HttpExceptionMapper.causeMessage(e), e);
        }
    }

    private void initializeHandlers0() {
        try {
            if (context.isScimEnabled()) {
                context.scim().contributeToHandlers(handlersBuilder);
            }

            initializeObjectClassHandler(handlersBuilder);

            context.handlers(handlersBuilder.build());
        } catch (ConnectorException e) {
            // ICF type was already set at the boundary — never re-wrap or relabel it.
            throw e;
        } catch (Exception e) {
            // A broken Groovy operation script or an inconsistent handler definition makes
            // the connector unusable by configuration.
            throw new ConfigurationException(
                    "Failed to build the connector operation handlers: " + HttpExceptionMapper.causeMessage(e), e);
        }
    }

    /**
     * Classifies the outcome of a test-endpoint probe: 401/403 are bad credentials, 404 is a
     * misconfigured test endpoint, anything else is a (transient) connection problem.
     */
    private static RuntimeException testEndpointStatusException(int status, String detail, String testUrl, Throwable cause) {
        String tail = (detail == null || detail.isBlank()) ? "" : ": " + detail;
        String base = "HTTP " + status + " at " + testUrl + tail;
        return switch (status) {
            case 401, 403 -> new InvalidCredentialException("Authentication required: " + base, cause);
            case 404 -> new ConfigurationException("Test endpoint returned 404 (check the configured test endpoint): " + base, cause);
            default -> new ConnectionFailedException("Connection failed: " + base, cause);
        };
    }

    private boolean isSuccess(int statusCode) {
        return statusCode >= 200 && statusCode < 400;
    }

    // --------------------------------------------------------------------------
    // Top-level boundary safety net
    // --------------------------------------------------------------------------
    //
    // The SCIM operation handlers translate {@link ScimHttpErrorException} (a custom
    // transport carrier) into the concrete ICF type for their operation. But the ConnId
    // base rethrows any {@code ConnectorException} verbatim, so a handler that forgets the
    // translation would leak the custom type to the ConnId layer, where it is not a
    // recognized built-in exception. These overrides guarantee the translation happens at
    // the boundary no matter what, using a kind-neutral default (the per-operation,
    // kind-specific translation is still done by the handlers themselves).

    private <T> T withStandardIcfBoundary(Callable<T> operation) {
        try {
            return operation.call();
        } catch (ScimHttpErrorException e) {
            // Last-resort translation so the custom carrier never reaches the ConnId layer.
            throw ScimExceptionMapper.map(e, HttpStatusMapper.OperationKind.GET, null);
        } catch (RuntimeException e) {
            // Jersey wraps the ScimHttpErrorException thrown by the client response filters in a
            // ProcessingException — recover the typed error from the cause chain so neither the
            // custom carrier nor the bare ProcessingException reaches the ConnId layer.
            var httpError = ScimExceptionMapper.findHttpError(e);
            if (httpError != null) {
                throw ScimExceptionMapper.map(httpError, HttpStatusMapper.OperationKind.GET, null);
            }
            throw e;
        } catch (Exception e) {
            throw new ConnectorException(e);
        }
    }

    /**
     * YAML counterpart of the schema branch above — {@code compile} only runs the static syntax
     * check, {@code build} loads the candidate for real via {@link YamlSchemaLoader} onto a
     * throwaway builder seeded with the deployed siblings.
     */
    private ScriptValidationResult validateYamlSchema(ScriptValidationRequest request) {
        var builder = new RestSchemaBuilderImpl(getClass(), context);
        var loader = new SchemaDefinitionLoader(context.configuration().groovyContext(), builder);
        var siblingsResult = loadSchemaSiblings(loader, request);

        RestSchema[] candidateSchema = new RestSchema[1];
        var result = YamlScriptValidator.validate(
                request,
                document -> GroovySyntaxChecker.checkObjectClasses(document, RestObjectClassSchemaBuilder.class,
                        new GroovyScriptCompiler(context.configuration().groovyContext())),
                () -> new YamlSchemaLoader(builder, context.configuration().groovyContext()).load(request.scriptText()),
                () -> {
                    builder.applyStructuralRules();
                    candidateSchema[0] = builder.build();
                });
        var combinedResult = combine(siblingsResult, result);
        if (combinedResult.status() != ScriptValidationResult.Status.OK
                || !ScriptValidationRequest.SCRIPT_OPERATION_BUILD.equals(request.operation())) {
            return combinedResult;
        }
        return validateOperationsAgainstCandidateSchema(candidateSchema[0]);
    }

    /**
     * YAML counterpart of the operations branch above — same split as {@link #validateYamlSchema}.
     * Sibling resources are dispatched per file extension ({@link #loadOperationSibling}), since
     * {@link GroovyRestHandlerBuilder#loadFromResource} only reads Groovy.
     */
    private ScriptValidationResult validateYamlOperations(ScriptValidationRequest request) {
        initializeCore();
        var builder = new GroovyRestHandlerBuilder(context.configuration().groovyContext(), context);
        var siblingsResult = loadOperationSiblings(builder, request);
        var primaryResult = YamlScriptValidator.validate(
                request,
                document -> GroovySyntaxChecker.checkOperations(document, BaseOperationSupportBuilder.class,
                        AuthenticationCustomizationBuilder.class, new GroovyScriptCompiler(context.configuration().groovyContext())),
                () -> new YamlRestHandlerLoader(builder, context.configuration().groovyContext()).loadFromString(request.scriptText()),
                builder::build);
        return combine(siblingsResult, primaryResult);
    }

    private void loadOperationSibling(RestHandlerBuilder builder, String resource) {
        if (ScriptResources.isYaml(resource)) {
            new YamlRestHandlerLoader(builder, context.configuration().groovyContext())
                    .load(new InputStreamReader(getClass().getResourceAsStream(resource)), resource);
        } else {
            ((GroovyRestHandlerBuilder) builder).loadFromResource(resource);
        }
    }

    /** Same dispatch as {@link #loadOperationSibling}, for an override's in-memory candidate content. */
    private void loadOperationSiblingFromString(RestHandlerBuilder builder, String resource, String content) {
        if (ScriptResources.isYaml(resource)) {
            new YamlRestHandlerLoader(builder, context.configuration().groovyContext()).loadFromString(content);
        } else {
            ((GroovyRestHandlerBuilder) builder).loadFromString(content);
        }
    }

    private ScriptValidationResult validateOperationsAgainstCandidateSchema(RestSchema candidateSchema) {
        var candidateContext = new RestConnectorContext(context.configuration());
        candidateContext.schema(candidateSchema);
        candidateContext.lookupConverter(new LookupValueConverter(candidateSchema, this::searchAllCachedClass));
        var checks = operationResources(List.<String>of()).stream()
                .<Callable<ScriptValidationResult>>map(resource -> () -> {
                    var handlerBuilder = new GroovyRestHandlerBuilder(context.configuration().groovyContext(), candidateContext);
                    return GroovyScriptValidator.validateResource(() -> loadOperationSibling(handlerBuilder, resource), handlerBuilder::build);
                })
                .toList();
        return GroovyScriptValidator.combine(checks);
    }
  private List<ConnectorObject> searchAllCachedClass(String objectClassName) {
        var results = new ArrayList<ConnectorObject>();
        try {
            executeQuery(new ObjectClass(objectClassName), null, results::add, new OperationOptions(Map.of()));
        } catch (UnsupportedOperationException e) {
            throw new ConfigurationException("Cached object class '" + objectClassName
                    + "' has no search operation declared. Lookup cannot be initialized!", e);
        }
        return List.copyOf(results);
    }
}
