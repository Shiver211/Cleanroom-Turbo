# Cleanroom-Turbo

[English](#english) · [简体中文](#简体中文)

## English

Standalone JVM `-javaagent` performance optimizer for **CleanroomLoader** (`Foundation` + `CleanMix` + `FML` on Java 21–25).

### Features
- **Indexed `ActualClassLoader` (`Foundation`)**:
  - Builds a lazy per-directory JAR index for classpath URLs so class & resource lookups avoid $O(N)$ linear `URLClassPath` probes across hundreds of mod JARs.
  - Eliminates duplicate `findResource` / `getJarEntry` / `URL.openStream` calls inside `ActualClassLoader.findClass` and caches per-JAR `Manifest` / sealing metadata without cloning `Attributes` on every class load.
  - Skips pointless parent-delegation `ClassNotFoundException` creation for packages known to reside solely in mod JARs and not in boot modules or application classpath.
  - Shares a per-loader, per-JAR raw class byte cache between class loading, `getClassBytes` and raw hierarchy inspection. Caches class entry metadata, resource URLs and hierarchy headers, retains at most 128 MiB of extra raw bytes per loader, and gives transformers detached byte arrays. Directory and dynamic URL resources stay live; signed class definitions still require successful verification before signer metadata is reused.
  - Direct class loading hands a newly read array to Foundation's existing `resourceCache` without retaining a second raw copy. Inspection through `getClassBytes` still retains private raw input for later queries; any existing private bytes remain detached from transformer input. Missing class entries share a sentinel within each JAR index.
  - Persists raw inputs across launches in `raw-classes.bin`. Background content hashing identifies each physical archive; the current classpath still selects the source and actual multi-release entry before a lookup. The first background preload starts immediately; subsequent URL additions are merged and previously scanned archives are omitted. Eligible records go directly into Foundation's existing `resourceCache`, retaining at most 512 MiB per loader and preserving existing arrays. Signed archives and entries potentially shadowed by earlier live directories or dynamic URLs stay live. Transformer mutations never change persisted raw input.
- **Fast `CleanMix` Metadata & Target Lookup**:
  - Caches `CleanroomUtil.findCompatibilityResource(IMixinConfigSource)` results by config source before filesystem `Files.isDirectory` checks.
  - Replaces repeated linear scans over all `MixinConfig` objects in `MixinProcessor.couldTransformClass` with an aggregated target set + package prefix trie.
  - Preserves installed custom Foundation dispatchers and scopes nested Mixin bytecode inspections. `transformCache` reuses completed rewrites by the fingerprinted stock Cleanroom 0.6.13-alpha sound, access, event-subscriber, side, Marker and FieldRedirect transformers only for identical input bytes. FieldRedirect covers ItemStack, ItemBlock, ItemBlockSpecial and PotionEffect, with its actual constructor rules included in the key; Marker uses the original name and ordered interface rules. Per-instance caches also persist to `pure-transforms.bin`. AT hits restore `oldAccess`/`newAccess`; side hits require the same client/server side. AT/side debug modes preserve live execution.
  - `complete-transforms.bin` caches the full Foundation loop when all nodes qualify. A node that fails verification runs live, in order, with the eligible regions on each side cached separately. Each downstream lookup checks the actual output of the live node, including in-place edits. Direct, fingerprint-verified Forge AT and deobfuscation transformers replay read-only checkpoints; wrappers and other replay nodes get private copies. AT rules use the mapped class name. Speculative caching is enabled by default: additional archive-backed transformers can be skipped on a hit if they left the bytes unchanged during the original run. Disable it to run unknown transformers live while keeping audited pure segments eligible.
  - Debug mode logs live transform boundaries and compares mod and config hashes against `startup-environment.properties` from the previous debug launch. The snapshot is diagnostic only and is not created in normal mode.
  - Actual Mixin targets, synthetic classes and nest hosts keep live execution. Other classes prepare Mixin configurations before lookup and use the environment phase plus the verified absence of applicable Mixins in their keys. Unrelated configuration preparation order no longer invalidates those classes. The ordered configuration content fingerprint is collected only in debug mode; an epoch change during live execution prevents storing that result. Keys also include both class names, input content, ordered transformer implementations, current rules, agent/ASM contents, mod archive contents and the original eight configuration files. Foundation wrappers are inspected through their original parent transformer, while invocation still uses the wrapper. Complete-cache deobfuscation replay temporarily scopes the current checkpoint as the input, allowing the existing unmapped-symbol proof to skip a redundant ASM pass; the cached final output already contains the normalizer's result, and normal live transformation keeps its upstream-rewrite check. The outer input scope is restored on success and failure. `transform-segments.bin` remains the fallback for audited pure segments. ColorBlock and optional Actinium full redirection are included; debugging and class dumping keep live execution. Actinium is never a required dependency.
  - Archive and implementation hashes are prepared asynchronously. Until a pipeline is ready, the current call runs live. Discovery reuses ready hashes after checking file identity, size and modification time, with a new content check after a cold scan. Each complete lookup hashes the current input, including the first use of a preloaded array. After publication the raw cache can release its private copy; subsequent loaders read evicted records in file order.
  - Building pipeline metadata can load transformer helper classes through Foundation again. These nested calls use the original loop until metadata preparation finishes, avoiding circular helper loads and permanently cached bypass decisions.
  - Complete records share identical checkpoint arrays with their final output or an earlier checkpoint. Version 2 records encode those references while retaining support for version 1. Each disk-cache writer reuses one 1 MiB output buffer across batches instead of allocating one for every append batch.
- **Fast `DeobfuscationTransformer` & `FMLDeobfuscatingRemapper`**:
  - Skips JDK / boot library types in `findAndMergeSuperMaps` and shares empty super-maps with zero `HashMap` / `ImmutableMap` allocations.
  - Uses a lightweight class header/constant-pool scanner for inheritance lookup and fast-skips full `ClassReader(EXPAND_FRAMES)` / `ClassWriter(COMPUTE_MAXS)` rewrites for classes with zero remappable symbols or `net/minecraft/` references.
- **Transformer & Mod Discovery Acceleration**:
  - Constant-pool/byte pre-checks for `EventSubscriberTransformer` (`SubscribeEvent`) and allocation-free checks for `SideTransformer` (`SideOnly`) and `EventSubscriptionTransformer` (`java.*` superclasses).
  - Early discovery reads JARs and prefilters class bytes in parallel. On cache misses it parses metadata and matching classes on the loading thread using Forge's own parser, preserving nested annotations and ID order. Unsigned JAR and external `.meta` contents are fingerprinted with SHA-256; complete cache files are atomically published to `cache/cleanroom-turbo/early-discovery.cache`.
  - Reuses annotation pre-checks and hierarchy scans only while the constant pool and class header match an owned byte snapshot, including across in-place input changes. Thread-local constant-pool indexes reuse decoded class names and member references, avoiding a second constant-pool traversal during member checks. UTF hazard results also require the same immutable mapping set; method bodies and inherited member mappings are checked on every call. Nested scans use separate reusable workspaces.
  - Candidate discovery caches class headers and class, field and method annotations in `discovery-classes.bin`, keyed by the archive SHA-256. The audited Forge parser still constructs and validates fresh objects in the game loader; registration order and metadata parsing are unchanged. Signed archives, JSON annotation mode and unrecognized parser versions bypass the new cache. Resident bytes are released after pre-scanning.
- **Zero-Exception `EventBus.register` & Active-Container Context Acceleration**:
  - Replaces Cleanroom's `forceClassLoadingForDeclaredMethods` dummy probe and `supers.stream().map(getDeclaredMethod)` loop with a per-class `ClassValue` cache of `@SubscribeEvent`-annotated declared methods, eliminating tens of thousands of `NoSuchMethodException` stack traces during startup.
  - Reads raw `LoadController.activeContainer` in `EventBus$ContextSetterEventListener` and hoists active mod container resolution out of `ForgeRegistry.sync`, eliminating redundant `StackWalker.walk()` calls.
- **`ForgeRegistry` Iteration & Frozen Lookup Cache**:
  - Caches flat values snapshots for `ForgeRegistry.iterator()` and serves frozen `getID`/`getIDRaw`/`getValue(int)`/`getRaw(int)` queries from a zero-boxing dense array and open-addressed hash table.
- **Client Resource Pack & Missing-Resource Acceleration**:
  - Uses stackless `FileNotFoundException` in `FallbackResourceManager`, direct string concatenation in `AbstractResourcePack.locationToName`, and a lock-free entry index in `FileResourcePack` to reduce `ZipFile.getEntry` contention across parallel model-loading workers.

### Installation
1. Place `cleanroom-turbo.jar` outside `mods/` (e.g., `agents/cleanroom-turbo.jar` in your Minecraft / server working directory).
2. Add `-javaagent:agents/cleanroom-turbo.jar` to your JVM arguments (`HMCL`, `Prism Launcher`, `PCLCE`, or Linux `start.sh`).
3. Toggle modules or enable debug logs with `-Dcleanroomturbo.debug=true` and `-Dcleanroomturbo.<module>=false` (`classloader`, `classBytesCache`, `cleanmix`, `deobf`, `transformers`, `discoverer`, `discoveryCache`, `transformCache`, `eventbus`, `registry`, `resources`), or set cache path with `-Dcleanroomturbo.cacheDir=<path>`.

Cross-launch caches are enabled by default. Their files live in `cache/cleanroom-turbo`; buffered background writes retain complete records after an interrupted launch. Unready or invalid entries use live execution. Five seconds after Forge's `AVAILABLE` event, startup caches are flushed and closed, and owned preload arrays and disk-cache maps are released. Existing external arrays remain present. Exit provides the same cleanup if startup did not finish. Foundation's `jar:file:...!/class` CodeSource is resolved to the containing archive for content validation.

```text
# Speculative caching is on by default. Disable it for compatibility with stateful transformers.
# Unchanged bytes do not prove a transformer is free of side effects. Test the pack before use.
-Dcleanroomturbo.speculativeTransforms=false

# Disable disk caches together or separately:
-Dcleanroomturbo.diskCache=false
-Dcleanroomturbo.classBytesDiskCache=false
-Dcleanroomturbo.transformDiskCache=false
-Dcleanroomturbo.discoveryCache=false

# Actinium analysis is automatic for the audited bundled JAR; force or disable it separately.
-Dcleanroomturbo.classAnalysisCache=true

# MiB limits: hot heap data / compacted disk file size.
-Dcleanroomturbo.classBytesPreload=true
-Dcleanroomturbo.rawPreloadMiB=512
-Dcleanroomturbo.rawCacheMemoryMiB=64
-Dcleanroomturbo.rawCacheDiskMiB=512
-Dcleanroomturbo.transformCacheMemoryMiB=32
-Dcleanroomturbo.transformCacheDiskMiB=512
```

## 简体中文

Cleanroom-Turbo 是为 **CleanroomLoader**（Foundation、CleanMix 和 FML）设计的独立 JVM 启动优化工具，适用于 Java 21–25。

### 安装

1. 在 Minecraft 实例或服务端的根目录，将 `cleanroom-turbo.jar` 放入其中。
2. 在 HMCL、Prism Launcher、PCLCE 等启动器的 **JVM 参数**中添加下面这一行。使用服务端启动脚本时，将它放在 `java` 之后、`-jar` 之前。

   ```text
   -javaagent:cleanroom-turbo.jar
   ```

**兼容性提示：** 推测性缓存默认开启。某些转换器即使不修改字节码，也可能执行注册等操作。请先在目标整合包中测试。若遇到兼容性问题，可添加 `-Dcleanroomturbo.speculativeTransforms=false`。

### 优化内容

- **类加载与资源查找（Foundation）**：`ActualClassLoader` 按目录延迟建立 JAR 索引，避免逐个探测类路径中的数百个 JAR。复用资源 URL、条目、清单与封包信息，减少重复打开流、复制属性和无效的父加载器查询。
- **原始字节码与预加载**：类加载、`getClassBytes` 和继承关系检查共享原始类数据。直接加载时优先使用 Foundation 现有的 `resourceCache`；检查用的私有副本与转换器输入隔离，每个加载器额外保留的原始字节最多为 128 MiB。后台预加载会合并后续新增的 URL，跳过已扫描的归档，默认每个加载器最多预加载 512 MiB，不覆盖已有数组。
- **Mixin 配置与目标查找（CleanMix）**：按配置来源缓存兼容性资源，用目标类集合和包名前缀树代替反复遍历所有配置。保留 Foundation 已安装的自定义分发器，隔离嵌套字节码检查。实际的 Mixin 目标类、合成类和嵌套宿主类仍实时处理。
- **字节码转换缓存**：输入字节和实现指纹一致时，可复用声音、访问权限、事件订阅、运行端、Marker 和 FieldRedirect 转换结果。访问权限转换缓存命中后会恢复 `oldAccess` 和 `newAccess`；客户端与服务端结果分开校验。Marker 会校验原始类名和接口规则顺序，FieldRedirect 会校验构造时的实际规则。
- **整条转换链与分区复用**：全部节点符合条件时缓存整链。未通过校验的节点按原顺序实时运行，两侧符合条件的区间独立缓存。后段按实时节点的实际输出校验，包括原地改写。通过指纹校验且直接调用的 Forge 访问权限和反混淆转换器可只读复用检查点，包装器及其他重放节点使用独立副本。
- **转换结果校验**：缓存键包括原始类名与映射类名、输入内容、转换器实现及顺序、当前规则、Agent 和 ASM 内容、模组归档与配置文件。查找前先准备 Mixin 配置，确认当前阶段无适用的 Mixin；执行期间配置版本变化时不保存结果。指纹在后台计算，准备期间及递归加载辅助类时使用原始转换流程。支持 ColorBlock 和 Actinium 完整重定向。
- **反混淆与字节码扫描**：跳过 JDK 和启动库中无需合并的父类映射，复用空映射。轻量扫描类头和常量池，确认无需重映射时跳过完整的 ASM 读写。
- **模组发现**：并行读取 JAR、预筛选类文件。未命中时由加载线程调用 Forge 原有解析器，保留嵌套注解和模组 ID 的顺序。早期发现缓存校验未签名 JAR 和外部 `.meta` 的 SHA-256，写入完成后再替换。
- **事件总线与注册表**：`EventBus.register` 通过 `ClassValue` 缓存声明了 `@SubscribeEvent` 的方法，减少反射查找失败产生的异常。复用当前模组上下文，减少重复的 `StackWalker.walk()`。`ForgeRegistry` 复用迭代快照，冻结后通过稠密数组和开放寻址哈希表查询 ID 与对象，避免装箱。
- **客户端资源包**：缺失资源时使用不收集堆栈的 `FileNotFoundException`，简化资源路径拼接，并通过无锁 ZIP 条目索引减少并行加载模型时的锁竞争。

### 缓存文件

默认目录为 `cache/cleanroom-turbo/`，可用 `-Dcleanroomturbo.cacheDir=<路径>` 修改。

Forge 进入 `AVAILABLE` 状态 5 秒后，Agent 会在后台将待写入的数据刷到磁盘，关闭启动缓存并释放自身预加载的数组和缓存索引。若游戏提前退出，退出时也会执行清理。

| 文件 | 内容 |
| --- | --- |
| `raw-classes.bin` | 按归档内容和实际条目区分的原始类字节码 |
| `pure-transforms.bin` | 单个转换器结果 |
| `transform-segments.bin` | 可独立复用的纯转换片段 |
| `complete-transforms.bin` | 整链或区间的转换结果和重放检查点；相同字节数组共享存储 |
| `early-discovery.cache` | 早期模组发现结果 |
| `discovery-classes.bin` | 按归档 SHA-256 索引的类头和注解 |

仅在调试模式下，日志会列出实时执行的转换器及原因，并通过 `startup-environment.properties` 对比上次调试启动以来新增、移除或变更的模组和配置。该文件不参与缓存判定，正常启动不生成。

### JVM 参数

以下参数按需添加。使用 `-Dcleanroomturbo.debug=true` 开启调试日志，使用 `-Dcleanroomturbo.<模块名>=false` 关闭单个模块，例如 `-Dcleanroomturbo.resources=false`。

可用模块：`classloader`、`classBytesCache`、`cleanmix`、`deobf`、`transformers`、`discoverer`、`discoveryCache`、`transformCache`、`eventbus`、`registry`、`resources`。

```text
# 关闭推测性缓存，保留已验证的纯转换片段缓存
-Dcleanroomturbo.speculativeTransforms=false

# 关闭全部磁盘缓存，或分别关闭原始类、转换结果、模组发现缓存
-Dcleanroomturbo.diskCache=false
-Dcleanroomturbo.classBytesDiskCache=false
-Dcleanroomturbo.transformDiskCache=false
-Dcleanroomturbo.discoveryCache=false

# 内置 Actinium 默认自动启用分析缓存，也可显式指定 true 或 false
-Dcleanroomturbo.classAnalysisCache=true

# 预加载开关和容量默认值，单位为 MiB；磁盘容量指压缩整理后的文件大小
-Dcleanroomturbo.classBytesPreload=true
-Dcleanroomturbo.rawPreloadMiB=512
-Dcleanroomturbo.rawCacheMemoryMiB=64
-Dcleanroomturbo.rawCacheDiskMiB=512
-Dcleanroomturbo.transformCacheMemoryMiB=32
-Dcleanroomturbo.transformCacheDiskMiB=512
```
