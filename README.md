# Cleanroom-Turbo

Standalone JVM `-javaagent` performance optimizer for **CleanroomLoader** (`Foundation` + `CleanMix` + `FML` on Java 21–25).

## Features
- **Indexed `ActualClassLoader` (`Foundation`)**:
  - Builds a lazy per-directory JAR index for classpath URLs so class & resource lookups avoid $O(N)$ linear `URLClassPath` probes across hundreds of mod JARs.
  - Eliminates duplicate `findResource` / `getJarEntry` / `URL.openStream` calls inside `ActualClassLoader.findClass` and caches per-JAR `Manifest` / sealing metadata without cloning `Attributes` on every class load.
  - Skips pointless parent-delegation `ClassNotFoundException` creation for packages known to reside solely in mod JARs and not in boot modules or application classpath.
- **Fast `CleanMix` Metadata & Target Lookup**:
  - Caches `CleanroomUtil.findCompatibilityResource(IMixinConfigSource)` results by config source before filesystem `Files.isDirectory` checks.
  - Replaces repeated linear scans over all `MixinConfig` objects in `MixinProcessor.couldTransformClass` with an aggregated target set + package prefix trie.
- **Fast `DeobfuscationTransformer` & `FMLDeobfuscatingRemapper`**:
  - Skips JDK / boot library types in `findAndMergeSuperMaps` and shares empty super-maps with zero `HashMap` / `ImmutableMap` allocations.
  - Uses a lightweight class header/constant-pool scanner for inheritance lookup and fast-skips full `ClassReader(EXPAND_FRAMES)` / `ClassWriter(COMPUTE_MAXS)` rewrites for classes with zero remappable symbols or `net/minecraft/` references.
- **Transformer & Mod Discovery Acceleration**:
  - Constant-pool/byte pre-checks for `EventSubscriberTransformer` (`SubscribeEvent`) and allocation-free checks for `SideTransformer` (`SideOnly`) and `EventSubscriptionTransformer` (`java.*` superclasses).
  - Concurrent `ASMModParser` pre-parsing during `CleanroomModDiscoverer.exploreModCandidates` while preserving exact single-threaded registration order.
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
3. Toggle modules or enable debug logs with `-Dcleanroomturbo.debug=true` and `-Dcleanroomturbo.<module>=false` (`classloader`, `cleanmix`, `deobf`, `transformers`, `discoverer`, `eventbus`, `registry`, `resources`).
