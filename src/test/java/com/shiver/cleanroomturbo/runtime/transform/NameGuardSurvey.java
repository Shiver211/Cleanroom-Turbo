package com.shiver.cleanroomturbo.runtime.transform;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 在 test 运行类路径上执行 main，参数为实例的 minecraft 目录和可选报告目录。只读日志、Mod JAR 和缓存。 */
public final class NameGuardSurvey {
    private static final Pattern REG = Pattern.compile("\\[Foundation]: Registering transformer: (\\S+)");
    private static final Pattern KEY = Pattern.compile(
            "[0-9a-f]{64}/(?:@\\d+-\\d+/(?:(?:new|raw)/[0-9a-f]{32}/)?)?([^/>]+)(?:>([^/>]+))?(?:/[0-9a-f]{64})?");

    private record Source(Path jar, byte[] bytes) {}

    private record Row(String type, boolean wrapped, String source, String reason, int skips, String guards) {}

    public static void main(String[] args) throws IOException {
        Path game = Path.of(args[0]);
        Path output = Path.of(args.length > 1 ? args[1] : "build/reports/name-guards");
        Map<String, Boolean> types = new TreeMap<>();
        int explicit = 0;
        try (var log = Files.newBufferedReader(game.resolve("logs/debug.log"))) {
            for (String s; (s = log.readLine()) != null; ) {
                if (s.contains("[Foundation]: Registering explicit transformer instance:")) {
                    explicit++;
                }
                var m = REG.matcher(s);
                if (!m.find()) {
                    continue;
                }
                String raw = m.group(1);
                types.merge(raw.replaceFirst("^\\$wrapper\\.", ""), raw.startsWith("$wrapper."), Boolean::logicalOr);
            }
        }
        if (types.isEmpty()) {
            throw new IOException("No Foundation registrations in logs/debug.log");
        }
        var samples = sampleNames(game.resolve("cache/cleanroom-turbo/complete-transforms.bin"));
        var sources = new HashMap<String, List<Source>>();
        int jars = 0;
        for (String folder : List.of("mods", "mods/1.12.2", "mods/submods")) {
            var dir = game.resolve(folder);
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (var stream = Files.list(dir)) {
                for (Path path : stream.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".jar"))
                        .sorted()
                        .toList()) {
                    jars++;
                    try (var jar = new JarFile(path.toFile(), false, JarFile.OPEN_READ, Runtime.version())) {
                        for (String name : types.keySet()) {
                            var entry = jar.getJarEntry(name.replace('.', '/') + ".class");
                            if (entry == null) {
                                continue;
                            }
                            try (var in = jar.getInputStream(entry)) {
                                sources.computeIfAbsent(name, k -> new ArrayList<>())
                                        .add(new Source(game.relativize(path), in.readAllBytes()));
                            }
                        }
                    }
                }
            }
        }
        var rows = new ArrayList<Row>();
        long nanos = 0;
        for (var entry : types.entrySet()) {
            String type = entry.getKey();
            var found = sources.getOrDefault(type, List.of());
            String files = found.stream().map(s -> s.jar.toString()).collect(Collectors.joining(";"));
            String reason = found.isEmpty() ? "NOT_IN_MODS" : "DUPLICATE";
            int skips = 0;
            String guards = "";
            if (found.size() == 1) {
                long start = System.nanoTime();
                var result = NameGuardProbe.analyze(found.getFirst().bytes);
                nanos += System.nanoTime() - start;
                reason = result.reason();
                guards = result.guards().toString();
                for (var pair : samples) {
                    if (result.canSkip(pair, true)) {
                        skips++;
                    }
                }
            }
            rows.add(new Row(type, entry.getValue(), files, reason, skips, guards));
        }
        Files.createDirectories(output);
        try (var out = Files.newBufferedWriter(output.resolve("transformers.tsv"))) {
            out.write("implementation\twrapped\tjar\tstatus_or_first_blocker\tmodel_skips\tguards\n");
            for (var r : rows) {
                out.write(String.join(
                                "\t",
                                r.type,
                                Boolean.toString(r.wrapped),
                                r.source,
                                r.reason,
                                Integer.toString(r.skips),
                                r.guards.replace('\t', ' ').replace('\n', ' ').replace('\r', ' '))
                        + "\n");
            }
        }
        var summary = new StringBuilder();
        summary.append("JAR 数：")
                .append(jars)
                .append("；Foundation 按完整类名去重：")
                .append(types.size())
                .append("；仅有显式实例记录（不计入）：")
                .append(explicit)
                .append("；去重类名对：")
                .append(samples.size())
                .append('\n');
        for (boolean wrapped : List.of(false, true)) {
            var subset = rows.stream()
                    .filter(r ->
                            r.wrapped == wrapped && !r.reason.equals("NOT_IN_MODS") && !r.reason.equals("DUPLICATE"))
                    .toList();
            var candidates =
                    subset.stream().filter(r -> r.reason.equals("NAME_GUARDED")).toList();
            summary.append(wrapped ? "包装器内部" : "直接注册")
                    .append("：")
                    .append(subset.size())
                    .append("，可识别：")
                    .append(candidates.size())
                    .append("（来自 ")
                    .append(candidates.stream().map(Row::source).distinct().count())
                    .append(" 个 JAR），模型可跳过的原方法调用：")
                    .append(subset.stream().mapToLong(Row::skips).sum())
                    .append('/')
                    .append((long) subset.size() * samples.size())
                    .append('\n');
        }
        var reasons = rows.stream()
                .collect(Collectors.groupingBy(r -> r.reason.split(" ")[0], TreeMap::new, Collectors.counting()));
        summary.append("判定分布：").append(reasons).append('\n');
        summary.append("范围：只取 Foundation 按类名注册的类型，未排除已有审计规则的实现，不另计 CleanMix 委托列表。\n")
                .append("模型：对每个定位到唯一 Mod JAR 的实现，遍历一次完整缓存中的所有非空类名对，假定输入字节非空。\n")
                .append("仅分析磁盘上的 transform 方法，未验证包装器、运行时改写或委托方法；不是实际调用频率或耗时。\n");
        Files.writeString(output.resolve("summary.txt"), summary);
        System.out.print(summary);
        System.out.printf(Locale.ROOT, "ASM analysis only: %.3f ms%n", nanos / 1e6);
    }

    // v3 key: signature/[@start-end/[raw|new/hash/]]name[>target][/context]
    static Set<NameGuardProbe.Names> sampleNames(Path file) throws IOException {
        Set<NameGuardProbe.Names> pairs = new HashSet<>();
        if (!Files.isRegularFile(file)) {
            return pairs;
        }
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != 0x43544243 || in.readInt() != 3) {
                throw new IOException("Unexpected cache header");
            }
            in.skipNBytes(64);
            while (in.available() > 0) {
                var key = KEY.matcher(in.readUTF());
                int length = in.readInt();
                if (length < 0) {
                    throw new IOException("Negative cache entry length");
                }
                in.skipNBytes(4L + length);
                if (key.matches()) {
                    pairs.add(
                            new NameGuardProbe.Names(key.group(1), key.group(2) == null ? key.group(1) : key.group(2)));
                }
            }
        }
        return pairs;
    }
}
