package android.net;

public final class NetworkCapabilities {
    public static final int NET_CAPABILITY_NOT_VPN = 15;
    public static final int NET_CAPABILITY_INTERNET = 12;
    private final boolean physical;

    public NetworkCapabilities(boolean physical) {
        this.physical = physical;
    }

    public boolean hasCapability(int capability) {
        return capability == NET_CAPABILITY_INTERNET
                || (capability == NET_CAPABILITY_NOT_VPN && physical);
    }
}
