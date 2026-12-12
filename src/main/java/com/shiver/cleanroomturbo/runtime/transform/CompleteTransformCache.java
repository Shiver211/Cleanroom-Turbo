package com.shiver.cleanroomturbo.runtime.transform;

import com.shiver.cleanroomturbo.runtime.bytecode.BytePatternMatcher;
import com.shiver.cleanroomturbo.runtime.bytecode.DeobfRuntimeHelper;
import com.shiver.cleanroomturbo.runtime.cache.PersistentByteCache;
import com.shiver.cleanroomturbo.runtime.cache.RuntimeDiskCaches;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;

import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.zip.CRC32;
import java.util.zip.CRC32C;

/** 缓存整链或由实时节点隔开的区间；有状态节点使用原输入检查点重放。 */
public final class CompleteTransformCache {
    private static final LongAdder hits=new LongAdder(), unchanged=new LongAdder(), misses=new LongAdder(), stores=new LongAdder(),
            bypasses=new LongAdder(), nonPure=new LongAdder(), skipped=new LongAdder(), replayed=new LongAdder();
    public record Stats(long hits,long unchangedHits,long misses,long stores,long bypasses,long nonPure,long skippedNodes,long replayedNodes) {}
    record Checkpoint(int node,byte[] input) {}
    record Entry(String rawHash,int rawLength,byte[] output,List<Checkpoint> replay) {}
    public static Stats stats() { return new Stats(hits.sum(),unchanged.sum(),misses.sum(),stores.sum(),bypasses.sum(),nonPure.sum(),skipped.sum(),replayed.sum()); }
    static void recordBypass() { bypasses.increment(); }
    private static Candidate bypass() { recordBypass(); return null; }

    static Candidate prepare(TransformChainCache.Pipeline pipeline,TransformChainCache.Region region,String name,String target,byte[] input) {
        PersistentByteCache cache=RuntimeDiskCaches.complete();
        if (cache==null||input==null||name==null||target==null) return null;
        if (target.startsWith("$wrapper.")||target.contains(".mixin.")||target.contains(".mixins.")||target.contains("$md$")||target.contains("$Anonymous$")) return bypass();
        String environment=RuntimeDiskCaches.chainEnvironment();
        if (environment.isEmpty()) return bypass();
        try {
            MixinCacheGuard.Guard guard=MixinCacheGuard.inspect(pipeline,target,region.mixins());
            if (guard==null) return bypass();
            String context = contextKey(pipeline,region,guard,name,target);
            if (context==null) return bypass();
            String hash=Sha256.of(input);
            String scope="";
            if (region.start()!=0 || region.end()!=pipeline.nodes().length) {
                // 实时节点的输出可随调用改变；后段按实际输入分桶，不能只依赖原始类名。
                scope="@"+region.start()+"-"+region.end()+"/";
                if (region.start()!=0) scope+=(DeobfRuntimeHelper.upstreamRewritten(input)?"new/":"raw/")+hash+'/';
            }
            String key=environment+'/'+pipeline.signature()+'/'+scope+(name.equals(target)?target:name+'>'+target)+context;
            byte[] data=cache.getShared(key);
            Entry entry=data==null ? null : decode(data);
            if (entry!=null&&entry.rawLength==input.length&&entry.rawHash.equals(hash)) {
                hits.increment(); if (entry.output==null) unchanged.increment();
                skipped.add(region.end()-region.start()-entry.replay.size());
                return new Candidate(pipeline,cache,key,hash,input,guard,entry);
            }
            misses.increment();
            return new Candidate(pipeline,cache,key,hash,input,guard,null);
        } catch (ReflectiveOperationException|IOException|LinkageError e) { return bypass(); }
    }

    private static String contextKey(TransformChainCache.Pipeline pipeline,TransformChainCache.Region region,
                                     MixinCacheGuard.Guard guard,String name,String target) throws ReflectiveOperationException,IOException {
        if (guard.context().isEmpty() && region.contextual().length==0) return "";
        var contextBytes=new ByteArrayOutputStream(); var out=new DataOutputStream(contextBytes);
        if (!guard.context().isEmpty()) out.writeUTF(guard.context());
        for (int i : region.contextual()) {
            var node=pipeline.nodes()[i];
            if (node.context()!=null) {
                String current=node.context().read(pipeline.subjects()[i]);
                if (current==null) return null;
                out.writeInt(i); out.writeUTF(current);
            }
            if (node.rules()!=null) {
                var rules=node.readRules(pipeline.subjects()[i],name,target);
                if (rules==null) return null;
                if (rules.length>0) {
                    out.writeInt(i); out.writeInt(rules.length);
                    for (var rule:rules) PersistentTransformCache.writeRule(out,rule,false);
                }
            }
        }
        return contextBytes.size()==0?"":"/"+Sha256.of(contextBytes.toByteArray());
    }

