QTimer::singleShot(80, &deck, [&] {
  auto url = deck.address->text();
  deck.address->clear();
  deck.grab().save("build/desktop-empty.png");
  if (deck.start->isEnabled() || deck.windowIcon().pixmap(32).isNull()) {
    app.exit(6);
    return;
  }
  auto notes = deck.add("Workshop notes.pdf", "archive.org", {});
  notes->updateState("Complete", "Clear", "4.8 MiB");
  QObject::connect(notes->action, &QAbstractButton::clicked, &deck,
                   [&, notes] { deck.remove(notes); });
  deck.add("Big Buck Bunny.mp4", "download.blender.org", {})
      ->updateState("Complete", "Clear", "188 MiB");
  deck.add("Dataset.tar.gz", "data.example.org", {})
      ->updateState("Stopped · network error", "Resume");
  deck.add("Sound library.flac", "media.example.org", {})
      ->updateState("Paused", "Resume", "28MiB/117MiB  (24%)");
  deck.add("Fedora Workstation Live x86_64.iso", "BitTorrent", {})
      ->updateState("1.4GiB/2.1GiB  (67%)  ·  4 lanes  ·  13MiB/s  ·  55s left",
                    "Pause");
  deck.add("Blender 4.5 LTS.tar.xz", "download.blender.org", {})
      ->updateState(
          "145MiB/368MiB  (39%)  ·  4 lanes  ·  8.3MiB/s  ·  27s left",
          "Pause");
  QTimer::singleShot(50, &deck, [&, url] {
    deck.grab().save("build/desktop-active.png");
    auto queue = [&]() -> QTreeWidget * {
      for (auto tree : deck.findChildren<QTreeWidget *>())
        if (tree->accessibleName() == "Transfers")
          return tree;
      return nullptr;
    }();
    auto search = [&]() -> QLineEdit * {
      for (auto field : deck.findChildren<QLineEdit *>())
        if (field->accessibleName() == "Search downloads")
          return field;
      return nullptr;
    }();
    if (!queue || !search || queue->topLevelItemCount() != 6) {
      app.exit(7);
      return;
    }
    search->setText("WORKshop");
    if (!queue->topLevelItem(0)->isHidden() ||
        queue->topLevelItem(5)->isHidden()) {
      app.exit(8);
      return;
    }
    for (auto button : deck.findChildren<QToolButton *>())
      if (button->accessibleName() == "Clear completed from view")
        button->click();
    if (queue->topLevelItemCount() != 5) {
      app.exit(9);
      return;
    }
    search->clear();
    auto size = deck.size();
    deck.resize(deck.minimumSize());
    deck.grab().save("build/desktop-narrow.png");
    auto first = static_cast<Transfer *>(queue->topLevelItem(0));
    if (!first->data(File, SummaryDelegate::Subtitle)
             .toString()
             .contains("8.3 MiB/s  ·  27s left")) {
      app.exit(12);
      return;
    }
    if (first->state->mapTo(queue->viewport(), QPoint()).x() <
        queue->header()->sectionViewportPosition(Progress)) {
      app.exit(11);
      return;
    }
    deck.resize(size);
    deck.address->setText("file:///tmp/non-torrent");
    if (deck.start->isEnabled()) {
      app.exit(10);
      return;
    }
    deck.address->setText(url);
    deck.unpack->setChecked(true);
    deck.start->click();
    QTimer::singleShot(1100, &deck,
                       [&] { deck.grab().save("build/desktop.png"); });
  });
});
auto watchdog = new QTimer(&deck);
QObject::connect(watchdog, &QTimer::timeout, [&] {
  if (!running.isEmpty() || db.childGroups().isEmpty())
    return;
  auto root = base + "/" + db.childGroups().first();
  app.exit(QFileInfo(root + "/payload/extracted/dir/data").size() == 12582912
               ? 0
               : 4);
});
watchdog->start(500);
QTimer::singleShot(18000, &deck, [&] { app.exit(5); });
