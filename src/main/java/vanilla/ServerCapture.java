package vanilla;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Captures the running MinecraftServer instance and hosts the small
 * reflection toolkit shared by FakePlayerHook and PingHook.
 *
 * There is no static singleton to read: MinecraftServer.spin() creates
 * the server, stores it in a local AtomicReference, and starts the
 * "Server thread" with a lambda that only captures that reference
 * (verified against the 26.4.1 bytecode: lambda$spin$0 does
 * reference.get().runServer()). So capture walks:
 *
 *   Thread "Server thread"
 *     -> holder.task / target        (the spin lambda; field layout
 *                                     differs across JDKs, so every
 *                                     object field of the Thread is
 *                                     scanned instead of one name)
 *     -> captured AtomicReference    (lambda synthetic field)
 *     -> MinecraftServer             (hierarchy name check)
 *
 * java.lang internals are encapsulated, so field reads try
 * setAccessible first and fall back to sun.misc.Unsafe field reads
 * (jdk.unsupported still opens sun.misc). The same fallback covers
 * lambda captured fields, which plain reflection cannot always open.
 * Everything here is pure reflection: no vanilla type is referenced
 * at compile time, so this compiles with --release 21 and runs on
 * the Java 25 server.
 */
final class ServerCapture {
    private static final String SERVER_CLASS = "net.minecraft.server.MinecraftServer";
    private static final String SERVER_THREAD_NAME = "Server thread";

    private static volatile Object server;
    private static volatile ClassLoader serverLoader;

    private ServerCapture() {
    }

    // ------------------------------------------------------------------
    // Capture
    // ------------------------------------------------------------------

    /** Cached server, or null. Clears itself if the server thread died. */
    static Object server() {
        Object current = server;
        if (current != null && !serverThreadAlive(current)) {
            server = null;
            return null;
        }
        return current;
    }

    /** One scan over all threads; returns the server or null. */
    static Object captureOnce() {
        Object current = server();
        if (current != null) return current;
        List<Thread> threads = new ArrayList<>(Thread.getAllStackTraces().keySet());
        // The spin thread first, everything else as a fallback (console
        // reader / rcon threads also hold the server on some builds).
        threads.sort((a, b) -> Boolean.compare(
                !SERVER_THREAD_NAME.equals(a.getName()),
                !SERVER_THREAD_NAME.equals(b.getName())));
        for (Thread thread : threads) {
            Object found = extractFromThread(thread);
            if (found != null) {
                server = found;
                serverLoader = found.getClass().getClassLoader();
                StatusLog.ok("server-capture",
                        "captured via thread " + thread.getName());
                return found;
            }
        }
        return null;
    }

