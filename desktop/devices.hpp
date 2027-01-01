#pragma once
#include "requests.hpp"
#include <QtWidgets>

namespace mydl::remote {
class Devices : public QDialog {
  QPushButton *openButton, *send, *acceptRequest, *decline;
  QComboBox *target = new QComboBox;
  QLineEdit *url = new QLineEdit;
  QPlainTextEdit *incoming = new QPlainTextEdit;
  QLabel *status = new QLabel;
  State state;
  QString base;
  std::function<void(QString)> showDownload;
  QThreadPool worker;
  bool busy = false;

  void run(Action action = Action::Refresh) {
    if (busy)
      return;
    busy = true;
    setEnabled(false);
    status->setText("Checking MySync…");
    auto peer = target->currentData().toByteArray();
    worker.start([this, action, peer, prior = state, path = base,
                  link = url->text().toUtf8()] {
      auto next = exchange(path, prior, action, peer, link);
      QMetaObject::invokeMethod(this, [this, next, peer] {
        busy = false;
        bool sameOwner =
            state.account == next.account && state.local == next.local;
        state = next;
        setEnabled(true);
        target->clear();
        for (auto id : state.peers)
          target->addItem(QString::fromLatin1(id), id);
        target->setCurrentIndex(sameOwner ? target->findData(peer) : -1);
        bool pending = !state.incoming.id.isEmpty();
        openButton->setText(pending ? "Requests" : "Devices");
        incoming->setPlainText(
            pending ? QString("From %1\n%2")
                          .arg(QString::fromLatin1(state.incoming.sender),
                               QString::fromUtf8(state.incoming.url))
                    : "No request to review.");
        acceptRequest->setEnabled(pending);
        decline->setEnabled(pending);
        status->setText(state.message.isEmpty() ? state.peers.isEmpty()
                                                      ? "No linked devices."
                                                      : "Up to date."
                                                : state.message);
        if (!state.queued.isEmpty())
          showDownload(state.queued);
      });
    });
  }

public:
  Devices(QWidget *parent, QPushButton *button, QString folder,
          std::function<void(QString)> show)
      : QDialog(parent), openButton(button), base(folder), showDownload(show) {
    setWindowTitle("Linked downloads · MySync");
    resize(650, 390);
    auto layout = new QVBoxLayout(this);
    layout->addWidget(
        new QLabel("Send a public link. The full URL is shared with MySync."));
    target->setPlaceholderText("Choose a linked device");
    layout->addWidget(target);
    url->setPlaceholderText("https://…");
    layout->addWidget(url);
    send = new QPushButton("Send request");
    send->setEnabled(false);
    layout->addWidget(send);
    layout->addWidget(new QLabel("Incoming request"));
    incoming->setReadOnly(true);
    layout->addWidget(incoming);
    auto buttons = new QHBoxLayout;
    layout->addLayout(buttons);
    auto refresh = new QPushButton("Refresh");
    acceptRequest = new QPushButton("Queue paused");
    decline = new QPushButton("Decline");
    for (auto b : {acceptRequest, decline, refresh})
      buttons->addWidget(b);
    for (auto b : {acceptRequest, decline, refresh, send})
      b->setAutoDefault(false);
    status->setTextFormat(Qt::PlainText);
    layout->addWidget(status);
    connect(target, &QComboBox::currentIndexChanged, this,
            [this](int i) { send->setEnabled(i >= 0); });
    connect(send, &QPushButton::clicked, this, [this] { run(Action::Send); });
    connect(acceptRequest, &QPushButton::clicked, this,
            [this] { run(Action::Accept); });
    connect(decline, &QPushButton::clicked, this,
            [this] { run(Action::Decline); });
    connect(refresh, &QPushButton::clicked, this, [this] { run(); });
    connect(button, &QPushButton::clicked, this, [this] {
      open();
      run();
    });
    connect(qApp, &QGuiApplication::applicationStateChanged, this,
            [this](Qt::ApplicationState s) {
              if (s == Qt::ApplicationActive)
                run();
            });
    run();
  }
};
} // namespace mydl::remote
