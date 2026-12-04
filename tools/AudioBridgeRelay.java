import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import java.net.*;
import java.io.*;
public final class AudioBridgeRelay {
    public static void main(String[] args) throws Exception {
        try (ServerSocket listener = new ServerSocket(18764, 1, InetAddress.getByName("127.0.0.1"));
             Socket client = listener.accept();
             LocalSocket source = new LocalSocket()) {
            source.connect(new LocalSocketAddress("scrcpy_001a2b3c", LocalSocketAddress.Namespace.ABSTRACT));
            byte[] buffer = new byte[8192];
            InputStream input = source.getInputStream();
            OutputStream output = client.getOutputStream();
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }
        } finally {
            Runtime.getRuntime().halt(0);
        }
    }
}
