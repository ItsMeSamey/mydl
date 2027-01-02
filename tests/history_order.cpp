#include "../desktop/history_order.hpp"
#include <QCoreApplication>
#include <QTemporaryDir>
#include <QElapsedTimer>
#include <QTextStream>
#include <algorithm>
#include <array>
#include <cstdlib>
#include <limits>
#include <numeric>

using mydl::startupDownloadIds;

// Frozen existing product ordering, including malformed groups in the sort.
static QStringList original(QSettings &db) {
  auto ids = db.childGroups();
  std::stable_sort(ids.begin(), ids.end(),
                   [&](const QString &a, const QString &b) {
                     return db.value(a + "/created").toLongLong() <
                            db.value(b + "/created").toLongLong();
                   });
  QStringList result;
  for (auto id : ids)
    if (QUuid(id).isNull() == false)
      result.append(id);
  return result;
}
static QString uuid(int i) {
  return QString("%1-0000-4000-8000-000000000001").arg(i + 1, 8, 16, QChar('0'));
}
static void require(bool condition, const char *reason) {
  if (!condition) {
    QTextStream(stderr) << reason << Qt::endl;
    std::exit(1);
  }
}
static double median(std::array<double, 9> values) {
  std::sort(values.begin(), values.end());
  return values[values.size() / 2];
}
static void populate(QSettings &db, int count, int invalid) {
  for (int i=0;i<count;++i) {
    const auto id=uuid(i);
    db.setValue(id+"/url", "https://synthetic.invalid");
    switch(i%5) {
    case 0: db.setValue(id+"/created", -1); break;
    case 1: /* missing created -> QVariant::toLongLong() == 0 */ break;
    case 2: db.setValue(id+"/created", "bad timestamp"); break;
    case 3: db.setValue(id+"/created", qint64(100)); break;
    default: db.setValue(id+"/created", qint64((i*1664525ULL)%1000)); break;
    }
  }
  for(int i=0;i<invalid;++i)
    db.setValue(QString("not-a-uuid-%1/created").arg(i), qint64(i-5));
}
int main(int argc,char **argv) {
  QCoreApplication app(argc,argv);
  QTemporaryDir temp;
  require(temp.isValid(),"private synthetic QSettings directory");
  {
    QSettings db(temp.filePath("exact.ini"),QSettings::IniFormat);
    populate(db,5,2);
    db.setValue(uuid(4)+"/created",100);
    db.setValue("00000000-0000-0000-0000-000000000000/created",-100);
    db.sync();require(db.status()==QSettings::NoError,"exact fixture persisted");
    const QStringList expected={uuid(0),uuid(1),uuid(2),uuid(3),uuid(4)};
    require(original(db)==expected,"legacy stable malformed/missing/equal timestamp order");
    require(startupDownloadIds(db)==expected,"candidate exact stable malformed/missing/equal timestamp order");
  }
  struct Cohort {int rows, invalid, repeats;};
  const std::array<Cohort,7> cohorts={{{0,0,1200},{1,0,1200},{8,2,400},{128,0,40},{128,80,40},{1024,128,5},{4096,512,1}}};
  bool passed=true;
  quint64 sink=0;
  QTextStream out(stdout);
  out << "rows,invalid,pair,first,original_us,candidate_us" << Qt::endl;
  for (const auto &c : cohorts) {
    const auto path=temp.filePath(QString("case-%1-%2.ini").arg(c.rows).arg(c.invalid));
    {QSettings db(path,QSettings::IniFormat);populate(db,c.rows,c.invalid);db.sync();require(db.status()==QSettings::NoError,"synthetic cohort persisted");}
    QSettings db(path,QSettings::IniFormat);
    const auto expected=original(db);
    require(expected.size()==c.rows,"legacy valid group count");
    require(startupDownloadIds(db)==expected,"candidate exact legacy ID sequence");
    std::array<double,9> oldTimes{},newTimes{};
    auto run=[&](bool candidate){
      QElapsedTimer timer;timer.start();
      for(int n=0;n<c.repeats;++n){
        auto ids=candidate? startupDownloadIds(db):original(db);
        sink+=static_cast<quint64>(ids.size());
        if(!ids.isEmpty())sink+=ids.first().size()+ids.last().size();
      }
      return timer.nsecsElapsed()/1000.0/c.repeats;
    };
    for(size_t pair=0;pair<oldTimes.size();++pair){
      const bool reversed=pair%2!=0;
      if(reversed){newTimes[pair]=run(true);oldTimes[pair]=run(false);}
      else{oldTimes[pair]=run(false);newTimes[pair]=run(true);}
      out<<c.rows<<','<<c.invalid<<','<<pair<<','<<(reversed?"BA":"AB")<<','<<oldTimes[pair]<<','<<newTimes[pair]<<Qt::endl;
    }
    const double old=median(oldTimes), now=median(newTimes);
    // Fixed before actual: all larger cohorts not >5% slower; both large
    // realistic histories at least 5% better. Tiny overhead may be <0.5us
    // (timer/allocator noise) without claiming relative speed.
    const bool acceptable=c.rows<16 ? now<=old*1.05+0.5 : now<=old*1.05;
    const bool target=c.rows<1024||now<=old*0.95;
    passed=passed&&acceptable&&target;
    out<<"median,"<<c.rows<<','<<c.invalid<<','<<old<<','<<now<<','<<acceptable<<','<<target<<Qt::endl;
    require(startupDownloadIds(db)==expected,"post-benchmark exact sequence");
  }
  out<<"sink,"<<sink<<Qt::endl;
  out<<"gate,"<<passed<<Qt::endl;
  return passed?0:2;
}
