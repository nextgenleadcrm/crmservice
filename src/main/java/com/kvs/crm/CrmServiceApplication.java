package com.kvs.crm;

import com.kvs.core.config.web.WebConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;

/** Scans com.kvs so ms-core's security, tenancy and job components load, as in School ERP's services. */
@SpringBootApplication
@org.springframework.scheduling.annotation.EnableScheduling
@org.springframework.boot.context.properties.EnableConfigurationProperties({
        com.kvs.crm.ai.provider.AiProperties.class,
        com.kvs.crm.auth.mobile.MobileAppProperties.class,
        com.kvs.crm.notification.push.PushProperties.class,
        com.kvs.crm.channel.service.WhatsAppApiProperties.class,
        com.kvs.crm.channel.service.MetaPlatformApp.class})
@ComponentScan(
        basePackages = "com.kvs",
        excludeFilters = @ComponentScan.Filter(
                type = FilterType.ASSIGNABLE_TYPE,
                classes = WebConfig.class
        )
)
public class CrmServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(CrmServiceApplication.class, args);
    }
}
