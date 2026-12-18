package com.shiver.cleanroomturbo.runtime.forge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.objectweb.asm.Opcodes.ACC_ABSTRACT;
import static org.objectweb.asm.Opcodes.ACC_ANNOTATION;
import static org.objectweb.asm.Opcodes.ACC_INTERFACE;
import static org.objectweb.asm.Opcodes.ACC_PRIVATE;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.ACC_STATIC;
import static org.objectweb.asm.Opcodes.ACC_SYNTHETIC;
import static org.objectweb.asm.Opcodes.RETURN;
import static org.objectweb.asm.Opcodes.V1_8;

import java.lang.annotation.Annotation;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;

class EventBusRuntimeHelperTest {

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    @interface FakeSubscribe {}

    static class FakeEvent {}

    static class SubFakeEvent extends FakeEvent {}

    interface EventIface {
        @FakeSubscribe
        void onIface(FakeEvent e);
    }

    static class BaseHandler {
        @FakeSubscribe
        public void onBase(FakeEvent e) {}

        @FakeSubscribe
        protected void onProtectedBase(SubFakeEvent e) {}

        public void notSubscribed(FakeEvent e) {}
    }

    static class ChildHandler extends BaseHandler implements EventIface {
        // Overrides without repeating @FakeSubscribe -> must still resolve parent's annotated Method!
        @Override
        public void onBase(FakeEvent e) {}

        // Widens visibility of protected annotated method -> must resolve BaseHandler.onProtectedBase!
        @Override
        public void onProtectedBase(SubFakeEvent e) {}

        // Implements interface annotated method without repeating annotation -> must resolve EventIface.onIface!
        @Override
        public void onIface(FakeEvent e) {}

        @FakeSubscribe
        public void onChild(SubFakeEvent e) {}

        @FakeSubscribe
        public static void onStaticInInstance(FakeEvent e) {}
    }

    static class StaticOnlyHandler {
        @FakeSubscribe
        public static void onStatic(FakeEvent e) {}

        @FakeSubscribe
        public void onInstance(FakeEvent e) {}
    }

    static class NoSubscribeHandler {
        public void foo(FakeEvent e) {}

        public static void bar(FakeEvent e) {}
    }

    static class BadArgCountHandler {
        @FakeSubscribe
        public void wrongCount(FakeEvent a, FakeEvent b) {}
    }

    static class BadArgTypeHandler {
        @FakeSubscribe
        public void wrongType(String notAnEvent) {}
    }

    static class CovariantBase {
        public Number onCovariant(FakeEvent e) {
            return 0;
        }
    }

    static class CovariantChild extends CovariantBase {
        @FakeSubscribe
        @Override
        public Integer onCovariant(FakeEvent e) {
            return 1;
        }
    }

    static class CovariantAnnotatedBase {
        @FakeSubscribe
        public Number onCovariantFromBase(FakeEvent e) {
            return 0;
        }
    }

    static class CovariantAnnotatedChild extends CovariantAnnotatedBase {
        @Override
        public Integer onCovariantFromBase(FakeEvent e) {
            return 1;
        }
    }

    private static Set<Class<?>> orderedSupers(Class<?>... classes) {
        Set<Class<?>> set = new LinkedHashSet<>();
        for (Class<?> c : classes) {
            set.add(c);
        }
        return set;
    }

    /**
     * Exact reference replica of Cleanroom 0.6.13-alpha's original EventBus.register scanning loop.
     */
    private static Method[] cleanroomOriginalScan(
            Class<?> scanTarget, Set<? extends Class<?>> supers, boolean isStatic) {
        return cleanroomOriginalScan(scanTarget, supers, isStatic, FakeSubscribe.class);
    }

