package app.smallthingz.mydl;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import java.io.*;
import java.util.*;
import smallthingz.ui.mydl.Deck;

public final class Main extends Activity implements Deck.Actions {
  private Deck deck;
  private SharedPreferences store;
  private final SharedPreferences.OnSharedPreferenceChangeListener refresh =
      (s, k) -> render();
  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    store = getSharedPreferences("transfers", 0);
    deck = new Deck(this, this);
    setContentView(deck);
    if (state == null)
      receive(getIntent());
    else
      deck.link(state.getString("draft", ""));
  }
  @Override
  public void onSaveInstanceState(Bundle s) {
    s.putString("draft", deck.draft());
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
    String text = Intent.ACTION_SEND.equals(data.getAction())
                      ? data.getStringExtra(Intent.EXTRA_TEXT)
                      : data.getDataString();
    if (text == null || text.length() > 16384)
      return;
    for (String part : text.split("\\s+"))
      if (part.matches("(https?://|davs?://|ftp://|magnet:[?])\\S+")) {
        deck.link(part);
        break;
      }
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
  public void folder() {
    startActivity(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS));
  }
  public void begin(String link, int lanes, int cap, boolean unpack) {
    if (link.startsWith("content://") &&
        !link.equals(getIntent().getDataString()))
      return;
    String id = "job" + System.currentTimeMillis();
    store.edit()
        .putString(id, link)
        .putInt("lanes" + id, lanes)
        .putInt("cap" + id, cap)
        .putBoolean("unpack" + id, unpack)
        .apply();
    start(id);
  }
  void start(String id) {
    startForegroundService(
        new Intent(this, Transfers.class).putExtra("id", id));
  }
  void render() {
    deck.clear();
    ArrayList<String> ids = new ArrayList<>();
    for (String id : store.getAll().keySet())
      if (id.startsWith("job"))
        ids.add(id);
    Collections.sort(ids, Collections.reverseOrder());
    if (ids.isEmpty())
      deck.empty();
    for (String id : ids) {
      Uri uri = Uri.parse(store.getString(id, ""));
      String title = "magnet".equals(uri.getScheme())
                         ? "Magnet transfer"
                         : uri.getLastPathSegment();
      if ("content".equals(uri.getScheme()))
        title = "Local torrent";
      if (title == null || title.isEmpty())
        title = uri.getHost();
      boolean active = Transfers.pending.contains(id);
      String state = Transfers.live.getOrDefault(
          id, store.getString("state" + id, "Paused"));
      boolean done = state.equals("Complete");
      if (!active && !done && !state.startsWith("Stopped"))
        state = "Paused";
      deck.job(title, state,
               done     ? "Clear"
               : active ? "Pause"
                        : "Resume",
               () -> {
                 if (done) {
                   store.edit()
                       .remove(id)
                       .remove("state" + id)
                       .remove("lanes" + id)
                       .remove("cap" + id)
                       .remove("unpack" + id)
                       .apply();
                 } else if (active)
                   Transfers.pause(this, id);
                 else
                   start(id);
               });
    }
  }
}
