package app.smallthingz.mydl;
import android.app.*;
import android.content.*;
import android.os.*;
import android.provider.MediaStore;
import java.io.*;
import java.security.KeyStore;
import java.util.*;
import java.util.concurrent.*;

public final class Transfers extends Service {
  static final Set<String> pending = ConcurrentHashMap.newKeySet();
  static final Map<String, String> live = new ConcurrentHashMap<>();
  // A paused job may be requeued before the current transfer ends. Each
  // submission has a token so an old runnable cannot claim a later retry.
  private static final Map<String, Object> queued = new ConcurrentHashMap<>();
  static volatile Runnable observer;
  static String detail(SharedPreferences prefs, String id) {
    long bytes = prefs.getLong("bytes" + id, -1);
    if (bytes < 0)
      return prefs.getString("snapshot" + id, "");
    if (bytes < 1024)
      return bytes + " B";
    String[] units = {"KiB", "MiB", "GiB", "TiB", "PiB", "EiB"};
    double size = bytes / 1024.0;
    int unit = 0;
    while (size >= 1024 && unit < units.length - 1) {
      size /= 1024;
      unit++;
    }
    return String.format(Locale.ROOT, size == Math.floor(size) ? "%.0f %s" : "%.1f %s",
                         size, units[unit]);
  }
  private final Handler main = new Handler(Looper.getMainLooper());
  private long lastNote;
  private boolean foreground;
  private void progress(String id, String text) {
    if ("Pausing".equals(live.get(id)) || text.equals(live.put(id, text)))
      return;
    if (observer != null)
      main.post(() -> {
        Runnable draw = observer;
        if (draw != null)
          draw.run();
      });
    long now = SystemClock.elapsedRealtime();
    if (now - lastNote > 3000) {
      notify.notify(15, note(text));
      lastNote = now;
    }
  }
  private final ExecutorService pool = Executors.newSingleThreadExecutor();
  private SharedPreferences store;
  private NotificationManager notify;
  private static File dir(Context c, String id) {
    return new File(c.getNoBackupFilesDir(), id);
  }
  static boolean canOpen(SharedPreferences prefs, String id) {
    return prefs.contains("published" + id);
  }
  static boolean open(Context context, String id) {
    String saved = context.getSharedPreferences("transfers", 0)
                       .getString("published" + id, null);
    if (saved == null)
      return false;
    android.net.Uri uri = android.net.Uri.parse(saved);
    try {
      String type = context.getContentResolver().getType(uri);
      if (type == null)
        return false;
      context.startActivity(new Intent(Intent.ACTION_VIEW)
                                .setDataAndType(uri, type)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
      return true;
    } catch (ActivityNotFoundException | SecurityException | IllegalArgumentException e) {
      return false;
    }
  }
  // Published files live in MediaStore. Discard only this job's private
  // state, including partially extracted trees, without following symlinks.
  static void discard(Context c, String id) {
    if (id == null || !id.matches("job[0-9]+") || pending.contains(id))
      return;
    File staging = dir(c, id);
    SharedPreferences.Editor edit = c.getSharedPreferences("transfers", 0).edit();
    for (String key : new String[]{"", "state", "snapshot", "bytes", "published", "lanes", "cap", "unpack"})
      edit.remove(key + id);
    edit.apply();
    CompletableFuture.runAsync(() -> deleteTree(staging));
  }
  private static void deleteTree(File entry) {
    if (!java.nio.file.Files.isSymbolicLink(entry.toPath()) && entry.isDirectory()) {
      File[] children = entry.listFiles();
      if (children != null)
        for (File child : children)
          deleteTree(child);
    }
    entry.delete();
  }
  static void pause(Context c, String id) {
    if (!pending.contains(id))
      return;
    if (queued.remove(id) != null) {
      pending.remove(id);
      c.getSharedPreferences("transfers", 0).edit()
          .putString("state" + id, "Stopped · paused").apply();
      return;
    }
    if ("Saving".equals(live.get(id)))
      return;
    try {
      File d = dir(c, id);
      d.mkdirs();
      new File(d, "pause").createNewFile();
      live.computeIfPresent(id, (key, value) -> "Pausing");
      Runnable draw = observer;
      if (draw != null)
        draw.run();
    } catch (IOException ignored) {
    }
  }
  @Override
  public IBinder onBind(Intent i) {
    return null;
  }
  @Override
  public void onCreate() {
    store = getSharedPreferences("transfers", 0);
    notify = getSystemService(NotificationManager.class);
    notify.createNotificationChannel(new NotificationChannel(
        "jobs", "Transfers", NotificationManager.IMPORTANCE_LOW));
  }
  private Notification note(String state) {
    return new Notification.Builder(this, "jobs")
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setOnlyAlertOnce(true)
        .setContentTitle("mydl")
        .setContentText(state)
        .setOngoing(true)
        .setContentIntent(
            PendingIntent.getActivity(this, 0, new Intent(this, Main.class),
                                      PendingIntent.FLAG_IMMUTABLE))
        .build();
  }
  @Override
  public int onStartCommand(Intent intent, int flags, int start) {
    String id = intent == null ? null : intent.getStringExtra("id");
    if (!foreground) {
      startForeground(15, note("Preparing download"));
      foreground = true;
    }
    if (id == null || !store.contains(id) || !id.matches("job[0-9]+") ||
        "Complete".equals(store.getString("state" + id, "")) || !pending.add(id)) {
      pool.execute(() -> stopSelfResult(start));
      return START_NOT_STICKY;
    }
    File d = dir(this, id);
    d.mkdirs();
    new File(d, "pause").delete();
    Object token = new Object();
    queued.put(id, token);
    store.edit().putString("state" + id, "Queued").apply();
    pool.execute(() -> {
      if (!queued.remove(id, token)) {
        stopSelfResult(start);
        return;
      }
      lastNote = -3001;
      String state;
      try {
        state = runJob(id, d);
      } catch (SecurityException e) {
        state = "Stopped · storage access denied";
      } catch (FileNotFoundException e) {
        state = "Stopped · file unavailable";
      } catch (IOException e) {
        state = "Stopped · check storage space and file access";
      } catch (Exception e) {
        state = "Stopped · transfer interrupted";
      }
      SharedPreferences.Editor edit = store.edit().putString("state" + id, state);
      if (state.equals("Complete")) {
        edit.remove("snapshot" + id);
      } else {
        String amount = metadata(d, "snapshot");
        if (!amount.isEmpty())
          edit.putString("snapshot" + id, amount);
      }
      main.post(() -> {
        live.remove(id);
        pending.remove(id);
        edit.apply();
        stopSelfResult(start);
      });
    });
    return START_NOT_STICKY;
  }
  @Override
  public void onTimeout(int start, int type) {
    for (String id : pending)
      pause(this, id);
    stopSelf();
  }
  @Override
  public void onDestroy() {
    pool.shutdown();
    super.onDestroy();
  }
  private File certs() throws Exception {
    File pem = new File(getCacheDir(), "roots.pem");
    if (pem.isFile() && pem.length() > 0 &&
        System.currentTimeMillis() - pem.lastModified() < 86400000)
      return pem;
    KeyStore roots = KeyStore.getInstance("AndroidCAStore");
    roots.load(null, null);
    File tmp = new File(getCacheDir(), "roots.tmp");
    try (PrintWriter out = new PrintWriter(tmp)) {
      for (String key : Collections.list(roots.aliases()))
        if (key.startsWith("system:")) {
          out.println("-----BEGIN CERTIFICATE-----");
          out.println(Base64.getMimeEncoder().encodeToString(
              roots.getCertificate(key).getEncoded()));
          out.println("-----END CERTIFICATE-----");
        }
      if (out.checkError())
        throw new IOException();
    }
    if (!tmp.renameTo(pem))
      throw new IOException();
    return pem;
  }
  private static String metadata(File d, String file) {
    try (BufferedReader reader = new BufferedReader(new FileReader(new File(d, file)))) {
      String line = reader.readLine();
      if (line != null)
        return line.trim();
    } catch (IOException ignored) {
      // The previous engine created an empty marker and no snapshot.
    }
    return "";
  }
  private String runJob(String id, File d) throws Exception {
    if (new File(d, "pause").exists())
      return "Stopped · paused";
    if (!new File(d, "done").exists()) {
      String bin = getApplicationInfo().nativeLibraryDir;
      ProcessBuilder cmd = new ProcessBuilder(bin + "/libmydl.so")
                               .directory(d)
                               .redirectErrorStream(true);
      Map<String, String> env = cmd.environment();
      env.put("HOME", d.getAbsolutePath());
      env.put("ARIA", bin + "/libaria.so");
      env.put("LANES", "" + store.getInt("lanes" + id, 4));
      env.put("LIMIT_KIB", "" + store.getInt("cap" + id, 0));
      if (store.getBoolean("unpack" + id, false))
        env.put("UNPACK", "1");
      String source = store.getString(id, "");
      if (source.startsWith("content://")) {
        progress(id, "Importing torrent");
        File descriptor = new File(d, "source.torrent");
        if (!descriptor.exists()) {
          File tmp = new File(d, "import.tmp");
          try (InputStream in = getContentResolver().openInputStream(
                   android.net.Uri.parse(source));
               OutputStream out = new FileOutputStream(tmp)) {
            int total = 0, n;
            byte[] buffer = new byte[32768];
            while ((n = in.read(buffer)) != -1) {
              if ((total += n) > 16 * 1024 * 1024)
                return "Stopped · torrent file exceeds 16 MiB";
              out.write(buffer, 0, n);
            }
          }
          if (!tmp.renameTo(descriptor))
            throw new IOException();
        }
        source = "mydl:local.torrent";
      }
      progress(id, "Connecting");
      env.put("CA_FILE", certs().getAbsolutePath());
      java.lang.Process p = cmd.start();
      String last = "";
      try (OutputStream input = p.getOutputStream()) {
        input.write(source.getBytes("UTF-8"));
      }
      try (BufferedReader output =
               new BufferedReader(new InputStreamReader(p.getInputStream()))) {
        for (String s; (s = output.readLine()) != null;) {
          if (s.equals(last) || s.equals("Complete"))
            continue;
          if (s.startsWith("[#"))
            s = s.substring(s.indexOf(' ') + 1, s.length() - 1);
          if (s.startsWith("Stopped")) {
            last = s;
            continue;
          }
          last = s;
          progress(id, s);
        }
      }
      if (p.waitFor() != 0)
        return last.startsWith("Stopped") ? last : "Stopped · engine error";
    }
    live.remove(id, "Pausing");
    progress(id, "Saving");
    String bytes = metadata(d, "done");
    if (!bytes.isEmpty()) {
      try {
        store.edit().putLong("bytes" + id, Long.parseLong(bytes)).apply();
      } catch (NumberFormatException ignored) {
        // A missing size should not prevent publishing a finished file.
      }
    }
    File payload = new File(d, "payload");
    String original =
        android.net.Uri.parse(store.getString(id, "")).getLastPathSegment();
    if (original != null &&
        original.matches("[a-zA-Z0-9_-][a-zA-Z0-9._ -]{0,160}")) {
      File[] parts = payload.listFiles();
      if (parts != null)
        for (File part : parts)
          if (part.isFile() && part.getName().startsWith("archive.") &&
              original.toLowerCase(Locale.ROOT)
                  .endsWith(part.getName().substring(7)) &&
              store.getBoolean("unpack" + id, false)) {
            File target = new File(payload, original);
            if (!target.exists())
              part.renameTo(target);
          }
    }
    android.net.Uri published = publish(payload, "Download/mydl/");
    if (published != null)
      store.edit().putString("published" + id, published.toString()).apply();
    new File(d, "source.torrent").delete();
    new File(d, "done").delete();
    new File(d, "pause").delete();
    new File(d, "snapshot").delete();
    new File(d, "identity").delete();
    new File(d, ".lock").delete();
    d.delete();
    return "Complete";
  }
  private android.net.Uri publish(File file, String path) throws IOException {
    if (java.nio.file.Files.isSymbolicLink(file.toPath()))
      throw new IOException();
    if (file.isDirectory()) {
      File[] children = file.listFiles();
      if (children == null)
        throw new IOException();
      android.net.Uri result = null;
      for (File child : children)
        result = publish(child, path + (child.isDirectory() ? child.getName() + "/" : ""));
      file.delete();
      // Multi-file jobs should open Downloads instead of an arbitrary part.
      return children.length == 1 ? result : null;
    }
    ContentValues v = new ContentValues();
    v.put("_display_name", file.getName());
    v.put("relative_path", path);
    v.put("is_pending", 1);
    ContentResolver r = getContentResolver();
    android.net.Uri u = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
    if (u == null)
      throw new IOException();
    try {
      try (InputStream in = new FileInputStream(file);
           OutputStream out = r.openOutputStream(u)) {
        byte[] buf = new byte[131072];
        int n;
        while ((n = in.read(buf)) != -1)
          out.write(buf, 0, n);
      }
      v.clear();
      v.put("is_pending", 0);
      if (r.update(u, v, null, null) != 1)
        throw new IOException();
    } catch (Exception e) {
      r.delete(u, null, null);
      throw e;
    }
    file.delete();
    return u;
  }
}
