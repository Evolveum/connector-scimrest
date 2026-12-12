/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.rest;

import com.evolveum.polygon.scimrest.groovy.api.RestSearchOptions.Continuation;
import org.identityconnectors.framework.common.exceptions.ConnectorException;

import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** Only the forward offset is taken from a continuation. Every request is rebuilt by the endpoint. */
final class ResponseLinks {
    private static final Pattern LINK = Pattern.compile("^\\s*<([^<>]+)>\\s*(.*)$");
    private static final Pattern REL = Pattern.compile("(?:^|;)\\s*rel\\s*=\\s*(?:\"([^\"]*)\"|([^;\\s]+))", Pattern.CASE_INSENSITIVE);

    private ResponseLinks() {}

    static Long next(HttpResponse<?> response, Continuation config, String offset, long current) {
        String target = null;
        for (String header : response.headers().allValues(config.header())) {
            for (String entry : split(header)) {
                var link = LINK.matcher(entry);
                if (!link.matches()) { throw new ConnectorException("Invalid pagination link"); }
                var rel = REL.matcher(link.group(2));
                if (!rel.find()) { continue; }
                var names = rel.group(1) != null ? rel.group(1) : rel.group(2);
                if (rel.find()) { throw new ConnectorException("Duplicate link relation"); }
                if (Arrays.asList(names.split("\\s+")).contains(config.relation())) {
                    if (target != null) { throw new ConnectorException("Ambiguous continuation link"); }
                    target = link.group(1);
                }
            }
        }
        if (target == null) { return null; }
        try {
            var source = response.uri();
            var next = source.resolve(URI.create(target.startsWith("?") ? source.getRawPath() + target : target));
            if (!source.getScheme().equalsIgnoreCase(next.getScheme()) || !source.getHost().equalsIgnoreCase(next.getHost())
                    || port(source) != port(next) || !source.getRawPath().equals(next.getRawPath())
                    || next.getUserInfo() != null || next.getFragment() != null) {
                throw new ConnectorException("Continuation changes the search origin or endpoint");
            }
            var before = query(source);
            var after = query(next);
            before.remove(offset);
            String raw = after.remove(offset);
            if (!before.equals(after) || raw == null || !raw.matches("[0-9]+")) {
                throw new ConnectorException("Continuation changes search parameters or omits the offset");
            }
            long value = Long.parseLong(raw);
            if (value <= current) { throw new ConnectorException("Continuation offset did not advance"); }
            return value;
        } catch (IllegalArgumentException ex) {
            throw new ConnectorException("Invalid continuation URI or offset", ex);
        }
    }

    private static int port(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static Map<String, String> query(URI uri) {
        var result = new HashMap<String, String>();
        if (uri.getRawQuery() == null) { return result; }
        for (String part : uri.getRawQuery().split("&")) {
            String[] pair = part.split("=", 2);
            String key = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            String value = pair.length == 2 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "";
            if (result.put(key, value) != null) { throw new ConnectorException("Duplicate continuation query key"); }
        }
        return result;
    }

    private static List<String> split(String header) {
        var values = new ArrayList<String>();
        boolean angle = false, quoted = false, escaped = false;
        int start = 0;
        for (int i = 0; i < header.length(); i++) {
            char c = header.charAt(i);
            if (escaped) { escaped = false; continue; }
            if (quoted && c == '\\') { escaped = true; continue; }
            if (!angle && c == '"') { quoted = !quoted; }
            if (!quoted && c == '<') { angle = true; }
            if (!quoted && c == '>') { angle = false; }
            if (!angle && !quoted && c == ',') {
                values.add(header.substring(start, i));
                start = i + 1;
            }
        }
        if (angle || quoted || escaped) { throw new ConnectorException("Unterminated continuation link"); }
        values.add(header.substring(start));
        return values;
    }
}
