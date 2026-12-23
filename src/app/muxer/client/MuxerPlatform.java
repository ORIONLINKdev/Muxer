package app.muxer.client;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.OsConstants;
import android.util.Log;

import io.nekohasekai.libbox.AutoRedirectHandlerRef;
import io.nekohasekai.libbox.AutoRedirectSession;
import io.nekohasekai.libbox.BridgeOptions;
import io.nekohasekai.libbox.BridgeSession;
import io.nekohasekai.libbox.ConnectionOwner;
import io.nekohasekai.libbox.InterfaceUpdateListenerRef;
import io.nekohasekai.libbox.LocalDNSTransport;
import io.nekohasekai.libbox.NeighborUpdateListenerRef;
import io.nekohasekai.libbox.NetworkInterface;
import io.nekohasekai.libbox.Notification;
import io.nekohasekai.libbox.PlatformInterface;
import io.nekohasekai.libbox.PlatformUser;
import io.nekohasekai.libbox.RoutePrefix;
import io.nekohasekai.libbox.ShellSession;
import io.nekohasekai.libbox.TunOptions;
import io.nekohasekai.libbox.WIFIState;

import java.io.FileDescriptor;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** sing-box libbox 平台层：TUN 建立、国内应用排除、默认网络监听、protect。 */
final class MuxerPlatform implements PlatformInterface {
  private static final String TAG = "MuxerPlatform";
  private final MuxerVpnService service;
  private ConnectivityManager.NetworkCallback callback;
  private InterfaceUpdateListenerRef listener;
  ParcelFileDescriptor tun;

  MuxerPlatform(MuxerVpnService service) { this.service = service; }

  @Override public LocalDNSTransport localDNSTransport() { return null; }
  @Override public boolean usePlatformAutoDetectInterfaceControl() { return true; }
  @Override public void autoDetectInterfaceControl(int fd) throws Exception {
    if (!service.protect(fd)) throw new Exception("protect failed");
  }

  @Override public int openTun(TunOptions options) throws Exception {
    VpnService.Builder b = service.new Builder()
        .setSession("Muxer")
        .setMtu(options.getMtu() > 0 ? options.getMtu() : 9000)
        .setBlocking(false);
    if (Build.VERSION.SDK_INT >= 29) b.setMetered(false);
    for (RoutePrefix p : options.getInet4Address()) b.addAddress(p.getAddress(), p.getPrefix());
    for (RoutePrefix p : options.getInet6Address()) b.addAddress(p.getAddress(), p.getPrefix());
    if (options.getAutoRoute()) {
      if (options.getInet4RouteAddress().isEmpty()) b.addRoute("0.0.0.0", 0);
      else for (RoutePrefix p : options.getInet4RouteAddress()) b.addRoute(p.getAddress(), p.getPrefix());
      for (RoutePrefix p : options.getInet6RouteAddress()) b.addRoute(p.getAddress(), p.getPrefix());
      if (Build.VERSION.SDK_INT >= 33) {
        for (RoutePrefix p : options.getInet4RouteExcludeAddress())
          b.excludeRoute(new android.net.IpPrefix(InetAddress.getByName(p.getAddress()), p.getPrefix()));
        for (RoutePrefix p : options.getInet6RouteExcludeAddress())
          b.excludeRoute(new android.net.IpPrefix(InetAddress.getByName(p.getAddress()), p.getPrefix()));
      }
    }
    for (String dns : options.getDnsServerAddress()) {
      try { b.addDnsServer(dns); } catch (Exception ignored) {}
    }
    if (options.getDnsServerAddress().isEmpty()) b.addDnsServer("223.5.5.5");
    // 国内应用彻底直连：排除在 VPN 外，流量与 DNS 均不进隧道
    for (String pkg : DomesticApps.PACKAGES) disallow(b, pkg);
    for (String pkg : options.getExcludePackage()) disallow(b, pkg);
    disallow(b, service.getPackageName());
    tun = b.establish();
    if (tun == null) throw new Exception("VPN establish failed (permission revoked?)");
    Log.i(TAG, "tun established fd=" + tun.getFd());
    return tun.getFd();
  }
  private void disallow(VpnService.Builder b, String pkg) {
    try { b.addDisallowedApplication(pkg); }
    catch (PackageManager.NameNotFoundException e) { Log.d(TAG, "bypass skip " + pkg); }
  }
  void closeTun() {
    if (tun != null) { try { tun.close(); } catch (Exception ignored) {} tun = null; }
  }

  @Override public ConnectionOwner findConnectionOwner(int ipProtocol, String sourceAddress,
      int sourcePort, String destinationAddress, int destinationPort) throws Exception {
    int uid = -1;
    if (Build.VERSION.SDK_INT >= 29) {
      ConnectivityManager cm = cm();
      uid = cm.getConnectionOwnerUid(ipProtocol,
          new InetSocketAddress(sourceAddress, sourcePort),
          new InetSocketAddress(destinationAddress, destinationPort));
    }
    List<String> pkgs = new ArrayList<>();
    if (uid >= 0) {
      String[] names = service.getPackageManager().getPackagesForUid(uid);
      if (names != null) Collections.addAll(pkgs, names);
    }
    return new ConnectionOwner(uid, "", "", Collections.emptyList(), pkgs);
  }

