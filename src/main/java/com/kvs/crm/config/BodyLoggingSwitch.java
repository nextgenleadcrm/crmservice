package com.kvs.crm.config;

import com.kvs.core.logging.RequestAndRepositoryLoggingAspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Keeps patients' data out of the log. ms-core adds an aspect that logs every controller call's body and every repository
 * result: here that is each WhatsApp message with the patient's name and number. It is removed unless {@code crm.log-bodies}
 * (CRM_LOG_BODIES) is true. Removed, not only silenced by its log level, because it turns each record into JSON before it
 * looks at the level.
 */
@Component
public class BodyLoggingSwitch implements BeanDefinitionRegistryPostProcessor, EnvironmentAware {

    private static final Logger log = LoggerFactory.getLogger(BodyLoggingSwitch.class);

    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
        // Too early: ms-core's auto-configuration may not have added the aspect yet
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory factory) {
        if (environment.getProperty("crm.log-bodies", Boolean.class, false)) {
            log.warn("crm.log-bodies is on: patients' messages and phone numbers are written to the log. Never use this on a server.");
            return;
        }
        for (String name : factory.getBeanNamesForType(RequestAndRepositoryLoggingAspect.class, true, false)) {
            ((BeanDefinitionRegistry) factory).removeBeanDefinition(name);
        }
    }
}
