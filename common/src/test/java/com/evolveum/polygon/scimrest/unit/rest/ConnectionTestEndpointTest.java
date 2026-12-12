/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.unit.rest;

import com.evolveum.polygon.scimrest.api.HttpRequestSpecification;
import com.evolveum.polygon.scimrest.impl.rest.ConnectionTestEndpoint;
import com.evolveum.polygon.scimrest.impl.rest.JdkHttpRequestConverter;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.testng.annotations.Test;

import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.expectThrows;

public class ConnectionTestEndpointTest {
    @Test
    public void preservesBasePathAndEncodesQueryOnlyOnce() {
        var request = new HttpRequestSpecification("https://example.test/api/");
        ConnectionTestEndpoint.apply(request, "user%20list?limit=1&name=a%26b%3Dc&literal=%2B&empty=");
        var probe = new JdkHttpRequestConverter().convert(request);
        assertEquals(probe.method(), "GET");
        assertEquals(probe.uri().getRawPath(), "/api/user%20list");
        assertEquals(probe.uri().getRawQuery(), "limit=1&name=a%26b%3Dc&literal=%2B&empty=");
    }

    @Test
    public void rejectsNonRelativeAndMalformedEndpoints() {
        for (String endpoint : List.of("https://example.test/users", "//example.test/users", "users#fragment",
                "?limit=1", "users?bad=%", "")) {
            expectThrows(ConfigurationException.class, () -> ConnectionTestEndpoint.parse(endpoint));
        }
    }
}
