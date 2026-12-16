package com.cognitanexus.core.platform.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cognitanexus.core.platform.event.OutboxStore.PublicBarrier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class CommittedPublicBarrierTest {
  private final CatalogRevisionMapper mapper = mock(CatalogRevisionMapper.class);

  @Test
  void singleWriterReadsUseMemoryBetweenCommitsAndReloadAfterCommit() {
    var authority = new AtomicReference<>(new PublicBarrier(10, 8));
    when(mapper.readPublicBarrier()).thenAnswer(ignored -> authority.get());
    var snapshot = new CommittedPublicBarrier(mapper, true);
    assertThat(snapshot.read()).isEqualTo(new PublicBarrier(10, 8));
    assertThat(snapshot.read()).isEqualTo(new PublicBarrier(10, 8));
    verify(mapper).readPublicBarrier();

    TransactionSynchronizationManager.initSynchronization();
    try {
      snapshot.beforeRevisionWrite();
      snapshot.beforeRevisionWrite();
      assertThat(TransactionSynchronizationManager.getSynchronizations()).hasSize(1);
      assertThat(snapshot.read()).isEqualTo(new PublicBarrier(10, 8));
      authority.set(new PublicBarrier(11, 11));
      // A read between the database commit and the callback must already observe revocation.
      assertThat(snapshot.read()).isEqualTo(new PublicBarrier(11, 11));
      complete(TransactionSynchronization.STATUS_COMMITTED);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
    assertThat(snapshot.read()).isEqualTo(new PublicBarrier(11, 11));
    assertThat(snapshot.read()).isEqualTo(new PublicBarrier(11, 11));
    verify(mapper, times(4)).readPublicBarrier();
  }

  @Test
  void rollingBackAllowsTheCommittedVersionToBeCachedAgain() {
    var committed = new PublicBarrier(10, 8);
    when(mapper.readPublicBarrier()).thenReturn(committed);
    var snapshot = new CommittedPublicBarrier(mapper, true);
    assertThat(snapshot.read()).isEqualTo(committed);
    TransactionSynchronizationManager.initSynchronization();
    try {
      snapshot.beforeRevisionWrite();
      complete(TransactionSynchronization.STATUS_ROLLED_BACK);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
    assertThat(snapshot.read()).isEqualTo(committed);
    assertThat(snapshot.read()).isEqualTo(committed);
    verify(mapper, times(2)).readPublicBarrier();
  }

  @Test
  void anOverlappingReadCannotRestoreAnInvalidatedSnapshot() throws Exception {
    var startedReading = new CountDownLatch(1);
    var finishReading = new CountDownLatch(1);
    var old = new PublicBarrier(10, 8);
    var current = new PublicBarrier(11, 11);
    when(mapper.readPublicBarrier())
        .thenAnswer(
            ignored -> {
              startedReading.countDown();
              assertThat(finishReading.await(5, TimeUnit.SECONDS)).isTrue();
              return old;
            })
        .thenReturn(current);
    var snapshot = new CommittedPublicBarrier(mapper, true);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var overlapping = executor.submit(snapshot::read);
      try {
        assertThat(startedReading.await(5, TimeUnit.SECONDS)).isTrue();
        TransactionSynchronizationManager.initSynchronization();
        try {
          snapshot.beforeRevisionWrite();
          complete(TransactionSynchronization.STATUS_COMMITTED);
        } finally {
          TransactionSynchronizationManager.clearSynchronization();
        }
      } finally {
        finishReading.countDown();
      }
      assertThat(overlapping.get(5, TimeUnit.SECONDS)).isEqualTo(old);
      assertThat(snapshot.read()).isEqualTo(current);
      assertThat(snapshot.read()).isEqualTo(current);
      verify(mapper, times(2)).readPublicBarrier();
    }
  }

  @Test
  void sharedDatabaseModeAlwaysReadsTheCurrentPairFromPostgres() {
    when(mapper.readPublicBarrier())
        .thenReturn(new PublicBarrier(10, 8), new PublicBarrier(11, 11));
    var snapshot = new CommittedPublicBarrier(mapper, false);
    assertThat(snapshot.read().requiredPublicRevision()).isEqualTo(8);
    assertThat(snapshot.read().requiredPublicRevision()).isEqualTo(11);
    verify(mapper, times(2)).readPublicBarrier();
  }

  private static void complete(int status) {
    TransactionSynchronizationManager.getSynchronizations()
        .forEach(synchronization -> synchronization.afterCompletion(status));
  }
}
