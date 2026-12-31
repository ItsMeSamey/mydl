#include <QProcess>
#include <deck.hpp>
using namespace mydl;
int main(int argc, char **argv) {
  QApplication app(argc, argv);
  QCoreApplication::setOrganizationName("SmallThingz");
  QCoreApplication::setApplicationName("mydl");
  QSettings db;
  const auto base =
      QStandardPaths::writableLocation(QStandardPaths::DownloadLocation) +
      "/mydl";
  QDir().mkpath(base);
  Deck deck;
  auto show = [](QString path) {
    QDesktopServices::openUrl(QUrl::fromLocalFile(path));
  };
  QObject::connect(deck.downloads, &QPushButton::clicked,
                   [&]() { show(base); });
  QHash<QString, QProcess *> running;
  auto add = [&](QString id, bool fresh) {
    auto link = db.value(id + "/url").toString();
    auto dir = base + "/" + id;
    auto item =
        deck.add(link.startsWith("magnet:")        ? "Magnet transfer"
                 : QUrl(link).fileName().isEmpty() ? QUrl(link).host()
                                                   : QUrl(link).fileName());
    auto done = [dir] { return QFile::exists(dir + "/done"); };
    item->updateState(done() ? "Complete" : "Paused",
                      done() ? "Clear" : "Resume");
    QObject::connect(item->folder, &QPushButton::clicked,
                     [=]() { show(dir + "/payload"); });
    QObject::connect(
        item->action, &QPushButton::clicked, &deck,
        [&, item, id, dir, done, link]() {
          if (running.contains(id)) {
            QFile f(dir + "/pause");
            (void)f.open(QIODevice::WriteOnly);
            return;
          }
          if (done()) {
            db.remove(id);
            deck.remove(item);
            return;
          }
          QDir().mkpath(dir);
          QFile::remove(dir + "/pause");
          auto p = new QProcess(&app);
          running.insert(id, p);
          p->setWorkingDirectory(dir);
          auto env = QProcessEnvironment::systemEnvironment();
          env.insert("LANES", db.value(id + "/lanes").toString());
          env.insert("LIMIT_KIB", db.value(id + "/limit").toString());
          if (db.value(id + "/unpack").toBool())
            env.insert("UNPACK", "1");
          else
            env.remove("UNPACK");
          p->setProcessEnvironment(env);
          item->updateState("Starting", "Pause");
          QObject::connect(p, &QProcess::started, p, [p, link]() {
            p->write(link.startsWith("file:") ? QByteArray("mydl:local.torrent")
                                              : link.toUtf8());
            p->closeWriteChannel();
          });
          QObject::connect(
              p, &QProcess::readyReadStandardOutput, p, [p, item]() {
                while (p->canReadLine()) {
                  auto msg = QString::fromUtf8(p->readLine()).trimmed();
                  if (msg.startsWith("[#"))
                    msg = msg.section(' ', 1).chopped(1);
                  item->updateState(msg, "Pause");
                }
              });
          auto finish = [&, id, p, item, done]() {
            running.remove(id);
            p->deleteLater();
            item->updateState(done() ? "Complete"
                              : item->detail->text().startsWith("Stopped")
                                  ? item->detail->text()
                                  : "Stopped",
                              done() ? "Clear" : "Resume");
          };
          QObject::connect(p, &QProcess::finished, p,
                           [finish](int, QProcess::ExitStatus) { finish(); });
          QObject::connect(p, &QProcess::errorOccurred, p, [finish](auto e) {
            if (e == QProcess::FailedToStart)
              finish();
          });
          p->start(QCoreApplication::applicationDirPath() + "/mydl",
                   QStringList{});
        });
    if (fresh)
      item->action->click();
  };
  for (auto id : db.childGroups())
    if (QUuid(id).isNull() == false)
      add(id, false);
  QObject::connect(deck.start, &QPushButton::clicked, [&]() {
    auto id = QUuid::createUuid().toString(QUuid::WithoutBraces);
    const auto url = deck.address->text().trimmed();
    if (url.startsWith("file:")) {
      auto path = QUrl(url).toLocalFile();
      auto dir = base + "/" + id;
      if (!path.endsWith(".torrent", Qt::CaseInsensitive) ||
          !QFileInfo(path).isFile() || QFileInfo(path).size() > 16777216 ||
          !QDir().mkpath(dir) || !QFile::copy(path, dir + "/source.torrent")) {
        deck.address->setFocus();
        return;
      }
    }
    db.setValue(id + "/url", url);
    db.setValue(id + "/lanes", deck.lanes->currentData());
    db.setValue(id + "/limit", deck.limit->value());
    db.setValue(id + "/unpack", deck.unpack->isChecked());
    db.sync();
    add(id, true);
    deck.address->clear();
  });
  if (argc > 1) {
    auto v = QString::fromLocal8Bit(argv[1]);
    if (QFileInfo(v).isFile())
      v = QUrl::fromLocalFile(QFileInfo(v).absoluteFilePath())
              .toString(QUrl::FullyEncoded);
    deck.address->setText(v);
  }
  deck.show();
#ifdef MYDL_SMOKE
#include "../tests/desktop.inc"
#endif
  int rc = app.exec();
  for (auto id : running.keys()) {
    QFile f(base + "/" + id + "/pause");
    (void)f.open(QIODevice::WriteOnly);
  }
  for (auto p : running.values())
    p->waitForFinished(6000);
  return rc;
}
