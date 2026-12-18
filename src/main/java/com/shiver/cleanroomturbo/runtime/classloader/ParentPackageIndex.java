package com.shiver.cleanroomturbo.runtime.classloader;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * Indexes all package names visible to the application/boot parent classloaders
 * ({@link ModuleLayer#boot()} and {@code java.class.path}) so {@code ActualClassLoader}
 * can skip pointless parent {@code loadClass} delegations that would always throw
 * {@link ClassNotFoundException}.
 */
public final class ParentPackageIndex {

    private static volatile Set<String> parentPackages;

    private ParentPackageIndex() {}

    public static boolean mayExistInParent(String className) {
        if (className == null || className.isEmpty()) {
            return true;
        }
        if (isAlwaysParentPrefix(className)) {
            return true;
        }
        int dot = className.lastIndexOf('.');
        if (dot <= 0) {
            return true; // default package can exist anywhere
        }
        String pkg = className.substring(0, dot);
        Set<String> pkgs = parentPackages;
        if (pkgs == null) {
            pkgs = init();
        }
        return pkgs.contains(pkg);
    }

    private static boolean isAlwaysParentPrefix(String className) {
        return className.startsWith("java.")
                || className.startsWith("javax.")
                || className.startsWith("jdk.")
                || className.startsWith("sun.")
                || className.startsWith("com.sun.")
                || className.startsWith("org.w3c.")
                || className.startsWith("org.xml.")
                || className.startsWith("org.ietf.")
                || className.startsWith("org.omg.")
                || className.startsWith("moe.yushi.authlibinjector.")
                || className.startsWith("com.cleanroommc.")
                || className.startsWith("top.outlands.")
                || className.startsWith("com.shiver.cleanroomturbo.");
    }

    private static synchronized Set<String> init() {
        if (parentPackages != null) {
            return parentPackages;
        }
        Set<String> pkgs = new HashSet<>(2048);
        for (Module module : ModuleLayer.boot().modules()) {
            pkgs.addAll(module.getPackages());
        }
        String cp = System.getProperty("java.class.path");
        if (cp != null && !cp.isEmpty()) {
            String[] entries = cp.split(File.pathSeparator);
            for (String entry : entries) {
                if (entry.isEmpty()) {
                    continue;
                }
                File f = new File(entry);
                if (f.isFile()) {
                    indexJarPackages(f, pkgs);
                } else if (f.isDirectory()) {
                    indexDirPackages(f.toPath(), pkgs);
                }
            }
        }
        parentPackages = Set.copyOf(pkgs);
        return parentPackages;
    }

    private static void indexJarPackages(File file, Set<String> pkgs) {
        try (JarFile jar = new JarFile(file)) {
            Enumeration<JarEntry> entries = jar.entries();
            String lastSlashDir = null;
            while (entries.hasMoreElements()) {
                JarEntry e = entries.nextElement();
                String name = e.getName();
                if (!name.endsWith(".class")) {
                    continue;
                }
                int slash = name.lastIndexOf('/');
                if (slash <= 0) {
                    continue;
                }
                String dir = name.substring(0, slash);
                if (!dir.equals(lastSlashDir)) {
                    lastSlashDir = dir;
                    pkgs.add(dir.replace('/', '.'));
                }
            }
        } catch (IOException ignored) {
            // unreadable classpath entry: leave safe behavior
        }
    }

    private static void indexDirPackages(Path root, Set<String> pkgs) {
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(p ->
                            Files.isRegularFile(p) && p.getFileName().toString().endsWith(".class"))
                    .forEach(p -> {
                        Path rel = root.relativize(p.getParent());
                        if (rel != null && !rel.toString().isEmpty()) {
                            pkgs.add(rel.toString().replace('\\', '.').replace('/', '.'));
                        }
                    });
        } catch (IOException ignored) {
            // ignore
        }
    }
}
