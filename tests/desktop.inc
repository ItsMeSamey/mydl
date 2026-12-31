QTimer::singleShot(80,&deck,[&]{
 deck.unpack->setChecked(true);deck.start->click();
 QTimer::singleShot(1100,&deck,[&]{deck.grab().save("build/desktop.png");});
});
auto watchdog=new QTimer(&deck);
QObject::connect(watchdog,&QTimer::timeout,[&]{
 if(!running.isEmpty()||db.childGroups().isEmpty())return;
 auto root=base+"/"+db.childGroups().first();
 app.exit(QFileInfo(root+"/payload/extracted/dir/data").size()==12582912?0:4);
});
watchdog->start(500);
QTimer::singleShot(18000,&deck,[&]{app.exit(5);});
