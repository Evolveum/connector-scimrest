/*
 * Copyright (c) 2025 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.schema;

import com.evolveum.polygon.conndev.concepts.GroovyClosures;
import com.evolveum.polygon.conndev.concepts.SourceLocation;
import com.evolveum.polygon.conndev.schema.AbstractRelationshipBuilder;
import com.evolveum.polygon.scimrest.groovy.api.RestRelationshipBuilder;
import groovy.lang.Closure;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.objects.AttributeInfo;

public class RelationshipBuilderImpl implements RestRelationshipBuilder, GroovyClosures.ClosureExecutionAware {

    private final RestSchemaBuilderImpl schemaBuilder;

    final String name;
    ParticipantBuilder subject;
    ParticipantBuilder object;

    public RelationshipBuilderImpl(String name, RestSchemaBuilderImpl schemaBuilder) {
        this.name = name;
        this.schemaBuilder = schemaBuilder;
    }

    private ParticipantBuilder participant(String objectClass) {
        // Capture the script location of the participant declaration for configuration errors.
        return new ParticipantBuilder(this, schemaBuilder.objectClass(objectClass), SourceLocation.capture());
    }

    @Override
    public Participant subject(String objectClass, Closure<?> closure) {
        if (subject == null) {
            subject = participant(objectClass);
        }
        return GroovyClosures.callAndReturnDelegate(closure,subject);
    }

    @Override
    public Participant object(String objectClass, Closure<?> closure) {
        if (object == null) {
            object = participant(objectClass);
        }
        return GroovyClosures.callAndReturnDelegate(closure,object);
    }

    /**
     * Runs after the relationship closure has been executed.
     *
     * <p>Configures the side mappings, failing with a {@link ConfigurationException} when a
     * participant declares no reference attribute (instead of surfacing a
     * {@code NullPointerException}).</p>
     *
     * <p>Wires the relationship storage when a participant is marked as the owner via
     * {@code owner(...)}: the <em>other</em> side's reference attribute records the owner
     * side, so writes applied to it are transformed into owner-side updates of each
     * referenced object. At most one participant may be the owner; when neither is, the
     * relationship keeps its legacy behavior (writes go to the updated resource itself).</p>
     *
     * @throws ConfigurationException if either participant declares no reference attribute,
     *                                 or if both participants are marked as the owner
     */
    @Override
    public void afterExecution() {
        if (subject != null && object != null) {
            // configure side mappings.
            var subjectAttribute = requireParticipantAttribute(subject, "subject");
            var objectAttribute = requireParticipantAttribute(object, "object");

            subjectAttribute.objectClass(object.objectClass().getObjectClassValue());
            subjectAttribute.role(AttributeInfo.RoleInReference.SUBJECT);

            objectAttribute.objectClass(subject.objectClass().getObjectClassValue());
            objectAttribute.role(AttributeInfo.RoleInReference.OBJECT);

            wireRelationshipStorage(subject, subjectAttribute, object, objectAttribute);
        }
    }

    /**
     * Wires the relationship storage from the participants' {@code owner(...)} markers: the
     * non-owner side's reference attribute records where the relationship data is actually
     * stored, so that the connector framework transforms writes applied to it into
     * owner-side updates of each referenced object (see the conndev relationship strategy
     * handlers {@code RelationshipUpdateOperationHandler} / {@code RelationshipAttributeCreateHandler}).
     */
    private void wireRelationshipStorage(ParticipantBuilder subjectParticipant,
            ParticipantBuilder.AttributeBuilder subjectAttribute,
            ParticipantBuilder objectParticipant, ParticipantBuilder.AttributeBuilder objectAttribute) {
        boolean subjectOwner = subjectParticipant.owner();
        boolean objectOwner = objectParticipant.owner();
        if (subjectOwner && objectOwner) {
            throw new ConfigurationException("Relationship '" + name + "': both participants are marked as the "
                    + "owner of the relationship; exactly one side may store the relationship data "
                    + "(keep owner() on one participant only)");
        }
        if (subjectOwner) {
            // The subject side stores the relationship; the object side's attribute routes to it.
            objectAttribute.relationshipStorage(
                    subjectParticipant.objectClass().getObjectClassValue(), subjectAttribute.name());
        } else if (objectOwner) {
            // The object side stores the relationship; the subject side's attribute routes to it.
            subjectAttribute.relationshipStorage(
                    objectParticipant.objectClass().getObjectClassValue(), objectAttribute.name());
        }
    }

    /**
     * Returns the participant's reference attribute, failing fast when it was not declared.
     *
     * @param participant the participant to check
     * @param side the participant's role within the relationship ({@code "subject"} or {@code "object"})
     * @return the participant's reference attribute
     * @throws ConfigurationException if the participant declares no reference attribute
     */
    private ParticipantBuilder.AttributeBuilder requireParticipantAttribute(ParticipantBuilder participant, String side) {
        var attribute = participant.attribute();
        if (attribute == null) {
            throw new ConfigurationException(AbstractRelationshipBuilder.missingAttributeMessage(
                    name, side, participant.objectClass().getObjectClassValue(), participant.location()));
        }
        return attribute;
    }
}
