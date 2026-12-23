package app.muxer.client;
import android.util.Base64;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;
import java.util.zip.GZIPInputStream;

/** 订阅导入：多 UA 拉取 -> Clash YAML / base64 / 明文 / sing-box JSON 解析 -> sing-box 配置。链接只存本机。 */
final class Subscription {
  static class Node { String name, proto, server; int port; JSONObject outbound; }
  static class Result {
    List<Node> nodes = new ArrayList<>();
    String format = "未知", detail = "";
    int unsupported = 0; String unsupportedTypes = "";
    int noticeFiltered = 0;
  }
  static class FetchResult { String body, ua; int status; }

  // 机场按 UA 分发格式：Clash 系拿 YAML，v2rayNG/Shadowrocket 拿 base64 链接，sing-box 拿 JSON。
  // 版本号须跟上各客户端最新版（2026-12-23 核查），太旧会被机场回“客户端太旧”提示节点。
  // 多种 UA 写法：不同面板认的格式不一样（有的认 clash-verge，有的要求 ClashMeta/mihomo 等）。
  private static final String[] UAS = {
    "clash-verge/v2.6.0", "ClashVerge/2.6.0", "clash-verge-rev/2.6.0",
    "ClashMetaForAndroid/2.11.38", "mihomo/1.19.19", "clash.meta/1.19.19",
    "sing-box/1.14.10", "SFA/1.14.10", "v2rayNG/2.3.15", "v2rayN/7.14.0",
    "Shadowrocket/2.2.94", "FlClash/0.8.92", "Hiddify/2.5.7", "Karing/1.2.0",
    "Stash/2.7.1", "Surge/5.16.0", "Quantumult%20X/1.5.0", "Loon/3.2.0",
    "NekoBox/Android/1.3.9", "Mozilla/5.0 (Linux; Android 15) Muxer/0.3.4"
  };
  // flag 参数尝试：Xboard/V2Board 用 flag=clash/sing-box/v2ray…，SSPanel 用 clash=1/sub=3。
  // 每组 {参数名, 参数值, 配套 UA}；原链接已有同名参数时替换其值，不重复追加。
  private static final String[][] FLAG_TRIES = {
    {"flag", "clash", "ClashMetaForAndroid/2.11.38"},
    {"flag", "meta", "mihomo/1.19.19"},
    {"flag", "sing-box", "sing-box/1.14.10"},
    {"flag", "v2ray", "v2rayNG/2.3.15"},
    {"flag", "shadowrocket", "Shadowrocket/2.2.94"},
    {"flag", "stash", "Stash/2.7.1"},
    {"flag", "surge", "Surge/5.16.0"},
    {"flag", "surfboard", "Surfboard/2.24.0"},
    {"flag", "quantumultx", "Quantumult%20X/1.5.0"},
    {"clash", "1", "clash-verge/v2.6.0"},
    {"sub", "3", "clash-verge/v2.6.0"},
    {"sub", "2", "v2rayNG/2.3.15"},
    {"type", "clash", "ClashMetaForAndroid/2.11.38"},
    {"target", "clash", "ClashMetaForAndroid/2.11.38"},
    {"target", "sing-box", "sing-box/1.14.10"},
    {"target", "v2ray", "v2rayNG/2.3.15"},
  };

  /** 给订阅链接加/替换查询参数（保留 token 等原参数与 # 片段）。 */
  static String withParam(String url, String key, String value) {
    String frag = "";
    int h = url.indexOf('#');
    if (h >= 0) { frag = url.substring(h); url = url.substring(0, h); }
    int q = url.indexOf('?');
    if (q < 0) return url + "?" + key + "=" + value + frag;
    String base = url.substring(0, q), query = url.substring(q + 1);
    StringBuilder out = new StringBuilder(); boolean replaced = false;
    for (String part : query.split("&")) {
      if (part.isEmpty()) continue;
      String k = part.contains("=") ? part.substring(0, part.indexOf('=')) : part;
      if (out.length() > 0) out.append('&');
      if (k.equalsIgnoreCase(key)) { out.append(key).append('=').append(value); replaced = true; }
      else out.append(part);
    }
    if (!replaced) { if (out.length() > 0) out.append('&'); out.append(key).append('=').append(value); }
    return base + "?" + out + frag;
  }

