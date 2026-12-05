package com.cognitanexus.core.catalog.application;

import com.cognitanexus.core.catalog.infrastructure.FullTextLinkMapper;
import com.cognitanexus.core.platform.security.ActorContext;
import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class FullTextLinkService {

  private final FullTextLinkMapper links;
  private final Set<String> hosts;
  private final Set<String> licenses;

  public FullTextLinkService(
      FullTextLinkMapper links,
      @Value("${cn.catalog.full-text.allowed-hosts:}") String hosts,
      @Value("${cn.catalog.full-text.allowed-licenses:}") String licenses) {
    this.links = links;
    this.hosts = allowlist(hosts);
    this.licenses = allowlist(licenses);
  }

  public URI resolve(ActorContext actor, String achievementId) {
    if (!signedIn(actor)) {
      throw new BusinessException(ErrorCode.AUTH_REQUIRED, "请先登录");
    }
    return approvedLink(achievementId).orElseThrow(FullTextLinkService::unavailable);
  }

  public boolean available(ActorContext actor, String achievementId) {
    return signedIn(actor) && approvedLink(achievementId).isPresent();
  }

  private static boolean signedIn(ActorContext actor) {
    return actor != null && actor.accountId() != null;
  }

  private Optional<URI> approvedLink(String achievementId) {
    if (hosts.isEmpty() || licenses.isEmpty()) {
      return Optional.empty();
    }
    return links.listCurrent(achievementId).stream()
        .filter(link -> licenses.contains(link.license().strip().toLowerCase(Locale.ROOT)))
        .map(link -> approvedUri(link.url()))
        .filter(Objects::nonNull)
        .findFirst();
  }

  private URI approvedUri(String raw) {
    if (raw.length() > 2048) {
      return null;
    }
    try {
      URI uri = URI.create(raw);
      String host = uri.getHost();
      if (!"https".equalsIgnoreCase(uri.getScheme())
          || host == null
          || uri.getRawUserInfo() != null
          || (uri.getPort() != -1 && uri.getPort() != 443)
          || !hosts.contains(host.toLowerCase(Locale.ROOT))) {
        return null;
      }
      return uri;
    } catch (IllegalArgumentException ex) {
      return null;
    }
  }

  private static BusinessException unavailable() {
    return BusinessException.notFound("当前成果没有可用的授权全文链接");
  }

  private static Set<String> allowlist(String value) {
    return Arrays.stream(value.split(","))
        .map(String::strip)
        .filter(entry -> !entry.isEmpty())
        .map(entry -> entry.toLowerCase(Locale.ROOT))
        .collect(Collectors.toUnmodifiableSet());
  }
}