  @Override public void startDefaultInterfaceMonitor(InterfaceUpdateListenerRef l) throws Exception {
    listener = l;
    ConnectivityManager cm = cm();
    callback = new ConnectivityManager.NetworkCallback() {
      @Override public void onAvailable(Network network) { report(network); }
      @Override public void onLinkPropertiesChanged(Network network, LinkProperties lp) { report(network); }
      @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) { report(network); }
      @Override public void onLost(Network network) {
        if (listener != null) listener.updateDefaultInterface("", -1, false, false);
      }
    };
    cm.registerDefaultNetworkCallback(callback);
    Network active = cm.getActiveNetwork();
    if (active != null) report(active);
  }
  private void report(Network network) {
    try {
      ConnectivityManager cm = cm();
      LinkProperties lp = cm.getLinkProperties(network);
      NetworkCapabilities caps = cm.getNetworkCapabilities(network);
      if (lp == null || lp.getInterfaceName() == null || listener == null) return;
      // 跳过自己建立的 VPN 网络，避免默认接口指向 tun
      if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return;
      java.net.NetworkInterface ni = java.net.NetworkInterface.getByName(lp.getInterfaceName());
      int index = ni != null ? ni.getIndex() : -1;
      boolean metered = caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
      listener.updateDefaultInterface(lp.getInterfaceName(), index, metered, false);
    } catch (Exception e) { Log.w(TAG, "report default interface", e); }
  }
  @Override public void closeDefaultInterfaceMonitor(InterfaceUpdateListenerRef l) throws Exception {
    if (callback != null) { try { cm().unregisterNetworkCallback(callback); } catch (Exception ignored) {} callback = null; }
    listener = null;
  }

  @Override public List<NetworkInterface> getInterfaces() throws Exception {
    List<NetworkInterface> out = new ArrayList<>();
    ConnectivityManager cm = cm();
    for (Network network : cm.getAllNetworks()) {
      LinkProperties lp = cm.getLinkProperties(network);
      NetworkCapabilities caps = cm.getNetworkCapabilities(network);
      if (lp == null || lp.getInterfaceName() == null) continue;
      if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
      java.net.NetworkInterface ni = java.net.NetworkInterface.getByName(lp.getInterfaceName());
      List<String> addresses = new ArrayList<>();
      for (LinkAddress la : lp.getLinkAddresses())
        addresses.add(la.getAddress().getHostAddress() + "/" + la.getPrefixLength());
      List<String> dns = new ArrayList<>();
      for (InetAddress d : lp.getDnsServers()) dns.add(d.getHostAddress());
      List<String> gateways = new ArrayList<>();
      for (RouteInfo r : lp.getRoutes())
        if (r.isDefaultRoute() && r.getGateway() != null) gateways.add(r.getGateway().getHostAddress());
      int type = 3; // other
      if (caps != null) {
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) type = 0;
        else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) type = 1;
        else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) type = 2;
      }
      boolean metered = caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
      int flags = 0x1 | 0x40 | 0x1000; // IFF_UP | IFF_RUNNING | IFF_MULTICAST
      out.add(new NetworkInterface(
          ni != null ? ni.getIndex() : 0,
          ni != null ? ni.getMTU() : 1500,
          lp.getInterfaceName(), addresses, flags, type,
          dns, Collections.emptyList(), gateways, metered));
    }
    return out;
  }

  private ConnectivityManager cm() {
    return (ConnectivityManager) service.getSystemService(Context.CONNECTIVITY_SERVICE);
  }

  @Override public boolean underNetworkExtension() { return false; }
  @Override public boolean underAppStore() { return false; }
  @Override public boolean includeAllNetworks() { return false; }
  @Override public WIFIState readWIFIState() { return new WIFIState("", ""); }
  @Override public void clearDNSCache() {}
  @Override public void sendNotification(Notification notification) throws Exception {}
  @Override public void cancelNotification(String identifier, int typeID) throws Exception {}
  @Override public void startNeighborMonitor(NeighborUpdateListenerRef l) throws Exception {}
  @Override public void closeNeighborMonitor(NeighborUpdateListenerRef l) throws Exception {}
  @Override public void registerMyInterface(String name) { Log.i(TAG, "my interface " + name); }
  @Override public boolean usePlatformShell() { return false; }
  @Override public void checkPlatformShell() throws Exception { throw new Exception("unsupported"); }
  @Override public ShellSession openShellSession(PlatformUser user, String command,
      List<String> environ, String term, int rows, int cols) throws Exception {
    throw new Exception("unsupported");
  }
  @Override public PlatformUser lookupUser(String username) throws Exception {
    throw new Exception("unsupported");
  }
  @Override public String lookupSFTPServer() throws Exception { throw new Exception("unsupported"); }
  @Override public String readSystemSSHHostKey() throws Exception { throw new Exception("unsupported"); }
  @Override public String tailscaleHostname() { return ""; }
  @Override public boolean usePlatformBridge() { return false; }
  @Override public BridgeSession createBridge(BridgeOptions options) throws Exception {
    throw new Exception("unsupported");
  }
  @Override public boolean usePlatformAutoRedirect() { return false; }
  @Override public AutoRedirectSession createAutoRedirect(byte[] options,
      AutoRedirectHandlerRef handler) throws Exception { throw new Exception("unsupported"); }
}
