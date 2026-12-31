if (deck.ask->isChecked() || !safeName("sample.zip") || safeName("../sample") ||
    safeName("test.aria2") ||
    suggestedName(QUrl("https://example.org/test"),
                  "attachment; filename*=UTF-8''a%20b.zip") != "a b.zip")
  return 27;
deck.ask->setChecked(true);
QTimer::singleShot(500, &deck, [&] {
  auto url = deck.address->text();
  auto dialog = deck.address->window();
  if (!dialog->isVisible() || dialog == &deck || !deck.start->isEnabled()) {
    app.exit(18);
    return;
  }
  dialog->grab().save("build/desktop-empty-expanded.png");
  deck.submitted();
  auto settle = [] {
    QEventLoop transitions;
    QTimer::singleShot(235, &transitions, &QEventLoop::quit);
    transitions.exec();
  };
  auto button = [&](QString name) -> QToolButton * {
    for (auto b : deck.findChildren<QToolButton *>())
      if (b->isVisible() && b->accessibleName() == name)
        return b;
    return nullptr;
  };
  auto settings = deck.appearance->window();
  deck.appearance->setCurrentIndex(
      deck.appearance->findData(int(ThemeMode::Dark)));
  settle();
  deck.grab().save("build/desktop-empty.png");
  if (!button("Settings") || !button("New download")) {
    app.exit(19);
    return;
  }
  button("Settings")->click();
  settle();
  if (!settings->isVisible() || !deck.ask->isVisible()) {
    app.exit(20);
    return;
  }
  settings->grab().save("build/desktop-settings.png");
  deck.appearance->setCurrentIndex(
      deck.appearance->findData(int(ThemeMode::Light)));
  deck.ask->setChecked(false);
  deck.lanes->setCurrentIndex(1);
  deck.unpack->setChecked(true);
  settle();
  if (ui.themeMode() != ThemeMode::Light || db.value("ask").toBool() ||
      db.value("connections").toInt() != 2 || !db.value("extract").toBool() ||
      db.value("theme").toInt() != int(ThemeMode::Light)) {
    app.exit(21);
    return;
  }
  settings->grab().save("build/desktop-settings-light.png");
  deck.ask->setChecked(true);
  deck.lanes->setCurrentIndex(2);
  settings->close();
  button("New download")->click();
  settle();
  dialog->grab().save("build/desktop-new-light.png");
  if (!deck.jobLanes->isVisible()) {
    app.exit(22);
    return;
  }
  auto redirect = QUrl(url);
  redirect.setPath("/redirect");
  deck.prefill(redirect.toString());
  deck.jobLanes->setCurrentIndex(3);
  settle();
  if (deck.filename->text() != "server-bundle.zip" ||
      db.value("connections").toInt() != 4) {
    app.exit(25);
    return;
  }
  deck.filename->setText("../bad");
  if (deck.start->isEnabled()) {
    app.exit(24);
    return;
  }
  deck.filename->setText("collection.zip");
  dialog->grab().save("build/desktop-input-light.png");
  deck.appearance->setCurrentIndex(
      deck.appearance->findData(int(ThemeMode::Dark)));
  settle();
  dialog->grab().save("build/desktop-input.png");
  deck.submitted();
  if (deck.start->isEnabled() || deck.windowIcon().pixmap(32).isNull()) {
    app.exit(6);
    return;
  }
  deck.prefill("file:///tmp/document.txt");
  settle();
  dialog->grab().save("build/desktop-invalid.png");
  if (deck.start->isEnabled()) {
    app.exit(16);
    return;
  }
  deck.prefill("https://example.org/a\nhttps://example.org/b");
  settle();
  if (deck.start->isEnabled() || !deck.address->text().isEmpty()) {
    app.exit(17);
    return;
  }
  deck.submitted();
  settle();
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
  QTimer::singleShot(50, &deck, [&, url, settle] {
    deck.grab().save("build/desktop-active.png");
    auto mode = ui.themeMode();
    ui.setThemeMode(smallthingz::ThemeMode::Light);
    settle();
    deck.grab().save("build/desktop-light.png");
    ui.setThemeMode(mode);
    settle();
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
    settle();
    queue->doItemsLayout();
    deck.grab().save("build/desktop-narrow.png");
    auto first = static_cast<Transfer *>(queue->topLevelItem(0));
    if (!first->data(File, SummaryDelegate::Subtitle)
             .toString()
             .contains("8.3 MiB/s  ·  27s left")) {
      app.exit(12);
      return;
    }
    deck.resize(size);
    queue->topLevelItem(0)->setSelected(true);
    queue->topLevelItem(1)->setSelected(true);
    QApplication::processEvents();
    deck.grab().save("build/desktop-selection.png");
    deck.resize(deck.minimumSize());
    settle();
    deck.grab().save("build/desktop-narrow-selection.png");
    deck.resize(size);
    int paused = 0;
    for (int i = 0; i < 2; ++i)
      QObject::connect(
          static_cast<Transfer *>(queue->topLevelItem(i))->action,
          &QAbstractButton::clicked, &deck, [&paused] { ++paused; },
          Qt::SingleShotConnection);
    for (auto button : deck.findChildren<QToolButton *>())
      if (button->accessibleName() == "Pause selected")
        button->click();
    if (paused != 2) {
      app.exit(13);
      return;
    }
    queue->clearSelection();
    for (auto action : deck.findChildren<QAction *>())
      if (action->text() == "File name")
        action->trigger();
    if (!queue->topLevelItem(0)->text(File).startsWith("Big Buck")) {
      app.exit(14);
      return;
    }
    for (auto action : deck.findChildren<QAction *>())
      if (action->text() == "Newest first")
        action->trigger();
    if (queue->topLevelItem(0) != first) {
      app.exit(15);
      return;
    }
    deck.address->setText("file:///tmp/non-torrent");
    if (deck.start->isEnabled()) {
      app.exit(10);
      return;
    }
    deck.prefill(url);
    settle();
    deck.address->window()->grab().save("build/desktop-options.png");
    deck.submitted();
    deck.resize(deck.minimumSize());
    settle();
    deck.prefill(url);
    settle();
    deck.address->window()->grab().save("build/desktop-narrow-options.png");
    deck.resize(size);
    if (deck.filename->text() != "server-bundle.zip" ||
        deck.jobLanes->currentData().toInt() != 4) {
      app.exit(26);
      return;
    }
    deck.filename->setText("renamed.zip");
    deck.start->click();
    deck.ask->setChecked(false);
    deck.prefill(" " + url + " ");
    settle();
    if (deck.address->window()->isVisible() || db.childGroups().size() != 1 ||
        queue->topLevelItemCount() != 6) {
      app.exit(28);
      return;
    }
    QTimer::singleShot(1100, &deck,
                       [&] { deck.grab().save("build/desktop.png"); });
  });
});
auto watchdog = new QTimer(&deck);
QObject::connect(watchdog, &QTimer::timeout, [&] {
  if (!running.isEmpty() || db.childGroups().isEmpty())
    return;
  auto root = base + "/" + db.childGroups().first();
  app.exit(QFileInfo(root + "/payload/renamed.zip").isFile() &&
                   QFileInfo(root + "/payload/extracted/dir/data").size() ==
                       12582912
               ? 0
               : 4);
});
watchdog->start(500);
QTimer::singleShot(18000, &deck, [&] { app.exit(5); });
