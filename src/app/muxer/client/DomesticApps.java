package app.muxer.client;
/** 国内应用：addDisallowedApplication 排除在 VPN 外，流量与 DNS 均不进隧道。 */
final class DomesticApps {
  static final String[] PACKAGES = {
    "com.tencent.mm",            // 微信
    "com.eg.android.AlipayGphone",// 支付宝
    "com.taobao.taobao",         // 淘宝
    "com.jingdong.app.mall",     // 京东
    "com.ss.android.ugc.aweme",  // 抖音
    "tv.danmaku.bili",           // B站
    "com.autonavi.minimap",      // 高德
    "com.tencent.mobileqq",      // QQ
    "com.sankuai.meituan",       // 美团
    "com.xunmeng.pinduoduo",     // 拼多多
    "com.baidu.BaiduMap",        // 百度地图
    "com.icbc"                   // 工商银行
  };
  private DomesticApps() {}
}
