# Cleanroom-Turbo

Standalone JVM `-javaagent` performance optimizer for **CleanroomLoader** (`Foundation` + `CleanMix` + `FML` on Java 21–25).

## Features
- **Indexed `ActualClassLoader` (`Foundation`)**:
  - Builds a lazy per-directory JAR index for classpath URLs so class & resource lookups avoid $O(N)$ linear `URLClassPath` probes across hundreds of mod JARs.
  - Eliminates duplicate `findResource` / `getJarEntry` / `URL.openStream` calls inside `ActualClassLoader.findClass` and caches per-JAR `Manifest` / sealing metadata without cloning `Attributes` on every class load.
  - Skips pointless parent-delegation `ClassNotFoundException` creation for packages known to reside solely in mod JARs and not in boot modules or application classpath.
  - Shares a per-loader, per-JAR raw class byte cache between class loading, `getClassBytes` and raw hierarchy inspection. Caches class entry metadata, resource URLs and hierarchy headers, retains at most 128 MiB of extra raw bytes per loader, and gives transformers detached byte arrays. Directory and dynamic URL resources stay live; signed class definitions still require successful verification before signer metadata is reused.
  - Direct class loading hands a newly read array to Foundation's existing `resourceCache` without retaining a second raw copy. Inspection through `getClassBytes` still retains private raw input for later queries; any existing private bytes remain detached from transformer input. Missing class entries share a sentinel within each JAR index.
- **Fast `CleanMix` Metadata & Target Lookup**:
  - Caches `CleanroomUtil.findCompatibilityResource(IMixinConfigSource)` results by config source before filesystem `Files.isDirectory` checks.
  - Replaces repeated linear scans over all `MixinConfig` objects in `MixinProcessor.couldTransformClass` with an aggregated target set + package prefix trie.
  - Preserves both original transformer dispatchers (including custom Foundation wrappers) and scopes nested Mixin bytecode inspections. `transformCache` reuses completed rewrites by the stock Cleanroom 0.6.13-alpha sound, access and event-subscriber transformers only for identical input bytes. Caches are per instance; access-transformer hits also require matching ordered rule state and are disabled in AT debug mode. Deobfuscation results are not cached because inherited mappings can change between inspection and loading.
- **Fast `DeobfuscationTransformer` & `FMLDeobfuscatingRemapper`**:
  - Skips JDK / boot library types in `findAndMergeSuperMaps` and shares empty super-maps with zero `HashMap` / `ImmutableMap` allocations.
  - Uses a lightweight class header/constant-pool scanner for inheritance lookup and fast-skips full `ClassReader(EXPAND_FRAMES)` / `ClassWriter(COMPUTE_MAXS)` rewrites for classes with zero remappable symbols or `net/minecraft/` references.
- **Transformer & Mod Discovery Acceleration**:
  - Constant-pool/byte pre-checks for `EventSubscriberTransformer` (`SubscribeEvent`) and allocation-free checks for `SideTransformer` (`SideOnly`) and `EventSubscriptionTransformer` (`java.*` superclasses).
  - Early discovery reads JARs and prefilters class bytes in parallel. On cache misses it parses metadata and matching classes on the loading thread using Forge's own parser, preserving nested annotations and ID order. Unsigned JAR and external `.meta` contents are fingerprinted with SHA-256; complete cache files are atomically published to `cache/cleanroom-turbo/early-discovery-v2.cache`.
  - Reuses annotation pre-checks and hierarchy scans only while the constant pool and class header match an owned byte snapshot, including across in-place input changes. Thread-local constant-pool indexes reuse decoded class names and member references, avoiding a second constant-pool traversal during member checks. UTF hazard results also require the same immutable mapping set; method bodies and inherited member mappings are checked on every call. Nested scans use separate reusable workspaces.
  - Concurrent `ASMModParser` pre-parsing during `CleanroomModDiscoverer.exploreModCandidates` with reusable read buffers and the original registration order. Both stages leave signed archives to the original discoverer.
- **Zero-Exception `EventBus.register` & Active-Container Context Acceleration**:
  - Replaces Cleanroom's `forceClassLoadingForDeclaredMethods` dummy probe and `supers.stream().map(getDeclaredMethod)` loop with a per-class `ClassValue` cache of `@SubscribeEvent`-annotated declared methods, eliminating tens of thousands of `NoSuchMethodException` stack traces during startup.
  - Reads raw `LoadController.activeContainer` in `EventBus$ContextSetterEventListener` and hoists active mod container resolution out of `ForgeRegistry.sync`, eliminating redundant `StackWalker.walk()` calls.
- **`ForgeRegistry` Iteration & Frozen Lookup Cache**:
  - Caches flat values snapshots for `ForgeRegistry.iterator()` and serves frozen `getID`/`getIDRaw`/`getValue(int)`/`getRaw(int)` queries from a zero-boxing dense array and open-addressed hash table.
- **Client Resource Pack & Missing-Resource Acceleration**:
  - Uses stackless `FileNotFoundException` in `FallbackResourceManager`, direct string concatenation in `AbstractResourcePack.locationToName`, and a lock-free entry index in `FileResourcePack` to reduce `ZipFile.getEntry` contention across parallel model-loading workers.

## Installation
1. Place `cleanroom-turbo.jar` outside `mods/` (e.g., `agents/cleanroom-turbo.jar` in your Minecraft / server working directory).
2. Add `-javaagent:agents/cleanroom-turbo.jar` to your JVM arguments (`HMCL`, `Prism Launcher`, `PCLCE`, or Linux `start.sh`).
3. Toggle modules or enable debug logs with `-Dcleanroomturbo.debug=true` and `-Dcleanroomturbo.<module>=false` (`classloader`, `classBytesCache`, `cleanmix`, `deobf`, `transformers`, `discoverer`, `discoveryCache`, `transformCache`, `eventbus`, `registry`, `resources`), or set cache path with `-Dcleanroomturbo.cacheDir=<path>`.

## Verification
Run `./gradlew test shadowJar`. For real-JAR regression tests, set `CLEANROOM_TURBO_TEST_LIBS` to a PrismLauncher `libraries` directory containing Foundation 0.19.11, Cleanroom 0.6.13-alpha and CleanMix 0.7.2. Tests use the default Windows PrismLauncher directory when unset and skip those integrations if the JARs are absent.
