/*
 * Copyright (c) 2026 Evolveum and contributors
 * 
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 * 
 */
package com.evolveum.polygon.scimrest.groovy.api;

import com.evolveum.polygon.conndev.build.api.CreateOperationBuilder;
import com.evolveum.polygon.conndev.build.api.UpdateOperationBuilder;
import com.evolveum.polygon.conndev.concepts.GroovyClosures;
import com.evolveum.polygon.conndev.annotations.Script;
import com.evolveum.polygon.conndev.annotations.Yaml;
import com.evolveum.polygon.scimrest.groovy.api.scim.ScimCreateBuilder;
import com.evolveum.polygon.scimrest.yaml.binding.SupportedAttributesHandler;
import groovy.lang.Closure;
import groovy.lang.DelegatesTo;
import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.ConnectorObject;

import java.util.Set;

public interface RestCreateOperationBuilder extends RestOperationBuilder<RestCreateOperationBuilder.Endpoint>, CreateOperationBuilder {

    Endpoint endpoint(HttpMethod method, String path);

    @Override
    default Endpoint endpoint(String path) {
        return endpoint(HttpMethod.POST, path);
    }

    default Endpoint endpoint(String path, @DelegatesTo(value = Endpoint.class, strategy = Closure.DELEGATE_ONLY) Closure<?> value) {
        return GroovyClosures.callAndReturnDelegate(value, endpoint(path));
    }

    default Endpoint endpoint(HttpMethod method, String path,
                              @DelegatesTo(value = Endpoint.class, strategy = Closure.DELEGATE_ONLY)
                              @Script.Initialization
                              Closure<?> value) {
        return GroovyClosures.callAndReturnDelegate(value, endpoint(method, path));
    }

    @Yaml.Sub
    ScimCreateBuilder scim();

    default ScimCreateBuilder scim(@DelegatesTo(value = ScimCreateBuilder.class, strategy = Closure.DELEGATE_ONLY)
                                   @Script.Initialization
                                   Closure<?> value ) {
        return GroovyClosures.callAndReturnDelegate(value, scim());
    }

    interface Endpoint extends EndpointBuilder.SingleObject<Set<Attribute>, ConnectorObject>, UpdateOperationBuilder.AttributeSpecific<UpdateOperationBuilder.AttributeValueFilter, Endpoint> {
        @Yaml.Key
        void namePathCreate(String value);



        @Override
        default UpdateOperationBuilder.AttributeValueFilter supportedAttribute(String attributeName,
                                                            @DelegatesTo(value = UpdateOperationBuilder.AttributeValueFilter.class, strategy = Closure.DELEGATE_ONLY)
                                                            @Script.Initialization
                                                            Closure<?> closure) {
            return GroovyClosures.callAndReturnDelegate(closure, supportedAttribute(attributeName));
        }

        /**
         * Restricts the endpoint to the given attributes, e.g.
         * {@code supportedAttributes "externalId", "displayName"}.
         */
        default Endpoint supportedAttributes(String... attributes) {
            for (String attribute : attributes) {
                supportedAttribute(attribute);
            }
            return this;
        }

        /**
         * Marker for the YAML front-end: the {@code supportedAttributes:} block is bound by
         * {@link SupportedAttributesHandler}; the method body is unused.
         */
        @Yaml.Custom(SupportedAttributesHandler.class)
        default void supportedAttributes() {
        }
    }

}
