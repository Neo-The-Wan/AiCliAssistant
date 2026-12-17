package org.xutil.aicli.action;

import com.intellij.execution.ui.*;
import com.intellij.openapi.diagnostic.*;
import org.jetbrains.annotations.*;

import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.atomic.*;

/**
 * Isolates reflective unwrapping of {@link ExecutionConsole} decorator/wrapper implementations
 * exposing {@code getConsole()} or {@code getConsoleView()} without a shared platform interface.
 */
public final class ConsoleWrapperReflector {

  private static final int MAX_WRAPPER_DEPTH = 4;

  /**
   * Runtime observation state for reflective {@link ExecutionConsole} wrapper unwrapping in the
   * <em>Services</em> tool window.
   *
   * @param unwrappedMatchCount  number of wrapped console matches resolved via {@code getConsole}/{@code getConsoleView}
   * @param lastMatchedClass     class name of the most recently unwrapped console wrapper, or {@code null}
   * @param invocationErrorCount number of reflective getter invocation failures encountered at runtime
   * @param lastErrorClass       class name of the most recent invocation failure, or {@code null}
   */
  public record ConsoleWrapperDiagnostics(
      int unwrappedMatchCount,
      @Nullable String lastMatchedClass,
      int invocationErrorCount,
      @Nullable String lastErrorClass
  ) {
  }

  private static final AtomicReference<ConsoleWrapperDiagnostics> DIAGNOSTICS =
      new AtomicReference<>(new ConsoleWrapperDiagnostics(0, null, 0, null));

  private static final ClassValue<Optional<Method>> INNER_CONSOLE_GETTER = new ClassValue<>() {
    @Override
    protected Optional<Method> computeValue(@NotNull Class<?> type) {
      for (String name : List.of("getConsole", "getConsoleView")) {
        Method resolved = findAccessibleGetter(type, name);
        if (resolved != null) {
          return Optional.of(resolved);
        }
      }
      return Optional.empty();
    }
  };

  private static @Nullable Method findAccessibleGetter(@NotNull Class<?> type, @NotNull String name) {
    try {
      Method m = type.getMethod(name);
      if (isValidConsoleGetter(m)) {
        if (isPubliclyAccessible(m.getDeclaringClass()) || m.trySetAccessible()) {
          return m;
        }
        Method ifaceMethod = findPublicSuperOrInterfaceGetter(type, name);
        if (ifaceMethod != null) {
          return ifaceMethod;
        }
      }
    } catch (NoSuchMethodException | SecurityException ignored) {
      // Try next accessor candidate.
    }
    return null;
  }

  private static @Nullable Method findPublicSuperOrInterfaceGetter(@NotNull Class<?> type, @NotNull String name) {
    for (Class<?> cur = type; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
      for (Class<?> iface : cur.getInterfaces()) {
        Method ifaceMethod = findPublicInterfaceGetter(iface, name);
        if (ifaceMethod != null) {
          return ifaceMethod;
        }
      }
      if (cur != type && isPubliclyAccessible(cur)) {
        try {
          Method m = cur.getMethod(name);
          if (isValidConsoleGetter(m) && (isPubliclyAccessible(m.getDeclaringClass()) || m.trySetAccessible())) {
            return m;
          }
        } catch (NoSuchMethodException | SecurityException ignored) {
        }
      }
    }
    return null;
  }

