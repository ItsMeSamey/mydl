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
  static volatile Runnable observer;
  private final Handler main = new Handler(Looper.getMainLooper());
  private long lastNote;
  private void progress(String id, String text) {
    if (text.equals(live.put(id, text)))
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
  static void pause(Context c, String id) {
    try {
      File d = dir(c, id);
      d.mkdirs();
      new File(d, "pause").createNewFile();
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
    String id = intent.getStringExtra("id");
    startForeground(15, note("Preparing download"));
    if (!pending.add(id)) {
      pool.execute(() -> stopSelfResult(start));
      return START_NOT_STICKY;
    }
    File d = dir(this, id);
    d.mkdirs();
    new File(d, "pause").delete();
    store.edit().putString("state" + id, "Queued").apply();
    pool.execute(() -> {
      String state = "Stopped · interrupted";
      try {
        state = runJob(id, d);
      } catch (Exception e) {
        state = "Stopped · " + e.getClass().getSimpleName();
      }
      pending.remove(id);
      live.remove(id);
      store.edit().putString("state" + id, state).apply();
      stopSelfResult(start);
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
      env.put("CA_FILE", certs().getAbsolutePath());
      env.put("LANES", "" + store.getInt("lanes" + id, 4));
      env.put("LIMIT_KIB", "" + store.getInt("cap" + id, 0));
      if (store.getBoolean("unpack" + id, false))
        env.put("UNPACK", "1");
      String source = store.getString(id, "");
      if (source.startsWith("content://")) {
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
                throw new IOException();
              out.write(buffer, 0, n);
            }
          }
          if (!tmp.renameTo(descriptor))
            throw new IOException();
        }
        source = "mydl:local.torrent";
      }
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
    progress(id, "Saving");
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
    publish(payload, "Download/mydl/");
    new File(d, "source.torrent").delete();
    new File(d, "done").delete();
    new File(d, "identity").delete();
    new File(d, ".lock").delete();
    d.delete();
    return "Complete";
  }
  private void publish(File file, String path) throws IOException {
    if (java.nio.file.Files.isSymbolicLink(file.toPath()))
      throw new IOException();
    if (file.isDirectory()) {
      File[] children = file.listFiles();
      if (children == null)
        throw new IOException();
      for (File child : children)
        publish(child,
                path + (child.isDirectory() ? child.getName() + "/" : ""));
      file.delete();
      return;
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
  }
}
