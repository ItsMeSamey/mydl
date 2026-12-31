#pragma once
#include <QtNetwork>

namespace mydl {
inline bool safeName(const QString &name) {
  static const QRegularExpression invalid(R"([\\/:*?"<>|\p{Cc}\p{Cf}])");
  return !name.isEmpty() && name == name.trimmed() && !name.endsWith('.') &&
         !name.contains(invalid) && name.toUtf8().size() <= 240 &&
         name != "extracted" && !name.endsWith(".aria2");
}

inline QString suggestedName(QUrl url, QByteArray disposition = {}) {
  static const QRegularExpression extended(
      R"((?:^|;)\s*filename\*\s*=\s*utf-8'[^']*'([^;]+))",
      QRegularExpression::CaseInsensitiveOption);
  static const QRegularExpression plain(
      R"re((?:^|;)\s*filename\s*=\s*(?:"([^"]*)"|([^;]+)))re",
      QRegularExpression::CaseInsensitiveOption);
  const auto header = QString::fromUtf8(disposition);
  const auto match = plain.match(header);
  for (auto name :
       {QUrl::fromPercentEncoding(extended.match(header).captured(1).toUtf8()),
        match.captured(1), match.captured(2), url.fileName(), url.host()}) {
    name = name.trimmed();
    if (safeName(name))
      return name;
  }
  return "download";
}

inline QNetworkReply *fetchName(QNetworkAccessManager &network, QUrl url,
                                std::function<void(QString)> deliver) {
  if (url.isLocalFile() || url.scheme() == "magnet" ||
      url.path().endsWith(".torrent", Qt::CaseInsensitive)) {
    deliver({});
    return nullptr;
  }
  if (url.scheme() == "dav" || url.scheme() == "davs")
    url.setScheme(url.scheme() == "dav" ? "http" : "https");
  if (url.scheme() != "https" && url.scheme() != "http") {
    deliver(suggestedName(url));
    return nullptr;
  }
  QNetworkRequest request(url);
  request.setMaximumRedirectsAllowed(6);
  request.setAttribute(QNetworkRequest::CookieSaveControlAttribute,
                       QNetworkRequest::Manual);
  auto reply = network.head(request);
  QTimer::singleShot(3500, reply, &QNetworkReply::abort);
  QObject::connect(reply, &QNetworkReply::finished, reply, [reply, deliver] {
    reply->deleteLater();
    deliver(suggestedName(reply->url(),
                          reply->error() == QNetworkReply::NoError
                              ? reply->rawHeader("Content-Disposition")
                              : QByteArray()));
  });
  return reply;
}
} // namespace mydl
