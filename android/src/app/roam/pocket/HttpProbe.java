package app.roam.pocket;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Real HTTP probe of the local Pi Roam server. Never follows redirects, never
 * keeps or returns page content; only the reachability status and whether the
 * page identifies itself as Pi Roam.
 */
public final class HttpProbe {
    public static final class Result {
        public final boolean reachable;
        public final int status;
        public final boolean piRoam;
        public final String error;

        Result(boolean reachable, int status, boolean piRoam, String error) {
            this.reachable = reachable;
            this.status = status;
            this.piRoam = piRoam;
            this.error = error;
        }
    }

    private HttpProbe() {}

    public static Result probe(String host, int port, int connectTimeoutMs, int readTimeoutMs) {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            // Quick TCP check first so a dead port does not wait on HTTP retries.
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            } finally {
                try { socket.close(); } catch (IOException ignored) {}
            }

            URL url = new URL("http", host, port, "/");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setUseCaches(false);
            conn.setRequestProperty("Connection", "close");
            conn.setRequestProperty("Accept", "text/html");

            int status = conn.getResponseCode();
            boolean piRoam = false;
            if (status >= 200 && status < 400) {
                in = conn.getInputStream();
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[1024];
                int total = 0;
                while (total < 4096) {
                    int n = in.read(chunk, 0, Math.min(chunk.length, 4096 - total));
                    if (n < 0) break;
                    buf.write(chunk, 0, n);
                    total += n;
                }
                String head = new String(buf.toByteArray(), StandardCharsets.UTF_8);
                piRoam = status == 200 && head.contains("<title>Pi Roam</title>");
            }
            return new Result(true, status, piRoam, null);
        } catch (IOException e) {
            return new Result(false, 0, false, e.getClass().getSimpleName());
        } finally {
            if (in != null) {
                try { in.close(); } catch (IOException ignored) {}
            }
            if (conn != null) conn.disconnect();
        }
    }
}
