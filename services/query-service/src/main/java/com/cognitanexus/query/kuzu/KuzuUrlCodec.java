package com.cognitanexus.query.kuzu;

import java.util.List;

/**
 * 开放全文链接的确定性公共前缀压缩编解码器。
 *
 * <p>亿级论文场景下，绝大多数开放全文链接共享少量机构库与出版商前缀（arXiv、PMC、Europe PMC、MDPI、
 * Nature、Frontiers 等）。按最长前缀匹配拆分为 {@code (prefixId, suffix)}，支持零损还原与紧凑单列表示。
 */
public final class KuzuUrlCodec {

  private static final List<String> PREFIXES =
      List.of(
          "",
          "https://arxiv.org/pdf/",
          "https://arxiv.org/abs/",
          "https://pmc.ncbi.nlm.nih.gov/articles/",
          "https://www.ncbi.nlm.nih.gov/pmc/articles/",
          "https://europepmc.org/articles/",
          "https://www.mdpi.com/",
          "https://journals.plos.org/plosone/article/file?id=",
          "https://www.nature.com/articles/",
          "https://www.frontiersin.org/articles/",
          "https://link.springer.com/content/pdf/",
          "https://onlinelibrary.wiley.com/doi/pdfdirect/",
          "https://aclanthology.org/",
          "https://proceedings.mlr.press/",
          "https://openreview.net/pdf?id=",
          "https://hal.science/",
          "https://zenodo.org/records/",
          "https://doi.org/",
          "https://");

  private KuzuUrlCodec() {}

  public static Encoded encode(String url) {
    if (url == null || url.isEmpty()) {
      return new Encoded(0, "");
    }
    int bestId = 0;
    int bestLen = 0;
    for (int i = 1; i < PREFIXES.size(); i++) {
      String prefix = PREFIXES.get(i);
      if (url.startsWith(prefix) && prefix.length() > bestLen) {
        bestId = i;
        bestLen = prefix.length();
      }
    }
    return new Encoded(bestId, url.substring(bestLen));
  }

  public static String decode(int prefixId, String suffix) {
    if (suffix == null) {
      return null;
    }
    if (prefixId < 0 || prefixId >= PREFIXES.size()) {
      throw new IllegalArgumentException("Unknown URL prefix id: " + prefixId);
    }
    if (prefixId == 0 && suffix.isEmpty()) {
      return "";
    }
    return PREFIXES.get(prefixId) + suffix;
  }

  /** 单列紧凑编码：匹配公共前缀时写 {@code @<id>:<suffix>}；原始字面量若以 {@code @} 开头则转义为 {@code @@}。 */
  public static String encodeCompact(String url) {
    if (url == null) {
      return null;
    }
    Encoded encoded = encode(url);
    if (encoded.prefixId() > 0) {
      return "@" + encoded.prefixId() + ":" + encoded.suffix();
    }
    return url.startsWith("@") ? "@" + url : url;
  }

  public static String decodeCompact(String compact) {
    if (compact == null) {
      return null;
    }
    if (!compact.startsWith("@")) {
      return compact;
    }
    if (compact.startsWith("@@")) {
      return compact.substring(1);
    }
    int colon = compact.indexOf(':');
    if (colon <= 1) {
      throw new IllegalArgumentException("Malformed compact URL token");
    }
    int prefixId = Integer.parseInt(compact.substring(1, colon));
    return decode(prefixId, compact.substring(colon + 1));
  }

  public static int dictionarySize() {
    return PREFIXES.size() - 1;
  }

  /** 根据规范外部来源标识确定性推导权威来源主页（不编造缺失链接）。 */
  static SourceLink deriveSource(String workId) {
    if (workId == null || workId.isBlank()) {
      return null;
    }
    int sep = workId.indexOf(':');
    if (sep <= 0 || sep >= workId.length() - 1) {
      return null;
    }
    String prefix = workId.substring(0, sep).trim().toUpperCase(java.util.Locale.ROOT);
    String suffix = workId.substring(sep + 1).trim();
    if (suffix.isEmpty()) {
      return null;
    }
    return switch (prefix) {
      case "OPENALEX" ->
          new SourceLink(
              "OpenAlex",
              suffix.startsWith("https://") ? suffix : "https://openalex.org/" + suffix);
      case "DOI" ->
          new SourceLink(
              "DOI", suffix.startsWith("https://") ? suffix : "https://doi.org/" + suffix);
      case "CROSSREF" ->
          suffix.startsWith("10.") ? new SourceLink("Crossref", "https://doi.org/" + suffix) : null;
      case "ARXIV" ->
          new SourceLink(
              "arXiv", suffix.startsWith("https://") ? suffix : "https://arxiv.org/abs/" + suffix);
      case "DBLP" ->
          new SourceLink(
              "DBLP", suffix.startsWith("https://") ? suffix : "https://dblp.org/rec/" + suffix);
      default -> null;
    };
  }

  record SourceLink(String sourceName, String sourceUrl) {}

  public record Encoded(int prefixId, String suffix) {}
}
