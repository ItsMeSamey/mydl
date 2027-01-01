#include "../desktop/requests.hpp"
#include <cassert>

using namespace mydl::remote;
static QByteArray a(64, 'a'), b(64, 'b'), local = a;
static QHash<QByteArray, QByteArray> data;
static bool failAck;
static QByteArray bytes(mysync_slice s) {
  return QByteArray(reinterpret_cast<const char *>(s.data), s.len);
}
struct mysync_client {};
struct mysync_roster {};
struct mysync_buffer {
  QByteArray value;
};
uint32_t mysync_v1_abi_version() { return 1; }
mysync_status mysync_v1_client_open(mysync_cancel *, mysync_client **c,
                                    mysync_identity *id) {
  *c = new mysync_client;
  memset(id->account, '1', 64);
  memcpy(id->device, local.data(), 64);
  return MYSYNC_OK;
}
void mysync_v1_client_free(mysync_client *c) { delete c; }
mysync_status mysync_v1_roster(const mysync_client *, mysync_cancel *,
                               mysync_roster **r) {
  *r = new mysync_roster;
  return MYSYNC_OK;
}
size_t mysync_v1_roster_len(const mysync_roster *) { return 2; }
mysync_status mysync_v1_roster_id(const mysync_roster *, size_t i,
                                  uint8_t *id) {
  memcpy(id, (i ? b : a).data(), 64);
  return MYSYNC_OK;
}
void mysync_v1_roster_free(mysync_roster *r) { delete r; }
mysync_status mysync_v1_resource_register(const mysync_client *,
                                          mysync_cancel *, mysync_slice r,
                                          mysync_slice label) {
  assert(bytes(r) == "mydl-requests-v1" && bytes(label) == "MyDL");
  return MYSYNC_OK;
}
mysync_status mysync_v1_resource_get(const mysync_client *, mysync_cancel *,
                                     mysync_slice, mysync_slice k,
                                     mysync_buffer **out) {
  if (!data.contains(bytes(k)))
    return MYSYNC_ABSENT;
  *out = new mysync_buffer{data[bytes(k)]};
  return MYSYNC_OK;
}
mysync_status mysync_v1_resource_put(const mysync_client *, mysync_cancel *,
                                     mysync_slice, mysync_slice k,
                                     mysync_slice v) {
  if (failAck && bytes(k).startsWith("ack."))
    return MYSYNC_UNKNOWN;
  data.insert(bytes(k), bytes(v));
  return MYSYNC_OK;
}
const uint8_t *mysync_v1_buffer_data(const mysync_buffer *b) {
  return reinterpret_cast<const uint8_t *>(b->value.data());
}
size_t mysync_v1_buffer_len(const mysync_buffer *b) { return b->value.size(); }
void mysync_v1_buffer_free(mysync_buffer *b) { delete b; }

int main(int argc, char **argv) {
  QCoreApplication app(argc, argv);
  QCoreApplication::setOrganizationName("test");
  QTemporaryDir tmp;
  assert(tmp.isValid());
  QSettings::setPath(QSettings::NativeFormat, QSettings::UserScope, tmp.path());
  for (auto bad : {"http://a:b@host", "https://@host", "https://host/\n",
                   "ftp://host", "https://host/\xff", "https://host:65536",
                   "https://host/\xe2\x80\xae", "https://host/%zz"})
    assert(!valid(bad));
  QByteArray url = "https://example.com/download";
  assert(valid(url) && !valid(url + QByteArray(4096, 'x')));
  auto refresh = [&] { return exchange(tmp.path(), {}, Action::Refresh); };
  auto sender = refresh();
  auto send = [&](QByteArray target) {
    exchange(tmp.path(), sender, Action::Send, target, url);
  };
  send(a);
  send(QByteArray(64, 'c'));
  assert(data.isEmpty());
  send(b);
  auto req = "req." + a + "." + b, ack = "ack." + b + "." + a;
  auto raw = data.value(req);
  assert(hex(raw.left(32), 32) && raw.mid(32) == "\n" + url);
  send(b);
  assert(data.value(req) == raw);
  data[req] = QByteArray("");
  send(b);
  assert(data.value(req).isEmpty());
  data[req] = raw;
  local = b;
  auto incoming = refresh();
  assert(incoming.incoming.url == url && !data.contains(ack));
  data[req].append("changed");
  assert(exchange(tmp.path(), incoming, Action::Accept).queued.isEmpty());
  assert(!data.contains(ack));
  data[req] = raw;
  failAck = true;
  auto id = exchange(tmp.path(), incoming, Action::Accept).queued;
  assert(!id.isEmpty() && QSettings().value(id + "/url").toByteArray() == url);
  assert(!data.contains(ack));
  QSettings().remove(id);
  failAck = false;
  assert(refresh().incoming.id.isEmpty() && data.value(ack) == raw.left(32));
  assert(QSettings().childGroups() == QStringList{"remote"});
  local = a;
  send(b);
  assert(data.value(req) != raw);
  local = b;
  exchange(tmp.path(), refresh(), Action::Decline);
  assert(data.value(ack) == data.value(req).left(32));
  assert(QSettings().childGroups() == QStringList{"remote"});
}