    private static Method[] cleanroomOriginalScan(
            Class<?> scanTarget,
            Set<? extends Class<?>> supers,
            boolean isStatic,
            Class<? extends Annotation> subscribeClass) {
        List<Method> result = new ArrayList<>();
        for (Method method : scanTarget.getMethods()) {
            if (isStatic != Modifier.isStatic(method.getModifiers())) {
                continue;
            }
            // 原实现会在读取注解之前强制解析声明方法的类型，只忽略方法不存在。
            try {
                method.getDeclaringClass().getDeclaredMethod("forceClassLoadingForDeclaredMethods", FakeEvent.class);
            } catch (NoSuchMethodException ignored) {
            }
            Class<?>[] parameterTypes = method.getParameterTypes();
            Method real = supers.stream()
                    .map(cls -> {
                        if (cls == method.getDeclaringClass()) {
                            return method;
                        }
                        try {
                            return cls.getDeclaredMethod(method.getName(), parameterTypes);
                        } catch (NoSuchMethodException e) {
                            return null;
                        }
                    })
                    .filter(Objects::nonNull)
                    .filter(m -> m.isAnnotationPresent(subscribeClass))
                    .findFirst()
                    .orElse(null);
            if (real != null) {
                if (parameterTypes.length != 1) {
                    throw new IllegalArgumentException("Invalid argument count: " + method);
                }
                if (!FakeEvent.class.isAssignableFrom(parameterTypes[0])) {
                    throw new IllegalArgumentException("Not an Event: " + method);
                }
                result.add(real);
            }
        }
        return result.toArray(new Method[0]);
    }

    @Test
    void findsInstanceInheritedInterfaceAndProtectedSubscribeMethods() throws Exception {
        Set<Class<?>> supers = orderedSupers(ChildHandler.class, BaseHandler.class, EventIface.class, Object.class);
        Method[] expected = cleanroomOriginalScan(ChildHandler.class, supers, false);
        Method[] actual = EventBusRuntimeHelper.findSubscribeMethods(
                ChildHandler.class, supers, false, FakeSubscribe.class, FakeEvent.class);

        assertArrayEquals(expected, actual);
        Set<Method> found = Set.of(actual);
        assertEquals(4, found.size());
        assertTrue(found.contains(BaseHandler.class.getDeclaredMethod("onBase", FakeEvent.class)));
        assertTrue(found.contains(BaseHandler.class.getDeclaredMethod("onProtectedBase", SubFakeEvent.class)));
        assertTrue(found.contains(EventIface.class.getDeclaredMethod("onIface", FakeEvent.class)));
        assertTrue(found.contains(ChildHandler.class.getDeclaredMethod("onChild", SubFakeEvent.class)));
    }

    @Test
    void respectsStaticFlagAndSkipsInstanceMethods() throws Exception {
        Method[] staticExpected = cleanroomOriginalScan(StaticOnlyHandler.class, Set.of(StaticOnlyHandler.class), true);
        Method[] staticMethods = EventBusRuntimeHelper.findSubscribeMethods(
                StaticOnlyHandler.class, Set.of(StaticOnlyHandler.class), true, FakeSubscribe.class, FakeEvent.class);
        assertArrayEquals(staticExpected, staticMethods);
        assertEquals(1, staticMethods.length);
        assertEquals(StaticOnlyHandler.class.getDeclaredMethod("onStatic", FakeEvent.class), staticMethods[0]);

        Set<Class<?>> instSupers = orderedSupers(StaticOnlyHandler.class, Object.class);
        Method[] instanceExpected = cleanroomOriginalScan(StaticOnlyHandler.class, instSupers, false);
        Method[] instanceMethods = EventBusRuntimeHelper.findSubscribeMethods(
                StaticOnlyHandler.class, instSupers, false, FakeSubscribe.class, FakeEvent.class);
        assertArrayEquals(instanceExpected, instanceMethods);
        assertEquals(1, instanceMethods.length);
        assertEquals(StaticOnlyHandler.class.getDeclaredMethod("onInstance", FakeEvent.class), instanceMethods[0]);
    }

    @Test
    void fastReturnsEmptyWhenNoSuperDeclaresSubscribe() {
        Method[] methods = EventBusRuntimeHelper.findSubscribeMethods(
                NoSubscribeHandler.class,
                orderedSupers(NoSubscribeHandler.class, Object.class),
                false,
                FakeSubscribe.class,
                FakeEvent.class);
        assertEquals(0, methods.length);
    }

