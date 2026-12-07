package com.cognitanexus.core.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.cognitanexus.core.platform.event.OutboxEvent;
import com.cognitanexus.core.platform.event.OutboxStore;
import com.cognitanexus.core.platform.event.OutboxStore.PublicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = {
      "spring.session.store-type=none",
      "cn.outbox.dispatcher-enabled=false",
      "cn.outbox.public-barrier-single-writer=true"
    })
class CommittedPublicBarrierIT {
  @Autowired private OutboxStore outbox;
  @Autowired private PlatformTransactionManager transactionManager;

  @DynamicPropertySource
  static void isolatedPostgres(DynamicPropertyRegistry registry) {
    String url = PostgresTestDatabase.DEFAULT_URL;
    if (!url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/core_it")) {
      throw new IllegalStateException("Public barrier IT requires the isolated core_it database");
    }
    registry.add("spring.datasource.url", () -> url);
    registry.add("spring.datasource.username", () -> "postgres");
    registry.add("spring.datasource.password", () -> "postgres_it");
    registry.add("spring.flyway.url", () -> url);
    registry.add("spring.flyway.user", () -> "postgres");
    registry.add("spring.flyway.password", () -> "postgres_it");
  }

  @Test
  void readersObserveCommittedRevisionPairsAcrossCommitAndRollback() {
    var initial = outbox.readPublicBarrier();
    assertThat(outbox.readPublicBarrier()).isSameAs(initial);
    var transaction = new TransactionTemplate(transactionManager);
    try (var reader = Executors.newVirtualThreadPerTaskExecutor()) {
      long revision =
          transaction.execute(
              status -> {
                long next = advanceBarrier();
                assertThat(readOnAnotherThread(reader)).isEqualTo(initial);
                return next;
              });
      var committed = outbox.readPublicBarrier();
      assertThat(committed).isEqualTo(new PublicBarrier(revision, revision));
      assertThat(outbox.readPublicBarrier()).isSameAs(committed);

      transaction.executeWithoutResult(
          status -> {
            assertThat(advanceBarrier()).isEqualTo(revision + 1);
            assertThat(readOnAnotherThread(reader)).isEqualTo(committed);
            status.setRollbackOnly();
          });
      assertThat(outbox.readPublicBarrier()).isEqualTo(committed);
    }
  }

  private long advanceBarrier() {
    long revision =
        outbox.append(
            OutboxEvent.builder("PublicVisibilityTightened", "ACHIEVEMENT", "fixture-barrier"));
    assertThat(outbox.tightenPublicVisibility()).isEqualTo(revision);
    return revision;
  }

  private PublicBarrier readOnAnotherThread(ExecutorService reader) {
    try {
      return reader.submit(outbox::readPublicBarrier).get(5, TimeUnit.SECONDS);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Public barrier read interrupted", ex);
    } catch (Exception ex) {
      throw new AssertionError("Public barrier read did not complete independently", ex);
    }
  }
}
