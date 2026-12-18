package com.shiver.cleanroomturbo.runtime.transform;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.util.Printer;

/** 仅用于离线评估原始 transform 方法，不对包装器或运行时改写作出判断。 */
final class NameGuardProbe implements Opcodes {
    private static final String DESC = "(Ljava/lang/String;Ljava/lang/String;[B)[B";

    private enum Arg {
        NAME,
        TARGET,
        INPUT,
        THIS
    }

    private record Hash(Arg arg) {}

    record Names(String name, String target) {}

    record Guard(Arg arg, String op, String value) {
        boolean matches(Names names) {
            String s = arg == Arg.NAME ? names.name : names.target;
            return switch (op) {
                case "equals" -> s.equals(value);
                case "equalsIgnoreCase" -> s.equalsIgnoreCase(value);
                case "startsWith" -> s.startsWith(value);
                case "endsWith" -> s.endsWith(value);
                case "contains" -> s.contains(value);
                case "hashCode" -> s.hashCode() == Integer.parseInt(value);
                default -> throw new AssertionError(op);
            };
        }

        @Override
        public String toString() {
            return arg + "." + op + "(" + value + ")";
        }
    }

    record Result(String reason, List<Guard> guards) {
        boolean canSkip(Names names, boolean hasBytes) {
            if (!hasBytes || names.name == null || names.target == null || !reason.equals("NAME_GUARDED")) {
                return false;
            }
            for (Guard guard : guards) {
                if (guard.matches(names)) {
                    return false;
                }
            }
            return true;
        }
    }

    private static Result live(String why) {
        return new Result(why, List.of());
    }

    static Result analyze(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        for (MethodNode m : node.methods) {
            if (m.name.equals("transform") && m.desc.equals(DESC)) {
                return trace(m);
            }
        }
        return live("NO_DECLARED_TRANSFORM");
    }

