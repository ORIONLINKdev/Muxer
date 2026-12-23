package app.muxer.client;
import android.app.Activity;
import android.content.Intent;
import android.net.VpnService;
import android.os.Bundle;
import android.view.View;
import android.webkit.*;
import org.json.JSONArray;
import java.io.File;
import java.io.FileWriter;
import java.util.List;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
  private WebView web;
  private static final int REQ_VPN = 1001;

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
    if (MuxerVpnService.running)
      web.postDelayed(() -> js("window.__vpnState&&__vpnState('on','')"), 600);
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
          String body = Subscription.fetch(url.trim());
          List<Subscription.Node> nodes = Subscription.parse(body);
          if (nodes.isEmpty()) {
            js("window.__subResult&&__subResult(0," + q("未解析到节点，请检查订阅链接") + ",'[]')");
            return;
          }
          // 配置与订阅只存本机私有目录
          try (FileWriter w = new FileWriter(new File(getFilesDir(), "sing-box.json"))) {
            w.write(Subscription.singBoxConfig(nodes, getFilesDir().getAbsolutePath()).toString(2));
          }
          getSharedPreferences("muxer", MODE_PRIVATE).edit()
              .putString("subscription_url", url.trim()).putInt("node_count", nodes.size()).apply();
          JSONArray arr = new JSONArray();
          for (Subscription.Node n : nodes) arr.put(new JSONArray().put(n.name).put(n.proto));
          js("window.__subResult&&__subResult(" + nodes.size() + ","
              + q("订阅已导入 · " + nodes.size() + " 个节点") + "," + q(arr.toString()) + ")");
        } catch (Exception e) {
          js("window.__subResult&&__subResult(0," + q("导入失败：" + e.getMessage()) + ",'[]')");
        }
      });
    }
  }

  private void startVpn() {
    js("window.__vpnState&&__vpnState('connecting','')");
    Intent start = new Intent(this, MuxerVpnService.class)
        .setAction(MuxerVpnService.ACTION_START);
    startForegroundService(start);
  }
  @Override protected void onActivityResult(int req, int res, Intent data) {
    super.onActivityResult(req, res, data);
    if (req == REQ_VPN) {
      if (res == RESULT_OK) startVpn();
      else js("window.__vpnState&&__vpnState('off'," + q("未授权 VPN，未连接") + ")");
    }
  }
  @Override public void onBackPressed() {
    if (web.canGoBack()) web.goBack(); else super.onBackPressed();
  }
}
