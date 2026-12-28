package cn.longscript;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(Settings.class)
public class LongScriptApplication {
    public static void main(String[] args) {
        SpringApplication.run(LongScriptApplication.class, args);
    }
}