    // 记录非匹配路径的前提。任一条件命中则留给原转换器，不推断目标分支的行为。
    static Result trace(MethodNode m) {
        if ((m.access & (ACC_STATIC | ACC_SYNCHRONIZED | ACC_NATIVE | ACC_ABSTRACT)) != 0) {
            return live("METHOD_FLAGS");
        }
        Object[] locals = new Object[Math.max(4, m.maxLocals)];
        locals[0] = Arg.THIS;
        locals[1] = Arg.NAME;
        locals[2] = Arg.TARGET;
        locals[3] = Arg.INPUT;
        Deque<Object> stack = new ArrayDeque<>();
        List<Guard> guards = new ArrayList<>();
        var code = m.instructions;
        for (int pc = 0; pc < code.size(); ) {
            AbstractInsnNode insn = code.get(pc);
            int op = insn.getOpcode();
            if (op < 0 || op == NOP) {
                pc++;
                continue;
            }
            for (var handler : m.tryCatchBlocks) {
                if (pc >= code.indexOf(handler.start) && pc < code.indexOf(handler.end)) {
                    return live("TRY_CATCH");
                }
            }
            int next = pc + 1;
            switch (op) {
                case ALOAD, ILOAD -> {
                    Object local = locals[((VarInsnNode) insn).var];
                    if (local == null) {
                        return live("UNKNOWN_LOCAL");
                    }
                    stack.push(local);
                }
                case ASTORE, ISTORE -> locals[((VarInsnNode) insn).var] = stack.pop();
                case DUP -> stack.push(stack.getFirst());
                case POP -> stack.pop();
                case ICONST_M1, ICONST_0, ICONST_1, ICONST_2, ICONST_3, ICONST_4, ICONST_5 -> stack.push(op - ICONST_0);
                case LDC -> {
                    if (!(((LdcInsnNode) insn).cst instanceof String s)) {
                        return live("NON_STRING_LDC");
                    }
                    stack.push(s);
                }
                case IFNULL, IFNONNULL -> {
                    stack.pop(); // 所有受支持的引用值在本次采样中均非空。
                    if (op == IFNONNULL) {
                        next = code.indexOf(((JumpInsnNode) insn).label);
                    }
                }
                case INVOKEVIRTUAL -> {
                    MethodInsnNode call = (MethodInsnNode) insn;
                    String why = "CALL " + call.owner + "." + call.name;
                    if (!call.owner.equals("java/lang/String")) {
                        return live(why);
                    }
                    if (call.name.equals("hashCode") && call.desc.equals("()I")) {
                        if (!(stack.pop() instanceof Arg a) || !isName(a)) {
                            return live(why);
                        }
                        stack.push(new Hash(a));
                        break;
                    }
                    boolean supported = switch (call.name) {
                        case "equals" -> call.desc.equals("(Ljava/lang/Object;)Z");
                        case "equalsIgnoreCase", "startsWith", "endsWith" -> call.desc.equals("(Ljava/lang/String;)Z");
                        case "contains" -> call.desc.equals("(Ljava/lang/CharSequence;)Z");
                        default -> false;
                    };
                    if (!supported) {
                        return live(why);
                    }
                    Object right = stack.pop();
                    Object left = stack.pop();
                    if (left instanceof String
                            && (call.name.equals("equals") || call.name.equals("equalsIgnoreCase"))) {
                        Object tmp = left;
                        left = right;
                        right = tmp;
                    }
                    if (!(left instanceof Arg a) || !isName(a) || !(right instanceof String literal)) {
                        return live(why);
                    }
                    stack.push(new Guard(a, call.name, literal));
                }
                case IFEQ, IFNE -> {
                    if (!(stack.pop() instanceof Guard guard)) {
                        return live("UNKNOWN_BRANCH");
                    }
                    guards.add(guard);
                    if (op == IFEQ) {
                        next = code.indexOf(((JumpInsnNode) insn).label);
                    }
                }
                case LOOKUPSWITCH, TABLESWITCH -> {
                    Object key = stack.pop();
                    // javac 的字符串 switch：哈希命中（含碰撞）一律实时，未命中沿 default 继续。
                    if (insn instanceof LookupSwitchInsnNode sw) {
                        int i = key instanceof Integer k ? sw.keys.indexOf(k) : -1;
                        if (key instanceof Hash h) {
                            for (int k : sw.keys) {
                                guards.add(new Guard(h.arg, "hashCode", String.valueOf(k)));
                            }
                        }
                        next = code.indexOf(i < 0 ? sw.dflt : sw.labels.get(i));
                    } else {
                        var sw = (TableSwitchInsnNode) insn;
                        if (key instanceof Hash h) {
                            for (int i = 0; i < sw.labels.size(); i++) {
                                guards.add(new Guard(h.arg, "hashCode", String.valueOf(sw.min + i)));
                            }
                        }
                        next = code.indexOf(
                                key instanceof Integer k && k >= sw.min && k <= sw.max
                                        ? sw.labels.get(k - sw.min)
                                        : sw.dflt);
                    }
                    if (!(key instanceof Hash || key instanceof Integer)) {
                        return live("UNKNOWN_SWITCH");
                    }
                }
                case GOTO -> next = code.indexOf(((JumpInsnNode) insn).label);
                case ARETURN -> {
                    if (stack.pop() != Arg.INPUT) {
                        return live("OTHER_RETURN");
                    }
                    if (guards.isEmpty()) {
                        return live("NO_NAME_GUARD");
                    }
                    return new Result("NAME_GUARDED", List.copyOf(guards));
                }
                default -> {
                    String detail = insn instanceof MethodInsnNode call
                            ? " " + call.owner + "." + call.name
                            : insn instanceof FieldInsnNode field ? " " + field.owner + "." + field.name : "";
                    return live(Printer.OPCODES[op] + detail);
                }
            }
            if (next <= pc) {
                return live("BACK_EDGE");
            }
            pc = next;
        }
        return live("NO_RETURN");
    }

    private static boolean isName(Arg arg) {
        return arg == Arg.NAME || arg == Arg.TARGET;
    }
}
