package network.shirabe.linker.proxy;

interface IShizukuProxyService {
    // Standard Shizuku UserService destroy transaction code.
    void destroy() = 16777114;

    String applyGlobalProxy(String hostPort, String exclusionCsv) = 1;
    String clearGlobalProxy() = 2;
    String grantWriteSecureSettings(String packageName) = 3;
    String readWifiStatus() = 4;
    String listWifiScanResults() = 5;
}
