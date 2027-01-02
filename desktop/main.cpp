#include "devices.hpp"
#include "metadata.hpp"
#include <QProcess>
#include <deck.hpp>
#include <smallthingz/desktop_ui.hpp>
using namespace mydl;
int main(int argc, char **argv) {
  QApplication app(argc, argv);
  QCoreApplication::setOrganizationName("SmallThingz");
  QCoreApplication::setApplicationName("mydl");
  QCoreApplication::setApplicationVersion("0.1.0");
  smallthingz::DesktopUi ui(app);
  app.setDesktopFileName("itsmesamey.mydl");
  app.setWindowIcon(QIcon(":/mydl.svg"));
  QSettings db;
  const auto base =
      QStandardPaths::writableLocation(QStandardPaths::DownloadLocation) +
      "/mydl";
  QDir().mkpath(base);
  Deck deck;
  auto themeIndex = deck.appearance->findData(
      db.value("theme", int(ThemeMode::System)).toInt());
  if (themeIndex >= 0)
    deck.appearance->setCurrentIndex(themeIndex);
  auto applyTheme = [&] {
    ui.setThemeMode(ThemeMode(deck.appearance->currentData().toInt()));
  };
  applyTheme();
  QObject::connect(deck.appearance, &QComboBox::currentIndexChanged, &deck,
                   [&] {
                     db.setValue("theme", deck.appearance->currentData());
                     applyTheme();
                   });
  auto laneIndex = deck.lanes->findData(db.value("connections", 4).toInt());
  if (laneIndex >= 0)
    deck.lanes->setCurrentIndex(laneIndex);
  deck.ask->setChecked(db.value("ask", false).toBool());
  deck.unpack->setChecked(db.value("extract", false).toBool());
  QObject::connect(deck.lanes, &QComboBox::currentIndexChanged, &deck, [&] {
    db.setValue("connections", deck.lanes->currentData());
  });
  QObject::connect(deck.ask, &QCheckBox::toggled, &deck,
                   [&](bool on) { db.setValue("ask", on); });
  QObject::connect(deck.unpack, &QCheckBox::toggled, &deck,
                   [&](bool on) { db.setValue("extract", on); });

  auto show = [](QString path) {
    QDesktopServices::openUrl(QUrl::fromLocalFile(path));
  };
  QObject::connect(deck.downloads, &QAbstractButton::clicked,
                   [&]() { show(base); });
  QHash<QString, QProcess *> running;
  QHash<QString, Transfer *> transfers;
  auto add = [&](QString id, bool fresh) {
    auto link = db.value(id + "/url").toString();
    auto dir = base + "/" + id;
    const QUrl url(link);
    const bool magnet = url.scheme() == "magnet";
    auto title = magnet
                     ? QUrlQuery(url).queryItemValue("dn", QUrl::FullyDecoded)
                     : db.value(id + "/name").toString();
    if (title.isEmpty())
      title = url.fileName();
    if (title.isEmpty())
      title = magnet ? "Magnet transfer" : url.host();
    auto item = deck.add(title,
                         magnet              ? "BitTorrent"
                         : url.isLocalFile() ? "Local torrent"
                                             : url.host(),
                         link);
    transfers.insert(id, item);
    auto snapshot = [dir](bool complete) {
      QFile f(dir + (complete ? "/done" : "/snapshot"));
      if (!f.open(QIODevice::ReadOnly))
        return QString();
      auto raw = QString::fromUtf8(f.read(128)).trimmed();
      return complete && !raw.isEmpty()
                 ? QLocale().formattedDataSize(raw.toLongLong(), 1)
                 : raw;
    };
    auto done = [dir] { return QFileInfo(dir + "/done").size() > 0; };
    bool complete = done();
    auto failure = db.value(id + "/error").toString();
    item->updateState(complete            ? "Complete"
                      : failure.isEmpty() ? "Paused"
                                          : failure,
                      complete ? "Clear" : "Resume", snapshot(complete));
    item->dismiss = [&, id, item] {
      if (!running.contains(id)) {
        transfers.remove(id);
        db.remove(id);
        db.sync();
        deck.remove(item);
      }
    };
    QObject::connect(item->folder, &QAbstractButton::clicked,
                     [=]() { show(dir + "/payload"); });
    QObject::connect(
        item->action, &QAbstractButton::clicked, &deck,
        [&, item, id, dir, done, link, snapshot]() {
          if (running.contains(id)) {
            QFile f(dir + "/pause");
            if (f.open(QIODevice::WriteOnly))
              item->pausing();
            return;
          }
          if (done()) {
            auto dismiss = item->dismiss;
            dismiss();
            return;
          }
          if (!QDir().mkpath(dir) || (QFile::exists(dir + "/pause") &&
                                      !QFile::remove(dir + "/pause"))) {
            item->updateState("Stopped · cannot write download folder",
                              "Resume");
            return;
          }
          db.remove(id + "/error");
          auto p = new QProcess(&app);
          running.insert(id, p);
          p->setWorkingDirectory(dir);
          auto env = QProcessEnvironment::systemEnvironment();
          env.insert("LANES", db.value(id + "/lanes").toString());
          const auto name = db.value(id + "/name").toString();
          if (safeName(name))
            env.insert("FILENAME", name);
          else
            env.remove("FILENAME");
          if (db.value(id + "/unpack").toBool())
            env.insert("UNPACK", "1");
          else
            env.remove("UNPACK");
          p->setProcessEnvironment(env);
          item->updateState("Starting", "Pause");
          const auto owns = [&, id, p, item]() {
            return running.value(id) == p && transfers.value(id) == item;
          };
          QObject::connect(p, &QProcess::started, p, [p, link, owns]() {
            if (!owns()) return;
            p->write(link.startsWith("file:") ? QByteArray("mydl:local.torrent")
                                              : link.toUtf8());
            p->closeWriteChannel();
          });
          const auto consume = [p, item, owns]() {
            while (owns() && p->canReadLine()) {
              auto msg = QString::fromUtf8(p->readLine()).trimmed();
              if (msg.startsWith("[#")) msg = msg.section(' ', 1).chopped(1);
              item->updateState(msg, "Pause");
            }
          };
          QObject::connect(p, &QProcess::readyReadStandardOutput, p, consume);
          auto finish = [&, id, p, item, done, dir, snapshot, owns, consume]
                        (int code, QProcess::ExitStatus exit, QString launchError = {}) {
            if (!owns()) return;
            consume(); // QProcess still owns final buffered complete lines.
            if (!owns()) return;
            running.remove(id);
            p->deleteLater();
            bool complete = done();
            bool paused = QFile::exists(dir + "/pause");
            QString terminal;
            if (complete) terminal = "Complete";
            else if (paused) terminal = "Paused";
            else if (item->message.startsWith("Stopped")) terminal = item->message;
            else if (!launchError.isEmpty()) terminal = "Stopped · worker could not start: " + launchError;
            else if (exit == QProcess::CrashExit) terminal = "Stopped · worker crashed";
            else if (code != 0) terminal = QString("Stopped · worker exited with code %1").arg(code);
            else terminal = "Stopped · worker exited without completing";
            // Record the terminal outcome before publishing the row change.
            // The launch error is produced by QProcess, never by the URL sent on stdin.
            if (!complete && !paused) db.setValue(id + "/error", terminal);
            item->updateState(terminal, complete ? "Clear" : "Resume", snapshot(complete));
          };
          QObject::connect(p, &QProcess::finished, p,
                           [finish](int code, QProcess::ExitStatus exit) { finish(code, exit); });
          QObject::connect(p, &QProcess::errorOccurred, p, [finish,p](auto e) {
            if (e == QProcess::FailedToStart) {
              const auto detail=p->errorString().simplified().left(160);
              finish(-1,QProcess::NormalExit,detail.isEmpty()?QString("Unknown launch error"):detail);
            }
          });
          p->start(QCoreApplication::applicationDirPath() + "/mydl",
                   QStringList{});
        });
    if (fresh)
      item->action->click();
  };
  auto ids = db.childGroups();
  std::stable_sort(ids.begin(), ids.end(),
                   [&](const QString &a, const QString &b) {
                     return db.value(a + "/created").toLongLong() <
                            db.value(b + "/created").toLongLong();
                   });
  for (auto id : ids)
    if (QUuid(id).isNull() == false)
      add(id, false);
  auto devices = new QPushButton("Devices");
  deck.downloads->parentWidget()->layout()->addWidget(devices);
  remote::Devices requests(&deck, devices, base, [&](QString id) {
    db.sync();
    if (!transfers.contains(id) && db.contains(id + "/url"))
      add(id, true);
    if (transfers.contains(id))
      deck.reveal(transfers.value(id));
  });
  auto submit = [&](QString url, QString name, int threads, bool manual) {
    url.replace(0, url.indexOf(':'), QUrl(url).scheme());
    QLockFile lock(base + "/.queue.lock");
    if (!lock.tryLock(500)) {
      deck.error("Cannot update the queue. Try again.");
      return;
    }
    db.sync();
    for (const auto &id : db.childGroups()) {
      if (!QUuid(id).isNull() && db.value(id + "/url").toString() == url) {
        if (!transfers.contains(id))
          add(id, false);
        deck.reveal(transfers.value(id));
        if (manual)
          deck.submitted();
        return;
      }
    }
    auto id = QUuid::createUuid().toString(QUuid::WithoutBraces);
    if (url.startsWith("file:")) {
      auto path = QUrl(url).toLocalFile();
      auto dir = base + "/" + id;
      if (!path.endsWith(".torrent", Qt::CaseInsensitive) ||
          !QFileInfo(path).isFile() || QFileInfo(path).size() > 16777216 ||
          !QDir().mkpath(dir) || !QFile::copy(path, dir + "/source.torrent")) {
        deck.error("Cannot import this torrent. Choose a readable .torrent "
                   "file up to 16 MiB.");
        return;
      }
    }
    db.setValue(id + "/created", QDateTime::currentMSecsSinceEpoch());
    db.setValue(id + "/url", url);
    db.setValue(id + "/lanes", threads);
    db.setValue(id + "/name", name);
    db.setValue(id + "/unpack", deck.unpack->isChecked());
    db.sync();
    deck.resetFilter();
    add(id, true);
    if (manual)
      deck.submitted();
  };
  QNetworkAccessManager network;
  QTimer debounce;
  debounce.setSingleShot(true);
  QPointer<QNetworkReply> pending;
  int revision = 0;
  deck.safeName = safeName;
  deck.lookup = [&](QUrl url) {
    ++revision;
    debounce.stop();
    if (pending)
      pending->abort();
    if (url.isValid())
      debounce.start(180);
  };
  QObject::connect(&debounce, &QTimer::timeout, &deck, [&] {
    pending = fetchName(network, QUrl(deck.address->text().trimmed()),
                        [&, token = revision](QString name) {
                          if (token == revision)
                            deck.resolved(name);
                        });
  });
  deck.incoming = [&](QString url) {
    fetchName(network, QUrl(url), [&, url](QString name) {
      submit(url, name, deck.lanes->currentData().toInt(), false);
    });
  };
  QObject::connect(deck.start, &QAbstractButton::clicked, &deck, [&] {
    submit(deck.address->text().trimmed(), deck.filename->text(),
           deck.jobLanes->currentData().toInt(), true);
  });
  if (argc > 1) {
    auto v = QString::fromLocal8Bit(argv[1]);
    if (QFileInfo(v).isFile())
      v = QUrl::fromLocalFile(QFileInfo(v).absoluteFilePath())
              .toString(QUrl::FullyEncoded);
    QTimer::singleShot(0, &deck, [&deck, v] { deck.prefill(v); });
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
