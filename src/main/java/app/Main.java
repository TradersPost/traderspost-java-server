package app;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Arrays;

public final class Main {
    private Main() {}

    public static void main(String[] args) throws IOException {
        var host = App.setting("HOST", "127.0.0.1");
        var port = App.port();
        App.fromEnvironment(Arrays.asList(args)).start(new InetSocketAddress(host, port));
        System.out.println("The server listens on http://" + host + ":" + port);
    }
}
