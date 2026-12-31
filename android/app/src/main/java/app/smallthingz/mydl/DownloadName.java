package app.smallthingz.mydl;

import android.net.Uri;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class DownloadName {
  private static final Pattern EXTENDED = Pattern.compile(
      "(?:^|;)\\s*filename\\*\\s*=\\s*UTF-8'[^']*'([^;]+)", Pattern.CASE_INSENSITIVE);
  private static final Pattern PLAIN = Pattern.compile(
      "(?:^|;)\\s*filename\\s*=\\s*(?:\"([^\"]+)\"|([^;]+))", Pattern.CASE_INSENSITIVE);

  static String clean(String name) {
    if (name == null)
      return null;
    name = name.replace('\\', '/');
    name = name.substring(name.lastIndexOf('/') + 1)
        .replaceAll("[\\p{Cc}\\p{Cf}:*?\"<>|]", "").trim();
    if (name.isEmpty() || name.equals(".") || name.equals("..") ||
        name.getBytes(StandardCharsets.UTF_8).length > 240)
      return null;
    return name;
  }

  static String disposition(String header) {
    if (header == null)
      return null;
    Matcher encoded = EXTENDED.matcher(header);
    if (encoded.find())
      return clean(Uri.decode(encoded.group(1).trim()));
    Matcher plain = PLAIN.matcher(header);
    return plain.find() ? clean(plain.group(1) != null ? plain.group(1) : plain.group(2)) : null;
  }

  static String fetch(String link) {
    Uri uri = Uri.parse(link);
    try {
      URL url = new URL(link.replaceFirst("^dav(s?)://", "http$1://"));
      for (int redirects = 0; redirects <= 5 && !Thread.currentThread().isInterrupted(); redirects++) {
        if (!url.getProtocol().matches("https?"))
          break;
        uri = Uri.parse(url.toString());
        HttpURLConnection request = (HttpURLConnection) url.openConnection();
        try {
          request.setInstanceFollowRedirects(false);
          request.setRequestMethod("HEAD");
          request.setConnectTimeout(2500);
          request.setReadTimeout(2500);
          int status = request.getResponseCode();
          if (status >= 200 && status < 300) {
            String name = disposition(request.getHeaderField("Content-Disposition"));
            if (name != null)
              return name;
          }
          String location = request.getHeaderField("Location");
          if (status < 300 || status >= 400 || location == null)
            break;
          URL next = new URL(url, location);
          if ("https".equals(url.getProtocol()) && !"https".equals(next.getProtocol()))
            break;
          url = next;
        } finally {
          request.disconnect();
        }
      }
    } catch (IOException | RuntimeException unavailable) {
      // A server may support GET only. Offer the final URL's name instead.
    }
    String name = clean(uri.getLastPathSegment());
    return name == null ? "Download" : name;
  }
}
