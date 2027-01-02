#pragma once
#include <QSettings>
#include <QStringList>
#include <QUuid>
#include <algorithm>
#include <utility>
#include <vector>

namespace mydl {
// A single immutable created timestamp per real download during startup.
// QSettings childGroups order is retained for equal/missing/invalid stamps.
inline QStringList startupDownloadIds(QSettings &db) {
  auto ids = db.childGroups();
  ids.removeIf([](const QString &id) { return QUuid(id).isNull(); });
  if (ids.size() < 2)
    return ids;
  struct Row {
    QString id;
    qint64 created;
  };
  std::vector<Row> rows;
  rows.reserve(static_cast<size_t>(ids.size()));
  for (const auto &id : std::as_const(ids))
    rows.push_back({id, db.value(id + "/created").toLongLong()});
  std::stable_sort(rows.begin(), rows.end(),
                   [](const Row &a, const Row &b) { return a.created < b.created; });
  for (qsizetype i = 0; i < ids.size(); ++i)
    ids[i] = std::move(rows[static_cast<size_t>(i)].id);
  return ids;
}
} // namespace mydl