    /** Polls until the server appears or the timeout passes. */
    static Object awaitServer(long timeoutMs, java.util.function.BooleanSupplier keepWaiting) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (keepWaiting.getAsBoolean()) {
            Object found = captureOnce();
            if (found != null) return found;
            if (System.currentTimeMillis() >= deadline) return null;
            try {
                Thread.sleep(500L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    private static boolean serverThreadAlive(Object candidate) {
        try {
            Object thread = getField(candidate, "serverThread");
            if (thread instanceof Thread) return ((Thread) thread).isAlive();
        } catch (Throwable ignored) {
            // Field layout changed; keep the cached instance.
        }
        return true;
    }

    /**
     * Breadth-first walk over the objects reachable from a Thread's
     * fields, following only holder / Runnable / lambda / atomic
     * reference links, looking for a MinecraftServer.
     */
    private static Object extractFromThread(Thread thread) {
        Deque<Object> queue = new ArrayDeque<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object value : objectFieldValues(thread)) {
            if (value != null) queue.add(value);
        }
        int budget = 256;
        while (!queue.isEmpty() && budget-- > 0) {
            Object current = queue.poll();
            if (current == null || !seen.add(current)) continue;
            if (isServer(current)) return current;
            if (current instanceof AtomicReference) {
                Object inner = ((AtomicReference<?>) current).get();
                if (inner != null) queue.add(inner);
                continue;
            }
            if (isFollowable(current)) {
                for (Object value : objectFieldValues(current)) {
                    if (value != null) queue.add(value);
                }
            }
        }
        return null;
    }

    private static boolean isServer(Object candidate) {
        for (Class<?> type = candidate.getClass(); type != null; type = type.getSuperclass()) {
            if (SERVER_CLASS.equals(type.getName())) return true;
        }
        return false;
    }

    /** Only follow links that can plausibly lead to the server. */
    private static boolean isFollowable(Object candidate) {
        Class<?> type = candidate.getClass();
        String name = type.getName();
        if (name.startsWith("java.lang.Thread$")) return true;   // FieldHolder
        if (name.contains("$$Lambda")) return true;              // spin lambda
        if (candidate instanceof Runnable
                && !name.startsWith("java.")
                && !name.startsWith("jdk.")) return true;        // anon runnable
        return false;
    }

    /** All non-static object field values, hierarchy included. */
    private static List<Object> objectFieldValues(Object target) {
        List<Object> values = new ArrayList<>();
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            Field[] fields;
            try {
                fields = type.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            for (Field field : fields) {
                if (Modifier.isStatic(field.getModifiers())
                        || field.getType().isPrimitive()) continue;
                Object value = readField(target, field);
                if (value != null) values.add(value);
            }
        }
        return values;
    }

    // ------------------------------------------------------------------
    // Field access with Unsafe fallback (encapsulated JDK / lambda fields)
    // ------------------------------------------------------------------

    private static final Object UNSAFE = loadUnsafe();
    private static final Method UNSAFE_OFFSET = unsafeMethod("objectFieldOffset", Field.class);
    private static final Method UNSAFE_GET_OBJECT = unsafeMethod("getObject", Object.class, long.class);
    private static final Method UNSAFE_PUT_OBJECT = unsafeMethod("putObject", Object.class, long.class, Object.class);
    private static final Method UNSAFE_PUT_BOOLEAN = unsafeMethod("putBoolean", Object.class, long.class, boolean.class);
    private static final Method UNSAFE_PUT_INT = unsafeMethod("putInt", Object.class, long.class, int.class);
    private static final Method UNSAFE_PUT_LONG = unsafeMethod("putLong", Object.class, long.class, long.class);

    private static Object loadUnsafe() {
        try {
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            return theUnsafe.get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method unsafeMethod(String name, Class<?>... types) {
        if (UNSAFE == null) return null;
        try {
            return UNSAFE.getClass().getMethod(name, types);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long fieldOffset(Field field) {
        if (UNSAFE == null || UNSAFE_OFFSET == null) return -1L;
        try {
            return (Long) UNSAFE_OFFSET.invoke(UNSAFE, field);
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    static Object readField(Object target, Field field) {
        try {
            field.setAccessible(true);
            return field.get(target);
        } catch (Throwable ignored) {
            long offset = fieldOffset(field);
            if (offset >= 0 && UNSAFE_GET_OBJECT != null) {
                try {
                    return UNSAFE_GET_OBJECT.invoke(UNSAFE, target, offset);
                } catch (Throwable ignoredAgain) {
                    return null;
                }
            }
            return null;
        }
    }

    static Field findField(Class<?> type, String name) {
        Field field = findFieldNamed(type, name);
        if (field != null) return field;
        // 1.21.11 base is obfuscated; try the mapped field name(s),
        // each only on its declaring class (short names collide).
        for (String[] candidate : VanillaNames.fieldCandidates(type, name)) {
            field = findFieldNamed(type, candidate[1], candidate[0]);
            if (field != null) return field;
        }
        return null;
    }

    private static Field findFieldNamed(Class<?> type, String name) {
        return findFieldNamed(type, name, null);
    }

    private static Field findFieldNamed(Class<?> type, String name, String declaringClass) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            if (declaringClass != null && !declaringClass.equals(current.getName())) {
                continue;
            }
            try {
                Field field = current.getDeclaredField(name);
                try {
                    field.setAccessible(true);
                } catch (Throwable ignored) {
                    // Unsafe path will handle it.
                }
                return field;
            } catch (NoSuchFieldException ignored) {
                // keep walking up
            }
        }
        return null;
    }

    static Object getField(Object target, String name) throws Exception {
        Field field = findField(target.getClass(), name);
        if (field == null) throw new NoSuchFieldException(name + " on " + target.getClass().getName());
        Object value = readField(target, field);
        if (value == null && !field.getType().isPrimitive()) {
            // readField swallows failures; distinguish "really null" by
            // retrying once through plain reflection for a real error.
            try {
                field.setAccessible(true);
                return field.get(target);
            } catch (Throwable ignored) {
                return null;
            }
        }
        return value;
    }

    static void setField(Object target, String name, Object value) throws Exception {
        Field field = findField(target.getClass(), name);
        if (field == null) throw new NoSuchFieldException(name + " on " + target.getClass().getName());
        try {
            field.setAccessible(true);
            field.set(target, value);
            return;
        } catch (Throwable ignored) {
            long offset = fieldOffset(field);
            if (offset < 0) throw new IllegalAccessException("cannot write " + name);
            if (value instanceof Boolean && UNSAFE_PUT_BOOLEAN != null) {
                UNSAFE_PUT_BOOLEAN.invoke(UNSAFE, target, offset, value);
            } else if (value instanceof Integer && UNSAFE_PUT_INT != null) {
                UNSAFE_PUT_INT.invoke(UNSAFE, target, offset, value);
            } else if (value instanceof Long && UNSAFE_PUT_LONG != null) {
                UNSAFE_PUT_LONG.invoke(UNSAFE, target, offset, value);
            } else if (UNSAFE_PUT_OBJECT != null) {
                UNSAFE_PUT_OBJECT.invoke(UNSAFE, target, offset, value);
            } else {
                throw new IllegalAccessException("cannot write " + name);
            }
        }
    }

    static void setBooleanField(Object target, String name, boolean value) throws Exception {
        setField(target, name, Boolean.valueOf(value));
    }

    static void setLongField(Object target, String name, long value) throws Exception {
        setField(target, name, Long.valueOf(value));
    }

    static void setIntField(Object target, String name, int value) throws Exception {
        setField(target, name, Integer.valueOf(value));
    }

    // ------------------------------------------------------------------
    // Class / method / constructor helpers (server classloader first)
    // ------------------------------------------------------------------

    static Class<?> loadClass(String name) throws ClassNotFoundException {
        try {
            return loadClassNamed(name);
        } catch (ClassNotFoundException missing) {
            // 1.21.11 base is obfuscated; retry under the mapped name.
            String obf = VanillaNames.obfuscatedClass(name);
            if (obf == null) throw missing;
            return loadClassNamed(obf);
        }
    }

    private static Class<?> loadClassNamed(String name) throws ClassNotFoundException {
        ClassLoader[] loaders = {
                serverLoader,
                ServerCapture.class.getClassLoader(),
                Thread.currentThread().getContextClassLoader(),
        };
        Set<ClassLoader> tried = new HashSet<>();
        for (ClassLoader loader : loaders) {
            if (loader == null || !tried.add(loader)) continue;
            try {
                return Class.forName(name, true, loader);
            } catch (ClassNotFoundException ignored) {
                // try the next loader
            }
        }
        return Class.forName(name);
    }

    static Method findMethod(Class<?> type, String name, Class<?>... paramTypes) {
        Method method = findMethodNamed(type, name, paramTypes);
        if (method != null) return method;
        for (String[] candidate : VanillaNames.methodCandidates(type, name)) {
            method = findMethodNamed(type, candidate[1], candidate[0], paramTypes);
            if (method != null) return method;
        }
        return null;
    }

    private static Method findMethodNamed(Class<?> type, String name, Class<?>... paramTypes) {
        return findMethodNamed(type, name, null, paramTypes);
    }

    private static Method findMethodNamed(Class<?> type, String name,
                                          String declaringClass, Class<?>... paramTypes) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            if (declaringClass != null && !declaringClass.equals(current.getName())) {
                continue;
            }
            try {
                Method method = current.getDeclaredMethod(name, paramTypes);
                try {
                    method.setAccessible(true);
                } catch (Throwable ignored) {
                    // public methods still invoke fine
                }
                return method;
            } catch (NoSuchMethodException ignored) {
                // keep walking up
            }
        }
        return null;
    }

    static Object call(Object target, String name, Class<?>[] paramTypes, Object... args)
            throws Exception {
        Method method = findMethod(target.getClass(), name, paramTypes);
        if (method == null) {
            throw new NoSuchMethodException(name + " on " + target.getClass().getName());
        }
        return invoke(method, target, args);
    }

    static Object callNoArg(Object target, String name) throws Exception {
        return call(target, name, new Class<?>[0]);
    }

    static Object callStatic(String className, String name, Class<?>[] paramTypes, Object... args)
            throws Exception {
        Class<?> type = loadClass(className);
        Method method = findMethod(type, name, paramTypes);
        if (method == null) throw new NoSuchMethodException(name + " on " + className);
        return invoke(method, null, args);
    }

    private static Object invoke(Method method, Object target, Object... args) throws Exception {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException wrapped) {
            Throwable cause = wrapped.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw wrapped;
        }
    }

    static Object newInstance(String className, Class<?>[] paramTypes, Object... args)
            throws Exception {
        Class<?> type = loadClass(className);
        Constructor<?> constructor = type.getDeclaredConstructor(paramTypes);
        try {
            constructor.setAccessible(true);
        } catch (Throwable ignored) {
            // public constructor still works
        }
        try {
            return constructor.newInstance(args);
        } catch (InvocationTargetException wrapped) {
            Throwable cause = wrapped.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw wrapped;
        }
    }

    static Object enumValue(String className, String constant) throws Exception {
        Class<?> type = loadClass(className);
        String obf = VanillaNames.enumConstant(className, constant);
        Object[] constants = type.getEnumConstants();
        if (constants != null) {
            for (Object value : constants) {
                String name = ((Enum<?>) value).name();
                if (constant.equals(name) || (obf != null && obf.equals(name))) {
                    return value;
                }
            }
        }
        throw new NoSuchFieldException(constant + " on " + className);
    }

    // ------------------------------------------------------------------
    // Server conveniences
    // ------------------------------------------------------------------

    /** Queues work on the server main thread (BlockableEventLoop). */
    static void executeOnServer(Object serverInstance, Runnable task) throws Exception {
        call(serverInstance, "execute", new Class<?>[]{Runnable.class}, task);
    }

    /** Names currently in the player list (empty when unavailable). */
    static List<String> onlineNames(Object serverInstance) {
        List<String> names = new ArrayList<>();
        try {
            Object playerList = callNoArg(serverInstance, "getPlayerList");
            Object players = callNoArg(playerList, "getPlayers");
            if (players instanceof List) {
                for (Object player : (List<?>) players) {
                    String name = playerName(player);
                    if (name != null) names.add(name);
                }
            }
        } catch (Throwable ignored) {
            // Name generation still works without the online list.
        }
        return names;
    }

    static String playerName(Object player) {
        try {
            Object nameAndId = callNoArg(player, "nameAndId");
            Object name = callNoArg(nameAndId, "name");
            if (name instanceof String) return (String) name;
        } catch (Throwable ignored) {
            // fall through
        }
        try {
            Object name = callNoArg(player, "getPlainTextName");
            if (name instanceof String) return (String) name;
        } catch (Throwable ignored) {
            // no name available
        }
        return null;
    }
}
