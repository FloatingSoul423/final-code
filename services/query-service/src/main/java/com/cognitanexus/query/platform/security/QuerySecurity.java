package com.cognitanexus.query.platform.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** 服务身份与内部端点的公共常量。 */
public final class QuerySecurity {

  public static final String SERVICE_NAME = "query";
  public static final String HEADER_SERVICE_NAME = "X-Service-Name";
  public static final String HEADER_SERVICE_TOKEN = "X-Service-Token";

  /** 公开查询的服务端并发上限，用于缓存不可用时的回源保护。 */
  public static final int PUBLIC_FALLBACK_CONCURRENCY = 16;

  private QuerySecurity() {}

  /**
   * 恒定时间比较。
   *
   * <p>依据：架构 V0.2 §10.2。使用 JDK 的固定时间比较，非空期望值放在第一个参数。
   */
  public static boolean constantTimeEquals(String expected, String actual) {
    if (expected == null || expected.isBlank() || actual == null) {
      return false;
    }
    return MessageDigest.isEqual(
        expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
  }
}
