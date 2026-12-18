package com.shiver.cleanroomturbo.runtime.discovery;

import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;

/** Bind in the game loader; the agent must not compare its relocated ASM Type with Forge's Type. */
record ForgeDiscoveryReader(
        Constructor<?> parser,
        Method validate,
        Method annotations,
        Method annotationType,
        Method values,
        Method metadataFrom,
        Method metadataIds) {
    private static final String ASM = "net.minecraftforge.fml.common.discovery.asm.";

    static ForgeDiscoveryReader bind(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> parser = Class.forName(ASM + "ASMModParser", true, loader);
        Class<?> annotation = Class.forName(ASM + "ModAnnotation", true, loader);
        for (String visitor :
                new String[] {"ModClassVisitor", "ModFieldVisitor", "ModMethodVisitor", "ModAnnotationVisitor"}) {
            Class.forName(ASM + visitor, true, loader);
        }
        Class<?> metadata = Class.forName("net.minecraftforge.fml.common.MetadataCollection", true, loader);
        return new ForgeDiscoveryReader(
                parser.getConstructor(InputStream.class),
                parser.getMethod("validate"),
                parser.getMethod("getAnnotations"),
                annotation.getMethod("getASMType"),
                annotation.getMethod("getValues"),
                metadata.getMethod("from", InputStream.class, String.class),
                metadata.getMethod("getIds"));
    }

    Object parse(InputStream input) throws ReflectiveOperationException {
        Object parsed = parser.newInstance(input);
        validate.invoke(parsed);
        return parsed;
    }

    void collectModIds(InputStream input, Set<String> descriptors, Set<String> ids)
            throws ReflectiveOperationException {
        for (Object annotation : (Iterable<?>) annotations.invoke(parse(input))) {
            if (descriptors.contains(annotationType.invoke(annotation).toString())) {
                Object id = ((Map<?, ?>) values.invoke(annotation)).get("modid");
                if (id instanceof String s && !s.isEmpty()) {
                    ids.add(s);
                }
            }
        }
    }

    Object metadata(InputStream input, String name) throws ReflectiveOperationException {
        return metadataFrom.invoke(null, input, name);
    }

    void collectMetadataIds(InputStream input, String name, Set<String> ids) throws ReflectiveOperationException {
        for (Object id : (Set<?>) metadataIds.invoke(metadata(input, name))) {
            if (id instanceof String s && !s.isBlank()) {
                ids.add(s);
            }
        }
    }
}