  private static @Nullable Method findPublicInterfaceGetter(@NotNull Class<?> iface, @NotNull String name) {
    if (isPubliclyAccessible(iface)) {
      try {
        Method m = iface.getMethod(name);
        if (isValidConsoleGetter(m)) {
          return m;
        }
      } catch (NoSuchMethodException ignored) {
      }
    }
    for (Class<?> superIface : iface.getInterfaces()) {
      Method found = findPublicInterfaceGetter(superIface, name);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  private static boolean isPubliclyAccessible(@NotNull Class<?> type) {
    Module module = type.getModule();
    if (module.isNamed() && !module.isExported(type.getPackageName(), ConsoleWrapperReflector.class.getModule())) {
      return false;
    }
    for (Class<?> cur = type; cur != null; cur = cur.getEnclosingClass()) {
      if (!Modifier.isPublic(cur.getModifiers())) {
        return false;
      }
    }
    return true;
  }

  private static boolean isValidConsoleGetter(@NotNull Method method) {
    return !Modifier.isStatic(method.getModifiers())
        && method.getParameterCount() == 0
        && ExecutionConsole.class.isAssignableFrom(method.getReturnType());
  }

  private ConsoleWrapperReflector() {
  }

  /**
   * Returns runtime diagnostics for reflective {@link ExecutionConsole} wrapper unwrapping.
   *
   * @return current runtime observation snapshot
   */
  public static @NotNull ConsoleWrapperDiagnostics diagnostics() {
    return DIAGNOSTICS.get();
  }

  /**
   * Resets recorded wrapper-unwrapping diagnostics between unit tests.
   */
  static void resetDiagnosticsForTest() {
    DIAGNOSTICS.set(new ConsoleWrapperDiagnostics(0, null, 0, null));
  }

  /**
   * Returns {@code true} when {@code execConsole} is {@code targetConsole} directly or wraps it
   * via {@code getConsole()} / {@code getConsoleView()} within {@value #MAX_WRAPPER_DEPTH} checked
   * levels (up to 3 unwrap hops from {@code execConsole}).
   *
   * @param execConsole   outer execution console from a run descriptor, or {@code null}
   * @param targetConsole target console extracted from the action event
   * @return {@code true} if {@code execConsole} matches or wraps {@code targetConsole}
   */
  static boolean consoleMatchesOrWraps(
      @Nullable ExecutionConsole execConsole,
      @NotNull ExecutionConsole targetConsole
  ) {
    ExecutionConsole current = execConsole;
    Set<ExecutionConsole> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    for (int depth = 0; current != null && depth < MAX_WRAPPER_DEPTH && visited.add(current); depth++) {
      if (current == targetConsole) {
        if (depth > 0 && execConsole != null) {
          String label = classLabel(execConsole.getClass());
          DIAGNOSTICS.updateAndGet(prev -> new ConsoleWrapperDiagnostics(
              prev.unwrappedMatchCount() + 1,
              label,
              prev.invocationErrorCount(),
              prev.lastErrorClass()
          ));
        }
        return true;
      }
      if (depth + 1 >= MAX_WRAPPER_DEPTH) {
        return false;
      }
      Optional<Method> getter = INNER_CONSOLE_GETTER.get(current.getClass());
      if (getter.isEmpty()) {
        return false;
      }
      String errorLabel = classLabel(current.getClass());
      try {
        current = getter.get().invoke(current) instanceof ExecutionConsole next ? next : null;
      } catch (RuntimeException e) {
        if (e instanceof ControlFlowException) {
          throw e;
        }
        recordInvocationError(errorLabel);
        return false;
      } catch (IllegalAccessException | InvocationTargetException e) {
        if (e instanceof InvocationTargetException ite
            && ite.getCause() instanceof ControlFlowException cfe
            && cfe instanceof RuntimeException re) {
          throw re;
        }
        recordInvocationError(errorLabel);
        return false;
      }
    }
    return false;
  }

  private static void recordInvocationError(@NotNull String errorLabel) {
    DIAGNOSTICS.updateAndGet(prev -> new ConsoleWrapperDiagnostics(
        prev.unwrappedMatchCount(),
        prev.lastMatchedClass(),
        prev.invocationErrorCount() + 1,
        errorLabel
    ));
  }

  private static @NotNull String classLabel(@NotNull Class<?> type) {
    String simple = type.getSimpleName();
    return simple.isBlank() ? type.getName() : simple;
  }
}
