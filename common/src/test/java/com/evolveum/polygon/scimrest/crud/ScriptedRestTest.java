/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.crud;

import com.evolveum.polygon.conndev.groovy.GroovyScriptLoader;
import com.evolveum.polygon.scimrest.api.HttpRequestSpecification;
import com.evolveum.polygon.scimrest.groovy.handler.GroovyRestHandlerBuilder;
import com.evolveum.polygon.scimrest.impl.rest.JdkHttpRequestConverter;
import com.evolveum.polygon.scimrest.impl.rest.RestContext;
import com.evolveum.polygon.scimrest.yaml.YamlRestHandlerLoader;
import com.evolveum.polygon.scimrest.support.AbstractCrudConnectorTest;
import com.evolveum.polygon.scimrest.support.YamlOperationsConnector;

import javax.net.ssl.SSLSession;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.concurrent.Flow;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.testng.Assert.*;

/** Run native request conversion and body handling against an ordered set of in-memory replies. */
abstract class ScriptedRestTest extends AbstractCrudConnectorTest {
    protected final List<HttpRequestSpecification> sent = new ArrayList<>();
    protected final ArrayDeque<Reply> replies = new ArrayDeque<>();

    @Override
    protected void setUpWireMock() {
        sent.clear();
        replies.clear();
    }

    protected record Response(HttpRequest request, int statusCode, HttpHeaders headers, Object body)
            implements HttpResponse<Object>, HttpResponse.ResponseInfo {
        public URI uri() { return request.uri(); }
        public Optional<HttpResponse<Object>> previousResponse() { return Optional.empty(); }
        public Optional<SSLSession> sslSession() { return Optional.empty(); }
        public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    protected record Reply(String body, int status, String link) {
        HttpResponse<?> deliver(HttpRequestSpecification spec, HttpResponse.BodyHandler<?> handler) {
            var request = new JdkHttpRequestConverter().convert(spec);
            var headers = HttpHeaders.of(link == null ? Map.of() : Map.of("Link", List.of(link)), (k, v) -> true);
            var subscriber = handler.apply(new Response(request, status, headers, null));
            subscriber.onSubscribe(new Flow.Subscription() {
                public void request(long n) {}
                public void cancel() {}
            });
            subscriber.onNext(List.of(ByteBuffer.wrap(body.getBytes(StandardCharsets.UTF_8))));
            subscriber.onComplete();
            return new Response(request, status, headers, subscriber.getBody().toCompletableFuture().join());
        }
    }

    protected void json(String body) {
        replies.add(new Reply(body, 200, null));
    }

    protected YamlOperationsConnector connector(String schema, String connidSchema, String yamlDocument) {
        var config = new SimpleConfig(1);
        var transport = new RestContext(config, null) {
            @Override
            public HttpResponse<?> executeRequest(HttpRequestSpecification spec, HttpResponse.BodyHandler<?> handler) {
                sent.add(spec);
                assertFalse(replies.isEmpty(), "Unexpected request to " + spec.getApiEndpoint());
                return replies.remove().deliver(spec, handler);
            }
        };
        var connector = new YamlOperationsConnector() {
            @Override
            protected void initializeObjectClassHandler(GroovyScriptLoader builder) {
                context().rest(transport);
                new YamlRestHandlerLoader((GroovyRestHandlerBuilder) builder, getConfiguration().groovyContext())
                        .loadFromString(yamlDocument);
            }
        }.withSchema(schema, connidSchema);
        connector.init(config);
        return connector;
    }
}
