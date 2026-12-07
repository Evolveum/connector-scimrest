/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.scimrest.unit.scim;

import com.evolveum.polygon.conndev.api.AttributePathDeclaration;
import com.evolveum.polygon.conndev.json.OpenApiValueMapping;
import com.evolveum.polygon.scimrest.schema.ScimAttributeMapping;
import com.evolveum.polygon.scimrest.schema.ScimPathFormat;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.testng.annotations.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * Writing a flat attribute along a SCIM path that carries a value filter
 * (e.g. {@code emails[primary eq true].value}): the filter's discriminator keys are stamped
 * onto the created array entry with their original JSON type — a boolean filter value must be
 * a JSON boolean, and a numeric filter value a JSON number (bug #13667: the target rejected the
 * create with "invalid attribute type" because {@code primary} was serialized as the string
 * {@code "true"}).
 */
public class ScimValueFilterWriteTest {

    private static final JsonMapper MAPPER = new JsonMapper();

    @Test
    public void booleanFilterValueIsWrittenAsJsonBoolean() {
        var mapping = mapping("emails[primary eq true].value");
        var objectNode = MAPPER.createObjectNode();

        mapping.toJsonNode(AttributeBuilder.build("email", "jaydooo@example.com"), objectNode);

        var primary = objectNode.at("/emails/0/primary");
        assertTrue(primary.isBoolean(), "the 'primary' discriminator must be a JSON boolean, got: " + primary);
        assertTrue(primary.asBoolean());
        assertEquals(objectNode.at("/emails/0/value").asText(), "jaydooo@example.com");
        assertFalse(objectNode.has("email"), "the flat attribute name must not leak into the payload");
    }

    @Test
    public void falseFilterValueIsWrittenAsJsonBooleanFalse() {
        var mapping = mapping("phoneNumbers[primary eq false].value");
        var objectNode = MAPPER.createObjectNode();

        mapping.toJsonNode(AttributeBuilder.build("phone", "+1 555"), objectNode);

        var primary = objectNode.at("/phoneNumbers/0/primary");
        assertTrue(primary.isBoolean(), "the 'primary' discriminator must be a JSON boolean, got: " + primary);
        assertFalse(primary.asBoolean());
    }

    @Test
    public void booleanFilterValueRoundTripsThroughRead() {
        var mapping = mapping("emails[primary eq true].value");
        var objectNode = MAPPER.createObjectNode();

        mapping.toJsonNode(AttributeBuilder.build("email", "jaydooo@example.com"), objectNode);

        // the entry written with a typed discriminator is located by the same filter on read
        assertEquals(mapping.valuesFromObject(objectNode), List.of("jaydooo@example.com"));
    }

    @Test
    public void numericFilterValuesAreWrittenAsJsonNumbers() {
        var mapping = mapping("costs[price eq 100 and id eq 3000000000].value");
        var objectNode = MAPPER.createObjectNode();

        mapping.toJsonNode(AttributeBuilder.build("cost", "42"), objectNode);

        var price = objectNode.at("/costs/0/price");
        assertTrue(price.isNumber(), "the 'price' discriminator must be a JSON number, got: " + price);
        assertEquals(price.asInt(), 100);
        var id = objectNode.at("/costs/0/id");
        assertTrue(id.isNumber(), "the 'id' discriminator must be a JSON number, got: " + id);
        assertEquals(id.asLong(), 3000000000L);
    }

    @Test
    public void stringFilterValueKeepsStringType() {
        var mapping = mapping("emails[type eq \"work\"].value");
        var objectNode = MAPPER.createObjectNode();

        mapping.toJsonNode(AttributeBuilder.build("work_email", "john@example.com"), objectNode);

        var type = objectNode.at("/emails/0/type");
        assertTrue(type.isTextual(), "the 'type' discriminator must stay a JSON string, got: " + type);
        assertEquals(type.asText(), "work");
    }

    @Test
    public void nullFilterValueIsWrittenAsJsonNull() {
        var mapping = mapping("items[deleted eq null].value");
        var objectNode = MAPPER.createObjectNode();

        mapping.toJsonNode(AttributeBuilder.build("item", "a"), objectNode);

        assertTrue(objectNode.at("/items/0/deleted").isNull(), "the 'deleted' discriminator must be a JSON null");
    }

    @Test
    public void existingEntryWithTypedDiscriminatorIsReusedInsteadOfDuplicated() {
        var mapping = mapping("emails[primary eq true].value");
        var objectNode = MAPPER.createObjectNode();
        objectNode.putArray("emails").addObject()
                .put("primary", true)
                .put("value", "old@example.com");

        mapping.toJsonNode(AttributeBuilder.build("email", "new@example.com"), objectNode);

        assertEquals(objectNode.get("emails").size(), 1,
                "the existing entry matching the filter must be reused, not a second entry added");
        assertTrue(objectNode.at("/emails/0/primary").isBoolean());
        assertEquals(objectNode.at("/emails/0/value").asText(), "new@example.com");
    }

    private static ScimAttributeMapping mapping(String scimPath) {
        return new ScimAttributeMapping(
                AttributePathDeclaration.of(ScimPathFormat.INSTANCE, scimPath),
                OpenApiValueMapping.from("string", null));
    }
}
