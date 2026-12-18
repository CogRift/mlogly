package com.cogrift.mlogly.agent;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ObjectPropertyCatalogTest {
    @Test
    void buildingSchemaIsVersionedAndExplicitlyMarksOnlyEnabledWritable() {
        Map<String, Object> schema = ObjectPropertyCatalog.schema("building");
        assertEquals("building", schema.get("objectType"));
        assertTrue(String.valueOf(schema.get("schemaRevision")).startsWith("mindustry-160.5"));

        List<?> properties = (List<?>) schema.get("properties");
        assertTrue(properties.size() >= 8);
        long writable = properties.stream().map(Map.class::cast)
            .filter(property -> Boolean.TRUE.equals(property.get("writable"))).count();
        assertEquals(1, writable);
        assertTrue(ObjectPropertyCatalog.isWritable("building", "enabled"));
        assertFalse(ObjectPropertyCatalog.isWritable("building", "health"));
        assertFalse(ObjectPropertyCatalog.isWritable("building", "teamId"));
    }

    @Test
    void unitSchemaHasNoImplicitlyWritableProperties() {
        Map<String, Object> schema = ObjectPropertyCatalog.schema("unit");
        List<?> properties = (List<?>) schema.get("properties");
        assertFalse(properties.isEmpty());
        assertTrue(properties.stream().map(Map.class::cast)
            .noneMatch(property -> Boolean.TRUE.equals(property.get("writable"))));
        assertFalse(ObjectPropertyCatalog.isWritable("unit", "rotation"));
    }

    @Test
    void rejectsUnknownObjectTypes() {
        assertThrows(IllegalArgumentException.class, () -> ObjectPropertyCatalog.schema("world"));
    }
}
