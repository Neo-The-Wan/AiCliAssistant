package org.xutil.aicli.util;

import com.google.gson.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link JsonUtils}.
 */
class JsonUtilsTest {

  /**
   * Verifies that {@code optBoolean} returns boolean primitives and falls back to {@code defaultValue} otherwise.
   */
  @Test
  void optBooleanFallsBackForMissingOrWrongType() {
    JsonObject obj = JsonParser.parseString("""
        {
          "t": true,
          "f": false,
          "str": "true",
          "num": 1,
          "nil": null
        }
        """).getAsJsonObject();

    assertTrue(JsonUtils.optBoolean(obj, "t", false));
    assertFalse(JsonUtils.optBoolean(obj, "f", true));
    assertTrue(JsonUtils.optBoolean(obj, "str", true));
    assertFalse(JsonUtils.optBoolean(obj, "num", false));
    assertTrue(JsonUtils.optBoolean(obj, "nil", true));
    assertFalse(JsonUtils.optBoolean(obj, "missing", false));
    assertTrue(JsonUtils.optBoolean(null, "t", true));
  }

  /**
   * Verifies that {@code optInteger} parses numeric JSON primitives and ignores non-numeric members.
   */
  @Test
  void optIntegerReturnsOnlyValidIntegers() {
    JsonObject obj = JsonParser.parseString("""
        {
          "pos": 42,
          "neg": -3,
          "zero": 0,
          "exactDecimal": 1.0,
          "fraction": 1.9,
          "overflow": 2147483648,
          "underflow": -2147483649,
          "hugeExp": 1e10000000,
          "tinyExp": 1e-10000000,
          "extremeNegExp": 1e-1000000000,
          "subUnit": 0.5,
          "zeroExp": 0e500,
          "str": "42",
          "bool": true,
          "obj": {},
          "nil": null
        }
        """).getAsJsonObject();

    assertEquals(42, JsonUtils.optInteger(obj, "pos"));
    assertEquals(-3, JsonUtils.optInteger(obj, "neg"));
    assertEquals(0, JsonUtils.optInteger(obj, "zero"));
    assertEquals(1, JsonUtils.optInteger(obj, "exactDecimal"));
    assertNull(JsonUtils.optInteger(obj, "fraction"));
    assertNull(JsonUtils.optInteger(obj, "overflow"));
    assertNull(JsonUtils.optInteger(obj, "underflow"));
    assertNull(JsonUtils.optInteger(obj, "hugeExp"));
    assertNull(JsonUtils.optInteger(obj, "tinyExp"));
    assertNull(JsonUtils.optInteger(obj, "extremeNegExp"));
    assertNull(JsonUtils.optInteger(obj, "subUnit"));
    assertEquals(0, JsonUtils.optInteger(obj, "zeroExp"));
    assertNull(JsonUtils.optInteger(obj, "str"));
    assertNull(JsonUtils.optInteger(obj, "bool"));
    assertNull(JsonUtils.optInteger(obj, "obj"));
    assertNull(JsonUtils.optInteger(obj, "nil"));
    assertNull(JsonUtils.optInteger(obj, "missing"));
    assertNull(JsonUtils.optInteger(null, "pos"));
  }

  /**
   * Verifies that {@code optObject} returns the nested object or an empty {@link JsonObject} fallback.
   */
  @Test
  void optObjectReturnsNestedObjectOrEmptyFallback() {
    JsonObject obj = JsonParser.parseString("""
        {
          "nested": {"a": 1},
          "arr": [1],
          "str": "nope",
          "nil": null
        }
        """).getAsJsonObject();

    assertEquals(1, JsonUtils.optObject(obj, "nested").get("a").getAsInt());
    assertTrue(JsonUtils.optObject(obj, "arr").isEmpty());
    assertTrue(JsonUtils.optObject(obj, "str").isEmpty());
    assertTrue(JsonUtils.optObject(obj, "nil").isEmpty());
    assertTrue(JsonUtils.optObject(obj, "missing").isEmpty());
    assertTrue(JsonUtils.optObject(null, "nested").isEmpty());
  }

  /**
   * Verifies that {@code optStringList} filters blank/non-string items and returns an unmodifiable list.
   */
  @Test
  void optStringListFiltersBlankAndNonStringItems() {
    JsonObject obj = JsonParser.parseString("""
        {
          "items": ["src/A.java", "", "  \t ", 99, false, null, {}, "README.md"],
          "notArray": "src/A.java",
          "nil": null
        }
        """).getAsJsonObject();

    List<String> result = JsonUtils.optStringList(obj, "items");
    assertEquals(List.of("src/A.java", "README.md"), result);
    assertThrows(UnsupportedOperationException.class, () -> result.add("other"));

    assertEquals(List.of(), JsonUtils.optStringList(obj, "notArray"));
    assertEquals(List.of(), JsonUtils.optStringList(obj, "nil"));
    assertEquals(List.of(), JsonUtils.optStringList(obj, "missing"));
    assertEquals(List.of(), JsonUtils.optStringList(null, "items"));
  }

  /**
   * Verifies that {@code optString} accepts JSON strings and rejects all other value types or nulls.
   */
  @Test
  void optStringReturnsOnlyStringPrimitives() {
    JsonObject obj = JsonParser.parseString("""
        {
          "str": "value",
          "empty": "",
          "num": 12,
          "bool": false,
          "arr": ["x"],
          "obj": {},
          "nil": null
        }
        """).getAsJsonObject();

    assertEquals("value", JsonUtils.optString(obj, "str"));
    assertEquals("", JsonUtils.optString(obj, "empty"));
    assertNull(JsonUtils.optString(obj, "num"));
    assertNull(JsonUtils.optString(obj, "bool"));
    assertNull(JsonUtils.optString(obj, "arr"));
    assertNull(JsonUtils.optString(obj, "obj"));
    assertNull(JsonUtils.optString(obj, "nil"));
    assertNull(JsonUtils.optString(obj, "missing"));
    assertNull(JsonUtils.optString(null, "str"));
  }
}