    static final class Candidate {
        private final TransformChainCache.Pipeline pipeline;
        private final PersistentByteCache cache;
        private final String key,hash;
        private final byte[] original;
        private final MixinCacheGuard.Guard guard;
        private final Entry entry;
        private final List<Checkpoint> checkpoints;
        private boolean pure=true;
        private byte[] lastInput;
        private long lastFingerprint;
        private boolean lastValid;
        Candidate(TransformChainCache.Pipeline pipeline,PersistentByteCache cache,String key,String hash,byte[] input,MixinCacheGuard.Guard guard,Entry entry) {
            this.pipeline=pipeline; this.cache=cache; this.key=key; this.hash=hash; this.guard=guard; this.entry=entry;
            original=entry==null?input.clone():null;
            checkpoints=entry==null?new ArrayList<>():null;
        }
        boolean hit() { return entry!=null; }
        String hash() { return hash; }
        byte[] original() { return original; }
        boolean unchanged() { return entry.output==null; }
        int replayCount() { return entry.replay.size(); }
        byte[] restore(String name,String target,byte[] input) throws Throwable {
            for (var checkpoint:entry.replay) {
                byte[] bytes=checkpoint.input==null?input:checkpoint.input;
                TransformChainCache.replay(pipeline,checkpoint.node,name,target,bytes); replayed.increment();
            }
            // Decoded output can alias a checkpoint; replay isolates any potential writer.
            return entry.output==null?input:entry.output;
        }
        long before(int node,byte[] input) {
            if (!pure || input==null) { pure=false; return 0; }
            var metadata=pipeline.nodes()[node];
            if (metadata.replay()) { checkpoints.add(new Checkpoint(node,Arrays.equals(original,input)?null:input.clone())); return 0; }
            return metadata.allowedChanges()?0:lastValid&&lastInput==input?lastFingerprint:fingerprint(input);
        }
        void after(int node,long before,byte[] output) {
            if (!pure) return;
            var metadata=pipeline.nodes()[node];
            if (!metadata.replay()&&!metadata.allowedChanges()) {
                long after=fingerprint(output);
                if (before!=after) pure=false;
                lastInput=output; lastFingerprint=after; lastValid=true;
            } else lastValid=false;
        }
        void store(byte[] output) {
            if (!pure||output==null||!guard.unchanged()||generated(output)) { nonPure.increment(); return; }
            Entry saved=new Entry(hash,original.length,Arrays.equals(original,output)?null:output,checkpoints);
            try { cache.putOwned(key,encode(saved)); stores.increment(); }
            catch (IOException e) { recordBypass(); }
        }
    }
    private static final byte[] MD=BytePatternMatcher.asciiBytes("$md$"), ANON=BytePatternMatcher.asciiBytes("$Anonymous$");
    private static boolean generated(byte[] bytes) {
        for (int i=0;i<=bytes.length-MD.length;i++) {
            if (bytes[i]!='$') continue;
            byte[] pattern=bytes[i+1]=='m'?MD:ANON;
            if (i+pattern.length<=bytes.length && Arrays.equals(bytes,i,i+pattern.length,pattern,0,pattern.length)) return true;
        }
        return false;
    }
    // 首次填充时检测未知转换器的原地改写，热命中不重复扫描每个节点。
    private static long fingerprint(byte[] input) {
        if (input==null) return -1;
        var a=new CRC32(); var b=new CRC32C(); a.update(input); b.update(input);
        return a.getValue()<<32|b.getValue();
    }
    static byte[] encode(Entry entry) throws IOException {
        var bytes=new ByteArrayOutputStream(); var out=new DataOutputStream(bytes);
        out.writeInt(2); out.writeUTF(entry.rawHash); out.writeInt(entry.rawLength);
        writeBytes(out,entry.output); out.writeInt(entry.replay.size());
        for (int i=0;i<entry.replay.size();i++) {
            var checkpoint=entry.replay.get(i); out.writeInt(checkpoint.node);
            if (checkpoint.input!=null&&Arrays.equals(checkpoint.input,entry.output)) out.writeInt(-2);
            else {
                int previous=-1;
                if (checkpoint.input!=null) for (int j=0;j<i;j++) if (Arrays.equals(checkpoint.input,entry.replay.get(j).input)) { previous=j; break; }
                if (previous>=0) out.writeInt(-3-previous);
                else writeBytes(out,checkpoint.input);
            }
        }
        return bytes.toByteArray();
    }
    static Entry decode(byte[] bytes) throws IOException {
        var in=new DataInputStream(new ByteArrayInputStream(bytes));
        int version=in.readInt();
        if (version!=1&&version!=2) throw new IOException("unsupported complete cache");
        String hash=in.readUTF(); int length=in.readInt(); byte[] output=readBytes(in);
        int n=in.readInt(); if (n<0||n>4096) throw new IOException("invalid checkpoint count");
        var replay=new ArrayList<Checkpoint>(n);
        for (int i=0;i<n;i++) {
            int node=in.readInt(), size=in.readInt(); byte[] input;
            if (version==2&&size==-2) {
                if (output==null) throw new IOException("missing output checkpoint");
                input=output;
            } else if (version==2&&size<-2) {
                int previous=-3-size;
                if (previous<0||previous>=replay.size()||replay.get(previous).input==null) throw new IOException("invalid checkpoint reference");
                input=replay.get(previous).input;
            } else input=readBytes(in,size);
            replay.add(new Checkpoint(node,input));
        }
        if (in.available()!=0) throw new IOException("trailing complete cache data");
        return new Entry(hash,length,output,replay);
    }
    private static void writeBytes(DataOutputStream out,byte[] bytes) throws IOException { out.writeInt(bytes==null?-1:bytes.length); if (bytes!=null) out.write(bytes); }
    private static byte[] readBytes(DataInputStream in) throws IOException {
        return readBytes(in,in.readInt());
    }
    private static byte[] readBytes(DataInputStream in,int n) throws IOException {
        if (n==-1) return null; if (n<0||n>in.available()) throw new IOException("invalid complete cache length");
        byte[] result=new byte[n]; in.readFully(result); return result;
    }
    public static void release() { MixinCacheGuard.release(); }
}
