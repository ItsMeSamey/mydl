package app.smallthingz.mydl;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.database.Cursor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.os.Bundle;
import java.util.*;
import smallthingz.ui.mydl.Deck;
import smallthingz.ui.mydl.DownloadDefaults;
import smallthingz.ui.mydl.Preferences;

public final class Main extends Activity implements Deck.Actions {
  private Deck deck;
  private LinkedDownloads linked;
  @Override
  public Preferences preferences() {
    SharedPreferences p = getSharedPreferences("settings", MODE_PRIVATE);
    return new Preferences(
        new DownloadDefaults(p.getInt("connections", 4), p.getBoolean("ask", false),
                             p.getBoolean("extract", false)),
        p.getString("theme", "System"), p.getBoolean("activeFirst", false));
  }
  @Override
  public void applyPreferences(Preferences value) {
    boolean refreshTheme = !preferences().getAppearance().equals(value.getAppearance());
    DownloadDefaults defaults = value.getDefaults();
    getSharedPreferences("settings", MODE_PRIVATE).edit()
        .putString("theme", value.getAppearance())
        .putBoolean("activeFirst", value.getActiveFirst())
        .putInt("connections", defaults.getLanes())
        .putBoolean("ask", defaults.getAsk())
        .putBoolean("extract", defaults.getExtract())
        .apply();
    if (refreshTheme)
      recreate();
  }
  @Override
  public String version() {
    try {
      return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
    } catch (android.content.pm.PackageManager.NameNotFoundException unavailable) {
      return "";
    }
  }
  @Override
  public boolean openSource() {
    try {
      Uri source = Uri.parse("https://github.com/SmallThingz/ui/tree/mydl/apps/applications/mydl");
      startActivity(new Intent(Intent.ACTION_VIEW, source));
      return true;
    } catch (ActivityNotFoundException | SecurityException unavailable) {
      return false;
    }
  }
  private final Map<Uri, String> names = new HashMap<>();
  private final java.util.concurrent.ExecutorService metadata =
      java.util.concurrent.Executors.newSingleThreadExecutor();
  @Override
  protected void onDestroy() {
    if (deck != null) deck.dispose();
    if (linked != null) linked.close();
    metadata.shutdownNow();
    lookups.shutdownNow();
    super.onDestroy();
  }
  private String displayName(Uri uri) {
    if (names.containsKey(uri))
      return names.get(uri);
    if ("magnet".equals(uri.getScheme())) {
      String params = uri.getEncodedSchemeSpecificPart();
      String name = params != null && params.startsWith("?")
          ? new Uri.Builder().encodedQuery(params.substring(1)).build().getQueryParameter("dn")
          : null;
      names.put(uri, safeName(name, "Magnet transfer"));
      return names.get(uri);
    }
    if (!"content".equals(uri.getScheme())) {
      names.put(uri, safeName(uri.getLastPathSegment(), uri.getHost()));
    } else {
      names.put(uri, "Local torrent");
      metadata.execute(() -> {
        try (Cursor result = getContentResolver().query(uri,
                 new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
          if (result != null && result.moveToFirst()) {
            String name = safeName(result.getString(0), "Local torrent");
            runOnUiThread(() -> {
              names.put(uri, name);
              if (!isDestroyed() && !isFinishing())
                render();
            });
          }
        } catch (RuntimeException unavailable) {
          // The provider can revoke access once a torrent has been imported.
        }
      });
    }
    return names.get(uri);
  }
  private final Map<Uri, String> paths = new HashMap<>();
  private String publishedPath(String id) {
    String saved = store.getString("published" + id, null);
    if (saved == null)
      return "";
    Uri uri = Uri.parse(saved);
    if (!paths.containsKey(uri)) {
      paths.put(uri, "");
      metadata.execute(() -> {
        try (Cursor result = getContentResolver().query(uri, new String[]{
            android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
            OpenableColumns.DISPLAY_NAME}, null, null, null)) {
          if (result != null && result.moveToFirst()) {
            String path = safeName(result.getString(0), "") + safeName(result.getString(1), "");
            runOnUiThread(() -> {
              paths.put(uri, path);
              if (!isDestroyed() && !isFinishing())
                render();
            });
          }
        } catch (RuntimeException unavailable) {
          // A file may have been moved or removed outside the app.
        }
      });
    }
    return paths.get(uri);
  }
  private String safeName(String name, String fallback) {
    if (name == null)
      return fallback;
    name = name.replaceAll("[\\p{Cc}\\p{Cf}]", "").trim();
    return name.isEmpty() ? fallback : name.substring(0, Math.min(name.length(), 512));
  }
  @Override
  public void onBackPressed() {
    if (!deck.back())
      super.onBackPressed();
  }
  @Override
  public void handleBack(boolean enabled) {
    if (android.os.Build.VERSION.SDK_INT >= 33) {
      if (enabled && backCallback == null) {
        backCallback = deck::back;
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
            android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
      } else if (!enabled && backCallback != null) {
        getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        backCallback = null;
      }
    }
  }
  private android.window.OnBackInvokedCallback backCallback;
  private SharedPreferences store;
  private final SharedPreferences.OnSharedPreferenceChangeListener refresh =
      (s, k) -> {
        if (k == null || k.startsWith("job") || k.startsWith("state") ||
            k.startsWith("bytes") || k.startsWith("snapshot"))
          render();
      };
  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    store = getSharedPreferences("transfers", 0);
    deck = new Deck(this, this);
    linked = new LinkedDownloads(this, store, this::start);
    deck.addView(linked.getButton(), new android.widget.LinearLayout.LayoutParams(-2, -2));
    setContentView(deck);
    if (state == null)
      receive(getIntent());
    else
      deck.restore(state);
  }
  @Override
  public void onSaveInstanceState(Bundle s) {
    deck.save(s);
    super.onSaveInstanceState(s);
  }
  @Override
  public void onNewIntent(Intent data) {
    super.onNewIntent(data);
    setIntent(data);
    receive(data);
  }
  private void receive(Intent data) {
    if (Intent.ACTION_VIEW.equals(data.getAction()) &&
        "content".equals(data.getScheme()) &&
        "application/x-bittorrent".equals(data.getType()) &&
        checkUriPermission(data.getData(), android.os.Process.myPid(),
                           android.os.Process.myUid(),
                           Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
      deck.link(data.getDataString());
      return;
    }
    String link = findLink(Intent.ACTION_SEND.equals(data.getAction())
                               ? data.getCharSequenceExtra(Intent.EXTRA_TEXT)
                               : data.getDataString());
    if (link != null)
      deck.link(link);
  }
  private String findLink(CharSequence text) {
    if (text == null || text.length() > 16384)
      return null;
    for (String part : text.toString().split("\\s+"))
      if (part.matches("(https?://|davs?://|ftp://|magnet:[?])\\S+"))
        return part;
    return null;
  }
  @Override
  public String clipboardLink() {
    ClipData clip = getSystemService(ClipboardManager.class).getPrimaryClip();
    if (clip == null || clip.getItemCount() == 0)
      return null;
    ClipData.Item item = clip.getItemAt(0);
    return findLink(item.getUri() == null ? item.getText() : item.getUri().toString());
  }
  @Override
  public void onResume() {
    super.onResume();
    linked.resume();
  }
  @Override
  public void onPause() {
    linked.pause();
    super.onPause();
  }
  @Override
  public void onStart() {
    super.onStart();
    Transfers.observer = this::render;
    store.registerOnSharedPreferenceChangeListener(refresh);
    render();
  }
  @Override
  public void onStop() {
    Transfers.observer = null;
    store.unregisterOnSharedPreferenceChangeListener(refresh);
    super.onStop();
  }
  @Override
  public void torrent() {
    Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/x-bittorrent");
    try {
      startActivityForResult(picker, 1);
    } catch (ActivityNotFoundException unavailable) {
      deck.torrentUnavailable();
    }
  }
  @Override
  protected void onActivityResult(int code, int result, Intent data) {
    super.onActivityResult(code, result, data);
    if (code != 1 || result != RESULT_OK || data == null ||
        !"content".equals(data.getScheme()))
      return;
    setIntent(new Intent(Intent.ACTION_VIEW)
                  .setDataAndType(data.getData(), "application/x-bittorrent"));
    deck.link(data.getDataString());
  }
  @Override
  public void shareFile(String id) {
    String saved = store.getString("published" + id, null);
    if (saved == null)
      return;
    Uri file = Uri.parse(saved);
    try {
      String mime = getContentResolver().getType(file);
      if (mime != null) {
        Intent share = new Intent(Intent.ACTION_SEND)
                           .setType(mime)
                           .putExtra(Intent.EXTRA_STREAM, file)
                           .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        share.setClipData(ClipData.newRawUri("Download", file));
        startActivity(Intent.createChooser(share, null));
        return;
      }
    } catch (ActivityNotFoundException | SecurityException | IllegalArgumentException unavailable) {
      // The download may have been moved since publication.
    }
    folder();
  }
  @Override
  public void copyLink(String id) {
    String link = store.getString(id, null);
    if (link != null && !link.startsWith("content://"))
      getSystemService(ClipboardManager.class)
          .setPrimaryClip(ClipData.newPlainText("Download link", link));
  }
  @Override
  public void folder() {
    Uri directory = DocumentsContract.buildDocumentUri(
        "com.android.externalstorage.documents", "primary:Download/mydl");
    try {
      startActivity(new Intent(Intent.ACTION_VIEW)
                        .setDataAndType(directory, DocumentsContract.Document.MIME_TYPE_DIR));
      return;
    } catch (ActivityNotFoundException | SecurityException unavailable) {
      // Some system file managers only support the Downloads root.
    }
    try {
      startActivity(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS));
    } catch (ActivityNotFoundException unavailable) {
      Intent files = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                         .addCategory(Intent.CATEGORY_OPENABLE)
                         .setType("*/*");
      if (files.resolveActivity(getPackageManager()) != null)
        startActivity(files);
    }
  }
  private final java.util.concurrent.ExecutorService lookups =
      java.util.concurrent.Executors.newFixedThreadPool(2);
  private java.util.concurrent.Future<?> lookup;
  @Override
  public void fetchName(String link, java.util.function.Consumer<String> callback) {
    if (lookup != null)
      lookup.cancel(true);
    lookup = lookups.submit(() -> {
      String name = DownloadName.fetch(link);
      runOnUiThread(() -> {
        if (!isDestroyed() && !isFinishing())
          callback.accept(name);
      });
    });
  }
  @Override
  public void begin(String link, int lanes, String filename) {
    link = link.trim();
    if (link.startsWith("content://") &&
        !link.equals(getIntent().getDataString()))
      return;
    for (Map.Entry<String, ?> entry : store.getAll().entrySet())
      if (entry.getKey().startsWith("job") && link.equals(entry.getValue())) {
        render();
        return;
      }
    long now = System.currentTimeMillis();
    while (store.contains("job" + now))
      now++;
    String id = "job" + now;
    Uri uri = Uri.parse(link);
    boolean unpack = preferences().getDefaults().getExtract() &&
        !"magnet".equals(uri.getScheme()) && !"content".equals(uri.getScheme()) &&
        uri.getEncodedPath() != null &&
        uri.getEncodedPath().matches("(?i).*\\.(zip|tar|gz|xz|bz2|zst|tgz|txz|tbz2|tzst)");
    store.edit()
        .putString(id, link)
        .putInt("lanes" + id, unpack ? 1 : lanes)
        .putString("filename" + id, DownloadName.clean(filename))
        .putBoolean("unpack" + id, unpack)
        .apply();
    start(id);
  }
  void start(String id) {
    startForegroundService(
        new Intent(this, Transfers.class).putExtra("id", id));
  }
  void render() {
    ArrayList<Deck.Job> jobs = new ArrayList<>();
    ArrayList<String> ids = new ArrayList<>();
    for (String id : store.getAll().keySet())
      if (id.startsWith("job"))
        ids.add(id);
    Collections.sort(ids, Collections.reverseOrder());
    for (String id : ids) {
      Uri uri = Uri.parse(store.getString(id, ""));
      String title = store.getString("filename" + id, displayName(uri));
      boolean active = Transfers.pending.contains(id);
      String state = Transfers.live.getOrDefault(
          id, store.getString("state" + id, "Paused"));
      boolean done = state.equals("Complete");
      if (!active && !done && !state.startsWith("Stopped"))
        state = "Paused";
      String source = uri.getHost();
      if (source == null || source.equals(title) || "content".equals(uri.getScheme()))
        source = "";
      boolean failed = state.startsWith("Stopped") && !state.equals("Stopped · paused");
      Deck.Action action = done ? Deck.Action.Clear
          : active ? (state.equals("Saving") || state.equals("Pausing")
                          ? Deck.Action.Wait : Deck.Action.Pause)
          : failed ? Deck.Action.Retry : Deck.Action.Resume;
      jobs.add(new Deck.Job(id, title == null ? "Download" : title, source, !"content".equals(uri.getScheme()), state,
                            active ? "" : Transfers.detail(store, id), action,
                            done && Transfers.canOpen(store, id),
                            store.getInt("lanes" + id, 4),
                            store.getBoolean("unpack" + id, false),
                            done ? publishedPath(id) : "", () -> {
        if (active)
          Transfers.pause(this, id);
        else if (!done)
          start(id);
        else if (!Transfers.open(this, id))
          folder();
      }, () -> Transfers.discard(this, id)));
    }
    deck.submit(jobs);
  }
}
