package app.muxer.client;
import android.util.Base64;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

/** 订阅导入：拉取 -> base64/明文链接解析 -> 生成 sing-box 配置 JSON 存本机。链接不外发。 */
final class Subscription {
  static class Node { String name, proto, server; int port; JSONObject outbound; }

  static String fetch(String url) throws IOException {
    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
    c.setConnectTimeout(10000); c.setReadTimeout(15000);
    c.setRequestProperty("User-Agent", "Muxer/0.2.0");
    try (InputStream in = c.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      byte[] buf = new byte[8192]; int n;
      while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); if (out.size() > 4_000_000) break; }
      return out.toString("UTF-8");
    } finally { c.disconnect(); }
  }

  static String maybeDecode(String body) {
    String t = body.trim();
    if (t.contains("://") || t.contains("proxies:")) return t;
    try {
      String s = t.replaceAll("\\s", "").replace('-', '+').replace('_', '/');
      while (s.length() % 4 != 0) s += "=";
      String d = new String(Base64.decode(s, Base64.DEFAULT), StandardCharsets.UTF_8);
      return d.contains("://") ? d : t;
    } catch (Exception e) { return t; }
  }

  static List<Node> parse(String body) {
    List<Node> nodes = new ArrayList<>();
    for (String line : maybeDecode(body).split("\\r?\\n")) {
      line = line.trim(); if (line.isEmpty()) continue;
      try {
        Node n = null;
        if (line.startsWith("ss://")) n = parseSs(line);
        else if (line.startsWith("vless://")) n = parseUrl(line, "vless");
        else if (line.startsWith("trojan://")) n = parseUrl(line, "trojan");
        else if (line.startsWith("hysteria2://") || line.startsWith("hy2://")) n = parseUrl(line, "hysteria2");
        else if (line.startsWith("vmess://")) n = parseVmess(line);
        if (n != null && n.server != null && n.port > 0) nodes.add(n);
      } catch (Exception ignored) {}
      if (nodes.size() >= 500) break;
    }
    return nodes;
  }

  private static String frag(String s, String def) {
    int i = s.indexOf('#'); if (i < 0) return def;
    try { return URLDecoder.decode(s.substring(i + 1), "UTF-8"); } catch (Exception e) { return def; }
  }
  private static Map<String,String> query(String s) {
    Map<String,String> m = new HashMap<>();
    int i = s.indexOf('?'); if (i < 0) return m;
    String q = s.substring(i + 1); int h = q.indexOf('#'); if (h >= 0) q = q.substring(0, h);
    for (String p : q.split("&")) { String[] kv = p.split("=", 2);
      try { m.put(kv[0], kv.length > 1 ? URLDecoder.decode(kv[1], "UTF-8") : ""); } catch (Exception ignored) {} }
    return m;
  }
  private static Node base(String proto, String name, String host, int port) throws JSONException {
    Node n = new Node(); n.proto = proto; n.name = name; n.server = host; n.port = port;
    n.outbound = new JSONObject().put("type", proto).put("tag", name)
        .put("server", host).put("server_port", port);
    return n;
  }
  private static Node parseSs(String line) throws Exception {
    String name = frag(line, "Shadowsocks");
    String rest = line.substring(5); int h = rest.indexOf('#'); if (h >= 0) rest = rest.substring(0, h);
    String userInfo, hostPort;
    int at = rest.lastIndexOf('@');
    if (at >= 0) { userInfo = rest.substring(0, at); hostPort = rest.substring(at + 1);
      if (!userInfo.contains(":")) userInfo = new String(Base64.decode(pad(userInfo), Base64.DEFAULT), StandardCharsets.UTF_8);
    } else {
      String d = new String(Base64.decode(pad(rest), Base64.DEFAULT), StandardCharsets.UTF_8);
      int a2 = d.lastIndexOf('@'); userInfo = d.substring(0, a2); hostPort = d.substring(a2 + 1);
    }
    String[] up = userInfo.split(":", 2); String[] hp = hostPort.split(":");
    Node n = base("shadowsocks", name, hp[0], Integer.parseInt(hp[hp.length - 1].replaceAll("[^0-9]", "")));
    n.outbound.put("method", up[0]).put("password", up.length > 1 ? up[1] : "");
    return n;
  }
  private static String pad(String s) { s = s.replace('-', '+').replace('_', '/'); while (s.length() % 4 != 0) s += "="; return s; }

  private static Node parseUrl(String line, String proto) throws Exception {
    URI u = new URI(line.replace("hy2://", "hysteria2://"));
    String name = frag(line, proto);
    Node n = base(proto, name, u.getHost(), u.getPort());
    String user = u.getUserInfo() == null ? "" : URLDecoder.decode(u.getUserInfo(), "UTF-8");
    Map<String,String> q = query(line);
    if (proto.equals("vless")) {
      n.outbound.put("uuid", user);
      if (q.containsKey("flow")) n.outbound.put("flow", q.get("flow"));
      JSONObject tls = new JSONObject().put("enabled", true)
          .put("server_name", q.getOrDefault("sni", u.getHost()));
      if ("reality".equals(q.get("security")))
        tls.put("reality", new JSONObject().put("enabled", true)
            .put("public_key", q.getOrDefault("pbk", "")).put("short_id", q.getOrDefault("sid", "")));
      n.outbound.put("tls", tls);
    } else if (proto.equals("trojan")) {
      n.outbound.put("password", user);
      n.outbound.put("tls", new JSONObject().put("enabled", true)
          .put("server_name", q.getOrDefault("sni", u.getHost())));
    } else if (proto.equals("hysteria2")) {
      n.outbound.put("password", user);
      n.outbound.put("tls", new JSONObject().put("enabled", true)
          .put("server_name", q.getOrDefault("sni", u.getHost())));
    }
    return n;
  }
  private static Node parseVmess(String line) throws Exception {
    String d = new String(Base64.decode(pad(line.substring(8).trim()), Base64.DEFAULT), StandardCharsets.UTF_8);
    JSONObject j = new JSONObject(d);
    Node n = base("vmess", j.optString("ps", "VMess"), j.optString("add"), j.optInt("port"));
    n.outbound.put("uuid", j.optString("id")).put("security", j.optString("scy", "auto"));
    if ("tls".equals(j.optString("tls")))
      n.outbound.put("tls", new JSONObject().put("enabled", true)
          .put("server_name", j.optString("sni", j.optString("add"))));
    return n;
  }

  /** sing-box 配置：TUN 入站 + 国内直连兜底 + 节点选择器。规则集本地打包。 */
  static JSONObject singBoxConfig(List<Node> nodes, String baseDir) throws JSONException {
    JSONArray outbounds = new JSONArray();
    JSONArray tags = new JSONArray();
    for (Node n : nodes) { outbounds.put(n.outbound); tags.put(n.name); }
    outbounds.put(new JSONObject().put("type", "selector").put("tag", "proxy")
        .put("outbounds", tags).put("default", nodes.isEmpty() ? "" : nodes.get(0).name));
    outbounds.put(new JSONObject().put("type", "direct").put("tag", "direct"));
    JSONObject cfg = new JSONObject();
    cfg.put("log", new JSONObject().put("level", "warn"));
    cfg.put("dns", new JSONObject()
        .put("servers", new JSONArray()
            .put(new JSONObject().put("tag", "dns-cn").put("type", "udp").put("server", "223.5.5.5").put("detour", "direct"))
            .put(new JSONObject().put("tag", "dns-remote").put("type", "https").put("server", "8.8.8.8").put("detour", "proxy")))
        .put("rules", new JSONArray().put(new JSONObject()
            .put("rule_set", new JSONArray().put("geosite-cn")).put("server", "dns-cn")))
        .put("final", "dns-remote"));
    cfg.put("inbounds", new JSONArray().put(new JSONObject()
        .put("type", "tun").put("tag", "tun-in").put("address", new JSONArray().put("172.19.0.1/30"))
        .put("auto_route", true).put("strict_route", true)));
    cfg.put("outbounds", outbounds);
    cfg.put("route", new JSONObject()
        .put("rules", new JSONArray()
            .put(new JSONObject().put("action", "sniff"))
            .put(new JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
            .put(new JSONObject().put("ip_is_private", true).put("outbound", "direct"))
            .put(new JSONObject().put("rule_set", new JSONArray().put("geosite-cn").put("geoip-cn"))
                .put("outbound", "direct")))
        .put("rule_set", new JSONArray()
            .put(ruleSet("geosite-cn", baseDir + "/ruleset/geosite-cn.srs"))
            .put(ruleSet("geoip-cn", baseDir + "/ruleset/geoip-cn.srs")))
        .put("final", "proxy").put("auto_detect_interface", true)
        .put("default_domain_resolver", "dns-cn"));
    return cfg;
  }
  private static JSONObject ruleSet(String tag, String path) throws JSONException {
    // 规则集随 APK 打包到私有目录，离线可用
    return new JSONObject().put("tag", tag).put("type", "local").put("format", "binary")
        .put("path", path);
  }
  private Subscription() {}
}
