package com.cogrift.mlogly.agent;

import mindustry.Vars;
import mindustry.game.Schematic;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.InflaterInputStream;

/**
 * Bounded validation and metadata extraction for the native Mindustry .msch Base64 format.
 * Serialization and decompression remain delegated to Mindustry's own Schematics codec.
 */
public final class SchematicBase64Support {
    public static final int MAX_BASE64_CHARS = 950_000;
    public static final int MAX_DIMENSION = 128;
    public static final int MAX_TILES = MAX_DIMENSION * MAX_DIMENSION;
    public static final int MAX_DECOMPRESSED_BYTES = 16 * 1024 * 1024;

    private SchematicBase64Support() {}

    public static String validateEncoded(String value) {
        if (value == null) throw new IllegalArgumentException("base64 must be a string");
        String encoded = value.strip();
        if (encoded.isEmpty()) throw new IllegalArgumentException("base64 must not be empty");
        if (encoded.length() > MAX_BASE64_CHARS) {
            throw new IllegalArgumentException("schematic Base64 exceeds maxSchematicBase64Chars");
        }
        if (!encoded.startsWith(Vars.schematicBaseStart)) {
            throw new IllegalArgumentException("schematic Base64 must start with " + Vars.schematicBaseStart);
        }

        final byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("schematic Base64 is not valid standard Base64", invalid);
        }

        if (bytes.length < 5
            || bytes[0] != 'm' || bytes[1] != 's' || bytes[2] != 'c' || bytes[3] != 'h') {
            throw new IllegalArgumentException("schematic payload has an invalid native msch header");
        }
        int version = bytes[4] & 0xff;
        if (version > 1) {
            throw new IllegalArgumentException("schematic format version " + version + " is newer than Mindustry 160.5");
        }
        validateDecompressedSize(bytes);
        return encoded;
    }

    private static void validateDecompressedSize(byte[] bytes) {
        try (InflaterInputStream input = new InflaterInputStream(
            new ByteArrayInputStream(bytes, 5, bytes.length - 5))) {
            byte[] buffer = new byte[8192];
            int read;
            long total = 0;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > MAX_DECOMPRESSED_BYTES) {
                    throw new IllegalArgumentException(
                        "schematic decompressed payload exceeds " + MAX_DECOMPRESSED_BYTES + " bytes");
                }
            }
        } catch (IllegalArgumentException invalid) {
            throw invalid;
        } catch (IOException invalid) {
            throw new IllegalArgumentException("schematic compressed payload is invalid", invalid);
        }
    }

    public static Map<String, Object> metadata(Schematic schematic) {
        if (schematic == null) throw new IllegalArgumentException("decoded schematic is null");
        if (schematic.width < 1 || schematic.height < 1
            || schematic.width > MAX_DIMENSION || schematic.height > MAX_DIMENSION) {
            throw new IllegalArgumentException("schematic dimensions must be within 1..128");
        }
        if (schematic.tiles.size > MAX_TILES) {
            throw new IllegalArgumentException("schematic tile count exceeds " + MAX_TILES);
        }

        TreeMap<String, Integer> counts = new TreeMap<>();
        for (Schematic.Stile tile : schematic.tiles) {
            if (tile == null || tile.block == null) {
                throw new IllegalArgumentException("schematic contains a tile without a block");
            }
            if (tile.x < 0 || tile.y < 0 || tile.x >= schematic.width || tile.y >= schematic.height) {
                throw new IllegalArgumentException("schematic tile coordinate is outside its declared dimensions");
            }
            counts.merge(tile.block.name, 1, Integer::sum);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", schematic.name());
        result.put("description", schematic.description());
        result.put("width", schematic.width);
        result.put("height", schematic.height);
        result.put("tileCount", schematic.tiles.size);
        result.put("blockCounts", counts);
        return result;
    }

    public static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.US_ASCII));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte item : digest) result.append(String.format("%02x", item));
            return result.toString();
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
