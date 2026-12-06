package com.cognitanexus.core.portal.application;

import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * OCI / S3 兼容对象存储轻量客户端（Path-Style + AWS SigV4）。
 *
 * <p>依据：docs/ops/oracle-object-storage.md。只使用 JDK 21 标准库 {@link HttpClient} 与 HMAC-SHA256，
 * 不引入重型云厂商 SDK；所有对象通过核心服务鉴权后读写，绝不对外签发长期公开链接。
 */
@Component
public class S3ObjectStore {

  private static final Logger log = LoggerFactory.getLogger(S3ObjectStore.class);
  private static final DateTimeFormatter AMZ_DATE =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
  private static final DateTimeFormatter DATE_STAMP =
      DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
  private static final HexFormat HEX = HexFormat.of();

  private final boolean enabled;
  private final URI endpoint;
  private final String region;
  private final String bucket;
  private final String accessKey;
  private final String secretKey;
  private final String proofsPrefix;
  private final Duration requestTimeout;
  private final HttpClient http;
  private final Clock clock;

  @Autowired
  public S3ObjectStore(
      @Value("${cn.storage.s3.enabled:false}") boolean enabled,
      @Value("${cn.storage.s3.endpoint:}") String endpoint,
      @Value("${cn.storage.s3.region:}") String region,
      @Value("${cn.storage.s3.bucket:}") String bucket,
      @Value("${cn.storage.s3.access-key:}") String accessKey,
      @Value("${cn.storage.s3.secret-key:}") String secretKey,
      @Value("${cn.storage.s3.proofs-prefix:proofs}") String proofsPrefix,
      @Value("${cn.storage.s3.timeout-ms:15000}") long timeoutMs) {
    this(
        enabled,
        endpoint,
        region,
        bucket,
        accessKey,
        secretKey,
        proofsPrefix,
        Duration.ofMillis(Math.max(timeoutMs, 1000)),
        Clock.systemUTC());
  }

  S3ObjectStore(
      boolean enabled,
      String endpoint,
      String region,
      String bucket,
      String accessKey,
      String secretKey,
      String proofsPrefix,
      Duration requestTimeout,
      Clock clock) {
    this.enabled = enabled;
    this.region = region == null ? "" : region.strip();
    this.bucket = bucket == null ? "" : bucket.strip();
    this.accessKey = accessKey == null ? "" : accessKey.strip();
    this.secretKey = secretKey == null ? "" : secretKey.strip();
    this.proofsPrefix = normalizePrefix(proofsPrefix);
    this.requestTimeout = requestTimeout;
    this.clock = clock;
    if (!enabled) {
      this.endpoint = null;
      this.http = null;
      return;
    }
    if (endpoint == null
        || endpoint.isBlank()
        || this.region.isEmpty()
        || this.bucket.isEmpty()
        || this.accessKey.isEmpty()
        || this.secretKey.isEmpty()) {
      throw new IllegalArgumentException(
          "启用 S3 存储时必须配置 S3_ENDPOINT、S3_REGION、S3_BUCKET、S3_ACCESS_KEY 与 S3_SECRET_KEY");
    }
    URI parsed = URI.create(endpoint.strip().replaceAll("/+$", ""));
    String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase(Locale.ROOT);
    String host = parsed.getHost() == null ? "" : parsed.getHost().toLowerCase(Locale.ROOT);
    boolean loopback = "127.0.0.1".equals(host) || "localhost".equals(host);
    if (!"https".equals(scheme) && !("http".equals(scheme) && loopback)) {
      throw new IllegalArgumentException("S3 endpoint 必须使用 HTTPS（本机测试允许 loopback HTTP）");
    }
    this.endpoint = parsed;
    this.http =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
  }

  public boolean enabled() {
    return enabled;
  }

  public String proofKey(String fileRef) {
    return proofsPrefix.isEmpty() ? fileRef : proofsPrefix + "/" + fileRef;
  }

