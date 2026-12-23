package app.muxer.client;
import android.app.Activity;
import android.content.Intent;
import android.net.VpnService;
import android.os.Bundle;
import android.view.View;
import android.webkit.*;
import org.json.*;
import android.net.TrafficStats;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.io.File;
import java.io.FileWriter;
import java.util.List;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
  private WebView web;
  private static final int REQ_VPN = 1001;
  private static final int REQ_SCAN = 1002;

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    web = new WebView(this);
    WebSettings s = web.getSettings();
    s.setJavaScriptEnabled(true);
    s.setDomStorageEnabled(true);
    s.setDatabaseEnabled(false);
    s.setGeolocationEnabled(false);
    s.setSaveFormData(false);
    s.setCacheMode(WebSettings.LOAD_DEFAULT);
    s.setMediaPlaybackRequiresUserGesture(true);
    web.setLayerType(View.LAYER_TYPE_HARDWARE, null);
    web.setOverScrollMode(View.OVER_SCROLL_NEVER);
    web.addJavascriptInterface(new Bridge(), "AndroidBridge");
    web.loadUrl("file:///android_asset/index.html");
    setContentView(web);
    MuxerVpnService.stateListener = (state, msg) ->
        js("window.__vpnState&&__vpnState(" + q(state) + "," + q(msg) + ")");
    web.postDelayed(() -> {
      String nodes = validStoredNodesJson(); // 清掉旧版残留的提示节点（客户端太旧之类）
      String sel = getSharedPreferences("muxer", MODE_PRIVATE).getString("selected_node", "");
      js("window.__loadNodes&&__loadNodes(" + q(nodes) + "," + q(sel) + ")");
      js("window.__vpnState&&__vpnState(" + q(MuxerVpnService.running ? "on" : "off") + ",'')");
    }, 600);
  }

  private void js(String code) { runOnUiThread(() -> web.evaluateJavascript(code, null)); }
  private static String q(String s) { return org.json.JSONObject.quote(s == null ? "" : s); }

  public class Bridge {
    @JavascriptInterface public void toggleVpn() {
      if (MuxerVpnService.running) {
        js("window.__vpnState&&__vpnState('off','')");
        Intent stop = new Intent(MainActivity.this, MuxerVpnService.class)
            .setAction(MuxerVpnService.ACTION_STOP);
        startService(stop);
        return;
      }
      Intent prep = VpnService.prepare(MainActivity.this);
      if (prep != null) { startActivityForResult(prep, REQ_VPN); return; }
      startVpn();
    }
    @JavascriptInterface public void importSubscription(final String url) {
      Executors.newSingleThreadExecutor().execute(() -> {
        try {
          String u = url.trim();
          Subscription.Result res = (u.startsWith("http://") || u.startsWith("https://"))
              ? Subscription.importUrl(u) : Subscription.parseDetailed(u);
          List<Subscription.Node> nodes = res.nodes;
          if (nodes.isEmpty()) {
            // 导入失败也清旧提示节点残留；真实旧节点保留并回传界面刷新
            js("window.__subResult&&__subResult(0," + q(res.detail.isEmpty() ? "未解析到节点" : res.detail)
                + "," + q(validStoredNodesJson()) + ")");
            return;
          }
          // 配置与订阅只存本机私有目录
          try (FileWriter w = new FileWriter(new File(getFilesDir(), "sing-box.json"))) {
            w.write(Subscription.singBoxConfig(nodes, getFilesDir().getAbsolutePath()).toString(2));
          }
          getSharedPreferences("muxer", MODE_PRIVATE).edit()
              .putString("subscription_url", url.trim()).putInt("node_count", nodes.size()).apply();
          JSONArray arr = new JSONArray();
          for (Subscription.Node n : nodes) arr.put(new JSONArray().put(n.name).put(n.proto).put(n.server).put(n.port));
          getSharedPreferences("muxer", MODE_PRIVATE).edit()
              .putString("nodes_json", arr.toString()).putString("selected_node", nodes.get(0).name).apply();
          js("window.__subResult&&__subResult(" + nodes.size() + ","
              + q("订阅已导入 · " + nodes.size() + " 个节点（" + res.format + "）" + (res.unsupported>0 ? "，跳过不支持 "+res.unsupported+" 个" : "")) + "," + q(arr.toString()) + ")");
        } catch (Exception e) {
          js("window.__subResult&&__subResult(0," + q("导入失败：" + (e.getMessage()==null?e.toString():e.getMessage()))
              + "," + q(validStoredNodesJson()) + ")");
        }
      });
    }
    @JavascriptInterface public void startScan() {
      runOnUiThread(() -> startActivityForResult(new Intent(MainActivity.this, ScanActivity.class), REQ_SCAN));
    }
    @JavascriptInterface public String traffic() {
      int uid = android.os.Process.myUid();
      long rx = TrafficStats.getUidRxBytes(uid), tx = TrafficStats.getUidTxBytes(uid);
      return Math.max(0, rx) + "," + Math.max(0, tx);
    }
    @JavascriptInterface public void selectNode(final String name) {
      Executors.newSingleThreadExecutor().execute(() -> {
        try {
          getSharedPreferences("muxer", MODE_PRIVATE).edit().putString("selected_node", name).apply();
          File f = new File(getFilesDir(), "sing-box.json");
          if (f.exists()) {
            JSONObject cfg = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            JSONArray outs = cfg.getJSONArray("outbounds");
            for (int i = 0; i < outs.length(); i++) {
              JSONObject o = outs.getJSONObject(i);
              if ("selector".equals(o.optString("type"))) o.put("default", name);
            }
            Files.write(f.toPath(), cfg.toString(2).getBytes(StandardCharsets.UTF_8));
          }
          if (MuxerVpnService.running) {
            js("window.__vpnState&&__vpnState('connecting','')");
            startService(new Intent(MainActivity.this, MuxerVpnService.class).setAction(MuxerVpnService.ACTION_STOP));
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> startVpn(), 900);
          }
        } catch (Exception e) { js("window.__vpnState&&__vpnState('off'," + q("切换失败：" + e.getMessage()) + ")"); }
      });
    }
    @JavascriptInterface public void speedTest(final String json) {
      Executors.newSingleThreadExecutor().execute(() -> {
        try {
          JSONArray in = new JSONArray(json); int n = in.length();
          long[] lat = new long[n]; Arrays.fill(lat, -1);
          ExecutorService pool = Executors.newFixedThreadPool(Math.min(16, Math.max(1, n)));
          List<Future<?>> fs = new ArrayList<>();
          for (int i = 0; i < n; i++) { final int idx = i;
            fs.add(pool.submit(() -> {
              try {
                JSONArray a = in.getJSONArray(idx);
                long t0 = System.nanoTime();
                try (Socket sock = new Socket()) {
                  sock.connect(new InetSocketAddress(a.getString(0), a.getInt(1)), 3000);
                }
                lat[idx] = Math.max(1, (System.nanoTime() - t0) / 1_000_000);
              } catch (Exception ignored) {}
            }));
          }
          for (Future<?> f : fs) f.get(8, TimeUnit.SECONDS);
          pool.shutdownNow();
          JSONArray out = new JSONArray(); for (long v : lat) out.put(v);
          js("window.__speedResult&&__speedResult(" + q(out.toString()) + ")");
        } catch (Exception e) { js("window.__speedResult&&__speedResult('[]')"); }
      });
    }
  }

  /** 读已存节点并剔除提示节点残留；剔空时同步清选中/计数并删旧配置，避免假节点一直挂在界面上。 */
  private String validStoredNodesJson() {
    try {
      String raw = getSharedPreferences("muxer", MODE_PRIVATE).getString("nodes_json", "[]");
      JSONArray in = new JSONArray(raw), out = new JSONArray();
      for (int i = 0; i < in.length(); i++) {
        JSONArray a = in.optJSONArray(i); if (a == null) continue;
        Subscription.Node n = new Subscription.Node();
        n.name = a.optString(0); n.proto = a.optString(1); n.server = a.optString(2); n.port = a.optInt(3);
        if (!Subscription.isNoticeNode(n)) out.put(a);
      }
      if (out.length() != in.length()) {
        android.content.SharedPreferences.Editor ed = getSharedPreferences("muxer", MODE_PRIVATE).edit()
            .putString("nodes_json", out.toString()).putInt("node_count", out.length());
        if (out.length() == 0) {
          ed.putString("selected_node", "");
          new File(getFilesDir(), "sing-box.json").delete();
        }
        ed.apply();
      }
      return out.toString();
    } catch (Exception e) { return "[]"; }
  }

  private void startVpn() {
    js("window.__vpnState&&__vpnState('connecting','')");
    Intent start = new Intent(this, MuxerVpnService.class)
        .setAction(MuxerVpnService.ACTION_START);
    startForegroundService(start);
  }
  @Override protected void onActivityResult(int req, int res, Intent data) {
    super.onActivityResult(req, res, data);
    if (req == REQ_SCAN) {
      if (res == RESULT_OK && data != null && data.getStringExtra("scan_result") != null) {
        js("window.__toast&&__toast('扫码成功，正在导入…')");
        new Bridge().importSubscription(data.getStringExtra("scan_result"));
      } else js("window.__toast&&__toast('已取消扫码')");
    }
    if (req == REQ_VPN) {
      if (res == RESULT_OK) startVpn();
      else js("window.__vpnState&&__vpnState('off'," + q("未授权 VPN，未连接") + ")");
    }
  }
  @Override public void onBackPressed() {
    if (web.canGoBack()) web.goBack(); else super.onBackPressed();
  }
}
