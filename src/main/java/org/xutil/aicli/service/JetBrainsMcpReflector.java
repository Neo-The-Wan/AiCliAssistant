package org.xutil.aicli.service;

import com.intellij.openapi.diagnostic.*;
import org.jetbrains.annotations.*;

import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Isolates reflective class loading and method invocation for JetBrains' optional built-in
 * MCP Server service ({@code com.intellij.mcpserver.impl.McpServerService}).
 */
final class JetBrainsMcpReflector {

  private static final Logger LOG = Logger.getInstance(JetBrainsMcpReflector.class);

  private static final ClassValue<ConcurrentMap<String, Optional<Method>>> METHOD_CACHE = new ClassValue<>() {
    @Override
    protected ConcurrentMap<String, Optional<Method>> computeValue(@NotNull Class<?> type) {
      return new ConcurrentHashMap<>();
    }
  };

  /**
   * Outcome of a reflective no-argument method lookup and invocation.
   *
   * @param resolved  {@code true} when a matching accessible no-arg method was found
   * @param succeeded {@code true} when invocation completed without error
   * @param value     returned value, or {@code null}
   */
  record MethodCallResult(boolean resolved, boolean succeeded, @Nullable Object value) {
  }

  private JetBrainsMcpReflector() {
  }

  /**
   * Loads {@code className} without initializing it using the target plugin's {@link ClassLoader}.
   *
   * @param className fully qualified class name
   * @param loader    plugin class loader
   * @return loaded {@link Class}
   * @throws ClassNotFoundException if the class cannot be located
   */
  static @NotNull Class<?> loadClass(@NotNull String className, @NotNull ClassLoader loader)
      throws ClassNotFoundException {
    return Class.forName(className, false, loader);
  }

  /**
   * Returns whether an accessible public no-argument method named {@code methodName} exists on {@code clazz}.
   *
   * @param clazz      target class
   * @param methodName no-argument method name
   * @return {@code true} if an accessible method was resolved
   */
  static boolean hasAccessibleMethod(@NotNull Class<?> clazz, @NotNull String methodName) {
    return findAccessibleMethod(clazz, methodName) != null;
  }

  /**
   * Invokes an accessible no-argument method named {@code methodName} on {@code target},
   * propagating {@link ControlFlowException} and {@link Error} while logging other failures at debug level.
   *
   * @param target            service instance to invoke on
   * @param methodName        no-argument method name
   * @param failureLogMessage debug log prefix used when invocation fails
   * @return invocation outcome containing resolution/success flags and optional return value
   */
  static @NotNull MethodCallResult invokeNoArg(
      @NotNull Object target,
      @NotNull String methodName,
      @NotNull String failureLogMessage
  ) {
    try {
      Method method = findAccessibleMethod(target.getClass(), methodName);
      if (method == null) {
        return new MethodCallResult(false, false, null);
      }
      return new MethodCallResult(true, true, method.invoke(target));
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof ControlFlowException cfe && cfe instanceof RuntimeException re) {
        throw re;
      }
      if (cause instanceof Error err) {
        throw err;
      }
      LOG.debug(failureLogMessage, e);
      return new MethodCallResult(true, false, null);
    } catch (RuntimeException e) {
      if (e instanceof ControlFlowException) {
        throw e;
      }
      LOG.debug(failureLogMessage, e);
      return new MethodCallResult(true, false, null);
    } catch (Error e) {
      throw e;
    } catch (Throwable t) {
      LOG.debug(failureLogMessage, t);
      return new MethodCallResult(true, false, null);
    }
  }

  private static @Nullable Method findAccessibleMethod(@NotNull Class<?> clazz, @NotNull String methodName) {
    return METHOD_CACHE.get(clazz)
        .computeIfAbsent(methodName, name -> Optional.ofNullable(resolveAccessibleMethod(clazz, name)))
        .orElse(null);
  }

  private static @Nullable Method resolveAccessibleMethod(@NotNull Class<?> clazz, @NotNull String methodName) {
    for (Class<?> cur = clazz; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
      for (Class<?> iface : cur.getInterfaces()) {
        Method ifaceMethod = findPublicInterfaceMethod(iface, methodName);
        if (ifaceMethod != null) {
          return ifaceMethod;
        }
      }
      if (isPubliclyAccessible(cur)) {
        try {
          Method method = cur.getMethod(methodName);
          if (isPubliclyAccessible(method.getDeclaringClass()) || method.trySetAccessible()) {
            return method;
          }
        } catch (NoSuchMethodException | SecurityException ignored) {
        }
      }
    }
    try {
      Method method = clazz.getMethod(methodName);
      if (Modifier.isPublic(method.getModifiers()) && method.trySetAccessible()) {
        return method;
      }
    } catch (NoSuchMethodException | SecurityException ignored) {
    }
    return null;
  }

  private static @Nullable Method findPublicInterfaceMethod(@NotNull Class<?> iface, @NotNull String methodName) {
    if (isPubliclyAccessible(iface)) {
      try {
        Method method = iface.getMethod(methodName);
        if (isPubliclyAccessible(method.getDeclaringClass()) || method.trySetAccessible()) {
          return method;
        }
      } catch (NoSuchMethodException | SecurityException ignored) {
      }
    }
    for (Class<?> superIface : iface.getInterfaces()) {
      Method found = findPublicInterfaceMethod(superIface, methodName);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  private static boolean isPubliclyAccessible(@NotNull Class<?> type) {
    Module module = type.getModule();
    if (module.isNamed() && !module.isExported(type.getPackageName(), JetBrainsMcpReflector.class.getModule())) {
      return false;
    }
    for (Class<?> cur = type; cur != null; cur = cur.getEnclosingClass()) {
      if (!Modifier.isPublic(cur.getModifiers())) {
        return false;
      }
    }
    return true;
  }
}
