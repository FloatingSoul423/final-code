// ============================================================================
// CognitaNexus 查询投影图库 (neo4j-query :7689, Neo4j 5 Community 独立实例)
// 归属服务：Query (:8083) 独占读写，低峰期定时增量同步 + 双版本原子切换
// ============================================================================

CREATE CONSTRAINT uq_pub_release_ver IF NOT EXISTS FOR (r:PublishRelease) REQUIRE r.releaseVersion IS UNIQUE;
CREATE CONSTRAINT uq_q_work_key IF NOT EXISTS FOR (w:PubWork) REQUIRE (w.releaseVersion, w.id) IS UNIQUE;
CREATE CONSTRAINT uq_q_scholar_key IF NOT EXISTS FOR (s:PubScholar) REQUIRE (s.releaseVersion, s.id) IS UNIQUE;
CREATE CONSTRAINT uq_q_inst_key IF NOT EXISTS FOR (i:PubInstitution) REQUIRE (i.releaseVersion, i.id) IS UNIQUE;
CREATE CONSTRAINT uq_q_field_key IF NOT EXISTS FOR (f:PubField) REQUIRE (f.releaseVersion, f.id) IS UNIQUE;

// 1. Neo4j 原生全文索引（Lucene 底座，cjk 分析器支持中英文切分）
CREATE FULLTEXT INDEX pub_work_fulltext_idx IF NOT EXISTS
FOR (w:PubWork) ON EACH [w.title, w.keywordsText, w.abstractText]
OPTIONS { indexConfig: { `fulltext.analyzer`: 'cjk', `fulltext.eventually_consistent`: false } };

CREATE FULLTEXT INDEX pub_scholar_fulltext_idx IF NOT EXISTS
FOR (s:PubScholar) ON EACH [s.displayName, s.bio, s.institutionName]
OPTIONS { indexConfig: { `fulltext.analyzer`: 'cjk', `fulltext.eventually_consistent`: false } };

// 2. 属性过滤、分面聚合与二部图参与边索引
CREATE INDEX idx_q_work_filter IF NOT EXISTS FOR (w:PubWork) ON (w.releaseVersion, w.type, w.dataKind, w.year);
CREATE INDEX idx_q_work_updated IF NOT EXISTS FOR (w:PubWork) ON (w.releaseVersion, w.updatedAt);
CREATE INDEX idx_q_part_paper IF NOT EXISTS FOR ()-[r:PARTICIPATED_IN]-() ON (r.releaseVersion, r.workType);
CREATE INDEX idx_q_coauthor_type IF NOT EXISTS FOR ()-[r:COAUTHORED_WITH]-() ON (r.releaseVersion, r.workType);

// 3. IN01 共同论文最短路径：统一采用学者-论文二部图原生最短路径查询
//    1 次学者合作 = 2 跳二部图边，Neo4j 5 要求 shortestPath 下界为 0 或 1，故写作 *1..12（两端均为 :PubScholar，严格二部图路径天然为偶数跳），天然覆盖含 n > 50 在内的全部公开论文，
//    且无需为最短路径预展开 O(n^2) 合作边，路径中的 :PubWork 节点即为每跳的共同论文证据。
// MATCH (s1:PubScholar {releaseVersion: $ver, id: $fromId}),
//       (s2:PubScholar {releaseVersion: $ver, id: $toId}),
//       p = shortestPath((s1)-[:PARTICIPATED_IN*1..12 {releaseVersion: $ver, workType: 'PAPER'}]-(s2))
// WHERE ALL(n IN nodes(p) WHERE (n:PubScholar OR (n:PubWork AND n.type = 'PAPER')))
// RETURN [n IN nodes(p) WHERE n:PubScholar | {id: n.id, name: n.displayName}] AS scholars,
//        [n IN nodes(p) WHERE n:PubWork | {paperId: n.id, title: n.title, year: n.year}] AS evidencePapers;

// 4. 学者 1~2 跳合作网络可视化：对署名学者数 n <= 50 的成果预聚合 :COAUTHORED_WITH 带权边加速渲染；
//    n > 50 的大型团队成果跳过 O(n^2) 预展开，由前端提示并通过二部图按需查阅。
