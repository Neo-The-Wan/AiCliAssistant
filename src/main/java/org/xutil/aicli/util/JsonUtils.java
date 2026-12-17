package org.xutil.aicli.util;

import com.google.gson.*;
import org.jetbrains.annotations.*;

import java.util.*;

/**
 * Null-safe, strictly typed extraction helpers for Gson {@link JsonObject} members.
 */
public final class JsonUtils {

  private JsonUtils() {
  }

  private static @Nullable JsonPrimitive optPrimitive(@Nullable JsonObject obj, @NotNull String member) {
    JsonElement elem = obj != null ? obj.get(member) : null;
    return elem != null && elem.isJsonPrimitive() ? elem.getAsJsonPrimitive() : null;
  }

  /**
   * Returns a string member value if present and strictly typed as a JSON string.
   *
   * @param obj    source JSON object, or {@code null}
   * @param member property name to read
   * @return the string value, or {@code null} if missing or not a JSON string
   */
  public static @Nullable String optString(@Nullable JsonObject obj, @NotNull String member) {
    JsonPrimitive p = optPrimitive(obj, member);
    return p != null && p.isString() ? p.getAsString() : null;
  }

  /**
   * Returns an integer member value if present as a numeric JSON primitive convertible to {@code int}.
   *
   * @param obj    source JSON object, or {@code null}
   * @param member property name to read
   * @return the parsed {@link Integer}, or {@code null} if missing or not convertible
   */
  public static @Nullable Integer optInteger(@Nullable JsonObject obj, @NotNull String member) {
    JsonPrimitive p = optPrimitive(obj, member);
    if (p == null || !p.isNumber()) return null;
    try {
      java.math.BigDecimal bd = p.getAsBigDecimal();
      if (bd.signum() == 0) {
        return 0;
      }
      // Reject extreme positive/negative exponents and sub-unit values before intValueExact() scales BigInteger.
      long magnitude = (long) bd.precision() - bd.scale();
      if (magnitude > 11L || bd.scale() < -11 || bd.scale() > 1000 || (bd.scale() > 0 && magnitude < 1L)) {
        return null;
      }
      return bd.intValueExact();
    } catch (NumberFormatException | ArithmeticException ignored) {
      return null;
    }
  }

  /**
   * Returns a boolean member value, falling back to {@code defaultValue} when missing or non-boolean.
   *
   * @param obj          source JSON object, or {@code null}
   * @param member       property name to read
   * @param defaultValue fallback value used when the member is absent or not a JSON boolean
   * @return the boolean property value or {@code defaultValue}
   */
  public static boolean optBoolean(@Nullable JsonObject obj, @NotNull String member, boolean defaultValue) {
    JsonPrimitive p = optPrimitive(obj, member);
    return p != null && p.isBoolean() ? p.getAsBoolean() : defaultValue;
  }

  /**
   * Returns a nested {@link JsonObject} member, or a fresh empty {@link JsonObject} if absent or wrong-typed.
   *
   * @param obj    source JSON object, or {@code null}
   * @param member property name to read
   * @return the nested JSON object or an empty {@link JsonObject}
   */
  public static @NotNull JsonObject optObject(@Nullable JsonObject obj, @NotNull String member) {
    JsonElement elem = obj != null ? obj.get(member) : null;
    return elem != null && elem.isJsonObject() ? elem.getAsJsonObject() : new JsonObject();
  }

  /**
   * Returns an immutable list of non-blank strings from a JSON array member, skipping non-string elements.
   *
   * @param obj    source JSON object, or {@code null}
   * @param member property name to read
   * @return unmodifiable list of non-blank string entries, or an empty list if absent or not an array
   */
  public static @NotNull List<String> optStringList(@Nullable JsonObject obj, @NotNull String member) {
    if (obj == null) return List.of();
    JsonElement elem = obj.get(member);
    if (elem == null || !elem.isJsonArray()) {
      return List.of();
    }
    List<String> values = new ArrayList<>();
    for (JsonElement item : elem.getAsJsonArray()) {
      if (item != null && item.isJsonPrimitive() && item.getAsJsonPrimitive().isString()) {
        String s = item.getAsString();
        if (!s.isBlank()) {
          values.add(s);
        }
      }
    }
    return List.copyOf(values);
  }
}
