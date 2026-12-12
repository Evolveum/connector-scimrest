/*
 * Copyright (c) 2026 Evolveum and contributors
 * 
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 * 
 */
package com.evolveum.polygon.scimrest.groovy.api;

import com.evolveum.polygon.conndev.build.api.DeleteOperationBuilder;
import com.evolveum.polygon.conndev.concepts.GroovyClosures;
import com.evolveum.polygon.conndev.annotations.Yaml;
import groovy.lang.Closure;
import groovy.lang.DelegatesTo;
import org.identityconnectors.framework.common.objects.Uid;

public interface RestDeleteOperationBuilder extends RestObjectOperationBuilder<RestDeleteOperationBuilder.Endpoint>, DeleteOperationBuilder {

    @Override
    Endpoint endpoint(HttpMethod method, String path);


    @Override
    default Endpoint endpoint(String path) {
        return endpoint(HttpMethod.DELETE, path);
    }

    @Override
    default Endpoint endpoint(HttpMethod method, String path,
                                      @DelegatesTo(value = EndpointBuilder.SingleObject.class, strategy = Closure.DELEGATE_ONLY) Closure<?> value) {
        return GroovyClosures.callAndReturnDelegate(value, endpoint(method, path));
    }

    @Override
    default Endpoint endpoint(String path, @DelegatesTo(value = EndpointBuilder.SingleObject.class, strategy = Closure.DELEGATE_ONLY) Closure<?> value) {
        return GroovyClosures.callAndReturnDelegate(value, endpoint(path));
    }

    @Yaml.Sub
    Scim scim();

    default Scim scim(@DelegatesTo(value = Scim.class, strategy = Closure.DELEGATE_ONLY) Closure<?> value ) {
        return GroovyClosures.callAndReturnDelegate(value, scim());
    }

    interface Scim {
        @Yaml.Key
        Scim enabled(boolean enabled);
    }

    interface Endpoint extends EndpointBuilder.SingleObject<Uid,Void> {
        @Yaml.Key
        void uidQueryParameter(String value);


    }

}
