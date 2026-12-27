package fixture;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import javax.sql.DataSource;

@SpringBootApplication
@RestController
public class LegacyApplication {
    private final ObjectProvider<DataSource> dataSources;

    public LegacyApplication(ObjectProvider<DataSource> dataSources) {
        this.dataSources = dataSources;
    }

    public static void main(String[] args) {
        SpringApplication.run(LegacyApplication.class, args);
    }

    @GetMapping("/probe")
    public String probe(HttpServletRequest request) {
        return request.getMethod() + (dataSources.getIfAvailable() == null ? " no-db" : " db");
    }
}
