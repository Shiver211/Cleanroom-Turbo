# Cleanroom-Turbo

[简体中文](#简体中文) · [English](#english)

---

## 简体中文

Cleanroom-Turbo 是面向 **CleanroomLoader**（Foundation + CleanMix + FML）的独立 JVM `-javaagent` 启动优化工具，适用于客户端与服务端（Java 21–25）。

它只在目标核心类加载时注入轻量字节码补丁，并在全部目标类处理完成后自动卸载 `ClassFileTransformer`，不会修改模组或加载器 JAR 本身。

### 环境要求

- **Java**：21–25
- **加载器**：CleanroomLoader（已基于 Cleanroom `0.6.13-alpha`、Foundation `0.19.11`、CleanMix `0.7.2` 进行完整字节码校验）
- **形态**：独立 Agent JAR，**请勿**放入 `mods/` 目录

### 快速安装

1. 将 `cleanroom-turbo.jar` 放入 Minecraft 实例目录或服务端根目录下。
2. 在启动器（HMCL、Prism Launcher、PCLCE 等）的 **JVM 参数**中加入：

   ```text
   -javaagent:cleanroom-turbo.jar
   ```

   如果是 Linux / Windows 服务端启动脚本，请将该参数放在 `java` 之后、`-jar`（或主类名）之前。

> **兼容性提示：** 推测性转换缓存默认开启。少数第三方转换器即使不修改目标类字节码，也可能存在注册或状态记录等副作用。建议在目标整合包中先测试；如遇异常，可优先针对指定转换器设置 `-Dcleanroomturbo.liveTransformers=<类名或包前缀>`，或直接关闭推测性缓存 `-Dcleanroomturbo.speculativeTransforms=false`。

### 主要优化

- **类加载与资源索引（Foundation）**
  - 为 `ActualClassLoader` 按目录延迟建立 JAR 索引，消除数百个模组 JAR 上的线性 `URLClassPath` 扫描。
  - 合并 `findClass` 中重复的资源查找与流读取，缓存 `Manifest` 与封包信息，并跳过已知仅存在于模组 JAR 中类的无效父加载器委托。
  - 在类加载、`getClassBytes` 与继承关系检查之间共享原始字节码（与转换器输入隔离，每加载器额外内存上限 128 MiB），引入确定缺失哨兵避免自定义虚拟 URL（如 `asmgen:/`）上的重复扫描，并支持通过 `raw-classes.bin` 后台预加载。
- **Mixin 与转换链缓存（CleanMix & Foundation）**
  - 缓存 `CleanroomUtil.findCompatibilityResource` 结果，并用目标类集合与包名前缀树替换 `MixinProcessor.couldTransformClass` 对全部 `MixinConfig` 的线性遍历。
  - 按类加载器共享并压缩 `ReferenceMapper` 映射表（保持插入顺序、空键安全、可序列化，并在 `addMapping` 时按需写时复制），并在启动完成后释放已全部应用 Mixin 的 `MixinInfo$State.classNode` AST（若后续被再次访问则透明按需重载）。
  - 缓存已校验的内置转换器（Sound、AccessTransformer、EventSubscriber、Side、Marker、FieldRedirect）及整条 Foundation 转换链、CleanMix 委托 legacy 转换链与 pre-Mixin 区间结果。
  - 实际的 Mixin 目标类、合成类与嵌套宿主类保持实时执行；支持 ColorBlock 与可选的 Actinium 完整重定向，且不强制依赖任何外部模组。
- **反混淆与字节码预扫描（FML）**
  - 跳过 JDK / 启动库类型的父类映射合并并复用空映射；通过轻量常量池与类头扫描，对无需重映射的类直接跳过完整的 ASM 读写。
  - 兼容 LoliASM（保留并发 O(1) 映射表不被降级覆盖），并支持缓存反混淆结果的快速重放。
  - 为 `EventSubscriberTransformer`、`SideTransformer` 与 `EventSubscriptionTransformer` 增加低分配/零分配前置预检。
- **模组发现加速**
  - 并行读取并预筛选模组 JAR；未命中缓存时仍交由加载线程上的 Forge 原生解析器构造对象，完整保留嵌套注解与模组注册顺序。
  - 早期发现结果（`early-discovery.cache`）与候选类头/注解（`discovery-classes.bin`）按归档内容 SHA-256 校验，签名 JAR 与 JSON 注解模式自动保持实时扫描。
- **事件总线、注册表与配置保存（Forge）**
  - `EventBus.register` 使用 `ClassValue` 缓存 `@SubscribeEvent` 方法并读取当前活动模组容器，消除启动期大量 `NoSuchMethodException` 与冗余 `StackWalker.walk()`。
  - `ForgeRegistry` 复用迭代快照，冻结后通过稠密数组与开放寻址哈希表提供无装箱 ID/对象查询。
  - `Configuration.save()` 在内存中缓冲序列化输出，与磁盘文件逐字节比对一致时跳过重复覆盖写，减少高频配置保存带来的磁盘 I/O（尤其在 Windows NTFS 上）。
- **客户端资源包加速**
  - 缺失资源探测使用无堆栈 `FileNotFoundException`，简化 `AbstractResourcePack` 路径拼接，为 `FileResourcePack` 建立无锁条目索引，并缓存 `FolderResourcePack` 的规范路径校验结果，降低多线程模型加载时的锁竞争与系统调用开销。

<details>
<summary>缓存一致性与安全机制说明</summary>

- **严格指纹隔离**：转换缓存键包含原始/映射类名、输入字节 128-bit 哈希与长度、转换器顺序与实现摘要、当前规则快照、Agent 与 ASM 指纹、`mods/` 下归档及 `config/` 下配置文件指纹；任一要素变动均自动失效。
- **状态与副作用保护**：Mixin 配置准备阶段或运行期 epoch 变化不会错误写入缓存；委托转换器触发 `ReEntranceLock` 重入排除时会自动保留排除语义并跳过本次缓存；已知带状态节点（如 AT、反混淆、FoamFix）会按需重放检查点。
- **安全回退**：所有补丁均在修改前验证目标类字节码特征，不匹配时自动跳过并回退原版行为；构建转换链元数据或后台指纹尚未就绪时自动走实时执行。

</details>

### 配置参数

所有开关默认均通过 JVM 系统属性 `-Dcleanroomturbo.<参数名>=<值>` 配置；除 `liveTransformers` 外，也支持在 agent 参数中传递：

```text
-javaagent:cleanroom-turbo.jar=debug=true,speculativeTransforms=false
```

#### 功能模块开关

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `classloader` | `true` | Foundation `ActualClassLoader` 索引、资源查找与父委托优化 |
| `classBytesCache` | `true` | 类加载器原始类字节码共享缓存（依赖 `classloader`） |
| `cleanmix` | `true` | CleanMix 元数据、目标索引与委托转换器优化 |
| `cleanmixMemory` | `true` | `ReferenceMapper` 映射表压缩共享与启动后已应用 Mixin AST 释放（依赖 `cleanmix`） |
| `deobf` | `true` | 反混淆快速跳过、轻量扫描、父类映射与 LoliASM 映射表保护 |
| `transformers` | `true` | FML 内置转换器常量池前置预检 |
| `transformCache` | `true` | 内置转换器与整链/区间转换缓存（依赖 `classloader` 与 `cleanmix`） |
| `discoverer` | `true` | 模组发现并行读取与预筛选 |
| `discoveryCache` | `true` | 模组发现跨启动磁盘缓存（依赖 `discoverer`） |
| `eventbus` | `true` | `EventBus.register` 与活动模组容器读取加速 |
| `registry` | `true` | `ForgeRegistry` 迭代快照与冻结表查询加速 |
| `resources` | `true` | 客户端资源包查找、路径校验与无堆栈缺失异常优化 |
| `configSave` | `true` | Forge `Configuration.save()` 内容无变化时跳过磁盘写入 |

#### 兼容性与排障参数

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `speculativeTransforms` | `true` | 允许推测性缓存未审计但未改写字节码的第三方转换器；设为 `false` 仅缓存已审计转换器 |
| `liveTransformers` | 空 | **仅支持 `-Dcleanroomturbo.liveTransformers=...`**。强制匹配的转换器始终实时执行，支持完整类名或以 `.`/`*` 结尾的前缀，可用 `,`、`;`、`\|` 或空白分隔 |
| `debug` | `false` | 输出详细补丁日志、实时转换边界原因，并生成 `startup-environment.properties` 对比环境变更 |
| `discovererThreads` | `clamp(CPU核心数, 2, 16)` | 模组发现并行工作线程数（通过 agent 参数设置时上限为 32） |

#### 磁盘缓存与内存预算

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `cacheDir` | `cache/cleanroom-turbo` | 跨启动缓存文件目录 |
| `diskCache` | `true` | 磁盘缓存总开关 |
| `classBytesDiskCache` | `true` | 原始类字节码磁盘缓存（`raw-classes.bin`） |
| `classBytesPreload` | `true` | 启动时后台预加载 `raw-classes.bin` |
| `transformDiskCache` | `true` | 转换结果与转换链磁盘缓存 |
| `rawPreloadMiB` | `512` | 单加载器后台预加载原始字节上限（MiB） |
| `rawCacheMemoryMiB` | `64` | 原始类磁盘缓存热内存上限（MiB） |
| `rawCacheDiskMiB` | `512` | `raw-classes.bin` 压缩整理后的磁盘容量上限（MiB） |
| `transformCacheMemoryMiB` | `32` | 单转换器缓存热内存上限（MiB） |
| `transformCacheDiskMiB` | `512` | 各转换磁盘缓存文件压缩整理后的容量上限（MiB） |

### 缓存文件与生命周期

默认缓存目录为 `cache/cleanroom-turbo/`。在 Forge 进入 `AVAILABLE` 状态 **5 秒后**，后台线程会将待写入记录刷盘、关闭启动期缓存并释放预加载数组与缓存内存索引（若提前退出则由 JVM 关闭钩子执行相同清理）。开启 `cleanmixMemory` 时（即使 `diskCache=false`），同一时机也会清空 `ReferenceMapper` 去重缓存并释放已全部应用 Mixin 的 `ClassNode` AST，同时为仍有未加载目标或热重载状态的 Mixin 保留热节点。

| 文件 | 用途 |
| --- | --- |
| `raw-classes.bin` | 按归档内容与实际条目索引的原始类字节码 |
| `pure-transforms.bin` | 已校验的单个内置转换器结果 |
| `transform-segments.bin` | 可独立复用的纯转换片段缓存 |
| `complete-transforms.bin` | 整条转换链、pre-Mixin 区间、反混淆重放与委托转换链缓存 |
| `early-discovery.cache` | 早期模组发现结果缓存 |
| `discovery-classes.bin` | 按归档 SHA-256 索引的候选类头与注解缓存 |

仅在开启 `-Dcleanroomturbo.debug=true` 时，缓存目录还会写入诊断用的 `startup-environment.properties`，用于对比上次调试启动以来增删或变更的模组与配置文件（正常启动不生成，不参与缓存校验）。

### 排障指南

如果整合包开启 Cleanroom-Turbo 后出现启动报错或模组行为异常：

1. **开启调试日志**：添加 `-Dcleanroomturbo.debug=true` 查看补丁状态与实时转换边界。
2. **定位转换器冲突**：先尝试 `-Dcleanroomturbo.speculativeTransforms=false`；如果恢复正常，可通过 `-Dcleanroomturbo.liveTransformers=<问题转换器类名或包前缀>` 仅排除该转换器，保留其余优化。
3. **二分排查模块**：按需单独关闭某模块（如 `-Dcleanroomturbo.transformCache=false`、`-Dcleanroomturbo.cleanmixMemory=false`、`-Dcleanroomturbo.resources=false`、`-Dcleanroomturbo.configSave=false`），必要时删除 `cache/cleanroom-turbo/` 目录重新冷启动测试。

### 从源码构建

项目使用 Gradle（Java 25 工具链，编译目标 `--release 21`）：

```bash
# 构建独立 Shadow JAR（输出至 build/libs/cleanroom-turbo.jar）
./gradlew shadowJar

# 运行测试（真实 JAR 字节码验证测试默认查找 PrismLauncher libraries，
# 可通过环境变量 CLEANROOM_TURBO_TEST_LIBS 指定库目录）
./gradlew test
```

---

## English

Cleanroom-Turbo is a standalone JVM `-javaagent` startup optimizer for **CleanroomLoader** (`Foundation` + `CleanMix` + `FML`), supporting both client and server on Java 21–25.

It patches only a small allowlist of core classes as they load and detaches its `ClassFileTransformer` automatically once all enabled targets have been handled, leaving mod and loader JARs untouched.

### Requirements

- **Java**: 21–25
- **Loader**: CleanroomLoader (verified against Cleanroom `0.6.13-alpha`, Foundation `0.19.11`, and CleanMix `0.7.2`)
- **Placement**: Standalone agent JAR — do **not** place it inside `mods/`

### Quick Start

1. Put `cleanroom-turbo.jar` in your Minecraft instance or server working directory.
2. Add the following JVM argument in your launcher (HMCL, Prism Launcher, PCLCE, etc.):

   ```text
   -javaagent:cleanroom-turbo.jar
   ```

   For dedicated server launch scripts, place it after `java` and before `-jar` (or the main class).

> **Compatibility Note:** Speculative transform caching is enabled by default. Some third-party transformers perform side effects (such as class registration) even when they leave class bytes unchanged. Test your modpack first; if a transformer misbehaves, force it live with `-Dcleanroomturbo.liveTransformers=<class-or-prefix>` or disable speculative caching with `-Dcleanroomturbo.speculativeTransforms=false`.

### Key Optimizations

- **Classloading & Resource Indexing (`Foundation`)**
  - Builds a lazy per-directory JAR index for `ActualClassLoader`, replacing linear `URLClassPath` probes across hundreds of mod JARs.
  - Consolidates duplicate lookups and stream reads in `findClass`, caches per-JAR `Manifest` and sealing metadata, and bypasses futile parent delegation for mod-only packages.
  - Shares raw class bytes across classloading, `getClassBytes`, and hierarchy checks (detached from transformer mutations; up to 128 MiB extra raw bytes per loader), uses definite-miss sentinels to skip redundant virtual URL probes (e.g., `asmgen:/`), and supports background preloading via `raw-classes.bin`.
- **Mixin & Transform Pipeline Caching (`CleanMix` & `Foundation`)**
  - Caches `CleanroomUtil.findCompatibilityResource` lookups and replaces linear scans over all `MixinConfig` objects in `MixinProcessor.couldTransformClass` with an aggregated target set and package prefix trie.
  - Deduplicates and compacts shared `ReferenceMapper` tables across `MixinConfig` instances (scoped by classloader; preserving insertion order, null safety, serializability, and targeted copy-on-write on `addMapping`), and evicts `MixinInfo$State.classNode` ASTs for fully applied mixins after startup with transparent on-demand reload.
  - Caches fingerprinted stock transformers (Sound, AccessTransformer, EventSubscriber, Side, Marker, FieldRedirect) as well as full Foundation pipelines, CleanMix delegated legacy transformer chains, and pre-Mixin sub-regions.
  - Real Mixin targets, synthetic classes, and nest hosts always execute live; supports ColorBlock and optional Actinium redirection with zero hard mod dependencies.
- **Deobfuscation & Bytecode Pre-Scanning (`FML`)**
  - Skips JDK/boot superclass map merges and shares empty maps; uses a lightweight constant-pool and class-header scanner to skip full ASM read/write passes when no remappable symbols exist.
  - Compatible with LoliASM (preserving concurrent O(1) deobfuscation maps) and supports fast replay of cached deobfuscation metadata.
  - Adds low/zero-allocation constant-pool pre-checks for `EventSubscriberTransformer`, `SideTransformer`, and `EventSubscriptionTransformer`.
- **Mod Discovery Acceleration**
  - Reads and pre-filters mod JARs in parallel while still invoking Forge's native parser on the loading thread on misses, preserving nested annotations and mod ID ordering.
  - Persists early discovery results (`early-discovery.cache`) and candidate headers/annotations (`discovery-classes.bin`) keyed by archive SHA-256; signed JARs and JSON annotation mode remain live.
- **EventBus, Registry & Config Saving (`Forge`)**
  - Replaces reflection probing in `EventBus.register` with a per-class `ClassValue` cache of `@SubscribeEvent` methods and reads `activeContainer` directly, eliminating tens of thousands of `NoSuchMethodException` stack traces and redundant `StackWalker.walk()` calls.
  - Caches flat iteration snapshots for `ForgeRegistry` and serves frozen ID/object lookups via a dense array and open-addressed hash table without boxing.
  - Buffers `Configuration.save()` in memory and skips overwriting disk files when the serialized bytes already match the existing file, cutting redundant disk writes (especially on Windows NTFS).
- **Client Resource Pack Acceleration**
  - Uses stackless `FileNotFoundException` in `FallbackResourceManager`, direct string concatenation in `AbstractResourcePack`, a lock-free entry index in `FileResourcePack`, and canonical-path validation caching in `FolderResourcePack` to cut contention and syscalls during parallel model loading.

<details>
<summary>Cache Invalidation & Safety Guarantees</summary>

- **Strict Fingerprinting**: Transform cache keys incorporate raw/mapped class names, 128-bit input hash and length, ordered transformer implementations, active rule snapshots, agent/ASM digests, archive contents under `mods/`, and config files under `config/`. Any change invalidates affected entries automatically.
- **State & Side-Effect Isolation**: Mixin config preparation or mid-run epoch changes prevent stale stores; delegated transformers triggering `ReEntranceLock` exclusions preserve exclusion behavior and skip caching; stateful nodes (AT, deobfuscation, FoamFix) replay checkpoints when required.
- **Safe Fallbacks**: Patchers verify target bytecode shapes before rewriting and silently fall back to stock behavior on mismatch. Unready background hashes or recursive pipeline metadata loads always execute live.

</details>

### Configuration

All options can be passed as JVM system properties (`-Dcleanroomturbo.<key>=<value>`). All options except `liveTransformers` can also be passed via agent arguments:

```text
-javaagent:cleanroom-turbo.jar=debug=true,speculativeTransforms=false
```

#### Feature Modules

| Option | Default | Description |
| --- | --- | --- |
| `classloader` | `true` | Foundation `ActualClassLoader` indexing, lookup consolidation, and parent bypass |
| `classBytesCache` | `true` | Shared raw class byte cache (requires `classloader`) |
| `cleanmix` | `true` | CleanMix metadata, target index, and delegated legacy transformer caching |
| `cleanmixMemory` | `true` | `ReferenceMapper` table compaction/sharing and post-startup applied Mixin AST eviction (requires `cleanmix`) |
| `deobf` | `true` | Fast deobfuscation skip, header scanner, super-map optimization, and LoliASM map guard |
| `transformers` | `true` | Constant-pool pre-checks for stock FML transformers |
| `transformCache` | `true` | Pure-node and full/partial transform chain caching (requires `classloader` and `cleanmix`) |
| `discoverer` | `true` | Parallel mod archive scanning and class pre-filtering |
| `discoveryCache` | `true` | Cross-launch mod discovery disk cache (requires `discoverer`) |
| `eventbus` | `true` | `EventBus.register` caching and active mod container fast path |
| `registry` | `true` | `ForgeRegistry` iteration snapshots and frozen lookup tables |
| `resources` | `true` | Client resource pack indexing, path validation caching, and stackless missing-resource exceptions |
| `configSave` | `true` | Skip redundant disk writes in Forge `Configuration.save()` when contents are unchanged |

#### Compatibility & Diagnostics

| Option | Default | Description |
| --- | --- | --- |
| `speculativeTransforms` | `true` | Speculatively cache unaudited third-party transformers that left bytes unchanged; set `false` to cache audited transformers only |
| `liveTransformers` | empty | **`-Dcleanroomturbo.liveTransformers=...` only.** Forces matching transformers to always run live. Accepts exact class names or prefix rules ending in `.` or `*`, separated by `,`, `;`, `\|`, or whitespace |
| `debug` | `false` | Enables verbose patch logs, live transform boundary reasons, and `startup-environment.properties` diffing |
| `discovererThreads` | `clamp(CPUs, 2, 16)` | Parallel worker count for mod discovery (capped at 32 via agent args) |

#### Disk Caches & Memory Budgets

| Option | Default | Description |
| --- | --- | --- |
| `cacheDir` | `cache/cleanroom-turbo` | Directory for cross-launch cache files |
| `diskCache` | `true` | Master toggle for all disk caches |
| `classBytesDiskCache` | `true` | Persistent raw class byte cache (`raw-classes.bin`) |
| `classBytesPreload` | `true` | Background preloading of `raw-classes.bin` at startup |
| `transformDiskCache` | `true` | Persistent transform and transform-chain disk caches |
| `rawPreloadMiB` | `512` | Max preloaded raw bytes retained per classloader (MiB) |
| `rawCacheMemoryMiB` | `64` | Hot heap memory budget for raw class cache (MiB) |
| `rawCacheDiskMiB` | `512` | Compacted disk size budget for `raw-classes.bin` (MiB) |
| `transformCacheMemoryMiB` | `32` | Hot heap memory budget for single-transformer cache (MiB) |
| `transformCacheDiskMiB` | `512` | Compacted disk size budget per transform cache file (MiB) |

### Cache Files & Lifecycle

Cache files live under `cache/cleanroom-turbo/` by default. **5 seconds after** Forge reaches `AVAILABLE`, a background task flushes pending writes, closes startup caches, and releases preloaded arrays and in-memory cache indexes (the JVM shutdown hook performs the same cleanup if launch exits early). When `cleanmixMemory` is enabled (even with `diskCache=false`), the same post-`AVAILABLE` trigger also clears the `ReferenceMapper` dedup cache and evicts `ClassNode` ASTs for fully applied mixins while keeping mixins with unhandled targets or reloaded state hot in memory.

| File | Contents |
| --- | --- |
| `raw-classes.bin` | Raw class bytes keyed by archive content and resolved entry |
| `pure-transforms.bin` | Fingerprinted single-transformer results |
| `transform-segments.bin` | Independently reusable pure transform segments |
| `complete-transforms.bin` | Full pipeline, pre-Mixin sub-region, fast deobf replay, and delegated legacy chain results |
| `early-discovery.cache` | Early mod discovery metadata cache |
| `discovery-classes.bin` | Candidate class headers and annotations keyed by archive SHA-256 |

Only when `-Dcleanroomturbo.debug=true` is enabled does the agent write a diagnostic `startup-environment.properties` snapshot to report added, removed, or changed mods and configs since the last debug launch. It is never created in normal mode and does not affect cache keys.

### Troubleshooting

If a modpack fails to start or behaves unexpectedly with Cleanroom-Turbo:

1. **Enable debug logging** with `-Dcleanroomturbo.debug=true` to inspect patched targets and live transform boundaries.
2. **Isolate transformer side effects** by testing `-Dcleanroomturbo.speculativeTransforms=false`. If that resolves the issue, narrow it down with `-Dcleanroomturbo.liveTransformers=<class-or-prefix>` to keep caching active for everything else.
3. **Bisect individual modules** (e.g., `-Dcleanroomturbo.transformCache=false`, `-Dcleanroomturbo.cleanmixMemory=false`, `-Dcleanroomturbo.resources=false`, `-Dcleanroomturbo.configSave=false`), and clear `cache/cleanroom-turbo/` if you want a clean cold-start test.

### Building from Source

Built with Gradle (Java 25 toolchain compiling with `--release 21`):

```bash
# Build the standalone shadow JAR (outputs build/libs/cleanroom-turbo.jar)
./gradlew shadowJar

# Run the test suite (real-JAR verification looks in PrismLauncher libraries by default;
# override with the CLEANROOM_TURBO_TEST_LIBS environment variable)
./gradlew test
```
