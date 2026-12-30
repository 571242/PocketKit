package android.net;

public abstract class ConnectivityManager {
    public abstract Network getActiveNetwork();
    public abstract Network[] getAllNetworks();
    public abstract NetworkCapabilities getNetworkCapabilities(Network network);
}
