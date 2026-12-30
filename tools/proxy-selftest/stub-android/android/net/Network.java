package android.net;

import java.io.IOException;
import java.net.URL;
import java.net.URLConnection;

public abstract class Network {
    public abstract URLConnection openConnection(URL url) throws IOException;
}
