package com.cognitanexus.query.corelink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class CorePublicBarrierResponseTest {
  @Test
  void acceptsIntegerRevisionsIncludingAZeroInitialBarrier() {
    assertThat(
            CoreInternalClient.parsePublicBarrier(
                Map.of("catalogRevision", "11", "requiredPublicRevision", 0)))
        .isEqualTo(new CoreInternalClient.PublicBarrier(11, 0));
  }

  @ParameterizedTest
  @MethodSource("invalidResponses")
  void failsClosedWhenAuthorityDoesNotReturnAValidCommittedPair(Map<String, Object> data) {
    assertThatThrownBy(() -> CoreInternalClient.parsePublicBarrier(data))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
  }

  static Stream<Map<String, Object>> invalidResponses() {
    return Stream.of(
        Map.of("catalogRevision", 11),
        Map.of("catalogRevision", 11, "requiredPublicRevision", "unknown"),
        Map.of("catalogRevision", 11, "requiredPublicRevision", -1),
        Map.of("catalogRevision", 11, "requiredPublicRevision", 12),
        Map.of("catalogRevision", 11, "requiredPublicRevision", 1.5));
  }
}
