/*
 * Copyright (c) 2026 Evolveum and contributors
 * 
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 * 
 */
package com.evolveum.polygon.scimrest.groovy.api.scim;

import com.evolveum.polygon.conndev.concepts.GroovyClosures;
import com.evolveum.polygon.conndev.annotations.Script;
import com.evolveum.polygon.conndev.annotations.Yaml;
import com.evolveum.polygon.scimrest.yaml.binding.SupportedAttributesHandler;
import groovy.lang.Closure;
import groovy.lang.DelegatesTo;

public interface ScimUpdateBuilder extends ScimOperationBuilder<ScimOperationBuilder.Limitations, ScimUpdateBuilder> {

    @Yaml.Sub
    Put put();

    default Put put(@DelegatesTo(value = Put.class, strategy = Closure.DELEGATE_ONLY)
                        @Script.Initialization
                        Closure<?> value) {
        return GroovyClosures.callAndReturnDelegate(value, put());
    }

    @Yaml.Sub
    Patch patch();

    default Patch patch(@DelegatesTo(value = Patch.class, strategy = Closure.DELEGATE_ONLY)
                            @Script.Initialization
                            Closure<?> value) {
        return GroovyClosures.callAndReturnDelegate(value, patch());
    }

    interface Put extends AttributeSpecific<AttributeValueFilter, Put> {

        @Yaml.Custom(SupportedAttributesHandler.class)
        default void supportedAttributes() {
        }

        @Override
        default AttributeValueFilter supportedAttribute(String attributeName,
                                                        @DelegatesTo(value = AttributeValueFilter.class, strategy = Closure.DELEGATE_ONLY)
                                                        @Script.Initialization
                                                        Closure<?> closure) {
            return GroovyClosures.callAndReturnDelegate(closure, supportedAttribute(attributeName));
        }

    }

    interface Patch extends AttributeSpecific<AttributeValueFilter, Patch> {

        @Yaml.Custom(SupportedAttributesHandler.class)
        default void supportedAttributes() {
        }

        @Override
        default AttributeValueFilter supportedAttribute(String attributeName,
                                                @DelegatesTo(value = AttributeValueFilter.class, strategy = Closure.DELEGATE_ONLY)
                                                    @Script.Initialization
                                                    Closure<?> closure) {
            return GroovyClosures.callAndReturnDelegate(closure, supportedAttribute(attributeName));
        }

    }

    interface AttributeValueFilter extends ScimOperationBuilder.AttributeValueFilter<ScimUpdateBuilder.AttributeLimitations> {

        AttributeLimitations limitations(@DelegatesTo(value = AttributeLimitations.class, strategy = Closure.DELEGATE_ONLY)
                                             @Script.Initialization
                                             Closure<?> definition);
    }

    interface AttributeLimitations extends ScimOperationBuilder.AttributeLimitations {

        // FIXME: This could be SCIM operation enum
        String ADD = "add";
        String REPLACE = "replace";
        String REMOVE = "remove";

        AttributeLimitations operations(String... operations);
    }
}