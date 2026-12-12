/*
 * Copyright (c) 2026 Evolveum and contributors
 * 
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 * 
 */
package com.evolveum.polygon.scimrest.groovy.api.scim;


import com.evolveum.polygon.conndev.concepts.GroovyClosures;
import com.evolveum.polygon.conndev.annotations.Script;
import com.evolveum.polygon.conndev.build.api.SearchHandlerBuilder;
import com.evolveum.polygon.conndev.annotations.Yaml;
import com.evolveum.polygon.scimrest.yaml.binding.ScimSupportedFiltersHandler;
import groovy.lang.Closure;
import groovy.lang.DelegatesTo;

public interface ScimSearchBuilder extends ScimOperationBuilder<ScimSearchBuilder.Limitations, ScimSearchBuilder> {

    /** Number of resources requested from the server at a time (default 25). */
    @Yaml.Key
    ScimSearchBuilder pageSize(int count);

    @Override
    @Yaml.Sub
    Limitations limitations();

    @Override
    default Limitations limitations(@DelegatesTo(value = Limitations.class, strategy = Closure.DELEGATE_ONLY)
                            @Script.Initialization
                            Closure<?> closure) {
        return GroovyClosures.callAndReturnDelegate(closure, limitations());
    }

    interface Limitations extends ScimOperationBuilder.Limitations, SearchHandlerBuilder<Limitations> {
        @Yaml.Custom(ScimSupportedFiltersHandler.class)
        default void supportedFilters() {
        }

    }

}
