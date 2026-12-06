package com.cognitanexus.core.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.cognitanexus.core.catalog.infrastructure.FullTextLinkMapper;
import com.cognitanexus.core.catalog.infrastructure.FullTextLinkMapper.Candidate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = {
      "spring.session.store-type=none",
      "cn.outbox.dispatcher-enabled=false",
      "cn.bootstrap.platform-admin-username=it-admin"
    })
@Transactional
class FullTextLinkMapperIT {

  private static final String SOURCE = "it-full-text-source";
  private static final String PAPER = "it-full-text-paper";
  private static final String ALLOWLIST =
      "[\"fullTextUrl\",\"fullTextLicense\",\"fullTextOpenAccess\"]";

  @Autowired private FullTextLinkMapper links;
  @Autowired private JdbcTemplate jdbc;

  @DynamicPropertySource
  static void migrateIsolatedDatabase(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", () -> PostgresTestDatabase.DEFAULT_URL);
    registry.add("spring.datasource.username", () -> "postgres");
    registry.add("spring.datasource.password", () -> "postgres_it");
    registry.add("spring.flyway.url", () -> PostgresTestDatabase.DEFAULT_URL);
    registry.add("spring.flyway.user", () -> "postgres");
    registry.add("spring.flyway.password", () -> "postgres_it");
  }

  @Test
  void validatesVisibilityLicenseFieldsAndLatestOriginVersion() {
    jdbc.update(
        """
        INSERT INTO raw_source_config(id, source_code, display_name, license_scope, base_url, allowed_fields)
        VALUES (?, ?, 'Full-text fixture', 'CC-BY-4.0', 'https://papers.example', CAST(? AS jsonb))
        """,
        SOURCE,
        SOURCE,
        ALLOWLIST);
    jdbc.update(
        """
        INSERT INTO core_achievement(id, type, title, title_norm, data_nature, visibility, effective_status)
        VALUES (?, 'PAPER', 'Fixture', 'fixture', 'SIMULATED', 'PUBLIC', 'EFFECTIVE')
        """,
        PAPER);
    attach("one", 1, "true");
    var licensed = new Candidate("https://papers.example/article", "CC-BY-4.0");
    assertThat(links.listCurrent(PAPER)).containsExactly(licensed);

    jdbc.update("UPDATE core_achievement SET visibility = 'RESTRICTED' WHERE id = ?", PAPER);
    assertThat(links.listCurrent(PAPER)).isEmpty();
    jdbc.update("UPDATE core_achievement SET visibility = 'PUBLIC' WHERE id = ?", PAPER);

    jdbc.update(
        "UPDATE raw_source_config SET display_license_status = 'REVOKED',"
            + " display_license_changed_at = now() WHERE id = ?",
        SOURCE);
    assertThat(links.listCurrent(PAPER)).isEmpty();
    jdbc.update(
        "UPDATE raw_source_config SET display_license_status = 'GRANTED',"
            + " allowed_fields = '[]' WHERE id = ?",
        SOURCE);
    assertThat(links.listCurrent(PAPER)).isEmpty();
    jdbc.update(
        "UPDATE raw_source_config SET allowed_fields = CAST(? AS jsonb) WHERE id = ?",
        ALLOWLIST,
        SOURCE);

    attach("two", 2, "\"true\"");
    assertThat(links.listCurrent(PAPER)).isEmpty();
    attach("three", 3, "true");
    assertThat(links.listCurrent(PAPER)).containsExactly(licensed);
    attach("four", 4, "false");
    assertThat(links.listCurrent(PAPER)).isEmpty();
  }

  private void attach(String version, long revision, String openAccess) {
    String record = SOURCE + "-" + version;
    String payload =
        """
        {"fullTextOpenAccess": %s, "fullTextUrl": "https://papers.example/article", "fullTextLicense": "CC-BY-4.0"}
        """
            .formatted(openAccess);
    jdbc.update(
        """
        INSERT INTO raw_source_record(id, source_id, source_record_id, content_fingerprint,
            payload, data_nature, fetched_at, catalog_revision)
        VALUES (?, ?, 'article', ?, CAST(? AS jsonb), 'SIMULATED', now(), ?)
        """,
        record,
        SOURCE,
        version,
        payload,
        revision);
    jdbc.update(
        """
        INSERT INTO core_achievement_source(id, achievement_id, source_record_id, source_id, received_at)
        VALUES (?, ?, ?, ?, now())
        """,
        record,
        PAPER,
        record,
        SOURCE);
  }
}
