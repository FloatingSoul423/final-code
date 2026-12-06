package com.cognitanexus.query.kuzu;

import org.springframework.jdbc.core.JdbcTemplate;

/** 与 PostgreSQL 的原投影应用事务共用连接。 */
public class KuzuChangeCapture {

  private final JdbcTemplate jdbc;

  KuzuChangeCapture(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public void begin(String generation, long revision) {
    jdbc.queryForObject(
        "SELECT set_config('cn.kuzu_capture_generation', ?, true)", String.class, generation);
    jdbc.queryForObject(
        "SELECT set_config('cn.kuzu_capture_revision', ?, true)",
        String.class,
        Long.toString(revision));
  }

  public void finish(String generation, long revision) {
    jdbc.update(
        "INSERT INTO qry_kuzu_revision (generation, revision) VALUES (?, ?)", generation, revision);
  }
}
