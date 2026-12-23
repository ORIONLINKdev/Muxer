package app.muxer.client;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.net.VpnService;
import android.os.IBinder;
import android.util.Log;

import io.nekohasekai.libbox.CommandServer;
import io.nekohasekai.libbox.CommandServerHandler;
import io.nekohasekai.libbox.LibboxKt;
import io.nekohasekai.libbox.OverrideOptions;
import io.nekohasekai.libbox.SetupOptions;
import io.nekohasekai.libbox.SystemProxyStatus;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Muxer VPN 服务：sing-box libbox 内核（GPL-3.0，官方源码自编译）+ 国内应用不进隧道。 */
public class MuxerVpnService extends VpnService implements CommandServerHandler {
  private static final String TAG = "MuxerVPN";
  static final String ACTION_START = "app.muxer.START";
  static final String ACTION_STOP = "app.muxer.STOP";
  static volatile boolean running = false;
  static volatile String lastError = "";
  interface StateListener { void onState(String state, String message); }
  static volatile StateListener stateListener;

  private final ExecutorService executor = Executors.newSingleThreadExecutor();
  private CommandServer commandServer;
  private MuxerPlatform platform;
  private static boolean setupDone = false;

  @Override public int onStartCommand(Intent intent, int flags, int startId) {
    String action = intent != null ? intent.getAction() : ACTION_START;
    if (ACTION_STOP.equals(action)) {
      executor.execute(this::stopCore);
      return START_NOT_STICKY;
    }
    startForeground(1, notification("Muxer 连接中"));
    executor.execute(this::startCore);
    return START_STICKY;
  }

  private synchronized void startCore() {
    if (running) { notifyState("on", ""); return; }
    try {
      File configFile = new File(getFilesDir(), "sing-box.json");
      if (!configFile.exists()) throw new Exception("先导入订阅再连接");
      String config = new String(Files.readAllBytes(configFile.toPath()), StandardCharsets.UTF_8);
      copyRuleSets();
      ensureSetup();
      LibboxKt.checkConfig(config);
      platform = new MuxerPlatform(this);
      commandServer = LibboxKt.newCommandServer(this, platform);
      commandServer.start();
      commandServer.startOrReloadService(config,
          new OverrideOptions(false, Collections.emptyList(), Collections.emptyList()));
      running = true;
      lastError = "";
      startForeground(1, notification("Muxer 已连接 · 国内应用直连"));
      Log.i(TAG, "core started, libbox " + LibboxKt.version());
      notifyState("on", "");
    } catch (Throwable e) {
      Log.e(TAG, "start failed", e);
      lastError = e.getMessage() != null ? e.getMessage() : e.toString();
      cleanup();
      notifyState("off", "连接失败：" + lastError);
      stopForeground(true);
      stopSelf();
    }
  }

  private synchronized void stopCore() {
    cleanup();
    notifyState("off", "");
    stopForeground(true);
    stopSelf();
  }

  private void cleanup() {
    running = false;
    if (commandServer != null) {
      try { commandServer.closeService(); } catch (Throwable ignored) {}
      try { commandServer.close(); } catch (Throwable ignored) {}
      commandServer = null;
    }
    if (platform != null) { platform.closeTun(); platform = null; }
  }

  private void ensureSetup() {
    if (setupDone) return;
    File base = getFilesDir();
    File working = new File(base, "working"); working.mkdirs();
    File temp = getCacheDir();
    LibboxKt.setup(new SetupOptions(
        base.getAbsolutePath(), working.getAbsolutePath(), temp.getAbsolutePath(),
        true, 0, "", 3000L, false, "muxer", "0.2.0", "0.2.0",
        false, false, 0L, false, ""));
    try { LibboxKt.setLocale("zh_CN"); } catch (Throwable ignored) {}
    setupDone = true;
  }

  /** 规则集随 APK 打包，首次启动拷到私有目录，离线可用、不依赖下载。 */
  private void copyRuleSets() {
    File dir = new File(getFilesDir(), "ruleset");
    dir.mkdirs();
    for (String name : new String[]{"geosite-cn.srs", "geoip-cn.srs"}) {
      File out = new File(dir, name);
      if (out.exists() && out.length() > 0) continue;
      try (InputStream in = getAssets().open("ruleset/" + name);
           FileOutputStream os = new FileOutputStream(out)) {
        byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
      } catch (Exception e) { Log.w(TAG, "copy ruleset " + name, e); }
    }
  }

  private void notifyState(String state, String message) {
    StateListener l = stateListener;
    if (l != null) l.onState(state, message);
  }

  private Notification notification(String text) {
    String ch = "muxer-vpn";
    NotificationManager nm = getSystemService(NotificationManager.class);
    if (nm != null && nm.getNotificationChannel(ch) == null)
      nm.createNotificationChannel(new NotificationChannel(ch, "Muxer", NotificationManager.IMPORTANCE_LOW));
    Intent open = new Intent(this, MainActivity.class);
    PendingIntent pi = PendingIntent.getActivity(this, 0, open,
        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    return new Notification.Builder(this, ch)
        .setSmallIcon(android.R.drawable.stat_sys_upload_done)
        .setContentTitle("Muxer").setContentText(text).setOngoing(true)
        .setContentIntent(pi).build();
  }

  @Override public void onRevoke() {
    executor.execute(this::stopCore);
    super.onRevoke();
  }
  @Override public void onDestroy() {
    cleanup();
    executor.shutdown();
    super.onDestroy();
  }
  @Override public IBinder onBind(Intent intent) { return super.onBind(intent); }

  // CommandServerHandler
  @Override public void serviceStop() { executor.execute(this::stopCore); }
  @Override public void serviceReload() { executor.execute(() -> { cleanup(); startCore(); }); }
  @Override public SystemProxyStatus getSystemProxyStatus() { return new SystemProxyStatus(false, false); }
  @Override public void setSystemProxyEnabled(boolean enabled) {}
  @Override public void triggerNativeCrash() {}
  @Override public void writeDebugMessage(String message) { Log.d(TAG, message); }
  @Override public int connectSSHAgent() throws Exception { throw new Exception("unsupported"); }
}
