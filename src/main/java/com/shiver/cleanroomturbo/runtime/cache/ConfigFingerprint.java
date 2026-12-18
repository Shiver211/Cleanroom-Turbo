package com.shiver.cleanroomturbo.runtime.cache;

import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Properties;
import java.util.TreeMap;
import java.util.TreeSet;

final class ConfigFingerprint {
    private ConfigFingerprint() {}

    static String hash(String relativePath, byte[] bytes) {
        String path = relativePath.toLowerCase(Locale.ROOT);
        if (!path.endsWith(".json") && !path.endsWith(".properties") && !path.endsWith(".cfg")) {
            return Sha256.of(bytes);
        }
        try {
            String text = StandardCharsets.UTF_8
                    .newDecoder()
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            String normalized = switch (path.substring(path.lastIndexOf('.'))) {
                case ".properties" -> properties(text);
                case ".json" -> json(text);
                case ".cfg" -> text.startsWith("# Configuration file") ? forgeConfig(text) : null;
                default -> null;
            };
            if (normalized != null) {
                return "normalized:" + Sha256.of(normalized.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException | IllegalArgumentException ignored) {
            // Non-standard syntax or encoding: retain the original byte-level identity.
        }
        return Sha256.of(bytes);
    }

    private static String properties(String text) throws IOException {
        var properties = new Properties();
        properties.load(new StringReader(text));
        var out = new StringBuilder(text.length());
        for (String key : new TreeSet<>(properties.stringPropertyNames())) {
            appendString(out, key);
            appendString(out, properties.getProperty(key));
        }
        return out.toString();
    }

    // Length prefixes keep embedded separators and line breaks unambiguous.
    private static void appendString(StringBuilder out, String value) {
        out.append(value.length()).append(':').append(value);
    }

    private static String json(String text) throws IOException {
        var reader = new JsonReader(new StringReader(text));
        reader.setStrictness(Strictness.STRICT);
        var out = new StringBuilder(text.length());
        appendValue(reader, out);
        return reader.peek() == JsonToken.END_DOCUMENT ? out.toString() : null;
    }

    // Only objects need sorting. Stream arrays and primitives without building a second JSON tree.
    private static void appendValue(JsonReader reader, StringBuilder out) throws IOException {
        switch (reader.peek()) {
            case BEGIN_OBJECT -> {
                var fields = new TreeMap<String, String>();
                reader.beginObject();
                int start = out.length();
                while (reader.hasNext()) {
                    String key = reader.nextName();
                    appendValue(reader, out);
                    if (fields.put(key, out.substring(start)) != null) {
                        throw new IOException("Duplicate JSON key");
                    }
                    out.setLength(start);
                }
                reader.endObject();
                out.append('{');
                fields.forEach((key, value) -> {
                    appendString(out, key);
                    out.append(value);
                });
                out.append('}');
            }
            case BEGIN_ARRAY -> {
                reader.beginArray();
                out.append('[');
                while (reader.hasNext()) {
                    appendValue(reader, out);
                }
                out.append(']');
                reader.endArray();
            }
            case STRING -> appendString(out, reader.nextString());
            case NUMBER -> out.append('n').append(reader.nextString()).append(';');
            case BOOLEAN -> out.append(reader.nextBoolean());
            case NULL -> {
                reader.nextNull();
                out.append("null");
            }
            default -> throw new IOException("Expected a JSON value");
        }
    }

    private static String forgeConfig(String text) {
        var out = new StringBuilder(text.length());
        boolean list = false;
        for (var lines = text.lines().iterator(); lines.hasNext(); ) {
            String line = lines.next();
            String trimmed = line.strip();
            if (list) {
                if (trimmed.equals(">")) {
                    list = false;
                }
            } else {
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                if (trimmed.endsWith("<") && !trimmed.contains("=")) {
                    list = true;
                }
            }
            out.append(line).append('\n');
        }
        return list ? null : out.toString();
    }
}
