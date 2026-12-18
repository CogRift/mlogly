package com.cogrift.mlogly.agent;

import mindustry.gen.Building;
import mindustry.gen.Unit;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Versioned allow-list of object fields exposed through the Agent API.
 * The catalog is deliberately explicit: native object internals are never reflected or serialized.
 */
public final class ObjectPropertyCatalog {
    private static final String SCHEMA_VERSION = "mindustry-160.5-object-v1";

    public static Map<String, Object> revisions() {
        return AgentJson.object(
            "building", schemaRevision("building"),
            "unit", schemaRevision("unit")
        );
    }

    private ObjectPropertyCatalog() {}

    public static Map<String, Object> schema(String objectType) {
        return switch (objectType) {
            case "building" -> AgentJson.object(
                "objectType", "building",
                "schemaRevision", SCHEMA_VERSION + "-building",
                "properties", List.of(
                    property("objectId", "string", false, "Stable session object identity."),
                    property("id", "integer", false, "Mindustry building ID."),
                    property("blockName", "string", false, "Native block content name."),
                    property("x", "integer", false, "Building tile X coordinate."),
                    property("y", "integer", false, "Building tile Y coordinate."),
                    property("teamId", "integer", false, "Owning Mindustry team ID."),
                    property("health", "number", false, "Current health."),
                    property("maxHealth", "number", false, "Maximum health."),
                    property("enabled", "boolean", true, "Operational enabled flag.")
                )
            );
            case "unit" -> AgentJson.object(
                "objectType", "unit",
                "schemaRevision", SCHEMA_VERSION + "-unit",
                "properties", List.of(
                    property("objectId", "string", false, "Stable session object identity."),
                    property("id", "integer", false, "Mindustry unit ID."),
                    property("unitType", "string", false, "Native unit content name."),
                    property("x", "number", false, "World X coordinate."),
                    property("y", "number", false, "World Y coordinate."),
                    property("teamId", "integer", false, "Owning Mindustry team ID."),
                    property("health", "number", false, "Current health."),
                    property("rotation", "number", false, "Current unit rotation.")
                )
            );
            default -> throw new IllegalArgumentException("Unsupported objectType: " + objectType);
        };
    }

    public static String schemaRevision(String objectType) {
        return SCHEMA_VERSION + "-" + objectType;
    }

    public static boolean isWritable(String objectType, String property) {
        return "building".equals(objectType) && "enabled".equals(property);
    }

    public static List<Map<String, Object>> values(Building building) {
        List<Map<String, Object>> result = new ArrayList<>();
        result.add(value("objectId", "string", "building:" + building.id, false));
        result.add(value("id", "integer", building.id, false));
        result.add(value("blockName", "string", building.block.name, false));
        result.add(value("x", "integer", building.tileX(), false));
        result.add(value("y", "integer", building.tileY(), false));
        result.add(value("teamId", "integer", building.team.id, false));
        result.add(value("health", "number", building.health, false));
        result.add(value("maxHealth", "number", building.maxHealth, false));
        result.add(value("enabled", "boolean", building.enabled, true));
        return result;
    }

    public static List<Map<String, Object>> values(Unit unit) {
        List<Map<String, Object>> result = new ArrayList<>();
        result.add(value("objectId", "string", "unit:" + unit.id, false));
        result.add(value("id", "integer", unit.id, false));
        result.add(value("unitType", "string", unit.type == null ? "unknown" : unit.type.name, false));
        result.add(value("x", "number", unit.x, false));
        result.add(value("y", "number", unit.y, false));
        result.add(value("teamId", "integer", unit.team.id, false));
        result.add(value("health", "number", unit.health, false));
        result.add(value("rotation", "number", unit.rotation, false));
        return result;
    }

    private static Map<String, Object> property(String name, String type, boolean writable, String description) {
        return AgentJson.object(
            "name", name,
            "type", type,
            "readable", true,
            "writable", writable,
            "description", description
        );
    }

    private static Map<String, Object> value(String name, String type, Object value, boolean writable) {
        return AgentJson.object(
            "name", name,
            "type", type,
            "value", value,
            "readable", true,
            "writable", writable
        );
    }
}
