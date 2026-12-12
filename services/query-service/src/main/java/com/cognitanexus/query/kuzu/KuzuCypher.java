package com.cognitanexus.query.kuzu;

import com.ladybugdb.Connection;
import com.ladybugdb.DataType;
import com.ladybugdb.DataTypeID;
import com.ladybugdb.LbugList;
import com.ladybugdb.QueryResult;
import com.ladybugdb.Value;
import java.nio.file.Path;
import java.util.Collection;

final class KuzuCypher {

  private KuzuCypher() {}

  static void run(Connection connection, String statement) {
    try (var result = connection.query(statement)) {
      check(result);
    }
  }

  static void check(QueryResult result) {
    if (!result.isSuccess()) {
      throw new IllegalStateException(result.getErrorMessage());
    }
  }

  static long count(Connection connection, String match) {
    try (var result = connection.query(match + " RETURN count(*)")) {
      check(result);
      try (var row = result.getNext();
          var value = row.getValue(0)) {
        return value.getValue();
      }
    }
  }

  // COPY 路径只能是本地输入文件，不能作为 Cypher 语句拼接任意字符串。
  static String fileLiteral(Path path) {
    String value = path.toAbsolutePath().toString();
    if (path.getFileSystem().getSeparator().equals("\\")) {
      value = value.replace('\\', '/');
    }
    return quote(value);
  }

  static String quote(String value) {
    return "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'";
  }

  static LbugList strings(Collection<String> strings) {
    if (strings.isEmpty()) {
      try (var stringType = new DataType(DataTypeID.STRING)) {
        return new LbugList(stringType, 0);
      }
    }
    Value[] values = strings.stream().map(Value::new).toArray(Value[]::new);
    try {
      return new LbugList(values);
    } finally {
      for (Value value : values) {
        value.close();
      }
    }
  }
}
