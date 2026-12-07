package com.cognitanexus.core.platform.event;

import com.cognitanexus.core.platform.event.OutboxStore.PublicBarrier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 仅在明确的单写进程部署中复用已提交水位。写事务开始前清除快照，提交或回滚前由 PG 直接回答。 */
@Component
class CommittedPublicBarrier {
  private final CatalogRevisionMapper mapper;
  private final boolean singleWriter;
  private volatile PublicBarrier cached;
  private long writeEpoch;
  private int writesInFlight;

  CommittedPublicBarrier(
      CatalogRevisionMapper mapper,
      @Value("${cn.outbox.public-barrier-single-writer:false}") boolean singleWriter) {
    this.mapper = mapper;
    this.singleWriter = singleWriter;
  }

  PublicBarrier read() {
    if (!singleWriter || TransactionSynchronizationManager.isActualTransactionActive()) {
      return mapper.readPublicBarrier();
    }
    PublicBarrier snapshot = cached;
    if (snapshot != null) {
      return snapshot;
    }
    long cacheEpoch;
    synchronized (this) {
      if (cached != null) {
        return cached;
      }
      cacheEpoch = writesInFlight == 0 ? writeEpoch : -1;
    }
    snapshot = mapper.readPublicBarrier();
    synchronized (this) {
      // SQL 在锁外执行。读取期间若有事务开始，旧查询结果不能把已清除的快照写回来。
      if (writesInFlight == 0 && writeEpoch == cacheEpoch) {
        cached = snapshot;
      }
    }
    return snapshot;
  }

  void beforeRevisionWrite() {
    if (!singleWriter) {
      return;
    }
    // 同一业务事务可能写多个 Outbox 事件并收紧水位，只登记一次。
    for (var synchronization : TransactionSynchronizationManager.getSynchronizations()) {
      if (synchronization instanceof RevisionWrite write && write.owner == this) {
        return;
      }
    }
    synchronized (this) {
      TransactionSynchronizationManager.registerSynchronization(new RevisionWrite(this));
      writeEpoch++;
      writesInFlight++;
      cached = null;
    }
  }

  private static final class RevisionWrite implements TransactionSynchronization {
    private final CommittedPublicBarrier owner;

    private RevisionWrite(CommittedPublicBarrier owner) {
      this.owner = owner;
    }

    @Override
    public void afterCompletion(int status) {
      synchronized (owner) {
        owner.writesInFlight--;
      }
    }
  }
}
