#pragma once
#include <QtCore>
#include <mysync.h>

namespace mydl::remote {
struct Request {
  QByteArray sender, id, url;
  bool operator==(const Request &) const = default;
};
struct State {
  QByteArray account, local;
  QList<QByteArray> peers;
  Request incoming;
  QString message, queued;
};
enum class Action { Refresh, Send, Accept, Decline };

inline bool hex(const QByteArray &s, int size) {
  return s.size() == size && std::all_of(s.begin(), s.end(), [](char c) {
           return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
         });
}
inline bool valid(const QByteArray &raw) {
  if (raw.size() > 4096 ||
      !(raw.startsWith("https://") || raw.startsWith("http://")))
    return false;
  auto text = QString::fromUtf8(raw);
  if (text.toUtf8() != raw)
    return false;
  for (auto c : text.toUcs4())
    if (QChar::category(c) == QChar::Other_Control ||
        QChar::category(c) == QChar::Other_Format)
      return false;
  // The Android URI parser requires an ASCII host.
  for (auto c : QByteArrayView(raw).sliced(raw.indexOf("://") + 3)) {
    if (c == '/' || c == '?' || c == '#')
      break;
    if (c == '@' || c == '%' || static_cast<unsigned char>(c) >= 128)
      return false;
  }
  QUrl url(text, QUrl::StrictMode);
  return url.isValid() && !url.host().isEmpty() && !url.host().contains('_');
}

inline mysync_slice slice(const QByteArray &v) {
  return {reinterpret_cast<const uint8_t *>(v.constData()), size_t(v.size())};
}
inline void check(mysync_status rc) {
  if (rc != MYSYNC_OK)
    throw QString("MySync error %1. Check the connection and refresh.").arg(rc);
}
struct Mailbox {
  mysync_client *client = nullptr;
  const QByteArray resource = "mydl-requests-v1";
  ~Mailbox() {
    if (client)
      mysync_v1_client_free(client);
  }

  State open() {
    if (mysync_v1_abi_version() != 1)
      throw QString("Incompatible MySync version.");
    mysync_identity identity;
    check(mysync_v1_client_open(nullptr, &client, &identity));
    State s;
    s.account = QByteArray(reinterpret_cast<char *>(identity.account), 64);
    s.local = QByteArray(reinterpret_cast<char *>(identity.device), 64);
    mysync_roster *raw;
    check(mysync_v1_roster(client, nullptr, &raw));
    std::unique_ptr<mysync_roster, decltype(&mysync_v1_roster_free)> roster(
        raw, mysync_v1_roster_free);
    for (size_t i = 0; i < mysync_v1_roster_len(raw); ++i) {
      uint8_t id[64];
      check(mysync_v1_roster_id(raw, i, id));
      QByteArray peer(reinterpret_cast<char *>(id), 64);
      if (!hex(peer, 64))
        throw QString("Invalid MySync device.");
      s.peers << peer;
    }
    if (!hex(s.account, 64) || s.peers.removeAll(s.local) != 1)
      throw QString("This device is not linked.");
    check(mysync_v1_resource_register(client, nullptr, slice(resource),
                                      slice("MyDL")));
    return s;
  }

  QByteArray read(const QByteArray &key) {
    mysync_buffer *buf;
    auto rc = mysync_v1_resource_get(client, nullptr, slice(resource),
                                     slice(key), &buf);
    if (rc == MYSYNC_ABSENT)
      return {};
    check(rc);
    auto len = mysync_v1_buffer_len(buf);
    QByteArray value = len && len <= 4129
                           ? QByteArray(reinterpret_cast<const char *>(
                                            mysync_v1_buffer_data(buf)),
                                        len)
                           : QByteArray("");
    mysync_v1_buffer_free(buf);
    return value;
  }
  void write(const QByteArray &key, const QByteArray &value) {
    check(mysync_v1_resource_put(client, nullptr, slice(resource), slice(key),
                                 slice(value)));
  }
  Request pending(const QByteArray &from, const QByteArray &to) {
    auto data = read("req." + from + '.' + to);
    if (data.isNull())
      return {};
    Request r{from, data.left(32), data.mid(33)};
    if (!hex(r.id, 32) || data.size() <= 33 || data[32] != '\n' ||
        !valid(r.url))
      throw QString("Invalid remote request.");
    return read("ack." + to + '.' + from) == r.id ? Request{} : r;
  }
};

inline State exchange(const QString &base, const State &prior, Action action,
                      QByteArray target = {}, QByteArray url = {}) {
  State s;
  try {
    QLockFile busy(base + "/.remote.lock");
    if (!busy.tryLock())
      throw QString("Another MyDL window is checking requests.");
    Mailbox box;
    s = box.open();
    if (action != Action::Refresh &&
        (prior.account != s.account || prior.local != s.local))
      throw QString("MySync identity changed. Refresh first.");
    if (action == Action::Send) {
      if (!s.peers.contains(target) || !valid(url))
        throw QString("Choose a linked device and enter a public HTTP(S) URL.");
      if (!box.pending(s.local, target).id.isEmpty())
        throw QString("That device has a pending request.");
      box.write("req." + s.local + '.' + target,
                QUuid::createUuid().toByteArray(QUuid::Id128) + '\n' + url);
      s.message = "Request saved to MySync.";
    }
    const bool deciding = action == Action::Accept || action == Action::Decline;
    if (deciding && !s.peers.contains(prior.incoming.sender))
      throw QString("Device no longer linked.");
    for (const auto &peer : s.peers) {
      if (deciding && peer != prior.incoming.sender)
        continue;
      Request r;
      try {
        r = box.pending(peer, s.local);
      } catch (const QString &error) {
        if (deciding)
          throw;
        s.message = error;
        continue;
      }
      if (deciding && r != prior.incoming)
        throw QString("Request changed. Refresh first.");
      if (r.id.isEmpty())
        continue;
      // Commit the receipt and queue entry in one settings sync.
      QLockFile lock(base + "/.queue.lock");
      if (!lock.tryLock(500))
        throw QString("Queue busy. Refresh to retry.");
      QSettings db;
      db.sync();
      QString key =
          "remote/" + s.account + '/' + s.local + '/' + peer + '/' + r.id;
      auto digest = QCryptographicHash::hash(r.url, QCryptographicHash::Sha256);
      if (db.contains(key)) {
        if (db.value(key).toByteArray() != digest)
          continue;
      } else if (!deciding) {
        s.incoming = r;
        break;
      } else {
        if (action == Action::Accept) {
          for (auto id : db.childGroups())
            if (!QUuid(id).isNull() &&
                db.value(id + "/url").toString().toUtf8() == r.url)
              s.queued = id;
          if (s.queued.isEmpty()) {
            s.queued = QUuid::createUuid().toString(QUuid::WithoutBraces);
            auto prefix = s.queued + '/';
            db.setValue(prefix + "url", QString::fromUtf8(r.url));
            db.setValue(prefix + "created",
                        QDateTime::currentMSecsSinceEpoch());
            db.setValue(prefix + "lanes", db.value("connections", 4));
          }
        }
        db.setValue(key, digest);
        db.sync();
      }
      if (db.status() != QSettings::NoError) {
        s.queued.clear();
        throw QString("Could not save the decision.");
      }
      lock.unlock();
      box.write("ack." + s.local + '.' + peer, r.id);
      if (deciding)
        s.message = action == Action::Accept ? "In downloads." : "Declined.";
    }
  } catch (const QString &error) {
    s.message = error;
  }
  return s;
}
} // namespace mydl::remote
