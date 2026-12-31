package app.smallthingz.mydl;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import java.util.*;
import smallthingz.ui.mydl.Deck;

public final class Main extends Activity implements Deck.Actions {
  private Deck deck;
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
    ArrayList<Deck.Job> jobs = new ArrayList<>();
    ArrayList<String> ids = new ArrayList<>();
    for (String id : store.getAll().keySet())
      if (id.startsWith("job"))
        ids.add(id);
    Collections.sort(ids, Collections.reverseOrder());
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
      String source = uri.getHost();
      if (source == null || source.equals(title) || "content".equals(uri.getScheme()))
        source = "";
      boolean failed = state.startsWith("Stopped") && !state.equals("Stopped · paused");
      Deck.Action action = done ? Deck.Action.Clear
          : active ? (state.equals("Saving") || state.equals("Pausing")
                          ? Deck.Action.Wait : Deck.Action.Pause)
          : failed ? Deck.Action.Retry : Deck.Action.Resume;
      jobs.add(new Deck.Job(id, title == null ? "Download" : title, source, state,
                            active ? "" : Transfers.detail(store, id), action,
                            done && Transfers.canOpen(store, id), () -> {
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
