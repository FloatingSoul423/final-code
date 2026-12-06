package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.platform.util.Digests;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Semaphore;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/** 只有已完整发布、精确绑定快照和修订的位图才能返回否定结果。 */
final class KuzuIdBloom {

  private static final long RETRY_NANOS = Duration.ofSeconds(5).toNanos();
  private static final RedisScript<Long> MEMBERSHIP =
      RedisScript.of(
          """
          local bytes = redis.call('STRLEN', KEYS[1])
          if bytes < 9 or redis.call('GETRANGE', KEYS[1], 0, 7) ~= 'CNBLM001' then return nil end
          local bits = (bytes - 8) * 8
          local first = tonumber(ARGV[1]) % bits
          local step = 1 + tonumber(ARGV[2]) % (bits - 1)
          for n = 0, 6 do
            if redis.call('GETBIT', KEYS[1], 64 + (first + n * step) % bits) == 0 then return 0 end
          end
          return 1
          """,
          Long.class);

  private final StringRedisTemplate redis;
  private final Semaphore permits = new Semaphore(2);
  private volatile long retryAfter = Long.MIN_VALUE;

  KuzuIdBloom(StringRedisTemplate redis) {
    this.redis = redis;
  }

  boolean definitelyAbsent(String snapshot, long revision, String id) {
    if (redis == null || System.nanoTime() < retryAfter || !permits.tryAcquire()) {
      return false;
    }
    try {
      String digest = Digests.sha256Hex(id);
      String first = Long.toString(Long.parseLong(digest.substring(0, 8), 16));
      String second = Long.toString(Long.parseLong(digest.substring(8, 16), 16));
      String key = "cn:query:kuzu:bloom:v1:" + snapshot + ":" + revision;
      return Long.valueOf(0).equals(redis.execute(MEMBERSHIP, List.of(key), first, second));
    } catch (DataAccessException ex) {
      retryAfter = System.nanoTime() + RETRY_NANOS;
      return false;
    } finally {
      permits.release();
    }
  }
}