    @Test
    void validatesArgumentCountAndEventTypeExactly() {
        IllegalArgumentException countEx = assertThrows(
                IllegalArgumentException.class,
                () -> EventBusRuntimeHelper.findSubscribeMethods(
                        BadArgCountHandler.class,
                        orderedSupers(BadArgCountHandler.class, Object.class),
                        false,
                        FakeSubscribe.class,
                        FakeEvent.class));
        assertTrue(countEx.getMessage().contains("requires 2 arguments"));

        IllegalArgumentException typeEx = assertThrows(
                IllegalArgumentException.class,
                () -> EventBusRuntimeHelper.findSubscribeMethods(
                        BadArgTypeHandler.class,
                        orderedSupers(BadArgTypeHandler.class, Object.class),
                        false,
                        FakeSubscribe.class,
                        FakeEvent.class));
        assertTrue(typeEx.getMessage().contains("not an Event"));
    }

    @Test
    void matchesCleanroomOriginalExactlyForCovariantOverrides() {
        Set<Class<?>> supers1 = orderedSupers(CovariantChild.class, CovariantBase.class, Object.class);
        assertArrayEquals(
                cleanroomOriginalScan(CovariantChild.class, supers1, false),
                EventBusRuntimeHelper.findSubscribeMethods(
                        CovariantChild.class, supers1, false, FakeSubscribe.class, FakeEvent.class));

        Set<Class<?>> supers2 =
                orderedSupers(CovariantAnnotatedChild.class, CovariantAnnotatedBase.class, Object.class);
        assertArrayEquals(
                cleanroomOriginalScan(CovariantAnnotatedChild.class, supers2, false),
                EventBusRuntimeHelper.findSubscribeMethods(
                        CovariantAnnotatedChild.class, supers2, false, FakeSubscribe.class, FakeEvent.class));
    }

    @Test
    void skipsMissingPrivateTypesWhenNoPublicMethodMatchesStaticRegistration() {
        // 对应只有实例方法的自动订阅者：静态过滤后不应解析私有方法的缺失类型。
        Class<?> subscriberClass = optionalSubscriber(false, true);
        assertThrows(NoClassDefFoundError.class, subscriberClass::getDeclaredMethods);
        Method[] expected = cleanroomOriginalScan(subscriberClass, Set.of(subscriberClass), true);
        Method[] actual = EventBusRuntimeHelper.findSubscribeMethods(
                subscriberClass, Set.of(subscriberClass), true, FakeSubscribe.class, FakeEvent.class);
        assertEquals(0, expected.length);
        assertArrayEquals(expected, actual);
    }

    @Test
    void rejectsMissingPrivateTypesDuringInstanceRegistration() {
        Class<?> subscriberClass = optionalSubscriber(false, true);
        Set<Class<?>> instSupers = orderedSupers(subscriberClass, Object.class);
        assertThrows(NoClassDefFoundError.class, () -> cleanroomOriginalScan(subscriberClass, instSupers, false));
        assertThrows(
                NoClassDefFoundError.class,
                () -> EventBusRuntimeHelper.findSubscribeMethods(
                        subscriberClass, instSupers, false, FakeSubscribe.class, FakeEvent.class));
    }

    @Test
    void rejectsMissingPrivateTypesBeforeCheckingStaticMethodAnnotations() {
        // 原实现先加载声明类型，即使匹配的公开静态方法没有订阅注解，也必须抛出错误。
        for (boolean annotated : new boolean[] {true, false}) {
            Class<?> subscriberClass = optionalSubscriber(true, annotated);
            Set<Class<?>> supers = Set.of(subscriberClass);
            assertThrows(NoClassDefFoundError.class, () -> cleanroomOriginalScan(subscriberClass, supers, true));
            assertThrows(
                    NoClassDefFoundError.class,
                    () -> EventBusRuntimeHelper.findSubscribeMethods(
                            subscriberClass, supers, true, FakeSubscribe.class, FakeEvent.class));
        }
    }

