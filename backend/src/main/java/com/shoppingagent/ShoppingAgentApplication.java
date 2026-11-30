package com.shoppingagent;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.scheduling.annotation.EnableAsync;

import java.util.TimeZone;

@org.springframework.scheduling.annotation.EnableScheduling
@SpringBootApplication
@EnableCaching
@EnableAsync
public class ShoppingAgentApplication {

    @PostConstruct
    public void initTimezone() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Ho_Chi_Minh"));
    }

    public static void main(String[] args) {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Ho_Chi_Minh"));
        SpringApplication.run(ShoppingAgentApplication.class, args);
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void printSwaggerUrl() {
        System.out.println("\n---------------------------------------------------------");
        System.out.println("Backend da khoi dong thanh cong!");
        System.out.println("CLICK VAO DAY DE TEST SWAGGER: http://localhost:8080/api/swagger-ui.html");
        System.out.println("---------------------------------------------------------\n");
    }
}