  static FetchResult fetch(String url, String ua) throws IOException {
    String cur = url;
    for (int hop = 0; hop < 6; hop++) {
      HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
      c.setConnectTimeout(10000); c.setReadTimeout(15000);
      c.setInstanceFollowRedirects(false);
      c.setRequestProperty("User-Agent", ua);
      c.setRequestProperty("Accept", "*/*");
      c.setRequestProperty("Accept-Encoding", "gzip");
      try {
        int st = c.getResponseCode();
        if (st >= 300 && st < 400 && c.getHeaderField("Location") != null) {
          cur = new URL(new URL(cur), c.getHeaderField("Location")).toString();
          continue;
        }
        InputStream raw = st >= 400 ? c.getErrorStream() : c.getInputStream();
        if (raw == null) throw new IOException("HTTP " + st + "（无响应内容）");
        InputStream in = "gzip".equalsIgnoreCase(c.getContentEncoding()) ? new GZIPInputStream(raw) : raw;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); if (out.size() > 8_000_000) break; }
        FetchResult r = new FetchResult();
        r.body = out.toString("UTF-8"); r.ua = ua; r.status = st;
        if (st >= 400) throw new IOException("HTTP " + st + httpHint(st, r.body));
        return r;
      } finally { c.disconnect(); }
    }
    throw new IOException("重定向次数过多");
  }
  private static String httpHint(int st, String body) {
    String b = body == null ? "" : body.toLowerCase(Locale.ROOT);
    if (st == 401 || st == 403) return "：订阅被拒绝，链接可能过期/流量用完/需重置订阅";
    if (st == 404) return "：链接不存在，请重新复制订阅地址";
    if (b.contains("<html")) return "：服务器返回网页而非订阅";
    return "";
  }

  /** 依次换 UA、再加 flag 参数拉取，解析到真实节点即停；全失败时抛出最具体的原因。
   *  机场回提示节点（客户端太旧等）时过滤后为空，会继续下一种尝试，不会把提示节点当真节点。 */
  static Result importUrl(String url) throws Exception {
    String bestErr = null; Result bestEmpty = null;
    List<String[]> tries = new ArrayList<>(); // {url, ua}
    Set<String> seenTry = new HashSet<>();
    for (String ua : UAS) if (seenTry.add(url + "\n" + ua)) tries.add(new String[]{url, ua});
    for (String[] f : FLAG_TRIES) {
      String u = withParam(url, f[0], f[1]);
      if (seenTry.add(u + "\n" + f[2])) tries.add(new String[]{u, f[2]});
      // flag 链接再配一个通用 Clash UA 兜底
      if (seenTry.add(u + "\n" + UAS[3])) tries.add(new String[]{u, UAS[3]});
    }
    Set<String> seenBody = new HashSet<>();
    int attempts = 0;
    for (String[] t : tries) {
      attempts++;
      try {
        FetchResult fr = fetch(t[0], t[1]);
        if (!seenBody.add(fr.body)) continue; // 同样内容不重复解析
        Result r = parseDetailed(fr.body);
        if (!r.nodes.isEmpty()) return r;
        if (bestEmpty == null || r.detail.length() > bestEmpty.detail.length()) bestEmpty = r;
      } catch (Exception e) {
        if (bestErr == null) bestErr = e.getMessage();
      }
    }
    if (bestEmpty != null && !bestEmpty.detail.isEmpty())
      throw new Exception(bestEmpty.detail + "（已尝试 " + attempts + " 种 UA/flag 组合）");
    throw new Exception(bestErr != null ? bestErr : "拉取失败，请检查网络后重试");
  }

  static String maybeDecode(String body) {
    String t = body.replace("\uFEFF", "").trim();
    if (t.contains("://") || t.contains("proxies:") || t.startsWith("{")) return t;
    try {
      String s = t.replaceAll("\\s", "").replace('-', '+').replace('_', '/');
      while (s.length() % 4 != 0) s += "=";
      String d = new String(Base64.decode(s, Base64.DEFAULT), StandardCharsets.UTF_8);
      return (d.contains("://") || d.contains("proxies:")) ? d : t;
    } catch (Exception e) { return t; }
  }

  static Result parseDetailed(String bodyRaw) {
    Result r = new Result();
    String body = maybeDecode(bodyRaw == null ? "" : bodyRaw);
    String low = body.toLowerCase(Locale.ROOT);
    if (body.trim().isEmpty()) { r.format = "空响应"; r.detail = "服务器返回空内容，订阅可能已失效"; return r; }
    if (low.contains("<html") || low.contains("<!doctype")) {
      r.format = "HTML 网页";
      r.detail = "拿到的是网页不是订阅（可能需登录/链接填错/被拦截），请复制机场的订阅地址而非官网地址";
      return r;
    }
    try {
      if (body.contains("proxies:")) { r.format = "Clash YAML"; parseClash(body, r); }
      else if (body.trim().startsWith("{")) { r.format = "JSON"; parseJson(body, r); }
      else { r.format = bodyRaw.trim().contains("://") ? "明文链接" : "base64 链接"; parseLines(body, r); }
    } catch (Exception e) { r.detail = r.format + " 解析出错：" + e.getMessage(); }
    filterNoticeNodes(r);
    dedupe(r.nodes);
    if (r.nodes.isEmpty() && r.detail.isEmpty()) {
      if (r.noticeFiltered > 0)
        r.detail = "机场仍只返回提示节点（已过滤 " + r.noticeFiltered + " 个），无真实节点；请重置订阅或确认套餐未过期";
      else
        r.detail = "已拿到" + r.format + "但无可用节点"
          + (r.unsupported > 0 ? "（" + r.unsupported + " 个不支持协议：" + r.unsupportedTypes + "）" : "（内容为空或格式异常）");
    }
    return r;
  }
  static List<Node> parse(String body) { return parseDetailed(body).nodes; }

  private static void dedupe(List<Node> nodes) {
    Set<String> seen = new HashSet<>();
    for (Node n : nodes) {
      String baseName = n.name; int i = 2;
      while (!seen.add(n.name)) n.name = baseName + " #" + (i++);
      try { n.outbound.put("tag", n.name); } catch (Exception ignored) {}
    }
  }
  /** 过滤机场提示/信息节点（客户端太旧、剩余流量、套餐到期等），它们不是真节点。
   *  全是提示节点时 nodes 变空，importUrl 会自动换下一个 UA 重试。 */
  private static void filterNoticeNodes(Result r) {
    Iterator<Node> it = r.nodes.iterator();
    while (it.hasNext()) {
      Node n = it.next();
      if (isNoticeNode(n)) { it.remove(); r.noticeFiltered++; }
    }
  }
  private static final String[] NOTICE_KEYWORDS = {
    "客户端太旧", "客户端过旧", "当前客户端", "请升级", "升级客户端", "升级到最新", "最新版本",
    "更换客户端", "官网教程", "版本太旧", "版本过低", "请更新客户端", "更新客户端",
    "剩余流量", "已用流量", "套餐到期", "到期时间", "过期时间", "流量重置", "距离下次重置",
    "防失联", "官网地址", "官网：", "官网:", "订阅过期", "订阅已过期", "账户过期", "流量用完",
    "pleaseupgrade", "upgradeclient", "clientistoold", "outdatedclient", "updateyourclient"
  };
  static boolean isNoticeNode(Node n) {
    String server = n.server == null ? "" : n.server.trim().toLowerCase(Locale.ROOT);
    if (server.equals("127.0.0.1") || server.equals("localhost")
        || server.equals("0.0.0.0") || server.equals("::1")) return true;
    String name = n.name == null ? "" : n.name.toLowerCase(Locale.ROOT).replaceAll("\\s", "");
    for (String kw : NOTICE_KEYWORDS) if (name.contains(kw)) return true;
    return false;
  }
  private static void unsupported(Result r, String type) {
    r.unsupported++;
    if (!r.unsupportedTypes.contains(type))
      r.unsupportedTypes += (r.unsupportedTypes.isEmpty() ? "" : "/") + type;
  }

  // ---------- 明文 / base64 链接 ----------
  private static void parseLines(String body, Result r) {
    for (String line : body.split("\\r?\\n")) {
      line = line.trim(); if (line.isEmpty()) continue;
      // 一行里可能粘连多个链接
      for (String part : line.split("(?=(?<![A-Za-z])(?:vless|vmess|trojan|hysteria2|hy2|tuic|ss)://)")) {
        part = part.trim(); if (part.isEmpty()) continue;
        try {
          Node n = null;
          if (part.startsWith("ss://")) n = parseSs(part);
          else if (part.startsWith("vless://")) n = parseUrl(part, "vless");
          else if (part.startsWith("trojan://")) n = parseUrl(part, "trojan");
          else if (part.startsWith("hysteria2://") || part.startsWith("hy2://")) n = parseUrl(part, "hysteria2");
          else if (part.startsWith("tuic://")) n = parseUrl(part, "tuic");
          else if (part.startsWith("vmess://")) n = parseVmess(part);
          else if (part.contains("://")) { unsupported(r, part.substring(0, part.indexOf("://"))); continue; }
          if (n != null && n.server != null && !n.server.isEmpty() && n.port > 0) r.nodes.add(n);
        } catch (Exception ignored) {}
        if (r.nodes.size() >= 500) return;
      }
    }
  }

  // ---------- sing-box / 通用 JSON ----------
  private static void parseJson(String body, Result r) throws Exception {
    JSONObject j = new JSONObject(body);
    JSONArray outs = j.optJSONArray("outbounds");
    if (outs == null) { r.detail = "JSON 里没有 outbounds，不是 sing-box 配置"; return; }
    Set<String> ok = new HashSet<>(Arrays.asList("shadowsocks","vmess","vless","trojan","hysteria2","tuic","socks","http"));
    for (int i = 0; i < outs.length(); i++) {
      JSONObject o = outs.optJSONObject(i); if (o == null) continue;
      String type = o.optString("type");
      if (!ok.contains(type)) continue;
      Node n = new Node(); n.proto = type; n.name = o.optString("tag", type);
      n.server = o.optString("server"); n.port = o.optInt("server_port");
      n.outbound = o;
      if (!n.server.isEmpty() && n.port > 0) r.nodes.add(n);
    }
  }

  // ---------- Clash YAML ----------
  private static void parseClash(String body, Result r) {
    List<Map<String,String>> proxies = yamlProxies(body);
    if (proxies.isEmpty()) { r.detail = "Clash 配置里 proxies 为空，订阅可能无节点/已过期"; return; }
    for (Map<String,String> p : proxies) {
      try {
        Node n = clashNode(p, r);
        if (n != null && n.server != null && !n.server.isEmpty() && n.port > 0) r.nodes.add(n);
      } catch (Exception ignored) {}
      if (r.nodes.size() >= 500) break;
    }
  }

  /** 轻量 YAML：只取 proxies 列表（块式 + 流式 {..}），嵌套键压平成 parent.child。 */
  static List<Map<String,String>> yamlProxies(String body) {
    List<Map<String,String>> out = new ArrayList<>();
    String[] lines = body.split("\\r?\\n");
    boolean inProxies = false; int proxiesIndent = -1, itemIndent = -1;
    Map<String,String> cur = null; java.util.TreeMap<Integer,String> stack = new java.util.TreeMap<>();
    for (String raw : lines) {
      if (raw.trim().isEmpty() || raw.trim().startsWith("#")) continue;
      int indent = raw.length() - raw.replaceFirst("^\\s+", "").length();
      String line = raw.trim();
      if (!inProxies) {
        if (line.startsWith("proxies:")) {
          inProxies = true; proxiesIndent = indent;
          String rest = line.substring(8).trim();
          if (rest.startsWith("[")) { // 流式整表（少见）
            for (String item : splitFlow(rest)) { Map<String,String> m = flowMap(item); if (!m.isEmpty()) out.add(m); }
            return out;
          }
        }
        continue;
      }
      if (indent <= proxiesIndent && !line.startsWith("-")) break; // proxies 段结束
      if (line.startsWith("- ") || line.equals("-")) {
        if (itemIndent < 0) itemIndent = indent;
        if (indent == itemIndent) {
          cur = new LinkedHashMap<>(); out.add(cur); stack.clear();
          line = line.substring(1).trim();
          if (line.isEmpty()) continue;
          if (line.startsWith("{")) { cur.putAll(flowMap(line)); continue; }
        }
      }
      if (cur == null) continue;
      int colon = line.indexOf(':');
      if (colon < 0) continue;
      String key = unquote(line.substring(0, colon).trim());
      String val = line.substring(colon + 1).trim();
      if (val.isEmpty()) { stack.put(indent, key); continue; }
      if (val.startsWith("{")) { // reality-opts: {public-key: .., short-id: ..}
        for (Map.Entry<String,String> e : flowMap(val).entrySet()) cur.put(key + "." + e.getKey(), e.getValue());
        continue;
      }
      // 嵌套层（ws-opts.path / ws-opts.headers.Host）按缩进栈拼全路径
      stack.keySet().removeIf(k -> k >= indent);
      if (!stack.isEmpty() && !isTopKey(key))
        cur.put(String.join(".", stack.values()) + "." + key, unquote(val));
      else cur.put(key, unquote(val));
    }
    return out;
  }
  private static boolean isTopKey(String k) {
    return Arrays.asList("name","type","server","port","password","uuid","cipher","alterId","network",
      "tls","sni","servername","skip-cert-verify","flow","udp","alpn","obfs","obfs-password",
      "congestion-controller","udp-relay-mode","client-fingerprint","plugin","plugin-opts").contains(k);
  }
  private static List<String> splitFlow(String s) {
    List<String> parts = new ArrayList<>(); int depth = 0; StringBuilder cur = new StringBuilder();
    for (char ch : s.toCharArray()) {
      if (ch == '{') depth++; if (ch == '}') depth--;
      if (ch == ',' && depth == 1 && cur.toString().contains("}")) { parts.add(cur.toString()); cur.setLength(0); continue; }
      cur.append(ch);
    }
    if (cur.length() > 0) parts.add(cur.toString());
    return parts;
  }
  private static Map<String,String> flowMap(String s) {
    Map<String,String> m = new LinkedHashMap<>();
    s = s.trim();
    if (s.startsWith("{")) s = s.substring(1);
    if (s.endsWith("}")) s = s.substring(0, s.length() - 1);
    // 按顶层逗号切分（值里可能有逗号的 alpn 等少见，忽略）
    int depth = 0; StringBuilder cur = new StringBuilder(); List<String> parts = new ArrayList<>();
    boolean inQ = false; char q = 0;
    for (char ch : s.toCharArray()) {
      if (inQ) { if (ch == q) inQ = false; }
      else if (ch == '\'' || ch == '"') { inQ = true; q = ch; }
      else if (ch == '{' || ch == '[') depth++;
      else if (ch == '}' || ch == ']') depth--;
      if (ch == ',' && depth == 0 && !inQ) { parts.add(cur.toString()); cur.setLength(0); continue; }
      cur.append(ch);
    }
    if (cur.length() > 0) parts.add(cur.toString());
    for (String part : parts) {
      int colon = part.indexOf(':'); if (colon < 0) continue;
      String k = unquote(part.substring(0, colon).trim());
      String v = part.substring(colon + 1).trim();
      if (v.startsWith("{")) { for (Map.Entry<String,String> e : flowMap(v).entrySet()) m.put(k + "." + e.getKey(), e.getValue()); }
      else m.put(k, unquote(v));
    }
    return m;
  }
  private static String unquote(String v) {
    v = v.trim();
    // 去行尾注释（值未加引号时）
    if (!v.startsWith("\"") && !v.startsWith("'")) {
      int h = v.indexOf(" #"); if (h > 0) v = v.substring(0, h).trim();
    }
    if (v.length() >= 2 && ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))))
      v = v.substring(1, v.length() - 1).replace("\\\"", "\"").replace("''", "'");
    return v;
  }
  private static boolean truthy(String v) { return v != null && (v.equalsIgnoreCase("true") || v.equals("1")); }

  private static Node clashNode(Map<String,String> p, Result r) throws Exception {
    String type = p.getOrDefault("type", "").toLowerCase(Locale.ROOT);
    String name = p.getOrDefault("name", type);
    String server = p.get("server");
    int port = Integer.parseInt(p.getOrDefault("port", "0").replaceAll("[^0-9]", ""));
    String network = p.getOrDefault("network", "tcp").toLowerCase(Locale.ROOT);
    boolean tlsOn = truthy(p.get("tls")) || type.equals("trojan") || type.equals("hysteria2")
        || type.equals("hy2") || type.equals("tuic");
    String sni = p.getOrDefault("sni", p.getOrDefault("servername", server));
    Node n;
    switch (type) {
      case "ss": case "shadowsocks":
        n = base("shadowsocks", name, server, port);
        n.outbound.put("method", p.getOrDefault("cipher", "aes-128-gcm"))
                  .put("password", p.getOrDefault("password", ""));
        break;
      case "vmess":
        n = base("vmess", name, server, port);
        n.outbound.put("uuid", p.getOrDefault("uuid", ""))
                  .put("security", p.getOrDefault("cipher", "auto"))
                  .put("alter_id", Integer.parseInt(p.getOrDefault("alterId", "0").replaceAll("[^0-9]", "0").isEmpty() ? "0" : p.getOrDefault("alterId","0").replaceAll("[^0-9]","")));
        break;
      case "vless":
        n = base("vless", name, server, port);
        n.outbound.put("uuid", p.getOrDefault("uuid", ""));
        if (p.containsKey("flow")) n.outbound.put("flow", p.get("flow"));
        break;
      case "trojan":
        n = base("trojan", name, server, port);
        n.outbound.put("password", p.getOrDefault("password", ""));
        break;
      case "hysteria2": case "hy2":
        n = base("hysteria2", name, server, port);
        n.outbound.put("password", p.getOrDefault("password", ""));
        if (p.containsKey("obfs-password"))
          n.outbound.put("obfs", new JSONObject().put("type", p.getOrDefault("obfs", "salamander"))
              .put("password", p.get("obfs-password")));
        break;
      case "tuic":
        n = base("tuic", name, server, port);
        n.outbound.put("uuid", p.getOrDefault("uuid", ""))
                  .put("password", p.getOrDefault("password", ""))
                  .put("congestion_control", p.getOrDefault("congestion-controller", "bbr"))
                  .put("udp_relay_mode", p.getOrDefault("udp-relay-mode", "native"));
        break;
      case "socks5": case "socks":
        n = base("socks", name, server, port);
        if (p.containsKey("username")) n.outbound.put("username", p.get("username"))
            .put("password", p.getOrDefault("password", ""));
        break;
      default:
        unsupported(r, type.isEmpty() ? "未知" : type); return null;
    }
    if (tlsOn) {
      JSONObject tls = new JSONObject().put("enabled", true).put("server_name", sni);
      if (truthy(p.get("skip-cert-verify"))) tls.put("insecure", true);
      String pk = p.get("reality-opts.public-key");
      if (pk != null) tls.put("reality", new JSONObject().put("enabled", true)
          .put("public_key", pk).put("short_id", p.getOrDefault("reality-opts.short-id", "")));
      if (p.containsKey("client-fingerprint") || pk != null)
        tls.put("utls", new JSONObject().put("enabled", true)
            .put("fingerprint", p.getOrDefault("client-fingerprint", "chrome")));
      if (p.containsKey("alpn")) {
        JSONArray alpn = new JSONArray();
        for (String a : p.get("alpn").replaceAll("[\\[\\]'\"]", "").split(",")) if (!a.trim().isEmpty()) alpn.put(a.trim());
        if (alpn.length() > 0) tls.put("alpn", alpn);
      }
      n.outbound.put("tls", tls);
    }
    // 传输层 ws/grpc/h2
    if (network.equals("ws")) {
      JSONObject tr = new JSONObject().put("type", "ws")
          .put("path", p.getOrDefault("ws-opts.path", "/"));
      String host = p.get("ws-opts.headers.Host");
      if (host == null) host = p.get("ws-opts.headers.host");
      if (host != null) tr.put("headers", new JSONObject().put("Host", host));
      n.outbound.put("transport", tr);
    } else if (network.equals("grpc")) {
      n.outbound.put("transport", new JSONObject().put("type", "grpc")
          .put("service_name", p.getOrDefault("grpc-opts.grpc-service-name", "")));
    } else if (network.equals("h2") || network.equals("http")) {
      n.outbound.put("transport", new JSONObject().put("type", "http")
          .put("path", p.getOrDefault("h2-opts.path", "/")));
    }
    return n;
  }

  // ---------- URI 链接 ----------
  private static String frag(String s, String def) {
    int i = s.indexOf('#'); if (i < 0) return def;
    try { String v = URLDecoder.decode(s.substring(i + 1), "UTF-8"); return v.isEmpty() ? def : v; }
    catch (Exception e) { return def; }
  }
  private static Map<String,String> query(String s) {
    Map<String,String> m = new HashMap<>();
    int i = s.indexOf('?'); if (i < 0) return m;
    String q = s.substring(i + 1); int h = q.indexOf('#'); if (h >= 0) q = q.substring(0, h);
    for (String p : q.split("&")) { String[] kv = p.split("=", 2);
      try { m.put(URLDecoder.decode(kv[0], "UTF-8"), kv.length > 1 ? URLDecoder.decode(kv[1], "UTF-8") : ""); }
      catch (Exception ignored) {} }
    return m;
  }
  private static Node base(String proto, String name, String host, int port) throws JSONException {
    Node n = new Node(); n.proto = proto; n.name = name; n.server = host; n.port = port;
    n.outbound = new JSONObject().put("type", proto).put("tag", name)
        .put("server", host).put("server_port", port);
    return n;
  }
  private static String b64(String s) {
    return new String(Base64.decode(pad(s.trim()), Base64.DEFAULT), StandardCharsets.UTF_8);
  }
  private static Node parseSs(String line) throws Exception {
    String name = frag(line, "Shadowsocks");
    String rest = line.substring(5); int h = rest.indexOf('#'); if (h >= 0) rest = rest.substring(0, h);
    Map<String,String> q = query(rest);
    int qi = rest.indexOf('?'); if (qi >= 0) rest = rest.substring(0, qi);
    String userInfo, hostPort;
    int at = rest.lastIndexOf('@');
    if (at >= 0) { userInfo = rest.substring(0, at); hostPort = rest.substring(at + 1);
      if (!userInfo.contains(":")) userInfo = b64(URLDecoder.decode(userInfo, "UTF-8"));
      else userInfo = URLDecoder.decode(userInfo, "UTF-8");
    } else {
      String d = b64(rest);
      int a2 = d.lastIndexOf('@'); userInfo = d.substring(0, a2); hostPort = d.substring(a2 + 1);
    }
    String[] up = userInfo.split(":", 2);
    String host; int port;
    if (hostPort.startsWith("[")) { int e = hostPort.indexOf(']'); host = hostPort.substring(1, e);
      port = Integer.parseInt(hostPort.substring(e + 2).replaceAll("[^0-9]", "")); }
    else { int c = hostPort.lastIndexOf(':'); host = hostPort.substring(0, c);
      port = Integer.parseInt(hostPort.substring(c + 1).replaceAll("[^0-9]", "")); }
    Node n = base("shadowsocks", name, host, port);
    n.outbound.put("method", up[0]).put("password", up.length > 1 ? up[1] : "");
    return n;
  }
  private static String pad(String s) { s = s.replace('-', '+').replace('_', '/'); while (s.length() % 4 != 0) s += "="; return s; }

  private static Node parseUrl(String line, String proto) throws Exception {
    String normalized = line.replace("hy2://", "hysteria2://");
    URI u = new URI(normalized);
    String name = frag(line, proto);
    Node n = base(proto, name, u.getHost(), u.getPort());
    String user = u.getUserInfo() == null ? "" : URLDecoder.decode(u.getUserInfo(), "UTF-8");
    Map<String,String> q = query(line);
    String sni = q.getOrDefault("sni", q.getOrDefault("peer", u.getHost()));
    JSONObject tls = new JSONObject().put("enabled", true).put("server_name", sni);
    if ("1".equals(q.get("allowInsecure")) || "1".equals(q.get("allow_insecure"))
        || "true".equalsIgnoreCase(q.getOrDefault("insecure", ""))) tls.put("insecure", true);
    if (q.containsKey("alpn")) {
      JSONArray alpn = new JSONArray();
      for (String a : q.get("alpn").split(",")) if (!a.trim().isEmpty()) alpn.put(a.trim());
      if (alpn.length() > 0) tls.put("alpn", alpn);
    }
    if (q.containsKey("fp"))
      tls.put("utls", new JSONObject().put("enabled", true).put("fingerprint", q.get("fp")));
    switch (proto) {
      case "vless":
        n.outbound.put("uuid", user);
        if (q.containsKey("flow")) n.outbound.put("flow", q.get("flow"));
        if ("reality".equals(q.get("security"))) {
          tls.put("reality", new JSONObject().put("enabled", true)
              .put("public_key", q.getOrDefault("pbk", "")).put("short_id", q.getOrDefault("sid", "")));
          if (!tls.has("utls")) tls.put("utls", new JSONObject().put("enabled", true)
              .put("fingerprint", q.getOrDefault("fp", "chrome")));
        }
        if (!"none".equals(q.getOrDefault("security", "tls"))) n.outbound.put("tls", tls);
        break;
      case "trojan":
        n.outbound.put("password", user).put("tls", tls); break;
      case "hysteria2":
        n.outbound.put("password", user).put("tls", tls);
        if (q.containsKey("obfs-password"))
          n.outbound.put("obfs", new JSONObject().put("type", q.getOrDefault("obfs", "salamander"))
              .put("password", q.get("obfs-password")));
        break;
      case "tuic": {
        String[] up = user.split(":", 2);
        n.outbound.put("uuid", up[0]).put("password", up.length > 1 ? up[1] : "")
            .put("congestion_control", q.getOrDefault("congestion_control", "bbr"))
            .put("udp_relay_mode", q.getOrDefault("udp_relay_mode", "native"))
            .put("tls", tls);
        break;
      }
    }
    // 传输层
    String net = q.getOrDefault("type", "tcp").toLowerCase(Locale.ROOT);
    if (net.equals("ws")) {
      JSONObject tr = new JSONObject().put("type", "ws").put("path", q.getOrDefault("path", "/"));
      if (q.containsKey("host")) tr.put("headers", new JSONObject().put("Host", q.get("host")));
      n.outbound.put("transport", tr);
    } else if (net.equals("grpc")) {
      n.outbound.put("transport", new JSONObject().put("type", "grpc")
          .put("service_name", q.getOrDefault("serviceName", "")));
    }
    return n;
  }
  private static Node parseVmess(String line) throws Exception {
    String d = b64(line.substring(8));
    JSONObject j = new JSONObject(d);
    Node n = base("vmess", j.optString("ps", "VMess"), j.optString("add"),
        Integer.parseInt(j.optString("port", "0").replaceAll("[^0-9]", "0")));
    n.outbound.put("uuid", j.optString("id")).put("security", j.optString("scy", "auto"))
        .put("alter_id", j.optInt("aid", 0));
    if ("tls".equals(j.optString("tls")))
      n.outbound.put("tls", new JSONObject().put("enabled", true)
          .put("server_name", j.optString("sni", j.optString("add"))));
    String net = j.optString("net", "tcp");
    if (net.equals("ws")) {
      JSONObject tr = new JSONObject().put("type", "ws").put("path", j.optString("path", "/"));
      if (!j.optString("host").isEmpty()) tr.put("headers", new JSONObject().put("Host", j.optString("host")));
      n.outbound.put("transport", tr);
    } else if (net.equals("grpc")) {
      n.outbound.put("transport", new JSONObject().put("type", "grpc")
          .put("service_name", j.optString("path", "")));
    }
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
    return new JSONObject().put("tag", tag).put("type", "local").put("format", "binary").put("path", path);
  }
  private Subscription() {}
}
