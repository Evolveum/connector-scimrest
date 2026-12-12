/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.rest;

import com.evolveum.polygon.scimrest.api.HttpRequestSpecification;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/** A configured test endpoint is relative to the configured service base URL. */
public final class ConnectionTestEndpoint {
    private ConnectionTestEndpoint() {
    }

    public static URI parse(String endpoint) {
        try {
            var uri = URI.create(endpoint);
            if (uri.isAbsolute() || uri.getRawAuthority() != null || uri.getRawFragment() != null
                    || uri.getRawPath() == null || uri.getRawPath().isBlank()) {
                throw new IllegalArgumentException("Expected a relative path");
            }
            return uri;
        } catch (IllegalArgumentException e) {
            throw new ConfigurationException("Invalid relative connection test endpoint", e);
        }
    }

    public static void apply(HttpRequestSpecification request, String endpoint) {
        var uri = parse(endpoint);
        request.subpath(uri.getRawPath());
        if (uri.getRawQuery() != null) {
            for (var pair : uri.getRawQuery().split("&")) {
                var parts = pair.split("=", 2);
                // The request converter preserves encoded keys and encodes each value once.
                request.queryParameter(parts[0], parts.length == 1 ? "" :
                        URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
            }
        }
    }
}
