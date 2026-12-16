package com.cognitanexus.query.consistency;

import com.cognitanexus.query.corelink.CoreInternalClient;
import com.cognitanexus.query.corelink.CoreInternalClient.PublicBarrier;
import com.cognitanexus.query.corelink.CoreLinkProperties;
import com.cognitanexus.query.platform.web.TraceIdHolder;
import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 合并尚未发出的权威水位读取。请求只加入当前待发批次，已发出的批次不再接收任何请求。 */
@Component
class PublicBarrierBatcher {
  private final CoreInternalClient core;
  private final boolean batchingEnabled;
  private final long timeoutMillis;
  private final ExecutorService worker =
      Executors.newSingleThreadExecutor(
          Thread.ofPlatform().daemon().name("public-barrier").factory());
  private CompletableFuture<PublicBarrier> pending;

  PublicBarrierBatcher(
      CoreInternalClient core,
      CoreLinkProperties properties,
      @Value("${cn.core.barrier-batching-enabled:true}") boolean batchingEnabled) {
    this.core = core;
    this.batchingEnabled = batchingEnabled;
    timeoutMillis = properties.connectTimeout().plus(properties.requestTimeout()).toMillis();
  }

  PublicBarrier read() {
    if (!batchingEnabled) {
      return core.readBarrier();
    }
    try {
      return enqueue().get(timeoutMillis, TimeUnit.MILLISECONDS);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw unavailable("等待权威公开水位时被中断");
    } catch (TimeoutException ex) {
      throw unavailable("等待权威公开水位超时");
    } catch (ExecutionException ex) {
      if (ex.getCause() instanceof BusinessException failure) {
        throw failure;
      }
      throw unavailable("无法读取权威公开水位");
    }
  }

  synchronized CompletableFuture<PublicBarrier> enqueue() {
    if (worker.isShutdown()) {
      throw unavailable("公开水位校验正在停止");
    }
    if (pending == null) {
      var batch = new CompletableFuture<PublicBarrier>();
      String traceId = TraceIdHolder.current();
      pending = batch;
      worker.execute(() -> readBatch(batch, traceId));
    }
    return pending;
  }

  private void readBatch(CompletableFuture<PublicBarrier> batch, String traceId) {
    synchronized (this) {
      if (batch.isDone()) {
        return;
      }
      pending = null;
    }
    // 后续请求只进入下一批，不能复用一次可能在撤权前已取到结果的 RPC。
    TraceIdHolder.set(traceId);
    try {
      batch.complete(core.readBarrier());
    } catch (RuntimeException ex) {
      batch.completeExceptionally(ex);
    } finally {
      TraceIdHolder.clear();
    }
  }

  @PreDestroy
  synchronized void close() {
    worker.shutdownNow();
    if (pending != null) {
      pending.completeExceptionally(unavailable("公开水位校验正在停止"));
      pending = null;
    }
  }

  private static BusinessException unavailable(String message) {
    return new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, message);
  }
}
