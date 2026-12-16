package com.cognitanexus.query.consistency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cognitanexus.query.corelink.CoreInternalClient;
import com.cognitanexus.query.corelink.CoreInternalClient.PublicBarrier;
import com.cognitanexus.query.corelink.CoreLinkProperties;
import com.cognitanexus.query.projection.application.ProjectionProperties;
import com.cognitanexus.query.projection.application.ProjectionRepositories.InboxStore;
import com.cognitanexus.query.projection.domain.ConsumerProgress;
import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class PublicBarrierBatcherTest {
  private final CoreInternalClient core = mock(CoreInternalClient.class);
  private final CoreLinkProperties properties =
      new CoreLinkProperties(null, null, null, Duration.ofSeconds(1), Duration.ofSeconds(2));

  @Test
  void callersArrivingAfterDispatchShareOnlyTheNextAuthoritativeRead() throws Exception {
    var firstStarted = new CountDownLatch(1);
    var finishFirst = new CountDownLatch(1);
    var authority = new AtomicReference<>(new PublicBarrier(10, 10));
    var calls = new AtomicInteger();
    when(core.readBarrier())
        .thenAnswer(
            ignored -> {
              var snapshot = authority.get();
              if (calls.getAndIncrement() == 0) {
                firstStarted.countDown();
                assertThat(finishFirst.await(5, TimeUnit.SECONDS)).isTrue();
              }
              return snapshot;
            });
    var batcher = new PublicBarrierBatcher(core, properties, true);
    try {
      var first = batcher.enqueue();
      assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
      authority.set(new PublicBarrier(11, 11));
      var late = batcher.enqueue();
      assertThat(late).isNotSameAs(first);
      for (int i = 0; i < 7; i++) {
        assertThat(batcher.enqueue()).isSameAs(late);
      }
      finishFirst.countDown();
      assertThat(first.get(5, TimeUnit.SECONDS).requiredPublicRevision()).isEqualTo(10);
      assertThat(late.get(5, TimeUnit.SECONDS).requiredPublicRevision()).isEqualTo(11);
      verify(core, times(2)).readBarrier();

      // The completed batch cannot serve a subsequent request, even without an intervening write.
      assertThat(batcher.read().requiredPublicRevision()).isEqualTo(11);
      verify(core, times(3)).readBarrier();
    } finally {
      finishFirst.countDown();
      batcher.close();
    }
  }

  @Test
  void publicGuardRejectsStaleProjectionAndUnavailableCoreThenRecovers() {
    when(core.readBarrier())
        .thenReturn(new PublicBarrier(11, 11))
        .thenThrow(new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "fixture failure"))
        .thenReturn(new PublicBarrier(11, 11));
    var inbox = mock(InboxStore.class);
    var projection = mock(ProjectionProperties.class);
    when(projection.consumerId()).thenReturn("query");
    when(inbox.readProgress("query"))
        .thenReturn(new ConsumerProgress("query", "gen", 10, 10, 10, null, null, null))
        .thenReturn(new ConsumerProgress("query", "gen", 11, 11, 11, null, null, null));
    var batcher = new PublicBarrierBatcher(core, properties, true);
    try {
      var guard = new PublicBarrierGuard(core, inbox, projection, batcher);
      assertThatThrownBy(guard::assertPubliclyServed)
          .isInstanceOfSatisfying(
              BusinessException.class,
              ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.VIEW_UPDATING));
      assertThatThrownBy(guard::assertPubliclyServed)
          .isInstanceOfSatisfying(
              BusinessException.class,
              ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
      assertThat(guard.assertPubliclyServed().requiredPublicRevision()).isEqualTo(11);
    } finally {
      batcher.close();
    }
  }

  @Test
  void timesOutRatherThanReusingTheOlderInFlightRead() throws Exception {
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    when(core.readBarrier())
        .thenAnswer(
            ignored -> {
              started.countDown();
              try {
                finish.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "fixture stopped");
              }
              return new PublicBarrier(10, 10);
            });
    var shortTimeout =
        new CoreLinkProperties(null, null, null, Duration.ofMillis(20), Duration.ofMillis(50));
    var batcher = new PublicBarrierBatcher(core, shortTimeout, true);
    try {
      batcher.enqueue();
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      assertThatThrownBy(batcher::read)
          .isInstanceOfSatisfying(
              BusinessException.class,
              ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
    } finally {
      finish.countDown();
      batcher.close();
    }
  }

  @Test
  void administrativeSwitchUsesOneDirectReadPerRequest() {
    when(core.readBarrier()).thenReturn(new PublicBarrier(10, 9), new PublicBarrier(11, 11));
    var batcher = new PublicBarrierBatcher(core, properties, false);
    try {
      assertThat(batcher.read().requiredPublicRevision()).isEqualTo(9);
      assertThat(batcher.read().requiredPublicRevision()).isEqualTo(11);
      verify(core, times(2)).readBarrier();
    } finally {
      batcher.close();
    }
  }
}
