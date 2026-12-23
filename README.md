# Muxer

粒子云团开关的安卓代理客户端（sing-box 内核），黑白双主题，国内应用彻底直连。

![Close](docs/screenshots/home-dark-off.png)
![Open](docs/screenshots/home-light-on.png)
![节点](docs/screenshots/nodes.png)
![规则](docs/screenshots/rules.png)

## 功能
- 粒子云团点按连接/断开，状态 Open / Close，黑白双主题
- 订阅导入：ss / vless / trojan / hysteria2 / vmess，节点选择
- 国内应用彻底直连：微信/支付宝/淘宝/京东/抖音/B站/高德/QQ/美团/拼多多/百度地图/工行
  通过 `addDisallowedApplication` 排除在 VPN 隧道外，流量与 DNS 均走国内网络
- 规则兜底：geosite-cn / geoip-cn 直连，国内 DNS 直连解析

## 下载
见 Releases：`muxer-0.2.1.apk`（arm64-v8a，Android 8.0+）。
SHA-256: `ba58ed5ff1cb470985a27c9338ff999e24938d31146fbfcbdd0bf05e766226da`

> 客户端不提供节点/订阅，请导入自己的订阅。订阅链接只存本机。

## 构建
需要 JDK 17、Android SDK 34、Go + Android NDK（编译 libbox）。

1. 从官方源码 SagerNet/sing-box（commit ec013e2）编译 libbox.aar，放入 `libs/`，
   并放入 kotlin-stdlib.jar、assets 云团图、res 图标与 ruleset 规则集（见 NOTICE.md）。
2. 设置环境变量后运行：

```bash
export JAVA_HOME=... ANDROID_SDK_ROOT=...
export KEYSTORE=/path/to/your.keystore KEYSTORE_PASS=...
./build.sh
```

签名密钥请勿提交到仓库。

## 许可证
GPL-3.0，见 LICENSE。内核 sing-box 同为 GPL-3.0，见 LICENSE-sing-box.txt。

## 状态
0.2.1。真机验证进行中：真实订阅连接、国内应用直连效果、流畅度以真机为准。
节点延迟/流量/日志为界面示例数据，扫码为演示入口。
