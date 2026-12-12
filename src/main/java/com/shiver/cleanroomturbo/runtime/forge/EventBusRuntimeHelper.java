package com.shiver.cleanroomturbo.runtime.forge;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Runtime helper for {@code net.minecraftforge.fml.common.eventhandler.EventBus#register(Object)}.
 * <p>
 * Cleanroom's {@code EventBus.register} iterates every public method of {@code scanTarget},
 * intentionally throws {@link NoSuchMethodException} via a dummy {@code getDeclaredMethod("forceClassLoadingForDeclaredMethods", ...)}
 * call, and probes every supertype in {@code supers} via {@code Class.getDeclaredMethod(...)},
 * capturing tens of thousands of stack traces during modpack startup.
 * <p>
 * This helper replaces that probing loop with a per-class {@link ClassValue} index built once
 * from {@link Class#getDeclaredMethods()}, preserving exact Forge/Cleanroom semantics (inheritance
 * order, static/instance filtering, covariant return-type resolution, and argument validation)
 * with zero {@link NoSuchMethodException} throws.
 */
public final class EventBusRuntimeHelper {

    private static final Method[] EMPTY_METHODS = new Method[0];

    private static final ClassValue<Method[]> DECLARED_METHODS = new ClassValue<>() {
        @Override
        protected Method[] computeValue(Class<?> type) {
            return type.getDeclaredMethods();
        }
    };

    private static final ClassValue<ClassValue<DeclaredSubscribeTable>> DECLARED_CACHE = new ClassValue<>() {
        @Override
        protected ClassValue<DeclaredSubscribeTable> computeValue(Class<?> subscribeClass) {
            return new ClassValue<>() {
                @Override
                protected DeclaredSubscribeTable computeValue(Class<?> type) {
                    return scanDeclaredWithAnnotation(type, subscribeClass);
                }
            };
        }
    };

    private EventBusRuntimeHelper() {
    }

    /**
     * Collects all {@code @SubscribeEvent}-annotated {@link Method}s to register for {@code scanTarget},
     * matching the exact order and validation behavior of Cleanroom's {@code EventBus.register(Object)}.
     *
     * @param scanTarget      class whose public methods are inspected ({@code (Class<?>) target} if static, else {@code target.getClass()})
     * @param supers          ordered set of supertypes ({@code Set.of(target)} if static, else {@code TypeToken.of(scanTarget).getTypes().rawTypes()})
     * @param isStatic        whether only static methods (true) or only instance methods (false) should be registered
     * @param subscribeClass  {@code net.minecraftforge.fml.common.eventhandler.SubscribeEvent.class}
     * @param eventClass      {@code net.minecraftforge.fml.common.eventhandler.Event.class}
     * @return array of resolved {@code real} methods to pass to {@code EventBus.register(eventType, target, real, owner)}
     * @throws IllegalArgumentException if any matched {@code @SubscribeEvent} method has invalid parameter count or non-{@code Event} parameter
     */
    @SuppressWarnings("unchecked")
    public static Method[] findSubscribeMethods(
            Class<?> scanTarget,
            Set<? extends Class<?>> supers,
            boolean isStatic,
            Class<?> subscribeClass,
            Class<?> eventClass
    ) {
        Class<? extends Annotation> annClass = (Class<? extends Annotation>) subscribeClass;
        Method[] publicMethods = scanTarget.getMethods();
        if (publicMethods.length == 0) {
            return EMPTY_METHODS;
        }

        boolean anyMatchingVisibility = false;
        for (int i = 0; i < publicMethods.length; i++) {
            if (isStatic == Modifier.isStatic(publicMethods[i].getModifiers())) {
                anyMatchingVisibility = true;
                break;
            }
        }
        if (!anyMatchingVisibility) {
            return EMPTY_METHODS;
        }

        if (supers.size() == 1) {
            Class<?> onlySuper = supers.iterator().next();
            boolean allDeclaredOnOnlySuper = true;
            for (int i = 0; i < publicMethods.length; i++) {
                Method method = publicMethods[i];
                if (isStatic != Modifier.isStatic(method.getModifiers())) {
                    continue;
                }
                if (method.getDeclaringClass() != onlySuper) {
                    allDeclaredOnOnlySuper = false;
                    break;
                }
            }
            if (allDeclaredOnOnlySuper) {
                List<Method> matched = null;
                for (int i = 0; i < publicMethods.length; i++) {
                    Method method = publicMethods[i];
                    if (isStatic != Modifier.isStatic(method.getModifiers())) {
                        continue;
                    }
                    DECLARED_METHODS.get(method.getDeclaringClass());
                    if (!method.isAnnotationPresent(annClass)) {
                        continue;
                    }
                    validateSubscribeMethod(method, method.getParameterTypes(), eventClass);
                    if (matched == null) {
                        matched = new ArrayList<>(4);
                    }
                    matched.add(method);
                }
                return matched == null ? EMPTY_METHODS : matched.toArray(new Method[0]);
            }
        }

        Class<?>[] superArray = toFilteredSuperArray(supers);
        int superCount = superArray.length;
        if (superCount == 0) {
            return EMPTY_METHODS;
        }

        DeclaredSubscribeTable[] tables = null;
        List<Method> matched = null;

        for (int i = 0; i < publicMethods.length; i++) {
            Method method = publicMethods[i];
            if (isStatic != Modifier.isStatic(method.getModifiers())) {
                continue;
            }

            DECLARED_METHODS.get(method.getDeclaringClass());
            String name = method.getName();
            Class<?>[] parameterTypes = method.getParameterTypes();
            Class<?> declaringClass = method.getDeclaringClass();
            Method real = null;

            for (int t = 0; t < superCount; t++) {
                Class<?> cls = superArray[t];
                if (cls == declaringClass) {
                    // Matches Cleanroom's `if (cls == method.getDeclaringClass()) return method;`
                    // followed by `.filter(m -> m.isAnnotationPresent(SubscribeEvent.class))`:
                    // never falls back to another covariant overload on the same declaring class.
                    if (method.isAnnotationPresent(annClass)) {
                        real = method;
                        break;
                    }
                    continue;
                }

                // If `declaringClass == Object.class`, no concrete class or interface in `supers` overrides
                // this Object method in `scanTarget` (except possibly an interface re-declaring an Object
                // method like `toString()` or `equals(Object)` with `@SubscribeEvent`, which has 0 or Object
                // args anyway — never a valid Event subclass, and `Object` methods are never `@SubscribeEvent`).
                // Skipping `Object.class`-declared methods avoids triggering `getDeclaredMethods()` on
                // `scanTarget` for inherited `Object` methods (`equals`/`hashCode`/`toString`/`wait`/etc.).
                if (declaringClass == Object.class) {
                    break;
                }
                
                if (!isStatic && declaringClass.isAssignableFrom(cls)) {
                    continue;
                }

                if (tables == null) {
                    tables = new DeclaredSubscribeTable[superCount];
                }
                DeclaredSubscribeTable table = tables[t];
                if (table == null) {
                    table = getDeclaredTable(cls, subscribeClass);
                    tables[t] = table;
                }
                Method bySig = table.find(name, parameterTypes);
                if (bySig != null) {
                    real = bySig;
                    break;
                }
            }

            if (real == null) {
                continue;
            }

            validateSubscribeMethod(method, parameterTypes, eventClass);

            if (matched == null) {
                matched = new ArrayList<>(4);
            }
            matched.add(real);
        }

        return matched == null ? EMPTY_METHODS : matched.toArray(new Method[0]);
    }

    private static Class<?>[] toFilteredSuperArray(Set<? extends Class<?>> supers) {
        int size = supers.size();
        if (size == 0) {
            return new Class<?>[0];
        }
        Class<?>[] arr = new Class<?>[size];
        int count = 0;
        for (Class<?> cls : supers) {
            if (cls != null && cls != Object.class) {
                arr[count++] = cls;
            }
        }
        return count == size ? arr : Arrays.copyOf(arr, count);
    }

    private static void validateSubscribeMethod(Method method, Class<?>[] parameterTypes, Class<?> eventClass) {
        if (parameterTypes.length != 1) {
            throw new IllegalArgumentException(
                    "Method " + method + " has @SubscribeEvent annotation, but requires " + parameterTypes.length
                            + " arguments.  Event handler methods must require a single argument."
            );
        }

        Class<?> eventType = parameterTypes[0];
        if (!eventClass.isAssignableFrom(eventType)) {
            throw new IllegalArgumentException(
                    "Method " + method + " has @SubscribeEvent annotation, but takes a argument that is not an Event " + eventType
            );
        }
    }

    private static DeclaredSubscribeTable getDeclaredTable(Class<?> cls, Class<?> subscribeClass) {
        return DECLARED_CACHE.get(subscribeClass).get(cls);
    }

    @SuppressWarnings("unchecked")
    private static DeclaredSubscribeTable scanDeclaredWithAnnotation(Class<?> type, Class<?> subscribeClass) {
        if (type == Object.class || type.isPrimitive() || type.isArray()) {
            return new DeclaredSubscribeTable(EMPTY_METHODS);
        }
        Class<? extends Annotation> annClass = (Class<? extends Annotation>) subscribeClass;

        Method[] declared = DECLARED_METHODS.get(type);
        if (declared.length == 0) {
            return new DeclaredSubscribeTable(EMPTY_METHODS);
        }

        // Quick scan: in >95% of classes, no declared method carries @SubscribeEvent.
        boolean anyAnnotated = false;
        for (int i = 0; i < declared.length; i++) {
            if (declared[i].isAnnotationPresent(annClass)) {
                anyAnnotated = true;
                break;
            }
        }
        if (!anyAnnotated) {
            return new DeclaredSubscribeTable(EMPTY_METHODS);
        }

        // Match JDK Class.searchMethods / getDeclaredMethod semantics:
        // If a class declares multiple methods with the same name & parameter types (e.g. synthetic bridge
        // + covariant return method), JDK getDeclaredMethod selects the one with the most specific return type.
        // Only retain the selected method if IT has @SubscribeEvent!
        List<Method> kept = new ArrayList<>(4);
        for (int i = 0; i < declared.length; i++) {
            Method candidate = declared[i];
            if (!candidate.isAnnotationPresent(annClass)) {
                continue;
            }
            if (isJdkPreferredDeclaredMethod(candidate, declared)) {
                kept.add(candidate);
            }
        }

        return new DeclaredSubscribeTable(kept.isEmpty() ? EMPTY_METHODS : kept.toArray(new Method[0]));
    }

    /**
     * Verifies that {@code candidate} is the exact method {@link Class#getDeclaredMethod(String, Class[])}
     * would return among all {@code declared} methods sharing the same name and parameter types.
     */
    private static boolean isJdkPreferredDeclaredMethod(Method candidate, Method[] declared) {
        String name = candidate.getName();
        Class<?>[] params = candidate.getParameterTypes();
        Method best = null;
        for (int i = 0; i < declared.length; i++) {
            Method m = declared[i];
            if (!m.getName().equals(name)) {
                continue;
            }
            if (!Arrays.equals(m.getParameterTypes(), params)) {
                continue;
            }
            if (best == null || best.getReturnType().isAssignableFrom(m.getReturnType())) {
                best = m;
            }
        }
        return best == candidate;
    }

    private static final class DeclaredSubscribeTable {
        final Method[] methods;
        final Class<?>[][] paramTypes;

        DeclaredSubscribeTable(Method[] methods) {
            this.methods = methods;
            if (methods.length == 0) {
                this.paramTypes = null;
            } else {
                this.paramTypes = new Class<?>[methods.length][];
                for (int i = 0; i < methods.length; i++) {
                    this.paramTypes[i] = methods[i].getParameterTypes();
                }
            }
        }

        Method find(String name, Class<?>[] params) {
            for (int i = 0; i < methods.length; i++) {
                Method m = methods[i];
                if (m.getName().equals(name) && Arrays.equals(paramTypes[i], params)) {
                    return m;
                }
            }
            return null;
        }
    }
}
