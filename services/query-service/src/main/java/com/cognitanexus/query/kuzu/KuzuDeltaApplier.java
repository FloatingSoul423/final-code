package com.cognitanexus.query.kuzu;

import com.ladybugdb.Connection;
import com.ladybugdb.PreparedStatement;
import com.ladybugdb.Value;
import java.util.HashMap;
import java.util.Map;

final class KuzuDeltaApplier {

  private KuzuDeltaApplier() {}

  static void apply(Connection connection, KuzuDelta batch, boolean scopes) {
    KuzuCypher.run(connection, "BEGIN TRANSACTION");
    if (!batch.base().equals(KuzuSnapshotBuilder.readVersion(connection))) {
      throw new IllegalStateException("Kuzu revision changed before replay");
    }
    boolean years = KuzuSnapshotBuilder.hasSearchYears(connection);
    boolean hasCitations = KuzuSnapshotBuilder.hasCitations(connection);
    try (var remove = connection.prepare("MATCH (w:Work {id: $id}) DETACH DELETE w");
        var insert = connection.prepare(insertion(scopes, years));
        var attach =
            connection.prepare(
                """
                UNWIND $authors AS authorId
                MERGE (s:Scholar {id: authorId})
                WITH s
                MATCH (w:Work {id: $id})
                CREATE (s)-[:Authored]->(w)
                """)) {
      for (String id : batch.affectedWorkIds()) {
        try (var idParameter = new Value(id)) {
          execute(connection, remove, Map.of("id", idParameter));
          var work = batch.publicWorks().get(id);
          if (work != null) {
            insertWork(connection, insert, idParameter, work, scopes, years);
            attachAuthors(connection, attach, idParameter, work);
          }
        }
      }
    }
    if (hasCitations && !batch.citations().isEmpty()) {
      attachCitations(connection, batch);
    }
    KuzuVectorIndex.applyDelta(connection, batch);
    try (var advance =
            connection.prepare(
                "MATCH (m:ProjectionMeta {id: 'public'}) SET m.revision = $revision");
        var revision = new Value(batch.target().revision())) {
      execute(connection, advance, Map.of("revision", revision));
    }
    KuzuCypher.run(connection, "COMMIT");
  }

  private static String insertion(boolean scopes, boolean years) {
    String properties =
        "id:$id, title:$title, abstract_text:$abstractText, kind:$kind, nature:$nature";
    return "CREATE (:Work {"
        + properties
        + (scopes ? ", topic_ids:$topics, organizations:$organizations" : "")
        + (years ? ", publication_year:$year" : "")
        + "})";
  }

  private static void insertWork(
      Connection connection,
      PreparedStatement statement,
      Value id,
      KuzuDelta.Work work,
      boolean scopes,
      boolean years) {
    try (var title = new Value(work.title());
        var description =
            work.abstractText() == null ? Value.createNull() : new Value(work.abstractText());
        var kind = new Value(work.kind());
        var nature = new Value(work.nature());
        var year =
            work.publicationYear() == null
                ? Value.createNull()
                : new Value(work.publicationYear())) {
      var parameters =
          new HashMap<>(
              Map.of(
                  "id",
                  id,
                  "title",
                  title,
                  "abstractText",
                  description,
                  "kind",
                  kind,
                  "nature",
                  nature));
      if (years) {
        parameters.put("year", year);
      }
      if (scopes) {
        try (var topics = KuzuCypher.strings(work.topics());
            var organizations = KuzuCypher.strings(work.organizations())) {
          parameters.put("topics", topics.getValue());
          parameters.put("organizations", organizations.getValue());
          execute(connection, statement, parameters);
        }
      } else {
        execute(connection, statement, parameters);
      }
    }
  }

  private static void attachAuthors(
      Connection connection, PreparedStatement statement, Value id, KuzuDelta.Work work) {
    if (work.authors().isEmpty()) {
      return;
    }
    try (var authors = KuzuCypher.strings(work.authors())) {
      execute(connection, statement, Map.of("id", id, "authors", authors.getValue()));
    }
  }

  private static void attachCitations(Connection connection, KuzuDelta batch) {
    try (var link =
        connection.prepare(
            """
            MATCH (a:Work {id: $citing}), (b:Work {id: $cited})
            MERGE (a)-[:Cites]->(b)
            """)) {
      for (KuzuDelta.CitationEdge edge : batch.citations()) {
        if (edge == null
            || edge.citingId() == null
            || edge.citedId() == null
            || edge.citingId().equals(edge.citedId())) {
          continue;
        }
        try (var citing = new Value(edge.citingId());
            var cited = new Value(edge.citedId())) {
          execute(connection, link, Map.of("citing", citing, "cited", cited));
        }
      }
    }
  }

  private static void execute(
      Connection connection, PreparedStatement statement, Map<String, Value> parameters) {
    try (var result = connection.execute(statement, parameters)) {
      KuzuCypher.check(result);
    }
  }
}
