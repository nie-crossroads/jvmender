package fixture;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LegacyApplicationTest {
    @Test
    void probeRespondsWithoutDatabase() throws Exception {
        try (ServletWebServerApplicationContext app = (ServletWebServerApplicationContext)
                SpringApplication.run(LegacyApplication.class, "--server.address=127.0.0.1", "--server.port=0")) {
            int port = app.getWebServer().getPort();
            URL url = new URL("http://127.0.0.1:" + port + "/probe");
            HttpURLConnection request = (HttpURLConnection) url.openConnection();
            request.setConnectTimeout(5000);
            request.setReadTimeout(5000);
            // Larger than Tomcat's default, within the configured 16 KiB request header limit.
            request.setRequestProperty("X-Legacy", new String(new char[12 * 1024]).replace('\0', 'x'));
            try {
                assertEquals(200, request.getResponseCode());
                try (BufferedReader response = new BufferedReader(new InputStreamReader(
                        request.getInputStream(), StandardCharsets.UTF_8))) {
                    assertEquals("GET no-db", response.readLine());
                    System.out.println("jvmender-probe GET /probe 200 GET no-db");
                }
            } finally {
                request.disconnect();
            }
        }
    }
}
