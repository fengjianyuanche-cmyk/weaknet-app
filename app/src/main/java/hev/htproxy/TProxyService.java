package hev.htproxy;

public final class TProxyService {
    private TProxyService() {}
    public static final Throwable loadError;
    static {
        Throwable error = null;
        try {
            System.loadLibrary("hev-socks5-tunnel");
        } catch (Throwable t) {
            error = t;
        }
        loadError = error;
    }
    public static Throwable getLoadError() { return loadError; }
    public static native boolean TProxyStartService(String config_path, int fd);
    public static native boolean TProxyStopService();
    public static native boolean TProxyIsRunning();
    public static native long[] TProxyGetStats();
}
