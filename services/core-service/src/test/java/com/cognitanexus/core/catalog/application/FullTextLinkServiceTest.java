package com.cognitanexus.core.catalog.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.cognitanexus.core.catalog.infrastructure.FullTextLinkMapper;
import com.cognitanexus.core.catalog.infrastructure.FullTextLinkMapper.Candidate;
import com.cognitanexus.core.platform.security.ActorContext;
import com.cognitanexus.sharedkernel.AccountId;
import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import java.net.URI;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class FullTextLinkServiceTest {

  private final FullTextLinkMapper mapper = mock(FullTextLinkMapper.class);
  private final ActorContext actor =
      new ActorContext(new AccountId("acc_user"), "user", "User", Set.of("USER"), 1L);
  private final FullTextLinkService service =
      new FullTextLinkService(mapper, "papers.example, Research.example", "CC-BY-4.0");

  @Test
  void rejectsAnonymousBeforeLookingUpAPaper() {
    assertThatThrownBy(() -> service.resolve(null, "paper"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.AUTH_REQUIRED));
    verifyNoInteractions(mapper);
  }

  @Test
  void usesFirstCandidateWithAnApprovedLicenseAndSafeHttpsDestination() {
    when(mapper.listCurrent("paper"))
        .thenReturn(
            List.of(
                new Candidate("https://papers.example/paywall", "copyright"),
                new Candidate("https://user@papers.example/paper", "cc-by-4.0"),
                new Candidate("http://papers.example/paper", "cc-by-4.0"),
                new Candidate("https://papers.example:444/paper", "cc-by-4.0"),
                new Candidate("https://papers.example.other.example/paper", "cc-by-4.0"),
                new Candidate("https://research.example/paper?id=1", "CC-BY-4.0")));
    assertThat(service.resolve(actor, "paper"))
        .isEqualTo(URI.create("https://research.example/paper?id=1"));
  }

  @Test
  void failsClosedWithoutConfigurationOrQualifiedSource() {
    var disabled = new FullTextLinkService(mapper, "papers.example", "");
    assertThatThrownBy(() -> disabled.resolve(actor, "paper"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    verifyNoInteractions(mapper);

    when(mapper.listCurrent("paper")).thenReturn(List.of());
    assertThatThrownBy(() -> service.resolve(actor, "paper"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
  }
}
