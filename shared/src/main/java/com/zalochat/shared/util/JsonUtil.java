package com.zalochat.shared.util;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** ObjectMapper dùng chung (thread-safe). Output luôn 1 dòng — hợp NDJSON vì newline trong chuỗi bị escape. */
public final class JsonUtil {

  public static final ObjectMapper MAPPER =
      new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

  private JsonUtil() {}

  public static String toJson(Object o) {
    try {
      return MAPPER.writeValueAsString(o);
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException("Cannot serialize: " + e.getOriginalMessage());
    }
  }

  /** @throws IllegalArgumentException JSON sai cú pháp/kiểu (không kèm nội dung gốc để khỏi lọt dữ liệu nhạy cảm vào log). */
  public static <T> T fromJson(String json, Class<T> type) {
    try {
      return MAPPER.readValue(json, type);
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException("Invalid JSON: " + e.getOriginalMessage());
    }
  }

  public static JsonNode toTree(Object o) {
    return MAPPER.valueToTree(o);
  }

  /** Chuyển payload (JsonNode) sang DTO. */
  public static <T> T convert(JsonNode node, Class<T> type) {
    try {
      return MAPPER.treeToValue(node, type);
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException("Invalid payload: " + e.getOriginalMessage());
    }
  }
}
