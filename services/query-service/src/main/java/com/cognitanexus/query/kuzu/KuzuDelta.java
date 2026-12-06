package com.cognitanexus.query.kuzu;

import java.util.List;
import java.util.Map;

record KuzuDelta(
    KuzuSnapshotBuilder.Version base,
    KuzuSnapshotBuilder.Version target,
    List<String> affectedWorkIds,
    Map<String, Work> publicWorks,
    Map<String, List<Float>> updatedEmbeddings,
    List<CitationEdge> citations) {

  KuzuDelta(
      KuzuSnapshotBuilder.Version base,
      KuzuSnapshotBuilder.Version target,
      List<String> affectedWorkIds,
      Map<String, Work> publicWorks) {
    this(base, target, affectedWorkIds, publicWorks, Map.of(), List.of());
  }

  KuzuDelta(
      KuzuSnapshotBuilder.Version base,
      KuzuSnapshotBuilder.Version target,
      List<String> affectedWorkIds,
      Map<String, Work> publicWorks,
      Map<String, List<Float>> updatedEmbeddings) {
    this(base, target, affectedWorkIds, publicWorks, updatedEmbeddings, List.of());
  }

  KuzuDelta {
    updatedEmbeddings = updatedEmbeddings == null ? Map.of() : Map.copyOf(updatedEmbeddings);
    citations = citations == null ? List.of() : List.copyOf(citations);
  }

  record CitationEdge(String citingId, String citedId) {}

  record Work(
      String title,
      String abstractText,
      String kind,
      String nature,
      Integer publicationYear,
      List<String> authors,
      List<String> topics,
      List<String> organizations) {}
}
