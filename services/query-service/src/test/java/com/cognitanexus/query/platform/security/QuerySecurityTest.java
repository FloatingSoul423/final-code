package com.cognitanexus.query.platform.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class QuerySecurityTest {

  @Test
  void rejectsEmptyConfiguredAndSuppliedTokens() {
    assertThat(QuerySecurity.constantTimeEquals("", "")).isFalse();
    assertThat(QuerySecurity.constantTimeEquals("configured", "")).isFalse();
    assertThat(QuerySecurity.constantTimeEquals("configured", "different")).isFalse();
    assertThat(QuerySecurity.constantTimeEquals("configured", "configured")).isTrue();
  }
}
