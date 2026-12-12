/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.impl.rest;

import com.evolveum.polygon.conndev.api.ContextLookup;
import com.evolveum.polygon.conndev.api.FilterSpecification;
import com.evolveum.polygon.conndev.spi.ObjectSearchOperation;
import com.evolveum.polygon.scimrest.schema.RestObjectClassDefinition;
import org.identityconnectors.framework.common.objects.*;
import org.identityconnectors.framework.common.objects.filter.AttributeFilter;
import org.identityconnectors.framework.common.objects.filter.Filter;

import java.util.*;

/** Evaluate declared predicates on resolved objects before applying caller selection and paging. */
public record ClientFilterSearch(ObjectSearchOperation source, RestObjectClassDefinition schema,
                                 List<FilterSpecification> predicates) implements ObjectSearchOperation {
    @Override
    public void executeQuery(ContextLookup context, Filter filter, ResultsHandler handler, OperationOptions options) {
        if (!(filter instanceof AttributeFilter local) || predicates.stream().noneMatch(p -> p.matches(filter))) {
            source.executeQuery(context, filter, handler, options);
            return;
        }
        var window = new SearchWindow(options, false);
        var requested = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Collections.addAll(requested, Uid.NAME, Name.NAME);
        if (options != null && options.getAttributesToGet() != null) {
            Collections.addAll(requested, options.getAttributesToGet());
        }
        if (options == null || Boolean.TRUE.equals(options.getReturnDefaultAttributes())
                || options.getAttributesToGet() == null && !Boolean.FALSE.equals(options.getReturnDefaultAttributes())) {
            for (var field : schema.attributes()) {
                if (field.connId() != null && field.connId().isReturnedByDefault()) { requested.add(field.connId().getName()); }
            }
        }
        var internal = new TreeSet<>(requested);
        internal.add(local.getName());
        var upstream = new HashMap<String, Object>();
        if (options != null) { upstream.putAll(options.getOptions()); }
        upstream.remove(OperationOptions.OP_PAGE_SIZE);
        upstream.remove(OperationOptions.OP_PAGED_RESULTS_COOKIE);
        upstream.remove(OperationOptions.OP_PAGED_RESULTS_OFFSET);
        upstream.put(OperationOptions.OP_ATTRIBUTES_TO_GET, internal.toArray(String[]::new));
        upstream.put(OperationOptions.OP_RETURN_DEFAULT_ATTRIBUTES, false);

        class Matching implements ResultsHandler {
            boolean stopped;
            boolean more;

            public boolean handle(ConnectorObject row) {
                if (stopped || more) { return false; }
                if (!local.accept(row)) { return true; }
                if (window.complete()) { more = true; return false; }
                if (!window.include()) { return true; }
                var projected = new ConnectorObjectBuilder().setObjectClass(row.getObjectClass());
                row.getAttributes().stream().filter(a -> requested.contains(a.getName())).forEach(projected::addAttribute);
                stopped = !handler.handle(projected.build());
                return !stopped;
            }
        }
        var matching = new Matching();
        source.executeQuery(context, null, matching, new OperationOptions(upstream));
        SearchWindow.finish(handler, matching.more ? window.cookie() : null, matching.stopped);
    }
}
