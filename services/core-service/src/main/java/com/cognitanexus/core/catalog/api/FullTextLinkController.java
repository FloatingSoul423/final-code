package com.cognitanexus.core.catalog.api;

import com.cognitanexus.core.catalog.application.FullTextLinkService;
import com.cognitanexus.core.platform.security.ActorContextHolder;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class FullTextLinkController {

  private final FullTextLinkService links;

  FullTextLinkController(FullTextLinkService links) {
    this.links = links;
  }

  @GetMapping("/api/v1/public/achievements/{achievementId}/full-text")
  public ResponseEntity<Void> redirect(@PathVariable String achievementId) {
    var destination = links.resolve(ActorContextHolder.currentOrNull(), achievementId);
    return ResponseEntity.status(HttpStatus.FOUND)
        .location(destination)
        .cacheControl(CacheControl.noStore())
        .header("Referrer-Policy", "no-referrer")
        .build();
  }
}
