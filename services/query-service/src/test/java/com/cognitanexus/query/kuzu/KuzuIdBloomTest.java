package com.cognitanexus.query.kuzu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

class KuzuIdBloomTest {

  @Test
  void onlyAnExplicitNegativeForTheRequestedVersionSkipsTheIndex() {
    var redis = mock(StringRedisTemplate.class);
    var filter = new KuzuIdBloom(redis);
    var key = List.of("cn:query:kuzu:bloom:v1:fixture:3");
    when(redis.execute(any(), eq(key), eq("3128432319"), eq("2399260650")))
        .thenReturn(0L, 1L, null);

    assertThat(filter.definitelyAbsent("fixture", 3, "abc")).isTrue();
    assertThat(filter.definitelyAbsent("fixture", 3, "abc")).isFalse();
    assertThat(filter.definitelyAbsent("fixture", 3, "abc")).isFalse();
    assertThat(filter.definitelyAbsent("fixture", 4, "abc")).isFalse();
  }

  @Test
  void disabledOrDownRedisAllowsNativeLookup() {
    assertThat(new KuzuIdBloom(null).definitelyAbsent("fixture", 3, "abc")).isFalse();
    var redis = mock(StringRedisTemplate.class);
    var key = List.of("cn:query:kuzu:bloom:v1:fixture:3");
    when(redis.execute(any(), eq(key), eq("3128432319"), eq("2399260650")))
        .thenThrow(new RedisConnectionFailureException("fixture unavailable"));
    var filter = new KuzuIdBloom(redis);

    assertThat(filter.definitelyAbsent("fixture", 3, "abc")).isFalse();
    assertThat(filter.definitelyAbsent("fixture", 3, "abc")).isFalse();
    verify(redis, times(1)).execute(any(), eq(key), eq("3128432319"), eq("2399260650"));
  }
}