    @Test
    void keepsInheritedSubscriptionsIsolatedAcrossAnnotationClassLoaders() {
        String annotationName = "net/minecraftforge/fml/common/eventhandler/SubscribeEvent";
        var annotations = new ArrayList<Class<? extends Annotation>>();
        var subscriberLoaders = new ArrayList<DefiningLoader>();
        for (int i = 0; i < 2; i++) {
            DefiningLoader apiLoader = new DefiningLoader(getClass().getClassLoader());
            Class<? extends Annotation> annotation = apiLoader
                    .define(annotationName, annotationBytes(annotationName))
                    .asSubclass(Annotation.class);
            annotations.add(annotation);
            subscriberLoaders.add(new DefiningLoader(apiLoader));
            EventBusRuntimeHelper.findSubscribeMethods(
                    Object.class, Set.of(Object.class), true, annotation, FakeEvent.class);
        }
        assertNotSame(annotations.get(0), annotations.get(1));

        for (int i = 0; i < 2; i++) {
            DefiningLoader loader = subscriberLoaders.get(i);
            String baseName = "generated/BaseHandler";
            String childName = "generated/ChildHandler";
            Class<?> base = loader.define(
                    baseName,
                    handlerBytes(baseName, "java/lang/Object", Type.getDescriptor(annotations.get(i)), false, false));
            Class<?> child = loader.define(childName, handlerBytes(childName, baseName, null, false, false));
            Set<Class<?>> supers = orderedSupers(child, base, Object.class);
            Class<? extends Annotation> annotation = annotations.get(i);
            Class<? extends Annotation> otherAnnotation = annotations.get(1 - i);
            Method[] expected = cleanroomOriginalScan(child, supers, false, annotation);
            assertEquals(1, expected.length);

            // 先缓存另一注解的空结果，再查询正确注解，最后验证非空缓存也不会串用。
            assertEquals(
                    0,
                    EventBusRuntimeHelper.findSubscribeMethods(child, supers, false, otherAnnotation, FakeEvent.class)
                            .length);
            assertArrayEquals(
                    expected,
                    EventBusRuntimeHelper.findSubscribeMethods(child, supers, false, annotation, FakeEvent.class));
            assertEquals(
                    0,
                    EventBusRuntimeHelper.findSubscribeMethods(child, supers, false, otherAnnotation, FakeEvent.class)
                            .length);
            assertArrayEquals(
                    expected,
                    EventBusRuntimeHelper.findSubscribeMethods(child, supers, false, annotation, FakeEvent.class));
        }
    }

    private static Class<?> optionalSubscriber(boolean isStatic, boolean annotated) {
        String name = "generated/OptionalSubscriber";
        return new DefiningLoader(EventBusRuntimeHelperTest.class.getClassLoader())
                .define(
                        name,
                        handlerBytes(
                                name,
                                "java/lang/Object",
                                annotated ? Type.getDescriptor(FakeSubscribe.class) : null,
                                isStatic,
                                true));
    }

    private static byte[] handlerBytes(
            String name, String superName, String annotationDescriptor, boolean isStatic, boolean missingPrivateType) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(V1_8, ACC_PUBLIC, name, null, superName, null);
        MethodVisitor method = cw.visitMethod(
                ACC_PUBLIC | (isStatic ? ACC_STATIC : 0),
                "onEvent",
                "(" + Type.getDescriptor(FakeEvent.class) + ")V",
                null,
                null);
        if (annotationDescriptor != null) {
            method.visitAnnotation(annotationDescriptor, true).visitEnd();
        }
        method.visitCode();
        method.visitInsn(RETURN);
        method.visitMaxs(0, isStatic ? 1 : 2);
        method.visitEnd();
        if (missingPrivateType) {
            MethodVisitor hidden = cw.visitMethod(
                    ACC_PRIVATE | ACC_STATIC | ACC_SYNTHETIC,
                    "lambda$missing$0",
                    "(Lnonexistent/optional/MissingDep;)V",
                    null,
                    null);
            hidden.visitCode();
            hidden.visitInsn(RETURN);
            hidden.visitMaxs(0, 1);
            hidden.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] annotationBytes(String name) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(
                V1_8,
                ACC_PUBLIC | ACC_INTERFACE | ACC_ABSTRACT | ACC_ANNOTATION,
                name,
                null,
                "java/lang/Object",
                new String[] {"java/lang/annotation/Annotation"});
        var retention = cw.visitAnnotation(Type.getDescriptor(Retention.class), true);
        retention.visitEnum("value", Type.getDescriptor(RetentionPolicy.class), "RUNTIME");
        retention.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static final class DefiningLoader extends ClassLoader {
        DefiningLoader(ClassLoader parent) {
            super(parent);
        }

        Class<?> define(String name, byte[] bytes) {
            return defineClass(name.replace('/', '.'), bytes, 0, bytes.length);
        }
    }
}