  public void putObject(String key, byte[] content, String contentType) {
    ensureEnabled();
    HttpRequest request =
        signedRequest(
            "PUT",
            key,
            content,
            contentType == null || contentType.isBlank()
                ? "application/octet-stream"
                : contentType);
    HttpResponse<byte[]> response = send(request, "上传对象");
    if (response.statusCode() < 200 || response.statusCode() >= 300) {
      log.error("S3 PUT 失败 key={} status={}", key, response.statusCode());
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "对象存储写入失败，请稍后重试");
    }
  }

  public Optional<byte[]> getObject(String key) {
    ensureEnabled();
    HttpRequest request = signedRequest("GET", key, new byte[0], null);
    HttpResponse<byte[]> response = send(request, "读取对象");
    if (response.statusCode() == 404) {
      return Optional.empty();
    }
    if (response.statusCode() < 200 || response.statusCode() >= 300) {
      log.error("S3 GET 失败 key={} status={}", key, response.statusCode());
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "对象存储读取失败，请稍后重试");
    }
    return Optional.of(response.body());
  }

  public boolean deleteObject(String key) {
    ensureEnabled();
    HttpRequest request = signedRequest("DELETE", key, new byte[0], null);
    HttpResponse<byte[]> response = send(request, "删除对象");
    if (response.statusCode() == 404) {
      return false;
    }
    if (response.statusCode() < 200 || response.statusCode() >= 300) {
      log.error("S3 DELETE 失败 key={} status={}", key, response.statusCode());
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "对象存储删除失败，请稍后重试");
    }
    return true;
  }

  private HttpResponse<byte[]> send(HttpRequest request, String action) {
    try {
      return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
    } catch (IOException ex) {
      log.error("S3 {} 网络异常: {}", action, ex.getMessage());
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "对象存储暂不可用，请稍后重试");
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "对象存储请求被中断");
    }
  }

  private HttpRequest signedRequest(String method, String key, byte[] payload, String contentType) {
    String canonicalUri = canonicalPath(bucket, key);
    URI target = URI.create(endpoint.toString() + canonicalUri);
    String hostHeader =
        endpoint.getPort() == -1
            ? endpoint.getHost()
            : endpoint.getHost() + ":" + endpoint.getPort();
    var now = clock.instant();
    String amzDate = AMZ_DATE.format(now);
    String dateStamp = DATE_STAMP.format(now);
    String payloadHash = sha256Hex(payload);

    StringBuilder canonicalHeaders = new StringBuilder();
    String signedHeaders;
    if (contentType != null) {
      canonicalHeaders
          .append("content-type:")
          .append(contentType.strip())
          .append('\n')
          .append("host:")
          .append(hostHeader)
          .append('\n')
          .append("x-amz-content-sha256:")
          .append(payloadHash)
          .append('\n')
          .append("x-amz-date:")
          .append(amzDate)
          .append('\n');
      signedHeaders = "content-type;host;x-amz-content-sha256;x-amz-date";
    } else {
      canonicalHeaders
          .append("host:")
          .append(hostHeader)
          .append('\n')
          .append("x-amz-content-sha256:")
          .append(payloadHash)
          .append('\n')
          .append("x-amz-date:")
          .append(amzDate)
          .append('\n');
      signedHeaders = "host;x-amz-content-sha256;x-amz-date";
    }

    String canonicalRequest =
        method
            + "\n"
            + canonicalUri
            + "\n\n"
            + canonicalHeaders
            + "\n"
            + signedHeaders
            + "\n"
            + payloadHash;
    String scope = dateStamp + "/" + region + "/s3/aws4_request";
    String stringToSign =
        "AWS4-HMAC-SHA256\n"
            + amzDate
            + "\n"
            + scope
            + "\n"
            + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));
    String signature = HEX.formatHex(hmacSha256(signingKey(dateStamp), stringToSign));
    String authorization =
        "AWS4-HMAC-SHA256 Credential="
            + accessKey
            + "/"
            + scope
            + ", SignedHeaders="
            + signedHeaders
            + ", Signature="
            + signature;

    HttpRequest.Builder builder =
        HttpRequest.newBuilder(target)
            .timeout(requestTimeout)
            .header("x-amz-date", amzDate)
            .header("x-amz-content-sha256", payloadHash)
            .header("Authorization", authorization);
    if (contentType != null) {
      builder.header("Content-Type", contentType.strip());
    }
    return switch (method) {
      case "PUT" -> builder.PUT(HttpRequest.BodyPublishers.ofByteArray(payload)).build();
      case "DELETE" -> builder.DELETE().build();
      default -> builder.GET().build();
    };
  }

  private byte[] signingKey(String dateStamp) {
    byte[] kDate = hmacSha256(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), dateStamp);
    byte[] kRegion = hmacSha256(kDate, region);
    byte[] kService = hmacSha256(kRegion, "s3");
    return hmacSha256(kService, "aws4_request");
  }

  private static byte[] hmacSha256(byte[] key, String data) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    } catch (GeneralSecurityException ex) {
      throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
    }
  }

  private static String sha256Hex(byte[] bytes) {
    try {
      return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (GeneralSecurityException ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }

  private static String canonicalPath(String bucket, String key) {
    String encodedKey =
        Arrays.stream(key.split("/"))
            .filter(segment -> !segment.isEmpty())
            .map(S3ObjectStore::encodeSegment)
            .collect(Collectors.joining("/"));
    return "/" + encodeSegment(bucket) + "/" + encodedKey;
  }

  private static String encodeSegment(String segment) {
    return URLEncoder.encode(segment, StandardCharsets.UTF_8)
        .replace("+", "%20")
        .replace("*", "%2A")
        .replace("%7E", "~");
  }

  private static String normalizePrefix(String prefix) {
    if (prefix == null) {
      return "";
    }
    return prefix.strip().replaceAll("^/+|/+$", "");
  }

  private void ensureEnabled() {
    if (!enabled) {
      throw new IllegalStateException("S3 object storage is disabled");
    }
  }
}
