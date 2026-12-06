package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.platform.scope.DataNatureScope;
import com.cognitanexus.query.platform.util.Digests;
import com.cognitanexus.sharedkernel.BusinessException;
import java.util.Locale;
import java.util.Set;

record KuzuSearchQuery(
    String keyword,
    String nature,
    String kind,
    String topic,
    String organization,
    Integer yearFrom,
    Integer yearTo,
    int limit) {

  private static final Set<String> KINDS = Set.of("PAPER", "PATENT", "PROJECT", "AWARD");

  KuzuSearchQuery(
      String keyword, String nature, String kind, String topic, String organization, int limit) {
    this(keyword, nature, kind, topic, organization, null, null, limit);
  }

  KuzuSearchQuery {
    if (keyword == null
        || keyword.isBlank()
        || keyword.length() > 200
        || limit < 1
        || limit > 100) {
      throw BusinessException.invalidArgument("关键词长度必须在 1 到 200 之间，limit 必须在 1 到 100 之间");
    }
    keyword = keyword.strip();
    nature = DataNatureScope.label(DataNatureScope.normalize(nature));
    kind = optional(kind);
    if (kind != null) {
      kind = kind.toUpperCase(Locale.ROOT);
      if (!KINDS.contains(kind)) {
        throw BusinessException.invalidArgument("未知成果类型");
      }
    }
    topic = optional(topic);
    organization = optional(organization);
    if (invalidYear(yearFrom)
        || invalidYear(yearTo)
        || (yearFrom != null && yearTo != null && yearFrom > yearTo)) {
      throw BusinessException.invalidArgument("起止年份必须在 1 到 9999 之间且顺序有效");
    }
  }

  String digest() {
    return Digests.of(
        hash(keyword),
        nature,
        hash(kind),
        hash(topic),
        hash(organization),
        String.valueOf(yearFrom),
        String.valueOf(yearTo),
        Integer.toString(limit));
  }

  private static boolean invalidYear(Integer year) {
    return year != null && (year < 1 || year > 9999);
  }

  private static String optional(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    if (value.length() > 200) {
      throw BusinessException.invalidArgument("筛选条件长度不能超过 200");
    }
    return value.strip();
  }

  private static String hash(String value) {
    return value == null ? "-" : Digests.sha256Hex(value);
  }
}
